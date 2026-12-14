/*
 * mtga_ru.js — русский оверлей для MTG Arena на Android (IL2CPP, arm64).
 *
 * Принцип: ничего не пишем в файлы игры. Ни APK, ни /sdcard/Android/data/com.wizards.mtga,
 * ни shared_prefs. Язык клиента остаётся en-US. Подмена происходит в памяти процесса
 * на уровне рендера текста (TMPro.TMP_Text), то есть в момент, когда строка уже получена
 * от игры, но ещё не отрисована.
 *
 * Почему это не отваливается от обновлений:
 *   - методы ищутся по ИМЕНАМ классов/методов через API il2cpp, а не по адресам/офсетам;
 *   - контент игры (карты, БД, бандлы) вообще не участвует: он и так приходит в en-US;
 *   - словарь привязан к английскому тексту, а не к ID карт;
 *   - любая ошибка = fail-open: строка остаётся английской, игра не падает.
 *
 * Запуск (ПК + телефон по USB):
 *   frida -U -f com.wizards.mtga -l mtga_ru.built.js
 *
 * Файл mtga_ru.built.js = этот файл + вшитый словарь (собирается build_agent.py).
 */

'use strict';

const CFG = {
  dictFile: '/data/local/tmp/mtga-ru/ru_exact.json', // только если словарь не вшит в скрипт
  maxLen: 1500,       // длиннее — не трогаем (текст правил карт ~ до 1000)
  maxRoots: 2048,     // сколько созданных строк держим от GC
  cacheSize: 40000,
  fontFix: true,      // ставим фирменный RU-фолбэк вперёд: без этого кириллица берётся из JP-шрифта и выглядит растянутой
  strCacheSize: 4096, // кэш готовых строк il2cpp: одна и та же надпись не создаётся заново
  fit: true,          // режим умещения: русский длиннее английского — поле может уменьшить шрифт
  fitMinScale: 0.7,   // но не мельче 70% от исходного размера
  verbose: false,
  waitMs: 40000,      // сколько ждать загрузки il2cpp и классов
};

function say(m) { console.log('[mtga-ru] ' + m); }

// Настройки из лаунчера (вписываются в run.js при сборке). По умолчанию всё выключено.
//   marquee  — листание текста, который не влез даже уменьшенным шрифтом;
//   original — переключатель «русский ↔ оригинал» с плитки в шторке.
let OPTS = {};
try { if (typeof __RU_OPTS__ !== 'undefined' && __RU_OPTS__) OPTS = __RU_OPTS__; } catch (e) { }
CFG.marquee = !!OPTS.marquee;
CFG.original = !!OPTS.original;
CFG.port = OPTS.port || 8737;

/* ------------------------------------------------------------------ словарь */

let EX = null;
try {
  if (typeof __RU_DICT__ !== 'undefined' && __RU_DICT__) EX = __RU_DICT__;
} catch (e) { /* нет вшитого словаря */ }
if (!EX) {
  try { EX = JSON.parse(File.readAllText(CFG.dictFile)); }
  catch (e) { EX = null; }
}
if (!EX) {
  say('словарь не найден — нечего делать (собери mtga_ru.built.js через build_agent.py)');
} else {
  say('словарь: ' + Object.keys(EX).length + ' пар');
}

const TAG = /<[^<>]{1,120}>/g;   // значки <sprite=… name=… color=…> бывают длиннее 40
const WS = /\s+/g;
const CYR = /[\u0400-\u04FF]/;
const LATIN = /[A-Za-z]/;
// тег убираем без пробела: «named </i>Enterprise<i>.» → «named Enterprise.» (с пробелом выходило
// «Enterprise .», и цитата не совпадала со словарём); пробелы вокруг тегов в тексте и так есть
const normKey = (s) => s.replace(TAG, '').replace(WS, ' ').trim().toLowerCase();

let NM = null;
// регулярки из пака (строки XUnity r:"шаблон"=r:"замена" хранятся как ключ "r:шаблон")
const RX = [];
function buildNormIndex() {
  NM = Object.create(null);
  let n = 0, bad = 0;
  for (const k in EX) {
    if (!Object.prototype.hasOwnProperty.call(EX, k)) continue;
    if (k.startsWith('r:')) {
      try { RX.push([new RegExp(k.slice(2)), String(EX[k])]); } catch (e) { bad++; }
      continue;
    }
    const nk = normKey(k);
    if (!nk || NM[nk] !== undefined) continue;
    NM[nk] = EX[k];
    n++;
  }
  if (RX.length || bad) say('регулярок из пака: ' + RX.length + (bad ? ', не скомпилировалось ' + bad : ''));
  return n;
}

// динамические строки: время до конца события, счётчики и т.п.
// применяются, если точного и нормализованного совпадения нет
const REGEX = [
  [/^Starts in (.+)$/i, 'Начало через $1'],
  [/^Sign-up ends in (.+)$/i, 'Регистрация завершится через $1'],
  [/^Signups? close in (.+)$/i, 'Регистрация закроется через $1'],
  [/^Ends in (.+)$/i, 'Закончится через $1'],
  [/^(.+) ends in (.+)$/i, '$1 закончится через $2'],
  [/^(.+) starts in (.+)$/i, '$1 начнётся через $2'],
  [/^Time left[: ]+(.+)$/i, 'Осталось: $1'],
  [/^(\d+)\s+days? left$/i, 'Осталось дней: $1'],
  [/^(\d+)\s+hours? left$/i, 'Осталось часов: $1'],
  [/^(\d+)\s+minutes? left$/i, 'Осталось минут: $1'],
];

const memo = new Map();
function translate(src) {
  if (typeof src !== 'string' || src.length === 0 || src.length > CFG.maxLen) return null;
  const known = memo.get(src);                          // чаще всего строка уже встречалась
  if (known !== undefined) return known;
  if (!LATIN.test(src)) return null;                    // числа, таймеры, значки — мимо регулярок
  if (CYR.test(src)) return null;                       // уже русский
  let out = Object.prototype.hasOwnProperty.call(EX, src) ? EX[src] : undefined;
  if (out === undefined) out = NM[normKey(src)];
  if (out === undefined) {
    for (let i = 0; i < RX.length; i++) {
      if (RX[i][0].test(src)) { out = src.replace(RX[i][0], RX[i][1]); break; }
    }
  }
  if (out === undefined) {
    for (let i = 0; i < REGEX.length; i++) {
      if (REGEX[i][0].test(src)) { out = src.replace(REGEX[i][0], REGEX[i][1]); break; }
    }
  }
  if (out === undefined || out === src) out = null;
  if (memo.size >= CFG.cacheSize) memo.clear();
  memo.set(src, out);
  return out;
}

/* --------------------------------------------------------------- il2cpp API */

function waitFor(fn, label) {
  const t0 = Date.now();
  for (;;) {
    let v = null;
    try { v = fn(); } catch (e) { v = null; }
    if (v) return v;
    if (Date.now() - t0 > CFG.waitMs) { say('таймаут ожидания: ' + label); return null; }
    Thread.sleep(0.2);
  }
}

function readStr(p, maxChars) {
  if (!p || p.isNull()) return null;
  try {
    const len = p.add(16).readS32();
    if (len <= 0 || len > (maxChars || 4096)) return null;
    return p.add(20).readUtf16String(len);
  } catch (e) { return null; }
}

function start() {
  if (!EX) return;
  const nNorm = buildNormIndex();
  say('норм. индекс: ' + nNorm);

  const lib = waitFor(() => Process.findModuleByName('libil2cpp.so'), 'libil2cpp.so');
  if (!lib) return;

  const need = [
    'il2cpp_string_new', 'il2cpp_gchandle_new', 'il2cpp_gchandle_free',
    'il2cpp_domain_get', 'il2cpp_domain_get_assemblies', 'il2cpp_assembly_get_image',
    'il2cpp_class_from_name', 'il2cpp_class_get_method_from_name',
    'il2cpp_class_get_field_from_name', 'il2cpp_field_get_offset',
  ];
  const missing = need.filter((n) => !lib.findExportByName(n));
  if (missing.length) { say('нет экспортов: ' + missing.join(', ') + ' — хук невозможен, остаёмся на английском'); return; }

  const F = (name, ret, args) => new NativeFunction(lib.findExportByName(name), ret, args);
  const Fopt = (name, ret, args) => {
    const addr = lib.findExportByName(name);
    return addr ? new NativeFunction(addr, ret, args) : null;
  };
  const A = {
    strNew: F('il2cpp_string_new', 'pointer', ['pointer']),
    rootNew: F('il2cpp_gchandle_new', 'uint32', ['pointer', 'int']),
    rootFree: F('il2cpp_gchandle_free', 'void', ['uint32']),
    domain: F('il2cpp_domain_get', 'pointer', []),
    assemblies: F('il2cpp_domain_get_assemblies', 'pointer', ['pointer', 'pointer']),
    image: F('il2cpp_assembly_get_image', 'pointer', ['pointer']),
    klass: F('il2cpp_class_from_name', 'pointer', ['pointer', 'pointer', 'pointer']),
    method: F('il2cpp_class_get_method_from_name', 'pointer', ['pointer', 'pointer', 'int']),
    field: F('il2cpp_class_get_field_from_name', 'pointer', ['pointer', 'pointer']),
    fieldOff: F('il2cpp_field_get_offset', 'int', ['pointer']),
    methods: Fopt('il2cpp_class_get_methods', 'pointer', ['pointer', 'pointer']),
    methodName: Fopt('il2cpp_method_get_name', 'pointer', ['pointer']),
    paramCount: Fopt('il2cpp_method_get_param_count', 'uint32', ['pointer']),
    param: Fopt('il2cpp_method_get_param', 'pointer', ['pointer', 'uint32']),
    typeEnum: Fopt('il2cpp_type_get_type', 'int', ['pointer']),
  };

  function findClass(ns, name) {
    const d = A.domain();
    if (d.isNull()) return null;
    const size = Memory.alloc(Process.pointerSize);
    const asms = A.assemblies(d, size);
    if (asms.isNull()) return null;
    const count = Process.pointerSize === 8 ? size.readU64().toNumber() : size.readU32();
    if (count === 0 || count > 4096) return null;
    const nsS = Memory.allocUtf8String(ns);
    const nmS = Memory.allocUtf8String(name);
    for (let i = 0; i < count; i++) {
      const asm = asms.add(i * Process.pointerSize).readPointer();
      if (asm.isNull()) continue;
      const img = A.image(asm);
      if (img.isNull()) continue;
      const k = A.klass(img, nsS, nmS);
      if (!k.isNull()) return k;
    }
    return null;
  }

  const textKlass = waitFor(() => findClass('TMPro', 'TMP_Text'), 'TMPro.TMP_Text');
  if (!textKlass) { say('класс TMPro.TMP_Text не найден — остаёмся на английском'); return; }

  /*
   * --- кэш готовых строк ---
   * Раньше на каждый вывод переведённой надписи создавалась новая строка il2cpp (и нагрузка
   * на сборщик мусора игры). Строки .NET неизменяемы, поэтому одну и ту же можно отдавать
   * сколько угодно раз: держим её закреплённой, пока она в кэше. Вытеснение лишь снимает
   * закрепление — поле, которое её показывает, само держит ссылку.
   */
  const strCache = new Map();
  function il2str(text) {
    const hit = strCache.get(text);
    if (hit) {
      strCache.delete(text);          // освежаем позицию (LRU)
      strCache.set(text, hit);
      return hit.p;
    }
    const p = A.strNew(Memory.allocUtf8String(text));
    if (p.isNull()) return p;
    let h = 0;
    try { h = A.rootNew(p, 0); } catch (e) { }
    strCache.set(text, { p, h });
    if (strCache.size > CFG.strCacheSize) {
      const old = strCache.keys().next().value;
      const e = strCache.get(old);
      strCache.delete(old);
      try { if (e.h) A.rootFree(e.h); } catch (err) { }
    }
    return p;
  }

  /*
   * Повторные попытки дорогих поисков (findClass обходит все сборки il2cpp) — не чаще раза
   * в 2 с и не больше 30 раз: хуки срабатывают тысячи раз в секунду, и неудачный поиск
   * на каждом выводе текста съедал бы CPU игры.
   */
  const tries = Object.create(null);
  function mayTry(key) {
    const t = tries[key] || (tries[key] = { n: 0, at: 0 });
    const now = Date.now();
    if (t.n >= 30 || now - t.at < 2000) return false;
    t.n++; t.at = now;
    return true;
  }

  /* --- имя UnityEngine.Object (нужно только для шрифт-фикса) --- */
  let nameFn = null, nameMi = null;
  function initObjName() {
    if (nameFn) return true;
    if (!mayTry('objName')) return false;
    const k = findClass('UnityEngine', 'Object');
    if (!k) return false;
    const mi = A.method(k, Memory.allocUtf8String('get_name'), 0);
    if (mi.isNull()) return false;
    const code = mi.readPointer();
    if (code.isNull()) return false;
    try {
      nameFn = new NativeFunction(code, 'pointer', ['pointer', 'pointer']);
      nameMi = mi;
      return true;
    } catch (e) { return false; }
  }
  function objName(obj) {
    if (!obj || obj.isNull() || !initObjName()) return null;
    try { return readStr(nameFn(obj, nameMi), 200); } catch (e) { return null; }
  }

  /* --- шрифт: переставить RU-фолбэк вперёд в fallbackFontAssetTable (и в глобальных настройках TMP) --- */
  let fontFieldOff = null;
  let fallbackFieldOff = null;
  let globalFallbackDone = false;
  const fontDone = new Set();
  const RU_TOKEN = /(^|[_\-\s])RU([_\-\s]|$)/i;

  function reorderFallbackList(list, label, depth) {
    if (!list || list.isNull()) return false;
    const items = list.add(0x10).readPointer();   // List<T>._items
    const size = list.add(0x18).readS32();        // List<T>._size
    if (items.isNull() || size <= 0 || size > 64) return false;

    const base = items.add(0x20);                 // Il2CppArray.vector
    let ruIdx = -1;
    const names = [];
    const ptrs = [];
    for (let i = 0; i < size; i++) {
      const p = base.add(i * Process.pointerSize).readPointer();
      ptrs.push(p);
      const nm = objName(p);
      names.push(nm || '?');
      if (nm && RU_TOKEN.test(nm) && ruIdx < 0) ruIdx = i;
    }
    say('шрифт-фикс (' + label + '): fallback = [' + names.join(', ') + ']');
    if (ruIdx > 0) {
      // сдвигаем вправо 0..ruIdx-1, чтобы не нарушать порядок остальных фолбэков
      const pr = ptrs[ruIdx];
      for (let j = ruIdx; j > 0; j--) {
        base.add(j * Process.pointerSize).writePointer(ptrs[j - 1]);
      }
      base.writePointer(pr);
      say('шрифт-фикс (' + label + '): "' + names[ruIdx] + '" передвинут в начало');
    }
    if (depth < 2) {
      for (let i = 0; i < ptrs.length; i++) {
        fixFontAsset(ptrs[i], depth + 1);
      }
    }
    return true;
  }

  function fixFontAsset(fa, depth) {
    if (!fa || fa.isNull()) return;
    const key = fa.toString();
    if (fontDone.has(key)) return;

    if (fallbackFieldOff === null) {
      if (!mayTry('fontAsset')) return;
      const fk = findClass('TMPro', 'TMP_FontAsset');
      if (!fk) return;
      const lf = A.field(fk, Memory.allocUtf8String('m_FallbackFontAssetTable'));
      fallbackFieldOff = lf.isNull() ? -1 : A.fieldOff(lf);
      if (fallbackFieldOff <= 0) {
        say('шрифт-фикс: нет поля fallback-таблицы, выключаю');
        CFG.fontFix = false;
        return;
      }
    }
    if (fallbackFieldOff <= 0) return;

    const list = fa.add(fallbackFieldOff).readPointer();
    // таблица фолбэков — часть ассета шрифта: если её нет или она пустая, смотреть
    // повторно незачем (раньше здесь на каждом выводе текста шёл managed-вызов get_name)
    fontDone.add(key);
    if (list.isNull()) return;
    reorderFallbackList(list, objName(fa) || key, depth);
  }

  function fixGlobalFallbacks() {
    if (globalFallbackDone) return;
    const sk = findClass('TMPro', 'TMP_Settings');
    if (!sk) return;
    const mi = A.method(sk, Memory.allocUtf8String('get_fallbackFontAssets'), 0);
    if (mi.isNull()) { globalFallbackDone = true; return; }
    const code = mi.readPointer();
    if (code.isNull()) return;
    try {
      const fn = new NativeFunction(code, 'pointer', ['pointer']);
      const list = fn(mi);
      if (!list.isNull() && reorderFallbackList(list, 'TMP_Settings', 0)) {
        globalFallbackDone = true;
      }
    } catch (e) {
      globalFallbackDone = true;
    }
  }

  let lastFa = null;
  function tryFixFont(self) {
    if (!CFG.fontFix || !self || self.isNull()) return;
    if (!globalFallbackDone && mayTry('globalFallback')) { try { fixGlobalFallbacks(); } catch (e) { } }
    if (fontFieldOff === null) {
      const fld = A.field(textKlass, Memory.allocUtf8String('m_fontAsset'));
      fontFieldOff = fld.isNull() ? -1 : A.fieldOff(fld);
      if (fontFieldOff <= 0) { say('шрифт-фикс: поле m_fontAsset не найдено, выключаю'); CFG.fontFix = false; return; }
    }
    const fa = self.add(fontFieldOff).readPointer();
    if (fa.isNull() || (lastFa !== null && fa.equals(lastFa))) return;   // тот же шрифт, что и в прошлый раз
    lastFa = fa;
    fixFontAsset(fa, 0);
  }

  /*
   * --- режим умещения ---
   * Русский текст длиннее английского, а рамки (текст карты, кнопки) рассчитаны на английский.
   * Если перевод длиннее оригинала, включаем у этого поля автоподгонку TMP: шрифт остаётся
   * прежним, пока текст влезает, и уменьшается (не мельче fitMinScale), только когда не влезает.
   * Пишем поля напрямую: мы внутри set_text, он сам пометит текст на перерисовку.
   */
  let fitOff = null;
  function initFit() {
    if (fitOff !== null) return fitOff !== false;
    const off = (n) => {
      const f = A.field(textKlass, Memory.allocUtf8String(n));
      return f.isNull() ? -1 : A.fieldOff(f);
    };
    const o = {
      auto: off('m_enableAutoSizing'), base: off('m_fontSizeBase'), size: off('m_fontSize'),
      min: off('m_fontSizeMin'), max: off('m_fontSizeMax'),
    };
    if (o.auto <= 0 || o.min <= 0 || o.max <= 0 || (o.base <= 0 && o.size <= 0)) {
      fitOff = false;
      say('режим умещения: нет полей автоподгонки TMP, выключаю');
      return false;
    }
    fitOff = o;
    say('режим умещения: вкл (шрифт не мельче ' + Math.round(CFG.fitMinScale * 100) + '%)');
    return true;
  }
  function fitText(self) {
    if (!self || self.isNull() || !initFit()) return;
    const o = fitOff;
    if (self.add(o.auto).readU8() !== 0) {
      // автоподгонка уже есть: только разрешаем уменьшать сильнее, если её минимум выше нашего
      const max = self.add(o.max).readFloat();
      const want = max * CFG.fitMinScale;
      if (max > 0 && max < 500 && self.add(o.min).readFloat() > want) self.add(o.min).writeFloat(want);
      return;
    }
    let base = o.base > 0 ? self.add(o.base).readFloat() : 0;
    if (!(base > 0) && o.size > 0) base = self.add(o.size).readFloat();
    if (!(base > 0) || base > 500) return;
    self.add(o.max).writeFloat(base);
    self.add(o.min).writeFloat(base * CFG.fitMinScale);
    self.add(o.auto).writeU8(1);
  }

  /*
   * --- дополнительные режимы (по умолчанию выключены) ---
   * Оба работают из «тика» — хука на функцию, которую движок вызывает каждый кадр в главном
   * потоке (вызывать методы Unity можно только оттуда). Тик сам по себе почти бесплатный:
   * работа идёт не чаще раза в 250 мс. Если режимы выключены, тика нет вообще.
   */
  let showOrig = false;          // сейчас показываем оригинал
  let origDirty = false;         // переключили — надо перерисовать отслеживаемые поля
  const origReg = new Map();     // поле -> { h: слабая ссылка, en: оригинал }
  const marqReg = new Map();     // поле -> { h: слабая ссылка, mode: прежний overflowMode }
  const ORIG_MAX = 600, MARQ_MAX = 200;
  let weakNew = null, weakGet = null;
  let pageOff = -1, overflowOff = -1, textInfoOff = -1, pageCountOff = -1;
  let setPageFn = null, setPageMi = null;

  function weakRef(obj) {
    try { return weakNew(obj, 0); } catch (e) { return 0; }
  }
  function target(h) {
    try { const t = weakGet(h); return t.isNull() ? null : t; } catch (e) { return null; }
  }
  function forget(reg, key) {
    const e = reg.get(key);
    if (!e) return;
    reg.delete(key);
    try { A.rootFree(e.h); } catch (err) { }
  }
  function capReg(reg, max) {
    while (reg.size > max) forget(reg, reg.keys().next().value);
  }

  function trackOrig(self, src, translatable) {
    if (!weakNew) return;
    const key = self.toString();
    if (!translatable) { if (origReg.has(key)) forget(origReg, key); return; }
    const e = origReg.get(key);
    if (e) { e.en = src; return; }
    const h = weakRef(self);
    if (!h) return;
    origReg.set(key, { h, en: src });
    capReg(origReg, ORIG_MAX);
  }

  function trackMarquee(self, longer) {
    if (!setPageFn) return;
    const key = self.toString();
    const e = marqReg.get(key);
    if (!longer) {
      // в поле теперь короткий текст — возвращаем ему прежний режим переполнения
      if (e) { try { self.add(overflowOff).writeS32(e.mode); } catch (err) { } forget(marqReg, key); }
      return;
    }
    if (e) return;
    const mode = self.add(overflowOff).readS32();
    if (mode === 5) return;                      // поле и так постраничное — не трогаем
    const h = weakRef(self);
    if (!h) return;
    self.add(overflowOff).writeS32(5);           // TextOverflowModes.Page
    marqReg.set(key, { h, mode });
    capReg(marqReg, MARQ_MAX);
  }

  // перерисовать отслеживаемые поля после переключения «русский ↔ оригинал»
  let reapplyQueue = null;
  function reapplyStep() {
    if (!reapplyQueue) {
      reapplyQueue = Array.from(origReg.keys());
    }
    let n = 0;
    while (reapplyQueue.length && n < 48) {
      const key = reapplyQueue.shift();
      const e = origReg.get(key);
      if (!e) continue;
      const obj = target(e.h);
      if (!obj) { forget(origReg, key); continue; }
      // вложенный вызов set_text из хука не перехватывается — строку выбираем сами
      const text = showOrig ? e.en : (translate(e.en) || e.en);
      const p = il2str(text);
      if (p.isNull()) continue;
      try { setTextFn(obj, p, setTextMi); } catch (err) { forget(origReg, key); continue; }
      if (!showOrig && CFG.fit && text.length > e.en.length) { try { fitText(obj); } catch (err) { } }
      n++;
    }
    if (!reapplyQueue.length) reapplyQueue = null;
  }

  let lastFlip = 0;
  function flipPages() {
    for (const key of Array.from(marqReg.keys())) {
      const e = marqReg.get(key);
      const obj = target(e.h);
      if (!obj) { forget(marqReg, key); continue; }
      const info = obj.add(textInfoOff).readPointer();
      if (info.isNull()) continue;
      const pages = info.add(pageCountOff).readS32();
      const cur = obj.add(pageOff).readS32();
      let next = 1;
      if (pages > 1 && pages < 50) next = cur >= pages ? 1 : cur + 1;
      if (next !== cur) { try { setPageFn(obj, next, setPageMi); } catch (err) { forget(marqReg, key); } }
    }
  }

  let nextTick = 0;
  function tick() {
    const now = Date.now();
    if (now < nextTick) return;
    nextTick = now + 250;
    if (origDirty) { origDirty = false; reapplyQueue = null; reapplyStep(); }
    else if (reapplyQueue) reapplyStep();
    if (setPageFn && now - lastFlip >= 3000) { lastFlip = now; flipPages(); }
  }

  function staticCode(ns, cls, name) {
    const k = findClass(ns, cls);
    if (!k) return null;
    const mi = A.method(k, Memory.allocUtf8String(name), 0);
    if (mi.isNull()) return null;
    const code = mi.readPointer();
    return code.isNull() ? null : code;
  }

  function setupExtras() {
    weakNew = Fopt('il2cpp_gchandle_new_weakref', 'uint32', ['pointer', 'int']);
    weakGet = Fopt('il2cpp_gchandle_get_target', 'pointer', ['uint32']);
    if (!weakNew || !weakGet) { say('доп. режимы: нет слабых ссылок il2cpp, выключаю'); CFG.marquee = CFG.original = false; return; }

    const tickCode = staticCode('TMPro', 'TMP_UpdateManager', 'DoRebuilds')
                  || staticCode('UnityEngine', 'Canvas', 'SendWillRenderCanvases');
    if (!tickCode) { say('доп. режимы: не найден кадровый вызов, выключаю'); CFG.marquee = CFG.original = false; return; }
    Interceptor.attach(tickCode, { onLeave() { try { tick(); } catch (e) { } } });

    if (CFG.marquee) {
      const fo = (k, n) => { const f = A.field(k, Memory.allocUtf8String(n)); return f.isNull() ? -1 : A.fieldOff(f); };
      overflowOff = fo(textKlass, 'm_overflowMode');
      pageOff = fo(textKlass, 'm_pageToDisplay');
      textInfoOff = fo(textKlass, 'm_textInfo');
      const infoK = findClass('TMPro', 'TMP_TextInfo');
      pageCountOff = infoK ? fo(infoK, 'pageCount') : -1;
      const mi = A.method(textKlass, Memory.allocUtf8String('set_pageToDisplay'), 1);
      if (overflowOff > 0 && pageOff > 0 && textInfoOff > 0 && pageCountOff > 0 && !mi.isNull() && !mi.readPointer().isNull()) {
        setPageFn = new NativeFunction(mi.readPointer(), 'void', ['pointer', 'int', 'pointer']);
        setPageMi = mi;
        say('листание длинного текста: вкл (раз в 3 с)');
      } else {
        CFG.marquee = false;
        say('листание: нет нужных полей TMP, выключаю');
      }
    }

    if (CFG.original) {
      if (!setTextFn) { CFG.original = false; say('оригинал: нет set_text, выключаю'); }
      else { startOrigPoll(); say('переключатель «оригинал»: вкл (плитка в шторке)'); }
    }
  }

  /*
   * Состояние переключателя узнаём у лаунчера: GET /orig на его локальном сервере, раз в 1.5 с.
   * Лаунчер не отвечает трижды подряд (закрыт) — возвращаемся к русскому.
   */
  function startOrigPoll() {
    let fails = 0, busy = false;
    const req = 'GET /orig HTTP/1.0\r\nHost: 127.0.0.1:' + CFG.port + '\r\n\r\n';
    const bytes = [];
    for (let i = 0; i < req.length; i++) bytes.push(req.charCodeAt(i));
    function apply(state) {
      if (state !== showOrig) { showOrig = state; origDirty = true; }
    }
    async function once() {
      const c = await Socket.connect({ family: 'ipv4', host: '127.0.0.1', port: CFG.port });
      try {
        await c.output.writeAll(bytes);
        let txt = '';
        for (;;) {
          const buf = await c.input.read(256);
          if (!buf || buf.byteLength === 0) break;
          const u = new Uint8Array(buf);
          for (let i = 0; i < u.length; i++) txt += String.fromCharCode(u[i]);
          if (txt.length > 4096) break;
        }
        const body = txt.slice(txt.indexOf('\r\n\r\n') + 4).trim();
        return body === '1';
      } finally {
        try { await c.close(); } catch (e) { }
      }
    }
    setInterval(() => {
      if (busy) return;
      busy = true;
      once().then((st) => { fails = 0; apply(st); })
            .catch(() => { if (++fails >= 3) apply(false); })
            .finally(() => { busy = false; });
    }, 1500);
  }

  /* --- хук сеттеров TMP_Text --- */
  const IL2CPP_TYPE_STRING = 0x0e;
  const installed = [];
  const hookedAddrs = new Set();

  let setTextFn = null, setTextMi = null;
  function attachMethod(mi, label) {
    const code = mi.readPointer();
    if (code.isNull()) { say('метод без кода ' + label); return; }
    if (label === 'set_text/1' && !setTextFn) {
      try { setTextFn = new NativeFunction(code, 'void', ['pointer', 'pointer', 'pointer']); setTextMi = mi; } catch (e) { }
    }
    const addrKey = code.toString();
    if (hookedAddrs.has(addrKey)) return;
    hookedAddrs.add(addrKey);
    Interceptor.attach(code, {
      onEnter(args) {
        try {
          const self = args[0];
          const src = readStr(args[1], CFG.maxLen);
          if (src === null) return;
          const ru = translate(src);
          const longer = ru !== null && ru.length > src.length;
          if (CFG.original) { try { trackOrig(self, src, ru !== null); } catch (e) { } }
          if (CFG.marquee) { try { trackMarquee(self, longer); } catch (e) { } }
          if (ru === null || showOrig) return;
          // шрифт важен только для кириллицы — проверяем лишь когда подставляем русский
          if (CFG.fontFix) { try { tryFixFont(self); } catch (e) { } }
          const fresh = il2str(ru);
          if (fresh.isNull()) return;
          args[1] = fresh;
          if (CFG.fit && longer) { try { fitText(self); } catch (e) { } }
          if (CFG.verbose) say('"' + src.slice(0, 40) + '" -> "' + ru.slice(0, 40) + '"');
        } catch (e) {
          if (CFG.verbose) say('ошибка хука: ' + e.message);
        }
      },
    });
    installed.push(label);
    say('хук установлен: ' + label + ' @ ' + code);
  }

  function hookText(name, argc) {
    if (A.methods && A.methodName && A.paramCount && A.param && A.typeEnum) {
      const iter = Memory.alloc(Process.pointerSize);
      iter.writePointer(ptr(0));
      let found = 0;
      for (;;) {
        const mi = A.methods(textKlass, iter);
        if (mi.isNull()) break;
        const mn = A.methodName(mi);
        if (mn.isNull() || mn.readUtf8String() !== name) continue;
        if (A.paramCount(mi) !== argc) continue;
        const p0 = A.param(mi, 0);
        if (p0.isNull() || A.typeEnum(p0) !== IL2CPP_TYPE_STRING) continue;
        attachMethod(mi, name + '/' + argc);
        found++;
      }
      if (!found) say('нет string-метода ' + name + '/' + argc);
      return;
    }
    if (name !== 'set_text') {
      say('пропуск ' + name + '/' + argc + ': нет API проверки типов параметров');
      return;
    }
    const mi = A.method(textKlass, Memory.allocUtf8String(name), argc);
    if (mi.isNull()) { say('нет метода ' + name + '/' + argc); return; }
    attachMethod(mi, name + '/' + argc);
  }

  hookText('set_text', 1);
  hookText('SetText', 1);
  hookText('SetText', 2);

  if (CFG.marquee || CFG.original) setupExtras();

  say('ИТОГ: ' + (installed.length ? 'работают ' + installed.join(', ')
                                   : 'ни один хук не установлен') +
      '; словарь ' + Object.keys(EX).length +
      '; умещение ' + (CFG.fit ? 'вкл' : 'выкл') +
      '; шрифт-фикс ' + (CFG.fontFix ? 'вкл' : 'выкл'));
}

// старт: даём процессу подняться
setTimeout(() => { try { start(); } catch (e) { say('фатальная ошибка: ' + e.message); } }, 0);
