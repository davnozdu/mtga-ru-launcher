// Формат dict.bin — бинарный словарь для нативного агента.
// Собирает лаунчер (DictBin.java) и tools/build_dict_bin.py; читает native/src/core.cpp (mmap).
// Всё little-endian. Строки — UTF-16 (как в il2cpp), в пуле: u32 длина в символах + символы.
#pragma once
#include <cstdint>

namespace mtgaru {

constexpr uint32_t kMagic = 0x5552544D;   // "MTRU"
constexpr uint32_t kVersion = 1;

enum Flags : uint32_t {
    kFlagFit = 1,        // режим умещения (автоподгонка шрифта)
    kFlagFontFix = 2,    // RU-фолбэк шрифта вперёд
    kFlagMarquee = 4,    // листание непоместившегося текста
    kFlagOriginal = 8,   // переключатель «русский ↔ оригинал»
};

struct Header {                 // 64 байта
    uint32_t magic;
    uint32_t version;
    uint32_t flags;
    uint32_t port;              // порт сервера лаунчера (для переключателя «оригинал»)
    uint32_t exactCap;          // ёмкость таблицы точных ключей (степень двойки)
    uint32_t exactOff;          // смещение таблицы от начала файла
    uint32_t normCap;           // ёмкость таблицы нормализованных ключей
    uint32_t normOff;
    uint32_t rxCount;           // регулярки пака: пары (шаблон, замена)
    uint32_t rxOff;
    uint32_t poolOff;           // пул строк
    uint32_t poolSize;
    uint32_t pairs;             // число пар (для лога)
    uint32_t reserved[3];
};

// Ячейка хэш-таблицы. Пустая: val == kEmpty. val — смещение строки перевода в пуле.
// Английские ключи в файле не хранятся: совпадение проверяется по 64-битному хэшу FNV-1a
// (на 100 тыс. строк случайное совпадение ~1e-9) — файл вдвое меньше.
struct Entry {
    uint64_t hash;
    uint32_t val;
    uint32_t pad;
};
constexpr uint32_t kEmpty = 0xFFFFFFFFu;

struct RxPair {
    uint32_t pattern;   // смещение строки шаблона в пуле
    uint32_t replace;   // смещение строки замены в пуле
};

static_assert(sizeof(Header) == 64, "header");
static_assert(sizeof(Entry) == 16, "entry");

}  // namespace mtgaru
