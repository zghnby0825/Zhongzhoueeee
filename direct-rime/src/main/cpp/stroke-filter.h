#pragma once
#include <cstddef>
#include <string>
#include <unordered_map>
#include <vector>

namespace direct_rime {
// Frontend-owned data only. No librime implementation headers or scheme mutations.
class StrokeDictionary {
public:
    static constexpr size_t maxSequence = 256;
    bool load(const std::string& path);
    bool available() const { return !orders_.empty(); }
    bool matches(const std::string& candidate, const std::string& prefix) const;
    static bool validSequence(const std::string& value);
private:
    std::unordered_map<std::string, std::vector<std::string>> orders_;
};
struct StrokeCandidate {
    size_t originalIndex;
    std::string text, comment;
};
} // namespace direct_rime
