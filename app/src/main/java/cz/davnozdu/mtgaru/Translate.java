package cz.davnozdu.mtgaru;

import android.content.Context;
import android.os.PowerManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Машинный перевод прямо на телефоне: берёт непереведённые строки из баз игры,
 * переводит их через LLM батчами, складывает результат в файл и умеет собрать
 * из него импортируемый zip.
 *
 * Всё выполняется в отдельном потоке: HTTP-сервер интерфейса не блокируется,
 * страница опрашивает состояние и не висит.
 */
public class Translate {

    private static final int BATCH_SHORT = 20;   // ui: короткие строки
    private static final int BATCH_LONG = 12;    // текст правил: длинные строки
    private static final int MAX_CHARS = 3000;   // больше — модель думает слишком долго   // предел полезной нагрузки одного запроса

    private final Context ctx;
    private final Llm llm;
    private final Export export;
    private final PackStore store;

    private final StringBuilder log = new StringBuilder();
    private volatile boolean cancel = false;

    /* --------------------------------------------------------------- состояние */

    public static final class State {
        public volatile boolean running = false;
        public volatile String phase = "простой";
        public volatile int done = 0;
        public volatile int total = 0;
        public volatile int skipped = 0;
        public volatile int failed = 0;
        public volatile String error = "";
        public volatile String pack = "";
    }

    public final State state = new State();

    /* что переводить: по умолчанию всё, выбор запоминается */
    private final android.content.SharedPreferences prefs;
    public volatile boolean doUi = true;
    public volatile boolean doNames = true;
    public volatile boolean doTexts = true;
    /** Флейвор-тексты карт (художественные цитаты): по умолчанию не переводим. */
    public volatile boolean doFlavor = false;
    /** Сколько пачек переводить параллельно: 1 (по умолчанию) … 4. */
    public volatile int threads = 1;
    public static final int MAX_THREADS = 4;
    private volatile boolean fromScratch = false;
    private static final long SAVE_EVERY_MS = 15000;
    private volatile long lastSave = 0;   // меняется под lock пачки
    /** Продолжение задачи, прерванной убийством процесса: прогресс не сбрасывается. */
    private volatile boolean resuming = false;
    private static final int MAX_RESUMES = 3;

    public Translate(Context context, PackStore store) {
        this.ctx = context.getApplicationContext();
        this.llm = new Llm(this.ctx);
        this.export = new Export(this.ctx);
        this.store = store;
        this.prefs = this.ctx.getSharedPreferences("job", android.content.Context.MODE_PRIVATE);
        doUi = prefs.getBoolean("ui", true);
        doNames = prefs.getBoolean("names", true);
        doTexts = prefs.getBoolean("texts", true);
        threads = clampThreads(prefs.getInt("threads", 1));
        doFlavor = prefs.getBoolean("flavor", false);
    }

    private static int clampThreads(int n) {
        return Math.max(1, Math.min(MAX_THREADS, n));
    }

    /** Сохраняет число потоков перевода (1–4). */
    public void setThreads(int n) {
        threads = clampThreads(n);
        prefs.edit().putInt("threads", threads).apply();
    }

    /** Сохраняет выбор галочек. */
    public void setScope(boolean ui, boolean names, boolean texts, boolean flavor) {
        doUi = ui;
        doNames = names;
        doTexts = texts;
        doFlavor = flavor;
        prefs.edit().putBoolean("ui", ui).putBoolean("names", names).putBoolean("texts", texts)
                .putBoolean("flavor", flavor).apply();
    }

    private volatile java.util.Set<String> keepEnglish = new java.util.HashSet<String>();

    private File keepFile() {
        File dir = ctx.getExternalFilesDir(null);
        return new File(dir == null ? ctx.getFilesDir() : dir, "llm-keep-english.json");
    }

    private static java.util.Set<String> loadSet(File f) {
        java.util.Set<String> out = new java.util.HashSet<String>();
        if (!f.exists()) return out;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            org.json.JSONArray a = new org.json.JSONArray(new String(b.toByteArray(), StandardCharsets.UTF_8));
            for (int i = 0; i < a.length(); i++) out.add(a.optString(i));
        } catch (Exception ignored) {
        }
        return out;
    }

    private static void saveSet(File f, java.util.Set<String> set) {
        org.json.JSONArray a = new org.json.JSONArray();
        for (String s : set) a.put(s);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(a.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    public File progressFile() {
        File dir = ctx.getExternalFilesDir(null);
        return new File(dir == null ? ctx.getFilesDir() : dir, "llm-translations.json");
    }

    public synchronized String logText() {
        return log.length() == 0 ? "(пока ничего не переводилось)" : log.toString();
    }

    private synchronized void add(String line) {
        log.append(line).append('\n');
        if (log.length() > 20000) log.delete(0, log.length() - 20000);
    }

    public String statusJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("running", state.running);
            o.put("phase", state.phase);
            o.put("done", state.done);
            o.put("total", state.total);
            o.put("skipped", state.skipped);
            o.put("failed", state.failed);
            o.put("error", state.error);
            o.put("pack", state.pack);
            o.put("log", logText());
        } catch (Exception ignored) {
        }
        return o.toString();
    }

    /* --------------------------------------------------------------- запуск */

    public synchronized boolean start(boolean scratch) {
        return startJob(scratch, false);
    }

    /**
     * Если прошлый перевод оборвался вместе с процессом (система убила приложение),
     * продолжаем его с сохранённого прогресса. Не больше MAX_RESUMES раз подряд — чтобы
     * не попасть в цикл, если процесс убивает сама задача (например, нехватка памяти).
     */
    public synchronized void resumeIfInterrupted() {
        if (state.running || !prefs.getBoolean("resume", false)) return;
        int n = prefs.getInt("resume_count", 0);
        if (n >= MAX_RESUMES) {
            prefs.edit().putBoolean("resume", false).putInt("resume_count", 0).apply();
            add("перевод прерывался " + n + " раза подряд — автопродолжение выключено, запустите вручную");
            return;
        }
        prefs.edit().putInt("resume_count", n + 1).commit();
        add("продолжаю перевод, прерванный закрытием приложения (попытка " + (n + 1) + ")");
        startJob(prefs.getBoolean("resume_scratch", false), true);
    }

    private boolean startJob(boolean scratch, boolean resume) {
        if (state.running) return false;
        if (!llm.configured()) {
            state.error = "не задан провайдер, ключ или модель — откройте «Нейросеть» ниже";
            return false;
        }
        cancel = false;
        fromScratch = scratch;
        resuming = resume;
        // метка «задача идёт»: снимается в finally; если процесс убьют, она останется
        android.content.SharedPreferences.Editor ed = prefs.edit()
                .putBoolean("resume", true).putBoolean("resume_scratch", scratch);
        if (!resume) ed.putInt("resume_count", 0);
        ed.commit();
        state.running = true;
        Fgs.start(ctx);   // переводим минутами — процесс не должен замерзать
        state.phase = "подготовка";
        state.done = 0;
        state.total = 0;
        state.skipped = 0;
        state.failed = 0;
        state.error = "";
        state.pack = "";

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                PowerManager.WakeLock wl = pm == null ? null
                        : pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mtgaru:translate");
                if (wl != null) {
                    try {
                        wl.acquire(6 * 60 * 60 * 1000L);
                    } catch (Exception ignored) {
                    }
                }
                try {
                    Translate.this.run();   // именно внешний метод, не Runnable.run()
                } catch (Throwable e) {
                    state.error = e.getClass().getSimpleName() + ": " + e.getMessage();
                    add("ошибка: " + state.error);
                    StackTraceElement[] st = e.getStackTrace();
                    for (int i = 0; i < st.length && i < 8; i++) {
                        add("    at " + st[i].getClassName() + "." + st[i].getMethodName()
                                + ":" + st[i].getLineNumber());
                    }
                } finally {
                    // дошли сюда — задача завершилась сама (успех, ошибка или «Остановить»)
                    prefs.edit().putBoolean("resume", false).putInt("resume_count", 0).apply();
                    state.running = false;
                    state.phase = "простой";
                    Fgs.stopIfIdle(ctx);   // работа кончилась и экран не смотрит — службу гасим
                    if (wl != null && wl.isHeld()) {
                        try {
                            wl.release();
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return true;
    }

    public void stop() {
        cancel = true;
        add("остановка по кнопке");
    }

    /* --------------------------------------------------------------- работа */

    private void run() throws IOException {
        add("— старт: " + llm.base() + " / " + llm.model());

        refreshDbs();
        if (cancel) {
            add("остановлено до начала перевода");
            return;
        }

        add(fromScratch ? "режим: всё с нуля" : "режим: только то, чего нет в текущем переводе");
        Map<String, String> missing;
        try {
            missing = export.missing(store, fromScratch, doFlavor);
        } catch (IOException e) {
            state.error = e.getMessage();
            add("нет данных: " + e.getMessage());
            return;
        }
        add("непереведённого: " + missing.size());

        // «с нуля» сбрасывает прогресс только при первом запуске, не при продолжении после убийства
        boolean reset = fromScratch && !resuming;
        Map<String, String> done = reset ? new LinkedHashMap<String, String>() : load(progressFile());
        if (reset) save(progressFile(), done);
        // строки, которые модель сознательно оставила по-английски (бренды, имена собственные):
        // не отправляем их повторно при каждом запуске
        keepEnglish = reset ? new java.util.HashSet<String>() : loadSet(keepFile());
        int kept = 0;

        List<String> ui = new ArrayList<>();
        List<String> names = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        for (Map.Entry<String, String> e : missing.entrySet()) {
            String id = e.getKey();
            if (done.containsKey(id)) continue;
            if (keepEnglish.contains(id)) {
                kept++;
                continue;
            }
            String kind = id.substring(0, id.indexOf(':'));
            if ("ui".equals(kind)) {
                if (doUi) ui.add(id);
            } else if ("name".equals(kind)) {
                if (doNames) names.add(id);
            } else if (doTexts) {
                texts.add(id);
            }
        }
        if (kept > 0) add("оставлено по-английски по решению модели (не повторяем): " + kept);
        add("выбрано: интерфейс " + (doUi ? "да" : "нет") + ", имена " + (doNames ? "да" : "нет")
                + ", тексты " + (doTexts ? "да" : "нет") + ", флейвор " + (doFlavor ? "да" : "нет"));

        state.total = ui.size() + names.size() + texts.size();
        add("к переводу: интерфейс " + ui.size() + ", имена " + names.size() + ", тексты " + texts.size());
        boolean hasUnmerged = false;
        for (String id : done.keySet()) {
            if (missing.containsKey(id)) {
                hasUnmerged = true;
                break;
            }
        }
        if (state.total == 0 && !hasUnmerged) {
            state.phase = "новых строк нет — перевод уже полный";
            add("новых строк нет");
            return;
        }

        translate(ui, missing, done, BATCH_SHORT, "интерфейс");
        translate(names, missing, done, BATCH_SHORT, "имена карт");
        translate(texts, missing, done, BATCH_LONG, "тексты карт");
        // последняя запись прогресса — без ограничения частоты (все потоки уже завершились)
        save(progressFile(), done);
        saveSet(keepFile(), keepEnglish);

        if (fromScratch && cancel) {
            add("отменено в режиме «с нуля» — активный перевод не заменён (прогресс сохранён)");
            return;
        }
        state.phase = "собираю пак";
        state.pack = buildPackMerged(done, missing, fromScratch);
        if (!state.pack.isEmpty()) {
            progressFile().delete();
        }
        state.phase = state.pack.isEmpty() ? "перевод не собрался" : "готово: перевод обновлён";
        add("готово, активный пак: " + state.pack);
    }

    /** Просит модуль заново скопировать базы игры (после обновления клиента они новые). */
    private void refreshDbs() {
        Module module = new Module(ctx);
        File dir = module.dbDir();
        File ui = new File(dir, "Raw_ClientLocalization.mtga");
        File cards = new File(dir, "Raw_CardDatabase.mtga");
        File statusFile = new File(module.ext(), "module-status");
        long prevStatusTs = statusFile.exists() ? statusFile.lastModified() : 0L;
        long prevUiTs = ui.exists() ? ui.lastModified() : 0L;
        long prevCardsTs = cards.exists() ? cards.lastModified() : 0L;

        state.phase = "прошу модуль скопировать базы игры";
        module.requestDbs();
        long deadline = System.currentTimeMillis() + 180000L;
        while (System.currentTimeMillis() < deadline && !cancel) {
            // "dbs <ts>" модуль пишет только после копирования баз; "watching" при рестарте watcher'а не считается
            boolean statusUpdated = statusFile.exists() && statusFile.lastModified() > prevStatusTs
                    && readHead(statusFile).startsWith("dbs");
            boolean filesUpdated = ui.exists() && ui.length() > 1024 && cards.exists() && cards.length() > 1024
                    && (ui.lastModified() > prevUiTs || cards.lastModified() > prevCardsTs || statusUpdated);
            if (filesUpdated) {
                add("базы игры обновлены: " + (ui.length() / 1024 / 1024) + " МБ и "
                        + (cards.length() / 1024 / 1024) + " МБ");
                return;
            }
            sleep(2000);
        }
        if (!cancel) add("базы не обновились за 3 минуты — беру те, что есть");
    }

    /**
     * Перевод пачками в threads потоков (настройка, по умолчанию 1): одна пачка у провайдера
     * идёт десятки секунд, параллельные запросы ускоряют, но чаще упираются в лимиты провайдера.
     */
    private void translate(List<String> ids, Map<String, String> missing, Map<String, String> done,
                           int batchSize, String label) {
        if (ids.isEmpty() || cancel) return;

        final List<List<String>> batches = new ArrayList<List<String>>();
        List<String> cur = new ArrayList<String>();
        int chars = 0;
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            String en = missing.get(id);
            if (en == null || !hasLetters(en) || Rules.skip(id, en)) {
                state.skipped++;
                continue;
            }
            cur.add(id);
            chars += en.length() + 24;
            if (cur.size() >= batchSize || chars >= MAX_CHARS) {
                batches.add(cur);
                cur = new ArrayList<String>();
                chars = 0;
            }
        }
        if (!cur.isEmpty()) batches.add(cur);

        final String tag = label;
        final Object lock = new Object();
        final java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger(0);
        int workers = Math.min(clampThreads(threads), Math.max(1, batches.size()));
        add(tag + ": " + batches.size() + " пачек, потоков " + workers);
        state.phase = tag + ": 0/" + state.total;

        List<Thread> pool = new ArrayList<Thread>();
        for (int w = 0; w < workers; w++) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (!cancel) {
                        int i = next.getAndIncrement();
                        if (i >= batches.size()) return;
                        try {
                            processBatch(batches.get(i), missing, done, lock, tag);
                        } catch (Throwable e) {
                            add(tag + ": сбой пачки — " + e.getMessage());
                        }
                    }
                }
            });
            t.setDaemon(true);
            t.start();
            pool.add(t);
        }
        for (int i = 0; i < pool.size(); i++) {
            try {
                pool.get(i).join();
            } catch (InterruptedException ignored) {
            }
        }
        state.phase = tag + ": " + state.done + "/" + state.total;
    }

    private void processBatch(List<String> batch, Map<String, String> missing, Map<String, String> done,
                              Object lock, String label) {
        String user = userMessage(batch, missing);
        String answer = null;
        IOException last = null;
        for (int attempt = 0; attempt < 3 && answer == null && !cancel; attempt++) {
            try {
                answer = llm.chat(llm.prompt(), user, 4096);
            } catch (IOException e) {
                last = e;
                String msg = String.valueOf(e.getMessage());
                add(label + ": попытка " + (attempt + 1) + " не удалась — " + msg);
                if (msg.contains("401") || msg.contains("403") || msg.contains("Unauthorized")) {
                    state.error = "ключ не принят провайдером — проверьте ключ и модель";
                    add("остановка: " + state.error);
                    cancel = true;
                    break;
                }
                sleep(2000L * (attempt + 1));
            }
        }
        if (answer == null) {
            synchronized (lock) {
                state.failed += batch.size();
            }
            if (state.error == null || state.error.isEmpty()) {
                state.error = last == null ? "нет ответа" : last.getMessage();
            }
            add(label + ": пачка пропущена (" + batch.size() + " строк)");
            return;
        }

        Map<String, String> got = parse(answer);
        if (got.isEmpty()) {
            synchronized (lock) {
                state.failed += batch.size();
            }
            add(label + ": ответ не разобрался как JSON, пачка пропущена (" + batch.size()
                    + " строк): " + cut(answer));
            return;
        }

        List<String> repair = new ArrayList<String>();
        Map<String, String> pending = new LinkedHashMap<String, String>();
        Map<String, String> accepted = new LinkedHashMap<String, String>();
        int batchFailed = 0;
        for (int i = 0; i < batch.size(); i++) {
            String id = batch.get(i);
            String ru = got.get(id);
            String en = missing.get(id);
            if (ru == null || ru.trim().isEmpty()) {
                batchFailed++;
                continue;
            }
            ru = fitNewlines(en, ru);
            if (!id.startsWith("text:") && !Rules.hasCyrillic(ru)) {
                // имя собственное или бренд, модель оставила латиницу — так и показываем, не гоняем заново
                synchronized (lock) {
                    keepEnglish.add(id);
                }
                continue;
            }
            if (ru.trim().equals(en.trim())) {
                // модель не стала переводить (бренд, имя, код) — запоминаем, чтобы не гонять заново
                synchronized (lock) {
                    keepEnglish.add(id);
                }
                continue;
            }
            Rules.Verdict verdict = Rules.check(id, en, ru);
            if (!verdict.ok) {
                if (verdict.reason.startsWith("текст правил не влезает")) {
                    repair.add(id);
                    pending.put(id, ru);
                } else {
                    batchFailed++;
                    add(label + ": отклонено — " + verdict.reason + ": " + cut(en));
                }
                continue;
            }
            if (!Rules.fitsIdeal(id, en, ru)) {
                // влезет только с уменьшенным шрифтом — сначала просим сократить
                repair.add(id);
                pending.put(id, ru);
                continue;
            }
            accepted.put(id, ru);
        }
        if (!repair.isEmpty() && !cancel) {
            accepted.putAll(shorten(repair, pending, missing));
        }
        int squeezed = 0;
        for (String id : pending.keySet()) {
            if (accepted.containsKey(id)) continue;
            String ru = pending.get(id);
            if (Rules.check(id, missing.get(id), ru).ok) {
                // сократить не вышло, но в рамку войдёт с уменьшенным шрифтом — берём
                accepted.put(id, ru);
                squeezed++;
            } else {
                batchFailed++;
                add(label + ": не удалось уложить в рамку, пропущено: " + cut(missing.get(id)));
            }
        }
        if (squeezed > 0) add(label + ": принято с уменьшением шрифта: " + squeezed);
        synchronized (lock) {
            state.failed += batchFailed;
            for (Map.Entry<String, String> e : accepted.entrySet()) {
                if (!done.containsKey(e.getKey())) {
                    done.put(e.getKey(), e.getValue());
                    state.done++;
                }
            }
            // весь файл прогресса (до нескольких МБ) переписывался после каждой пачки из 12 строк —
            // гигабайты записи на флеш за прогон. Теперь не чаще раза в 15 с; в конце — всегда
            long now = System.currentTimeMillis();
            if (now - lastSave >= SAVE_EVERY_MS) {
                lastSave = now;
                save(progressFile(), done);
                saveSet(keepFile(), keepEnglish);
            }
            state.phase = label + ": " + state.done + "/" + state.total;
        }
    }

    private static String userMessage(List<String> batch, Map<String, String> missing) {
        StringBuilder b = new StringBuilder(
                "Переведи строки клиента MTG Arena. У каждой строки есть kind (тип), max (предел видимых символов без тегов) и max_lines (для правил карты).\n"
              + "Верни только JSON-объект: ключи — те же id, значения — перевод строкой. Без пояснений.\n"
              + "{\n");
        for (int i = 0; i < batch.size(); i++) {
            String id = batch.get(i);
            String en = missing.get(id);
            if (i > 0) b.append(",\n");
            b.append('"').append(id).append("\":{\"kind\":\"").append(kindOf(id))
                    .append("\",\"max\":").append(budget(id, en));
            if (id.startsWith("text:")) {
                int maxLines = Math.max(Rules.CARD_LINES, Rules.lines(en, Rules.CARD_WIDTH)) + 1;
                b.append(",\"max_lines\":").append(maxLines);
            }
            b.append(",\"en\":\"").append(esc(en)).append("\"}");
        }
        return b.append("\n}").toString();
    }

    private static String kindOf(String id) {
        if (id.startsWith("name:")) return "название карты";
        if (id.startsWith("text:")) return "правила карты";
        return "интерфейс";
    }

    static int budget(String id, String en) {
        return Rules.budget(id, en);
    }

    static int lines(String s, int width) {
        return Rules.lines(s, width);
    }

    static boolean fits(String id, String en, String ru) {
        return Rules.fitsFrame(id, en, ru);
    }

    private static final String SHORTEN_TASK =
            "Эти переводы не помещаются в рамку карты MTG Arena. Перепиши каждый не длиннее max видимых\n"
          + "символов (теги <…> не считаются, символ маны {…} — за 2) и не больше max_lines строк по 38 символов.\n"
          + "Смысл и все условия правила сохраняй полностью, разметку и плейсхолдеры — дословно. Как сжимать:\n"
          + "  — короткие обороты правил MTG: «Когда …», «ваши существа», «выходит», «покидает поле»,\n"
          + "    «до конца хода», «возьмите карту», «наносит N урона», «фишку», «жетон +1/+1»;\n"
          + "  — «целевое существо под вашим контролем» → «целевое ваше существо»;\n"
          + "  — «не более чем одно» → «до одного», «любое количество» → «сколько угодно»;\n"
          + "  — «Вы можете» → «Можете», «в этот ход» → «в этом ходу», без «тогда», «при этом», «который»;\n"
          + "  — имя карты в тексте — через ~ или CARDNAME, если так в оригинале; без повторов слов;\n"
          + "  — режимы «Выберите одно —» и «•» сохраняй, сокращай текст внутри режимов.\n"
          + "Перед ответом посчитай длину. Верни только JSON-объект с теми же ключами.\n";

    /**
     * Проход сокращения для строк, не влезших в рамку при обычном шрифте. До двух попыток:
     * во второй — только то, что после первой всё ещё не влезает даже с уменьшенным шрифтом.
     */
    private Map<String, String> shorten(List<String> ids, Map<String, String> pending,
                                        Map<String, String> missing) {
        Map<String, String> fixed = new LinkedHashMap<String, String>();
        List<String> left = new ArrayList<String>(ids);
        for (int round = 0; round < 2 && !left.isEmpty() && !cancel; round++) {
            List<String> retry = new ArrayList<String>();
            shortenOnce(left, pending, missing, fixed);
            for (String id : left) {
                if (fixed.containsKey(id)) continue;
                if (!Rules.check(id, missing.get(id), pending.get(id)).ok) retry.add(id);
            }
            left = retry;
        }
        add("сокращено под рамку: " + fixed.size() + " из " + ids.size());
        return fixed;
    }

    private void shortenOnce(List<String> ids, Map<String, String> pending,
                             Map<String, String> missing, Map<String, String> fixed) {
        StringBuilder b = new StringBuilder(SHORTEN_TASK).append("{\n");
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            String en = missing.get(id);
            if (i > 0) b.append(",\n");
            int maxLines = Math.max(Rules.CARD_LINES, Rules.lines(en, Rules.CARD_WIDTH)) + 1;
            b.append('"').append(id).append("\":{\"max\":").append(budget(id, en))
                    .append(",\"max_lines\":").append(maxLines)
                    .append(",\"en\":\"").append(esc(en))
                    .append("\",\"prev\":\"").append(esc(pending.get(id))).append("\"}");
        }
        b.append("\n}");
        String answer;
        try {
            answer = llm.chat(llm.prompt(), b.toString(), 3072);
        } catch (IOException e) {
            add("сокращение не удалось: " + e.getMessage());
            return;
        }
        Map<String, String> got = parse(answer);
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            String en = missing.get(id);
            String ru = got.get(id);
            if (ru == null || ru.trim().isEmpty()) continue;
            ru = fitNewlines(en, ru);
            if (!Rules.check(id, en, ru).ok) continue;
            if (Rules.fitsIdeal(id, en, ru)) {
                fixed.put(id, ru);
            } else if (Rules.visible(ru).length() < Rules.visible(pending.get(id)).length()
                    || !Rules.check(id, en, pending.get(id)).ok) {
                // не идеал, но короче прежнего (или прежний вообще не годился) — запомним как запасной
                pending.put(id, ru);
            }
        }
    }

    /** Разбор ответа модели, устойчивый к обрыву: целые пары забираем, хвост отбрасываем. */
    private static Map<String, String> parse(String answer) {
        Map<String, String> out = new LinkedHashMap<>();
        if (answer == null) return out;
        int i = findJsonStart(answer);
        if (i < 0) return out;
        i++;
        while (i < answer.length()) {
            while (i < answer.length()) {
                char c = answer.charAt(i);
                if (Character.isWhitespace(c) || c == ',') i++;
                else break;
            }
            if (i >= answer.length() || answer.charAt(i) != '"') break;

            int keyEnd = endOfString(answer, i);
            if (keyEnd < 0) break;
            String key = unescape(answer.substring(i + 1, keyEnd));
            i = keyEnd + 1;

            while (i < answer.length() && Character.isWhitespace(answer.charAt(i))) i++;
            if (i >= answer.length() || answer.charAt(i) != ':') break;
            i++;
            while (i < answer.length() && Character.isWhitespace(answer.charAt(i))) i++;
            if (i >= answer.length() || answer.charAt(i) != '"') break;

            int valEnd = endOfString(answer, i);
            if (valEnd < 0) break;                       // ответ оборван на этой паре
            String val = unescape(answer.substring(i + 1, valEnd));
            i = valEnd + 1;

            if (!key.isEmpty() && !val.trim().isEmpty()) out.put(key, val);
        }
        return out;
    }

    /** Ищет '{', за которым после пробелов идёт ключ JSON в кавычках '"'. */
    private static int findJsonStart(String s) {
        int pos = 0;
        while ((pos = s.indexOf('{', pos)) >= 0) {
            int j = pos + 1;
            while (j < s.length() && Character.isWhitespace(s.charAt(j))) j++;
            if (j < s.length() && s.charAt(j) == '"') return pos;
            pos++;
        }
        return -1;
    }

    /** Индекс закрывающей кавычки с учётом экранирования; -1 если строка не закончилась. */
    private static int endOfString(String s, int quoteAt) {
        for (int i = quoteAt + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '"') return i;
        }
        return -1;
    }

    private static String unescape(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                b.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 'n': b.append('\n'); break;
                case 'r': b.append('\r'); break;
                case 't': b.append(' '); break;
                case '"': b.append('"'); break;
                case '\\': b.append('\\'); break;
                case '/': b.append('/'); break;
                case 'u':
                    if (i + 4 < s.length()) {
                        try {
                            b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                            i += 4;
                        } catch (Exception e) {
                            b.append("\\u");
                        }
                    } else {
                        b.append("\\u");
                    }
                    break;
                default: b.append(n);
            }
        }
        return b.toString();
    }

    /**
     * Переводы строк в ответе модели: у однострочного оригинала склеиваем в одну строку,
     * у многострочного (несколько способностей, режимы «Выберите одно —») сохраняем и
     * приводим к стилю оригинала (LF или CRLF). Влезание в рамку потом проверяет Rules.fitsFrame.
     */
    static String fitNewlines(String en, String ru) {
        String t = ru.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (Rules.newlines(en) == 0) return t.replace('\n', ' ').replaceAll(" {2,}", " ");
        StringBuilder b = new StringBuilder(t.length());
        String[] parts = t.split("\n", -1);
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) b.append(en.contains("\r\n") ? "\r\n" : "\n");
            b.append(parts[i].trim());
        }
        return b.toString();
    }

    private static boolean hasLetters(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetter(s.charAt(i))) return true;
        }
        return false;
    }

    private static String cut(String s) {
        return s.length() > 60 ? s.substring(0, 60) + "…" : s;
    }

    private static String readHead(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[64];
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8).trim() : "";
        } catch (IOException e) {
            return "";
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    /* --------------------------------------------------------------- пак из перевода */

    /** Собирает пак из активного перевода плюс новые пары и делает его активным. */
    public String buildPackMerged(Map<String, String> done, Map<String, String> english, boolean fresh) {
        if (done.isEmpty()) return "";

        Map<String, String> pairs = new LinkedHashMap<>();
        String active = fresh ? null : store.active();
        if (active != null) {
            try {
                JSONObject o = new JSONObject(store.activeJson());
                Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String v = o.optString(k, "");
                    if (!k.isEmpty() && !v.isEmpty()) pairs.put(k, v);
                }
            } catch (Exception e) {
                add("старый перевод не прочитался: " + e.getMessage());
            }
        }
        int before = pairs.size();
        for (Map.Entry<String, String> e : done.entrySet()) {
            String en = english.get(e.getKey());
            if (en == null || en.isEmpty() || e.getValue().isEmpty()) continue;
            pairs.put(en, e.getValue());
        }
        add("пар было " + before + ", стало " + pairs.size());

        try {
            String name = (fresh ? "ru-full-" : "ru-") + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date());
            PackStore.Info info = store.savePairs(name, pairs);
            store.setActive(info.slug);
            add("пак " + info.name + " · " + info.pairs + " пар · активен");
            return info.slug;
        } catch (IOException e) {
            add("пак не собрался: " + e.getMessage());
            return "";
        }
    }

    /* --------------------------------------------------------------- файл прогресса */

    private static Map<String, String> load(File f) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!f.exists()) return out;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            JSONObject o = new JSONObject(new String(b.toByteArray(), StandardCharsets.UTF_8));
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                out.put(k, o.optString(k, ""));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static void save(File f, Map<String, String> data) {
        try {
            JSONObject o = new JSONObject();
            for (Map.Entry<String, String> e : data.entrySet()) o.put(e.getKey(), e.getValue());
            byte[] bytes = o.toString().getBytes(StandardCharsets.UTF_8);
            File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(bytes);
                out.flush();
            }
            if (!tmp.renameTo(f)) {
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(bytes);
                    out.flush();
                }
                tmp.delete();
            }
        } catch (Exception ignored) {
        }
    }

    private static String esc(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.toString();
    }
}
