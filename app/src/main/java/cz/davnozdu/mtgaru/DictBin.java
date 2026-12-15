package cz.davnozdu.mtgaru;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

/**
 * dict.bin — словарь для нативного агента (формат: native/src/dict_format.h).
 *
 * Агент отображает файл в память и ничего не разбирает: строки перевода хранятся в UTF-16
 * (как в il2cpp), поиск — по хэш-таблицам. Сборка потоковая: pack.json не поднимается в
 * память целиком. Результат побайтно совпадает с tools/build_dict_bin.py.
 */
public final class DictBin {

    public static final int FLAG_FIT = 1, FLAG_FONT_FIX = 2, FLAG_MARQUEE = 4, FLAG_ORIGINAL = 8;
    private static final int MAGIC = 0x5552544D, VERSION = 1;
    private static final int EMPTY = 0xFFFFFFFF;

    private DictBin() {
    }

    /** Источник пар ключ → перевод в порядке файла. */
    public interface Pairs {
        /** @return {ключ, значение} или null в конце */
        String[] next() throws IOException;
    }

    private static final Pattern MANA_TOKEN = Pattern.compile("\\{o([A-Za-z0-9/o]+)\\}");

    /** {o8} / {oT} / {o1oB} / {o2oR} → <sprite="SpriteSheet_ManaIcons" name="x..." color="#FFFFFF"> */
    static String manaToSprite(String s) {
        if (s == null || s.indexOf("{o") < 0) return s;
        Matcher m = MANA_TOKEN.matcher(s);
        StringBuffer sb = new StringBuffer(s.length() + 64);
        while (m.find()) {
            StringBuilder rep = new StringBuilder();
            for (String part : m.group(1).split("o")) {
                if (part.isEmpty()) continue;
                String code = part.replace("/", "");
                rep.append("<sprite=\"SpriteSheet_ManaIcons\" name=\"x").append(code).append("\" color=\"#FFFFFF\">");
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep.toString()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** pack.json → dict.bin (без базы карт) */
    public static void fromPack(File pack, File out, int flags, int port) throws IOException {
        fromPack(pack, null, out, flags, port);
    }

    /** Префикс названия перебалансированной карты Алхимии. */
    static final String ARENA_A = "<sprite=\"SpriteSheet_MiscIcons\" name=\"arena_a\">";

    /** Снимает &lt;nobr&gt;, &lt;i&gt;, &lt;b&gt; — разметку варианта Formatted = 1. */
    static String stripFmt(String s) {
        return s.replace("<nobr>", "").replace("</nobr>", "")
                .replace("<i>", "").replace("</i>", "")
                .replace("<b>", "").replace("</b>", "");
    }

    /**
     * Что нужно взять из базы карт для раскрытия. Читается до разбора пака, чтобы из пака
     * (100+ тыс. пар) держать в памяти только нужные значения, а не весь словарь.
     */
    static final class CardDbPlan {
        /** abilityId → английские тексты способности с CARDNAME */
        final Map<Integer, List<String>> abilities = new HashMap<>();
        /** {название карты, id способностей} — только карты, у которых есть способность с CARDNAME */
        final List<Object[]> cards = new ArrayList<>();
        /** строки Formatted = 1, отличающиеся от простого варианта разметкой или префиксом Алхимии */
        final List<String> formatted = new ArrayList<>();
        /** все ключи пака, значения которых понадобятся */
        final HashSet<String> needed = new HashSet<>();

        boolean isEmpty() {
            return cards.isEmpty() && formatted.isEmpty();
        }
    }

    static CardDbPlan readPlan(File cardDb) {
        CardDbPlan plan = new CardDbPlan();
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(cardDb.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            try (Cursor c = db.rawQuery(
                    "select a.Id, l.Loc from Abilities a join Localizations_enUS l on l.LocId = a.TextId "
                            + "where l.Formatted in (0, 1)", null)) {
                while (c.moveToNext()) {
                    String loc = c.getString(1);
                    if (loc == null || !loc.contains("CARDNAME")) continue;
                    int aid = c.getInt(0);
                    List<String> list = plan.abilities.get(aid);
                    if (list == null) {
                        list = new ArrayList<>(2);
                        plan.abilities.put(aid, list);
                    }
                    if (!list.contains(loc)) list.add(loc);
                    plan.needed.add(loc);
                }
            } catch (Exception ignored) {
            }
            if (!plan.abilities.isEmpty()) {
                try (Cursor c = db.rawQuery(
                        "select l.Loc, cd.AbilityIds from Cards cd join Localizations_enUS l on l.LocId = cd.TitleId "
                                + "where cd.AbilityIds is not null and cd.AbilityIds <> ''", null)) {
                    while (c.moveToNext()) {
                        String title = c.getString(0);
                        if (title == null || title.isEmpty()) continue;
                        List<Integer> ids = new ArrayList<>();
                        for (int aid : Cards.parseAbilityIds(c.getString(1))) {
                            if (plan.abilities.containsKey(aid)) ids.add(aid);
                        }
                        if (ids.isEmpty()) continue;
                        plan.cards.add(new Object[]{title, ids});
                        plan.needed.add(title);
                    }
                } catch (Exception ignored) {
                }
            }
            try (Cursor c = db.rawQuery("select distinct Loc from Localizations_enUS where Formatted = 1", null)) {
                while (c.moveToNext()) {
                    String loc = c.getString(0);
                    if (loc == null || loc.isEmpty()) continue;
                    String plain = stripFmt(loc);
                    if (plain.equals(loc) && !plain.startsWith(ARENA_A)) continue;
                    plan.formatted.add(loc);
                    plan.needed.add(loc);
                    plan.needed.add(plain);
                    if (plain.startsWith(ARENA_A)) plan.needed.add(plain.substring(ARENA_A.length()).trim());
                }
            } catch (Exception ignored) {
            }
        } catch (Exception ignored) {
            // базы нет или она повреждена — словарь соберётся без раскрытия по базе
        } finally {
            if (db != null) db.close();
        }
        return plan;
    }

    /**
     * Дополнительные пары, которые игра реально выводит на экран:
     * 1) {oX} → &lt;sprite="SpriteSheet_ManaIcons" name="xX" color="#FFFFFF"&gt;;
     * 2) CARDNAME → настоящее название каждой карты с этой способностью;
     * 3) варианты Formatted = 1 (&lt;nobr&gt;/&lt;i&gt;/&lt;b&gt;, префикс Алхимии) для уже переведённых строк.
     * Пары с ключом, который уже есть в паке, и повторы не добавляются.
     *
     * @param mana   пары пака с {o…} в ключе (в порядке файла)
     * @param vals   значения нужных ключей пака (plan.needed)
     * @param packH  FNV-хэши всех ключей пака
     */
    static List<String[]> expand(List<String[]> mana, CardDbPlan plan, Map<String, String> vals, HashSet<Long> packH) {
        List<String[]> out = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        for (String[] p : mana) addExtra(out, seen, packH, manaToSprite(p[0]), manaToSprite(p[1]));
        if (plan == null) return out;

        for (Object[] card : plan.cards) {
            String titleEn = (String) card[0];
            String titleRu = vals.get(titleEn);
            if (titleRu == null || titleRu.isEmpty()) titleRu = titleEn;
            @SuppressWarnings("unchecked")
            List<Integer> ids = (List<Integer>) card[1];
            for (int aid : ids) {
                for (String tEn : plan.abilities.get(aid)) {
                    String tRu = vals.get(tEn);
                    if (tRu == null || tRu.isEmpty()) continue;
                    addExtra(out, seen, packH,
                            manaToSprite(tEn.replace("CARDNAME", titleEn)),
                            manaToSprite(tRu.replace("CARDNAME", titleRu)));
                }
            }
        }

        for (String loc : plan.formatted) {
            if (vals.containsKey(loc)) continue;     // этот вариант уже переведён в паке
            String plain = stripFmt(loc);
            String ru = vals.get(plain);
            if (ru != null && !ru.isEmpty()) {
                addExtra(out, seen, packH, loc, ru);
            } else if (plain.startsWith(ARENA_A)) {
                String baseRu = vals.get(plain.substring(ARENA_A.length()).trim());
                if (baseRu != null && !baseRu.isEmpty()) addExtra(out, seen, packH, loc, ARENA_A + baseRu);
            }
        }
        return out;
    }

    private static void addExtra(List<String[]> out, HashSet<String> seen, HashSet<Long> packH, String k, String v) {
        if (k.isEmpty() || v.isEmpty()) return;
        if (packH.contains(fnv(k, k.length())) || !seen.add(k)) return;
        out.add(new String[]{k, v});
    }

    /**
     * pack.json → dict.bin с автоматическим раскрытием (см. {@link #expand}).
     * Раскрытие по базе карт — если файл базы доступен.
     */
    public static void fromPack(File pack, File cardDb, File out, int flags, int port) throws IOException {
        final boolean hasDb = cardDb != null && cardDb.isFile() && cardDb.length() > 1024;
        final CardDbPlan plan = hasDb ? readPlan(cardDb) : null;
        final List<String[]> mana = new ArrayList<>();
        final Map<String, String> vals = new HashMap<>();
        final HashSet<Long> packH = new HashSet<>();
        final List<String[]> extra = new ArrayList<>();

        try (android.util.JsonReader r = new android.util.JsonReader(
                new InputStreamReader(new FileInputStream(pack), StandardCharsets.UTF_8))) {
            r.beginObject();
            final boolean[] expanded = {false};
            final int[] extraIdx = {0};
            write(() -> {
                while (r.hasNext()) {
                    String k = r.nextName();
                    if (r.peek() != android.util.JsonToken.STRING) {
                        r.skipValue();
                        continue;
                    }
                    String v = r.nextString();
                    if (!k.startsWith("r:") && !k.isEmpty() && !v.isEmpty()) {
                        packH.add(fnv(k, k.length()));
                        if (k.indexOf("{o") >= 0) mana.add(new String[]{k, v});
                        if (plan != null && plan.needed.contains(k)) vals.put(k, v);
                    }
                    return new String[]{k, v};
                }
                if (!expanded[0]) {
                    expanded[0] = true;
                    extra.addAll(expand(mana, plan, vals, packH));
                }
                return extraIdx[0] < extra.size() ? extra.get(extraIdx[0]++) : null;
            }, out, flags, port);
        }
    }

    public static void write(Pairs pairs, File out, int flags, int port) throws IOException {
        LongList exH = new LongList(), nmH = new LongList();
        IntList exV = new IntList(), nmV = new IntList(), rx = new IntList();
        HashSet<Long> seen = new HashSet<>();
        Pool pool;
        long poolSize;
        try (RandomAccessFile raf = new RandomAccessFile(out, "rw")) {
            raf.setLength(0);
            try (OutputStream os = new BufferedOutputStream(new FileOutputStream(raf.getFD()), 1 << 16)) {
                os.write(new byte[64]);              // заголовок — в конце
                pool = new Pool(os);
                int count = 0;
                String[] p;
                char[] buf = new char[256];
                while ((p = pairs.next()) != null) {
                    String k = p[0], v = p[1];
                    if (k == null || v == null || k.isEmpty() || v.isEmpty()) continue;
                    count++;
                    if (k.startsWith("r:")) {
                        rx.add(pool.put(k.substring(2)));
                        rx.add(pool.put(v));
                        continue;
                    }
                    int vo = pool.put(v);
                    exH.add(fnv(k, k.length()));
                    exV.add(vo);
                    if (buf.length < k.length()) buf = new char[k.length() * 2];
                    int m = normalize(k, buf);
                    if (m > 0) {
                        long h = fnv(new String(buf, 0, m), m);
                        if (seen.add(h)) {
                            nmH.add(h);
                            nmV.add(vo);
                        }
                    }
                }
                pool.pad(8);
                poolSize = pool.size;
                int ecap = cap(exH.n), ncap = cap(nmH.n);
                writeTable(os, exH, exV, ecap);
                writeTable(os, nmH, nmV, ncap);
                for (int i = 0; i < rx.n; i++) u32(os, rx.a[i]);
                os.flush();

                long exactOff = 64 + poolSize;
                long normOff = exactOff + (long) ecap * 16;
                long rxOff = normOff + (long) ncap * 16;
                byte[] hdr = new byte[64];
                int[] f = {MAGIC, VERSION, flags, port, ecap, (int) exactOff, ncap, (int) normOff,
                        rx.n / 2, (int) rxOff, 64, (int) poolSize, count, 0, 0, 0};
                for (int i = 0; i < 16; i++) le32(hdr, i * 4, f[i]);
                raf.seek(0);
                raf.write(hdr);
            }
        }
    }

    /* ---- та же нормализация и хэш, что в native/src/core.cpp ---- */

    static long fnv(CharSequence s, int n) {
        long h = 0xCBF29CE484222325L;
        for (int i = 0; i < n; i++) {
            h ^= s.charAt(i);
            h *= 0x100000001B3L;
        }
        return h;
    }

    private static boolean ws(char c) {
        return c == 0x20 || (c >= 0x09 && c <= 0x0D) || c == 0xA0 || c == 0x1680
                || (c >= 0x2000 && c <= 0x200A) || c == 0x2028 || c == 0x2029 || c == 0x202F
                || c == 0x205F || c == 0x3000 || c == 0xFEFF;
    }

    private static char lower(char c) {
        if (c >= 0x41 && c <= 0x5A) return (char) (c + 32);
        if (c >= 0xC0 && c <= 0xDE && c != 0xD7) return (char) (c + 32);
        return c;
    }

    static int normalize(String s, char[] out) {
        int n = s.length(), o = 0;
        boolean pend = false;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c == '<') {
                int m = 0;
                for (int j = i + 1; j < n && j <= i + 121; j++) {
                    char d = s.charAt(j);
                    if (d == '>') {
                        if (j > i + 1) m = j;
                        break;
                    }
                    if (d == '<') break;
                }
                if (m != 0) {
                    i = m;
                    continue;
                }
            }
            if (ws(c)) {
                pend = o > 0;
                continue;
            }
            if (pend) {
                out[o++] = ' ';
                pend = false;
            }
            out[o++] = lower(c);
        }
        return o;
    }

    private static int cap(int n) {
        int c = 16;
        while (c < n * 2) c <<= 1;
        return c;
    }

    private static void writeTable(OutputStream os, LongList h, IntList v, int cap) throws IOException {
        long[] hs = new long[cap];
        int[] vs = new int[cap];
        java.util.Arrays.fill(vs, EMPTY);
        for (int i = 0; i < h.n; i++) {
            int j = (int) (h.a[i] & (cap - 1));
            while (vs[j] != EMPTY) j = (j + 1) & (cap - 1);
            hs[j] = h.a[i];
            vs[j] = v.a[i];
        }
        byte[] b = new byte[16];
        for (int i = 0; i < cap; i++) {
            le32(b, 0, (int) hs[i]);
            le32(b, 4, (int) (hs[i] >>> 32));
            le32(b, 8, vs[i]);
            le32(b, 12, 0);
            os.write(b);
        }
    }

    private static void le32(byte[] b, int o, int v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >>> 8);
        b[o + 2] = (byte) (v >>> 16);
        b[o + 3] = (byte) (v >>> 24);
    }

    private static void u32(OutputStream os, int v) throws IOException {
        os.write(v);
        os.write(v >>> 8);
        os.write(v >>> 16);
        os.write(v >>> 24);
    }

    /** Пул строк: u32 длина + UTF-16LE, выравнивание по 4. */
    private static final class Pool {
        final OutputStream os;
        long size;
        byte[] buf = new byte[4096];

        Pool(OutputStream os) {
            this.os = os;
        }

        int put(String s) throws IOException {
            if (size > Integer.MAX_VALUE - (1 << 20)) throw new IOException("словарь слишком большой");
            int off = (int) size;
            int n = s.length();
            int len = 4 + n * 2;
            int padded = (len + 3) & ~3;
            if (buf.length < padded) buf = new byte[padded * 2];
            le32(buf, 0, n);
            for (int i = 0; i < n; i++) {
                char c = s.charAt(i);
                buf[4 + i * 2] = (byte) c;
                buf[5 + i * 2] = (byte) (c >>> 8);
            }
            for (int i = len; i < padded; i++) buf[i] = 0;
            os.write(buf, 0, padded);
            size += padded;
            return off;
        }

        void pad(int a) throws IOException {
            while (size % a != 0) {
                os.write(0);
                size++;
            }
        }
    }

    private static final class LongList {
        long[] a = new long[1024];
        int n;

        void add(long v) {
            if (n == a.length) a = java.util.Arrays.copyOf(a, n * 2);
            a[n++] = v;
        }
    }

    private static final class IntList {
        int[] a = new int[1024];
        int n;

        void add(int v) {
            if (n == a.length) a = java.util.Arrays.copyOf(a, n * 2);
            a[n++] = v;
        }
    }
}
