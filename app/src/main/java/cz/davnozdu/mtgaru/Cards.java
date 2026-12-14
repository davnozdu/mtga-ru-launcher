package cz.davnozdu.mtgaru;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Поиск карт по базам игры и их текущему переводу — чтобы править перевод вручную.
 * Карта ищется и по английскому названию, и по русскому (из активного пака).
 */
public class Cards {

    public static final class Entry {
        public int grpId;
        public String en;      // английский текст (ключ словаря)
        public String ru;      // текущий перевод или пусто
        public String kind;    // "name" или "text"
        public String title;   // английское название карты, к которой относится текст
    }

    private final Context ctx;
    private final PackStore store;

    public Cards(Context context, PackStore store) {
        this.ctx = context.getApplicationContext();
        this.store = store;
    }

    private SQLiteDatabase open(String prefix) {
        File f = new File(new Module(ctx).dbDir(), prefix + ".mtga");
        if (!f.exists() || f.length() < 1024) return null;
        return SQLiteDatabase.openDatabase(f.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
    }

    private String cacheKey = null;
    private Map<String, String> cache = null;

    /**
     * Активный перевод в виде en -> ru. Разбор 13 МБ JSON на каждый поиск давал десятки МБ
     * мусора на запрос, поэтому держим одну копию, пока файл словаря не изменился.
     */
    public synchronized Map<String, String> current() {
        java.io.File f = store.activeFile();
        String key = f == null ? "" : f.getAbsolutePath() + ":" + f.length() + ":" + f.lastModified();
        if (cache != null && key.equals(cacheKey)) return cache;
        Map<String, String> out = new LinkedHashMap<>();
        if (f != null) {
            try {
                JSONObject o = new JSONObject(store.activeJson());
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    out.put(k, o.optString(k, ""));
                }
            } catch (Exception ignored) {
            }
        }
        cache = java.util.Collections.unmodifiableMap(out);
        cacheKey = key;
        return cache;
    }

    /** Поиск: сначала по русскому переводу, потом по английскому названию. */
    public List<Entry> search(String q, int limit) {
        List<Entry> out = new ArrayList<>();
        if (q == null || q.trim().length() < 2) return out;
        String needle = q.trim().toLowerCase(Locale.ROOT);
        Map<String, String> pairs = current();

        // 1) по русскому: находим английские строки, у которых перевод содержит запрос
        List<String> byRussian = new ArrayList<>();
        for (Map.Entry<String, String> e : pairs.entrySet()) {
            if (e.getKey().startsWith(Rules.REGEX_PREFIX)) continue;   // регулярки XUnity — не строки игры
            if (e.getValue().toLowerCase(Locale.ROOT).contains(needle)) byRussian.add(e.getKey());
            if (byRussian.size() >= limit) break;
        }

        SQLiteDatabase db = open("Raw_CardDatabase");
        try {
            for (String en : byRussian) {
                Entry entry = new Entry();
                entry.en = en;
                entry.ru = pairs.get(en);
                entry.kind = "ui";
                entry.title = en;
                if (db != null) {
                    try (Cursor c = db.rawQuery(
                            "select cd.GrpId from Cards cd join Localizations_enUS l on l.LocId = cd.TitleId "
                                    + "where l.Loc = ? limit 1", new String[]{en})) {
                        if (c.moveToNext()) {
                            entry.grpId = c.getInt(0);
                            entry.kind = "name";
                        }
                    }
                    if (entry.grpId == 0) {
                        try (Cursor t = db.rawQuery(
                                "select 1 from Localizations_enUS where Formatted in (0, 1) and Loc = ? limit 1",
                                new String[]{en})) {
                            if (t.moveToNext()) entry.kind = "text";
                        }
                    }
                }
                out.add(entry);
            }

            if (db == null) return out;
            String like = "%" + needle.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            try (Cursor c = db.rawQuery(
                    "select distinct cd.GrpId, l.Loc from Cards cd join Localizations_enUS l on l.LocId = cd.TitleId "
                            + "where lower(l.Loc) like ? escape '\\' order by length(l.Loc) limit " + limit,
                    new String[]{like})) {
                while (c.moveToNext()) {
                    Entry entry = new Entry();
                    entry.grpId = c.getInt(0);
                    entry.en = c.getString(1);
                    entry.ru = pairs.get(entry.en);
                    entry.kind = "name";
                    entry.title = entry.en;
                    boolean dup = false;
                    for (int i = 0; i < out.size(); i++) {
                        if (out.get(i).en.equals(entry.en)) dup = true;
                    }
                    if (!dup) out.add(entry);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (db != null) db.close();
        }
        return out;
    }

    /**
     * AbilityIds в базе MTGA — строка "abilityId:textId,abilityId:textId,…"; на всякий случай
     * понимаем и JSON-массив "[id, id]". Берём id способности (часть до ':').
     */
    static List<Integer> parseAbilityIds(String ids) {
        List<Integer> out = new ArrayList<>();
        if (ids == null) return out;
        String[] parts = ids.replace("[", "").replace("]", "").replace("\"", "").split("[,;\\s]+");
        for (int i = 0; i < parts.length && out.size() < 40; i++) {
            String p = parts[i].trim();
            int colon = p.indexOf(':');
            if (colon >= 0) p = p.substring(0, colon);
            if (p.isEmpty()) continue;
            try {
                int id = Integer.parseInt(p.trim());
                if (id > 0 && !out.contains(id)) out.add(id);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    /** Тексты правил карты: Abilities -> Localizations_enUS. */
    public List<Entry> texts(int grpId) {
        List<Entry> out = new ArrayList<>();
        SQLiteDatabase db = open("Raw_CardDatabase");
        if (db == null) return out;
        Map<String, String> pairs = current();
        try {
            String title = null;
            String ids = null;
            try (Cursor c = db.rawQuery(
                    "select l.Loc, cd.AbilityIds from Cards cd join Localizations_enUS l on l.LocId = cd.TitleId "
                            + "where cd.GrpId = ?", new String[]{String.valueOf(grpId)})) {
                if (c.moveToNext()) {
                    title = c.getString(0);
                    ids = c.getString(1);
                }
            }
            if (ids == null || ids.isEmpty()) return out;

            List<Integer> abilityIds = parseAbilityIds(ids);
            for (int i = 0; i < abilityIds.size(); i++) {
                try (Cursor a = db.rawQuery(
                        "select l.Loc from Abilities ab join Localizations_enUS l on l.LocId = ab.TextId "
                                + "where ab.Id = ?", new String[]{String.valueOf(abilityIds.get(i))})) {
                    if (a.moveToNext()) {
                        String en = a.getString(0);
                        if (en != null && !en.trim().isEmpty()) {
                            Entry entry = new Entry();
                            entry.grpId = grpId;
                            entry.en = en;
                            entry.ru = pairs.get(en);
                            entry.kind = "text";
                            entry.title = title;
                            boolean dup = false;
                            for (int j = 0; j < out.size(); j++) {
                                if (out.get(j).en.equals(en)) dup = true;
                            }
                            if (!dup) out.add(entry);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            db.close();
        }
        return out;
    }
}
