package cz.davnozdu.mtgaru;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONObject;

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
    private static final String RAW = "/sdcard/Android/data/com.wizards.mtga/files/Downloads/Raw";

    private static final Pattern TAG = Pattern.compile("<[^>]{1,40}>");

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
    public String build(PackStore store) throws IOException {
        Map<String, String> strings = missing(store);
        Stats st = last;
        writeZip(strings, store, st.uiTotal, st.uiMissing, st.nameTotal, st.nameMissing, st.textTotal, st.textMissing);
        return "непереведённого: интерфейс " + st.uiMissing + ", имена карт " + st.nameMissing
                + ", тексты карт " + st.textMissing + " (всего " + strings.size() + " строк)";
    }

    /** id -> английский текст: всё, чего нет в активном переводе. */
    public Map<String, String> missing(PackStore store) throws IOException {
        File ui = copyRaw("Raw_ClientLocalization");
        File cards = copyRaw("Raw_CardDatabase");
        if (ui == null && cards == null) {
            throw new IOException("баз игры ещё нет в копии. Модуль получил запрос — повторите сбор через несколько секунд");
        }

        Set<String> known = glossaryKeys(store);
        Stats st = new Stats();
        Map<String, String> strings = new LinkedHashMap<>();

        if (ui != null) {
            SQLiteDatabase db = SQLiteDatabase.openDatabase(ui.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            Cursor c = db.rawQuery("select Key, enUS from Loc where enUS is not null and enUS <> ''", null);
            while (c.moveToNext()) {
                st.uiTotal++;
                String key = c.getString(0);
                String en = c.getString(1);
                if (known.contains(norm(en))) continue;
                st.uiMissing++;
                strings.put("ui:" + key, en);
            }
            c.close();
            db.close();
        }

        if (cards != null) {
            SQLiteDatabase db = SQLiteDatabase.openDatabase(cards.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);

            Cursor c = db.rawQuery(
                    "select distinct cd.GrpId, l.Loc from Cards cd join Localizations_enUS l on l.LocId = cd.TitleId "
                            + "where l.Loc is not null and l.Loc <> ''", null);
            while (c.moveToNext()) {
                st.nameTotal++;
                String en = c.getString(1);
                if (known.contains(norm(en))) continue;
                st.nameMissing++;
                strings.put("name:" + c.getInt(0), en);
            }
            c.close();

            Cursor t = db.rawQuery(
                    "select LocId, Loc from Localizations_enUS where Formatted = 0 and Loc is not null and Loc <> ''", null);
            while (t.moveToNext()) {
                st.textTotal++;
                String en = t.getString(1);
                if (known.contains(norm(en))) continue;
                st.textMissing++;
                strings.put("text:" + t.getInt(0), en);
            }
            t.close();
            db.close();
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

        ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(out));
        try {
            zos.putNextEntry(new ZipEntry("INSTRUCTIONS.md"));
            zos.write(instructions().getBytes(StandardCharsets.UTF_8));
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
        } finally {
            zos.close();
        }
    }

    private static String toJson(Map<String, String> strings) {
        StringBuilder b = new StringBuilder("{\n");
        int i = 0;
        for (Map.Entry<String, String> e : strings.entrySet()) {
            String id = e.getKey();
            String kind = id.substring(0, id.indexOf(':'));
            if (i++ > 0) b.append(",\n");
            b.append('"').append(esc(id)).append("\":{");
            b.append("\"kind\":\"").append(kind).append("\",");
            b.append("\"en\":\"").append(esc(e.getValue())).append("\"}");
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
                if (k.indexOf('\t') >= 0 || k.indexOf('\n') >= 0) continue;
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
            while (it.hasNext()) out.add(norm(it.next()));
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

    private static String instructions() {
        return "# Задание на перевод MTG Arena (Android)\n" +
                "\n" +
                "В архиве лежит `strings.json` — строки игры, которых нет в текущем переводе.\n" +
                "Нужно вернуть **один zip-архив**, который принимает лаунчер MTGA RU без доработок.\n" +
                "\n" +
                "## Формат ответа\n" +
                "\n" +
                "```\n" +
                "translation.zip\n" +
                "└── Text/\n" +
                "    ├── Интерфейс.txt      строки с id, начинающимся на ui:\n" +
                "    ├── Card names.txt     id начинается на name:\n" +
                "    └── Card text.txt      id начинается на text:\n" +
                "```\n" +
                "\n" +
                "Каждый файл — обычный UTF-8 текст, по одной паре на строку, разделитель — первый символ `=`:\n" +
                "\n" +
                "```\n" +
                "<английский текст>=<русский текст>\n" +
                "```\n" +
                "\n" +
                "Ключ (левая часть) должен **побайтово совпадать** со значением поля `en` из `strings.json`:\n" +
                "те же пробелы, регистр, теги, знаки препинания. Правая часть — перевод.\n" +
                "Строки, которые не переводим (например, только цифры или служебные ключи), просто не выводить.\n" +
                "\n" +
                "## Обязательные правила\n" +
                "\n" +
                "1. Плейсхолдеры сохранять без изменений: `{mana}`, `{numeral}`, `{card}`, `{player}`, `%s`, `%1$s`,\n" +
                "   `{T}`, `{C}`, `+1/+1`. Порядок слов можно менять, сами плейсхолдеры — нет.\n" +
                "2. Rich-text теги сохранять: `<#RRGGBB>...</color>`, `<b>`, `<i>`, `<nobr>`, `<size=..>`. Теги можно\n" +
                "   переносить внутри строки, но нельзя терять, дублировать или менять в них цвета.\n" +
                "3. Символы маны не переводить: `{W}`, `{U}`, `{B}`, `{R}`, `{G}`, `{X}`, `{2}`, `{W/P}`.\n" +
                "4. Не переводить собственные имена карт в `Card names.txt` механически: используйте\n" +
                "   официальные русские названия карт MTG (Scryfall: `printed_name` для `lang=ru`), если они\n" +
                "   известны; иначе — транслитерация, принятая в русском сообществе MTG.\n" +
                "5. Термины механик брать из `glossary.tsv` (это уже утверждённые переводы) и соблюдать\n" +
                "   единообразие: Flying → Полёт, Trample → Пробивной удар, Haste → Ускорение и т.д.\n" +
                "6. `Card text.txt` — текст правил. Одна пара на строку файла: переводы строк внутри значения\n" +
                "   запрещены, заменяйте их пробелом.\n" +
                "7. Не добавлять пояснений, комментариев, markdown — только файлы и только пары.\n" +
                "\n" +
                "## Проверка перед сдачей\n" +
                "\n" +
                "* число строк в файлах ≤ числа строк в `strings.json`;\n" +
                "* каждый ключ существует в `strings.json` (нет опечаток в левой части);\n" +
                "* число `{...}` и `<...>` слева и справа совпадает по типам;\n" +
                "* кодировка UTF-8 без BOM, переводы строк LF или CRLF — допустимо и то и другое.\n" +
                "\n" +
                "## Как это будет применено\n" +
                "\n" +
                "Архив импортируется в приложение MTGA RU кнопкой «Загрузить перевод»: строки читаются\n" +
                "в память игры и подменяют английский текст на лету. Файлы игры не изменяются.\n" +
                "Несколько архивов можно держать одновременно и переключаться между ними.\n";
    }
}
