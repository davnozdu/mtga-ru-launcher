package cz.davnozdu.mtgaru;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Журнал партий: страница /journal и её API /api/journal/* (то же, что в приложении для ПК).
 *
 * Без читерства: источник — только лог игры (Detailed Logs), который модуль KernelSU
 * сохраняет в gamelog/, пока включена запись. В логе клиент видит лишь то, что видно и на
 * экране; скрытые карты соперника страница отбрасывает. В память и сеть игры ничего не лезет.
 *
 * Всё лениво: сервер ничего не делает сам, лог дочитывает страница кусками с сохранённого
 * смещения, картинки карт качаются со Scryfall только по запросу и лежат в кэше.
 */
public class Journal {

    private static final long READ_MAX = 8L * 1024 * 1024;
    private static final long IMG_CACHE_MAX = 100L * 1024 * 1024;
    private static final String PREFS = "journal";

    private final Context ctx;
    private final Module module;
    private final Cards cards;
    private final Llm llm;

    public Journal(Context context, Module module, Cards cards, Llm llm) {
        this.ctx = context.getApplicationContext();
        this.module = module;
        this.cards = cards;
        this.llm = llm;
    }

    /* ------------------------------------------------------------------ флаги */

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Включена ли кнопка поверх игры. */
    public static boolean bubbleOn(Context c) {
        return prefs(c).getBoolean("bubble", false);
    }

    public static void setBubble(Context c, boolean on) {
        prefs(c).edit().putBoolean("bubble", on).apply();
    }

    public static boolean canOverlay(Context c) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(c);
    }

    private File captureFlag() {
        return new File(module.ext(), "journal-on");
    }

    private File logDir() {
        return new File(module.ext(), "gamelog");
    }

    /** Модуль умеет записывать лог игры (новый watch.sh пишет это в module-caps). */
    private boolean moduleCanCapture() {
        File f = new File(module.ext(), "module-caps");
        try {
            return f.exists() && new String(readAll(f, 4096), StandardCharsets.UTF_8).contains("journal");
        } catch (IOException e) {
            return false;
        }
    }

    private static final Object KV_WRITE = new Object();

    private static String revision(byte[] bytes) throws java.security.NoSuchAlgorithmException {
        if (bytes == null) return "missing";
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder result = new StringBuilder();
        for (byte b : digest) result.append(String.format(java.util.Locale.US, "%02x", b & 0xff));
        return result.toString();
    }

    private static byte[] readKv(File f) throws IOException {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long length = r.length();
            if (length > (64L << 20)) throw new IOException("Слишком большая запись журнала");
            byte[] data = new byte[(int) length];
            r.readFully(data);
            return data;
        } catch (java.io.FileNotFoundException e) {
            if (!f.exists()) return null;
            throw e;
        }
    }

    private File kvDir() {
        File d = new File(ctx.getFilesDir(), "journal/kv");
        d.mkdirs();
        return d;
    }

    private File imgDir() {
        // кэш: система может сама почистить его при нехватке места — картинки скачаются снова
        return new File(ctx.getCacheDir(), "journal-img");
    }

    /* ------------------------------------------------------------------ HTTP */

    /** true — запрос наш (ответ уже отправлен). Доступ уже проверен в RuServer (токен, Host, Origin). */
    public boolean handle(Socket s, String method, String route, Map<String, String> q, byte[] body) throws IOException {
        if (!(route.equals("/journal") || route.startsWith("/journal/") || route.startsWith("/api/journal/"))) return false;
        boolean get = "GET".equals(method), post = "POST".equals(method);
        try {
            if (get && (route.equals("/journal") || route.equals("/journal/"))) {
                send(s, 200, "text/html; charset=utf-8", asset("journal/journal.html"), null);
            } else if (get && route.equals("/journal/matchlog.js")) {
                send(s, 200, "application/javascript; charset=utf-8", asset("journal/matchlog.js"), null);
            } else if (get && route.equals("/api/journal/caps")) {
                JSONObject o = new JSONObject();
                o.put("platform", "android");
                o.put("llm", llm.configured());
                o.put("overlay", false);
                o.put("capture", captureFlag().exists());
                o.put("captureLimited", new File(module.ext(), "journal-limit").exists());
                o.put("moduleCapture", moduleCanCapture());
                File caps = new File(module.ext(), "module-caps");
                o.put("bufferedCapture", caps.exists() && new String(readAll(caps, 4096), StandardCharsets.UTF_8).contains("journal-buffered"));
                o.put("bubble", bubbleOn(ctx));
                o.put("overlayPermission", canOverlay(ctx));
                boolean hasDb = cardDb() != null;
                if (!hasDb) refreshDb();
                o.put("cardDb", hasDb);
                o.put("imgCacheMB", imgCacheSize() / 1048576);
                o.put("imgCacheMaxMB", IMG_CACHE_MAX / 1048576);
                json(s, 200, o);
            } else if (get && route.equals("/api/journal/sources")) {
                JSONObject o = new JSONObject();
                o.put("sources", sourcesJson());
                String note = "";
                if (!captureFlag().exists()) note = "Запись лога выключена — включите её ниже и перезапустите игру.";
                else if (!moduleCanCapture()) note = "Модуль KernelSU старой версии и не умеет записывать лог: установите модуль из этой версии лаунчера и перезагрузите телефон.";
                else if (listLogs().length == 0) note = "Лог появится после запуска игры. В игре включите Detailed Logs (Plugin Support).";
                o.put("note", note);
                json(s, 200, o);
            } else if (get && route.equals("/api/journal/read")) {
                File f = sourceFile(q.get("id"));
                if (f == null) {
                    err(s, 404, "Нет такого источника");
                    return true;
                }
                long from = parseLong(q.get("from"), 0);
                long max = Math.min(READ_MAX, Math.max(1, parseLong(q.get("max"), READ_MAX)));
                long size = f.length();
                byte[] data = new byte[0];
                if (from < size) {
                    int n = (int) Math.min(max, size - from);
                    data = new byte[n];
                    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
                        r.seek(from);
                        r.readFully(data);
                    }
                }
                send(s, 200, "application/octet-stream", data, "X-Size: " + size + "\r\n");
            } else if (get && route.equals("/api/journal/kv")) {
                File f = kvFile(q.get("key"));
                byte[] data = f == null ? null : readKv(f);
                if (f == null) err(s, 400, "Некорректный ключ");
                else if (data == null) err(s, 404, "нет");
                else send(s, 200, "application/json; charset=utf-8", data, "X-Revision: " + revision(data) + "\r\n");
            } else if (post && route.equals("/api/journal/kv")) {
                File f = kvFile(q.get("key"));
                if (f == null) {
                    err(s, 400, "Некорректный ключ");
                    return true;
                }
                String text = new String(body, StandardCharsets.UTF_8).trim();
                if (text.startsWith("[")) new JSONArray(text);
                else new JSONObject(text);
                boolean saved = false;
                synchronized (KV_WRITE) {
                    String expected = q.get("rev");
                    if (expected == null || expected.equals(revision(readKv(f)))) {
                        File tmp = new File(f.getPath() + ".tmp");
                        try (FileOutputStream o = new FileOutputStream(tmp)) {
                            o.write(body);
                            o.getFD().sync();
                        }
                        if (!tmp.renameTo(f)) throw new IOException("не удалось сохранить");
                        saved = true;
                    }
                }
                if (saved) json(s, 200, new JSONObject().put("ok", true));
                else err(s, 409, "Запись изменена другим окном");
            } else if (post && route.equals("/api/journal/kv-del")) {
                File f = kvFile(q.get("key"));
                if (f == null) {
                    err(s, 400, "Некорректный ключ");
                    return true;
                }
                synchronized (KV_WRITE) {
                    if (f.exists() && !f.delete()) throw new IOException("не удалось удалить запись");
                }
                json(s, 200, new JSONObject().put("ok", true));
            } else if (get && route.equals("/api/journal/kv-list")) {
                String prefix = q.get("prefix") == null ? "" : q.get("prefix");
                JSONArray a = new JSONArray();
                File[] fs = kvDir().listFiles();
                if (fs != null) {
                    Arrays.sort(fs);
                    for (File f : fs) {
                        String n = f.getName();
                        if (n.endsWith(".json") && n.startsWith(prefix)) a.put(n.substring(0, n.length() - 5));
                    }
                }
                send(s, 200, "application/json; charset=utf-8", a.toString().getBytes(StandardCharsets.UTF_8), null);
            } else if (get && route.equals("/api/journal/cards")) {
                json(s, 200, new JSONObject().put("cards", cardInfos(q.get("ids"))));
            } else if (get && route.equals("/api/journal/names")) {
                send(s, 200, "application/json; charset=utf-8", namesJson(), null);
            } else if (get && route.equals("/api/journal/lookup")) {
                json(s, 200, new JSONObject().put("ids", lookup(q.get("names"))));
            } else if (get && route.equals("/api/journal/setcards")) {
                json(s, 200, new JSONObject().put("cards", setCards(q.get("code"))));
            } else if (get && route.equals("/api/journal/img")) {
                byte[] img = image(parseLong(q.get("id"), 0), q.get("name"), q.get("size"));
                if (img == null) err(s, 404, "нет картинки");
                else send(s, 200, "image/jpeg", img, "Cache-Control: private, max-age=604800\r\n");
            } else if (post && route.equals("/api/journal/img-clear")) {
                deleteTree(imgDir());
                imgBytes = 0;
                json(s, 200, new JSONObject().put("ok", true));
            } else if (post && route.equals("/api/journal/llm")) {
                if (!llm.configured()) {
                    err(s, 400, "Нейросеть не настроена: укажите ключ в разделе перевода нейросетью");
                    return true;
                }
                JSONObject b = new JSONObject(new String(body, StandardCharsets.UTF_8));
                String sys = cut(b.optString("system", ""), 4000);
                String user = cut(b.optString("user", ""), 40000);
                try {
                    String t = llm.chat(sys, user, 3000);
                    json(s, 200, new JSONObject().put("ok", true).put("text", t));
                } catch (IOException e) {
                    err(s, 502, String.valueOf(e.getMessage()));
                }
            } else if (post && route.equals("/api/journal/capture")) {
                boolean on = "1".equals(q.get("on"));
                File f = captureFlag();
                if (on) {
                    try (FileOutputStream o = new FileOutputStream(f)) {
                        o.write(String.valueOf(System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8));
                    }
                } else {
                    f.delete();
                }
                json(s, 200, new JSONObject().put("ok", true));
            } else if (post && route.equals("/api/journal/bubble")) {
                boolean on = "1".equals(q.get("on"));
                setBubble(ctx, on);
                if (on) BubbleService.start(ctx);
                else BubbleService.stop(ctx);
                json(s, 200, new JSONObject().put("ok", true));
            } else if (post && route.equals("/api/journal/overlay-permission")) {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + ctx.getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    ctx.startActivity(i);
                } catch (Exception e) {
                    Intent all = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
                    all.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(all);
                }
                json(s, 200, new JSONObject().put("ok", true));
            } else if (post && route.equals("/api/journal/overlay")) {
                err(s, 404, "На телефоне — кнопка поверх игры: включите её в разделе «Источники».");
            } else {
                err(s, 404, "Not found");
            }
        } catch (Exception e) {
            err(s, 500, String.valueOf(e.getMessage()));
        }
        return true;
    }

    /* ------------------------------------------------------------------ источники лога */

    private File[] listLogs() {
        File[] fs = logDir().listFiles(new java.io.FileFilter() {
            @Override
            public boolean accept(File f) {
                return f.isFile() && f.getName().endsWith(".log") && f.getName().matches("[A-Za-z0-9._-]{1,80}");
            }
        });
        if (fs == null) return new File[0];
        Arrays.sort(fs, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        // Удалением исходных файлов занимается watcher: активный файл должен остаться доступным.
        return fs;
    }

    private JSONArray sourcesJson() throws Exception {
        JSONArray a = new JSONArray();
        File[] fs = listLogs();
        // по порядку записи: от старых к новым — так страница разбирает матчи по времени
        for (int i = fs.length - 1; i >= 0; i--) {
            File f = fs[i];
            String n = f.getName();
            JSONObject o = new JSONObject();
            o.put("id", n);
            o.put("name", n.startsWith("logcat-") ? "Игра " + n.substring(7, n.length() - 4) : n);
            o.put("kind", n.startsWith("logcat-") ? "logcat" : "player");
            o.put("size", f.length());
            o.put("mtime", f.lastModified());
            a.put(o);
        }
        return a;
    }

    /** Путь берётся только из нашего же списка, не от страницы. */
    private File sourceFile(String id) {
        if (id == null) return null;
        for (File f : listLogs()) if (f.getName().equals(id)) return f;
        return null;
    }

    /* ------------------------------------------------------------------ kv */

    private File kvFile(String key) {
        if (key == null || key.isEmpty() || key.length() > 80) return null;
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) return null;
        }
        return new File(kvDir(), key + ".json");
    }

    /* ------------------------------------------------------------------ база карт */

    private File cardDb() {
        File f = new File(module.dbDir(), "Raw_CardDatabase.mtga");
        return f.exists() && f.length() > 1024 ? f : null;
    }

    private static long dbAskedAt = 0;

    /** Не чаще раза в час просим модуль скопировать базы игры заново (root нужен только модулю). */
    private void refreshDb() {
        long now = System.currentTimeMillis();
        synchronized (Journal.class) {
            if (now - dbAskedAt < 3600000L) return;
            dbAskedAt = now;
        }
        module.requestDbs();
    }

    private SQLiteDatabase openDb() {
        File f = cardDb();
        if (f == null) return null;
        try {
            return SQLiteDatabase.openDatabase(f.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
        } catch (Exception e) {
            return null;
        }
    }

    private static String loc(SQLiteDatabase db, long id) {
        if (id <= 1) return "";
        try (Cursor c = db.rawQuery("select Loc from Localizations_enUS where LocId = ? limit 1",
                new String[]{String.valueOf(id)})) {
            if (c.moveToNext()) {
                String s = c.getString(0);
                return s == null ? "" : s.trim();
            }
        }
        return "";
    }

    private static String strip(String s) {
        return s.replace("<nobr>", "").replace("</nobr>", "").replace("<i>", "").replace("</i>", "")
                .replace("<b>", "").replace("</b>", "");
    }

    /** {@code o2oWoW} → {@code {2}{W}{W}}. */
    static String mana(String s) {
        StringBuilder b = new StringBuilder();
        if (s == null) return "";
        for (String t : s.split("o")) {
            if (t.isEmpty()) continue;
            b.append('{').append(t.replace("(", "").replace(")", "")).append('}');
        }
        return b.toString();
    }

    private static String colors(String col, String mana) {
        char[] order = {'W', 'U', 'B', 'R', 'G'};
        boolean[] on = new boolean[5];
        boolean any = false;
        if (col != null) {
            for (String p : col.split("[^0-9]+")) {
                if (p.isEmpty()) continue;
                try {
                    int n = Integer.parseInt(p);
                    if (n >= 1 && n <= 5) {
                        on[n - 1] = true;
                        any = true;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (!any && mana != null) for (int i = 0; i < 5; i++) if (mana.indexOf(order[i]) >= 0) on[i] = true;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 5; i++) if (on[i]) b.append(order[i]);
        return b.toString();
    }

    private static String col(Cursor c, String name) {
        int i = c.getColumnIndex(name);
        if (i < 0 || c.isNull(i)) return "";
        try {
            return c.getString(i);
        } catch (Exception e) {
            return "";
        }
    }

    /** Карта по GrpId: столбцы читаются по именам — их набор меняется между версиями игры. */
    private JSONObject info(SQLiteDatabase db, long grp, Map<String, String> pairs) throws Exception {
        String titleId, typeId, subId, manaRaw, colorsCol, set, num, rarity, abil;
        try (Cursor c = db.rawQuery("select * from Cards where GrpId = ? limit 1", new String[]{String.valueOf(grp)})) {
            if (!c.moveToNext()) return null;
            titleId = col(c, "TitleId");
            typeId = col(c, "TypeTextId");
            subId = col(c, "SubtypeTextId");
            manaRaw = col(c, "OldSchoolManaText");
            colorsCol = col(c, "Colors");
            set = col(c, "ExpansionCode");
            num = col(c, "CollectorNumber");
            rarity = col(c, "Rarity");
            abil = col(c, "AbilityIds");
        }
        String en = loc(db, parseLong(titleId, 0));
        String ty = loc(db, parseLong(typeId, 0));
        String sub = loc(db, parseLong(subId, 0));
        String tyRu = tr(pairs, ty);
        String subRu = tr(pairs, sub);
        JSONObject o = new JSONObject();
        o.put("en", en);
        o.put("ru", tr(pairs, en));
        o.put("type", sub.isEmpty() ? ty : ty + " — " + sub);
        o.put("typeRu", tyRu.isEmpty() ? "" : (sub.isEmpty() || subRu.isEmpty() ? tyRu : tyRu + " — " + subRu));
        o.put("mana", mana(manaRaw));
        o.put("colors", colors(colorsCol, manaRaw));
        o.put("set", set);
        o.put("num", num);
        o.put("rarity", rarity);
        JSONArray text = new JSONArray();
        List<String> seen = new ArrayList<>();
        for (Integer aid : Cards.parseAbilityIds(abil)) {
            try (Cursor a = db.rawQuery("select l.Loc from Abilities ab join Localizations_enUS l on l.LocId = ab.TextId "
                    + "where ab.Id = ? limit 1", new String[]{String.valueOf(aid)})) {
                if (a.moveToNext()) {
                    String t = a.getString(0);
                    if (t == null || t.trim().isEmpty()) continue;
                    t = strip(t.trim());
                    if (seen.contains(t)) continue;
                    seen.add(t);
                    text.put(new JSONArray().put(t).put(tr(pairs, t)));
                }
            }
        }
        o.put("text", text);
        return o;
    }

    private static String tr(Map<String, String> pairs, String en) {
        if (en == null || en.isEmpty()) return "";
        String r = pairs.get(en);
        return r == null ? "" : r;
    }

    private JSONObject cardInfos(String ids) throws Exception {
        JSONObject out = new JSONObject();
        if (ids == null || ids.isEmpty()) return out;
        SQLiteDatabase db = openDb();
        if (db == null) {
            refreshDb();
            return out;
        }
        boolean missing = false;
        try {
            Map<String, String> pairs = cards.current();
            String[] parts = ids.split(",");
            for (int i = 0; i < parts.length && i < 400; i++) {
                long g = parseLong(parts[i].trim(), 0);
                if (g <= 0) continue;
                JSONObject o = info(db, g, pairs);
                if (o != null) out.put(String.valueOf(g), o);
                else missing = true;
            }
        } finally {
            db.close();
        }
        // карты нового выпуска: копия базы устарела — просим модуль скопировать свежую
        if (missing) refreshDb();
        return out;
    }

    private String namesKey = null;
    private byte[] namesCache = null;

    /** Названия всех карт: английское → русское. Большой ответ — держим готовым, пока не сменился словарь. */
    private synchronized byte[] namesJson() throws Exception {
        File dbf = cardDb();
        File pf = null;
        try {
            pf = new PackStore(ctx).activeFile();
        } catch (Exception ignored) {
        }
        String key = (dbf == null ? "" : dbf.length() + ":" + dbf.lastModified())
                + "|" + (pf == null ? "" : pf.getPath() + ":" + pf.length() + ":" + pf.lastModified());
        if (namesCache != null && key.equals(namesKey)) return namesCache;
        JSONObject names = new JSONObject();
        SQLiteDatabase db = openDb();
        if (db != null) {
            try {
                Map<String, String> pairs = cards.current();
                try (Cursor c = db.rawQuery("select distinct l.Loc from Cards cd join Localizations_enUS l "
                        + "on l.LocId = cd.TitleId where cd.IsToken = 0", null)) {
                    while (c.moveToNext()) {
                        String en = c.getString(0);
                        if (en != null && !en.isEmpty()) names.put(en, tr(pairs, en));
                    }
                } catch (Exception e) {
                    // в старой базе может не быть IsToken
                    try (Cursor c = db.rawQuery("select distinct l.Loc from Cards cd join Localizations_enUS l "
                            + "on l.LocId = cd.TitleId", null)) {
                        while (c.moveToNext()) {
                            String en = c.getString(0);
                            if (en != null && !en.isEmpty()) names.put(en, tr(pairs, en));
                        }
                    }
                }
            } finally {
                db.close();
            }
        }
        namesCache = new JSONObject().put("names", names).toString().getBytes(StandardCharsets.UTF_8);
        namesKey = key;
        return namesCache;
    }

    private JSONArray lookup(String namesParam) throws Exception {
        JSONArray out = new JSONArray();
        if (namesParam == null) return out;
        String[] names = namesParam.split("\\|");
        SQLiteDatabase db = openDb();
        try {
            int n = 0;
            for (String name : names) {
                String nm = name.trim();
                if (nm.isEmpty()) continue;
                if (n++ >= 200) break;
                long id = 0;
                if (db != null) {
                    try (Cursor c = db.rawQuery("select cd.GrpId from Cards cd join Localizations_enUS l on l.LocId = cd.TitleId "
                            + "where l.Loc = ? order by cd.GrpId desc limit 1", new String[]{nm})) {
                        if (c.moveToNext()) id = c.getLong(0);
                    }
                }
                out.put(id);
            }
        } finally {
            if (db != null) db.close();
        }
        return out;
    }

    private JSONArray setCards(String code) throws Exception {
        JSONArray out = new JSONArray();
        StringBuilder clean = new StringBuilder();
        if (code != null) {
            for (int i = 0; i < code.length() && clean.length() < 8; i++) {
                char ch = code.charAt(i);
                if (Character.isLetterOrDigit(ch) && ch < 128) clean.append(ch);
            }
        }
        if (clean.length() == 0) return out;
        SQLiteDatabase db = openDb();
        if (db == null) return out;
        try {
            Map<String, String> pairs = cards.current();
            List<Long> ids = new ArrayList<>();
            try (Cursor c = db.rawQuery("select min(cd.GrpId), l.Loc from Cards cd join Localizations_enUS l on l.LocId = cd.TitleId "
                    + "where upper(cd.ExpansionCode) = upper(?) group by l.Loc order by l.Loc limit 600",
                    new String[]{clean.toString()})) {
                while (c.moveToNext()) ids.add(c.getLong(0));
            }
            for (Long g : ids) {
                JSONObject o = info(db, g, pairs);
                if (o == null) continue;
                out.put(new JSONObject().put("en", o.opt("en")).put("ru", o.opt("ru"))
                        .put("type", o.opt("type")).put("mana", o.opt("mana")));
            }
        } finally {
            db.close();
        }
        return out;
    }

    /* ------------------------------------------------------------------ картинки (Scryfall) */

    private static long lastScryfall = 0;
    private static long imgBytes = -1;

    /** Не чаще одного запроса к api.scryfall.com в 100 мс — правило Scryfall. */
    private static synchronized void scryfallWait() {
        long now = System.currentTimeMillis();
        long wait = lastScryfall + 100 - now;
        if (wait > 0) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException ignored) {
            }
        }
        lastScryfall = System.currentTimeMillis();
    }

    private synchronized long imgCacheSize() {
        if (imgBytes < 0) {
            long t = 0;
            File[] fs = imgDir().listFiles();
            if (fs != null) for (File f : fs) t += f.length();
            imgBytes = t;
        }
        return imgBytes;
    }

    private String userAgent() {
        String v = "dev";
        try {
            v = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        return "mtga-ru-launcher/" + v;
    }

    private byte[] fetch(String url) {
        scryfallWait();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", userAgent());
            c.setRequestProperty("Accept", "image/jpeg,image/*;q=0.9,*/*;q=0.5");
            if (c.getResponseCode() != 200) return null;
            String type = c.getContentType();
            if (type == null || !type.startsWith("image/")) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream(64 * 1024);
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bo.write(buf, 0, n);
                    if (bo.size() > 4 * 1024 * 1024) return null;
                }
                return bo.toByteArray();
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Картинка карты: из кэша, иначе со Scryfall по arena_id, затем по точному названию. Неудача помнится сутки. */
    private byte[] image(long grp, String name, String size) throws IOException {
        String version = "n".equals(size) ? "normal" : "small";
        File dir = imgDir();
        File file = new File(dir, grp + "-" + version.charAt(0) + ".jpg");
        File miss = new File(dir, grp + "-" + version.charAt(0) + ".miss");
        if (file.exists()) {
            file.setLastModified(System.currentTimeMillis());
            return readAll(file, 8 << 20);
        }
        if (miss.exists() && System.currentTimeMillis() - miss.lastModified() < 86400000L) return null;
        byte[] b = null;
        if (grp > 0) b = fetch("https://api.scryfall.com/cards/arena/" + grp + "?format=image&version=" + version);
        if (b == null && name != null && !name.trim().isEmpty()) {
            b = fetch("https://api.scryfall.com/cards/named?exact=" + URLEncoder.encode(name.trim(), "UTF-8")
                    + "&format=image&version=" + version);
        }
        dir.mkdirs();
        if (b == null) {
            new FileOutputStream(miss).close();
            return null;
        }
        try (FileOutputStream o = new FileOutputStream(file)) {
            o.write(b);
        }
        long total;
        synchronized (this) {
            total = imgCacheSize() + b.length;
            imgBytes = total;
        }
        if (total > IMG_CACHE_MAX) evict(dir);
        return b;
    }

    /** Давно не нужные картинки удаляются, пока кэш не станет меньше 90 % предела. */
    private synchronized void evict(File dir) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        Arrays.sort(fs, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(a.lastModified(), b.lastModified());
            }
        });
        long total = 0;
        for (File f : fs) total += f.length();
        for (File f : fs) {
            if (total <= IMG_CACHE_MAX / 10 * 9) break;
            long l = f.length();
            if (f.delete()) total -= l;
        }
        imgBytes = total;
    }

    /* ------------------------------------------------------------------ мелочи */

    private byte[] asset(String path) throws IOException {
        try (InputStream in = ctx.getAssets().open(path)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream(64 * 1024);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        }
    }

    private static byte[] readAll(File f, long limit) throws IOException {
        long len = Math.min(f.length(), limit);
        byte[] out = new byte[(int) len];
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            r.readFully(out);
        }
        return out;
    }

    private static void deleteTree(File d) {
        File[] fs = d.listFiles();
        if (fs != null) for (File f : fs) f.delete();
        d.delete();
    }

    private static long parseLong(String s, long def) {
        if (s == null) return def;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String cut(String s, int n) {
        return s.length() > n ? s.substring(0, n) : s;
    }

    private static void json(Socket s, int code, JSONObject o) throws IOException {
        send(s, code, "application/json; charset=utf-8", o.toString().getBytes(StandardCharsets.UTF_8), null);
    }

    private static void err(Socket s, int code, String msg) throws IOException {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false).put("error", msg);
        } catch (Exception ignored) {
        }
        json(s, code, o);
    }

    private static void send(Socket s, int code, String type, byte[] body, String extra) throws IOException {
        OutputStream out = s.getOutputStream();
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "ERR") + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + (extra != null && extra.contains("Cache-Control") ? "" : "Cache-Control: no-store\r\n")
                + (extra == null ? "" : extra)
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }
}
