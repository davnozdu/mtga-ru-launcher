#include "core.h"

#include <cstring>

namespace mtgaru {

uint64_t fnv(const uint16_t* s, size_t n) {
    uint64_t h = 0xCBF29CE484222325ULL;
    for (size_t i = 0; i < n; i++) {
        h ^= s[i];
        h *= 0x100000001B3ULL;
    }
    return h;
}

static inline bool isWs(uint16_t c) {
    // \s из JavaScript
    return c == 0x20 || (c >= 0x09 && c <= 0x0D) || c == 0xA0 || c == 0x1680 ||
           (c >= 0x2000 && c <= 0x200A) || c == 0x2028 || c == 0x2029 || c == 0x202F ||
           c == 0x205F || c == 0x3000 || c == 0xFEFF;
}

static inline uint16_t lower(uint16_t c) {
    if (c >= 0x41 && c <= 0x5A) return c + 32;
    if (c >= 0xC0 && c <= 0xDE && c != 0xD7) return c + 32;
    return c;
}

size_t normalize(const uint16_t* s, size_t n, uint16_t* out) {
    size_t o = 0;
    bool pend = false;
    for (size_t i = 0; i < n; i++) {
        uint16_t c = s[i];
        if (c == '<') {
            // тег <…>: 1–120 символов без < и >
            size_t m = 0;
            for (size_t j = i + 1; j < n && j <= i + 121; j++) {
                if (s[j] == '>') {
                    if (j > i + 1) m = j;
                    break;
                }
                if (s[j] == '<') break;
            }
            if (m) {
                i = m;
                continue;
            }
        }
        if (isWs(c)) {
            pend = o > 0;
            continue;
        }
        if (pend) {
            out[o++] = ' ';
            pend = false;
        }
        out[o++] = lower(c);
    }
    return o;
}

std::string utf16to8(const uint16_t* s, size_t n) {
    std::string r;
    r.reserve(n + 16);
    for (size_t i = 0; i < n; i++) {
        uint32_t c = s[i];
        if (c >= 0xD800 && c <= 0xDBFF && i + 1 < n && s[i + 1] >= 0xDC00 && s[i + 1] <= 0xDFFF) {
            c = 0x10000 + ((c - 0xD800) << 10) + (s[i + 1] - 0xDC00);
            i++;
        }
        if (c < 0x80) {
            r += static_cast<char>(c);
        } else if (c < 0x800) {
            r += static_cast<char>(0xC0 | (c >> 6));
            r += static_cast<char>(0x80 | (c & 0x3F));
        } else if (c < 0x10000) {
            r += static_cast<char>(0xE0 | (c >> 12));
            r += static_cast<char>(0x80 | ((c >> 6) & 0x3F));
            r += static_cast<char>(0x80 | (c & 0x3F));
        } else {
            r += static_cast<char>(0xF0 | (c >> 18));
            r += static_cast<char>(0x80 | ((c >> 12) & 0x3F));
            r += static_cast<char>(0x80 | ((c >> 6) & 0x3F));
            r += static_cast<char>(0x80 | (c & 0x3F));
        }
    }
    return r;
}

// динамические строки: время до конца события, счётчики (как REGEX в агенте на JS)
static const char* const kBuiltin[][3] = {
    {"^Starts in (.+)$", "Начало через $1", "starts in"},
    {"^Sign-up ends in (.+)$", "Регистрация завершится через $1", "sign-up ends in"},
    {"^Signups? close in (.+)$", "Регистрация закроется через $1", "close in"},
    {"^Ends in (.+)$", "Закончится через $1", "ends in"},
    {"^(.+) ends in (.+)$", "$1 закончится через $2", "ends in"},
    {"^(.+) starts in (.+)$", "$1 начнётся через $2", "starts in"},
    {"^Time left[: ]+(.+)$", "Осталось: $1", "time left"},
    {"^(\\d+)\\s+days? left$", "Осталось дней: $1", "day"},
    {"^(\\d+)\\s+hours? left$", "Осталось часов: $1", "hour"},
    {"^(\\d+)\\s+minutes? left$", "Осталось минут: $1", "minute"},
};

// A leading ^ only constrains every alternative if there is no top-level |.
// Prefixes must be mandatory literal characters, never optional atoms.
static bool anchoredPattern(const std::string& pattern) {
    if (pattern.empty() || pattern.front() != '^') return false;
    int depth = 0;
    bool inClass = false;
    for (size_t i = 1; i < pattern.size(); i++) {
        char c = pattern[i];
        if (c == '\\') { i++; continue; }
        if (inClass) {
            if (c == ']') inClass = false;
            continue;
        }
        if (c == '[') inClass = true;
        else if (c == '(') depth++;
        else if (c == ')') depth--;
        else if (c == '|' && depth == 0) return false;
    }
    return true;
}

static std::string literalPrefix(const std::string& pattern) {
    size_t i = 1;
    for (; i < pattern.size(); i++) {
        unsigned char c = pattern[i];
        if (c >= 128 || std::strchr(".^$|()[]{}*+?\\", c)) break;
    }
    if (i > 1 && i < pattern.size() && std::strchr("*?{", pattern[i])) i--;
    return pattern.substr(1, i - 1);
}

bool Dict::open(const void* data, size_t size, std::string* err) {
    h_ = nullptr;
    if (!data || size < sizeof(Header)) {
        *err = "файл словаря пуст";
        return false;
    }
    const auto* h = static_cast<const Header*>(data);
    if (h->magic != kMagic || h->version != kVersion) {
        *err = "неизвестный формат словаря";
        return false;
    }
    auto inside = [&](uint64_t off, uint64_t len) { return off <= size && len <= size - off; };
    auto pow2 = [](uint32_t c) { return c >= 16 && (c & (c - 1)) == 0; };
    if (!pow2(h->exactCap) || !pow2(h->normCap) ||
        !inside(h->exactOff, uint64_t(h->exactCap) * sizeof(Entry)) ||
        !inside(h->normOff, uint64_t(h->normCap) * sizeof(Entry)) ||
        !inside(h->poolOff, h->poolSize) || !inside(h->rxOff, uint64_t(h->rxCount) * sizeof(RxPair)) ||
        (h->exactOff & 7) || (h->normOff & 7)) {
        *err = "словарь повреждён";
        return false;
    }
    base_ = static_cast<const uint8_t*>(data);
    size_ = size;
    exact_ = reinterpret_cast<const Entry*>(base_ + h->exactOff);
    norm_ = reinterpret_cast<const Entry*>(base_ + h->normOff);
    pool_ = base_ + h->poolOff;

    // проверка всех смещений один раз при открытии: дальше поиск их не перепроверяет
    auto okStr = [&](uint32_t off) {
        if (off >= h->poolSize || h->poolSize - off < 4 || (off & 3)) return false;
        uint32_t len = *reinterpret_cast<const uint32_t*>(pool_ + off);
        return len <= (h->poolSize - off - 4) / 2;
    };
    for (uint32_t i = 0; i < h->exactCap; i++)
        if (exact_[i].val != kEmpty && !okStr(exact_[i].val)) { *err = "словарь повреждён (ключи)"; return false; }
    for (uint32_t i = 0; i < h->normCap; i++)
        if (norm_[i].val != kEmpty && !okStr(norm_[i].val)) { *err = "словарь повреждён (норм. ключи)"; return false; }

    rx_.clear();
    rxBad_ = 0;
    const auto* rp = reinterpret_cast<const RxPair*>(base_ + h->rxOff);
    for (uint32_t i = 0; i < h->rxCount; i++) {
        if (!okStr(rp[i].pattern) || !okStr(rp[i].replace)) { rxBad_++; continue; }
        uint32_t pl, rl;
        const uint16_t* ps = str(rp[i].pattern, &pl);
        const uint16_t* rs = str(rp[i].replace, &rl);
        try {
            std::string pattern = utf16to8(ps, pl);
            bool anchored = anchoredPattern(pattern);
            rx_.push_back({std::regex(pattern, std::regex::ECMAScript), utf16to8(rs, rl),
                           nullptr, anchored, anchored ? literalPrefix(pattern) : std::string()});
        } catch (...) {
            rxBad_++;
        }
    }
    for (const auto& b : kBuiltin) {
        try {
            rx_.push_back({std::regex(b[0], std::regex::ECMAScript | std::regex::icase), b[1], b[2], true, {}});
        } catch (...) {
            rxBad_++;
        }
    }
    h_ = h;
    return true;
}

uint32_t Dict::find(const Entry* t, uint32_t cap, uint64_t h) const {
    uint32_t mask = cap - 1;
    for (uint32_t i = static_cast<uint32_t>(h) & mask, n = 0; n < cap; i = (i + 1) & mask, n++) {
        const Entry& e = t[i];
        if (e.val == kEmpty) return kEmpty;
        if (e.hash == h) return e.val;
    }
    return kEmpty;
}

Result Dict::translate(const uint16_t* s, size_t n) {
    if (!n || n > kMaxLen) return {};
    return translate(s, n, fnv(s, n));
}

Result Dict::translate(const uint16_t* s, size_t n, uint64_t hash) {
    Result r;
    if (!h_ || n == 0 || n > kMaxLen) return r;
    bool latin = false;
    for (size_t i = 0; i < n; i++) {
        uint16_t c = s[i];
        if (c >= 0x400 && c <= 0x4FF) return r;               // уже русский
        if (((c | 0x20) >= 'a' && (c | 0x20) <= 'z')) latin = true;
    }
    if (!latin) return r;                                      // числа, таймеры, значки

    uint32_t v = find(exact_, h_->exactCap, hash);
    if (v == kEmpty) {
        size_t m = normalize(s, n, buf_);
        if (m) v = find(norm_, h_->normCap, fnv(buf_, m));
    }
    if (v != kEmpty) {
        uint32_t len;
        const uint16_t* t = str(v, &len);
        if (len == n && std::memcmp(t, s, n * 2) == 0) return r;   // перевод совпал с оригиналом
        r.kind = Kind::Dict;
        r.val = v;
        return r;
    }
    if (rx_.empty()) return r;
    std::string u8 = utf16to8(s, n);
    std::string folded;
    bool foldedReady = false;
    for (const auto& x : rx_) {
        if (!x.prefix.empty() && u8.compare(0, x.prefix.size(), x.prefix) != 0) continue;
        if (x.required) {
            if (!foldedReady) {
                folded = u8;
                for (char& c : folded) if (c >= 'A' && c <= 'Z') c += 'a' - 'A';
                foldedReady = true;
            }
            if (folded.find(x.required) == std::string::npos) continue;
        }
        try {
            auto flags = x.anchored ? std::regex_constants::match_continuous : std::regex_constants::match_default;
            if (std::regex_search(u8, x.re, flags)) {
                std::string out = std::regex_replace(u8, x.re, x.repl, std::regex_constants::format_first_only);
                if (out != u8) {
                    r.kind = Kind::Dynamic;
                    r.dyn = std::move(out);
                }
                return r;
            }
        } catch (...) {
        }
    }
    return r;
}

}  // namespace mtgaru
