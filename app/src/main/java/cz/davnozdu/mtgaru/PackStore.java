package cz.davnozdu.mtgaru;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Паки переводов: приём файла (zip или txt), разбор строк "английский=русский",
 * хранение в приватном каталоге приложения.
 */
public class PackStore {

    private static final int MAX_PAIRS = 200000;

    private final Context ctx;
    private final File root;
    private final SharedPreferences prefs;

    public static final class Info {
        public String slug;
        public String name;
        public int pairs;
        public long bytes;
        public long time;
        public int rejected;
        public String report = "";

        public long kbytes() {
            return Math.max(1, bytes / 1024);
        }
    }

    public PackStore(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        root = new File(ctx.getFilesDir(), "packs");
        if (!root.exists()) root.mkdirs();
        prefs = ctx.getSharedPreferences("launcher", Context.MODE_PRIVATE);
    }

    /* ------------------------------------------------------------------ запись */

    public Info save(String filename, byte[] data) throws IOException {
        return save(filename, data, false);
    }

    /**
     * Разбирает zip/txt/json и сохраняет пак.
     * При mergeWithActive=true дополняет текущий активный перевод новыми проверенными парами,
     * не теряя уже переведённые строки.
     */
    public Info save(String filename, byte[] data, boolean mergeWithActive) throws IOException {
        String name = (filename == null || filename.length() == 0) ? "pack" : new File(filename).getName();

        Map<String, String> incoming = new LinkedHashMap<>();
        if (isZip(data)) {
            readZip(data, incoming);
        } else if (name.toLowerCase(Locale.US).endsWith(".json")) {
            merge(incoming, parseJson(new String(data, StandardCharsets.UTF_8)));
        } else {
            merge(incoming, parseText(new String(data, StandardCharsets.UTF_8)));
        }
        if (incoming.isEmpty()) throw new IOException("в файле не найдено ни одной пары «английский=русский»");

        Rules.Report report = new Rules.Report();
        Map<String, String> checked = validate(incoming, report);
        if (checked.isEmpty()) {
            throw new IOException("ни одна строка не прошла проверку — " + report.text());
        }

        Map<String, String> finalPairs = new LinkedHashMap<>();
        if (mergeWithActive && active() != null) {
            try {
                JSONObject prev = new JSONObject(activeJson());
                java.util.Iterator<String> it = prev.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String v = prev.optString(k, "");
                    if (!k.isEmpty() && !v.isEmpty()) finalPairs.put(k, v);
                }
            } catch (Exception ignored) {
            }
        }
        finalPairs.putAll(checked);
        return writePack(name, finalPairs, report.total - report.ok, report.text());
    }

    /** Сохраняет словарь напрямую из Map (без потерь строк с '=' в rich-text тегах). */
    public Info savePairs(String filename, Map<String, String> pairs) throws IOException {
        String name = (filename == null || filename.length() == 0) ? "pack" : new File(filename).getName();
        if (pairs == null || pairs.isEmpty()) throw new IOException("пустой словарь");

        Rules.Report report = new Rules.Report();
        Map<String, String> checked = validate(pairs, report);
        if (checked.isEmpty()) {
            throw new IOException("ни одна строка не прошла проверку — " + report.text());
        }
        return writePack(name, checked, report.total - report.ok, report.text());
    }

    private Info writePack(String name, Map<String, String> checked, int rejected, String reportText) throws IOException {
        Info info = new Info();
        info.slug = uniqueSlug(slugify(name));
        info.name = name;
        info.pairs = checked.size();
        info.rejected = rejected;
        info.report = reportText;
        info.time = System.currentTimeMillis();

        File dir = new File(root, info.slug);
        if (!dir.mkdirs()) throw new IOException("не удалось создать каталог пака");

        JSONObject dict = new JSONObject();
        try {
            for (Map.Entry<String, String> e : checked.entrySet()) {
                dict.put(e.getKey(), e.getValue());
            }
        } catch (org.json.JSONException e) {
            throw new IOException("не удалось сериализовать словарь: " + e.getMessage());
        }
        byte[] json = dict.toString().getBytes(StandardCharsets.UTF_8);

        write(new File(dir, "pack.json"), json);

        info.bytes = json.length;
        JSONObject meta = new JSONObject();
        try {
            meta.put("name", info.name);
            meta.put("pairs", info.pairs);
            meta.put("bytes", info.bytes);
            meta.put("time", info.time);
        } catch (org.json.JSONException ignored) {
        }
        write(new File(dir, "meta.json"), meta.toString().getBytes(StandardCharsets.UTF_8));
        return info;
    }

    /** Правка одной пары в активном переводе: en -> ru. */
    public synchronized String putPair(String en, String ru, String kind) throws IOException {
        if (en == null || en.isEmpty() || ru == null || ru.trim().isEmpty()) {
            throw new IOException("пустая строка");
        }
        String slug = active();
        if (slug == null) throw new IOException("перевод не выбран");
        String prefix = "text".equals(kind) ? "text:" : ("ui".equals(kind) ? "ui:" : "name:");
        // textarea присылает CRLF; переводы строк приводим к виду оригинала
        ru = ru.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (en.contains("\r\n")) ru = ru.replace("\n", "\r\n");
        Rules.Verdict v = Rules.check(prefix + "0", en, ru);
        if (!v.ok) return "не сохранено — " + v.reason;

        File dir = new File(root, slug);
        org.json.JSONObject o;
        try {
            o = new org.json.JSONObject(activeJson());
            o.put(en, ru);
        } catch (org.json.JSONException e) {
            throw new IOException("не записалось: " + e.getMessage());
        }
        byte[] jsonBytes = o.toString().getBytes(StandardCharsets.UTF_8);
        write(new File(dir, "pack.json"), jsonBytes);

        Info prevMeta = readMeta(dir);
        org.json.JSONObject meta = new org.json.JSONObject();
        try {
            meta.put("name", prevMeta == null ? slug : prevMeta.name);
            meta.put("pairs", o.length());
            meta.put("bytes", jsonBytes.length);
            meta.put("time", System.currentTimeMillis());
        } catch (Exception ignored) {
        }
        write(new File(dir, "meta.json"), meta.toString().getBytes(StandardCharsets.UTF_8));
        syncRunJs();
        return "сохранено";
    }

    /** Убрать пару из активного перевода (строка вернётся к английской). */
    public synchronized String removePair(String en) throws IOException {
        String slug = active();
        if (slug == null) throw new IOException("перевод не выбран");
        File dir = new File(root, slug);
        org.json.JSONObject o;
        try {
            o = new org.json.JSONObject(activeJson());
            o.remove(en);
        } catch (org.json.JSONException e) {
            throw new IOException("не прочитался перевод: " + e.getMessage());
        }
        byte[] jsonBytes = o.toString().getBytes(StandardCharsets.UTF_8);
        write(new File(dir, "pack.json"), jsonBytes);
        Info info = readMeta(dir);
        org.json.JSONObject meta = new org.json.JSONObject();
        try {
            meta.put("name", info == null ? slug : info.name);
            meta.put("pairs", o.length());
            meta.put("bytes", jsonBytes.length);
            meta.put("time", System.currentTimeMillis());
        } catch (Exception ignored) {
        }
        write(new File(dir, "meta.json"), meta.toString().getBytes(StandardCharsets.UTF_8));
        syncRunJs();
        return "удалено";
    }

    private static boolean isValidSlug(String slug) {
        if (slug == null || slug.isEmpty() || slug.equals(".") || slug.equals("..")
                || slug.indexOf('/') >= 0 || slug.indexOf('\\') >= 0 || slug.contains("..")) {
            return false;
        }
        for (int i = 0; i < slug.length(); i++) {
            char c = slug.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    public void setActive(String slug) {
        if (slug == null || !isValidSlug(slug)) prefs.edit().remove("active").commit();
        else prefs.edit().putString("active", slug).commit();
        syncRunJs();
    }

    /** run.js (словарь + агент) для модуля должен всегда соответствовать активному переводу. */
    private void syncRunJs() {
        String err = new Injector(ctx).rebuild(this);
        if (err != null) android.util.Log.w("MTGARU", "run.js: " + err);
    }

    public String active() {
        String slug = prefs.getString("active", null);
        if (!isValidSlug(slug)) return null;
        return new File(root, slug).isDirectory() ? slug : null;
    }

    public void delete(String slug) {
        if (!isValidSlug(slug)) return;
        boolean wasActive = slug.equals(active());
        File dir = new File(root, slug);
        File[] files = dir.listFiles();
        if (files != null) {
            for (int i = 0; i < files.length; i++) files[i].delete();
        }
        dir.delete();
        if (wasActive) setActive(null);
    }

    public List<Info> list() {
        List<Info> out = new ArrayList<>();
        File[] dirs = root.listFiles();
        if (dirs == null) return out;
        for (int i = 0; i < dirs.length; i++) {
            if (!dirs[i].isDirectory()) continue;
            Info info = readMeta(dirs[i]);
            if (info != null) out.add(info);
        }
        // новые сверху
        for (int i = 0; i < out.size(); i++) {
            for (int j = i + 1; j < out.size(); j++) {
                if (out.get(j).time > out.get(i).time) {
                    Info t = out.get(i);
                    out.set(i, out.get(j));
                    out.set(j, t);
                }
            }
        }
        return out;
    }

    public Info info(String slug) {
        if (!isValidSlug(slug)) return null;
        File dir = new File(root, slug);
        return dir.isDirectory() ? readMeta(dir) : null;
    }

    /** Файл словаря активного перевода (для потокового копирования), либо null. */
    public File activeFile() {
        String slug = active();
        if (slug == null) return null;
        File f = new File(new File(root, slug), "pack.json");
        return f.exists() ? f : null;
    }

    public String activeJson() throws IOException {
        String slug = active();
        if (slug == null) throw new IOException("перевод не выбран");
        File f = new File(new File(root, slug), "pack.json");
        if (!f.exists()) throw new IOException("файл пака не найден");
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Проверка пар валидатором. Тип строки берём из баз игры, если копии уже лежат
     * у нас: тогда у текстов правил проверяется рамка карты. Нет копий — проверяются
     * только общие правила (разметка, мана, кириллица).
     */
    private Map<String, String> validate(Map<String, String> pairs, Rules.Report report) {
        Map<String, String> kinds = new LinkedHashMap<>();
        try {
            kinds = new Export(ctx).kindIndex();
        } catch (Throwable ignored) {
        }
        Map<String, String> out = new LinkedHashMap<>();
        report.total = pairs.size();
        for (Map.Entry<String, String> e : pairs.entrySet()) {
            String en = e.getKey();
            String ru = e.getValue();
            String kind = kinds.get(en);
            if (kind == null) kind = "ui";     // тип неизвестен — проверяем общие правила
            Rules.Verdict v = Rules.check(kind + ":0", en, ru);
            if (v.ok) {
                out.put(en, ru);
                report.ok++;
            } else {
                Integer was = report.reasons.get(v.reason);
                report.reasons.put(v.reason, was == null ? 1 : was + 1);
                if (report.samples.size() < 3) {
                    report.samples.add(cut(en) + " → " + cut(ru) + "  (" + v.reason + ")");
                }
            }
        }
        return out;
    }

    private static String cut(String s) {
        String t = s == null ? "" : s.replace('\n', ' ');
        return t.length() > 44 ? t.substring(0, 44) + "…" : t;
    }

    /* ------------------------------------------------------------------ разбор */

    private static boolean isZip(byte[] d) {
        return d.length > 4 && d[0] == 'P' && d[1] == 'K' && (d[2] == 3 || d[2] == 5);
    }

    /** Служебные файлы XUnity.AutoTranslator: в них не пары перевода. */
    private static final String[] SKIP_TXT = {
            "_autogeneratedtranslations.txt", "_postprocessors.txt", "_preprocessors.txt",
            "_substitutions.txt", "readme (autotranslator).txt"
    };
    /** json из наших же архивов (задание для LLM, метаданные), а не словари. */
    private static final String[] SKIP_JSON = {"meta.json", "strings.json", "version.json"};

    private static String baseName(String path) {
        int i = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return (i >= 0 ? path.substring(i + 1) : path).toLowerCase(Locale.ROOT);
    }

    /** Порядок .txt внутри архива (как в десктопной версии): карты, механики, интерфейс, прочее. */
    private static int txtPriority(String base) {
        if (base.contains("card")) return 0;
        if (base.contains("mechanic")) return 1;
        if (base.contains("интерфейс") || base.contains("interface") || base.contains("ui")) return 2;
        return 3;
    }

    /**
     * Разбор архива. Берутся только словари: служебные файлы XUnity, мусор macOS (__MACOSX, ._*)
     * и json-задания пропускаются. Если в архиве есть .txt — берутся только они (по приоритету);
     * pack.json рядом с ними — та же база в другом формате, второй раз её не разбираем
     * (в мастер-словаре это лишние 40+ МБ в памяти). Нет .txt — берём pack.json или другой json.
     */
    private static void readZip(byte[] data, Map<String, String> pairs) throws IOException {
        // проход 1: только имена — решаем, что читать, не распаковывая лишнее
        boolean hasTxt = false, hasPackJson = false;
        try (ZipInputStream zin = new ZipInputStream(new java.io.ByteArrayInputStream(data))) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                int kind = zipKind(entry);
                if (kind == 1) hasTxt = true;
                else if (kind == 2 && baseName(entry.getName()).equals("pack.json")) hasPackJson = true;
            }
        }
        // проход 2: .txt (если есть), иначе pack.json, иначе любые json-словари
        List<String[]> texts = new ArrayList<>();
        try (ZipInputStream zin = new ZipInputStream(new java.io.ByteArrayInputStream(data))) {
            ZipEntry entry;
            byte[] buf = new byte[65536];
            while ((entry = zin.getNextEntry()) != null) {
                int kind = zipKind(entry);
                String base = baseName(entry.getName());
                boolean want = hasTxt ? kind == 1
                        : kind == 2 && (!hasPackJson || base.equals("pack.json"));
                if (!want) continue;
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                int r;
                while ((r = zin.read(buf)) > 0) b.write(buf, 0, r);
                String content = new String(b.toByteArray(), StandardCharsets.UTF_8);
                if (kind == 2) {
                    merge(pairs, parseJson(content));
                } else {
                    texts.add(new String[]{txtPriority(base) + "\u0000" + base, content});
                }
            }
        }
        java.util.Collections.sort(texts, (x, y) -> x[0].compareTo(y[0]));
        for (String[] t : texts) merge(pairs, parseText(t[1]));
    }

    /** 1 — словарь .txt, 2 — словарь .json, 0 — пропустить. */
    private static int zipKind(ZipEntry e) {
        if (e.isDirectory()) return 0;
        String path = e.getName().toLowerCase(Locale.ROOT);
        String base = baseName(path);
        if (path.contains("__macosx") || base.startsWith("._")) return 0;
        if (base.endsWith(".txt")) return java.util.Arrays.asList(SKIP_TXT).contains(base) ? 0 : 1;
        if (base.endsWith(".json")) return java.util.Arrays.asList(SKIP_JSON).contains(base) ? 0 : 2;
        return 0;
    }

    /* ------------------------------------------------------------------ по ссылке */

    /** Мастер-словарь проекта: GitHub Releases, тег dict-master (prerelease, автообновление его не трогает). */
    public static final String DEFAULT_SYNC_URL =
            "https://github.com/davnozdu/mtga-ru-launcher/releases/download/dict-master/dict-master.zip";
    private static final String DICT_BASE =
            "https://github.com/davnozdu/mtga-ru-launcher/releases/download/dict-master/";
    /** Словари проекта {файл, ссылка, название}: ставятся отдельными переводами, первый — активный по умолчанию. */
    public static final String[][] DEFAULT_PACKS = {
            {"dict-master.zip", DEFAULT_SYNC_URL, "Мастер-словарь"},
            {"dict-claude.zip", DICT_BASE + "dict-claude.zip", "Словарь от Claude"},
            {"dict-gpt.zip", DICT_BASE + "dict-gpt.zip", "Словарь от ChatGPT"},
            {"dict-gemini.zip", DICT_BASE + "dict-gemini.zip", "Словарь от Gemini"},
    };
    private static final int MAX_DOWNLOAD = 256 * 1024 * 1024;

    public String syncUrl() {
        String u = prefs.getString("sync_url", DEFAULT_SYNC_URL);
        return u == null || u.trim().isEmpty() ? DEFAULT_SYNC_URL : u.trim();
    }

    /**
     * Скачивает перевод по ссылке (zip / txt / json; GitHub Releases, свой сервер, ПК в локальной сети)
     * и импортирует его так же, как загруженный файл. Ссылка запоминается.
     */
    public Info download(String url, boolean mergeWithActive) throws IOException {
        return download(url, mergeWithActive, true);
    }

    public boolean hasAllDefaultPacks() {
        for (String[] d : DEFAULT_PACKS) if (!hasDefaultPack(d[0])) return false;
        return true;
    }

    public boolean hasDefaultPack(String name) {
        for (Info info : list()) {
            if (name.equals(info.name) && new File(new File(root, info.slug), "pack.json").isFile()) return true;
        }
        return false;
    }

    public Info download(String url, boolean mergeWithActive, boolean rememberUrl) throws IOException {
        String u = url == null ? "" : url.trim();
        if (u.isEmpty()) u = DEFAULT_SYNC_URL;
        if (!u.startsWith("https://") && !u.startsWith("http://")) throw new IOException("ссылка должна начинаться с https://");
        if (rememberUrl) prefs.edit().putString("sync_url", u).apply();
        // имя пака — из исходной ссылки, а не из адреса CDN после перенаправления
        String path = u;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        String name = path.substring(path.lastIndexOf('/') + 1);

        java.net.HttpURLConnection c = null;
        byte[] data;
        try {
            URL_LOOP:
            for (int hop = 0; ; hop++) {
                c = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
                c.setInstanceFollowRedirects(false);   // https → https на другой хост (GitHub → CDN) ведём сами
                c.setConnectTimeout(20000);
                c.setReadTimeout(120000);
                c.setRequestProperty("User-Agent", "mtga-ru-launcher");
                int code = c.getResponseCode();
                if (code >= 300 && code < 400 && hop < 6) {
                    String loc = c.getHeaderField("Location");
                    c.disconnect();
                    if (loc == null) throw new IOException("перенаправление без адреса");
                    u = new java.net.URL(new java.net.URL(u), loc).toString();
                    continue URL_LOOP;
                }
                if (code >= 400) throw new IOException("сервер ответил HTTP " + code);
                break;
            }
            long len = c.getContentLengthLong();
            if (len > MAX_DOWNLOAD) throw new IOException("файл слишком большой: " + (len >> 20) + " МБ");
            ByteArrayOutputStream b = new ByteArrayOutputStream(len > 0 ? (int) len : 1 << 20);
            try (java.io.InputStream in = c.getInputStream()) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    b.write(buf, 0, n);
                    if (b.size() > MAX_DOWNLOAD) throw new IOException("файл слишком большой");
                }
            }
            data = b.toByteArray();
        } finally {
            if (c != null) c.disconnect();
        }
        if (data.length == 0) throw new IOException("сервер вернул пустой файл");

        if (name.indexOf('.') < 0) name = isZip(data) ? "dict-sync.zip" : "dict-sync.txt";
        return save(name, data, mergeWithActive);
    }

    /* ------------------------------------------------------------------ выгрузка */

    /**
     * Активный перевод одним zip: pack.json (для SteamOS/macOS/Windows) и Text/mtga-ru-full.txt
     * в формате XUnity.AutoTranslator (для Android и BepInEx) — как мастер-словарь.
     */
    public void exportActive(java.io.OutputStream os) throws IOException {
        File f = activeFile();
        if (f == null) throw new IOException("перевод не выбран");
        JSONObject o;
        try {
            o = new JSONObject(activeJson());
        } catch (Exception e) {
            throw new IOException("файл пака не читается: " + e.getMessage());
        }
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(os)) {
            zos.putNextEntry(new ZipEntry("pack.json"));
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
            }
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("Text/mtga-ru-full.txt"));
            StringBuilder b = new StringBuilder(1 << 16);
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                String v = o.optString(k, "");
                if (k.isEmpty() || v.isEmpty()) continue;
                if (k.startsWith(Rules.REGEX_PREFIX)) {
                    // регулярка: как в мастер-словаре, r:<шаблон>=<замена> (только переводы строк экранируем)
                    b.append(k.replace("\n", "\\n").replace("\r", "\\r").replace("=", "\\=")).append('=')
                            .append(escapeXUnity(v)).append('\n');
                } else {
                    b.append(escapeXUnity(k)).append('=').append(escapeXUnity(v)).append('\n');
                }
                if (b.length() > (1 << 16)) {
                    zos.write(b.toString().getBytes(StandardCharsets.UTF_8));
                    b.setLength(0);
                }
            }
            zos.write(b.toString().getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
    }

    /** Экранирование XUnity: \\ \n \r \t \= — обратное к unescapeXUnity. */
    static String escapeXUnity(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                case '=': b.append("\\="); break;
                default: b.append(c);
            }
        }
        return b.toString();
    }

    private static Map<String, String> parseJson(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            JSONObject o = new JSONObject(text);
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext() && out.size() < MAX_PAIRS) {
                String k = it.next();
                Object val = o.opt(k);
                if (val instanceof String) {
                    String v = ((String) val).trim();
                    if (!k.isEmpty() && !v.isEmpty()) out.put(k, v);
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /**
     * Ищет разделитель '=': первый неэкранированный ('\=' — часть текста в формате XUnity)
     * и стоящий вне rich-text тегов <...> (LLM пишет '=' внутри тегов без экранирования).
     */
    private static int findSeparator(String line) {
        int depth = 0;
        int firstPlain = -1;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\') {
                i++;                        // экранированный символ пропускаем
                continue;
            }
            if (c == '<') depth++;
            else if (c == '>' && depth > 0) depth--;
            else if (c == '=') {
                if (depth == 0) return i;
                if (firstPlain < 0) firstPlain = i;
            }
        }
        return firstPlain;                  // незакрытый '<' в тексте: берём первый неэкранированный '='
    }

    /** Разделитель regex-строки XUnity: r:"шаблон"=r:"замена". */
    private static int findRegexSeparator(String line) {
        for (int i = 0; i + 4 < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '"' && line.startsWith("\"=r:\"", i)) return i + 1;
        }
        return -1;
    }

    /**
     * Снимает экранирование XUnity.AutoTranslator: \n \r \t \= \/ \\.
     * Остальные последовательности (\. \+ \1 в регулярках) оставляем как есть — так делает и XUnity.
     */
    static String unescapeXUnity(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                b.append(c);
                continue;
            }
            char n = s.charAt(i + 1);
            switch (n) {
                case 'n': b.append('\n'); i++; break;
                case 'r': b.append('\r'); i++; break;
                case 't': b.append('\t'); i++; break;
                case '=': b.append('='); i++; break;
                case '/': b.append('/'); i++; break;
                case '\\': b.append('\\'); i++; break;
                default: b.append(c);            // неизвестная последовательность — без изменений
            }
        }
        return b.toString();
    }

    /** Строка вида r:"..." → содержимое кавычек; иначе null. */
    private static String regexBody(String s) {
        if (s.length() >= 4 && s.startsWith("r:\"") && s.endsWith("\"")) return s.substring(3, s.length() - 1);
        return null;
    }

    private static Map<String, String> parseText(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        if (text.length() > 0 && text.charAt(0) == '\uFEFF') text = text.substring(1);
        String[] lines = text.split("\n");
        for (int i = 0; i < lines.length && out.size() < MAX_PAIRS; i++) {
            String line = lines[i];
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            if (line.length() == 0) continue;
            String t = line.trim();
            if (t.startsWith("//") || t.startsWith("#")) continue;

            if (line.startsWith("r:\"")) {
                // регулярное выражение XUnity: храним как "r:<шаблон>" -> "<замена>", агент применяет как RegExp
                int sep = findRegexSeparator(line);
                if (sep <= 0) continue;
                String pat = regexBody(line.substring(0, sep));
                String rep = regexBody(line.substring(sep + 1));
                if (pat == null || rep == null || pat.isEmpty() || rep.isEmpty()) continue;
                out.put(Rules.REGEX_PREFIX + unescapeXUnity(pat), unescapeXUnity(rep));
                continue;
            }
            if (line.startsWith("sr:\"")) continue;   // split-regex XUnity не поддерживаем

            int eq = findSeparator(line);
            if (eq <= 0) continue;
            String k = unescapeXUnity(line.substring(0, eq));
            String v = unescapeXUnity(line.substring(eq + 1));
            if (k.length() == 0 || v.length() == 0) continue;
            out.put(k, v);
        }
        return out;
    }

    private static void merge(Map<String, String> into, Map<String, String> from) {
        for (Map.Entry<String, String> e : from.entrySet()) {
            if (into.size() >= MAX_PAIRS) return;
            into.put(e.getKey(), e.getValue()); // последний пак/файл побеждает
        }
    }

    /* ------------------------------------------------------------------ служебное */

    private Info readMeta(File dir) {
        File f = new File(dir, "meta.json");
        if (!f.exists()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            JSONObject o = new JSONObject(new String(b.toByteArray(), StandardCharsets.UTF_8));
            Info info = new Info();
            info.slug = dir.getName();
            info.name = o.optString("name", dir.getName());
            info.pairs = o.optInt("pairs", 0);
            info.bytes = o.optLong("bytes", 0);
            info.time = o.optLong("time", dir.lastModified());
            return info;
        } catch (Exception e) {
            return null;
        }
    }

    private String uniqueSlug(String base) {
        String slug = base;
        int n = 2;
        while (new File(root, slug).exists()) {
            slug = base + "-" + n;
            n++;
            if (n > 999) break;
        }
        return slug;
    }

    private static String slugify(String name) {
        String s = name.toLowerCase(Locale.US);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length() && b.length() < 40; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '_';
            b.append(ok ? c : '-');
        }
        String out = b.toString();
        while (out.startsWith("-")) out = out.substring(1);
        while (out.endsWith("-")) out = out.substring(0, out.length() - 1);
        return out.length() == 0 ? "pack" : out;
    }

    private static void write(File f, byte[] data) throws IOException {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.flush();
        }
        if (!tmp.renameTo(f)) {
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(data);
                out.flush();
            }
            tmp.delete();
        }
    }
}
