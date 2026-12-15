// Проверка ядра на ПК: читает dict.bin и строки (по одной JSON-строке на строку файла
// не нужна — вход в UTF-16LE: u32 длина + символы), печатает результат перевода в UTF-8.
//   core_test dict.bin input.bin > out.txt
#include <cstdio>
#include <fstream>
#include <iterator>
#include <vector>
#include "../src/core.h"

int main(int argc, char** argv) {
    std::ifstream df(argv[1], std::ios::binary);
    std::vector<char> d((std::istreambuf_iterator<char>(df)), {});
    std::ifstream in(argv[2], std::ios::binary);
    std::vector<char> raw((std::istreambuf_iterator<char>(in)), {});
    mtgaru::Dict dict;
    std::string err;
    if (!dict.open(d.data(), d.size(), &err)) { fprintf(stderr, "open: %s\n", err.c_str()); return 1; }
    size_t p = 0;
    while (p + 4 <= raw.size()) {
        uint32_t n = *reinterpret_cast<uint32_t*>(&raw[p]);
        const uint16_t* s = reinterpret_cast<const uint16_t*>(&raw[p + 4]);
        p += 4 + n * 2;
        mtgaru::Result r = dict.translate(s, n);
        std::string out;
        if (r.kind == mtgaru::Kind::Dict) { uint32_t l; const uint16_t* t = dict.str(r.val, &l); out = "D" + mtgaru::utf16to8(t, l); }
        else if (r.kind == mtgaru::Kind::Dynamic) out = "D" + r.dyn;
        else out = "-";
        for (char& c : out) if (c == '\n') c = '\x01';
        printf("%s\n", out.c_str());
    }
    return 0;
}
