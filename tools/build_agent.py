#!/usr/bin/env python3
"""Собирает один самодостаточный файл агента: mtga_ru.js + вшитый словарь.

Зачем вшивать: тогда на телефоне не появляется ни одного нашего файла —
скрипт целиком приходит с ПК по adb/frida. Ничего не остаётся в /sdcard
и ничего не попадает в каталоги игры.

Запуск: python3 build_agent.py
"""
import json
import os

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.normpath(os.path.join(HERE, "..", "app", "src", "main", "assets", "agent.js"))
DICT = os.path.join(HERE, "ru_exact.json")
OUT = os.path.join(HERE, "mtga_ru.built.js")


def main():
    if not os.path.exists(DICT):
        raise SystemExit("нет ru_exact.json — сначала python3 build_dict.py")
    with open(DICT, encoding="utf-8") as fh:
        data = json.load(fh)
    with open(SRC, encoding="utf-8") as fh:
        src = fh.read()

    head = "var __RU_DICT__ = " + json.dumps(data, ensure_ascii=False, separators=(",", ":")) + ";\n"
    with open(OUT, "w", encoding="utf-8") as fh:
        fh.write(head)
        fh.write(src)

    print(f"{OUT}: {os.path.getsize(OUT)/1024/1024:.1f} МБ, {len(data)} пар")


if __name__ == "__main__":
    main()
