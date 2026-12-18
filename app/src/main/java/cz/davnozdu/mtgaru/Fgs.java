package cz.davnozdu.mtgaru;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * Foreground-служба: не даёт системе заморозить приложение в фоне.
 *
 * Нужна потому, что перевод идёт минутами, а Android усыпляет фоновый процесс
 * (cgroup freezer): HTTP-интерфейс перестаёт отвечать, задача умирает. Пока висит
 * уведомление службы, процесс живой и работа продолжается с выключенным экраном.
 *
 * Модуль ядра тут не помог бы: жизненным циклом процессов управляет userspace.
 */
public class Fgs extends Service {

    private static final String CHANNEL = "mtgaru";
    private static final int ID = 8737;

    /** Активность на экране (тогда службу можно гасить, если задачи нет). */
    public static volatile boolean visible = false;

    // A requested foreground service must be promoted before it can be stopped.
    // onPause can run before onStartCommand (e.g. launching another Activity).
    private static boolean starting;
    public static synchronized void start(Context c) {
        if (starting) return;
        starting = true;
        Intent i = new Intent(c, Fgs.class);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) c.startForegroundService(i);
            else c.startService(i);
        } catch (Exception ignored) {
            starting = false;
            // фоновая служба запрещена — работаем как раньше, без неё
        }
    }

    /** Сервер интерфейса: по нему узнаём, идёт ли фоновая работа (перевод, сборка, экспорт). */
    public static volatile RuServer server = null;

    /** Гасим только если пользователь не смотрит на приложение и никакой работы нет. */
    public static synchronized void stopIfIdle(Context c) {
        RuServer s = server;
        if (starting || visible || (s != null && s.isBusy()) || GameOpts.showOriginal(c)) return;
        try {
            c.stopService(new Intent(c, Fgs.class));
        } catch (Exception ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "MTGA RU",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }

        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                        ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                        : PendingIntent.FLAG_UPDATE_CURRENT);

        b.setContentTitle("MTGA RU")
                .setContentText(GameOpts.showOriginal(this)
                        ? "В игре показан оригинал — плитка «MTGA: оригинал» вернёт русский"
                        : "Перевод и интерфейс работают в фоне")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .setContentIntent(pi);

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(ID, b.build(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(ID, b.build());
            }
        } catch (RuntimeException e) {
            android.util.Log.w("MTGARU", "Не удалось запустить foreground-службу", e);
            synchronized (Fgs.class) { starting = false; }
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        synchronized (Fgs.class) { starting = false; }

        // intent == null: система сама перезапустила службу после убийства процесса.
        // Поднимаем сервер — он продолжит прерванный перевод.
        RuServer s = RuServer.obtain(this);

        // пока идёт работа — просим систему перезапустить нас, если процесс убьют
        if (s.isBusy()) return START_STICKY;
        // пока в игре показан оригинал, агенту нужен живой сервер лаунчера
        if (GameOpts.showOriginal(this)) return START_NOT_STICKY;
        // перезапуск после убийства, а продолжать нечего и экран закрыт — уходим
        if (!visible) stopSelf(startId);
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
