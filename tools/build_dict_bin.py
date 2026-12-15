#!/usr/bin/env python3
"""Эталонная сборка dict.bin (формат — native/src/dict_format.h) из pack.json.

Лаунчер собирает тот же файл сам (DictBin.java); этот скрипт нужен для проверки
на ПК: обе реализации обязаны давать побайтно одинаковый результат.

    python3 tools/build_dict_bin.py pack.json dict.bin [--flags N] [--port 8737] [--db Raw_CardDatabase.mtga]

С --db добавляются те же пары раскрытия, что в DictBin.expand: {oX} → значок маны,
CARDNAME → название карты, варианты Formatted = 1 (<nobr>/<i>/<b>, префикс Алхимии).
"""
import json
import re
import sqlite3
import struct
import sys

MAGIC = 0x5552544D
VERSION = 1
FNV_OFF = 0xCBF29CE484222325
FNV_PRIME = 0x100000001B3
MASK64 = (1 << 64) - 1
EMPTY = 0xFFFFFFFF

# \s из JavaScript
WS = {0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20, 0xA0, 0x1680, 0x2028, 0x2029, 0x202F, 0x205F,
      0x3000, 0xFEFF} | set(range(0x2000, 0x200B))


def units(s):
    b = s.encode('utf-16-le', 'surrogatepass')
    return list(struct.unpack('<%dH' % (len(b) // 2), b))


def fnv(u):
    h = FNV_OFF
    for c in u:
        h ^= c
        h = (h * FNV_PRIME) & MASK64
    return h


def lower(c):
    if 0x41 <= c <= 0x5A:
        return c + 32
    if 0xC0 <= c <= 0xDE and c != 0xD7:
        return c + 32
    return c


def norm(u):
    """Тег <…> (1–120 символов без < >) убирается без пробела, пробелы схлопываются,
    края обрезаются, A–Z и Latin-1 — в нижний регистр. Та же функция — в core.cpp и DictBin.java."""
    out = []
    pend = False
    n = len(u)
    i = 0
    while i < n:
        c = u[i]
        if c == 0x3C:  # <
            j = i + 1
            m = -1
            while j < n and j <= i + 121:
                if u[j] == 0x3E:
                    if j > i + 1:
                        m = j
                    break
                if u[j] == 0x3C:
                    break
                j += 1
            if m >= 0:
                i = m + 1
                continue
        if c in WS:
            pend = len(out) > 0
            i += 1
            continue
        if pend:
            out.append(0x20)
            pend = False
        out.append(lower(c))
        i += 1
    return out


def cap_for(n):
    c = 16
    while c < n * 2:
        c <<= 1
    return c


def build(pairs, flags=0, port=8737):
    pool = bytearray()

    def put(u):
        off = len(pool)
        pool.extend(struct.pack('<I', len(u)))
        pool.extend(struct.pack('<%dH' % len(u), *u))
        while len(pool) % 4:
            pool.append(0)
        return off

    exact, normal, rx = [], [], []
    seen = set()
    for k, v in pairs:
        if not isinstance(v, str) or v == '' or not isinstance(k, str) or k == '':
            continue
        vu = units(v)
        if k.startswith('r:'):
            rx.append((put(units(k[2:])), put(vu)))
            continue
        ku = units(k)
        vo = put(vu)
        exact.append((fnv(ku), vo))
        nk = norm(ku)
        if nk:
            h = fnv(nk)
            if h not in seen:
                seen.add(h)
                normal.append((h, vo))
    while len(pool) % 8:
        pool.append(0)

    def table(entries):
        cap = cap_for(len(entries))
        slots = [None] * cap
        for h, vo in entries:
            i = h & (cap - 1)
            while slots[i] is not None:
                i = (i + 1) & (cap - 1)
            slots[i] = (h, vo, 0)
        out = bytearray()
        for s in slots:
            out.extend(struct.pack('<QII', *(s if s else (0, EMPTY, 0))))
        return cap, out

    ecap, etab = table(exact)
    ncap, ntab = table(normal)
    pool_off = 64
    exact_off = pool_off + len(pool)
    norm_off = exact_off + len(etab)
    rx_off = norm_off + len(ntab)
    rxb = b''.join(struct.pack('<II', a, b) for a, b in rx)
    hdr = struct.pack('<16I', MAGIC, VERSION, flags, port, ecap, exact_off, ncap, norm_off,
                      len(rx), rx_off, pool_off, len(pool), len(exact) + len(rx), 0, 0, 0)
    return hdr + bytes(pool) + bytes(etab) + bytes(ntab) + rxb


ARENA_A = '<sprite="SpriteSheet_MiscIcons" name="arena_a">'
MANA_TOKEN = re.compile(r'\{o([A-Za-z0-9/o]+)\}')


def mana_to_sprite(s):
    if '{o' not in s:
        return s

    def rep(m):
        return ''.join('<sprite="SpriteSheet_ManaIcons" name="x%s" color="#FFFFFF">' % p.replace('/', '')
                       for p in m.group(1).split('o') if p)
    return MANA_TOKEN.sub(rep, s)


def strip_fmt(s):
    for t in ('<nobr>', '</nobr>', '<i>', '</i>', '<b>', '</b>'):
        s = s.replace(t, '')
    return s


def parse_ability_ids(ids):
    """Как Cards.parseAbilityIds: «123:4,567» / «[1,2]» → [123, 567], не больше 40, без повторов."""
    out = []
    if ids is None:
        return out
    parts = re.split(r'[,;\s]+', str(ids).replace('[', '').replace(']', '').replace('"', ''))
    for p in parts:
        if len(out) >= 40:
            break
        p = p.strip().split(':', 1)[0].strip()
        if not p:
            continue
        try:
            i = int(p)
        except ValueError:
            continue
        if i > 0 and i not in out and -2**31 <= i < 2**31:
            out.append(i)
    return out


def read_plan(db_path):
    plan = {'abilities': {}, 'cards': [], 'formatted': [], 'needed': set()}
    db = sqlite3.connect('file:%s?mode=ro' % db_path, uri=True)
    try:
        try:
            for aid, loc in db.execute('select a.Id, l.Loc from Abilities a join Localizations_enUS l '
                                       'on l.LocId = a.TextId where l.Formatted in (0, 1)'):
                if not isinstance(loc, str) or 'CARDNAME' not in loc:
                    continue
                lst = plan['abilities'].setdefault(aid, [])
                if loc not in lst:
                    lst.append(loc)
                plan['needed'].add(loc)
        except sqlite3.Error:
            pass
        if plan['abilities']:
            try:
                for title, ab in db.execute('select l.Loc, cd.AbilityIds from Cards cd join Localizations_enUS l '
                                            "on l.LocId = cd.TitleId where cd.AbilityIds is not null and cd.AbilityIds <> ''"):
                    if not title:
                        continue
                    ids = [a for a in parse_ability_ids(ab) if a in plan['abilities']]
                    if ids:
                        plan['cards'].append((title, ids))
                        plan['needed'].add(title)
            except sqlite3.Error:
                pass
        try:
            for (loc,) in db.execute('select distinct Loc from Localizations_enUS where Formatted = 1'):
                if not loc:
                    continue
                plain = strip_fmt(loc)
                if plain == loc and not plain.startswith(ARENA_A):
                    continue
                plan['formatted'].append(loc)
                plan['needed'].add(loc)
                plan['needed'].add(plain)
                if plain.startswith(ARENA_A):
                    plan['needed'].add(plain[len(ARENA_A):].strip())
        except sqlite3.Error:
            pass
    finally:
        db.close()
    return plan


def expand(pairs, plan):
    """Пары раскрытия — в том же порядке, что DictBin.expand."""
    pack_h, mana, vals = set(), [], {}
    for k, v in pairs:
        if not isinstance(k, str) or not isinstance(v, str) or not k or not v or k.startswith('r:'):
            continue
        pack_h.add(fnv(units(k)))
        if '{o' in k:
            mana.append((k, v))
        if plan is not None and k in plan['needed']:
            vals[k] = v
    out, seen = [], set()

    def add(k, v):
        if not k or not v or fnv(units(k)) in pack_h or k in seen:
            return
        seen.add(k)
        out.append((k, v))

    for k, v in mana:
        add(mana_to_sprite(k), mana_to_sprite(v))
    if plan is None:
        return out
    for title_en, ids in plan['cards']:
        title_ru = vals.get(title_en) or title_en
        for aid in ids:
            for t_en in plan['abilities'][aid]:
                t_ru = vals.get(t_en)
                if not t_ru:
                    continue
                add(mana_to_sprite(t_en.replace('CARDNAME', title_en)),
                    mana_to_sprite(t_ru.replace('CARDNAME', title_ru)))
    for loc in plan['formatted']:
        if loc in vals:
            continue
        plain = strip_fmt(loc)
        ru = vals.get(plain)
        if ru:
            add(loc, ru)
        elif plain.startswith(ARENA_A):
            base_ru = vals.get(plain[len(ARENA_A):].strip())
            if base_ru:
                add(loc, ARENA_A + base_ru)
    return out


def main():
    a = sys.argv[1:]
    flags, port, db = 3, 8737, None
    if '--flags' in a:
        i = a.index('--flags'); flags = int(a[i + 1]); del a[i:i + 2]
    if '--port' in a:
        i = a.index('--port'); port = int(a[i + 1]); del a[i:i + 2]
    if '--db' in a:
        i = a.index('--db'); db = a[i + 1]; del a[i:i + 2]
    with open(a[0], encoding='utf-8') as f:
        pairs = json.load(f, object_pairs_hook=list)
    extra = expand(pairs, read_plan(db) if db else None)
    if extra:
        print('раскрыто дополнительно: %d пар' % len(extra))
    data = build(pairs + extra, flags, port)
    with open(a[1], 'wb') as f:
        f.write(data)
    print('dict.bin: %d байт, пар %d' % (len(data), len(pairs)))


if __name__ == '__main__':
    main()
