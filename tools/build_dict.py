#!/usr/bin/env python3
"""Собирает словарь из пака руссификатора (XUnity.AutoTranslator) в JSON.

Вход : BepInEx/Translation/ru/Text/*.txt  (формат "english=русский")
Выход: ru_exact.json  — ключ как в игре (с rich-text тегами), точное совпадение
       ru_norm.json   — ключ нормализованный (теги срезаны, пробелы сжаты, нижний регистр)
       stats.json     — отчёт

Запуск: python3 build_dict.py [путь_к_папке_Text]
"""
import json
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_SRC = os.path.expanduser(
    "~/Downloads/Magic/MagicTheGathering 08-11-26/BepInEx/Translation/ru/Text"
)
FILES = ["Card text.txt", "Интерфейс.txt", "Mechanics.txt"]

TAG = re.compile(r"<[^>]{1,40}>")


def norm(s: str) -> str:
    return re.sub(r"\s+", " ", TAG.sub(" ", s)).strip().lower()


ESC = {"n": "\n", "r": "\r", "t": "\t", "=": "=", "/": "/", "\\": "\\"}


def unescape(s: str) -> str:
    """Экранирование XUnity: \\n \\r \\t \\= \\/ \\\\. Прочее (\\. \\+ \\1 в регулярках) — как есть."""
    out, i = [], 0
    while i < len(s):
        c = s[i]
        if c == "\\" and i + 1 < len(s) and s[i + 1] in ESC:
            out.append(ESC[s[i + 1]])
            i += 2
            continue
        out.append(c)
        i += 1
    return "".join(out)


def separator(line: str) -> int:
    """Первый неэкранированный '=' вне тегов <…> (как в лаунчере, PackStore.findSeparator)."""
    depth, first, i = 0, -1, 0
    while i < len(line):
        c = line[i]
        if c == "\\":
            i += 2
            continue
        if c == "<":
            depth += 1
        elif c == ">" and depth > 0:
            depth -= 1
        elif c == "=":
            if depth == 0:
                return i
            if first < 0:
                first = i
        i += 1
    return first


def parse(path: str):
    out = []
    with open(path, encoding="utf-8-sig", errors="replace") as fh:
        for line in fh:
            line = line.rstrip("\r\n")
            if not line.strip() or line.lstrip().startswith("//"):
                continue
            if line.startswith('r:"'):
                # регулярка XUnity -> ключ "r:<шаблон>", агент применяет её как RegExp
                sep = line.find('"=r:"')
                if sep < 0 or not line.endswith('"'):
                    continue
                pat, rep = line[3:sep], line[sep + 5:-1]
                if pat and rep:
                    out.append(("r:" + unescape(pat), unescape(rep)))
                continue
            if line.startswith('sr:"'):
                continue
            eq = separator(line)
            if eq <= 0:
                continue
            k, v = unescape(line[:eq]), unescape(line[eq + 1:])
            if not k or not v:
                continue
            out.append((k, v))
    return out


def main():
    src = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_SRC
    exact, norm_map, stats = {}, {}, {}

    for name in FILES:
        path = os.path.join(src, name)
        if not os.path.exists(path):
            print(f"! нет файла {path}")
            continue
        pairs = parse(path)
        add_e = add_n = col = 0
        for k, v in pairs:
            if exact.get(k) != v:
                exact[k] = v
                add_e += 1
            if k.startswith("r:"):
                continue
            nk = norm(k)
            if not nk or not v:
                continue
            if nk in norm_map:
                if norm_map[nk] != v:
                    col += 1
                continue
            norm_map[nk] = v
            add_n += 1
        stats[name] = {"pairs": len(pairs), "exact_new": add_e, "norm_new": add_n, "norm_collisions": col}

    with open(os.path.join(HERE, "ru_exact.json"), "w", encoding="utf-8") as fh:
        json.dump(exact, fh, ensure_ascii=False, separators=(",", ":"))
    with open(os.path.join(HERE, "ru_norm.json"), "w", encoding="utf-8") as fh:
        json.dump(norm_map, fh, ensure_ascii=False, separators=(",", ":"))

    stats["total_exact"] = len(exact)
    stats["total_norm"] = len(norm_map)
    stats["bytes_exact_kb"] = round(os.path.getsize(os.path.join(HERE, "ru_exact.json")) / 1024)
    stats["bytes_norm_kb"] = round(os.path.getsize(os.path.join(HERE, "ru_norm.json")) / 1024)
    with open(os.path.join(HERE, "stats.json"), "w", encoding="utf-8") as fh:
        json.dump(stats, fh, ensure_ascii=False, indent=2)
    print(json.dumps(stats, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
