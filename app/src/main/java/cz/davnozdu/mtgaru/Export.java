package cz.davnozdu.mtgaru;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Экспорт непереведённого: собирает zip с заданием для любой LLM.
 *
 * Базы игры лежат в /sdcard/Android/data/com.wizards.mtga/files/Downloads/Raw/ — чужой каталог,
 * приложению он недоступен, поэтому копируем через su в свой кэш и читаем обычным SQLite.
 *
 * Состав архива:
 *   INSTRUCTIONS.md  — что и как переводить, формат ответа
 *   strings.json     — что переводить: id, kind, en
 *   glossary.tsv     — уже переведённые пары (для консистентности терминов)
 *   meta.json        — счётчики и версия клиента
 */
public class Export {

    public static final String ZIP_NAME = "mtga-ru-export.zip";

    private static final Pattern TAG = Pattern.compile("<[^<>]{1,120}>");

    private final Context ctx;

    public Export(Context context) {
        this.ctx = context.getApplicationContext();
    }

    public File zipFile() {
        File dir = ctx.getExternalFilesDir(null);
        return new File(dir == null ? ctx.getFilesDir() : dir, ZIP_NAME);
    }

    /** Счётчики последнего разбора. */
    public static final class Stats {
        public int uiTotal, uiMissing, nameTotal, nameMissing, textTotal, textMissing;
    }

    private Stats last = new Stats();

    public Stats stats() {
        return last;
    }

    /** Возвращает текст-отчёт (сколько строк выгружено) или бросает IOException. */
    public String build(PackStore store, boolean flavor) throws IOException {
        Map<String, String> strings = missing(store, false, flavor);
        Stats st = last;
        writeZip(strings, store, st.uiTotal, st.uiMissing, st.nameTotal, st.nameMissing, st.textTotal, st.textMissing);
        return "непереведённого: интерфейс " + st.uiMissing + ", имена карт " + st.nameMissing
                + ", тексты карт " + st.textMissing + " (всего " + strings.size() + " строк)";
    }

    /**
     * Английский текст -> тип строки ("text", "name", "ui"). Нужен валидатору, чтобы
     * проверять рамку карты именно у текстов правил, а не у всего подряд.
     * Если копий баз нет, возвращает пустой индекс — тогда проверяются только общие правила.
     */
    public Map<String, String> kindIndex() {
        Map<String, String> out = new LinkedHashMap<>();
        File ui = copyRawQuiet("Raw_ClientLocalization");
        File cards = copyRawQuiet("Raw_CardDatabase");
        try {
            if (ui != null) {
                try (SQLiteDatabase db = SQLiteDatabase.openDatabase(ui.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
                     Cursor c = db.rawQuery("select enUS from Loc where enUS is not null and enUS <> ''", null)) {
                    while (c.moveToNext()) out.put(c.getString(0), "ui");
                }
            }
            if (cards != null) {
                try (SQLiteDatabase db = SQLiteDatabase.openDatabase(cards.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY)) {
                    try (Cursor c = db.rawQuery(
                            "select distinct l.Loc from Cards cd join Localizations_enUS l on l.LocId = cd.TitleId "
                                    + "where l.Loc is not null and l.Loc <> ''", null)) {
                        while (c.moveToNext()) out.put(c.getString(0), "name");
                    }
                    // тексты: вариант Formatted=0, а если его нет — Formatted=1 (у ~47 тыс. текстов новых
                    // карт есть только он; раньше их не видели вовсе, и карты оставались английскими)
                    try (Cursor t = db.rawQuery(
                            "select LocId, Loc from Localizations_enUS l where Formatted in (0, 1) and Loc is not null and Loc <> '' "
                                + "and (Formatted = 0 or not exists (select 1 from Localizations_enUS z where z.LocId = l.LocId and z.Formatted = 0))", null)) {
                        while (t.moveToNext()) out.put(t.getString(1), "text");
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private File copyRawQuiet(String prefix) {
        File copy = new File(new Module(ctx).dbDir(), prefix + ".mtga");
        return copy.exists() && copy.length() > 1024 ? copy : null;
    }

    /** id -> английский текст: всё, чего нет в активном переводе. */
    public Map<String, String> missing(PackStore store) throws IOException {
        return missing(store, false, false);
    }

    /**
     * @param everything true — брать все строки баз, не глядя на текущий перевод
     *                   (кнопка «перевести всё с нуля»).
     */
    public Map<String, String> missing(PackStore store, boolean everything, boolean flavor) throws IOException {
        File ui = copyRaw("Raw_ClientLocalization");
        File cards = copyRaw("Raw_CardDatabase");
        if (ui == null && cards == null) {
            throw new IOException("баз игры ещё нет в копии. Модуль получил запрос — повторите сбор через несколько секунд");
        }

        Set<String> known = everything ? new HashSet<String>() : glossaryKeys(store);
        Set<String> seen = new HashSet<String>(known);
        Stats st = new Stats();
        Map<String, String> strings = new LinkedHashMap<>();

        if (ui != null) {
            try (SQLiteDatabase db = SQLiteDatabase.openDatabase(ui.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
                 Cursor c = db.rawQuery("select Key, enUS from Loc where enUS is not null and enUS <> ''", null)) {
                while (c.moveToNext()) {
                    st.uiTotal++;
                    String key = c.getString(0);
                    String en = c.getString(1);
                    String id = "ui:" + key;
                    if (Rules.skip(id, en)) continue;
                    if (!seen.add(norm(en))) continue;
                    st.uiMissing++;
                    strings.put(id, en);
                }
            }
        }

        if (cards != null) {
            try (SQLiteDatabase db = SQLiteDatabase.openDatabase(cards.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY)) {
                try (Cursor c = db.rawQuery(
                        "select distinct cd.GrpId, l.Loc from Cards cd join Localizations_enUS l on l.LocId = cd.TitleId "
                                + "where l.Loc is not null and l.Loc <> ''", null)) {
                    while (c.moveToNext()) {
                        st.nameTotal++;
                        String en = c.getString(1);
                        String id = "name:" + c.getInt(0);
                        if (Rules.skip(id, en)) continue;
                        if (!seen.add(norm(en))) continue;
                        st.nameMissing++;
                        strings.put(id, en);
                    }
                }
                // флейвор (художественные цитаты) — треть объёма текстов; переводим только по галочке
                Set<Integer> flavorIds = new HashSet<Integer>();
                if (!flavor) {
                    try (Cursor f = db.rawQuery("select distinct FlavorTextId from Cards where FlavorTextId > 0", null)) {
                        while (f.moveToNext()) flavorIds.add(f.getInt(0));
                    } catch (Exception ignored) {
                        // в базе нет колонки — фильтровать нечего
                    }
                }
                // Formatted=0, а если его нет — Formatted=1 (см. выше)
                try (Cursor t = db.rawQuery(
                        "select LocId, Loc from Localizations_enUS l where Formatted in (0, 1) and Loc is not null and Loc <> '' "
                                + "and (Formatted = 0 or not exists (select 1 from Localizations_enUS z where z.LocId = l.LocId and z.Formatted = 0))", null)) {
                    while (t.moveToNext()) {
                        st.textTotal++;
                        if (flavorIds.contains(t.getInt(0))) continue;
                        String en = t.getString(1);
                        String id = "text:" + t.getInt(0);
                        if (Rules.skip(id, en)) continue;
                        if (!seen.add(norm(en))) continue;
                        st.textMissing++;
                        strings.put(id, en);
                    }
                }
            }
        }

        last = st;
        return strings;
    }

    /* ------------------------------------------------------------------ */

    private void writeZip(Map<String, String> strings, PackStore store,
                          int uiTotal, int uiMissing, int nameTotal, int nameMissing,
                          int textTotal, int textMissing) throws IOException {
        File out = zipFile();
        File parent = out.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(parent, out.getName() + ".tmp");

        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tmp))) {
            zos.putNextEntry(new ZipEntry("INSTRUCTIONS.md"));
            zos.write(instructionsAsset().getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("strings.json"));
            zos.write(toJson(strings).getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("glossary.tsv"));
            zos.write(glossaryTsv(store).getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("meta.json"));
            JSONObject meta = new JSONObject();
            try {
                meta.put("generated", new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date()));
                meta.put("ui_total", uiTotal);
                meta.put("ui_missing", uiMissing);
                meta.put("card_names_total", nameTotal);
                meta.put("card_names_missing", nameMissing);
                meta.put("card_texts_total", textTotal);
                meta.put("card_texts_missing", textMissing);
                meta.put("strings", strings.size());
            } catch (Exception ignored) {
            }
            zos.write(meta.toString().getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        if (!tmp.renameTo(out)) {
            out.delete();
            if (!tmp.renameTo(out)) {
                tmp.delete();
                throw new IOException("не удалось сохранить архив " + out.getName());
            }
        }
    }

    private static String toJson(Map<String, String> strings) {
        StringBuilder b = new StringBuilder("{\n");
        int i = 0;
        for (Map.Entry<String, String> e : strings.entrySet()) {
            String id = e.getKey();
            String en = e.getValue();
            String kind = id.substring(0, id.indexOf(':'));
            if (i++ > 0) b.append(",\n");
            b.append('"').append(esc(id)).append("\":{");
            b.append("\"kind\":\"").append(kind).append("\",");
            b.append("\"max\":").append(Rules.budget(id, en)).append(',');
            if ("text".equals(kind)) {
                int maxLines = Math.max(Rules.CARD_LINES, Rules.lines(en, Rules.CARD_WIDTH)) + 1;
                b.append("\"max_lines\":").append(maxLines).append(',');
            }
            b.append("\"en\":\"").append(esc(en)).append("\"}");
        }
        return b.append("\n}\n").toString();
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

    private String glossaryTsv(PackStore store) {
        StringBuilder b = new StringBuilder();
        String active = store.active();
        if (active == null) return "";
        try {
            String json = store.activeJson();
            JSONObject o = new JSONObject(json);
            java.util.Iterator<String> it = o.keys();
            int n = 0;
            while (it.hasNext() && n < 4000) {
                String k = it.next();
                if (k.startsWith(Rules.REGEX_PREFIX)) continue;
                if (k.indexOf('\t') >= 0 || k.indexOf('\n') >= 0 || k.indexOf('\r') >= 0) continue;
                b.append(k).append('\t').append(o.optString(k, "").replace("\t", " ")).append('\n');
                n++;
            }
        } catch (Exception ignored) {
        }
        return b.toString();
    }

    private Set<String> glossaryKeys(PackStore store) {
        Set<String> out = new HashSet<>();
        String active = store.active();
        if (active == null) return out;
        try {
            JSONObject o = new JSONObject(store.activeJson());
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (!k.startsWith(Rules.REGEX_PREFIX)) out.add(norm(k));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static String norm(String s) {
        if (s == null) return "";
        String noTags = TAG.matcher(s).replaceAll(" ");
        return noTags.replaceAll("\\s+", " ").trim().toLowerCase(Locale.US);
    }

    /** Находит свежий Raw_*-файл в каталоге игры и копирует его в кэш приложения через su. */


    /**
     * Базы игры читает модуль (у приложения нет доступа к чужому Android/data).
     * Он кладёт копии в наш внешний каталог db/, здесь мы их просто берём.
     * Если копий ещё нет — просим модуль и говорим пользователю повторить.
     */
    private File copyRaw(String prefix) {
        Module module = new Module(ctx);
        File copy = new File(module.dbDir(), prefix + ".mtga");
        if (copy.exists() && copy.length() > 1024) return copy;
        module.requestDbs();
        return null;
    }

    /* ------------------------------------------------------------------ инструкция */

    /** Инструкция для LLM лежит отдельным .md в assets, чтобы её можно было править как текст. */
    private String instructionsAsset() {
        try (InputStream in = ctx.getAssets().open("INSTRUCTIONS.md")) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "# Задание\n\nНе удалось прочитать INSTRUCTIONS.md из приложения: " + e.getMessage() + "\n";
        }
    }
}
