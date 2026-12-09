#include "stroke-filter.h"
#include <algorithm>
#include <cstdint>
#include <filesystem>
#include <fstream>

namespace direct_rime {
namespace {
// Decode one scalar, not one UTF-16 code unit: supplementary Han must stay intact.
size_t firstScalar(const std::string& text) {
    if (text.empty()) return 0;
    const auto lead = static_cast<unsigned char>(text[0]);
    uint32_t cp = lead;
    size_t width = 1;
    if (lead >= 0xc2 && lead <= 0xdf) { cp = lead & 31; width = 2; }
    else if (lead >= 0xe0 && lead <= 0xef) { cp = lead & 15; width = 3; }
    else if (lead >= 0xf0 && lead <= 0xf4) { cp = lead & 7; width = 4; }
    else if (lead == 0 || lead >= 0x80) return 0;
    if (text.size() < width) return 0;
    for (size_t i = 1; i < width; ++i) {
        const auto c = static_cast<unsigned char>(text[i]);
        if ((c & 0xc0) != 0x80) return 0;
        cp = (cp << 6) | (c & 63);
    }
    if ((width == 2 && cp < 0x80) || (width == 3 && cp < 0x800) ||
        (width == 4 && cp < 0x10000) || (cp >= 0xd800 && cp <= 0xdfff) || cp > 0x10ffff)
        return 0;
    return width;
}
}
bool StrokeDictionary::validSequence(const std::string& value) {
    return !value.empty() && value.size() <= maxSequence &&
        value.find_first_not_of("hspnz") == std::string::npos;
}
bool StrokeDictionary::load(const std::string& path) {
    orders_.clear();
    // Bound both the file and individual records; corrupt data must not allocate without limit.
    constexpr uintmax_t maxBytes = 64 * 1024 * 1024;
    std::error_code error;
    if (!std::filesystem::is_regular_file(path, error) || error) return false;
    const auto size = std::filesystem::file_size(path, error);
    if (error || size == 0 || size > maxBytes) return false;
    std::ifstream stream(path, std::ios::binary);
    if (!stream) return false;
    std::string line;
    uintmax_t bytes = 0;
    while (std::getline(stream, line)) {
        bytes += line.size() + 1;
        if (bytes > maxBytes) { orders_.clear(); return false; }
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.empty() || line.size() > maxSequence + 5) continue;
        const auto tab = line.find('\t');
        if (tab == std::string::npos) continue;
        const auto character = line.substr(0, tab);
        if (firstScalar(character) != character.size() || character.empty()) continue;
        const auto order = line.substr(tab + 1);
        if (!validSequence(order)) continue;
        auto& alternatives = orders_[character];
        if (std::find(alternatives.begin(), alternatives.end(), order) == alternatives.end())
            alternatives.push_back(order);
    }
    if (stream.bad()) orders_.clear();
    return available();
}
bool StrokeDictionary::matches(const std::string& candidate, const std::string& prefix) const {
    if (!validSequence(prefix)) return false;
    const auto width = firstScalar(candidate);
    if (!width) return false;
    const auto found = orders_.find(candidate.substr(0, width));
    if (found == orders_.end()) return false;
    return std::any_of(found->second.begin(), found->second.end(), [&](const auto& order) {
        return order.compare(0, prefix.size(), prefix) == 0;
    });
}
} // namespace direct_rime
