#include "core.h"

#include <cstring>
#include <string_view>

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

/* ---------------- переводчик строк типов карт (0 аллокаций на промахе) */

enum class Gender : uint8_t { Masc, Fem, Neut, Plural };

static bool lookupNounType(std::string_view w, const char** ru, Gender* g) {
    struct Item { const char* en; const char* ru; Gender g; };
    static constexpr Item kNouns[] = {
        {"Creature", "Существо", Gender::Neut},
        {"Artifact", "Артефакт", Gender::Masc},
        {"Enchantment", "Чары", Gender::Plural},
        {"Instant", "Мгновенное заклинание", Gender::Neut},
        {"Sorcery", "Волшебство", Gender::Neut},
        {"Land", "Земля", Gender::Fem},
        {"Planeswalker", "Planeswalker", Gender::Masc},
        {"Battle", "Битва", Gender::Fem},
        {"Token", "Фишка", Gender::Fem},
        {"Emblem", "Эмблема", Gender::Fem},
        {"Dungeon", "Подземелье", Gender::Neut},
        {"Plane", "Мир", Gender::Masc},
        {"Scheme", "Замысел", Gender::Masc},
    };
    for (const auto& it : kNouns) {
        if (w == it.en) { *ru = it.ru; *g = it.g; return true; }
    }
    return false;
}

static const char* lookupSupertype(std::string_view w, Gender g) {
    struct Sup { const char* en; const char* m; const char* f; const char* n; const char* p; };
    static constexpr Sup kSups[] = {
        {"Legendary", "Легендарный", "Легендарная", "Легендарное", "Легендарные"},
        {"Basic",     "Базовый",     "Базовая",     "Базовое",     "Базовые"},
        {"Snow",      "Снежный",     "Снежная",     "Снежное",     "Снежные"},
        {"World",     "Мировой",     "Мировая",     "Мировое",     "Мировые"},
        {"Ongoing",   "Постоянный",  "Постоянная",  "Постоянное",  "Постоянные"},
        {"Kindred",   "Родовой",     "Родовая",     "Родовое",     "Родовые"},
        {"Tribal",    "Родовой",     "Родовая",     "Родовое",     "Родовые"},
    };
    for (const auto& s : kSups) {
        if (w == s.en) {
            switch (g) {
                case Gender::Masc:   return s.m;
                case Gender::Fem:    return s.f;
                case Gender::Neut:   return s.n;
                case Gender::Plural: return s.p;
            }
        }
    }
    return nullptr;
}

static const char* lookupSubtype(std::string_view w) {
    struct Pair { const char* en; const char* ru; };
    static constexpr Pair kSubs[] = {
        {"Plains","Равнина"},{"Island","Остров"},{"Swamp","Болото"},{"Mountain","Гора"},{"Forest","Лес"},
        {"Desert","Пустыня"},{"Gate","Врата"},{"Cave","Пещера"},{"Lair","Логово"},{"Locus","Локус"},
        {"Sphere","Сфера"},{"Town","Город"},{"Mine","Шахта"},{"Power-Plant","Электростанция"},{"Tower","Башня"},
        {"Equipment","Снаряжение"},{"Aura","Аура"},{"Saga","Сага"},{"Class","Класс"},{"Case","Дело"},
        {"Room","Комната"},{"Role","Роль"},{"Vehicle","Машина"},{"Spacecraft","Корабль"},{"Food","Еда"},
        {"Treasure","Клад"},{"Clue","Улика"},{"Blood","Кровь"},{"Map","Карта"},{"Powerstone","Камень силы"},
        {"Incubator","Инкубатор"},{"Junk","Хлам"},{"Shard","Осколок"},{"Shrine","Святилище"},{"Curse","Проклятие"},
        {"Rune","Руна"},{"Background","Предыстория"},{"Adventure","Приключение"},{"Omen","Знамение"},{"Lesson","Урок"},
        {"Arcane","Тайна"},{"Trap","Ловушка"},{"Siege","Осада"},{"Fortification","Укрепление"},{"Bobblehead","Болванчик"},
        {"Human","Человек"},{"Warrior","Воин"},{"Soldier","Солдат"},{"Knight","Рыцарь"},{"Wizard","Чародей"},
        {"Cleric","Священник"},{"Rogue","Бродяга"},{"Shaman","Шаман"},{"Druid","Друид"},{"Scout","Разведчик"},
        {"Ranger","Следопыт"},{"Monk","Монах"},{"Artificer","Механик"},{"Advisor","Советник"},{"Noble","Дворянин"},
        {"Citizen","Горожанин"},{"Hero","Герой"},{"Villain","Злодей"},{"Spy","Шпион"},{"Assassin","Убийца"},
        {"Berserker","Берсерк"},{"Pirate","Пират"},{"Pilot","Пилот"},{"Ally","Союзник"},{"Rebel","Повстанец"},
        {"Mercenary","Наёмник"},{"Ninja","Ниндзя"},{"Samurai","Самурай"},{"Warlock","Колдун"},{"Bard","Бард"},
        {"Peasant","Крестьянин"},{"Detective","Детектив"},{"Archer","Лучник"},{"Barbarian","Варвар"},{"Nomad","Кочевник"},
        {"Mystic","Мистик"},{"Spellshaper","Маг"},{"Scientist","Учёный"},{"Doctor","Доктор"},{"Performer","Артист"},
        {"Clown","Клоун"},{"Mount","Скакун"},{"Outlaw","Преступник"},{"Survivor","Выживший"},{"Bardic","Бард"},
        {"Rhino","Носорог"},{"Dragon","Дракон"},{"Angel","Ангел"},{"Demon","Демон"},{"Devil","Дьявол"},
        {"Imp","Бес"},{"Elf","Эльф"},{"Goblin","Гоблин"},{"Zombie","Зомби"},{"Vampire","Вампир"},
        {"Skeleton","Скелет"},{"Spirit","Дух"},{"Elemental","Элементаль"},{"Beast","Зверь"},{"Bird","Птица"},
        {"Cat","Кошка"},{"Dog","Пёс"},{"Wolf","Волк"},{"Werewolf","Оборотень"},{"Bear","Медведь"},
        {"Boar","Вепрь"},{"Snake","Змея"},{"Spider","Паук"},{"Insect","Насекомое"},{"Treefolk","Древень"},
        {"Merfolk","Мерфолк"},{"Giant","Гигант"},{"Dwarf","Гном"},{"Gnome","Гном"},{"Halfling","Полурослик"},
        {"Orc","Орк"},{"Troll","Тролль"},{"Ogre","Огр"},{"Minotaur","Минотавр"},{"Centaur","Кентавр"},
        {"Sphinx","Сфинкс"},{"Hydra","Гидра"},{"Wurm","Вурм"},{"Dinosaur","Динозавр"},{"Sliver","Щепка"},
        {"Eldrazi","Эльдрази"},{"Phyrexian","Фирексиец"},{"Construct","Конструкция"},{"Golem","Голем"},{"Thopter","Топтер"},
        {"Servo","Сервотрон"},{"Myr","Миэр"},{"Drone","Дрон"},{"Shapeshifter","Перевёртыш"},{"Illusion","Иллюзия"},
        {"Nightmare","Кошмар"},{"Horror","Ужас"},{"Ooze","Тина"},{"Fungus","Гриб"},{"Saproling","Сапролинг"},
        {"Plant","Растение"},{"Wall","Стена"},{"Rat","Крыса"},{"Mouse","Мышь"},{"Rabbit","Кролик"},
        {"Squirrel","Белка"},{"Frog","Лягушка"},{"Lizard","Ящерица"},{"Otter","Выдра"},{"Raccoon","Енот"},
        {"Bat","Летучая мышь"},{"Fox","Лиса"},{"Badger","Барсук"},{"Possum","Опоссум"},{"Armadillo","Броненосец"},
        {"Turtle","Черепаха"},{"Fish","Рыба"},{"Shark","Акула"},{"Whale","Кит"},{"Kraken","Кракен"},
        {"Leviathan","Левиафан"},{"Octopus","Осьминог"},{"Serpent","Змей"},{"Crab","Краб"},{"Scorpion","Скорпион"},
        {"Wraith","Призрак"},{"Shade","Тень"},{"Specter","Привидение"},{"Avatar","Аватара"},{"God","Бог"},
        {"Demigod","Полубог"},{"Archon","Архонт"},{"Pegasus","Пегас"},{"Unicorn","Единорог"},{"Horse","Лошадь"},
        {"Elephant","Слон"},{"Ox","Бык"},{"Goat","Коза"},{"Sheep","Овца"},{"Elk","Лось"},
        {"Ape","Обезьяна"},{"Monkey","Обезьяна"},{"Jackal","Шакал"},{"Hyena","Гиена"},{"Coyote","Койот"},
        {"Phoenix","Феникс"},{"Griffin","Грифон"},{"Hippogriff","Гиппогриф"},{"Drake","Дрейк"},{"Wyvern","Виверна"},
        {"Gargoyle","Гаргулья"},{"Gorgon","Горгона"},{"Harpy","Гарпия"},{"Siren","Сирена"},{"Faerie","Фея"},
        {"Dryad","Дриада"},{"Nymph","Нимфа"},{"Satyr","Сатир"},{"Kithkin","Кискин"},{"Kor","Кор"},
        {"Vedalken","Ведалкен"},{"Aetherborn","Эфирид"},{"Loxodon","Локсодон"},{"Leonin","Леонин"},{"Viashino","Виашино"},
        {"Kobold","Кобольд"},{"Gremlin","Гремлин"},{"Cyclops","Циклоп"},{"Djinn","Джинн"},{"Efreet","Ифрит"},
        {"Manticore","Мантикора"},{"Chimera","Химера"},{"Basilisk","Василиск"},{"Cockatrice","Василиск"},{"Crocodile","Крокодил"},
        {"Hippo","Бегемот"},{"Wolverine","Росомаха"},{"Weasel","Ласка"},{"Hamster","Хомяк"},{"Mole","Крот"},
        {"Skunk","Скунс"},{"Snail","Улитка"},{"Slug","Слизень"},{"Leech","Пиявка"},{"Worm","Червь"},
        {"Pest","Вредитель"},{"Germ","Микроб"},{"Scarecrow","Пугало"},{"Toy","Игрушка"},{"Mutant","Мутант"},
        {"Robot","Робот"},{"Alien","Пришелец"},{"Cyborg","Киборг"},{"Dalek","Далек"},{"Time","Времени"},
        {"Lord","Повелитель"},{"Reflection","Отражение"},{"Incarnation","Воплощение"},{"Praetor","Претор"},{"Elder","Старейшина"},
        {"Bison","Бизон"},{"Bender","Маг стихии"},
    };
    if (w.empty()) return nullptr;
    char c0 = w[0];
    for (const auto& p : kSubs) {
        if (p.en[0] == c0 && w == p.en) return p.ru;
    }
    return nullptr;
}

static std::string_view trimAscii(std::string_view s) {
    while (!s.empty() && static_cast<unsigned char>(s.front()) <= ' ') s.remove_prefix(1);
    while (!s.empty() && static_cast<unsigned char>(s.back()) <= ' ') s.remove_suffix(1);
    return s;
}

static bool translateTypeline(const std::string& s, std::string* out) {
    if (s.empty() || s.size() > 260) return false;
    std::string_view colorTag;
    if (s.size() >= 5 && s[0] == '<' && s[1] == '#') {
        size_t end = s.find('>');
        if (end != std::string::npos && end >= 4 && end <= 12) colorTag = std::string_view(s.data(), end + 1);
    }

    char plainBuf[264];
    size_t plen = 0;
    bool inTag = false;
    for (char ch : s) {
        if (ch == '<') inTag = true;
        else if (ch == '>' && inTag) inTag = false;
        else if (!inTag) plainBuf[plen++] = ch;
    }
    std::string_view trimmed = trimAscii(std::string_view(plainBuf, plen));
    if (trimmed.empty()) return false;

    std::string_view left = trimmed, right;
    bool hasRight = false;
    size_t sep = trimmed.find(" \xE2\x80\x94 "); // " — "
    if (sep != std::string_view::npos) {
        left = trimAscii(trimmed.substr(0, sep));
        right = trimAscii(trimmed.substr(sep + 5));
        hasRight = true;
    } else if ((sep = trimmed.find(" - ")) != std::string_view::npos) {
        left = trimAscii(trimmed.substr(0, sep));
        right = trimAscii(trimmed.substr(sep + 3));
        hasRight = true;
    }

    std::string_view lwords[5];
    size_t lwCount = 0;
    size_t p = 0;
    while (p < left.size()) {
        while (p < left.size() && static_cast<unsigned char>(left[p]) <= ' ') p++;
        if (p >= left.size()) break;
        size_t e = p;
        while (e < left.size() && static_cast<unsigned char>(left[e]) > ' ') e++;
        if (lwCount >= 5) return false;
        lwords[lwCount++] = left.substr(p, e - p);
        p = e;
    }
    if (lwCount == 0) return false;

    // Сначала быстро проверяем, что все слова слева — настоящие типы/супертипы MTG (0 аллокаций при отказе!)
    Gender headGender = Gender::Neut;
    for (size_t i = lwCount; i-- > 0;) {
        const char* dummy = nullptr;
        Gender g = Gender::Neut;
        if (lookupNounType(lwords[i], &dummy, &g)) { headGender = g; break; }
    }
    const char* lru[5];
    for (size_t i = 0; i < lwCount; i++) {
        const char* noun = nullptr;
        Gender g = Gender::Neut;
        if (lookupNounType(lwords[i], &noun, &g)) {
            lru[i] = noun;
        } else if (const char* sup = lookupSupertype(lwords[i], headGender)) {
            lru[i] = sup;
        } else {
            return false;
        }
    }

    std::string res;
    res.reserve(s.size() + 32);
    if (!colorTag.empty()) res.append(colorTag.data(), colorTag.size());
    for (size_t i = 0; i < lwCount; i++) {
        if (i > 0) res.push_back(' ');
        res.append(lru[i]);
    }
    if (hasRight && !right.empty()) {
        res.append(" \xE2\x80\x94 ");
        size_t rp = 0;
        bool first = true;
        while (rp < right.size()) {
            while (rp < right.size() && static_cast<unsigned char>(right[rp]) <= ' ') rp++;
            if (rp >= right.size()) break;
            size_t re = rp;
            while (re < right.size() && static_cast<unsigned char>(right[re]) > ' ') re++;
            std::string_view rw = right.substr(rp, re - rp);
            if (!first) res.push_back(' ');
            first = false;
            if (const char* sru = lookupSubtype(rw)) res.append(sru);
            else res.append(rw.data(), rw.size());
            rp = re;
        }
    }
    if (!colorTag.empty()) res.append("</color>");
    if (res == s) return false;
    *out = std::move(res);
    return true;
}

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
    std::string u8 = utf16to8(s, n);
    if (translateTypeline(u8, &r.dyn)) {
        r.kind = Kind::Dynamic;
        return r;
    }
    if (rx_.empty()) return r;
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
