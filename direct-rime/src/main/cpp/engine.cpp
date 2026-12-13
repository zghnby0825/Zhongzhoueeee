#include "engine.h"
#include "io-trace.h"
#include <cstring>
#include <algorithm>
#include <chrono>
#include <filesystem>
#include <fstream>
#include <limits>
#include <sstream>
#include <rime_levers_api.h>
#include <stdexcept>
#include <utility>
#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#endif
#if INPUT_DIAGNOSTICS
#include <sys/resource.h>
#endif
#ifdef __ANDROID__
#include <android/log.h>
#include <android/trace.h>
#endif

namespace direct_rime {
namespace {
template <typename Cleanup>
class ScopeExit {
public:
    explicit ScopeExit(Cleanup cleanup) : cleanup_(std::move(cleanup)) {}
    ScopeExit(const ScopeExit&) = delete;
    ScopeExit& operator=(const ScopeExit&) = delete;
    ~ScopeExit() { cleanup_(); }
private:
    Cleanup cleanup_;
};
template <typename Cleanup> ScopeExit(Cleanup) -> ScopeExit<Cleanup>;

struct Trace {
    explicit Trace(const char* name) {
#ifdef __ANDROID__
        ATrace_beginSection(name);
#else
        (void)name;
#endif
    }
    ~Trace() {
#ifdef __ANDROID__
        ATrace_endSection();
#endif
    }
};
struct TimedTrace {
    Trace trace;
#if INPUT_DIAGNOSTICS
    int64_t& elapsed;
    std::chrono::steady_clock::time_point start = std::chrono::steady_clock::now();
    TimedTrace(const char* name, int64_t& elapsed) : trace(name), elapsed(elapsed) {}
    ~TimedTrace() {
        elapsed = std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now() - start).count();
    }
#else
    TimedTrace(const char* name, int64_t&) : trace(name) {}
#endif
};
struct CoreTrace {
    TimedTrace trace;
#if INPUT_DIAGNOSTICS
    std::array<int64_t, 16>& timing;
    IoScope io;
    rusage before{};
    bool valid;
    CoreTrace(const char* name, std::array<int64_t, 16>& values)
        : trace(name, values[0]), timing(values), valid(getrusage(RUSAGE_THREAD, &before) == 0) {}
    ~CoreTrace() {
        std::copy(io.values.nanos.begin(), io.values.nanos.end(), timing.begin() + 10);
        timing[15] = io.values.calls;
        rusage after{};
        if (!valid || getrusage(RUSAGE_THREAD, &after) != 0) {
            std::fill(timing.begin() + 5, timing.begin() + 10, -1);
            return;
        }
        auto cpu = [](const rusage& usage) -> int64_t {
            return (static_cast<int64_t>(usage.ru_utime.tv_sec) + usage.ru_stime.tv_sec) * 1000000000LL +
                   (static_cast<int64_t>(usage.ru_utime.tv_usec) + usage.ru_stime.tv_usec) * 1000;
        };
        timing[5] = cpu(after) - cpu(before);
        timing[6] = after.ru_minflt - before.ru_minflt;
        timing[7] = after.ru_majflt - before.ru_majflt;
        timing[8] = after.ru_nvcsw - before.ru_nvcsw;
        timing[9] = after.ru_nivcsw - before.ru_nivcsw;
    }
#else
    CoreTrace(const char* name, std::array<int64_t, 16>& values) : trace(name, values[0]) {}
#endif
};
std::string safe(const char* value) { return value ? value : ""; }
// A deployed resource name is joined to the user build directory. Reject separators and
// traversal segments before the name reaches the filesystem.
bool safeComponent(const std::string& value) {
    return !value.empty() && value != "." && value != ".." &&
           value.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-") ==
               std::string::npos;
}
int readConfigString(RimeApi* api, RimeConfig* config, const char* key, std::string& value) {
    char buffer[512]{};
    if (!api->config_get_string || !api->config_get_string(config, key, buffer, sizeof(buffer)))
        return 0;
    value = safe(buffer);
    return 1;
}
// ConfigMap is ordered by key. Iterating here mirrors the order librime's patch compiler uses.
bool readConfigMapKeys(RimeApi* api, RimeConfig* config, const std::string& path,
                       std::vector<std::string>& keys) {
    keys.clear();
    RimeConfigIterator iterator{};
    if (!api->config_begin_map(&iterator, config, path.c_str())) return false;
    while (api->config_next(&iterator))
        if (iterator.key) keys.emplace_back(iterator.key);
    api->config_end(&iterator);
    return true;
}
bool configListExists(RimeApi* api, RimeConfig* config, const std::string& path) {
    RimeConfigIterator iterator{};
    if (!api->config_begin_list(&iterator, config, path.c_str())) return false;
    api->config_end(&iterator);
    return true;
}

// user.yaml stays in memory while a reused session's Switcher holds the shared user
// ConfigData. librime has no public config_save entry point, so the direct frontend
// mirrors that public tree and atomically replaces user.yaml after a save_options write.
// The emitter intentionally writes semantically equivalent plain YAML rather than
// preserving comments, matching what librime itself does whenever it saves the config.
enum class ConfigNodeKind { Null, Scalar, List, Map };

struct ConfigEntry {
    std::string key, path;
};

std::string joinConfigPath(const std::string& parent, const std::string& key) {
    if (parent.empty() || parent == "/") return key;
    return parent + "/" + key;
}

bool configPathKeyUsable(const std::string& key) {
    if (key.empty() || key.find('/') != std::string::npos) return false;
    // librime resolves a component beginning with @ followed by an alphanumeric
    // character as a list reference before trying a literal map key.
    if (key.size() >= 2 && key[0] == '@') {
        const char second = key[1];
        if ((second >= '0' && second <= '9') || (second >= 'a' && second <= 'z') ||
            (second >= 'A' && second <= 'Z')) return false;
    }
    return true;
}

bool configSerializationAvailable(RimeApi* api) {
    return RIME_API_AVAILABLE(api, config_begin_map) && RIME_API_AVAILABLE(api, config_begin_list) &&
           RIME_API_AVAILABLE(api, config_next) && RIME_API_AVAILABLE(api, config_end) &&
           RIME_API_AVAILABLE(api, config_get_cstring);
}

bool readConfigEntries(RimeApi* api, RimeConfig* config, const std::string& path, bool map,
                       std::vector<ConfigEntry>& entries) {
    entries.clear();
    RimeConfigIterator iterator{};
    const bool opened = map ? api->config_begin_map(&iterator, config, path.c_str())
                            : api->config_begin_list(&iterator, config, path.c_str());
    if (!opened) return false;
    ScopeExit cleanup([&] { api->config_end(&iterator); });
    while (api->config_next(&iterator)) {
        std::string key = safe(iterator.key);
        if (key.empty() || (map && !configPathKeyUsable(key))) return false;
        std::string childPath = safe(iterator.path);
        if (childPath.empty()) childPath = joinConfigPath(path, key);
        entries.push_back({std::move(key), std::move(childPath)});
    }
    return true;
}

ConfigNodeKind configNodeKind(RimeApi* api, RimeConfig* config, const std::string& path) {
    RimeConfigIterator iterator{};
    if (api->config_begin_map(&iterator, config, path.c_str())) {
        api->config_end(&iterator);
        return ConfigNodeKind::Map;
    }
    iterator = RimeConfigIterator{};
    if (api->config_begin_list(&iterator, config, path.c_str())) {
        api->config_end(&iterator);
        return ConfigNodeKind::List;
    }
    if (api->config_get_cstring(config, path.c_str())) return ConfigNodeKind::Scalar;
    return ConfigNodeKind::Null;
}

bool yamlPlainSafe(const std::string& value) {
    // yaml-cpp resolves these spellings as Null even though librime scalars are strings.
    if (value.empty() || value == "~" || value == "null" || value == "Null" || value == "NULL") return false;
    return std::all_of(value.begin(), value.end(), [](char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') ||
               (ch >= '0' && ch <= '9') || ch == '_' || ch == '.';
    });
}

std::string yamlScalar(const std::string& value) {
    if (yamlPlainSafe(value)) return value;
    std::string output("\"");
    constexpr char digits[] = "0123456789abcdef";
    for (const unsigned char ch : value) {
        switch (ch) {
            case '\\': output += "\\\\"; break;
            case '"': output += "\\\""; break;
            case '\n': output += "\\n"; break;
            case '\r': output += "\\r"; break;
            case '\t': output += "\\t"; break;
            case '\b': output += "\\b"; break;
            case '\f': output += "\\f"; break;
            default:
                if (ch < 0x20 || ch == 0x7f) {
                    output += "\\x";
                    output += digits[(ch >> 4) & 0x0f];
                    output += digits[ch & 0x0f];
                } else {
                    output += static_cast<char>(ch);
                }
        }
    }
    output += '"';
    return output;
}

constexpr int maxConfigYamlDepth = 64;

bool serializeInlineConfigNode(RimeApi* api, RimeConfig* config, const std::string& path,
                               int depth, std::string& output) {
    if (depth >= maxConfigYamlDepth) return false;
    const auto kind = configNodeKind(api, config, path);
    if (kind == ConfigNodeKind::Null) {
        output += "~";
        return true;
    }
    if (kind == ConfigNodeKind::Scalar) {
        const char* scalar = api->config_get_cstring(config, path.c_str());
        if (!scalar) return false;
        output += yamlScalar(scalar);
        return true;
    }
    std::vector<ConfigEntry> entries;
    if (!readConfigEntries(api, config, path, kind == ConfigNodeKind::Map, entries)) return false;
    if (kind == ConfigNodeKind::Map) {
        output += '{';
        bool first = true;
        for (const auto& entry : entries) {
            if (configNodeKind(api, config, entry.path) == ConfigNodeKind::Null) continue;
            if (!first) output += ", ";
            output += yamlScalar(entry.key);
            output += ": ";
            if (!serializeInlineConfigNode(api, config, entry.path, depth + 1, output)) return false;
            first = false;
        }
        output += '}';
        return true;
    }
    output += '[';
    for (size_t index = 0; index < entries.size(); ++index) {
        if (index != 0) output += ", ";
        if (!serializeInlineConfigNode(api, config, entries[index].path, depth + 1, output)) return false;
    }
    output += ']';
    return true;
}

bool appendBlockYamlList(RimeApi* api, RimeConfig* config, const std::string& path,
                         int depth, int indent, std::string& output) {
    if (depth >= maxConfigYamlDepth) return false;
    std::vector<ConfigEntry> entries;
    if (!readConfigEntries(api, config, path, false, entries)) return false;
    for (const auto& entry : entries) {
        output.append(static_cast<size_t>(indent * 2), ' ');
        output += "- ";
        if (!serializeInlineConfigNode(api, config, entry.path, depth + 1, output)) return false;
        output += '\n';
    }
    return true;
}

bool appendBlockYamlMap(RimeApi* api, RimeConfig* config, const std::string& path,
                        int depth, int indent, std::string& output) {
    if (depth >= maxConfigYamlDepth) return false;
    std::vector<ConfigEntry> entries;
    if (!readConfigEntries(api, config, path, true, entries)) return false;
    for (const auto& entry : entries) {
        const auto kind = configNodeKind(api, config, entry.path);
        if (kind == ConfigNodeKind::Null) continue;
        output.append(static_cast<size_t>(indent * 2), ' ');
        output += yamlScalar(entry.key);
        output += ':';
        if (kind == ConfigNodeKind::Scalar) {
            output += ' ';
            if (!serializeInlineConfigNode(api, config, entry.path, depth + 1, output)) return false;
            output += '\n';
            continue;
        }
        std::vector<ConfigEntry> childEntries;
        if (!readConfigEntries(api, config, entry.path, kind == ConfigNodeKind::Map, childEntries)) return false;
        if (kind == ConfigNodeKind::Map) {
            bool visible = false;
            for (const auto& child : childEntries)
                if (configNodeKind(api, config, child.path) != ConfigNodeKind::Null) { visible = true; break; }
            if (!visible) {
                output += " {}\n";
                continue;
            }
            output += '\n';
            if (!appendBlockYamlMap(api, config, entry.path, depth + 1, indent + 1, output)) return false;
            continue;
        }
        if (childEntries.empty()) {
            output += " []\n";
            continue;
        }
        output += '\n';
        if (!appendBlockYamlList(api, config, entry.path, depth + 1, indent + 1, output)) return false;
    }
    return true;
}

bool serializeConfigYaml(RimeApi* api, RimeConfig* config, std::string& output) {
    output.clear();
    if (!configSerializationAvailable(api)) return false;
    if (configNodeKind(api, config, "") != ConfigNodeKind::Map) return false;
    std::vector<ConfigEntry> entries;
    if (!readConfigEntries(api, config, "", true, entries)) return false;
    bool visible = false;
    for (const auto& entry : entries)
        if (configNodeKind(api, config, entry.path) != ConfigNodeKind::Null) { visible = true; break; }
    if (!visible) {
        output = "{}\n";
        return true;
    }
    return appendBlockYamlMap(api, config, "", 0, 0, output);
}

bool writeFileAtomically(const std::filesystem::path& target, const std::string& content) {
    if (target.empty() || !target.has_parent_path()) return false;
    const auto temporary = target.parent_path() / (target.filename().string() + ".direct-rime.tmp");
    {
        std::ofstream output(temporary, std::ios::binary | std::ios::trunc);
        if (!output) return false;
        output.write(content.data(), static_cast<std::streamsize>(content.size()));
        output.flush();
        output.close();
        if (!output) {
            std::error_code ignored;
            std::filesystem::remove(temporary, ignored);
            return false;
        }
    }
#ifdef _WIN32
    if (MoveFileExW(temporary.wstring().c_str(), target.wstring().c_str(),
                    MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH) != 0) return true;
#else
    std::error_code error;
    std::filesystem::rename(temporary, target, error);
    if (!error) return true;
#endif
    std::error_code ignored;
    std::filesystem::remove(temporary, ignored);
    return false;
}
bool containsKey(const std::vector<std::string>& keys, const std::string& key) {
    return std::find(keys.begin(), keys.end(), key) != keys.end();
}
// Mirrors librime-evo's InputTypesConfig: options are unique prism selections, enabled is a
// subset in declaration order, and reset must name an enabled option.
struct InputTypesConfig {
    struct Selection {
        std::string option, name;
    };
    std::vector<Selection> options, enabled;
    std::string reset;
    std::string initialOption() const {
        if (!reset.empty()) return reset;
        return enabled.empty() ? std::string() : enabled.front().option;
    }
    bool load(RimeApi* api, RimeConfig* config) {
        options.clear();
        enabled.clear();
        reset.clear();
        std::vector<std::string> group;
        if (!readConfigMapKeys(api, config, "input_types", group)) return true;
        const std::string optionsPath = "input_types/options";
        if (!configListExists(api, config, optionsPath)) return false;
        const size_t count = api->config_list_size(config, optionsPath.c_str());
        for (size_t i = 0; i < count; ++i) {
            const std::string entryPath = optionsPath + "/@" + std::to_string(i);
            std::vector<std::string> entry;
            if (!readConfigMapKeys(api, config, entryPath, entry)) return false;
            Selection selection;
            if (!readConfigString(api, config, (entryPath + "/option").c_str(), selection.option) ||
                selection.option.empty())
                return false;
            if (containsKey(entry, "name")) {
                if (!readConfigString(api, config, (entryPath + "/name").c_str(), selection.name) ||
                    selection.name.empty())
                    return false;
            } else {
                selection.name = selection.option;
            }
            for (const auto& existing : options)
                if (existing.option == selection.option) return false;
            options.push_back(selection);
        }
        if (containsKey(group, "enabled")) {
            if (!configListExists(api, config, "input_types/enabled")) return false;
            const size_t selected = api->config_list_size(config, "input_types/enabled");
            for (size_t i = 0; i < selected; ++i) {
                std::string option;
                if (!readConfigString(api, config,
                                      ("input_types/enabled/@" + std::to_string(i)).c_str(), option))
                    return false;
                const auto found = std::find_if(options.begin(), options.end(), [&](const Selection& item) {
                    return item.option == option;
                });
                if (found == options.end() ||
                    std::any_of(enabled.begin(), enabled.end(), [&](const Selection& item) {
                        return item.option == option;
                    }))
                    return false;
                enabled.push_back(*found);
            }
        } else {
            enabled = options;
        }
        if (containsKey(group, "reset")) {
            if (!readConfigString(api, config, "input_types/reset", reset) || reset.empty() ||
                std::none_of(enabled.begin(), enabled.end(),
                             [&](const Selection& item) { return item.option == reset; }))
                return false;
        }
        return true;
    }
};
// Mirrors librime-evo's PrismConfig. The dictionary component resolves the primary prism from
// an explicit prism, a prisms list, or the input_types group, and only then from algebra.
struct PrismConfig {
    std::string name;
    std::vector<InputTypesConfig::Selection> selections;
    bool followsInputTypes = false;
    bool load(RimeApi* api, RimeConfig* config, const std::string& nameSpace) {
        name.clear();
        selections.clear();
        followsInputTypes = false;
        std::vector<std::string> keys;
        if (!readConfigMapKeys(api, config, nameSpace, keys)) return true;
        const bool hasPrism = containsKey(keys, "prism");
        const bool hasPrisms = containsKey(keys, "prisms");
        if (hasPrism && hasPrisms) return false;
        if (hasPrism && !readConfigString(api, config, (nameSpace + "/prism").c_str(), name))
            return false;
        if (!hasPrisms) return true;
        std::string reference;
        if (readConfigString(api, config, (nameSpace + "/prisms").c_str(), reference)) {
            InputTypesConfig types;
            if (reference != "input_types" || !types.load(api, config) || types.enabled.empty())
                return false;
            selections = types.enabled;
            followsInputTypes = true;
            return true;
        }
        const std::string listPath = nameSpace + "/prisms";
        if (!configListExists(api, config, listPath)) return false;
        const size_t count = api->config_list_size(config, listPath.c_str());
        if (count == 0) return false;
        for (size_t i = 0; i < count; ++i) {
            const std::string entryPath = listPath + "/@" + std::to_string(i);
            std::vector<std::string> entry;
            if (!readConfigMapKeys(api, config, entryPath, entry)) return false;
            InputTypesConfig::Selection selection;
            if (!readConfigString(api, config, (entryPath + "/name").c_str(), selection.name) ||
                !readConfigString(api, config, (entryPath + "/option").c_str(), selection.option) ||
                selection.name.empty() || selection.option.empty())
                return false;
            selections.push_back(selection);
        }
        return true;
    }
};
// A deployed resource in staging shadows the prebuilt copy even when it is unusable.
std::filesystem::path deployedResourcePath(const std::vector<std::filesystem::path>& roots,
                                          const std::string& resource) {
    for (const auto& root : roots) {
        const auto path = root / resource;
        std::error_code error;
        if (std::filesystem::exists(path, error) || error) return path;
    }
    return roots.front() / resource;
}
bool nonEmptyResource(const std::filesystem::path& path) {
    std::error_code error;
    if (!std::filesystem::is_regular_file(path, error) || error) return false;
    const auto size = std::filesystem::file_size(path, error);
    return !error && size > 0;
}
// DictionaryComponent::ResolvePrismName: a qualified <dict>.<prism> resource wins when the
// algebra map names the prism or the qualified file exists; otherwise the bare name is used.
std::string resolvePrismName(RimeApi* api, RimeConfig* config,
                             const std::vector<std::filesystem::path>& roots,
                             const std::string& dictionary, const std::string& prism) {
    std::vector<std::string> algebra;
    readConfigMapKeys(api, config, "build/dictionaries/" + dictionary + "/algebra", algebra);
    const std::string qualified = dictionary + "." + prism;
    if (containsKey(algebra, prism)) return qualified;
    if (safeComponent(qualified) && nonEmptyResource(deployedResourcePath(roots, qualified + ".prism.bin")))
        return qualified;
    return prism;
}
std::string resolvePrismName(RimeApi* api, RimeConfig* config, const std::filesystem::path& build,
                             const std::string& dictionary, const std::string& prism) {
    return resolvePrismName(api, config, std::vector<std::filesystem::path>{build}, dictionary, prism);
}
// Exactly the mask used by fcitx5-rime, including IBus's virtual Super and release.
int rimeMask(int mask, bool release) {
    int states = mask & ((1 << 0) | (1 << 1) | (1 << 2) | (1 << 3) | (1 << 6));
    if (states & (1 << 6)) states |= (1 << 26);
    if (release) states |= (1 << 30);
    return states;
}
}

bool utf16(const std::string& input, std::u16string& output) {
    output.clear();
    for (size_t i = 0; i < input.size();) {
        auto c = static_cast<unsigned char>(input[i++]);
        uint32_t cp = c;
        int n = 0;
        if (c >= 0xc2 && c <= 0xdf) { cp = c & 31; n = 1; }
        else if (c >= 0xe0 && c <= 0xef) { cp = c & 15; n = 2; }
        else if (c >= 0xf0 && c <= 0xf4) { cp = c & 7; n = 3; }
        else if (c >= 0x80) return false;
        if (i + n > input.size()) return false;
        for (int j = 0; j < n; ++j) {
            auto next = static_cast<unsigned char>(input[i++]);
            if ((next & 0xc0) != 0x80) return false;
            cp = (cp << 6) | (next & 63);
        }
        if ((n == 1 && cp < 0x80) || (n == 2 && cp < 0x800) ||
            (n == 3 && cp < 0x10000) || (cp >= 0xd800 && cp <= 0xdfff) || cp > 0x10ffff)
            return false;
        if (cp <= 0xffff) output.push_back(static_cast<char16_t>(cp));
        else { cp -= 0x10000; output.push_back(0xd800 + (cp >> 10)); output.push_back(0xdc00 + (cp & 1023)); }
    }
    return true;
}

bool Snapshot::canReusePresentation(const Snapshot& previous) const {
    return !handled && commit.empty() && gate == Ready && previous.gate == Ready &&
        generation == previous.generation && optionsRevision == previous.optionsRevision &&
        tabsRevision == previous.tabsRevision &&
        strokeSequence == previous.strokeSequence && strokeAvailable == previous.strokeAvailable &&
        strokeTruncated == previous.strokeTruncated && strokeEpoch == previous.strokeEpoch &&
        ascii == previous.ascii && page == previous.page && lastPage == previous.lastPage &&
        cursor == previous.cursor && highlighted == previous.highlighted &&
        preedit == previous.preedit && schema == previous.schema && schemaName == previous.schemaName &&
        preview == previous.preview && candidates == previous.candidates && comments == previous.comments &&
        tabs == previous.tabs && labels == previous.labels;
}
bool Snapshot::canCachePresentation() const {
    if (gate != Ready) return false;
    constexpr size_t maxBytes = 64 * 1024, maxStrings = 1024;
    size_t bytes = 0, strings = 0;
    auto fits = [&](const std::string& text) {
        if (text.size() > maxBytes - bytes) return false;
        bytes += text.size();
        return true;
    };
    for (const auto* text : {&commit, &preedit, &schema, &schemaName, &preview, &strokeSequence})
        if (!fits(*text)) return false;
    for (const auto* values : {&candidates, &comments, &tabs, &labels}) {
        if (values->size() > maxStrings - strings) return false;
        strings += values->size();
        for (const auto& text : *values) if (!fits(text)) return false;
    }
    return true;
}

Engine::Engine(RimeApi* api, EngineLog log) : api_(api), log_(log), owner_(std::this_thread::get_id()) {}
void Engine::configureLog(bool enable) {
#ifdef DIRECT_RIME_HAS_LOG_HANDLER
    if (!log_.setHandler || !log_.write) return;
    if (!enable) {
        log_.setHandler(nullptr, nullptr);
        return;
    }
    log_.setHandler([](void* context, RimeLogLevel level, const char*, int, const char* message) {
        const auto& engine = *static_cast<Engine*>(context);
        if (engine.sessionNoLearning_.load()) {
            if (level != RIME_LOG_FATAL) return;
            message = "Fatal engine error during private input";
        }
        engine.log_.write(level, message ? message : "");
    }, this);
#else
    (void)enable;
    (void)log_;
#endif
}
void Engine::owner() const {
    if (owner_ != std::this_thread::get_id()) throw std::logic_error("librime thread owner violated");
}
void Engine::notification(void* context, RimeSessionId, const char* type, const char* value) {
    // librime can call this from its maintenance thread. Do not touch JNI/session state.
    auto* engine = static_cast<Engine*>(context);
    if (std::strcmp(type, "schema") == 0 || std::strcmp(type, "option") == 0)
        ++engine->optionsRevision_;
    if (std::strcmp(type, "option") == 0) {
        // The notification is emitted before Switcher writes the shared user ConfigData.
        // Record only the name here; the owner thread compares memory after the outer
        // key/action so schema resets and runtime-only switches are not saved.
        try {
            std::string option(value);
            if (!option.empty() && option[0] == '!') option.erase(0, 1);
            if (!option.empty()) {
                std::lock_guard<std::mutex> lock(engine->optionNotificationMutex_);
                engine->pendingOptionNotifications_.insert(std::move(option));
            }
        } catch (...) {
            // A C notification callback cannot propagate exceptions through librime.
        }
    }
    if (std::strcmp(type, "deploy") == 0) {
        auto* engine = static_cast<Engine*>(context);
        const bool failure = std::strcmp(value, "failure") == 0;
        const bool success = std::strcmp(value, "success") == 0;
        const bool start = std::strcmp(value, "start") == 0;
        if (failure || success || start) engine->deployFailed_.store(failure);
        if (engine->syncResult_.load() != SyncResult::Idle) {
            if (failure) {
                engine->syncResult_.store(SyncResult::Failed);
            } else if (success) {
                auto expected = SyncResult::Waiting;
                engine->syncResult_.compare_exchange_strong(expected, SyncResult::Succeeded);
            } else if (start) {
                // A subsequent batch needs its own terminal notification, but
                // an earlier failure remains sticky for this whole operation.
                auto expected = SyncResult::Succeeded;
                engine->syncResult_.compare_exchange_strong(expected, SyncResult::Waiting);
            }
        }
    }
}
void Engine::start(const std::string& shared, const std::string& user,
                   const std::string& version, bool fullCheck, int minLogLevel) {
    Trace trace("rime.direct.initialize");
    owner();
    if (started_) throw std::logic_error("engine already started");
    shared_ = shared; user_ = user; version_ = version;
    minLogLevel_ = std::clamp(minLogLevel, 0, 3);
    initialize(fullCheck);
    acceptUsableDeployment();
    if (fullCheck && deployFailed_.load()) {
        stop();
        throw std::runtime_error("部署失败，请检查方案文件后重新部署");
    }
}
void Engine::initialize(bool fullCheck) {
    clearStroke();
    strokeSuppressedReleases_.clear();
    strokeDictionary_.load((std::filesystem::path(shared_) / "stroke-filter.tsv").string());
    inputTypePreferences_.clear(); // Deployment/profile changes invalidate compiled selections.
    clearSaveOptionTracking();
    invalidateStatusCache();
    deployFailed_.store(false);
    deployDegraded_.store(false);
    if (fullCheck) {
        // Rime's compiler compares source mtimes with one-second resolution.
        // Explicit redeploy must also rebuild edits copied with unchanged times.
        // Invalidate only generated YAML with a corresponding source; retain
        // compiled-only schemes, dictionary/model binaries and all user DBs.
        namespace fs = std::filesystem;
        const auto build = fs::path(user_) / "build";
        if (fs::is_directory(build)) for (const auto& entry : fs::directory_iterator(build)) {
            if (entry.path().extension() != ".yaml" || !entry.is_regular_file()) continue;
            const auto name = entry.path().filename();
            if (fs::is_regular_file(fs::path(user_) / name) || fs::is_regular_file(fs::path(shared_) / name))
                fs::remove(entry.path()); // Unlink a symlink, never follow it to delete its target.
        }
    }
    RimeTraits traits{}; RIME_STRUCT_INIT(RimeTraits, traits);
    traits.shared_data_dir = shared_.c_str(); traits.user_data_dir = user_.c_str();
    traits.app_name = "rime.direct-android"; traits.distribution_name = "中州鹅";
    traits.distribution_code_name = "中州鹅"; traits.distribution_version = version_.c_str();
    // librime applies min_log_level in setup(), which runs once per process; a later start
    // cannot change it, so the developer switch takes effect after the app restarts.
    traits.log_dir = ""; traits.min_log_level = minLogLevel_;
    sessionNoLearning_ = false;
    configureLog(true);
    try {
        if (!setup_) { api_->setup(&traits); setup_ = true; }
        api_->initialize(&traits);
    } catch (...) {
        configureLog(false);
        throw;
    }
    started_ = true;
    saveOptionsLoaded_ = false; // a deployment can change switcher/save_options
    api_->set_notification_handler(notification, this);
    { Trace maintenance("rime.direct.startup_maintenance");
      const bool launched = api_->start_maintenance(fullCheck);
      api_->join_maintenance_thread();
      // A forced check returning false failed before the deploy thread started
      // (e.g. installation_update), so no failure notification will arrive.
      if (fullCheck && !launched) deployFailed_.store(true); }
}
void Engine::stop() {
    owner();
    clearStroke();
    strokeSuppressedReleases_.clear();
    inputTypePreferences_.clear();
    clearSaveOptionTracking();
    invalidateStatusCache();
    if (!started_) return;
    api_->join_maintenance_thread();
    if (session_) api_->destroy_session(session_);
    session_ = 0; active_ = false; sessionProgram_.clear(); tabs_.clear();
    api_->set_notification_handler(nullptr, nullptr);
    api_->finalize(); started_ = false;
    configureLog(false);
}
Gate Engine::gate(int64_t generation) const {
    if (generation != generation_) return Stale;
    if (!started_) return NoSession;
    if (api_->is_maintenance_mode()) return Maintenance;
    if (deployFailed_.load()) return DeployFailed;
    if (!active_ || !session_ || !api_->find_session(session_)) return NoSession;
    return Ready;
}
void Engine::clearSession() {
    clearStroke();
    strokeSuppressedReleases_.clear();
    invalidateStatusCache();
    if (!session_) return;
    // Never learn or deliver unfinished input from the previous editor.
    const bool sensitive = sessionNoLearning_.exchange(true);
    const bool alreadyPrivate = api_->get_option(session_, "private_mode");
    if (!alreadyPrivate) api_->set_option(session_, "private_mode", true);
    api_->set_option(session_, "_no_learning", true);
    api_->clear_composition(session_);
    if (RIME_API_AVAILABLE(api_, clear_tabs)) api_->clear_tabs(session_);
    RimeCommit commit{}; RIME_STRUCT_INIT(RimeCommit, commit);
    if (api_->get_commit(session_, &commit)) {
        ScopeExit cleanup([&] { api_->free_commit(&commit); });
    }
    tabs_.clear();
    if (!sensitive && !alreadyPrivate) api_->set_option(session_, "private_mode", false);
    sessionNoLearning_ = sensitive;
}
void Engine::bindSession(bool noLearning, bool reuse) {
    active_ = false;
    if (noLearning) sessionNoLearning_ = true;
    if (reuse) {
        Trace reuseTrace("rime.direct.reuse_session");
        clearSession(); ++sessionsReused_;
    } else {
        if (session_) { clearSession(); api_->destroy_session(session_); }
        session_ = 0;
        if (!schemas().empty()) {
            Trace createTrace("rime.direct.create_session");
            session_ = api_->create_session();
            if (session_) ++sessionsCreated_;
        }
    }
    if (!session_) return;
    // A normal editor may have its own private_mode switch or schema reset.
    // The host forces it only on a dedicated sensitive session.
    if (noLearning) api_->set_option(session_, "private_mode", true);
    api_->set_option(session_, "_no_learning", noLearning);
    sessionNoLearning_ = noLearning;
    api_->set_property(session_, "client_app", sessionProgram_.c_str());
    applyInputTypePreference();
    primeUserOptionCache();
    active_ = true;
    flushNotifiedSaveOptions();
}
Snapshot Engine::begin(int64_t generation, const std::string& program, bool noLearning,
                       bool reuseAcrossApps) {
    Trace trace("rime.direct.bind");
    owner();
    timing_.fill(0);
    if (generation <= generation_) { Snapshot s; s.generation = generation; s.gate = Stale; return s; }
    if (noLearning) sessionNoLearning_ = true;
    clearStroke();
    strokeSuppressedReleases_.clear();
    invalidateStatusCache();
    ++optionsRevision_;
    generation_ = generation; active_ = false;
    { CoreTrace core("rime.direct.bind_core", timing_);
      if (started_ && !api_->is_maintenance_mode() && !deployFailed_.load()) {
        // Lua components can retain private context beyond clear_composition.
        // Do not carry that runtime across sensitive fields in either direction.
        // Ordinary editors may share one session when requested; sensitive boundaries
        // still always reconstruct the native runtime in both directions.
        const bool sameEditorProgram = !program.empty() && program == sessionProgram_;
        const bool reuse = session_ && !noLearning && !sessionNoLearning_ &&
            (sameEditorProgram || reuseAcrossApps) && api_->find_session(session_);
        sessionProgram_ = program;
        bindSession(noLearning, reuse);
      } }
    return snapshot(generation);
}
Snapshot Engine::end(int64_t generation) {
    owner();
    if (generation == generation_) {
        clearStroke();
        strokeSuppressedReleases_.clear();
        invalidateStatusCache();
        Trace trace("rime.direct.end_binding");
        if (active_) { clearSession(); ++sessionsEnded_; }
        active_ = false;
    }
    return snapshot(generation);
}
std::vector<int64_t> Engine::sessionStats() const {
    owner(); return {sessionsCreated_, sessionsReused_, sessionsEnded_};
}
std::array<int64_t, 16> Engine::operationTiming() const { owner(); return timing_; }
Snapshot Engine::key(int64_t generation, int sym, int mask, bool release, bool statistics) {
    owner();
    timing_.fill(0);
    if (gate(generation) != Ready) return snapshot(generation);
    const auto inputStatistics = captureInputStatistics(statistics);
    // Check the root before suppressing releases: a stale filtered menu must be invalidated,
    // but a release must never be forwarded to the now-unfiltered schema as a side effect.
    if (!strokeSequence_.empty() && !strokeRootMatches()) {
        clearStroke();
        if (release) strokeSuppressedReleases_.erase(sym);
        else strokeSuppressedReleases_.insert(sym);
        return snapshot(generation, !release, inputStatistics);
    }
    if (release && strokeSuppressedReleases_.erase(sym))
        return snapshot(generation, false, inputStatistics);
    // A release-only schema binding cannot be resolved against the filtered view safely.
    if (release && !strokeSequence_.empty()) return snapshot(generation, false, inputStatistics);
    if (!release) {
        strokeSuppressedReleases_.erase(sym);
        if (strokeKey(sym, mask)) {
            strokeSuppressedReleases_.insert(sym);
            // Filtered selection still enters librime and may trigger Switcher's save_options.
            // Preserve the same post-operation flush as the ordinary process_key path.
            flushNotifiedSaveOptions();
            return snapshot(generation, true, inputStatistics);
        }
        // A fresh non-filter key starts a new root identity, even if its rendered text is equal.
        clearStroke();
    }
    const int states = rimeMask(mask, release);
    bool handled;
    { CoreTrace trace("rime.direct.process_key", timing_); handled = api_->process_key(session_, sym, states); }
    flushNotifiedSaveOptions();
    return snapshot(generation, handled, inputStatistics);
}
bool Engine::highlightLanded(size_t index, bool pageLocal) {
    if (!RIME_API_AVAILABLE(api_, get_context) || !RIME_API_AVAILABLE(api_, free_context)) return false;
    RimeContext context{}; RIME_STRUCT_INIT(RimeContext, context);
    if (!api_->get_context(session_, &context)) return false;
    ScopeExit cleanup([&] { api_->free_context(&context); });
    const auto& menu = context.menu;
    if (menu.page_no < 0 || menu.page_size <= 0 || menu.num_candidates <= 0 ||
        menu.num_candidates > menu.page_size || menu.highlighted_candidate_index < 0 ||
        menu.highlighted_candidate_index >= menu.num_candidates) return false;
    const auto pageSize = static_cast<size_t>(menu.page_size);
    const auto highlighted = static_cast<size_t>(menu.highlighted_candidate_index);
    // The highlighted slot alone cannot identify a global candidate on another page.
    return pageLocal ? highlighted == index :
        index / pageSize == static_cast<size_t>(menu.page_no) && highlighted == index % pageSize;
}
Snapshot Engine::action(int64_t generation, int64_t revision, int action, int index, const std::string& value, bool statistics) {
    Trace trace(action == 1 || action == 11 ? "rime.direct.select_candidate" : "rime.direct.action");
    owner();
    timing_.fill(0);
    if (gate(generation) != Ready) return snapshot(generation);
    if (revision != revision_) { Snapshot s; s.generation = generation; s.gate = Stale; return s; }
    // Editor policy changes must also apply when the filtered candidate menu is stale.
    if (action == 18) {
        const bool privateInput = index != 0;
        if (privateInput != sessionNoLearning_) {
            // Commit history and plugin state live longer than the composition.
            ++optionsRevision_;
            bindSession(privateInput, false);
        }
        return snapshot(generation);
    }
    const auto inputStatistics = captureInputStatistics(statistics);
    if (!strokeSequence_.empty() && !strokeRootMatches()) {
        clearStroke();
        return snapshot(generation, true, inputStatistics);
    }
    const bool filtered = !strokeSequence_.empty();
    const bool candidateAction = action == 1 || action == 5 || action == 11 || action == 12 || action == 14 || action == 15;
    std::optional<size_t> mapped;
    if (filtered && candidateAction) {
        mapped = strokeTarget(index, action == 1 || action == 5 || action == 14);
        if (!mapped) return snapshot(generation, true, inputStatistics);
    }
    // Read/expand, page navigation and stroke edits keep the same root composition.
    if (!candidateAction && action != 2 && action != 13 && action != 16 && action != 17 && !(filtered && action == 10))
        clearStroke();
    { CoreTrace core("rime.direct.action_core", timing_);
      switch (action) {
    case 0: api_->clear_composition(session_); break;
    case 1: case 11:
        if (filtered) {
            if (RIME_API_AVAILABLE(api_, select_candidate)) {
                clearStroke(); api_->select_candidate(session_, *mapped);
            }
        } else {
            clearStroke();
            if (index >= 0) {
                if (action == 1) api_->select_candidate_on_current_page(session_, index);
                else api_->select_candidate(session_, index);
            }
        }
        break;
    case 2:
        if (filtered) moveStrokePage(index < 0);
        else if (RIME_API_AVAILABLE(api_, change_page)) api_->change_page(session_, index < 0);
        break;
    case 3:
        api_->set_option(session_, "ascii_mode", false);
        if (api_->select_schema(session_, value.c_str())) applyInputTypePreference();
        break;
    case 4:
        if (index >= 0 && static_cast<size_t>(index) < tabs_.size() && RIME_API_AVAILABLE(api_, select_tab))
            api_->select_tab(session_, 0, tabs_[index].label.c_str(), tabs_[index].span);
        break;
    case 5: case 12:
        if (filtered) {
            if (RIME_API_AVAILABLE(api_, delete_candidate)) {
                clearStroke(); api_->delete_candidate(session_, *mapped);
            }
        } else {
            clearStroke();
            if (index >= 0 && action == 5 && RIME_API_AVAILABLE(api_, delete_candidate_on_current_page))
                api_->delete_candidate_on_current_page(session_, index);
            else if (index >= 0 && action == 12 && RIME_API_AVAILABLE(api_, delete_candidate))
                api_->delete_candidate(session_, index);
        }
        break;
    case 6: setOption("ascii_mode", !api_->get_option(session_, "ascii_mode")); break;
    case 7: if (RIME_API_AVAILABLE(api_, clear_tabs)) api_->clear_tabs(session_); break;
    case 8:
        if (value != "_no_learning" && (value != "private_mode" || !sessionNoLearning_)) {
            setOption(value, index != 0);
        }
        break;
    case 9: if (index >= 0 && RIME_API_AVAILABLE(api_, set_caret_pos)) api_->set_caret_pos(session_, index); break;
    case 10:
        if (filtered) selectStroke(strokeHighlight_, true);
        else api_->commit_composition(session_);
        break;
    case 13: break; // Read current output without moving the caret or recomposing.
    case 14: case 15: {
        // Always map BEFORE highlighting; the public menu has its own page/highlight afterwards.
        std::istringstream parsed(value);
        int sym = 0, mask = 0;
        if (index < 0 || !(parsed >> sym >> mask) || sym <= 0) break;
        const auto target = filtered ? *mapped : static_cast<size_t>(index);
        const bool pageLocal = !filtered && action == 14;
        if (pageLocal) {
            if (!RIME_API_AVAILABLE(api_, highlight_candidate_on_current_page)) break;
            clearStroke();
            api_->highlight_candidate_on_current_page(session_, target);
        } else {
            if (!RIME_API_AVAILABLE(api_, highlight_candidate)) break;
            if (!filtered) clearStroke();
            api_->highlight_candidate(session_, target);
        }
        // Already-highlighted returns false in Rime. Verify both the global landing and,
        // for a filtered target, its identity AFTER highlighting may have rebuilt the menu.
        const bool safeTarget = highlightLanded(target, pageLocal) &&
            (!filtered || strokeTarget(index, action == 14) == mapped);
        if (filtered) clearStroke();
        if (safeTarget) api_->process_key(session_, sym, rimeMask(mask, false));
        break;
    }
    case 16:
        if (strokeAvailable_ && value.size() == 1 && StrokeDictionary::validSequence(value) &&
            strokeSequence_.size() < StrokeDictionary::maxSequence) {
            strokeSequence_ += value;
            strokeViewDirty_ = true;
            strokePage_ = strokeHighlight_ = 0;
        }
        break;
    case 17:
        if (index == 0) clearStroke();
        else if (index == 1 && !strokeSequence_.empty()) {
            strokeSequence_.pop_back();
            strokeViewDirty_ = true;
            strokePage_ = strokeHighlight_ = 0;
        }
        break;
    default: throw std::invalid_argument("unknown direct Rime action");
      } }
    flushNotifiedSaveOptions();
    return snapshot(generation, action != 13, inputStatistics);
}
int64_t Engine::captureInputStatistics(bool requested) const {
    if (!requested || sessionNoLearning_ || !RIME_API_AVAILABLE(api_, get_input)) return -1;
    const char* text;
    try { text = api_->get_input(session_); }
    catch (const std::exception&) { return -1; } // Optional observation must not reject the real operation.
    if (!text) return 0;
    const bool command = *text == '/';
    const auto* cursor = reinterpret_cast<const unsigned char*>(text);
    int64_t units = 0;
    // Count standard UTF-8 directly, without copying a string or allocating UTF-16.
    // Like jni::string, a malformed sequence represents one replacement character.
    constexpr int64_t replacement = 1LL << 1;
    while (*cursor) {
        const auto lead = *cursor++;
        uint32_t cp = lead;
        int continuation = 0;
        if (lead >= 0xc2 && lead <= 0xdf) { cp = lead & 31; continuation = 1; }
        else if (lead >= 0xe0 && lead <= 0xef) { cp = lead & 15; continuation = 2; }
        else if (lead >= 0xf0 && lead <= 0xf4) { cp = lead & 7; continuation = 3; }
        else if (lead >= 0x80) return replacement;
        for (int i = 0; i < continuation; ++i) {
            const auto next = *cursor++;
            if ((next & 0xc0) != 0x80) return replacement;
            cp = (cp << 6) | (next & 63);
        }
        if ((continuation == 1 && cp < 0x80) || (continuation == 2 && cp < 0x800) ||
            (continuation == 3 && cp < 0x10000) || (cp >= 0xd800 && cp <= 0xdfff) || cp > 0x10ffff)
            return replacement;
        units += cp > 0xffff ? 2 : 1;
        // Consumers add the commit-trigger key to this length using an Int.
        if (units >= std::numeric_limits<int>::max()) return -1;
    }
    return (units << 1) | (command ? 1 : 0);
}
std::optional<RawInput> Engine::rawInput(int64_t generation, int64_t revision) {
    owner();
    if (gate(generation) != Ready || revision != revision_ ||
        !RIME_API_AVAILABLE(api_, get_input) || !RIME_API_AVAILABLE(api_, get_caret_pos)) return std::nullopt;
    auto text = safe(api_->get_input(session_));
    const auto caret = api_->get_caret_pos(session_);
    if (caret > text.size() || text.size() > static_cast<size_t>(std::numeric_limits<int>::max())) return std::nullopt;
    return RawInput{std::move(text), static_cast<int>(caret)};
}
void Engine::invalidateStatusCache() { statusCache_.reset(); }
void Engine::readStatus(Snapshot& result) {
    struct StatusFields { std::string schema, schemaName; bool ascii = false; };
    auto apply = [&](const auto& value) {
        result.schema = value.schema;
        result.schemaName = value.schemaName;
        result.ascii = value.ascii;
    };
    auto clearResult = [&] {
        result.schema.clear();
        result.schemaName.clear();
        result.ascii = false;
    };

    const auto observed = optionsRevision_.load();
    if (statusCache_ && statusCache_->generation == result.generation &&
        statusCache_->session == session_ && statusCache_->optionsRevision == observed) {
        apply(*statusCache_);
        if (optionsRevision_.load() == observed) return;
    }

    // Never let a failed or unstable refresh fall back to fields from an older
    // editor or option revision. A later snapshot will retry the native API.
    invalidateStatusCache();
    clearResult();
    for (int attempt = 0; attempt < 2; ++attempt) {
        const auto before = optionsRevision_.load();
        RimeStatus status{}; RIME_STRUCT_INIT(RimeStatus, status);
        bool read;
        { Trace trace("rime.direct.get_status"); read = api_->get_status(session_, &status); }
        if (!read) return;
        StatusFields fresh;
        {
            ScopeExit cleanup([&] { api_->free_status(&status); });
            fresh.schema = safe(status.schema_id);
            fresh.schemaName = safe(status.schema_name);
            fresh.ascii = status.is_ascii_mode;
        }
        const auto after = optionsRevision_.load();
        if (before == after) {
            apply(fresh);
            constexpr size_t maxBytes = 64 * 1024;
            if (fresh.schema.size() <= maxBytes && fresh.schemaName.size() <= maxBytes - fresh.schema.size()) {
                statusCache_ = StatusCache{result.generation, session_, after,
                    std::move(fresh.schema), std::move(fresh.schemaName), fresh.ascii};
            }
            return;
        }
        if (attempt == 1) {
            // Continuous notifications cannot be made atomic here. Return the
            // last fresh fields, but deliberately leave the cache invalid.
            apply(fresh);
        }
    }
}
Snapshot Engine::snapshot(int64_t generation, bool handled, int64_t inputStatistics) {
    Trace trace("rime.direct.snapshot");
    Snapshot s; s.generation = generation; s.revision = revision_; s.handled = handled; s.gate = gate(generation);
    if (s.gate == Stale) return s;
    s.revision = ++revision_;
    if (s.gate != Ready) {
        invalidateStatusCache();
        if (strokeRoot_ || !strokeSequence_.empty() || strokeAvailable_) clearStroke();
        s.strokeEpoch = strokeEpoch_;
        return s; // Gated keys are always swallowed, including release.
    }
    // A schema switch can reset options inside process_key as well as select_schema.
    if (sessionNoLearning_) {
        if (!api_->get_option(session_, "private_mode")) api_->set_option(session_, "private_mode", true);
        if (!api_->get_option(session_, "_no_learning")) api_->set_option(session_, "_no_learning", true);
    }
    s.inputStatistics = inputStatistics;
    RimeCommit commit{}; RIME_STRUCT_INIT(RimeCommit, commit);
    { TimedTrace trace("rime.direct.read_commit", timing_[1]);
      if (api_->get_commit(session_, &commit)) {
        ScopeExit cleanup([&] { api_->free_commit(&commit); });
        s.commit = safe(commit.text);
      } }
    if (!s.commit.empty()) clearStroke();
    int menuPageSize = 0;
    std::string menuSelectKeys;
    bool contextAvailable = false;
    RimeContext context{}; RIME_STRUCT_INIT(RimeContext, context);
    { TimedTrace trace("rime.direct.read_context", timing_[2]);
      if (api_->get_context(session_, &context)) {
        contextAvailable = true;
        menuPageSize = context.menu.page_size;
        menuSelectKeys = safe(context.menu.select_keys);
        ScopeExit cleanup([&] { api_->free_context(&context); });
        s.preedit = safe(context.composition.preedit); s.cursor = context.composition.cursor_pos;
        s.highlighted = context.menu.highlighted_candidate_index;
        s.preview = safe(context.commit_text_preview);
        s.page = context.menu.page_no; s.lastPage = context.menu.is_last_page;
        const auto keys = safe(context.menu.select_keys);
        s.labels.reserve(context.menu.num_candidates);
        s.candidates.reserve(context.menu.num_candidates);
        s.comments.reserve(context.menu.num_candidates);
        for (int i = 0; i < context.menu.num_candidates; ++i) {
            s.labels.push_back(RIME_STRUCT_HAS_MEMBER(context, context.select_labels) && context.select_labels
                ? safe(context.select_labels[i]) + " "
                : i < static_cast<int>(keys.size()) ? keys.substr(i, 1) + " " : std::to_string((i + 1) % 10) + " ");
            s.candidates.push_back(safe(context.menu.candidates[i].text));
            s.comments.push_back(safe(context.menu.candidates[i].comment));
        }
      } }
    std::vector<Tab> nextTabs;
    { TimedTrace tabsTrace("rime.direct.read_input_tabs", timing_[4]);
      if (RIME_API_AVAILABLE(api_, get_input_tabs) && RIME_API_AVAILABLE(api_, free_input_tabs)) {
          char** labels = nullptr; size_t* spans = nullptr; int* sources = nullptr; size_t count = 0;
          if (api_->get_input_tabs(session_, 0, &labels, &spans, &sources, &count)) {
              ScopeExit cleanup([&] { api_->free_input_tabs(labels, spans, sources, count); });
              std::u16string decoded;
              for (size_t i = 0; i < count; ++i) {
                  auto label = safe(labels[i]);
                  if (label.empty() || !utf16(label, decoded)) continue;
                  nextTabs.push_back({label, spans[i]}); s.tabs.push_back(label);
              }
            }
      } }
    if (nextTabs != tabs_) {
        tabs_ = std::move(nextTabs);
        ++tabsRevision_;
    }
    s.tabsRevision = tabsRevision_;
    { TimedTrace statusTrace("rime.direct.read_status", timing_[3]); readStatus(s); }
    s.optionsRevision = optionsRevision_.load();
    const bool strokeCapable = strokeDictionary_.available() &&
        RIME_API_AVAILABLE(api_, candidate_list_from_index) && RIME_API_AVAILABLE(api_, candidate_list_next) &&
        RIME_API_AVAILABLE(api_, candidate_list_end) && RIME_API_AVAILABLE(api_, select_candidate) &&
        RIME_API_AVAILABLE(api_, get_input) && RIME_API_AVAILABLE(api_, get_caret_pos);
    if (strokeCapable) {
        std::string input;
        size_t caret = 0;
        bool inputReadable = false;
        try {
            const char* raw = api_->get_input(session_);
            if (raw) { input = raw; caret = api_->get_caret_pos(session_); inputReadable = caret <= input.size(); }
        } catch (...) { /* Optional filtering must not make ordinary typing fail. */ }
        auto root = s;
        root.handled = false;
        root.commit.clear();
        const bool changed = strokeRoot_ && (!root.canReusePresentation(*strokeRoot_) ||
            input != strokeRootInput_ || caret != strokeRootCaret_ ||
            std::clamp(menuPageSize, 1, 256) != strokePageSize_ ||
            menuSelectKeys != strokeSelectKeys_);
        if (changed) clearStroke();
        // No stroke labels enter tabs_; All/character-mode options remain the engine's own options.
        strokeAvailable_ = inputReadable && !input.empty() && input.front() != '/' &&
            contextAvailable && !s.ascii && !s.schema.empty() && !s.preedit.empty() &&
            menuPageSize > 0 && menuPageSize <= 256 && !s.candidates.empty();
        if (!strokeAvailable_ && !strokeSequence_.empty()) clearStroke();
        strokeRoot_ = std::move(root);
        strokeRootInput_ = std::move(input);
        strokeRootCaret_ = caret;
    } else {
        if (strokeRoot_ || !strokeSequence_.empty() || strokeAvailable_) clearStroke();
        strokeAvailable_ = false;
    }
    presentStroke(s, menuPageSize, menuSelectKeys);
    return s;
}
bool Engine::deploy() {
    owner();
    // A failed forced initialization may already have finalized the runtime.
    // Keep deployment retryable after the user fixes the files/permissions.
    if (shared_.empty() || user_.empty()) return false;
    // Recreating only the session retains Lua require()'s module cache and
    // component-held config. Finalize unloads those modules and flushes DBs;
    // setup/logging remains process-wide and must not be run a second time.
    stop();
    initialize(true);
    acceptUsableDeployment();
    return !deployFailed_.load();
}
bool Engine::deploymentDegraded() const {
    return deployDegraded_.load();
}
bool Engine::deploymentUsable() {
    // Foxy only checks that build/default.yaml exists. That is necessary but not enough: a
    // workspace whose active schema has no compiled YAML cannot serve input either, so a
    // failed task is downgraded to a warning only when both the workspace manifest and the
    // first (initially active) schema's compiled output are present and non-empty.
    std::error_code ec;
    const auto build = std::filesystem::path(user_) / "build";
    if (!std::filesystem::is_regular_file(build / "default.yaml", ec)) return false;
    if (!api_ || !started_ || api_->is_maintenance_mode()) return false;
    RimeSchemaList list{};
    if (!api_->get_schema_list(&list)) return false;
    ScopeExit cleanup([&] { api_->free_schema_list(&list); });
    if (list.size == 0) return false;
    // The active schema is not necessarily the first entry: librime restores the previously
    // selected schema (unless fixed ordering is enabled). Inspect the same one a new session
    // would activate so a usable schema is not rejected because an unused sibling is partial.
    const auto schema = currentSchema();
    // Never join a schema id containing separators or traversal segments to the build path.
    if (schema.empty() || schema == "." || schema == ".." ||
        schema.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-") != std::string::npos)
        return false;
    const auto compiled = build / (schema + ".schema.yaml");
    if (!std::filesystem::is_regular_file(compiled, ec) ||
        std::filesystem::file_size(compiled, ec) == 0) return false;
    // A compiled schema YAML appears before its dictionaries finish compiling. EVO can write
    // it and then fail on the dictionary unit, so also require the active schema's main
    // dictionary table, mirroring what the first keystroke needs.
    const bool configReadable = RIME_API_AVAILABLE(api_, schema_open) &&
        RIME_API_AVAILABLE(api_, config_get_string) && RIME_API_AVAILABLE(api_, config_close);
    if (!configReadable) return true;
    RimeConfig config{};
    if (!api_->schema_open(schema.c_str(), &config)) return false;
    ScopeExit close([&] { api_->config_close(&config); });
    std::string dict;
    if (!readConfigString(api_, &config, "translator/dictionary", dict) || !safeComponent(dict))
        return false;
    const auto table = build / (dict + ".table.bin");
    if (!std::filesystem::is_regular_file(table, ec) ||
        std::filesystem::file_size(table, ec) == 0) return false;
    // The compiler writes the table before the prism. A failure in the prism stage leaves a
    // non-empty table behind, but Dictionary::Load needs both. Resolve the same resource name
    // DictionaryComponent uses: translator/prism, translator/prisms, the input_types group,
    // and finally the qualified <dict>.<algebra-key> name.
    const bool prismResolvable = RIME_API_AVAILABLE(api_, config_begin_map) &&
        RIME_API_AVAILABLE(api_, config_begin_list) && RIME_API_AVAILABLE(api_, config_next) &&
        RIME_API_AVAILABLE(api_, config_end) && RIME_API_AVAILABLE(api_, config_list_size);
    if (prismResolvable) {
        PrismConfig prism;
        if (!prism.load(api_, &config, "translator")) return false;
        std::string prismName = prism.name;
        if (!prism.selections.empty()) {
            auto choice = prism.selections.front();
            if (prism.followsInputTypes) {
                InputTypesConfig types;
                if (!types.load(api_, &config)) return false;
                const std::string option = types.initialOption();
                const auto found = std::find_if(
                    prism.selections.begin(), prism.selections.end(),
                    [&](const InputTypesConfig::Selection& item) { return item.option == option; });
                if (found == prism.selections.end()) return false;
                choice = *found;
            }
            prismName = choice.name;
        }
        if (prismName.empty()) {
            prismName = dict;
            std::vector<std::string> algebra;
            if (readConfigMapKeys(api_, &config, "build/dictionaries/" + dict + "/algebra", algebra) &&
                !algebra.empty())
                prismName += "." + algebra.front();
        } else {
            prismName = resolvePrismName(api_, &config, build, dict, prismName);
        }
        if (!safeComponent(prismName)) return false;
        const auto compiledPrism = build / (prismName + ".prism.bin");
        return std::filesystem::is_regular_file(compiledPrism, ec) &&
               std::filesystem::file_size(compiledPrism, ec) > 0;
    }
    // Older imported engines expose no map/list iteration. Keep the previous conservative
    // check there instead of treating every scheme as usable.
    std::string prism = dict;
    auto appendType = [&](const char* key) -> int {
        std::string type;
        if (!readConfigString(api_, &config, key, type)) return 0;
        if (!safeComponent(type)) return -1;
        prism += "." + type;
        return 1;
    };
    const int resetType = appendType("input_types/reset");
    if (resetType < 0) return false;
    if (resetType == 0 && appendType("input_types/enabled/@0") < 0) return false;
    const auto compiledPrism = build / (prism + ".prism.bin");
    return std::filesystem::is_regular_file(compiledPrism, ec) &&
           std::filesystem::file_size(compiledPrism, ec) > 0;
}
void Engine::acceptUsableDeployment() {
    if (!deployFailed_.load() || !deploymentUsable()) return;
    // Keep the engine: a single failed dictionary unit must not make an otherwise usable
    // plan unusable. The warning state is queryable by the frontend for its UI.
    deployFailed_.store(false);
    deployDegraded_.store(true);
}
std::vector<std::string> Engine::schemas() {
    owner();
    std::vector<std::string> result;
    if (!started_ || api_->is_maintenance_mode()) return result;
    RimeSchemaList list{};
    if (api_->get_schema_list(&list)) {
        ScopeExit cleanup([&] { api_->free_schema_list(&list); });
        for (size_t i = 0; i < list.size; ++i) result.push_back(safe(list.list[i].schema_id));
    }
    return result;
}

std::vector<std::string> Engine::schemaEntries() {
    owner();
    std::vector<std::string> result;
    if (!started_ || api_->is_maintenance_mode()) return result;
    RimeSchemaList list{};
    if (api_->get_schema_list(&list)) {
        ScopeExit cleanup([&] { api_->free_schema_list(&list); });
        for (size_t i = 0; i < list.size; ++i) {
            result.push_back(safe(list.list[i].schema_id));
            result.push_back(safe(list.list[i].name));
        }
    }
    return result;
}
std::vector<std::string> Engine::prewarmAssets() {
    owner();
    std::vector<std::string> result;
    if (gate(generation_) != Ready) return result;
    char schema[1024]{};
    if (!api_->get_current_schema(session_, schema, sizeof(schema))) return result;
    RimeConfig config{};
    if (!api_->schema_open(schema, &config)) return result;
    ScopeExit cleanup([&] { api_->config_close(&config); });
    auto add = [&](const char* key, const char* directory, const char* extension) {
        auto name = safe(api_->config_get_cstring(&config, key));
        if (name.empty() || name == "." || name == ".." ||
            name.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-") != std::string::npos)
            return;
        result.push_back(directory + name + extension);
    };
    add("translator/dictionary", "build/", ".table.bin");
    add("grammar/language", "", ".gram");
    return result;
}

std::vector<std::string> Engine::sequenceKeys(bool evo) {
    owner();
    std::vector<std::string> result;
    if (gate(generation_) != Ready || !RIME_API_AVAILABLE(api_, get_current_schema) ||
        !RIME_API_AVAILABLE(api_, schema_open) || !RIME_API_AVAILABLE(api_, config_close) ||
        !RIME_API_AVAILABLE(api_, config_list_size) || !RIME_API_AVAILABLE(api_, config_get_cstring)) return result;
    char schema[1024]{};
    if (!api_->get_current_schema(session_, schema, sizeof(schema))) return result;
    RimeConfig config{};
    if (!api_->schema_open(schema, &config)) return result;
    ScopeExit cleanup([&] { api_->config_close(&config); });
    bool superSequence = false, editor = false;
    const auto processors = api_->config_list_size(&config, "engine/processors");
    for (size_t i = 0; i < processors; ++i) {
        const auto name = safe(api_->config_get_cstring(&config, ("engine/processors/@" + std::to_string(i)).c_str()));
        superSequence |= name.rfind("lua_processor@", 0) == 0 && name.find("super_sequence") != std::string::npos;
        const auto component = name.substr(0, name.find('@'));
        editor |= component == "express_editor" || component == "fluid_editor";
    }
    if (std::string(schema).rfind("wanxiang", 0) == 0 && superSequence) {
        // Same defaults as super_sequence.lua when the schema leaves a key unset.
        static constexpr const char* keys[][2] = {
            {"up", "Control+j"}, {"down", "Control+k"}, {"reset", "Control+l"}, {"pin", "Control+p"},
        };
        for (const auto& key : keys) {
            auto value = safe(api_->config_get_cstring(&config, (std::string("super_sequence/") + key[0]).c_str()));
            result.push_back(value.empty() ? key[1] : value);
        }
        return result;
    }
    if (!evo || !editor || !RIME_API_AVAILABLE(api_, config_begin_map) ||
        !RIME_API_AVAILABLE(api_, config_next) || !RIME_API_AVAILABLE(api_, config_end)) return result;
    RimeConfigIterator bindings{};
    if (!api_->config_begin_map(&bindings, &config, "editor/bindings")) return result;
    ScopeExit endBindings([&] { api_->config_end(&bindings); });
    while (api_->config_next(&bindings)) {
        const auto key = safe(bindings.key);
        if (result.empty()) result.emplace_back("evo-editor-bindings-v1");
        result.push_back(key);
        // Keep every raw declaration in iterator order, including noop/unknown actions.
        // A key containing a literal slash may not be readable through this C API path;
        // retain its key with an empty action so the frontend can still reject collisions.
        result.push_back(safe(api_->config_get_cstring(&config, ("editor/bindings/" + key).c_str())));
    }
    return result;
}

std::vector<std::string> Engine::options() {
    owner();
    std::vector<std::string> result;
    if (gate(generation_) != Ready) return result;
    char schema[1024]{};
    if (!api_->get_current_schema(session_, schema, sizeof(schema))) return result;
    RimeConfig config{};
    if (!api_->schema_open(schema, &config)) return result;
    ScopeExit cleanup([&] { api_->config_close(&config); });
    auto get = [&](const std::string& key) { return safe(api_->config_get_cstring(&config, key.c_str())); };
    for (size_t i = 0; i < api_->config_list_size(&config, "switches"); ++i) {
        auto prefix = "switches/@" + std::to_string(i);
        const auto states = api_->config_list_size(&config, (prefix + "/states").c_str());
        // A switch without states is intentionally hidden, as in fcitx5-rime.
        if (states <= 1) continue;
        auto name = get(prefix + "/name");
        auto group = std::to_string(i);
        if (!name.empty()) {
            if (states != 2) continue;
            auto state = api_->get_option(session_, name.c_str());
            auto current = get(prefix + "/states/@" + (state ? "1" : "0"));
            auto target = get(prefix + "/states/@" + (state ? "0" : "1"));
            result.insert(result.end(), {name, current + " → " + target, state ? "1" : "0", ""});
        } else {
            const auto count = api_->config_list_size(&config, (prefix + "/options").c_str());
            if (count != states) continue;
            for (size_t j = 0; j < count; ++j) {
                name = get(prefix + "/options/@" + std::to_string(j));
                if (name.empty()) continue;
                auto label = get(prefix + "/states/@" + std::to_string(j));
                result.insert(result.end(), {name, label.empty() ? name : label,
                    api_->get_option(session_, name.c_str()) ? "1" : "0", group});
            }
        }
    }
    return result;
}
void Engine::setOption(const std::string& option, bool value) {
    api_->set_option(session_, option.c_str(), value);
    if (saveableOption(option)) rememberOption(option, value);
}
void Engine::loadSaveOptions() {
    if (saveOptionsLoaded_) return;
    if (!RIME_API_AVAILABLE(api_, config_open) || !RIME_API_AVAILABLE(api_, config_list_size) ||
        !RIME_API_AVAILABLE(api_, config_get_cstring) || !RIME_API_AVAILABLE(api_, config_close)) return;
    // Switcher owns the .default schema, not the active input schema. Its
    // restore whitelist therefore comes only from the deployed default config.
    RimeConfig config{};
    if (!api_->config_open("default", &config)) return;
    ScopeExit cleanup([&] { api_->config_close(&config); });
    saveOptions_.clear();
    const auto count = api_->config_list_size(&config, "switcher/save_options");
    for (size_t i = 0; i < count; ++i) {
        auto name = safe(api_->config_get_cstring(&config, ("switcher/save_options/@" + std::to_string(i)).c_str()));
        if (!name.empty()) saveOptions_.insert(name);
    }
    saveOptionsLoaded_ = true;
}
bool Engine::saveableOption(const std::string& option) {
    // Only the options librime's own switcher persists are remembered; an option a
    // schema pins with `reset` keeps its declared default, exactly as upstream.
    if (option.empty() || option[0] == '_') return false;
    if (!started_ || !session_) return false;
    loadSaveOptions();
    return saveOptions_.count(option) != 0;
}
bool Engine::flushUserConfig(RimeConfig& config) {
    if (user_.empty()) return false;
    std::string yaml;
    if (!serializeConfigYaml(api_, &config, yaml)) {
        logSaveOptionFlushFailure("serialize");
        return false;
    }
    if (!writeFileAtomically(std::filesystem::path(user_) / "user.yaml", yaml)) {
        logSaveOptionFlushFailure("write");
        return false;
    }
    saveOptionFlushFailureLogged_ = false;
    return true;
}
void Engine::logSaveOptionFlushFailure(const char* stage) {
#ifdef __ANDROID__
    if (saveOptionFlushFailureLogged_) return;
    saveOptionFlushFailureLogged_ = true;
    __android_log_print(ANDROID_LOG_WARN, "DirectRime", "save_options flush failed during %s", stage);
#else
    (void)stage;
#endif
}
void Engine::clearSaveOptionTracking() {
    userOptionCacheLoaded_ = false;
    userOptionCache_.clear();
    saveOptionFlushFailureLogged_ = false;
    std::lock_guard<std::mutex> lock(optionNotificationMutex_);
    pendingOptionNotifications_.clear();
}
void Engine::primeUserOptionCache() {
    owner();
    if (userOptionCacheLoaded_) return;
    // Never re-prime from mutable memory after a failed flush: the cache is the last
    // known persisted state, not a mirror of the dirty in-memory ConfigData.
    userOptionCache_.clear();
    if (!RIME_API_AVAILABLE(api_, user_config_open) || !RIME_API_AVAILABLE(api_, config_get_bool) ||
        !RIME_API_AVAILABLE(api_, config_close)) return;
    loadSaveOptions();
    if (!saveOptionsLoaded_) return;
    RimeConfig config{};
    if (!api_->user_config_open("user", &config)) return;
    ScopeExit cleanup([&] { api_->config_close(&config); });
    for (const auto& option : saveOptions_) {
        Bool stored = false;
        if (api_->config_get_bool(&config, ("var/option/" + option).c_str(), &stored))
            userOptionCache_[option] = stored != 0;
        else
            userOptionCache_[option] = std::nullopt;
    }
    userOptionCacheLoaded_ = true;
}
void Engine::flushNotifiedSaveOptions() {
    owner();
    std::set<std::string> pending;
    {
        std::lock_guard<std::mutex> lock(optionNotificationMutex_);
        pending.swap(pendingOptionNotifications_);
    }
    if (pending.empty() || !session_) return;
    const auto requeue = [&](const std::set<std::string>& options) {
        if (options.empty()) return;
        std::lock_guard<std::mutex> lock(optionNotificationMutex_);
        pendingOptionNotifications_.insert(options.begin(), options.end());
    };
    const bool primedDuringCall = !userOptionCacheLoaded_;
    if (!userOptionCacheLoaded_) primeUserOptionCache();
    if (!userOptionCacheLoaded_) { requeue(pending); return; }
    if (!RIME_API_AVAILABLE(api_, user_config_open) || !RIME_API_AVAILABLE(api_, config_get_bool) ||
        !RIME_API_AVAILABLE(api_, config_close)) { requeue(pending); return; }
    RimeConfig config{};
    if (!api_->user_config_open("user", &config)) { requeue(pending); return; }
    ScopeExit cleanup([&] { api_->config_close(&config); });
    std::set<std::string> changed;
    std::map<std::string, std::optional<bool>> currentValues;
    for (const auto& option : pending) {
        if (!saveableOption(option)) continue;
        Bool stored = false;
        std::optional<bool> current;
        if (api_->config_get_bool(&config, ("var/option/" + option).c_str(), &stored)) current = stored != 0;
        currentValues[option] = current;
        const auto remembered = userOptionCache_.find(option);
        const auto persisted = remembered == userOptionCache_.end() ? std::nullopt : remembered->second;
        // If the baseline could only be established now, it may already include a dirty
        // in-memory write. Converge once by treating this batch as changed; otherwise the
        // delayed prime would mistake that write for persisted state and drop it.
        if (persisted != current || primedDuringCall) changed.insert(option);
    }
    // Only a mutation of librime's in-memory user config justifies serializing it.
    // Context-only changes leave the cache unchanged, so they neither persist runtime
    // state nor rewrite user.yaml.
    if (changed.empty()) return;
    if (flushUserConfig(config)) {
        for (const auto& option : changed) userOptionCache_[option] = currentValues[option];
    } else {
        // When this call established the baseline from already-dirty memory, a failed write
        // must reset that baseline to unknown; otherwise the dirty value would compare equal
        // on retry and the requeued write would be consumed without ever reaching disk.
        if (primedDuringCall) {
            for (const auto& option : changed) userOptionCache_[option] = std::nullopt;
        }
        // A transient open/write failure must not erase the only evidence that the
        // in-memory preference is newer than user.yaml. Retry on the next input boundary.
        requeue(changed);
    }
}
void Engine::rememberOption(const std::string& option, bool value) {
    // librime restores config var/option/<name> when a session starts; without this
    // write the frontend's own toggle lives only in the session that set it.
    if (!RIME_API_AVAILABLE(api_, user_config_open) || !RIME_API_AVAILABLE(api_, config_set_bool) ||
        !RIME_API_AVAILABLE(api_, config_close)) return;
    RimeConfig config{};
    if (!api_->user_config_open("user", &config)) return;
    ScopeExit cleanup([&] { api_->config_close(&config); });
    if (!api_->config_set_bool(&config, ("var/option/" + option).c_str(), value)) return;
    // Closing this handle is not a save while a reused live session still holds librime's
    // shared user ConfigData. Persist through the public tree immediately; failures leave
    // the existing file untouched rather than replacing it with a partial interpretation.
    if (flushUserConfig(config)) {
        if (userOptionCacheLoaded_) userOptionCache_[option] = value;
        std::lock_guard<std::mutex> lock(optionNotificationMutex_);
        pendingOptionNotifications_.erase(option);
    } else {
        std::lock_guard<std::mutex> lock(optionNotificationMutex_);
        pendingOptionNotifications_.insert(option);
    }
}
namespace {
RimeLeversApi* levers(RimeApi* api) {
    if (!RIME_API_AVAILABLE(api, find_module)) return nullptr;
    auto* module = api->find_module("levers");
    auto* result = module && module->get_api ? reinterpret_cast<RimeLeversApi*>(module->get_api()) : nullptr;
    if (!result || !RIME_STRUCT_HAS_MEMBER(*result, result->select_schemas) ||
        !result->switcher_settings_init || !result->load_settings || !result->save_settings ||
        !result->select_schemas || !result->get_available_schema_list ||
        !result->get_selected_schema_list || !result->schema_list_destroy || !result->custom_settings_destroy) return nullptr;
    return result;
}
}
std::string Engine::schemaSelection() {
    owner();
    auto* api = started_ ? levers(api_) : nullptr;
    if (!api) return {};
    auto* settings = api->switcher_settings_init();
    if (!settings) return {};
    auto* custom = reinterpret_cast<RimeCustomSettings*>(settings);
    ScopeExit settingsCleanup([&] { api->custom_settings_destroy(custom); });
    api->load_settings(custom);
    RimeSchemaList available{}, selected{};
    std::vector<std::string> selectedIds;
    if (api->get_selected_schema_list(settings, &selected)) {
        ScopeExit selectedCleanup([&] { api->schema_list_destroy(&selected); });
        for (size_t i = 0; i < selected.size; ++i) selectedIds.push_back(safe(selected.list[i].schema_id));
    }
    std::ostringstream result;
    if (api->get_available_schema_list(settings, &available)) {
        ScopeExit availableCleanup([&] { api->schema_list_destroy(&available); });
        for (size_t i = 0; i < available.size; ++i) {
            auto id = safe(available.list[i].schema_id);
            auto enabled = std::find(selectedIds.begin(), selectedIds.end(), id) != selectedIds.end();
            if (i) result << '\n';
            result << (enabled ? '1' : '0') << '\t' << id << '\t' << safe(available.list[i].name);
        }
    }
    return result.str();
}
bool Engine::fixSchemaListOrder() {
    if (!api_ || !RIME_API_AVAILABLE(api_, config_open) ||
        !RIME_API_AVAILABLE(api_, config_get_bool) || !RIME_API_AVAILABLE(api_, config_close))
        return false;
    RimeConfig config{};
    if (!api_->config_open("default", &config)) return false;
    ScopeExit cleanup([&] { api_->config_close(&config); });
    Bool value = False;
    return api_->config_get_bool(&config, "switcher/fix_schema_list_order", &value) && value;
}
std::string Engine::currentSchema() {
    owner();
    if (started_ && !api_->is_maintenance_mode() && session_ && api_->find_session(session_) &&
        RIME_API_AVAILABLE(api_, get_current_schema)) {
        char schema[1024]{};
        if (api_->get_current_schema(session_, schema, sizeof(schema))) return safe(schema);
    }
    // Settings can be opened before any editor created a session. librime then restores
    // var/previously_selected_schema from user.yaml; only when that is absent does it activate
    // the first schema of schema_list.
    if (!started_ || api_->is_maintenance_mode()) return {};
    RimeSchemaList list{};
    if (!api_->get_schema_list(&list)) return {};
    ScopeExit cleanup([&] { api_->free_schema_list(&list); });
    if (list.size == 0) return {};
    // With fixed ordering librime ignores var/previously_selected_schema and activates the
    // first entry, so reporting the stored preference would disagree with the next session.
    if (fixSchemaListOrder()) return safe(list.list[0].schema_id);
    std::string preferred;
    // Delegate YAML syntax and the var/ path to the same config API used by librime.
    // A compatible engine without this optional API safely falls back to schema_list.
    if (RIME_API_AVAILABLE(api_, user_config_open) && RIME_API_AVAILABLE(api_, config_get_string) &&
        RIME_API_AVAILABLE(api_, config_close)) {
        RimeConfig config{};
        if (api_->user_config_open("user", &config)) {
            ScopeExit configCleanup([&] { api_->config_close(&config); });
            readConfigString(api_, &config, "var/previously_selected_schema", preferred);
        }
    }
    for (size_t i = 0; i < list.size; ++i) {
        const auto id = safe(list.list[i].schema_id);
        if (!preferred.empty() && id == preferred) return id;
    }
    return safe(list.list[0].schema_id);
}
std::vector<std::string> Engine::inputTypeState(const std::string& schema, bool evo) {
    owner();
    if (!evo || !started_ || api_->is_maintenance_mode() || deployFailed_.load() ||
        !safeComponent(schema) || !RIME_API_AVAILABLE(api_, schema_open) ||
        !RIME_API_AVAILABLE(api_, config_close) || !RIME_API_AVAILABLE(api_, config_get_string) ||
        !RIME_API_AVAILABLE(api_, config_begin_map) || !RIME_API_AVAILABLE(api_, config_begin_list) ||
        !RIME_API_AVAILABLE(api_, config_next) || !RIME_API_AVAILABLE(api_, config_end) ||
        !RIME_API_AVAILABLE(api_, config_list_size) || !RIME_API_AVAILABLE(api_, get_current_schema) ||
        !RIME_API_AVAILABLE(api_, set_option) || !RIME_API_AVAILABLE(api_, get_option)) return {};
    const auto deployed = schemas();
    if (!containsKey(deployed, schema)) return {};
    RimeConfig config{};
    if (!api_->schema_open(schema.c_str(), &config)) return {};
    ScopeExit cleanup([&] { api_->config_close(&config); });
    InputTypesConfig types;
    PrismConfig prism;
    // A declared block alone does not establish runtime support. The compiled translator
    // must actually use the EVO input-types prism selector in this authorized engine slot.
    if (!types.load(api_, &config) || types.enabled.empty() ||
        !prism.load(api_, &config, "translator") || !prism.followsInputTypes) return {};
    std::string dictionary;
    if (!readConfigString(api_, &config, "translator/dictionary", dictionary) ||
        !safeComponent(dictionary)) return {};
    auto directory = [](void (*modern)(char*, size_t), const char* (*legacy)(),
                        const std::filesystem::path& fallback) {
        char value[4096]{};
        if (modern) { modern(value, sizeof(value)); value[sizeof(value) - 1] = 0; }
        else if (legacy) {
            const auto path = std::filesystem::path(safe(legacy()));
            return path.empty() ? fallback : path;
        }
        return value[0] ? std::filesystem::path(value) : fallback;
    };
    const std::vector<std::filesystem::path> roots{
        directory(RIME_API_AVAILABLE(api_, get_staging_dir_s) ? api_->get_staging_dir_s : nullptr,
                  RIME_API_AVAILABLE(api_, get_staging_dir) ? api_->get_staging_dir : nullptr,
                  std::filesystem::path(user_) / "build"),
        directory(RIME_API_AVAILABLE(api_, get_prebuilt_data_dir_s) ? api_->get_prebuilt_data_dir_s : nullptr,
                  RIME_API_AVAILABLE(api_, get_prebuilt_data_dir) ? api_->get_prebuilt_data_dir : nullptr,
                  std::filesystem::path(shared_) / "build")
    };
    if (!nonEmptyResource(deployedResourcePath(roots, dictionary + ".table.bin"))) return {};
    std::vector<InputTypesConfig::Selection> available;
    for (const auto& item : types.enabled) {
        if (!safeComponent(item.option) || !safeComponent(item.name)) continue;
        const auto name = resolvePrismName(api_, &config, roots, dictionary, item.name);
        if (safeComponent(name) && nonEmptyResource(deployedResourcePath(roots, name + ".prism.bin")))
            available.push_back(item);
    }
    if (available.empty()) return {};
    std::string selected;
    if (session_ && api_->find_session(session_)) {
        char running[1024]{};
        if (api_->get_current_schema(session_, running, sizeof(running)) && schema == running)
            for (const auto& item : available)
                if (api_->get_option(session_, item.option.c_str())) { selected = item.option; break; }
    }
    auto availableOption = [&](const std::string& option) {
        return std::any_of(available.begin(), available.end(), [&](const auto& item) { return item.option == option; });
    };
    const auto preference = inputTypePreferences_.find(schema);
    if (selected.empty() && preference != inputTypePreferences_.end() &&
        availableOption(preference->second)) selected = preference->second;
    if (selected.empty()) selected = availableOption(types.initialOption())
        ? types.initialOption() : available.front().option;
    std::vector<std::string> result{selected};
    for (const auto& item : available) result.push_back(item.option);
    return result;
}
bool Engine::selectInputType(const std::string& schema, const std::string& option, bool evo,
                             int64_t expectedGeneration) {
    owner();
    if (active_ && expectedGeneration >= 0 && expectedGeneration != generation_) return false;
    const auto state = inputTypeState(schema, evo);
    if (state.size() < 2 || std::find(state.begin() + 1, state.end(), option) == state.end()) return false;
    bool live = false;
    if (session_ && api_->find_session(session_)) {
        char running[1024]{};
        live = api_->get_current_schema(session_, running, sizeof(running)) && schema == running;
    }
    if (live) {
        clearStroke();
        // Even an unavailable prism option must turn off; filtering the menu must not make
        // a generic set_option(true)/get_option(true) pair look like an exclusive switch.
        RimeConfig config{};
        if (!api_->schema_open(schema.c_str(), &config)) return false;
        ScopeExit cleanup([&] { api_->config_close(&config); });
        InputTypesConfig types;
        if (!types.load(api_, &config)) return false;
        std::vector<std::string> liveOptions;
        for (const auto& item : types.enabled)
            if (safeComponent(item.option)) liveOptions.push_back(item.option);
        std::vector<bool> previous;
        for (const auto& item : liveOptions) previous.push_back(api_->get_option(session_, item.c_str()));
        auto restore = [&] {
            // Preserve the old live choice as well as the custom file on rejection.
            for (size_t i = 0; i < liveOptions.size(); ++i)
                if (!previous[i]) api_->set_option(session_, liveOptions[i].c_str(), false);
            for (size_t i = 0; i < liveOptions.size(); ++i)
                if (previous[i]) api_->set_option(session_, liveOptions[i].c_str(), true);
        };
        bool accepted = true;
        try {
            api_->set_option(session_, option.c_str(), true);
            for (const auto& item : liveOptions)
                accepted &= static_cast<bool>(api_->get_option(session_, item.c_str())) == (item == option);
        } catch (...) {
            try { restore(); } catch (...) { }
            throw;
        }
        if (!accepted) { restore(); return false; }
        invalidateStatusCache();
        ++optionsRevision_;
    }
    inputTypePreferences_[schema] = option;
    return true;
}
void Engine::applyInputTypePreference() {
    if (!session_ || !api_->find_session(session_)) return;
    char schema[1024]{};
    if (!RIME_API_AVAILABLE(api_, get_current_schema) ||
        !api_->get_current_schema(session_, schema, sizeof(schema))) return;
    const auto preference = inputTypePreferences_.find(schema);
    if (preference == inputTypePreferences_.end()) return;
    const auto option = preference->second;
    // Revalidate against the currently compiled schema. Only this preference is restored;
    // clearSession has already discarded the prior editor's composition and pending commit.
    if (!selectInputType(schema, option, true)) inputTypePreferences_.erase(schema);
}

bool Engine::selectSchemas(const std::vector<std::string>& ids) {
    owner();
    auto* api = started_ ? levers(api_) : nullptr;
    if (!api || ids.empty()) return false;
    auto* settings = api->switcher_settings_init();
    if (!settings) return false;
    auto* custom = reinterpret_cast<RimeCustomSettings*>(settings);
    ScopeExit cleanup([&] { api->custom_settings_destroy(custom); });
    api->load_settings(custom);
    std::vector<const char*> values;
    for (const auto& id : ids) values.push_back(id.c_str());
    const bool ok = api->select_schemas(settings, values.data(), values.size()) && api->save_settings(custom);
    if (ok) clearStroke();
    return ok;
}
bool Engine::sync() {
    owner();
    if (!started_ || api_->is_maintenance_mode()) return false;
    Trace trace("rime.direct.sync");
    try {
        // Session cleanup alone leaves Lua-owned Memory/LevelDB objects alive
        // until GC. Finalize releases plugin resources and flushes databases
        // before the maintenance worker opens them for backup/merge. Reuse the
        // process-wide setup and avoid a forced schema rebuild on every sync.
        stop();
        initialize(false);
        if (deployFailed_.load()) return false;
        syncResult_.store(SyncResult::Waiting);
        const bool launched = api_->sync_user_data();
        // RimeSyncUserData cleans up every native session before launching work.
        session_ = 0; active_ = false; sessionProgram_.clear(); tabs_.clear();
        api_->join_maintenance_thread();
        const bool succeeded = launched && syncResult_.load() == SyncResult::Succeeded;
        syncResult_.store(SyncResult::Idle);
        deployFailed_.store(!succeeded);
        return succeeded;
    } catch (...) {
        syncResult_.store(SyncResult::Idle);
        deployFailed_.store(true);
        active_ = false;
        throw;
    }
}

std::string Engine::syncDir() const {
    owner();
    if (!started_) throw std::logic_error("Rime is not started");
    if (RIME_API_AVAILABLE(api_, get_sync_dir_s)) {
        // The API has no returned-length value. A non-terminated full buffer means the path
        // exceeded our bound; fail instead of silently mirroring a truncated directory.
        std::vector<char> buffer(32 * 1024, '\0');
        api_->get_sync_dir_s(buffer.data(), buffer.size());
        if (buffer.back() != '\0') throw std::length_error("Rime sync directory path is too long");
        const std::string path(buffer.data());
        if (path.empty()) throw std::runtime_error("Rime returned an empty sync directory");
        return path;
    }
    // Older external engine builds may not provide the bounded API. The legacy getter still
    // reports the deployer's root; never fall back to user_data_dir/sync or the per-device ID.
    if (RIME_API_AVAILABLE(api_, get_sync_dir)) {
        const char* path = api_->get_sync_dir();
        if (path && *path) return path;
    }
    throw std::runtime_error("Rime engine does not expose its sync directory");
}

std::vector<std::string> Engine::candidates(int64_t generation, int offset, int limit) {
    Trace trace("rime.direct.read_candidates");
    owner();
    std::vector<std::string> result;
    if (gate(generation) != Ready || offset < 0 || limit <= 0 || limit > 256) return result;
    if (!strokeSequence_.empty()) {
        // Only snapshot() may change the published root identity; do not silently return raw items.
        if (!strokeAvailable_ || !strokeRootMatches()) return result;
        rebuildStrokeView();
        const auto start = std::min(static_cast<size_t>(offset), strokeView_.size());
        const auto end = std::min(start + static_cast<size_t>(limit), strokeView_.size());
        for (size_t i = start; i < end; ++i) {
            result.push_back(strokeView_[i].text);
            result.push_back(strokeView_[i].comment);
        }
        return result;
    }
    RimeCandidateListIterator iter{};
    if (!api_->candidate_list_from_index(session_, &iter, offset)) return result;
    bool canEnd = true;
    ScopeExit cleanup([&] { if (canEnd) api_->candidate_list_end(&iter); });
    for (int i = 0; i < limit; ++i) {
        // The pinned API deletes the previous text/comment before allocating
        // their replacements. If next() throws, its partially updated pointers
        // are not safe to close. Wrapper copies after a normal return are safe.
        canEnd = false;
        const bool hasCandidate = api_->candidate_list_next(&iter);
        canEnd = true;
        if (!hasCandidate) break;
        result.push_back(safe(iter.candidate.text)); result.push_back(safe(iter.candidate.comment));
    }
    return result;
}
}
