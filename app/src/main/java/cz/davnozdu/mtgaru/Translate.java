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
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Машинный перевод прямо на телефоне: берёт непереведённые строки из баз игры,
 * переводит их через LLM батчами, складывает результат в файл и умеет собрать
 * из него импортируемый zip.
 *
 * Всё выполняется в отдельном потоке: HTTP-сервер интерфейса не блокируется,
 * страница опрашивает состояние и не висит.
 */
public class Translate {

    private static final int BATCH_SHORT = 30;   // ui: короткие строки
    private static final int BATCH_LONG = 12;    // текст правил: длинные строки
    private static final int MAX_CHARS = 6000;   // предел полезной нагрузки одного запроса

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

    public Translate(Context context, PackStore store) {
        this.ctx = context.getApplicationContext();
        this.llm = new Llm(this.ctx);
        this.export = new Export(this.ctx);
        this.store = store;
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

    public synchronized boolean start() {
        if (state.running) return false;
        if (!llm.configured()) {
            state.error = "не задан провайдер, ключ или модель — откройте «Нейросеть» ниже";
            return false;
        }
        cancel = false;
        state.running = true;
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
                    run();
                } catch (Throwable e) {
                    state.error = String.valueOf(e.getMessage());
                    add("ошибка: " + e.getMessage());
                } finally {
                    state.running = false;
                    state.phase = "простой";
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

        Map<String, String> missing;
        try {
            missing = export.missing(store);
        } catch (IOException e) {
            state.error = e.getMessage();
            add("нет данных: " + e.getMessage());
            return;
        }
        add("непереведённого: " + missing.size());

        Map<String, String> done = load(progressFile());

        List<String> ui = new ArrayList<>();
        List<String> names = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        for (Map.Entry<String, String> e : missing.entrySet()) {
            String id = e.getKey();
            if (done.containsKey(id)) continue;
            String kind = id.substring(0, id.indexOf(':'));
            if ("ui".equals(kind)) ui.add(id);
            else if ("name".equals(kind)) names.add(id);
            else texts.add(id);
        }

        state.total = ui.size() + names.size() + texts.size();
        add("к переводу: интерфейс " + ui.size() + ", имена " + names.size() + ", тексты " + texts.size());
        if (state.total == 0) {
            state.phase = "новых строк нет — перевод уже полный";
            add("новых строк нет");
            return;
        }

        translate(ui, missing, done, BATCH_SHORT, "интерфейс");
        translate(names, missing, done, BATCH_SHORT, "имена карт");
        translate(texts, missing, done, BATCH_LONG, "тексты карт");

        state.phase = "собираю архив";
        state.pack = buildPackMerged(done, missing);
        state.phase = state.pack.isEmpty() ? "перевод не собрался" : "готово: перевод обновлён";
        add("готово, активный пак: " + state.pack);
    }

    /** Просит модуль заново скопировать базы игры (после обновления клиента они новые). */
    private void refreshDbs() {
        Module module = new Module(ctx);
        File dir = module.dbDir();
        File[] old = dir.listFiles();
        if (old != null) {
            for (int i = 0; i < old.length; i++) old[i].delete();
        }
        state.phase = "прошу модуль скопировать базы игры";
        module.requestDbs();
        long deadline = System.currentTimeMillis() + 180000L;
        while (System.currentTimeMillis() < deadline && !cancel) {
            File ui = new File(dir, "Raw_ClientLocalization.mtga");
            File cards = new File(dir, "Raw_CardDatabase.mtga");
            if (ui.exists() && ui.length() > 1024 && cards.exists() && cards.length() > 1024) {
                add("базы игры обновлены: " + (ui.length() / 1024 / 1024) + " МБ и "
                        + (cards.length() / 1024 / 1024) + " МБ");
                return;
            }
            sleep(2000);
        }
        add("базы не пришли за 3 минуты — беру те, что есть");
    }

    private void translate(List<String> ids, Map<String, String> missing, Map<String, String> done,
                           int batchSize, String label) throws IOException {
        if (ids.isEmpty() || cancel) return;
        state.phase = label + ": 0/" + ids.size();
        int at = 0;
        while (at < ids.size() && !cancel) {
            List<String> batch = new ArrayList<>();
            int chars = 0;
            while (at < ids.size() && batch.size() < batchSize && chars < MAX_CHARS) {
                String id = ids.get(at++);
                String en = missing.get(id);
                if (en == null || !hasLetters(en)) {
                    state.skipped++;
                    continue;
                }
                batch.add(id);
                chars += en.length() + 24;
            }
            if (batch.isEmpty()) continue;

            String user = userMessage(batch, missing);
            String answer = null;
            IOException last = null;
            for (int attempt = 0; attempt < 3 && answer == null && !cancel; attempt++) {
                try {
                    answer = llm.chat(llm.prompt(), user, 4096);
                } catch (IOException e) {
                    last = e;
                    add(label + ": попытка " + (attempt + 1) + " не удалась — " + e.getMessage());
                    sleep(2000L * (attempt + 1));
                }
            }
            if (answer == null) {
                state.failed += batch.size();
                state.error = last == null ? "нет ответа" : last.getMessage();
                add(label + ": батч пропущен (" + batch.size() + " строк)");
                continue;
            }

            Map<String, String> got = parse(answer);
            List<String> repair = new ArrayList<>();
            Map<String, String> pending = new LinkedHashMap<>();
            for (String id : batch) {
                String ru = got.get(id);
                String en = missing.get(id);
                if (ru == null || ru.trim().isEmpty()) {
                    state.failed++;
                    continue;
                }
                ru = ru.replace('\n', ' ').replace('\r', ' ').trim();
                Rules.Verdict verdict = Rules.check(id, en, ru);
                if (!verdict.ok) {
                    if (verdict.reason.startsWith("текст правил не влезает")) {
                        repair.add(id);
                        pending.put(id, ru);
                    } else {
                        state.failed++;
                        add(label + ": отклонено — " + verdict.reason + ": " + cut(en));
                    }
                    continue;
                }
                if (!fits(id, en, ru)) {
                    repair.add(id);
                    pending.put(id, ru);
                    continue;
                }
                done.put(id, ru);
                state.done++;
            }
            if (!repair.isEmpty() && !cancel) {
                shorten(repair, pending, missing, done);
            }
            for (Map.Entry<String, String> e : pending.entrySet()) {
                if (!done.containsKey(e.getKey())) {
                    done.put(e.getKey(), e.getValue());   // не уложился — берём как есть, но помечаем
                    state.done++;
                }
            }
            save(progressFile(), done);
            state.phase = label + ": " + state.done + "/" + state.total;
            sleep(250);
        }
    }

    private static String userMessage(List<String> batch, Map<String, String> missing) {
        StringBuilder b = new StringBuilder(
                "Переведи строки клиента MTG Arena. В каждой строке есть kind (тип) и max (предел символов).\n"
              + "Ответ — только JSON-объект вида {\"<id>\":\"<перевод>\"}, ключи сохранить как есть.\n{\n");
        for (int i = 0; i < batch.size(); i++) {
            String id = batch.get(i);
            if (i > 0) b.append(",\n");
            b.append('"').append(id).append("\":{\"kind\":\"").append(kindOf(id))
                    .append("\",\"max\":").append(budget(id, missing.get(id)))
                    .append(",\"en\":\"").append(esc(missing.get(id))).append("\"}");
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

    private static String userMessage(List<String> batch, Map<String, String> missing) {
        StringBuilder b = new StringBuilder(
                "Переведи строки клиента MTG Arena. В каждой строке есть kind (тип) и max (предел символов).\n"
              + "Ответ — только JSON-объект вида {\"<id>\":\"<перевод>\"}, ключи сохранить как есть.\n{\n");
        for (int i = 0; i < batch.size(); i++) {
            String id = batch.get(i);
            if (i > 0) b.append(",\n");
            b.append('"').append(id).append("\":{\"kind\":\"").append(kindOf(id))
                    .append("\",\"max\":").append(budget(id, missing.get(id)))
                    .append(",\"en\":\"").append(esc(missing.get(id))).append("\"}");
        }
        return b.append("\n}").toString();
    }

    private static String kindOf(String id) {
        if (id.startsWith("name:")) return "название карты";
        if (id.startsWith("text:")) return "правила карты";
        return "интерфейс";
    }

    /**
     * Бюджет символов. Для правил карты — рамка MTG Arena: 3 строки по 38 символов,
     * но не длиннее оригинала более чем на 10% (английский текст уже влезает в рамку).
     */
    static int budget(String id, String en) {
        if (en == null) return 40;
        if (id.startsWith("name:")) return Math.max(16, Math.min(40, en.length() + 4));
        if (id.startsWith("text:")) {
            int byOriginal = (int) Math.round(en.length() * 1.1) + 4;
            return Math.min(byOriginal, 3 * 38);
        }
        return Math.max(8, en.length() + 8);
    }

    /** Сколько строк займёт текст при переносе по словам в рамке шириной width. */
    static int lines(String s, int width) {
        if (s == null || s.isEmpty()) return 0;
        int lines = 1, cur = 0;
        String[] words = s.split(" ");
        for (int i = 0; i < words.length; i++) {
            int w = words[i].length();
            if (cur == 0) {
                cur = w;
                while (cur > width) {
                    lines++;
                    cur -= width;
                }
            } else if (cur + 1 + w <= width) {
                cur += 1 + w;
            } else {
                lines++;
                cur = w;
                while (cur > width) {
                    lines++;
                    cur -= width;
                }
            }
        }
        return lines;
    }

    /** Влезает ли перевод в рамку: и по символам, и по числу строк. */
    static boolean fits(String id, String en, String ru) {
        if (id.startsWith("ui:")) return true;
        if (ru.length() > budget(id, en) + 2) return false;
        if (!id.startsWith("text:")) return true;
        int allowed = Math.max(3, lines(en, 38));
        return lines(ru, 38) <= allowed + 1;
    }

    /** Второй проход для строк, не влезших в рамку: просим сократить под budget. */
    private void shorten(List<String> ids, Map<String, String> pending, Map<String, String> missing,
                         Map<String, String> done) {
        StringBuilder b = new StringBuilder(
                "Эти переводы не помещаются в рамку карты MTG Arena. Сократи каждый до max символов,\n"
              + "сохранив весь смысл и разметку. Ответ — только JSON {\"<id>\":\"<перевод>\"}.\n{\n");
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            if (i > 0) b.append(",\n");
            b.append('"').append(id).append("\":{\"max\":").append(budget(id, missing.get(id)))
                    .append(",\"en\":\"").append(esc(missing.get(id)))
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
        int fixed = 0;
        for (String id : ids) {
            String ru = got.get(id);
            if (ru == null || ru.trim().isEmpty()) continue;
            ru = ru.replace('\n', ' ').replace('\r', ' ').trim();
            if (!compatible(missing.get(id), ru)) continue;
            pending.put(id, ru);
            if (fits(id, missing.get(id), ru)) fixed++;
        }
        add("сокращено под рамку: " + fixed + " из " + ids.size());
    }

    private static Map<String, String> parse(String answer) {
        Map<String, String> out = new LinkedHashMap<>();
        String s = answer.trim();
        int a = s.indexOf('{');
        int z = s.lastIndexOf('}');
        if (a < 0 || z <= a) return out;
        try {
            JSONObject o = new JSONObject(s.substring(a, z + 1));
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                out.put(k, o.optString(k, ""));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** Разметка и плейсхолдеры должны совпасть по количеству. */
    private static boolean compatible(String en, String ru) {
        return count(en, '{') == count(ru, '{')
                && count(en, '}') == count(ru, '}')
                && count(en, '<') == count(ru, '<')
                && count(en, '>') == count(ru, '>');
    }

    private static int count(String s, char c) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == c) n++;
        return n;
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

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    /* --------------------------------------------------------------- пак из перевода */

    /** Собирает zip из активного перевода плюс новые пары и делает его активным. */
    public String buildPackMerged(Map<String, String> done, Map<String, String> english) {
        if (done.isEmpty()) return "";

        Map<String, String> pairs = new LinkedHashMap<>();
        String active = store.active();
        if (active != null) {
            try {
                JSONObject o = new JSONObject(store.activeJson());
                Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (k.indexOf('=') < 0 && k.indexOf('\n') < 0) pairs.put(k, o.optString(k, ""));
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

        Map<String, Map<String, String>> byKind = new LinkedHashMap<>();
        byKind.put("ui", new LinkedHashMap<String, String>());
        byKind.put("name", new LinkedHashMap<String, String>());
        byKind.put("text", new LinkedHashMap<String, String>());

        List<String> need = new ArrayList<>();
        for (Map.Entry<String, String> e : done.entrySet()) need.add(e.getKey());

        for (Map.Entry<String, String> e : pairs.entrySet()) {
            byKind.get("ui").put(e.getKey(), e.getValue());
        }

        try {
            byte[] zip = zip(byKind);
            String name = "ru-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date()) + ".zip";
            PackStore.Info info = store.save(name, zip);
            store.setActive(info.slug);
            add("пак " + info.name + " · " + info.pairs + " пар · активен");
            return info.slug;
        } catch (IOException e) {
            add("пак не собрался: " + e.getMessage());
            return "";
        }
    }

    /** Старая сборка: только из файла прогресса. */
    public String buildPack() {
        File f = progressFile();
        if (!f.exists()) return "";
        Map<String, String> done = load(f);
        if (done.isEmpty()) return "";

        Map<String, Map<String, String>> byKind = new LinkedHashMap<>();
        byKind.put("ui", new LinkedHashMap<String, String>());
        byKind.put("name", new LinkedHashMap<String, String>());
        byKind.put("text", new LinkedHashMap<String, String>());

        List<String> need = new ArrayList<>();
        for (Map.Entry<String, String> e : done.entrySet()) need.add(e.getKey());
        Map<String, String> english = new LinkedHashMap<>();
        try {
            Map<String, String> missing = export.missing(store);
            english.putAll(missing);
        } catch (IOException ignored) {
        }

        for (Map.Entry<String, String> e : done.entrySet()) {
            String id = e.getKey();
            String kind = id.substring(0, id.indexOf(':'));
            String en = english.get(id);
            if (en == null) continue; // строки уже нет в базе игры — не тащим мусор
            Map<String, String> target = byKind.get(kind);
            if (target != null) target.put(en, e.getValue());
        }

        try {
            byte[] zip = zip(byKind);
            String name = "llm-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date()) + ".zip";
            PackStore.Info info = store.save(name, zip);
            add("собран пак " + info.name + " · " + info.pairs + " пар");
            return info.slug;
        } catch (IOException e) {
            state.error = "пак не собрался: " + e.getMessage();
            add(state.error);
            return "";
        }
    }

    private static byte[] zip(Map<String, Map<String, String>> byKind) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        ZipOutputStream zos = new ZipOutputStream(buf);
        String[] names = {"Интерфейс.txt", "Card names.txt", "Card text.txt"};
        String[] keys = {"ui", "name", "text"};
        for (int i = 0; i < keys.length; i++) {
            Map<String, String> m = byKind.get(keys[i]);
            if (m == null || m.isEmpty()) continue;
            StringBuilder b = new StringBuilder();
            for (Map.Entry<String, String> e : m.entrySet()) {
                String k = e.getKey().replace('\n', ' ');
                String v = e.getValue().replace('\n', ' ');
                if (k.indexOf('=') >= 0) continue;
                b.append(k).append('=').append(v).append('\n');
            }
            zos.putNextEntry(new ZipEntry("Text/" + names[i]));
            zos.write(b.toString().getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        zos.close();
        return buf.toByteArray();
    }

    /* --------------------------------------------------------------- файл прогресса */

    private static Map<String, String> load(File f) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!f.exists()) return out;
        try {
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            in.close();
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
            FileOutputStream out = new FileOutputStream(f);
            out.write(o.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.close();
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
