package cz.davnozdu.mtgaru;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Настройки поведения перевода в игре. Попадают в run.js (агент читает их при подключении),
 * поэтому действуют со следующего запуска игры. Всё по умолчанию выключено.
 */
public final class GameOpts {
    private GameOpts() {
    }

    private static SharedPreferences p(Context c) {
        return c.getApplicationContext().getSharedPreferences("launcher", Context.MODE_PRIVATE);
    }

    /** Листать текст, который не влез даже уменьшенным шрифтом. */
    public static boolean marquee(Context c) {
        return p(c).getBoolean("game_marquee", false);
    }

    /** Плитка в шторке «MTGA: оригинал» переключает игру между русским и английским. */
    public static boolean original(Context c) {
        return p(c).getBoolean("game_original", false);
    }

    /** Сейчас в игре показывается оригинал (переключатель включён). */
    public static boolean showOriginal(Context c) {
        return original(c) && p(c).getBoolean("show_original", false);
    }

    public static void set(Context c, boolean marquee, boolean original) {
        SharedPreferences.Editor e = p(c).edit()
                .putBoolean("game_marquee", marquee)
                .putBoolean("game_original", original);
        if (!original) e.putBoolean("show_original", false);
        e.commit();
    }

    public static void setShowOriginal(Context c, boolean on) {
        p(c).edit().putBoolean("show_original", on).commit();
    }

    /** Флаги для dict.bin (нативный агент): умещение и шрифт-фикс включены всегда, как в агенте на JS. */
    public static int flags(Context c) {
        return DictBin.FLAG_FIT | DictBin.FLAG_FONT_FIX
                | (marquee(c) ? DictBin.FLAG_MARQUEE : 0) | (original(c) ? DictBin.FLAG_ORIGINAL : 0);
    }

    /** Строка для run.js: агент читает её как объект __RU_OPTS__. */
    public static String js(Context c) {
        return "{\"marquee\":" + marquee(c) + ",\"original\":" + original(c) + ",\"port\":8737}";
    }
}
