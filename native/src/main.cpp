// mtga_ru — нативный агент перевода MTG Arena: Zygisk-модуль (Android) и dylib (macOS, Apple Silicon).
//
// macOS: десктопное приложение MTGA RU запускает игру с DYLD_INSERT_LIBRARIES=libmtga_ru.dylib и
// MTGA_RU_DIR=<папка со словарём>; лог — <MTGA_RU_DIR>/mtga_ru.log. Дальше всё как на Android.
//
// Что делает: при запуске процесса com.wizards.mtga получает от компаньона (root) словарь
// dict.bin, отображает его в память (mmap — страницы читаются с диска по мере надобности и
// не копируются), ждёт загрузки il2cpp и ставит хуки на сеттеры текста TMPro.TMP_Text.
// В остальных приложениях сразу выгружается.
//
// Поведение повторяет прежний агент на JavaScript (assets/agent.js): ядро перевода
// проверено на тех же строках (native/test). Любая ошибка — fail-open: строка остаётся английской.

#include <arpa/inet.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <pthread.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <atomic>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#if defined(__ANDROID__)
#include <android/log.h>
#include <elf.h>
#include <link.h>
#include "../third_party/zygisk/zygisk.hpp"
#elif defined(__APPLE__)
#include <mach-o/dyld.h>
#include <sys/time.h>
#ifndef MSG_NOSIGNAL
#define MSG_NOSIGNAL 0        // старые SDK: вместо флага — SO_NOSIGPIPE на сокете
#endif
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#endif

#include "../third_party/and64inlinehook/And64InlineHook.hpp"
#include "core.h"

using namespace mtgaru;

namespace {

#if defined(__ANDROID__)
constexpr const char* kGame = "com.wizards.mtga";
constexpr const char* kTag = "mtga-ru";
#endif
constexpr float kFitMinScale = 0.7f;

/* ------------------------------------------------------------------ лог */

int64_t nowMs() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return int64_t(ts.tv_sec) * 1000 + ts.tv_nsec / 1000000;
}

#if defined(__ANDROID__)
int g_logFd = -1;   // сокет к компаньону: строки уходят в module.log лаунчера
constexpr const char* kIl2cppLib = "libil2cpp.so";
constexpr const char* kOrigWhere = "плитка в шторке";
#else
int g_logFd = -1;   // файл <MTGA_RU_DIR>/mtga_ru.log
int64_t g_t0 = 0;
constexpr const char* kIl2cppLib = "GameAssembly.dylib";
constexpr const char* kOrigWhere = "кнопка в окне MTGA RU";
#endif

void say(const char* fmt, ...) {
    char buf[600];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(buf, sizeof(buf) - 2, fmt, ap);
    va_end(ap);
    if (n < 0) return;
    if (n > static_cast<int>(sizeof(buf)) - 2) n = sizeof(buf) - 2;
#if defined(__ANDROID__)
    __android_log_write(ANDROID_LOG_INFO, kTag, buf);
    if (g_logFd >= 0) {
        buf[n] = '\n';
        if (send(g_logFd, buf, n + 1, MSG_NOSIGNAL | MSG_DONTWAIT) < 0) {
            close(g_logFd);
            g_logFd = -1;
        }
    }
#else
    if (g_logFd < 0) return;
    char line[700];
    int m = snprintf(line, sizeof(line), "[+%6lldms] %.*s\n", static_cast<long long>(nowMs() - g_t0), n, buf);
    if (m > 0) (void)!write(g_logFd, line, m < static_cast<int>(sizeof(line)) ? m : sizeof(line) - 1);
#endif
}

void sleepMs(int ms) {
    timespec ts{ms / 1000, (ms % 1000) * 1000000L};
    nanosleep(&ts, nullptr);
}

/* ------------------------------------------------------------- словарь */

const void* g_map = nullptr;
size_t g_mapSize = 0;
Dict g_dict;
uint32_t g_flags = 0;
uint16_t g_port = 8737;

/* ---------------------------------------------------------- il2cpp API */

struct Il2CppString;
using fn_domain_get = void* (*)();
using fn_domain_get_assemblies = void** (*)(void*, size_t*);
using fn_assembly_get_image = void* (*)(void*);
using fn_class_from_name = void* (*)(void*, const char*, const char*);
using fn_class_get_method_from_name = void* (*)(void*, const char*, int);
using fn_class_get_field_from_name = void* (*)(void*, const char*);
using fn_field_get_offset = size_t (*)(void*);
using fn_class_get_methods = void* (*)(void*, void**);
using fn_method_get_name = const char* (*)(void*);
using fn_method_get_param_count = uint32_t (*)(void*);
using fn_method_get_param = void* (*)(void*, uint32_t);
using fn_type_get_type = int (*)(void*);
using fn_string_new = Il2CppString* (*)(const char*);
using fn_string_new_utf16 = Il2CppString* (*)(const uint16_t*, int32_t);
// GC-хэндл: в старых il2cpp — uint32_t, в новых (Il2CppGCHandle) — размером с указатель.
// Храним uintptr_t: старый API читает только w0, новый получает значение целиком.
using GcHandle = uintptr_t;
using fn_gchandle_new = GcHandle (*)(void*, bool);
using fn_gchandle_get_target = void* (*)(GcHandle);
using fn_gchandle_free = void (*)(GcHandle);

struct Api {
    fn_domain_get domain;
    fn_domain_get_assemblies assemblies;
    fn_assembly_get_image image;
    fn_class_from_name klass;
    fn_class_get_method_from_name method;
    fn_class_get_field_from_name field;
    fn_field_get_offset fieldOff;
    fn_class_get_methods methods;
    fn_method_get_name methodName;
    fn_method_get_param_count paramCount;
    fn_method_get_param param;
    fn_type_get_type typeEnum;
    fn_string_new strNew;
    fn_string_new_utf16 strNew16;
    fn_gchandle_new rootNew;
    fn_gchandle_new weakNew;
    fn_gchandle_get_target target;
    fn_gchandle_free rootFree;
} A{};

#if defined(__ANDROID__)
// Экспорт libil2cpp.so: таблица символов читается прямо из загруженного образа
// (dlsym из нашего пространства имён линкера библиотеку игры может не увидеть).
struct Lib {
    uintptr_t base = 0;
    const ElfW(Phdr)* phdr = nullptr;
    int phnum = 0;
};

int phdrCb(dl_phdr_info* info, size_t, void* data) {
    if (info->dlpi_name && strstr(info->dlpi_name, "libil2cpp.so")) {
        auto* l = static_cast<Lib*>(data);
        l->base = info->dlpi_addr;
        l->phdr = info->dlpi_phdr;
        l->phnum = info->dlpi_phnum;
        return 1;
    }
    return 0;
}

struct Syms {
    const ElfW(Sym)* sym = nullptr;
    const char* str = nullptr;
    uint32_t count = 0;
    uintptr_t base = 0;
};

bool loadSyms(const Lib& l, Syms* s) {
    const ElfW(Dyn)* dyn = nullptr;
    for (int i = 0; i < l.phnum; i++)
        if (l.phdr[i].p_type == PT_DYNAMIC) dyn = reinterpret_cast<const ElfW(Dyn)*>(l.base + l.phdr[i].p_vaddr);
    if (!dyn) return false;
    const uint32_t* hash = nullptr;
    const uint32_t* gnu = nullptr;
    auto fix = [&](uintptr_t v) { return v < l.base ? v + l.base : v; };   // bionic не релоцирует d_ptr
    for (const ElfW(Dyn)* d = dyn; d->d_tag != DT_NULL; ++d) {
        switch (d->d_tag) {
            case DT_SYMTAB: s->sym = reinterpret_cast<const ElfW(Sym)*>(fix(d->d_un.d_ptr)); break;
            case DT_STRTAB: s->str = reinterpret_cast<const char*>(fix(d->d_un.d_ptr)); break;
            case DT_HASH: hash = reinterpret_cast<const uint32_t*>(fix(d->d_un.d_ptr)); break;
            case DT_GNU_HASH: gnu = reinterpret_cast<const uint32_t*>(fix(d->d_un.d_ptr)); break;
            default: break;
        }
    }
    if (!s->sym || !s->str) return false;
    if (hash) {
        s->count = hash[1];
    } else if (gnu) {
        uint32_t nb = gnu[0], off = gnu[1], bloom = gnu[2];
        const uint32_t* buckets = gnu + 4 + bloom * (sizeof(ElfW(Addr)) / 4);
        const uint32_t* chain = buckets + nb;
        uint32_t last = 0;
        for (uint32_t i = 0; i < nb; i++) last = buckets[i] > last ? buckets[i] : last;
        if (last >= off) {
            while (!(chain[last - off] & 1)) last++;
            s->count = last + 1;
        } else {
            s->count = off;
        }
    }
    s->base = l.base;
    return s->count > 0;
}

void* sym(const Syms& s, const char* name) {
    for (uint32_t i = 0; i < s.count; i++) {
        const ElfW(Sym)& e = s.sym[i];
        if (e.st_value && e.st_shndx != SHN_UNDEF && strcmp(s.str + e.st_name, name) == 0)
            return reinterpret_cast<void*>(s.base + e.st_value);
    }
    return nullptr;
}

// Ждёт загрузки libil2cpp.so и читает её таблицу символов
Syms g_syms;
bool il2cppLoaded() {
    Lib lib;
    dl_iterate_phdr(phdrCb, &lib);
    if (!lib.base) return false;
    if (!loadSyms(lib, &g_syms)) g_syms.count = 0;
    return true;
}
void* il2cppSym(const char* name) { return g_syms.count ? sym(g_syms, name) : nullptr; }
#else
void* g_il2cpp = nullptr;
bool il2cppLoaded() {
    for (uint32_t i = 0, n = _dyld_image_count(); i < n; i++) {
        const char* nm = _dyld_get_image_name(i);
        if (nm && strstr(nm, "/GameAssembly.dylib")) {
            // образ уже в списке dyld, но может ещё догружаться — тогда RTLD_NOLOAD вернёт NULL
            if (!g_il2cpp) g_il2cpp = dlopen(nm, RTLD_LAZY | RTLD_NOLOAD);
            return g_il2cpp && dlsym(g_il2cpp, "il2cpp_domain_get");
        }
    }
    return false;
}
void* il2cppSym(const char* name) { return g_il2cpp ? dlsym(g_il2cpp, name) : nullptr; }
#endif

void* findClass(const char* ns, const char* name) {
    void* d = A.domain();
    if (!d) return nullptr;
    size_t n = 0;
    void** asms = A.assemblies(d, &n);
    if (!asms || n == 0 || n > 4096) return nullptr;
    for (size_t i = 0; i < n; i++) {
        if (!asms[i]) continue;
        void* img = A.image(asms[i]);
        if (!img) continue;
        void* k = A.klass(img, ns, name);
        if (k) return k;
    }
    return nullptr;
}

int fieldOff(void* k, const char* name) {
    if (!k) return -1;
    void* f = A.field(k, name);
    return f ? static_cast<int>(A.fieldOff(f)) : -1;
}

void* code(void* mi) { return mi ? *static_cast<void**>(mi) : nullptr; }   // MethodInfo.methodPointer

template <typename T>
T& at(void* obj, int off) { return *reinterpret_cast<T*>(static_cast<uint8_t*>(obj) + off); }

inline int32_t strLen(const Il2CppString* s) { return *reinterpret_cast<const int32_t*>(reinterpret_cast<const uint8_t*>(s) + 16); }
inline const uint16_t* strChars(const Il2CppString* s) { return reinterpret_cast<const uint16_t*>(reinterpret_cast<const uint8_t*>(s) + 20); }

/* ------------------------------------------------------ состояние хуков */

std::recursive_mutex g_mu;          // хуки вызываются из главного потока Unity, но не только
void* g_textKlass = nullptr;

using SetTextFn = void (*)(void*, Il2CppString*, void*, void*);
SetTextFn g_setTextOrig = nullptr;  // оригинал set_text/1 (трамплин) — для перерисовки полей
void* g_setTextMi = nullptr;

/*
 * Кэш решений: строка игры -> «перевода нет» / смещение перевода в словаре.
 * Прямое отображение по хэшу: без выделения памяти и без разбора строки на повторах.
 */
struct Memo {
    uint64_t h;
    uint32_t len;
    int32_t res;     // -1 перевода нет, -2 перевод по регулярке (не кэшируется), >=0 смещение
};
constexpr uint32_t kMemoSize = 16384;
Memo* g_memo = nullptr;

/*
 * Готовые строки il2cpp для переводов из словаря. Строки .NET неизменяемы — одну и ту же
 * можно отдавать сколько угодно раз; держим её сильной ссылкой (GC не соберёт и не сдвинет).
 */
struct StrSlot {
    uint32_t off;    // смещение в словаре, kEmpty — пусто
    GcHandle handle;
    Il2CppString* obj;
};
constexpr uint32_t kStrCap = 16384;
StrSlot* g_strs = nullptr;
uint32_t g_strCount = 0;

struct DynSlot {
    uint64_t h;
    uint32_t len;
    GcHandle handle;
    Il2CppString* obj;
};
constexpr uint32_t kDynCap = 2048;
DynSlot* g_dyns = nullptr;

Il2CppString* dictString(uint32_t off) {
    uint32_t mask = kStrCap - 1;
    uint32_t i = (off >> 2) * 2654435761u & mask;
    for (uint32_t n = 0; n < kStrCap; n++, i = (i + 1) & mask) {
        StrSlot& s = g_strs[i];
        if (s.off == off) return s.obj;
        if (s.off == kEmpty) break;
    }
    uint32_t len;
    const uint16_t* t = g_dict.str(off, &len);
    Il2CppString* obj = A.strNew16(t, static_cast<int32_t>(len));
    if (!obj) return nullptr;
    if (g_strCount < kStrCap * 3 / 4) {          // кэш заполнен — дальше без кэша (не бывает на практике)
        StrSlot& s = g_strs[i];
        if (s.off == kEmpty) {
            s.off = off;
            s.handle = A.rootNew(obj, false);
            s.obj = obj;
            g_strCount++;
        }
    }
    return obj;
}

// Перевод строки игры. Возвращает новую строку il2cpp или nullptr.
Il2CppString* translateStr(const Il2CppString* src) {
    int32_t n = strLen(src);
    if (n <= 0 || n > static_cast<int32_t>(Dict::kMaxLen)) return nullptr;
    const uint16_t* s = strChars(src);
    uint64_t h = fnv(s, n);
    Memo& m = g_memo[h & (kMemoSize - 1)];
    if (m.h == h && m.len == static_cast<uint32_t>(n)) {
        if (m.res == -1) return nullptr;
        if (m.res >= 0) return dictString(static_cast<uint32_t>(m.res));
        if (m.res == -2 && g_dyns) {
            DynSlot& d = g_dyns[h & (kDynCap - 1)];
            if (d.h == h && d.len == static_cast<uint32_t>(n) && d.obj) return d.obj;
        }
    }
    Result r = g_dict.translate(s, n, h);
    m.h = h;
    m.len = n;
    if (r.kind == Kind::Dict) {
        m.res = static_cast<int32_t>(r.val);
        return dictString(r.val);
    }
    if (r.kind == Kind::Dynamic) {
        m.res = -2;
        Il2CppString* obj = A.strNew(r.dyn.c_str());
        if (obj && g_dyns) {
            DynSlot& d = g_dyns[h & (kDynCap - 1)];
            if (d.handle) A.rootFree(d.handle);
            d = {h, static_cast<uint32_t>(n), A.rootNew(obj, false), obj};
        }
        return obj;
    }
    m.res = -1;
    return nullptr;
}

/* --------------------------------------------------------- шрифт-фикс */

bool g_fontFix = false;
int g_fontOff = -1, g_fallbackOff = -1;
using NameFn = Il2CppString* (*)(void*, void*);
NameFn g_nameFn = nullptr;
void* g_nameMi = nullptr;
bool g_globalDone = false;
int g_globalTries = 0;
int64_t g_globalAt = 0;
void* g_lastFa = nullptr;
std::unordered_set<void*> g_fontDone;

bool isRuName(const Il2CppString* s) {
    // (^|[_\-\s])RU([_\-\s]|$), без учёта регистра
    if (!s) return false;
    int32_t n = strLen(s);
    const uint16_t* c = strChars(s);
    auto sep = [](uint16_t x) { return x == '_' || x == '-' || x == ' ' || x == '\t'; };
    for (int32_t i = 0; i + 1 < n; i++) {
        if ((c[i] | 0x20) != 'r' || (c[i + 1] | 0x20) != 'u') continue;
        if ((i == 0 || sep(c[i - 1])) && (i + 2 == n || sep(c[i + 2]))) return true;
    }
    return false;
}

std::string nameOf(void* obj) {
    if (!obj || !g_nameFn) return "?";
    Il2CppString* s = g_nameFn(obj, g_nameMi);
    if (!s) return "?";
    int32_t n = strLen(s);
    return n > 0 && n < 200 ? utf16to8(strChars(s), n) : "?";
}

void fixFontAsset(void* fa, int depth);

bool reorderFallbackList(void* list, const std::string& label, int depth) {
    if (!list) return false;
    void* items = at<void*>(list, 0x10);       // List<T>._items
    int32_t size = at<int32_t>(list, 0x18);    // List<T>._size
    if (!items || size <= 0 || size > 64) return false;
    void** base = reinterpret_cast<void**>(static_cast<uint8_t*>(items) + 0x20);   // Il2CppArray.vector
    int ru = -1;
    std::string names;
    std::vector<void*> ptrs(base, base + size);
    for (int i = 0; i < size; i++) {
        Il2CppString* nm = ptrs[i] && g_nameFn ? g_nameFn(ptrs[i], g_nameMi) : nullptr;
        if (ru < 0 && isRuName(nm)) ru = i;
        if (i) names += ", ";
        names += nm ? utf16to8(strChars(nm), strLen(nm) < 200 ? strLen(nm) : 0) : "?";
    }
    say("шрифт-фикс (%s): fallback = [%s]", label.c_str(), names.c_str());
    if (ru > 0) {
        void* p = ptrs[ru];
        for (int j = ru; j > 0; j--) base[j] = ptrs[j - 1];
        base[0] = p;
        say("шрифт-фикс (%s): RU-шрифт передвинут в начало", label.c_str());
    }
    if (depth < 2)
        for (void* p : ptrs) fixFontAsset(p, depth + 1);
    return true;
}

void fixFontAsset(void* fa, int depth) {
    if (!fa || g_fallbackOff <= 0 || g_fontDone.count(fa)) return;
    g_fontDone.insert(fa);
    void* list = at<void*>(fa, g_fallbackOff);
    if (list) reorderFallbackList(list, nameOf(fa), depth);
}

void fixGlobalFallbacks() {
    void* sk = findClass("TMPro", "TMP_Settings");
    if (!sk) return;
    void* mi = A.method(sk, "get_fallbackFontAssets", 0);
    void* c = code(mi);
    if (!c) {
        g_globalDone = true;
        return;
    }
    void* list = reinterpret_cast<void* (*)(void*)>(c)(mi);
    if (list && reorderFallbackList(list, "TMP_Settings", 0)) g_globalDone = true;
}

void tryFixFont(void* self) {
    if (!g_globalDone && g_globalTries < 30 && nowMs() - g_globalAt >= 2000) {
        g_globalTries++;
        g_globalAt = nowMs();
        fixGlobalFallbacks();
    }
    void* fa = at<void*>(self, g_fontOff);
    if (!fa || fa == g_lastFa) return;   // тот же шрифт, что и в прошлый раз
    g_lastFa = fa;
    fixFontAsset(fa, 0);
}

/* ------------------------------------------------------ режим умещения */

bool g_fit = false;
struct { int autoSz, base, size, min, max; } g_fo{};

void fitText(void* self) {
    if (at<uint8_t>(self, g_fo.autoSz)) {
        // автоподгонка уже есть: только разрешаем уменьшать сильнее
        float mx = at<float>(self, g_fo.max), want = mx * kFitMinScale;
        if (mx > 0 && mx < 500 && at<float>(self, g_fo.min) > want) at<float>(self, g_fo.min) = want;
        return;
    }
    float base = g_fo.base > 0 ? at<float>(self, g_fo.base) : 0;
    if (!(base > 0) && g_fo.size > 0) base = at<float>(self, g_fo.size);
    if (!(base > 0) || base > 500) return;
    at<float>(self, g_fo.max) = base;
    at<float>(self, g_fo.min) = base * kFitMinScale;
    at<uint8_t>(self, g_fo.autoSz) = 1;
}

/* ------------------------------- листание и переключатель «оригинал» */

bool g_marquee = false, g_original = false;
std::atomic<bool> g_showOrig{false}, g_origDirty{false};
int g_pageOff = -1, g_overflowOff = -1, g_textInfoOff = -1, g_pageCountOff = -1;
using SetPageFn = void (*)(void*, int32_t, void*);
SetPageFn g_setPage = nullptr;
void* g_setPageMi = nullptr;

struct OrigEntry { GcHandle weak, en; };   // слабая ссылка на поле, сильная — на английскую строку
struct MarqEntry { GcHandle weak; int32_t mode; };
std::unordered_map<void*, OrigEntry> g_origReg;
std::unordered_map<void*, MarqEntry> g_marqReg;
constexpr size_t kOrigMax = 600, kMarqMax = 200;
std::vector<void*> g_reapply;
bool g_reapplyActive = false;

void forgetOrig(void* key) {
    auto it = g_origReg.find(key);
    if (it == g_origReg.end()) return;
    A.rootFree(it->second.weak);
    A.rootFree(it->second.en);
    g_origReg.erase(it);
}

void forgetMarq(void* key) {
    auto it = g_marqReg.find(key);
    if (it == g_marqReg.end()) return;
    A.rootFree(it->second.weak);
    g_marqReg.erase(it);
}

void trackOrig(void* self, Il2CppString* src, bool translatable) {
    auto it = g_origReg.find(self);
    if (!translatable) {
        if (it != g_origReg.end()) forgetOrig(self);
        return;
    }
    if (it != g_origReg.end()) {
        if (A.target(it->second.weak) == self) {
            auto* previous = static_cast<Il2CppString*>(A.target(it->second.en));
            if (previous == src || (previous && strLen(previous) == strLen(src) &&
                std::memcmp(strChars(previous), strChars(src), strLen(src) * sizeof(uint16_t)) == 0)) return;
            GcHandle next = A.rootNew(src, false);
            if (!next) return;
            A.rootFree(it->second.en);
            it->second.en = next;
            return;
        }
        forgetOrig(self);
    }
    while (g_origReg.size() >= kOrigMax) forgetOrig(g_origReg.begin()->first);
    g_origReg[self] = {A.weakNew(self, false), A.rootNew(src, false)};
}

void trackMarquee(void* self, bool longer) {
    auto it = g_marqReg.find(self);
    if (!longer) {
        // в поле теперь короткий текст — возвращаем прежний режим переполнения
        if (it != g_marqReg.end()) {
            at<int32_t>(self, g_overflowOff) = it->second.mode;
            forgetMarq(self);
        }
        return;
    }
    if (it != g_marqReg.end()) return;
    int32_t mode = at<int32_t>(self, g_overflowOff);
    if (mode == 5) return;                       // поле и так постраничное
    while (g_marqReg.size() >= kMarqMax) forgetMarq(g_marqReg.begin()->first);
    at<int32_t>(self, g_overflowOff) = 5;        // TextOverflowModes.Page
    g_marqReg[self] = {A.weakNew(self, false), mode};
}

void reapplyStep() {
    if (!g_reapplyActive) {
        g_reapply.clear();
        for (auto& e : g_origReg) g_reapply.push_back(e.first);
        g_reapplyActive = true;
    }
    bool orig = g_showOrig.load();
    int n = 0;
    while (!g_reapply.empty() && n < 48) {
        void* key = g_reapply.back();
        g_reapply.pop_back();
        auto it = g_origReg.find(key);
        if (it == g_origReg.end()) continue;
        void* obj = A.target(it->second.weak);
        auto* en = static_cast<Il2CppString*>(A.target(it->second.en));
        if (!obj || !en) {
            forgetOrig(key);
            continue;
        }
        Il2CppString* text = orig ? nullptr : translateStr(en);
        // трамплин оригинала: наш хук не срабатывает, строку выбираем сами
        g_setTextOrig(obj, text ? text : en, g_setTextMi, nullptr);
        if (text && g_fit && strLen(text) > strLen(en)) fitText(obj);
        n++;
    }
    if (g_reapply.empty()) g_reapplyActive = false;
}

int64_t g_lastFlip = 0, g_nextTick = 0;

void flipPages() {
    std::vector<void*> dead;
    for (auto& e : g_marqReg) {
        void* obj = A.target(e.second.weak);
        if (!obj) {
            dead.push_back(e.first);
            continue;
        }
        void* info = at<void*>(obj, g_textInfoOff);
        if (!info) continue;
        int32_t pages = at<int32_t>(info, g_pageCountOff);
        int32_t cur = at<int32_t>(obj, g_pageOff);
        int32_t next = 1;
        if (pages > 1 && pages < 50) next = cur >= pages ? 1 : cur + 1;
        if (next != cur) g_setPage(obj, next, g_setPageMi);
    }
    for (void* k : dead) forgetMarq(k);
}

void tick() {
    int64_t now = nowMs();
    if (now < g_nextTick) return;
    g_nextTick = now + 250;
    std::lock_guard<std::recursive_mutex> lk(g_mu);
    if (g_origDirty.exchange(false)) {
        g_reapplyActive = false;
        reapplyStep();
    } else if (g_reapplyActive) {
        reapplyStep();
    }
    if (g_setPage && now - g_lastFlip >= 3000) {
        g_lastFlip = now;
        flipPages();
    }
}

using TickFn = void (*)(void*, void*);
TickFn g_tickOrig = nullptr;
void tickHook(void* a0, void* a1) {
    g_tickOrig(a0, a1);
    tick();
}

// Состояние переключателя спрашиваем у лаунчера: GET /orig раз в 1,5 с.
// Лаунчер трижды не ответил (закрыт) — возвращаемся к русскому.
void* origPoll(void*) {
    int fails = 0;
    char req[96];
    snprintf(req, sizeof(req), "GET /orig HTTP/1.0\r\nHost: 127.0.0.1:%u\r\n\r\n", g_port);
    for (;;) {
        sleepMs(1500);
        int s = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
        bool ok = false, state = false;
        if (s >= 0) {
#if defined(__APPLE__)
            int one = 1;
            setsockopt(s, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof(one));
#endif
            timeval tv{2, 0};
            setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
            setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
            sockaddr_in a{};
            a.sin_family = AF_INET;
            a.sin_port = htons(g_port);
            a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
            if (connect(s, reinterpret_cast<sockaddr*>(&a), sizeof(a)) == 0 &&
                send(s, req, strlen(req), MSG_NOSIGNAL) > 0) {
                char buf[1024];
                size_t got = 0;
                ssize_t r;
                while (got < sizeof(buf) - 1 && (r = recv(s, buf + got, sizeof(buf) - 1 - got, 0)) > 0) got += r;
                buf[got] = 0;
                const char* body = strstr(buf, "\r\n\r\n");
                if (body) {
                    ok = true;
                    body += 4;
                    while (*body == ' ' || *body == '\r' || *body == '\n') body++;
                    state = body[0] == '1';
                }
            }
            close(s);
        }
        if (ok) fails = 0;
        else if (++fails >= 3) state = false;
        if (ok || fails >= 3) {
            if (state != g_showOrig.load()) {
                g_showOrig = state;
                g_origDirty = true;
            }
        }
    }
    return nullptr;
}

/* --------------------------------------------------- хуки set_text */

constexpr int kMaxHooks = 4;
SetTextFn g_orig[kMaxHooks] = {};

inline Il2CppString* process(void* self, Il2CppString* src) {
    if (!self || !src) return src;
    std::lock_guard<std::recursive_mutex> lk(g_mu);
    Il2CppString* ru = translateStr(src);
    bool longer = ru && strLen(ru) > strLen(src);
    if (g_original) trackOrig(self, src, ru != nullptr);
    if (g_marquee) trackMarquee(self, longer);
    if (!ru || g_showOrig.load(std::memory_order_relaxed)) return src;
    if (g_fontFix) tryFixFont(self);   // шрифт важен только для кириллицы
    if (g_fit && longer) fitText(self);
    return ru;
}

template <int I>
void hook(void* self, Il2CppString* s, void* a2, void* a3) {
    g_orig[I](self, process(self, s), a2, a3);
}
SetTextFn kHooks[kMaxHooks] = {hook<0>, hook<1>, hook<2>, hook<3>};
int g_hookCount = 0;
std::vector<void*> g_hooked;
std::string g_installed;

void attach(void* mi, const char* label) {
    void* c = code(mi);
    if (!c) {
        say("метод без кода %s", label);
        return;
    }
    for (void* h : g_hooked)
        if (h == c) return;                       // общий код у разных методов
    if (g_hookCount >= kMaxHooks) return;
    int i = g_hookCount;
    // трамплин записывается прямо в g_orig[i] до того, как код метода перехвачен
    A64HookFunction(c, reinterpret_cast<void*>(kHooks[i]), reinterpret_cast<void**>(&g_orig[i]));
    if (!g_orig[i]) {
        say("хук не установлен: %s (нет прав на исполняемую память — проверьте модуль)", label);
        return;
    }
    g_hookCount++;
    g_hooked.push_back(c);
    if (!strcmp(label, "set_text/1")) {
        g_setTextOrig = g_orig[i];
        g_setTextMi = mi;
    }
    if (!g_installed.empty()) g_installed += ", ";
    g_installed += label;
}

void hookText(const char* name, uint32_t argc) {
    constexpr int kTypeBoolean = 0x02;
    constexpr int kTypeString = 0x0e;
    if (A.methods && A.methodName && A.paramCount && A.param && A.typeEnum) {
        void* iter = nullptr;
        int found = 0;
        while (void* mi = A.methods(g_textKlass, &iter)) {
            const char* mn = A.methodName(mi);
            if (!mn || strcmp(mn, name) || A.paramCount(mi) != argc) continue;
            void* p0 = A.param(mi, 0);
            if (!p0 || A.typeEnum(p0) != kTypeString) continue;
            if (argc == 2) {
                // Пропускаем SetText(string, float) — float-аргумент передаётся в регистре s0 (ARM64) и портится в хуке
                void* p1 = A.param(mi, 1);
                if (!p1 || A.typeEnum(p1) != kTypeBoolean) continue;
            }
            char label[48];
            snprintf(label, sizeof(label), "%s/%u", name, argc);
            attach(mi, label);
            found++;
        }
        if (!found) say("нет string-метода %s/%u", name, argc);
        return;
    }
    if (strcmp(name, "set_text") != 0) return;
    if (void* mi = A.method(g_textKlass, name, argc)) attach(mi, "set_text/1");
}

/* -------------------------------------------------------- запуск */

void setupExtras() {
    if (!A.weakNew || !A.target) {
        say("доп. режимы: нет слабых ссылок il2cpp, выключаю");
        g_marquee = g_original = false;
        return;
    }
    void* tickCode = nullptr;
    if (void* k = findClass("TMPro", "TMP_UpdateManager")) tickCode = code(A.method(k, "DoRebuilds", 0));
    if (!tickCode)
        if (void* k = findClass("UnityEngine", "Canvas")) tickCode = code(A.method(k, "SendWillRenderCanvases", 0));
    if (!tickCode) {
        say("доп. режимы: не найден кадровый вызов, выключаю");
        g_marquee = g_original = false;
        return;
    }
    if (g_marquee) {
        g_overflowOff = fieldOff(g_textKlass, "m_overflowMode");
        g_pageOff = fieldOff(g_textKlass, "m_pageToDisplay");
        g_textInfoOff = fieldOff(g_textKlass, "m_textInfo");
        g_pageCountOff = fieldOff(findClass("TMPro", "TMP_TextInfo"), "pageCount");
        void* mi = A.method(g_textKlass, "set_pageToDisplay", 1);
        if (g_overflowOff > 0 && g_pageOff > 0 && g_textInfoOff > 0 && g_pageCountOff > 0 && code(mi)) {
            g_setPage = reinterpret_cast<SetPageFn>(code(mi));
            g_setPageMi = mi;
            say("листание длинного текста: вкл (раз в 3 с)");
        } else {
            g_marquee = false;
            say("листание: нет нужных полей TMP, выключаю");
        }
    }
    if (g_original) {
        pthread_t t;
        if (!g_setTextOrig || pthread_create(&t, nullptr, origPoll, nullptr) != 0) {
            g_original = false;
            say("оригинал: не удалось включить");
        } else {
            pthread_detach(t);
            say("переключатель «оригинал»: вкл (%s)", kOrigWhere);
        }
    }
    if (!g_marquee && !g_original) return;
    A64HookFunction(tickCode, reinterpret_cast<void*>(tickHook), reinterpret_cast<void**>(&g_tickOrig));
    if (!g_tickOrig) {
        say("доп. режимы: кадровый хук не установлен");
        g_marquee = g_original = false;
        return;
    }
}

void* worker(void*) {
    int64_t t0 = nowMs();
#if !defined(__ANDROID__)
    // macOS can validate on the worker; Zygisk must finish this before specialization
    // because its loader may remap the executable module while postAppSpecialize returns.
    (void)madvise(const_cast<void*>(g_map), g_mapSize, MADV_WILLNEED);
    std::string err;
    if (!g_dict.open(g_map, g_mapSize, &err)) {
        say("нативный агент: %s — остаёмся на английском", err.c_str());
        return nullptr;
    }
    g_flags = g_dict.header().flags;
    g_port = static_cast<uint16_t>(g_dict.header().port ? g_dict.header().port : 8737);
    say("словарь %u пар (%zu КБ), готов за %lld мс", g_dict.header().pairs,
        g_mapSize / 1024, static_cast<long long>(nowMs() - t0));
#endif
    while (!il2cppLoaded()) {
        if (nowMs() - t0 > 180000) {
            say("%s не загрузилась за 3 минуты — перевод не подключён", kIl2cppLib);
            return nullptr;
        }
        sleepMs(100);
    }
    if (!il2cppSym("il2cpp_domain_get")) {
        say("не прочитаны символы %s — остаёмся на английском", kIl2cppLib);
        return nullptr;
    }
#define NEED(f, n) A.f = reinterpret_cast<decltype(A.f)>(il2cppSym(n))
    NEED(domain, "il2cpp_domain_get");
    NEED(assemblies, "il2cpp_domain_get_assemblies");
    NEED(image, "il2cpp_assembly_get_image");
    NEED(klass, "il2cpp_class_from_name");
    NEED(method, "il2cpp_class_get_method_from_name");
    NEED(field, "il2cpp_class_get_field_from_name");
    NEED(fieldOff, "il2cpp_field_get_offset");
    NEED(methods, "il2cpp_class_get_methods");
    NEED(methodName, "il2cpp_method_get_name");
    NEED(paramCount, "il2cpp_method_get_param_count");
    NEED(param, "il2cpp_method_get_param");
    NEED(typeEnum, "il2cpp_type_get_type");
    NEED(strNew, "il2cpp_string_new");
    NEED(strNew16, "il2cpp_string_new_utf16");
    NEED(rootNew, "il2cpp_gchandle_new");
    NEED(weakNew, "il2cpp_gchandle_new_weakref");
    NEED(target, "il2cpp_gchandle_get_target");
    NEED(rootFree, "il2cpp_gchandle_free");
#undef NEED
    if (!A.domain || !A.assemblies || !A.image || !A.klass || !A.method || !A.field || !A.fieldOff ||
        !A.strNew || !A.strNew16 || !A.rootNew || !A.rootFree) {
        say("нет нужных экспортов il2cpp — хук невозможен, остаёмся на английском");
        return nullptr;
    }
    // библиотека загружена, но il2cpp ещё инициализируется — даём ей время, потом ищем класс
    sleepMs(1500);
    while (!(g_textKlass = findClass("TMPro", "TMP_Text"))) {
        if (nowMs() - t0 > 240000) {
            say("класс TMPro.TMP_Text не найден — остаёмся на английском");
            return nullptr;
        }
        sleepMs(250);
    }

    g_memo = static_cast<Memo*>(calloc(kMemoSize, sizeof(Memo)));
    g_strs = static_cast<StrSlot*>(malloc(kStrCap * sizeof(StrSlot)));
    g_dyns = static_cast<DynSlot*>(calloc(kDynCap, sizeof(DynSlot)));
    if (!g_memo || !g_strs || !g_dyns) return nullptr;
    for (uint32_t i = 0; i < kStrCap; i++) g_strs[i].off = kEmpty;
    for (uint32_t i = 0; i < kMemoSize; i++) g_memo[i].len = 0xFFFFFFFF;
    for (uint32_t i = 0; i < kDynCap; i++) g_dyns[i].len = 0xFFFFFFFF;

    g_fit = g_flags & kFlagFit;
    g_fontFix = g_flags & kFlagFontFix;
    g_marquee = g_flags & kFlagMarquee;
    g_original = g_flags & kFlagOriginal;

    if (g_fit) {
        g_fo = {fieldOff(g_textKlass, "m_enableAutoSizing"), fieldOff(g_textKlass, "m_fontSizeBase"),
                fieldOff(g_textKlass, "m_fontSize"), fieldOff(g_textKlass, "m_fontSizeMin"),
                fieldOff(g_textKlass, "m_fontSizeMax")};
        if (g_fo.autoSz <= 0 || g_fo.min <= 0 || g_fo.max <= 0 || (g_fo.base <= 0 && g_fo.size <= 0)) {
            g_fit = false;
            say("режим умещения: нет полей автоподгонки TMP, выключаю");
        }
    }
    if (g_fontFix) {
        g_fontOff = fieldOff(g_textKlass, "m_fontAsset");
        g_fallbackOff = fieldOff(findClass("TMPro", "TMP_FontAsset"), "m_FallbackFontAssetTable");
        void* ok = findClass("UnityEngine", "Object");
        void* mi = ok ? A.method(ok, "get_name", 0) : nullptr;
        if (g_fontOff <= 0 || g_fallbackOff <= 0 || !code(mi)) {
            g_fontFix = false;
            say("шрифт-фикс: нет нужных полей, выключаю");
        } else {
            g_nameFn = reinterpret_cast<NameFn>(code(mi));
            g_nameMi = mi;
        }
    }

    // хуки ставим последними: к этому моменту всё, что они используют, готово
    hookText("set_text", 1);
    hookText("SetText", 1);
    hookText("SetText", 2);
    if ((g_marquee || g_original) && g_hookCount) setupExtras();

    say("ИТОГ (нативный агент): %s; словарь %u; регулярок %zu; умещение %s; шрифт-фикс %s; за %lld мс",
        g_hookCount ? ("работают " + g_installed).c_str() : "ни один хук не установлен",
        g_dict.header().pairs, g_dict.regexCount(), g_fit ? "вкл" : "выкл", g_fontFix ? "вкл" : "выкл",
        static_cast<long long>(nowMs() - t0));
#if defined(__ANDROID__)
    if (g_hookCount && g_logFd >= 0) {
        static const char kReady[] = "\x01READY\n";   // компаньон отметит в статусе модуля
        send(g_logFd, kReady, sizeof(kReady) - 1, MSG_NOSIGNAL | MSG_DONTWAIT);
    }
#endif
    return nullptr;
}

#if defined(__ANDROID__)

/* ------------------------------------------------------ обмен с компаньоном */

bool readFull(int fd, void* p, size_t n) {
    auto* b = static_cast<uint8_t*>(p);
    while (n) {
        ssize_t r = read(fd, b, n);
        if (r <= 0) return false;
        b += r;
        n -= r;
    }
    return true;
}

bool writeFull(int fd, const void* p, size_t n) {
    auto* b = static_cast<const uint8_t*>(p);
    while (n) {
        ssize_t r = send(fd, b, n, MSG_NOSIGNAL);
        if (r <= 0) return false;
        b += r;
        n -= r;
    }
    return true;
}

int recvFd(int sock, uint8_t* status) {
    char cbuf[CMSG_SPACE(sizeof(int))];
    iovec iov{status, 1};
    msghdr m{};
    m.msg_iov = &iov;
    m.msg_iovlen = 1;
    m.msg_control = cbuf;
    m.msg_controllen = sizeof(cbuf);
    if (recvmsg(sock, &m, MSG_CMSG_CLOEXEC) != 1) return -1;
    for (cmsghdr* c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c))
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
            int fd;
            memcpy(&fd, CMSG_DATA(c), sizeof(fd));
            return fd;
        }
    return -1;
}

bool sendFd(int sock, int fd, uint8_t status) {
    char cbuf[CMSG_SPACE(sizeof(int))] = {};
    iovec iov{&status, 1};
    msghdr m{};
    m.msg_iov = &iov;
    m.msg_iovlen = 1;
    if (fd >= 0) {
        m.msg_control = cbuf;
        m.msg_controllen = sizeof(cbuf);
        cmsghdr* c = CMSG_FIRSTHDR(&m);
        c->cmsg_level = SOL_SOCKET;
        c->cmsg_type = SCM_RIGHTS;
        c->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(c), &fd, sizeof(fd));
    }
    return sendmsg(sock, &m, MSG_NOSIGNAL) == 1;
}

// Словарь от компаньона: дескриптор файла (mmap, без копии в память) или, если SELinux
// не даёт отобразить файл, сами байты по сокету.
bool loadDict(int sock, std::string* err) {
    uint8_t st = 0;
    int fd = recvFd(sock, &st);
    uint64_t size = 0;
    if (st != 1 || !readFull(sock, &size, sizeof(size)) || size < sizeof(Header) || size > (1ull << 31)) {
        if (fd >= 0) close(fd);
        *err = st == 2 ? "словарь ещё не собран (выберите перевод в лаунчере)" : "компаньон не отдал словарь";
        return false;
    }
    void* p = MAP_FAILED;
    if (fd >= 0) {
        p = mmap(nullptr, size, PROT_READ, MAP_PRIVATE, fd, 0);
        close(fd);
    }
    uint8_t mode = p == MAP_FAILED ? 'S' : 'K';
    if (!writeFull(sock, &mode, 1)) {
        if (p != MAP_FAILED) munmap(p, size);
        *err = "обрыв связи с компаньоном";
        return false;
    }
    if (p == MAP_FAILED) {
        p = mmap(nullptr, size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (p == MAP_FAILED || !readFull(sock, p, size)) {
            *err = "не удалось получить словарь";
            return false;
        }
        mprotect(p, size, PROT_READ);
    }
    g_map = p;
    g_mapSize = size;
    if (!g_dict.open(p, size, err)) return false;
    g_flags = g_dict.header().flags;
    g_port = static_cast<uint16_t>(g_dict.header().port ? g_dict.header().port : 8737);
    return true;
}

/* ------------------------------------------------------ модуль Zygisk */

class Module : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api* api, JNIEnv* env) override {
        api_ = api;
        env_ = env;
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs* args) override {
        game_ = false;
        if (args->nice_name) {
            const char* nm = env_->GetStringUTFChars(args->nice_name, nullptr);
            if (nm) {
                game_ = strcmp(nm, kGame) == 0;
                env_->ReleaseStringUTFChars(args->nice_name, nm);
            }
        }
        if (!game_) {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);   // в чужих приложениях нас нет
            return;
        }
        int sock = api_->connectCompanion();
        if (sock < 0) {
            __android_log_write(ANDROID_LOG_WARN, kTag, "компаньон недоступен");
            game_ = false;
            return;
        }
        std::string err;
        if (!loadDict(sock, &err)) {
            g_logFd = sock;
            say("нативный агент: %s", err.c_str());
            close(sock);
            g_logFd = -1;
            game_ = false;
            return;
        }
        api_->exemptFd(sock);   // сокет нужен и после специализации — для лога
        g_logFd = sock;
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs*) override {
        if (!game_) return;
        say("нативный агент: словарь %u пар (%zu КБ, отображён в память), жду il2cpp",
            g_dict.header().pairs, g_mapSize / 1024);
        pthread_t t;
        if (pthread_create(&t, nullptr, worker, nullptr) == 0) pthread_detach(t);
    }

    void preServerSpecialize(zygisk::ServerSpecializeArgs*) override {
        api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
    }

private:
    zygisk::Api* api_ = nullptr;
    JNIEnv* env_ = nullptr;
    bool game_ = false;
};

/* --------------------------------------------------------- компаньон (root) */

constexpr const char* kAppDir = "/data/media/0/Android/data/cz.davnozdu.mtgaru/files";
constexpr const char* kSdAppDir = "/sdcard/Android/data/cz.davnozdu.mtgaru/files";
constexpr const char* kOurDir = "/data/adb/mtga-ru";

void appendFile(const char* name, const std::string& text, bool truncate) {
    char path[256];
    for (const char* dir : {kSdAppDir, kAppDir}) {
        snprintf(path, sizeof(path), "%s/%s", dir, name);
        int fd = open(path, O_WRONLY | O_CLOEXEC | (truncate ? O_TRUNC | O_CREAT : O_APPEND), 0660);
        if (fd < 0) continue;
        writeFull(fd, text.data(), text.size()) || true;
        close(fd);
        return;
    }
}

std::string stamp() {
    char b[32];
    time_t t = time(nullptr);
    tm lt{};
    localtime_r(&t, &lt);
    strftime(b, sizeof(b), "%Y-%m-%d %H:%M:%S ", &lt);
    return b;
}

// Копия словаря в /data/adb/mtga-ru: файл с меткой adb_data_file зигота может отобразить
// (правило в sepolicy.rule); каталог лаунчера на /sdcard ей недоступен.
int prepareDict(uint64_t* size) {
    char src[256], dst[256], tmp[256];
    snprintf(src, sizeof(src), "%s/dict.bin", kAppDir);
    snprintf(dst, sizeof(dst), "%s/dict.bin", kOurDir);
    snprintf(tmp, sizeof(tmp), "%s/dict.bin.tmp", kOurDir);
    struct stat ss{}, ds{};
    if (stat(src, &ss) != 0) {
        snprintf(src, sizeof(src), "%s/dict.bin", kSdAppDir);
        if (stat(src, &ss) != 0) return -2;
    }
    bool fresh = stat(dst, &ds) == 0 && ds.st_size == ss.st_size && ds.st_mtime == ss.st_mtime;
    if (!fresh) {
        int in = open(src, O_RDONLY | O_CLOEXEC);
        if (in < 0) return -1;
        mkdir(kOurDir, 0700);
        int out = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
        if (out < 0) {
            close(in);
            return -1;
        }
        std::vector<char> buf(1 << 20);
        ssize_t r;
        bool ok = true;
        while ((r = read(in, buf.data(), buf.size())) > 0)
            if (write(out, buf.data(), r) != r) { ok = false; break; }
        if (r < 0) ok = false;
        close(in);
        fsync(out);
        close(out);
        timespec times[2] = {ss.st_atim, ss.st_mtim};
        if (!ok || utimensat(AT_FDCWD, tmp, times, 0) != 0 || rename(tmp, dst) != 0) {
            unlink(tmp);
            return -1;
        }
    }
    int fd = open(dst, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    struct stat fs{};
    fstat(fd, &fs);
    *size = fs.st_size;
    return fd;
}

void companion(int sock) {
    ucred cr{};
    socklen_t cl = sizeof(cr);
    getsockopt(sock, SOL_SOCKET, SO_PEERCRED, &cr, &cl);
    uint64_t size = 0;
    int fd = prepareDict(&size);
    if (fd < 0) {
        sendFd(sock, -1, fd == -2 ? 2 : 0);
    } else if (sendFd(sock, fd, 1) && writeFull(sock, &size, sizeof(size))) {
        uint8_t mode = 0;
        if (readFull(sock, &mode, 1) && mode == 'S') {
            // отобразить файл не дали — отдаём содержимое
            lseek(fd, 0, SEEK_SET);
            std::vector<char> buf(1 << 20);
            ssize_t r;
            while ((r = read(fd, buf.data(), buf.size())) > 0)
                if (!writeFull(sock, buf.data(), r)) break;
        }
    }
    if (fd >= 0) close(fd);

    // метка для watcher'а: в этом процессе работает нативный агент, Frida не нужна
    char mark[128];
    snprintf(mark, sizeof(mark), "%s/native-%d", kOurDir, static_cast<int>(cr.pid));
    if (fd >= 0) close(open(mark, O_WRONLY | O_CREAT | O_CLOEXEC, 0600));

    // дальше — строки лога агента, пока игра жива
    std::string line;
    char buf[1024];
    ssize_t r;
    while ((r = read(sock, buf, sizeof(buf))) > 0) {
        for (ssize_t i = 0; i < r; i++) {
            if (buf[i] != '\n') {
                if (line.size() < 2048) line += buf[i];
                continue;
            }
            if (line == "\x01READY") {
                appendFile("module-status", "ready " + std::to_string(cr.pid) + " native\n", true);
            } else {
                appendFile("module.log", stamp() + "[pid " + std::to_string(cr.pid) + "] " + line + "\n", false);
            }
            line.clear();
        }
    }
    close(sock);
    unlink(mark);
}

}  // namespace

REGISTER_ZYGISK_MODULE(Module)
REGISTER_ZYGISK_COMPANION(companion)

#else  // __APPLE__

/* ------------------------------------------------------ вход macOS (dylib) */

bool isGameProcess() {
    char path[4096];
    uint32_t sz = sizeof(path);
    if (_NSGetExecutablePath(path, &sz) != 0) return false;
    const char* slash = strrchr(path, '/');
    return slash && strcmp(slash + 1, "MTGA") == 0 && strstr(path, "/Contents/MacOS/");
}

std::string ruDir() {
    if (const char* d = getenv("MTGA_RU_DIR"); d && *d) return d;
    const char* home = getenv("HOME");
    return std::string(home ? home : "") + "/Library/Application Support/MTGA-RU/runtime";
}

bool mapDict(const std::string& path, std::string* err) {
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        *err = "нет словаря " + path + " (выберите перевод в MTGA RU)";
        return false;
    }
    struct stat st {};
    if (fstat(fd, &st) != 0 || st.st_size < static_cast<off_t>(sizeof(Header))) {
        close(fd);
        *err = "словарь пуст";
        return false;
    }
    void* p = mmap(nullptr, st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (p == MAP_FAILED) {
        *err = "не удалось отобразить словарь";
        return false;
    }
    g_map = p;
    g_mapSize = st.st_size;
    return true;
}

void macEntry() {
    if (!isGameProcess()) return;
    // дочерние процессы игры (крэш-репортер и т. п.) агента не наследуют
    unsetenv("DYLD_INSERT_LIBRARIES");
    g_t0 = nowMs();
    std::string dir = ruDir();
    g_logFd = open((dir + "/mtga_ru.log").c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    say("mtga-ru нативный агент (macOS arm64) запущен");
    std::string err;
    if (!mapDict(dir + "/dict.bin", &err)) {
        say("нативный агент: %s — остаёмся на английском", err.c_str());
        return;
    }
    say("словарь отображён в память (%zu КБ), проверяю в фоне", g_mapSize / 1024);
    pthread_t t;
    if (pthread_create(&t, nullptr, worker, nullptr) == 0) pthread_detach(t);
}

// Не __attribute__((constructor)): такая функция может выполниться раньше динамической
// инициализации глобальных объектов этого файла (g_dict и др.) и те затрут уже открытый
// словарь. Глобальный объект в конце файла инициализируется последним — после всех.
struct MacInit {
    MacInit() { macEntry(); }
} g_macInit;

}  // namespace

#endif
