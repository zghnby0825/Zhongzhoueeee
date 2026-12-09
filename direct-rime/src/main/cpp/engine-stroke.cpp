#include "engine.h"
#include <algorithm>
#include <limits>
#include <utility>

namespace direct_rime {
namespace {
// Match engine.cpp's iterator exception contract: next() can leave dangling strings on throw.
class CandidateIterator {
public:
    explicit CandidateIterator(RimeApi* api) : api_(api) {}
    ~CandidateIterator() { if (open_ && safe_) api_->candidate_list_end(&value); }
    bool open(RimeSessionId session, int offset) {
        open_ = api_->candidate_list_from_index(session, &value, offset);
        return open_;
    }
    bool next() {
        safe_ = false;
        const bool more = api_->candidate_list_next(&value);
        safe_ = true;
        return more;
    }
    RimeCandidateListIterator value{};
private:
    RimeApi* api_;
    bool open_ = false, safe_ = true;
};
std::string candidateString(const char* text) { return text ? text : ""; }
}
void Engine::clearStroke(bool advanceEpoch) {
    if (advanceEpoch) strokeEpoch_ = strokeEpoch_ == std::numeric_limits<int64_t>::max() ? 1 : strokeEpoch_ + 1;
    strokeSequence_.clear();
    strokeView_.clear();
    strokeViewDirty_ = true;
    strokeTruncated_ = false;
    strokeAvailable_ = false;
    strokePage_ = strokeHighlight_ = 0;
    strokeRoot_.reset();
    strokeRootInput_.clear();
    strokeRootCaret_ = 0;
}
void Engine::rebuildStrokeView() {
    if (!strokeViewDirty_) return;
    strokeViewDirty_ = false;
    strokeView_.clear();
    strokeTruncated_ = false;
    if (strokeSequence_.empty()) return;
    if (!strokeDictionary_.available() || !RIME_API_AVAILABLE(api_, candidate_list_from_index) ||
        !RIME_API_AVAILABLE(api_, candidate_list_next) || !RIME_API_AVAILABLE(api_, candidate_list_end)) {
        strokeTruncated_ = true;
        return;
    }
    try {
        CandidateIterator iterator(api_);
        if (!iterator.open(session_, 0)) { strokeTruncated_ = true; return; }
        size_t bytes = 0;
        constexpr size_t maxBytes = 8 * 1024 * 1024;
        for (size_t index = 0; index < strokeScanLimit; ++index) {
            if (!iterator.next()) return;
            // Never infer a global index from a malformed or noncontiguous iterator.
            if (iterator.value.index < 0 || static_cast<size_t>(iterator.value.index) != index) {
                strokeView_.clear(); strokeTruncated_ = true; return;
            }
            const auto text = candidateString(iterator.value.candidate.text);
            if (!strokeDictionary_.matches(text, strokeSequence_)) continue;
            const auto comment = candidateString(iterator.value.candidate.comment);
            if (text.size() > maxBytes - bytes) { strokeTruncated_ = true; return; }
            bytes += text.size();
            if (comment.size() > maxBytes - bytes) { strokeTruncated_ = true; return; }
            bytes += comment.size();
            strokeView_.push_back({index, text, comment});
        }
        // One bounded look-ahead distinguishes exactly 2000 candidates from a truncated menu.
        strokeTruncated_ = iterator.next();
    } catch (...) {
        strokeView_.clear();
        strokeTruncated_ = true;
    }
}
bool Engine::strokeRootMatches() const {
    if (!strokeRoot_ || strokeRoot_->generation != generation_ ||
        strokeRoot_->optionsRevision != optionsRevision_.load() ||
        !RIME_API_AVAILABLE(api_, get_input) || !RIME_API_AVAILABLE(api_, get_caret_pos)) return false;
    try {
        const char* raw = api_->get_input(session_);
        if (!raw || strokeRootInput_ != raw) return false;
        return api_->get_caret_pos(session_) == strokeRootCaret_ &&
            strokeRoot_->optionsRevision == optionsRevision_.load();
    } catch (...) { return false; }
}
bool Engine::verifyStrokeTarget(const StrokeCandidate& target) {
    if (!RIME_API_AVAILABLE(api_, candidate_list_from_index) ||
        !RIME_API_AVAILABLE(api_, candidate_list_next) || !RIME_API_AVAILABLE(api_, candidate_list_end) ||
        target.originalIndex >= strokeScanLimit) return false;
    try {
        CandidateIterator iterator(api_);
        return iterator.open(session_, static_cast<int>(target.originalIndex)) && iterator.next() &&
            iterator.value.index >= 0 && static_cast<size_t>(iterator.value.index) == target.originalIndex &&
            candidateString(iterator.value.candidate.text) == target.text &&
            candidateString(iterator.value.candidate.comment) == target.comment;
    } catch (...) { return false; }
}
std::optional<size_t> Engine::strokeTarget(int index, bool pageLocal) {
    if (strokeSequence_.empty() || !strokeAvailable_ || index < 0) return std::nullopt;
    rebuildStrokeView();
    if (pageLocal && index >= strokePageSize_) return std::nullopt;
    const auto target = static_cast<size_t>(index) + (pageLocal ?
        static_cast<size_t>(strokePage_) * static_cast<size_t>(strokePageSize_) : 0);
    if (target >= strokeView_.size()) return std::nullopt;
    if (!strokeRootMatches() || !verifyStrokeTarget(strokeView_[target]) || !strokeRootMatches()) {
        // The real menu changed behind its public snapshot. Reject, never use the old mapping.
        clearStroke();
        return std::nullopt;
    }
    return strokeView_[target].originalIndex;
}
bool Engine::selectStroke(int index, bool pageLocal) {
    if (!RIME_API_AVAILABLE(api_, select_candidate)) return false;
    const auto target = strokeTarget(index, pageLocal);
    if (!target) return false;
    clearStroke();
    return api_->select_candidate(session_, *target);
}
void Engine::moveStrokePage(bool backward) {
    rebuildStrokeView();
    const int last = strokeView_.empty() ? 0 : static_cast<int>((strokeView_.size() - 1) / strokePageSize_);
    strokePage_ = std::clamp(strokePage_ + (backward ? -1 : 1), 0, last);
    strokeHighlight_ = 0;
}
void Engine::presentStroke(Snapshot& result, int pageSize, const std::string& selectKeys) {
    strokePageSize_ = std::clamp(pageSize, 1, 256);
    strokeSelectKeys_ = selectKeys;
    if (!strokeSequence_.empty()) {
        rebuildStrokeView();
        const int last = strokeView_.empty() ? 0 : static_cast<int>((strokeView_.size() - 1) / strokePageSize_);
        strokePage_ = std::clamp(strokePage_, 0, last);
        const auto first = static_cast<size_t>(strokePage_) * strokePageSize_;
        const auto end = std::min(first + strokePageSize_, strokeView_.size());
        // Labels are current-page slot labels, not labels of the original sparse indices.
        const auto labels = result.labels;
        result.candidates.clear(); result.comments.clear(); result.labels.clear();
        for (size_t i = first; i < end; ++i) {
            const auto local = i - first;
            result.candidates.push_back(strokeView_[i].text);
            result.comments.push_back(strokeView_[i].comment);
            result.labels.push_back(local < labels.size() ? labels[local] : local < selectKeys.size()
                ? selectKeys.substr(local, 1) + " " : std::to_string((local + 1) % 10) + " ");
        }
        result.page = strokePage_;
        result.lastPage = strokePage_ == last;
        strokeHighlight_ = result.candidates.empty() ? 0 : std::clamp(strokeHighlight_, 0,
            static_cast<int>(result.candidates.size() - 1));
        result.highlighted = result.candidates.empty() ? -1 : strokeHighlight_;
        // An unfiltered commit preview would falsely promise a word which cannot be selected.
        result.preview.clear();
    }
    result.strokeSequence = strokeSequence_;
    result.strokeAvailable = strokeAvailable_;
    result.strokeTruncated = !strokeSequence_.empty() && strokeTruncated_;
    result.strokeEpoch = strokeEpoch_;
}
bool Engine::strokeKey(int sym, int mask) {
    if (strokeSequence_.empty()) return false;
    const bool modified = (mask & ((1 << 0) | (1 << 2) | (1 << 3) | (1 << 6) | (1 << 26))) != 0;
    if (sym == 0xff08) { // BackSpace: consume before Rime can erase the base composition.
        if (!modified) {
            strokeSequence_.pop_back(); strokeViewDirty_ = true;
            strokePage_ = strokeHighlight_ = 0;
        }
        return true;
    }
    const bool enter = sym == 0xff0d || sym == 0xff8d || sym == 0xff0a;
    const bool space = sym == ' ' || sym == 0xff80;
    if (enter || space) {
        if (!modified) selectStroke(strokeHighlight_, true);
        return true; // An empty view or unavailable API MUST NOT fall back to raw commit.
    }
    int digit = -1;
    if (sym >= '0' && sym <= '9') digit = sym - '0';
    else if (sym >= 0xffb0 && sym <= 0xffb9) digit = sym - 0xffb0; // KP_0..KP_9
    if (digit >= 0) {
        int slot = digit == 0 ? 9 : digit - 1;
        if (!strokeSelectKeys_.empty()) {
            const auto found = strokeSelectKeys_.find(static_cast<char>('0' + digit));
            slot = found == std::string::npos ? -1 : static_cast<int>(found);
        }
        if (!modified && slot >= 0) selectStroke(slot, true);
        return true;
    }
    if (sym > 0 && sym < 0x80 && !strokeSelectKeys_.empty()) {
        const auto found = strokeSelectKeys_.find(static_cast<char>(sym));
        if (found != std::string::npos) {
            if (!modified) selectStroke(static_cast<int>(found), true);
            return true;
        }
    }
    // Own paging instead of forwarding a key to a different, unfiltered Rime page.
    const bool prior = sym == 0xff55 || sym == 0xff9a || sym == '-';
    const bool next = sym == 0xff56 || sym == 0xff9b || sym == '=';
    if (prior || next) {
        if (!modified) moveStrokePage(prior);
        return true;
    }
    if (sym == 0xff52 || sym == 0xff54 || sym == 0xff97 || sym == 0xff99) { // Up/Down, KP
        if (!modified) {
            rebuildStrokeView();
            const auto start = static_cast<size_t>(strokePage_) * strokePageSize_;
            const int count = static_cast<int>(std::min(static_cast<size_t>(strokePageSize_),
                strokeView_.size() - std::min(start, strokeView_.size())));
            const int delta = sym == 0xff52 || sym == 0xff97 ? -1 : 1;
            if (count > 0) strokeHighlight_ = std::clamp(strokeHighlight_ + delta, 0, count - 1);
        }
        return true;
    }
    // Modifier-only presses do not change composition identity (nor clear the filter).
    if (sym >= 0xffe1 && sym <= 0xffee) return true;
    const bool letter = (sym >= 'a' && sym <= 'z') || (sym >= 'A' && sym <= 'Z') || sym == '\'';
    const bool caretOrCancel = sym == 0xff51 || sym == 0xff53 || sym == 0xff50 || sym == 0xff57 || sym == 0xff1b;
    if (!modified && (letter || caretOrCancel)) return false; // Caller clears before ordinary input.
    // Arbitrary schema shortcuts/punctuation can commit or reorder an unseen raw candidate.
    // Without a public semantic binding API, reject that key and exit filtering, never guess.
    clearStroke();
    return true;
}
} // namespace direct_rime
