#include "engine.h"
#include <algorithm>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <initializer_list>
#include <random>
#include <stdexcept>

using namespace direct_rime;
#define STROKE_CHECK(condition) do { if (!(condition)) throw std::runtime_error("stroke: " #condition); } while (0)
namespace {
class StrokeFixtureDirectory {
public:
    explicit StrokeFixtureDirectory(bool data = true) {
        std::random_device random;
        for (int attempt = 0; attempt < 32; ++attempt) {
            auto path = std::filesystem::temp_directory_path() /
                ("direct-rime-stroke-" + std::to_string(random()) + "-" + std::to_string(random()));
            std::error_code error;
            if (std::filesystem::create_directory(path, error)) { path_ = std::move(path); break; }
        }
        if (path_.empty()) throw std::runtime_error("cannot allocate private stroke test directory");
        if (data) {
            std::ofstream file(path_ / "stroke-filter.tsv", std::ios::binary);
            file << "一\th\n二\thh\n十\ths\n中\tszh\n𠀀\thz\n一\tpn\n一\th\n"
                 << "多字\th\n坏\tx\n\th\n\xed\xa0\x80\th\n";
            if (!file) throw std::runtime_error("cannot write stroke fixture");
        }
    }
    ~StrokeFixtureDirectory() { std::error_code error; std::filesystem::remove_all(path_, error); }
    std::string path() const { return path_.string(); }
    std::string dictionary() const { return (path_ / "stroke-filter.tsv").string(); }
private:
    std::filesystem::path path_;
};
struct StrokeFake {
    bool maintenance = false, ascii = false, exists = true, highlightFails = false, noLearning = false;
    bool malformedIterator = false, throwIterator = false, reorderOnHighlight = false, failIteratorOpen = false;
    int created = 0, destroyed = 0, cleared = 0, clearedTabs = 0, freedCommits = 0;
    int caret = -1;
    int page = 0, pageSize = 2, highlight = 0, nextCalls = 0, iteratorEnds = 0, keys = 0;
    int changedPages = 0, rawCommits = 0, rawLocalSelections = 0, selected = -1, deleted = -1, edited = -1;
    std::string input, pendingCommit, schema = "stroke-test", selectKeys = "1234567890";
    std::vector<std::string> words{"中", "一二", "未知", "一", "二", "𠀀词", "十"};
    RimeNotificationHandler notify = nullptr;
    void* notifyContext = nullptr;
} sf;
RimeApi strokeApi() {
    RimeApi a{}; RIME_STRUCT_INIT(RimeApi, a);
    a.setup = [](RimeTraits*) {};
    a.initialize = [](RimeTraits*) {};
    a.finalize = [] {};
    a.set_notification_handler = [](RimeNotificationHandler notify, void* context) {
        sf.notify = notify; sf.notifyContext = context;
    };
    a.start_maintenance = [](Bool) -> Bool { return false; };
    a.join_maintenance_thread = [] {};
    a.is_maintenance_mode = []() -> Bool { return sf.maintenance; };
    a.create_session = []() -> RimeSessionId { ++sf.created; sf.input.clear(); return 1; };
    a.destroy_session = [](RimeSessionId) -> Bool { ++sf.destroyed; return true; };
    a.find_session = [](RimeSessionId) -> Bool { return sf.exists; };
    a.get_schema_list = [](RimeSchemaList* list) -> Bool {
        static RimeSchemaListItem item{const_cast<char*>("stroke-test"), const_cast<char*>("Stroke test"), nullptr};
        list->size = 1; list->list = &item; return true;
    };
    a.free_schema_list = [](RimeSchemaList*) {};
    a.set_option = [](RimeSessionId, const char* name, Bool value) {
        if (!std::strcmp(name, "ascii_mode")) sf.ascii = value;
        if (!std::strcmp(name, "_no_learning")) sf.noLearning = value;
        if (std::strcmp(name, "_no_learning") && sf.notify) sf.notify(sf.notifyContext, 1, "option", name);
    };
    a.get_option = [](RimeSessionId, const char* name) -> Bool {
        return !std::strcmp(name, "_no_learning") ? sf.noLearning : !std::strcmp(name, "ascii_mode") && sf.ascii;
    };
    a.set_property = [](RimeSessionId, const char*, const char*) {};
    a.get_input = [](RimeSessionId) -> const char* { return sf.input.c_str(); };
    a.get_caret_pos = [](RimeSessionId) -> size_t {
        return sf.caret < 0 ? sf.input.size() : static_cast<size_t>(sf.caret);
    };
    a.get_status = [](RimeSessionId, RimeStatus* status) -> Bool {
        status->schema_id = sf.schema.data(); status->schema_name = sf.schema.data();
        status->is_ascii_mode = sf.ascii; return true;
    };
    a.free_status = [](RimeStatus*) -> Bool { return true; };
    a.get_context = [](RimeSessionId, RimeContext* context) -> Bool {
        static RimeCandidate page[256]{};
        const auto first = std::min(static_cast<size_t>(sf.page * sf.pageSize), sf.words.size());
        const auto count = sf.input.empty() ? 0 : std::min(static_cast<size_t>(sf.pageSize), sf.words.size() - first);
        for (size_t i = 0; i < count; ++i) {
            page[i].text = sf.words[first + i].data(); page[i].comment = const_cast<char*>("note");
        }
        context->composition.preedit = sf.input.data();
        context->composition.cursor_pos = context->composition.length = static_cast<int>(sf.input.size());
        context->menu.candidates = page; context->menu.num_candidates = static_cast<int>(count);
        context->menu.page_size = sf.pageSize; context->menu.page_no = sf.page;
        context->menu.is_last_page = first + count >= sf.words.size();
        context->menu.highlighted_candidate_index = sf.highlight;
        context->menu.select_keys = sf.selectKeys.data();
        context->commit_text_preview = const_cast<char*>("unfiltered preview");
        return true;
    };
    a.free_context = [](RimeContext*) -> Bool { return true; };
    a.get_commit = [](RimeSessionId, RimeCommit* commit) -> Bool {
        if (sf.pendingCommit.empty()) return false;
        commit->text = sf.pendingCommit.data(); return true;
    };
    a.free_commit = [](RimeCommit*) -> Bool { ++sf.freedCommits; sf.pendingCommit.clear(); return true; };
    a.clear_composition = [](RimeSessionId) { ++sf.cleared; sf.input.clear(); };
    a.clear_tabs = [](RimeSessionId) -> Bool { ++sf.clearedTabs; return true; };
    a.commit_composition = [](RimeSessionId) -> Bool { ++sf.rawCommits; return true; };
    a.process_key = [](RimeSessionId, int sym, int mask) -> Bool {
        ++sf.keys;
        if (mask & (1 << 30)) return false;
        if (mask & (1 << 2)) { sf.edited = sf.page * sf.pageSize + sf.highlight; return true; }
        if (sym >= 'a' && sym <= 'z') sf.input += static_cast<char>(sym);
        return true;
    };
    a.select_candidate = [](RimeSessionId, size_t index) -> Bool {
        if (index >= sf.words.size()) return false;
        sf.selected = static_cast<int>(index); sf.pendingCommit = sf.words[index]; sf.input.clear(); return true;
    };
    a.select_candidate_on_current_page = [](RimeSessionId, size_t) -> Bool { ++sf.rawLocalSelections; return true; };
    a.delete_candidate = [](RimeSessionId, size_t index) -> Bool { sf.deleted = static_cast<int>(index); return true; };
    a.change_page = [](RimeSessionId, Bool) -> Bool { ++sf.changedPages; return true; };
    a.highlight_candidate = [](RimeSessionId, size_t index) -> Bool {
        if (sf.highlightFails || index >= sf.words.size()) return false;
        if (sf.reorderOnHighlight) sf.words[index] = "中";
        sf.page = static_cast<int>(index) / sf.pageSize; sf.highlight = static_cast<int>(index) % sf.pageSize; return true;
    };
    a.select_schema = [](RimeSessionId, const char* name) -> Bool {
        sf.schema = name;
        if (sf.notify) sf.notify(sf.notifyContext, 1, "schema", name);
        return true;
    };
    a.candidate_list_from_index = [](RimeSessionId, RimeCandidateListIterator* iter, int offset) -> Bool {
        iter->index = offset - 1; return !sf.failIteratorOpen && !sf.input.empty();
    };
    a.candidate_list_next = [](RimeCandidateListIterator* iter) -> Bool {
        ++sf.nextCalls;
        if (sf.throwIterator) throw std::runtime_error("iterator failed after replacing buffers");
        ++iter->index;
        if (iter->index >= static_cast<int>(sf.words.size())) return false;
        iter->candidate.text = sf.words[iter->index].data(); iter->candidate.comment = const_cast<char*>("note");
        if (sf.malformedIterator) ++iter->index;
        return true;
    };
    a.candidate_list_end = [](RimeCandidateListIterator*) { ++sf.iteratorEnds; };
    return a;
}
Snapshot compose(Engine& engine, int64_t generation = 1) {
    sf.page = sf.highlight = 0;
    sf.caret = -1;
    sf.input = "ni";
    return engine.key(generation, 'n', 0, false);
}
Snapshot append(Engine& engine, const Snapshot& previous, const std::string& code = "h") {
    return engine.action(previous.generation, previous.revision, 16, 0, code);
}
void testStrokeDictionary() {
    StrokeFixtureDirectory directory;
    StrokeDictionary dictionary;
    STROKE_CHECK(dictionary.load(directory.dictionary()));
    STROKE_CHECK(dictionary.matches("一二", "h") && dictionary.matches("一", "pn"));
    STROKE_CHECK(dictionary.matches("𠀀词", "hz") && !dictionary.matches("𠀀词", "hh"));
    STROKE_CHECK(!dictionary.matches("未知一", "h") && !dictionary.matches("多字", "h"));
    STROKE_CHECK(!dictionary.matches("\xed\xa0\x80", "h") && !dictionary.matches("坏", "h"));
    STROKE_CHECK(!dictionary.matches("一", "") && !dictionary.matches("一", "x"));
    STROKE_CHECK(!dictionary.load(directory.path() + "/missing.tsv") && !dictionary.available());
}
void testStrokeOrderEpochAndPaging() {
    sf = {}; auto api = strokeApi(); StrokeFixtureDirectory directory;
    Engine engine(&api); engine.start(directory.path(), directory.path());
    auto value = engine.begin(1, "editor");
    STROKE_CHECK(!value.strokeAvailable);
    value = compose(engine); const auto epoch = value.strokeEpoch;
    STROKE_CHECK(value.strokeAvailable);
    value = append(engine, value);
    STROKE_CHECK(value.strokeSequence == "h" && value.strokeEpoch == epoch && value.handled);
    STROKE_CHECK(value.candidates == std::vector<std::string>({"一二", "一"}));
    STROKE_CHECK(!value.lastPage && value.highlighted == 0 && value.preview.empty() && value.tabs.empty());
    STROKE_CHECK(engine.candidates(1, 0, 10) == std::vector<std::string>({
        "一二", "note", "一", "note", "二", "note", "𠀀词", "note", "十", "note"}));
    STROKE_CHECK(engine.candidates(1, 2, 1) == std::vector<std::string>({"二", "note"}));
    const auto scans = sf.nextCalls;
    const auto refresh = engine.action(1, value.revision, 13, 0, "");
    STROKE_CHECK(refresh.strokeEpoch == epoch && refresh.strokeSequence == "h" && sf.nextCalls == scans);
    value = engine.key(1, 'n', 0, true);
    STROKE_CHECK(value.strokeEpoch == epoch && value.strokeSequence == "h" && !value.handled);
    value = engine.action(1, value.revision, 2, 1, "");
    STROKE_CHECK(value.page == 1 && value.candidates == std::vector<std::string>({"二", "𠀀词"}));
    STROKE_CHECK(sf.changedPages == 0 && value.strokeEpoch == epoch);
    value = append(engine, value, "z");
    STROKE_CHECK(value.page == 0 && value.candidates == std::vector<std::string>({"𠀀词"}) && value.strokeEpoch == epoch);
    value = engine.action(1, value.revision, 17, 1, "");
    STROKE_CHECK(value.strokeSequence == "h" && value.strokeEpoch == epoch);
    value = engine.key(1, 0xff08, 0, false);
    STROKE_CHECK(value.strokeSequence.empty() && value.strokeEpoch == epoch && sf.input == "nin");
    value = engine.key(1, 0xff08, 0, true);
    STROKE_CHECK(value.strokeEpoch == epoch && !value.handled);
    value = append(engine, value);
    value = engine.action(1, value.revision, 17, 0, "");
    STROKE_CHECK(value.strokeSequence.empty() && value.strokeEpoch > epoch && value.handled);
    const auto clearedEpoch = value.strokeEpoch;
    value = append(engine, value, "bad");
    STROKE_CHECK(value.strokeSequence.empty() && value.strokeEpoch == clearedEpoch && value.handled);
    auto stale = engine.action(1, value.revision - 1, 16, 0, "h");
    STROKE_CHECK(stale.gate == Stale);
    engine.stop();
}
void testStrokeSelectionsAndDeletes() {
    sf = {}; auto api = strokeApi(); StrokeFixtureDirectory directory;
    Engine engine(&api); engine.start(directory.path(), directory.path()); engine.begin(1, "editor");
    auto value = append(engine, compose(engine));
    value = engine.action(1, value.revision, 1, 1, "");
    STROKE_CHECK(sf.selected == 3 && sf.rawLocalSelections == 0 && value.commit == "一" && value.strokeSequence.empty());
    value = append(engine, compose(engine));
    value = engine.action(1, value.revision, 11, 3, "");
    STROKE_CHECK(sf.selected == 5 && value.commit == "𠀀词");
    value = append(engine, compose(engine));
    value = engine.action(1, value.revision, 2, 1, "");
    value = engine.action(1, value.revision, 5, 1, "");
    STROKE_CHECK(sf.deleted == 5 && value.strokeSequence.empty());
    value = append(engine, compose(engine));
    value = engine.action(1, value.revision, 12, 4, "");
    STROKE_CHECK(sf.deleted == 6);
    value = append(engine, compose(engine));
    const auto selected = sf.selected;
    value = engine.action(1, value.revision, 1, 2, ""); // In bounds globally but not on this page.
    STROKE_CHECK(sf.selected == selected && value.strokeSequence == "h");
    value = engine.action(1, value.revision, 11, -1, "");
    STROKE_CHECK(sf.selected == selected && value.strokeSequence == "h");
    // Reordering behind the cached view cannot use its now-wrong real index.
    sf.words[1] = "中";
    value = engine.action(1, value.revision, 11, 0, "");
    STROKE_CHECK(sf.selected == selected && value.strokeSequence.empty());
    engine.stop();
}
void testStrokeKeySafetyAndEmptyView() {
    sf = {}; auto api = strokeApi(); StrokeFixtureDirectory directory;
    Engine engine(&api); engine.start(directory.path(), directory.path()); engine.begin(1, "editor");
    for (const int key : std::initializer_list<int>{' ', 0xff80, 0xff0d, 0xff8d, 0xff0a}) {
        auto value = append(engine, compose(engine));
        const auto keys = sf.keys;
        value = engine.key(1, key, 0, false);
        STROKE_CHECK(value.commit == "一二" && sf.selected == 1 && sf.keys == keys);
        const auto epoch = value.strokeEpoch;
        value = engine.key(1, key, 0, true);
        STROKE_CHECK(sf.keys == keys && value.strokeEpoch == epoch && value.commit.empty());
    }
    for (const int key : std::initializer_list<int>{'2', 0xffb2}) {
        auto value = append(engine, compose(engine));
        value = engine.key(1, key, 0, false);
        STROKE_CHECK(sf.selected == 3 && value.commit == "一");
    }
    auto value = append(engine, compose(engine));
    value = engine.key(1, 0xff56, 0, false);
    STROKE_CHECK(value.page == 1 && sf.changedPages == 0);
    value = engine.key(1, 0xff54, 0, false);
    STROKE_CHECK(value.highlighted == 1);
    value = engine.key(1, ' ', 0, false);
    STROKE_CHECK(value.commit == "𠀀词" && sf.selected == 5);
    value = append(engine, compose(engine), "n");
    const auto epoch = value.strokeEpoch;
    STROKE_CHECK(value.candidates.empty() && value.preedit == "nin" && value.strokeAvailable && value.lastPage);
    STROKE_CHECK(engine.candidates(1, 0, 10).empty());
    const auto selected = sf.selected, keys = sf.keys;
    for (const int key : std::initializer_list<int>{' ', '1', '0', 0xffb1, 0xffb0, 0xff0d, 0xff8d, 0xff55, 0xff56}) {
        value = engine.key(1, key, 0, false);
        STROKE_CHECK(value.commit.empty() && value.strokeSequence == "n" && sf.selected == selected && sf.keys == keys);
        value = engine.key(1, key, 0, true);
        STROKE_CHECK(sf.keys == keys && value.strokeEpoch == epoch);
    }
    value = engine.action(1, value.revision, 10, 0, "");
    STROKE_CHECK(sf.rawCommits == 0 && value.strokeSequence == "n");
    value = engine.key(1, 0xff08, 0, false);
    STROKE_CHECK(value.strokeSequence.empty() && value.strokeEpoch == epoch && value.preedit == "nin");
    value = append(engine, value);
    value = engine.key(1, 'a', 0, false);
    STROKE_CHECK(value.strokeSequence.empty() && value.strokeEpoch > epoch && value.preedit == "nina");
    value = append(engine, value);
    const auto beforeUnsafe = sf.keys;
    value = engine.key(1, 'x', 4, false); // Unknown schema shortcut: reject, never select raw highlight.
    STROKE_CHECK(sf.keys == beforeUnsafe && value.strokeSequence.empty());
    engine.stop();
}
void testStrokeSequenceAndMissingApis() {
    sf = {}; auto api = strokeApi(); StrokeFixtureDirectory directory;
    Engine engine(&api); engine.start(directory.path(), directory.path()); engine.begin(1, "editor");
    auto value = append(engine, compose(engine));
    value = engine.action(1, value.revision, 14, 1, "106 4");
    STROKE_CHECK(sf.edited == 3 && value.strokeSequence.empty());
    value = append(engine, compose(engine));
    value = engine.action(1, value.revision, 15, 3, "106 4");
    STROKE_CHECK(sf.edited == 5 && value.strokeSequence.empty());
    value = append(engine, compose(engine));
    sf.highlightFails = true;
    const auto keys = sf.keys;
    value = engine.action(1, value.revision, 15, 3, "106 4");
    STROKE_CHECK(sf.keys == keys);
    sf.highlightFails = false;
    value = append(engine, compose(engine));
    const auto complete = api;
    api.highlight_candidate = nullptr;
    value = engine.action(1, value.revision, 14, 1, "106 4");
    STROKE_CHECK(sf.keys == keys + 1 && value.strokeSequence == "h");
    api = complete;
    api.delete_candidate = nullptr;
    value = engine.action(1, value.revision, 5, 1, "");
    STROKE_CHECK(sf.deleted == -1 && value.strokeSequence == "h");
    api = complete;
    api.select_candidate = nullptr;
    value = engine.key(1, ' ', 0, false);
    STROKE_CHECK(sf.selected == -1 && sf.rawCommits == 0 && value.commit.empty());
    api = complete;
    value = compose(engine);
    api.candidate_list_from_index = nullptr;
    value = engine.action(1, value.revision, 13, 0, "");
    STROKE_CHECK(!value.strokeAvailable);
    engine.stop();
}
void testStrokeBoundedAndFailClosed() {
    sf = {}; auto api = strokeApi(); StrokeFixtureDirectory directory;
    Engine engine(&api); engine.start(directory.path(), directory.path()); engine.begin(1, "editor");
    sf.words.assign(2001, "一");
    auto value = compose(engine); sf.nextCalls = 0;
    value = append(engine, value);
    STROKE_CHECK(value.strokeTruncated && sf.nextCalls == 2001);
    STROKE_CHECK(engine.candidates(1, 1999, 2) == std::vector<std::string>({"一", "note"}));
    STROKE_CHECK(engine.candidates(1, 2000, 10).empty());
    value = engine.action(1, value.revision, 11, 2000, "");
    STROKE_CHECK(sf.selected == -1 && value.strokeSequence == "h");
    sf.words.resize(2000);
    value = append(engine, compose(engine));
    STROKE_CHECK(!value.strokeTruncated);
    value = engine.action(1, value.revision, 11, 1999, "");
    STROKE_CHECK(sf.selected == 1999);
    sf.malformedIterator = true;
    value = append(engine, compose(engine));
    STROKE_CHECK(value.candidates.empty() && value.strokeTruncated && value.strokeSequence == "h");
    value = engine.key(1, ' ', 0, false);
    STROKE_CHECK(value.commit.empty() && sf.selected == 1999);
    sf.malformedIterator = false;
    value = compose(engine);
    sf.throwIterator = true; const auto closed = sf.iteratorEnds;
    value = append(engine, value);
    STROKE_CHECK(value.candidates.empty() && value.strokeTruncated && sf.iteratorEnds == closed);
    sf.throwIterator = false;
    value = compose(engine); sf.failIteratorOpen = true;
    value = append(engine, value);
    STROKE_CHECK(value.candidates.empty() && value.strokeTruncated && value.strokeAvailable);
    value = engine.key(1, ' ', 0, false);
    STROKE_CHECK(value.commit.empty() && value.strokeSequence == "h" && sf.selected == 1999);
    engine.stop();
    sf = {}; auto noDataApi = strokeApi(); StrokeFixtureDirectory missing(false);
    Engine missingEngine(&noDataApi); missingEngine.start(missing.path(), missing.path()); missingEngine.begin(1, "editor");
    value = append(missingEngine, compose(missingEngine));
    STROKE_CHECK(!value.strokeAvailable && value.strokeSequence.empty() && value.handled);
    missingEngine.stop();
}
void testStrokeLifecycle() {
    sf = {}; auto api = strokeApi(); StrokeFixtureDirectory directory;
    Engine engine(&api); engine.start(directory.path(), directory.path()); engine.begin(1, "editor");
    auto value = append(engine, compose(engine)); auto epoch = value.strokeEpoch;
    value = engine.action(1, value.revision, 0, 0, "");
    STROKE_CHECK(value.strokeSequence.empty() && value.strokeEpoch > epoch && !value.strokeAvailable);
    value = append(engine, compose(engine)); epoch = value.strokeEpoch;
    value = engine.action(1, value.revision, 3, 0, "different");
    STROKE_CHECK(value.strokeSequence.empty() && value.strokeEpoch > epoch);
    value = append(engine, compose(engine)); epoch = value.strokeEpoch;
    value = engine.action(1, value.revision, 8, 1, "stroke_test_option");
    STROKE_CHECK(value.strokeSequence.empty() && value.strokeEpoch > epoch);
    value = append(engine, compose(engine)); epoch = value.strokeEpoch;
    value = engine.end(1);
    STROKE_CHECK(value.strokeSequence.empty() && !value.strokeAvailable && value.strokeEpoch > epoch);
    value = engine.begin(2, "other-editor");
    STROKE_CHECK(value.strokeSequence.empty() && !value.strokeAvailable);
    value = append(engine, compose(engine, 2)); epoch = value.strokeEpoch;
    sf.maintenance = true;
    value = engine.key(2, ' ', 0, false);
    STROKE_CHECK(value.gate == Maintenance && value.strokeSequence.empty() && value.strokeEpoch > epoch);
    sf.maintenance = false;
    value = append(engine, compose(engine, 2)); epoch = value.strokeEpoch;
    sf.notify(sf.notifyContext, 1, "option", "s2t");
    value = engine.key(2, ' ', 0, false);
    STROKE_CHECK(sf.selected == -1 && value.strokeSequence.empty() && value.strokeEpoch > epoch);
    value = append(engine, compose(engine, 2)); epoch = value.strokeEpoch;
    sf.input += "x"; // A root mutation on a read/release still invalidates old UI targets.
    value = engine.action(2, value.revision, 13, 0, "");
    STROKE_CHECK(value.strokeSequence.empty() && value.strokeEpoch > epoch);
    value = engine.action(2, value.revision, 6, 0, "");
    STROKE_CHECK(!value.strokeAvailable);
    engine.stop();
}
void testStrokeStaleRootAndCustomKeys() {
    sf = {}; auto api = strokeApi(); StrokeFixtureDirectory directory;
    Engine engine(&api); engine.start(directory.path(), directory.path()); engine.begin(1, "editor");
    auto value = append(engine, compose(engine));
    auto epoch = value.strokeEpoch;
    sf.input += "x"; // Same candidate text is not proof of the same composition.
    STROKE_CHECK(engine.candidates(1, 0, 10).empty());
    const auto keys = sf.keys;
    value = engine.key(1, ' ', 0, false);
    STROKE_CHECK(sf.selected == -1 && sf.keys == keys && value.strokeSequence.empty() && value.strokeEpoch > epoch);
    epoch = value.strokeEpoch;
    value = engine.key(1, ' ', 0, true);
    STROKE_CHECK(sf.keys == keys && value.strokeEpoch == epoch);
    value = append(engine, compose(engine)); epoch = value.strokeEpoch;
    sf.caret = 0;
    value = engine.action(1, value.revision, 11, 0, "");
    STROKE_CHECK(sf.selected == -1 && value.strokeSequence.empty() && value.strokeEpoch > epoch);
    value = append(engine, compose(engine));
    sf.input += "x";
    value = engine.action(1, value.revision, 5, 0, "");
    STROKE_CHECK(sf.deleted == -1 && value.strokeSequence.empty());
    value = append(engine, compose(engine));
    sf.reorderOnHighlight = true;
    const auto beforeSequence = sf.keys;
    value = engine.action(1, value.revision, 14, 1, "106 4");
    STROKE_CHECK(sf.edited == -1 && sf.keys == beforeSequence && value.strokeSequence.empty());
    sf.reorderOnHighlight = false;
    sf.words[3] = "一";
    sf.selectKeys = "as";
    value = append(engine, compose(engine));
    const auto beforeNumbers = sf.keys;
    value = engine.key(1, '2', 0, false);
    value = engine.key(1, 0xffb2, 0, false);
    STROKE_CHECK(sf.selected == -1 && sf.keys == beforeNumbers && value.strokeSequence == "h");
    value = engine.key(1, 's', 0, false);
    STROKE_CHECK(sf.selected == 3 && value.commit == "一");
    // Default 0/KP_0 is slot ten, never slot zero or an original-menu index.
    sf.selectKeys.clear(); sf.pageSize = 10; sf.words.assign(12, "一"); sf.words[0] = "中";
    for (const int key : std::initializer_list<int>{'0', 0xffb0}) {
        value = append(engine, compose(engine));
        value = engine.key(1, key, 0, false);
        STROKE_CHECK(sf.selected == 10 && value.commit == "一");
    }
    value = append(engine, compose(engine));
    const auto beforeModified = sf.keys;
    for (const int key : std::initializer_list<int>{' ', '1', 0xffb1, 0xff0d, 0xff8d}) {
        value = engine.key(1, key, 4, false);
        value = engine.key(1, key, 4, true);
        STROKE_CHECK(sf.keys == beforeModified && sf.selected == 10 && value.strokeSequence == "h");
    }
    // Only append accepts one stroke; invalid undo/clear indices are handled no-ops.
    epoch = value.strokeEpoch;
    value = engine.action(1, value.revision, 17, 2, "");
    STROKE_CHECK(value.handled && value.strokeSequence == "h" && value.strokeEpoch == epoch);
    value = engine.action(1, value.revision, 17, 0, "");
    epoch = value.strokeEpoch;
    value = engine.action(1, value.revision, 17, 1, "");
    STROKE_CHECK(value.handled && value.strokeSequence.empty() && value.strokeEpoch == epoch);
    engine.stop();
}
void testStrokeSessionBoundaries() {
    sf = {}; auto api = strokeApi(); StrokeFixtureDirectory directory;
    Engine engine(&api); engine.start(directory.path(), directory.path());
    auto value = engine.begin(1, "editor.one", false, true);
    value = append(engine, compose(engine));
    value = engine.key(1, 0xff56, 0, false); // Leave a filtered page and a suppressed release behind.
    auto epoch = value.strokeEpoch;
    sf.pendingCommit = "must not cross editors";
    value = engine.begin(2, "editor.two", false, true);
    STROKE_CHECK(sf.created == 1 && sf.destroyed == 0 && sf.freedCommits == 1 && sf.clearedTabs == 1);
    STROKE_CHECK(value.strokeSequence.empty() && !value.strokeAvailable && value.strokeEpoch > epoch &&
        value.preedit.empty() && value.candidates.empty() && value.commit.empty());
    STROKE_CHECK(engine.action(1, value.revision, 16, 0, "h").gate == Stale);
    const auto keys = sf.keys;
    value = engine.key(2, 0xff56, 0, true); // Suppression belongs to the old editor, not this session handle.
    STROKE_CHECK(sf.keys == keys + 1 && !value.handled);

    value = append(engine, compose(engine, 2)); epoch = value.strokeEpoch;
    const auto revision = value.revision;
    STROKE_CHECK(engine.end(1).gate == Stale);
    value = engine.action(2, revision, 13, 0, "");
    STROKE_CHECK(value.strokeSequence == "h" && value.strokeEpoch == epoch);
    sf.pendingCommit = "discard on end";
    value = engine.end(2);
    STROKE_CHECK(value.gate == NoSession && value.strokeSequence.empty() && !value.strokeAvailable &&
        value.strokeEpoch > epoch && value.commit.empty() && sf.freedCommits == 2);
    const auto clears = sf.cleared;
    engine.end(2);
    STROKE_CHECK(sf.cleared == clears && sf.destroyed == 0);
    value = engine.begin(3, "editor.three", false, true);
    STROKE_CHECK(sf.created == 1 && !sf.noLearning && !value.strokeAvailable);

    value = append(engine, compose(engine, 3)); epoch = value.strokeEpoch;
    value = engine.begin(4, "editor.private", true, true);
    STROKE_CHECK(sf.created == 2 && sf.destroyed == 1 && sf.noLearning);
    STROKE_CHECK(value.strokeSequence.empty() && !value.strokeAvailable && value.strokeEpoch > epoch);
    sf.input = "ni";
    value = engine.key(4, 'n', 0, false, true);
    STROKE_CHECK(value.inputStatistics == -1); // No extra raw-input statistics in a sensitive editor.
    value = append(engine, value); epoch = value.strokeEpoch;
    value = engine.begin(5, "editor.four", false, true);
    STROKE_CHECK(sf.created == 3 && sf.destroyed == 2 && !sf.noLearning);
    STROKE_CHECK(value.strokeSequence.empty() && !value.strokeAvailable && value.strokeEpoch > epoch);

    value = append(engine, compose(engine, 5)); epoch = value.strokeEpoch;
    value = engine.action(5, value.revision, 8, 1, "_no_learning");
    STROKE_CHECK(value.strokeSequence.empty() && value.strokeEpoch > epoch && sf.noLearning);
    value = engine.action(5, value.revision, 8, 0, "_no_learning");
    value = append(engine, compose(engine, 5)); epoch = value.strokeEpoch;
    value = engine.begin(6, "editor.five", false, true);
    STROKE_CHECK(sf.created == 4 && sf.destroyed == 3 && !sf.noLearning);
    STROKE_CHECK(value.strokeSequence.empty() && !value.strokeAvailable && value.strokeEpoch > epoch);
    STROKE_CHECK(engine.sessionStats() == std::vector<int64_t>({4, 2, 1}));

    value = append(engine, compose(engine, 6));
    value = engine.key(6, 0xff56, 0, false);
    epoch = value.strokeEpoch;
    engine.stop();
    value = engine.key(6, ' ', 0, false);
    STROKE_CHECK(value.gate == NoSession && value.strokeSequence.empty() && !value.strokeAvailable &&
        value.strokeEpoch > epoch);
    engine.start(directory.path(), directory.path());
    value = engine.begin(7, "editor.six", false, true);
    STROKE_CHECK(sf.created == 5 && !value.strokeAvailable && value.strokeSequence.empty());
    const auto restartedKeys = sf.keys;
    value = engine.key(7, 0xff56, 0, true);
    STROKE_CHECK(sf.keys == restartedKeys + 1 && !value.handled);
    engine.stop();
}
void testStrokePresentationComparison() {
    Snapshot previous; previous.gate = Ready; previous.handled = false;
    previous.strokeAvailable = true; previous.strokeSequence = "hs"; previous.strokeEpoch = 7;
    Snapshot value = previous;
    STROKE_CHECK(value.canReusePresentation(previous));
    value.strokeSequence = "h"; STROKE_CHECK(!value.canReusePresentation(previous));
    value = previous; value.strokeAvailable = false; STROKE_CHECK(!value.canReusePresentation(previous));
    value = previous; value.strokeTruncated = true; STROKE_CHECK(!value.canReusePresentation(previous));
    value = previous; ++value.strokeEpoch; STROKE_CHECK(!value.canReusePresentation(previous));
}
} // namespace
void testStrokeContract() {
    testStrokeDictionary();
    testStrokeOrderEpochAndPaging();
    testStrokeSelectionsAndDeletes();
    testStrokeKeySafetyAndEmptyView();
    testStrokeSequenceAndMissingApis();
    testStrokeBoundedAndFailClosed();
    testStrokeLifecycle();
    testStrokeStaleRootAndCustomKeys();
    testStrokeSessionBoundaries();
    testStrokePresentationComparison();
}
