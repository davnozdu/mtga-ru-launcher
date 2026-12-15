# Заметка для доработки Android-лаунчера (`mtga-ru-launcher`): раскрытие `{oX}` и `CARDNAME`

## Проблема (подтверждена на реальных картах, например `Rough Rhino Cavalry`)
Когда перевод собирается нейросетью из `Raw_CardDatabase_*.mtga`, в `pack.json` попадают сырые шаблоны базы игры:
- **~9 200+ строк** содержат сырые токены маны `{o8}`, `{oT}`, `{oW}`, `{oU}`, `{oB}`, `{oR}`, `{oG}`, `{oX}`, `{oC}`, `{oE}`:
  ```text
  Exhaust — {o8}: Put two +1/+1 counters on CARDNAME. It gains trample until end of turn.
  ```
- **~9 100+ строк** содержат сырой плейсхолдер `CARDNAME`.

При отрисовке карты в `TMPro.TMP_Text.set_text(string)` игра **уже подставила**:
1. вместо `{o8}` — rich-text тег `<sprite="SpriteSheet_ManaIcons" name="x8" color="#FFFFFF">`;
2. вместо `CARDNAME` — реальное английское название карты (`Rough Rhino Cavalry`).

Так как `normalize()` в `core.cpp` / `DictBin.java` вырезает `<...>` теги (`<sprite=...>` исчезает), а `{o8}` и `CARDNAME` в ключе словаря остаются, **ключи не совпадают**, и описание карты остаётся на английском (хотя название карты и ключевые слова вроде `Firebending 2` переводятся).

## Как исправить при сборке `dict.bin` (в `DictBin.java` или `PackStore.java`)
Перед хешированием пар в `dict.bin` (не трогая исходный `pack.json`, чтобы не раздувать JSON и не ломать повторный экспорт):

1. **Раскрыть токены маны `{o<CODE>}` → `<sprite="SpriteSheet_ManaIcons" name="x<CODE>" color="#FFFFFF">`:**
   - Регулярка: `\{o([A-Za-z0-9/]+)\}` → `<sprite="SpriteSheet_ManaIcons" name="x" + code.replace("/", "") + "\" color=\"#FFFFFF\">`
   - Применять и к ключу, и к значению (тогда в игре и ключ совпадёт через `normalize()`, и в русском тексте отрисуются настоящие иконки маны вместо текста `{o8}`).
   - Если в ключе было `{o...}`, добавлять раскрытую пару в словарь (оригинальную можно оставить).

2. **Раскрыть `CARDNAME` по локальной копии `Raw_CardDatabase_*.mtga`:**
   - Прочитать `Abilities` (`SELECT a.Id, l.Loc FROM Abilities a JOIN Localizations_enUS l ON l.LocId = a.TextId WHERE l.Formatted IN (0, 1)`), отфильтровать строки с `CARDNAME`.
   - Пройти по `Cards` (`SELECT l.Loc, cd.AbilityIds FROM Cards cd JOIN Localizations_enUS l ON l.LocId = cd.TitleId`).
   - Для каждого `abilityId` из `AbilityIds` (часть до `:`) найти текст `t_en`, проверить наличие перевода `t_ru = pack.get(t_en)`.
   - Подставить:
     - `key = manaToSprite(t_en.replace("CARDNAME", title_en))`
     - `val = manaToSprite(t_ru.replace("CARDNAME", pack.getOrDefault(title_en, title_en)))`
   - Добавить `(key, val)` в `dict.bin`.

3. **Регулярки `r:"..."`:**
   - При создании нового пака с нуля из нейросети не забывать сохранять ~274 регулярки `r:"..."` из базового пака (`Card text.txt` / `Интерфейс.txt` / `Mechanics.txt`) — они отвечают за динамические счётчики, `Kicker <sprite=...>`, `0/60 Cards` и т. д.

## Бонус (если портировать на Unity 6000 x64 Mono):
- На Unity 6000 x64 Mono обязательно использовать **64-битные** `mono_gchandle_new_v2` / `mono_gchandle_get_target_v2` / `mono_gchandle_free_v2` (v1 обрезает указатели выше 4 ГБ до 32 бит).
- При хуке `TMPro.TMP_Text.SetText/2` обязательно проверять, что 2-й параметр имеет тип `MONO_TYPE_BOOLEAN` (`0x02`), чтобы не зацепить `SetText(string, float)` (где `float` передаётся в `XMM2`).


---

## 3. Проблема `<nobr>` / `<i>` и Алхимии (`arena_a`) в названиях и способностях

В `Raw_CardDatabase_*.mtga` колонка `Formatted = 1` оборачивает дефисные слова в `<nobr>...</nobr>`, курсив в `<i>...</i>`, а перебалансированные карты Алхимии — в префикс `<sprite="SpriteSheet_MiscIcons" name="arena_a">`. Из-за этого ~2920 уже переведённых строк (368 названий + 2306 способностей + 246 карт Алхимии) не совпадали по точному ключу с `Formatted = 0`.

**Исправление при сборке `dict.bin`:** для каждой строки `Formatted = 1`, которой нет в словаре, снимать `<nobr></nobr><i></i><b></b>` (и при наличии префикса `<sprite="SpriteSheet_MiscIcons" name="arena_a">` искать базовое название и дописывать этот префикс к русскому переводу).
