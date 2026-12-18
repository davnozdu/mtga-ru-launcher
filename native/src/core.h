// Ядро перевода: словарь dict.bin (mmap) + поиск. Без Android и il2cpp — проверяется на ПК
// (native/test/core_test.cpp) теми же строками, что и старый агент на JavaScript.
#pragma once
#include <cstddef>
#include <cstdint>
#include <regex>
#include <string>
#include <vector>

#include "dict_format.h"

namespace mtgaru {

uint64_t fnv(const uint16_t* s, size_t n);
// Нормализация ключа (как normKey в агенте): теги без пробела, пробелы схлопнуты, края
// обрезаны, A–Z и Latin-1 в нижний регистр. out — не меньше n символов. Возвращает длину.
size_t normalize(const uint16_t* s, size_t n, uint16_t* out);
std::string utf16to8(const uint16_t* s, size_t n);

enum class Kind { None, Dict, Dynamic };

struct Result {
    Kind kind = Kind::None;
    uint32_t val = 0;        // Dict: смещение перевода в пуле
    std::string dyn;         // Dynamic: перевод по регулярке (UTF-8)
};

class Dict {
public:
    bool open(const void* data, size_t size, std::string* err);
    bool ok() const { return h_ != nullptr; }
    const Header& header() const { return *h_; }

    // Перевод строки UTF-16. Не потокобезопасен только из-за буфера нормализации — вызывать под замком.
    Result translate(const uint16_t* s, size_t n);
    Result translate(const uint16_t* s, size_t n, uint64_t hash);

    // Строка перевода из пула (UTF-16)
    const uint16_t* str(uint32_t off, uint32_t* len) const {
        const uint8_t* p = pool_ + off;
        *len = *reinterpret_cast<const uint32_t*>(p);
        return reinterpret_cast<const uint16_t*>(p + 4);
    }
    size_t regexCount() const { return rx_.size(); }
    size_t regexBad() const { return rxBad_; }

    static constexpr size_t kMaxLen = 1500;

private:
    uint32_t find(const Entry* t, uint32_t cap, uint64_t h) const;

    const uint8_t* base_ = nullptr;
    size_t size_ = 0;
    const Header* h_ = nullptr;
    const Entry* exact_ = nullptr;
    const Entry* norm_ = nullptr;
    const uint8_t* pool_ = nullptr;
    struct Rx {
        std::regex re;
        std::string repl;
        const char* required; // literal for built-in rules only
        bool anchored;
        std::string prefix;
    };
    std::vector<Rx> rx_;     // сначала регулярки пака, потом встроенные (таймеры событий)
    size_t rxBad_ = 0;
    uint16_t buf_[kMaxLen];
};

}  // namespace mtgaru
