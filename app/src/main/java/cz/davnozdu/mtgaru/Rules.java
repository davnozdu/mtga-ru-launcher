package cz.davnozdu.mtgaru;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Валидатор перевода. Ни одна пара не попадает в пак, пока не пройдёт проверки:
 * разметка и плейсхолдеры на месте, символы маны не переведены, текст правил влезает
 * в рамку карты MTG Arena, значения не пустые и не остались английскими.
 */
public final class Rules {

    /** Ширина строки текста карты при обычном шрифте и число строк в рамке. */
    public static final int CARD_WIDTH = 38;
    public static final int CARD_LINES = 3;
    public static final String CARD_WIDTH_NOTE = "3 строки по 38 символов";
    /** Ключ пака с этим префиксом — регулярное выражение (r:"…" из XUnity), значение — замена с $1. */
    public static final String REGEX_PREFIX = "r:";
    private static final java.util.regex.Pattern TAG = java.util.regex.Pattern.compile("<[^<>]{1,120}>");
    private static final java.util.regex.Pattern MANA_PLACEHOLDER = java.util.regex.Pattern.compile("\\{[^}]{1,8}\\}");

    /** Видимый на карте текст без rich-text тегов (символы маны считаем за 2 символа). */
    public static String visible(String s) {
        if (s == null || s.isEmpty()) return "";
        String noTags = TAG.matcher(s).replaceAll("");
        String compactMana = MANA_PLACEHOLDER.matcher(noTags).replaceAll("OO");
        return compactMana.replaceAll("\\s+", " ").trim();
    }

    public static final class Verdict {
        public boolean ok;
        public String reason = "";

        public String toString() {
            return ok ? "ok" : reason;
        }
    }

    private Rules() {
    }

    /* ------------------------------------------------------------ бюджет и рамка */

    public static int budget(String id, String en) {
        if (en == null) return 40;
        int visLen = visible(en).length();
        // русские названия карт обычно в 1.5–2 раза длиннее английских («Raging Redcap» →
        // «Неистовый красношапочник»); заголовок в игре ужимает режим умещения
        if (id.startsWith("name:")) return Math.max(20, Math.min(50, (int) Math.round(visLen * 1.8) + 4));
        if (id.startsWith("text:")) {
            int byOriginal = (int) Math.round(visLen * 1.15) + 4;
            int frame = CARD_LINES * CARD_WIDTH;
            return visLen <= frame ? Math.min(byOriginal, frame) : byOriginal;
        }
        return Math.max(8, visLen + 8);
    }

    /** Сколько строк займёт видимый текст при переносе по словам в рамке шириной width. */
    public static int lines(String s, int width) {
        String vis = visible(s);
        if (vis.isEmpty()) return 0;
        int count = 1, cur = 0;
        String[] words = vis.split(" ");
        for (int i = 0; i < words.length; i++) {
            int w = words[i].length();
            if (cur == 0) {
                cur = w;
                while (cur > width) {
                    count++;
                    cur -= width;
                }
            } else if (cur + 1 + w <= width) {
                cur += 1 + w;
            } else {
                count++;
                cur = w;
                while (cur > width) {
                    count++;
                    cur -= width;
                }
            }
        }
        return count;
    }

    /**
     * Запас сверх идеального бюджета: такой текст в игре ужмёт автоподгонка шрифта
     * (агент включает её у поля, если русский текст длиннее английского; шрифт — до 70%,
     * то есть в рамку входит примерно вдвое больше текста).
     */
    public static final double FIT_SLACK = 1.3;
    public static final int FIT_EXTRA_LINES = 2;

    /** Идеал: влезает в рамку при обычном шрифте. Его и просим у модели. */
    public static boolean fitsIdeal(String id, String en, String ru) {
        if (!id.startsWith("text:")) return true;
        int ruVisLen = visible(ru).length();
        if (ruVisLen > budget(id, en) + 2) return false;
        int allowed = Math.max(CARD_LINES, lines(en, CARD_WIDTH));
        return lines(ru, CARD_WIDTH) <= allowed + 1;
    }

    /** Допустимо: влезет в рамку с уменьшенным шрифтом. Длиннее — отклоняем. */
    public static boolean fitsFrame(String id, String en, String ru) {
        if (!id.startsWith("text:")) return true;
        // в рамку 3×38 при обычном шрифте помещается — длина относительно оригинала уже не важна
        if (lines(ru, CARD_WIDTH) <= CARD_LINES) return true;
        int ruVisLen = visible(ru).length();
        if (ruVisLen > Math.round(budget(id, en) * FIT_SLACK) + 2) return false;
        int allowed = Math.max(CARD_LINES, lines(en, CARD_WIDTH));
        return lines(ru, CARD_WIDTH) <= allowed + FIT_EXTRA_LINES;
    }

    /* ------------------------------------------------------------ что не переводим */

    /** Юридические тексты и прочая машинная вода: не переводим и не показываем как «непереведённое». */
    private static final String[] JUNK = {
            "terms of service", "terms and conditions", "privacy policy", "privacy notice",
            "end user license", "eula", "code of conduct", "terms of use", "cookie policy",
            "by clicking", "by using the service", "you agree", "governing law", "arbitration",
            "class action", "waive any right", "collect information about you", "personal data",
            "all rights reserved", "subject to change", "without notice",
            // лицензии, права, разработчики и техмусор
            "copyright", "trademark", "\u00a9", "\u00ae", "\u2122", "licensed", "license", "licence",
            "wizards of the coast", "hasbro", "third-party", "third party", "open source", "opensource",
            "unity technologies", "unreal engine", "patent", "eula", "credits", "special thanks",
            "build version", "server version", "compliance", "gdpr", "coppa", "california residents"
    };

    /** Ключи, которые тоже не переводим: экраны лицензий, авторов, версий. */
    private static final String[] JUNK_IDS = {
            "/legal", "legal/", "eula", "privacy", "/credits", "credits/", "/license", "tos/",
            "/about", "about/", "/copyright", "acknowledg", "opensource", "/patent",
            // покупки на ПК (Xsolla) и iOS (Apple) — на Android эти строки не показываются
            "ui:xsolla/", "ui:apple/",
            // список стран в настройках аккаунта и технические ключи
            "mainnav/countries/", "ui:fakething", "ui:font_"
    };

    public static boolean skip(String id, String en) {
        if (skip(en)) return true;
        if (id == null) return false;
        String low = id.toLowerCase(Locale.US);
        for (int i = 0; i < JUNK_IDS.length; i++) {
            if (low.contains(JUNK_IDS[i])) return true;
        }
        return false;
    }

    /** Плейсхолдеры {x}, ссылки на другие ключи $/Path$ и rich-text теги — в них нечего переводить. */
    private static final java.util.regex.Pattern NON_WORDS =
            java.util.regex.Pattern.compile("<[^>]{1,80}>|\\{[^}]{0,40}\\}|\\$/[^$]{1,200}\\$");
    /** Названия языков в меню выбора языка пишутся на самом языке — не переводим. */
    private static final java.util.Set<String> LANGUAGE_NAMES = new java.util.HashSet<String>(java.util.Arrays.asList(
            "english", "deutsch", "français", "francais", "español", "espanol", "italiano",
            "português", "português brasileiro", "portugues brasileiro", "日本語", "한국어", "русский"));

    public static boolean skip(String en) {
        if (en == null) return true;
        String t = en.trim();
        if (t.length() < 2) return true;
        if (LANGUAGE_NAMES.contains(t.toLowerCase(Locale.ROOT))) return true;
        // смайлики, «{x}/{y}», «$/MainNav/...$», «<Event Name>», «t:cat c<=WGB» — нет слов для перевода
        String words = NON_WORDS.matcher(t).replaceAll(" ");
        int letters = 0;
        for (int i = 0; i < words.length(); i++) if (Character.isLetter(words.charAt(i))) letters++;
        if (letters < 2) return true;
        if (t.matches("[a-z]{1,3}:\\S.*") && t.indexOf(' ') < 0 || t.matches("(?i)t:\\w+.*[<>=].*")) return true;
        if (t.length() > 600) return true;                 // простыни — не наш случай
        if (t.indexOf("http://") >= 0 || t.indexOf("https://") >= 0) return true;
        String low = t.toLowerCase(Locale.US);
        for (int i = 0; i < JUNK.length; i++) {
            if (low.contains(JUNK[i])) return true;
        }
        return false;
    }

    /* ------------------------------------------------------------ проверка пары */

    public static Verdict check(String id, String en, String ru) {
        Verdict v = new Verdict();
        v.ok = false;

        if (en == null || en.trim().isEmpty()) {
            v.reason = "пустой оригинал";
            return v;
        }
        if (ru == null || ru.trim().isEmpty()) {
            v.reason = "пустой перевод";
            return v;
        }
        if (en.startsWith(REGEX_PREFIX)) return checkRegex(en, ru);
        // переводы строк разрешены: в текстах карт они есть в оригинале (несколько способностей,
        // режимы), а переводчики иногда переносят длинную фразу — на рамке это нормально.
        // Склейку однострочных ответов нейросети делает Translate.fitNewlines.
        if (ru.trim().equals(en.trim())) {
            v.reason = "перевод совпадает с оригиналом";
            return v;
        }
        if (hasMojibake(ru)) {
            v.reason = "битая кодировка в переводе";
            return v;
        }
        if (hasLetters(visible(en)) && !hasCyrillic(ru)) {
            v.reason = "в переводе нет кириллицы";
            return v;
        }

        if (count(en, '{') != count(ru, '{') || count(en, '}') != count(ru, '}')) {
            v.reason = "не совпало число {…}-плейсхолдеров";
            return v;
        }
        if (countWord(en, "CARDNAME") != countWord(ru, "CARDNAME")) {
            v.reason = "потерян плейсхолдер CARDNAME (имя карты)";
            return v;
        }
        // <nobr> в оригинале только не даёт разорвать дефисное слово; в русском его может не быть
        String enT = noNobr(en), ruT = noNobr(ru);
        if (count(enT, '<') != count(ruT, '<') || count(enT, '>') != count(ruT, '>')) {
            v.reason = "не совпало число rich-text тегов";
            return v;
        }
        if (count(en, '~') != count(ru, '~')) {
            v.reason = "потерян или добавлен символ ~";
            return v;
        }
        String mana = manaSymbols(en);
        if (!mana.equals(manaSymbols(ru))) {
            v.reason = "изменены символы маны: было " + mana + ", стало " + manaSymbols(ru);
            return v;
        }
        if (id.startsWith("name:")) {
            if (visible(ru).length() > budget(id, en) + 4) {
                v.reason = "название карты длиннее " + budget(id, en) + " символов";
                return v;
            }
        }
        if (!fitsFrame(id, en, ru)) {
            v.reason = "текст правил не влезает в рамку карты (" + CARD_WIDTH_NOTE
                    + ", у перевода " + lines(ru, CARD_WIDTH) + " строк и " + visible(ru).length() + " симв.)";
            return v;
        }
        v.ok = true;
        return v;
    }

    /** Число переводов строк (CRLF, LF и одиночный CR считаются за один). */
    public static int newlines(String s) {
        if (s == null) return 0;
        return count(s.replace("\r\n", "\n").replace('\r', '\n'), '\n');
    }

    /** Регулярка XUnity: шаблон должен компилироваться, замена — быть русской и не ссылаться на лишние группы. */
    private static Verdict checkRegex(String key, String ru) {
        Verdict v = new Verdict();
        String pat = key.substring(REGEX_PREFIX.length());
        int groups;
        try {
            groups = java.util.regex.Pattern.compile(pat).matcher("").groupCount();
        } catch (Exception e) {
            v.reason = "регулярное выражение не компилируется";
            return v;
        }
        if (!hasCyrillic(ru)) {
            v.reason = "в переводе нет кириллицы";
            return v;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\$(\\d)").matcher(ru);
        while (m.find()) {
            if (Integer.parseInt(m.group(1)) > groups) {
                v.reason = "в замене ссылка на несуществующую группу $" + m.group(1);
                return v;
            }
        }
        v.ok = true;
        return v;
    }

    /* ------------------------------------------------------------ проверка пака */

    public static final class Report {
        public int total;
        public int ok;
        public final Map<String, Integer> reasons = new LinkedHashMap<>();
        public final List<String> samples = new ArrayList<>();

        public String text() {
            StringBuilder b = new StringBuilder();
            b.append("проверено пар: ").append(total).append(", прошло: ").append(ok)
                    .append(", отклонено: ").append(total - ok);
            for (Map.Entry<String, Integer> e : reasons.entrySet()) {
                b.append("\n  • ").append(e.getKey()).append(" — ").append(e.getValue());
            }
            for (int i = 0; i < samples.size(); i++) {
                b.append("\n  пример: ").append(samples.get(i));
            }
            return b.toString();
        }
    }

    /** Оставляет только прошедшие проверку пары, остальное считает по причинам. */
    public static Map<String, String> filter(Map<String, String> pairs, Report report) {
        Map<String, String> out = new LinkedHashMap<>();
        report.total = pairs.size();
        int n = 0;
        for (Map.Entry<String, String> e : pairs.entrySet()) {
            Verdict v = check("ui:" + n++, e.getKey(), e.getValue());
            if (v.ok) {
                out.put(e.getKey(), e.getValue());
                report.ok++;
            } else {
                Integer was = report.reasons.get(v.reason);
                report.reasons.put(v.reason, was == null ? 1 : was + 1);
                if (report.samples.size() < 3) {
                    report.samples.add(cut(e.getKey()) + " → " + cut(e.getValue()) + "  (" + v.reason + ")");
                }
            }
        }
        return out;
    }

    /* ------------------------------------------------------------ мелочи */

    private static String cut(String s) {
        String t = s.replace('\n', ' ');
        return t.length() > 48 ? t.substring(0, 48) + "…" : t;
    }

    private static boolean hasLetters(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetter(s.charAt(i))) return true;
        }
        return false;
    }

    /** Признаки двойной перекодировки UTF-8 -> Latin-1 (ÐÑÐ»Ð¸) или битых символов \uFFFD. */
    private static boolean hasMojibake(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\uFFFD') return true;
            if ((c == '\u00D0' || c == '\u00D1') && i + 1 < s.length()) {
                char next = s.charAt(i + 1);
                if (next >= '\u0080' && next <= '\u00BF') return true;
            }
        }
        return false;
    }

    public static boolean hasCyrillic(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'А' && c <= 'я') return true;
            if (c == 'Ё' || c == 'ё') return true;
        }
        return false;
    }

    private static String noNobr(String s) {
        return s.indexOf("nobr>") < 0 ? s : s.replace("<nobr>", "").replace("</nobr>", "");
    }

    private static int countWord(String s, String word) {
        if (s == null || s.isEmpty()) return 0;
        int n = 0, i = 0;
        while ((i = s.indexOf(word, i)) >= 0) {
            n++;
            i += word.length();
        }
        return n;
    }

    private static int count(String s, char c) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == c) n++;
        return n;
    }

    /** Мультимножество символов маны/стоимостей (отсортировано, чтобы перестановка частей фразы не ломала проверку). */
    private static String manaSymbols(String s) {
        List<String> syms = new ArrayList<>();
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) != '{') continue;
            int end = s.indexOf('}', i);
            if (end < 0) break;
            String token = s.substring(i, end + 1);
            String inner = token.substring(1, token.length() - 1).toUpperCase(Locale.US);
            if (inner.matches("[WUBRGXCPTQESA0-9]+(/[WUBRGCPTQESA0-9]+){0,2}")) {
                syms.add(token.toUpperCase(Locale.US));
            }
            i = end;
        }
        java.util.Collections.sort(syms);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < syms.size(); i++) b.append(syms.get(i));
        return b.toString();
    }
}
