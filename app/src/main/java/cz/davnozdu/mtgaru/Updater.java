package cz.davnozdu.mtgaru;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;

/**
 * Автообновление из GitHub Releases.
 *
 * CI кладёт в каждый релиз mtga-ru-launcher.apk и version.json {versionCode, versionName, sha256}.
 * Лаунчер периодически читает version.json последнего релиза; если версия новее — скачивает APK,
 * сверяет sha256, имя пакета и подпись (тот же постоянный ключ, что у установленной версии)
 * и ставит:
 *   1) через модуль KernelSU (root, pm install) — полностью молча;
 *   2) если модуль старый или не справился — через PackageInstaller: начиная с Android 12
 *      без подтверждения, когда лаунчер сам себя ставил ранее; иначе система покажет диалог.
 */
public final class Updater {

    public static final String REPO = "davnozdu/mtga-ru-launcher";
    private static final String BASE = "https://github.com/" + REPO + "/releases/latest/download/";
    private static final String APK_ASSET = "mtga-ru-launcher.apk";
    private static final long PERIOD_MS = 6L * 60 * 60 * 1000;    // проверка раз в 6 часов
    private static final long MODULE_WAIT_MS = 120000L;            // сколько ждать установки модулем
    static final String ACTION_RESULT = "cz.davnozdu.mtgaru.UPDATE_RESULT";

    private static volatile String notice = null;
    /** Окно подтверждения установки, которое не удалось показать из фона. */
    static volatile Intent pendingConfirm = null;
    private static volatile boolean busy = false;
    private static volatile boolean loopStarted = false;

    private Updater() {
    }

    public static String notice() {
        return notice;
    }

    static void setNotice(String s) {
        notice = s;
        android.util.Log.i("MTGARU", "update: " + s);
    }

    public static long currentCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    public static String currentName(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    /** Фоновая периодическая проверка (одна на процесс). Не мешает идущему переводу. */
    public static synchronized void startLoop(final Context context) {
        if (loopStarted) return;
        loopStarted = true;
        final Context ctx = context.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                sleep(15000);                  // даём приложению подняться
                while (true) {
                    // установка убивает процесс — ждём, пока закончится перевод/сборка.
                    // Сервер берём текущий: его могли пересоздать (старый не держим в памяти).
                    while (busyNow()) sleep(60000);
                    checkAndInstall(ctx, false);
                    sleep(PERIOD_MS);
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static boolean busyNow() {
        RuServer s = Fgs.server;
        return s != null && s.isBusy();
    }

    /** Ручная проверка по кнопке. */
    public static void checkNow(final Context context) {
        final Context ctx = context.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                checkAndInstall(ctx, true);
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static void checkAndInstall(Context ctx, boolean manual) {
        synchronized (Updater.class) {
            if (busy) return;
            busy = true;
        }
        File apk = null;
        try {
            cleanup(ctx);
            if (manual) setNotice("проверяю обновления…");
            JSONObject v = new JSONObject(new String(get(BASE + "version.json", 64 * 1024), "UTF-8"));
            long remote = v.optLong("versionCode", 0);
            String remoteName = v.optString("versionName", String.valueOf(remote));
            String sha = v.optString("sha256", "").toLowerCase(Locale.US);
            long local = currentCode(ctx);
            if (remote <= local) {
                if (manual) setNotice("установлена последняя версия (" + currentName(ctx) + ")");
                return;
            }
            if (sha.length() != 64) throw new IOException("в version.json нет sha256");

            setNotice("скачиваю версию " + remoteName + "…");
            File dir = updateDir(ctx);
            File part = new File(dir, "update.apk.part");
            download(BASE + APK_ASSET, part);
            if (!sha.equals(sha256(part))) {
                part.delete();
                throw new IOException("контрольная сумма APK не совпала — файл повреждён или подменён");
            }
            apk = new File(dir, "update.apk");
            apk.delete();
            if (!part.renameTo(apk)) throw new IOException("не удалось сохранить APK");

            verify(ctx, apk, remote);

            // пока качали, мог начаться перевод: установка перезапустит процесс — откладываем
            if (busyNow()) {
                setNotice("версия " + remoteName + " скачана — поставлю после окончания перевода");
                while (busyNow()) sleep(30000);
            }

            if (moduleCanInstall(ctx)) {
                setNotice("ставлю версию " + remoteName + " через модуль…");
                if (installViaModule(ctx, apk)) return;    // процесс будет перезапущен системой
                setNotice("модуль не поставил обновление — пробую системным установщиком");
            }
            setNotice("ставлю версию " + remoteName + "…");
            installViaPackageInstaller(ctx, apk);
        } catch (Exception e) {
            setNotice("обновление не удалось: " + e.getMessage());
            if (apk != null) apk.delete();
        } finally {
            busy = false;
        }
    }

    /* ----------------------------------------------------------- проверки */

    /** Пакет тот же, версия новее, подпись совпадает с установленной (постоянный ключ). */
    private static void verify(Context ctx, File apk, long remote) throws IOException {
        PackageManager pm = ctx.getPackageManager();
        PackageInfo arch;
        if (Build.VERSION.SDK_INT >= 28) {
            arch = pm.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
        } else {
            arch = pm.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNATURES);
        }
        if (arch == null) throw new IOException("скачанный файл — не APK");
        if (!ctx.getPackageName().equals(arch.packageName)) {
            throw new IOException("в APK чужой пакет: " + arch.packageName);
        }
        long code = Build.VERSION.SDK_INT >= 28 ? arch.getLongVersionCode() : arch.versionCode;
        if (code != remote || code <= currentCode(ctx)) {
            throw new IOException("версия в APK (" + code + ") не совпадает с объявленной (" + remote + ")");
        }
        Signature[] theirs = signers(arch);
        if ((theirs == null || theirs.length == 0) && Build.VERSION.SDK_INT >= 28) {
            PackageInfo legacy = pm.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNATURES);
            theirs = legacy == null ? null : legacy.signatures;
        }
        Signature[] ours;
        try {
            PackageInfo self = Build.VERSION.SDK_INT >= 28
                    ? pm.getPackageInfo(ctx.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES)
                    : pm.getPackageInfo(ctx.getPackageName(), PackageManager.GET_SIGNATURES);
            ours = signers(self);
        } catch (PackageManager.NameNotFoundException e) {
            throw new IOException("не читается своя подпись");
        }
        if (theirs == null || ours == null || theirs.length == 0 || !sameSet(ours, theirs)) {
            throw new IOException("APK подписан другим ключом — установка отменена");
        }
    }

    @SuppressWarnings("deprecation")
    private static Signature[] signers(PackageInfo pi) {
        if (pi == null) return null;
        if (Build.VERSION.SDK_INT >= 28 && pi.signingInfo != null) {
            return pi.signingInfo.hasMultipleSigners()
                    ? pi.signingInfo.getApkContentsSigners()
                    : pi.signingInfo.getSigningCertificateHistory();
        }
        return pi.signatures;
    }

    private static boolean sameSet(Signature[] a, Signature[] b) {
        String[] x = new String[a.length];
        String[] y = new String[b.length];
        for (int i = 0; i < a.length; i++) x[i] = a[i].toCharsString();
        for (int i = 0; i < b.length; i++) y[i] = b[i].toCharsString();
        Arrays.sort(x);
        Arrays.sort(y);
        // история ключей может быть длиннее у одной из сторон: достаточно общего текущего ключа
        for (String s : y) if (Arrays.binarySearch(x, s) >= 0) return true;
        return false;
    }

    /* ----------------------------------------------------------- установка */

    /** Модуль новой версии пишет module-caps со словом update. */
    private static boolean moduleCanInstall(Context ctx) {
        File caps = new File(new Module(ctx).ext(), "module-caps");
        if (!caps.exists()) return false;
        try {
            return new String(readAll(caps), "UTF-8").contains("update");
        } catch (IOException e) {
            return false;
        }
    }

    /** Кладём запрос модулю; при успехе pm install перезапустит наш процесс и сюда мы не вернёмся. */
    private static boolean installViaModule(Context ctx, File apk) {
        File ext = new Module(ctx).ext();
        File req = new File(ext, "update-request");
        File status = new File(ext, "update-status");
        status.delete();
        try (FileOutputStream o = new FileOutputStream(req)) {
            o.write(apk.getName().getBytes("UTF-8"));
        } catch (IOException e) {
            return false;
        }
        // при успехе pm install убьёт процесс прямо в этом цикле; модуль пишет "fail: …" при ошибке
        long deadline = System.currentTimeMillis() + MODULE_WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            sleep(2000);
            if (status.exists()) {
                String s = "";
                try {
                    s = new String(readAll(status), "UTF-8").trim();
                } catch (IOException ignored) {
                }
                if (s.startsWith("fail")) {
                    setNotice("модуль: " + s);
                    break;
                }
                if (s.startsWith("ok")) sleep(30000);   // система вот-вот перезапустит процесс
            }
        }
        req.delete();
        return false;                        // всё ещё живы — значит, установка не прошла
    }

    private static void installViaPackageInstaller(Context ctx, File apk) throws IOException {
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(ctx.getPackageName());
        params.setSize(apk.length());
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        int id = pi.createSession(params);
        PackageInstaller.Session session = pi.openSession(id);
        try {
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("base.apk", 0, apk.length())) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                session.fsync(out);
            }
            Intent cb = new Intent(ctx, UpdateReceiver.class).setAction(ACTION_RESULT);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;   // установщик дописывает статус
            PendingIntent pend = PendingIntent.getBroadcast(ctx, id, cb, flags);
            session.commit(pend.getIntentSender());
        } catch (IOException | RuntimeException e) {
            session.abandon();
            throw e instanceof IOException ? (IOException) e : new IOException(e.getMessage());
        } finally {
            session.close();
        }
    }

    /** Остатки прошлых обновлений: недокачанный файл и уже установленный APK. */
    private static void cleanup(Context ctx) {
        File dir = updateDir(ctx);
        new File(dir, "update.apk.part").delete();
        File apk = new File(dir, "update.apk");
        if (apk.exists()) apk.delete();
        new File(new Module(ctx).ext(), "update-request").delete();
    }

    /** Внешний каталог: оттуда APK может забрать модуль (root). */
    private static File updateDir(Context ctx) {
        return new Module(ctx).ext();
    }

    /* ----------------------------------------------------------- сеть и файлы */

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setRequestProperty("User-Agent", "mtga-ru-launcher-updater");
        return c;
    }

    private static byte[] get(String url, int max) throws IOException {
        HttpURLConnection c = open(url);
        try {
            int code = c.getResponseCode();
            if (code == 404) throw new IOException("в последнем релизе нет version.json");
            if (code >= 400) throw new IOException("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    b.write(buf, 0, n);
                    if (b.size() > max) throw new IOException("ответ слишком большой");
                }
                return b.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }

    private static void download(String url, File to) throws IOException {
        HttpURLConnection c = open(url);
        try {
            int code = c.getResponseCode();
            if (code >= 400) throw new IOException("APK: HTTP " + code);
            try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(to)) {
                byte[] buf = new byte[65536];
                int n;
                long total = 0;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    total += n;
                    if (total > 300L * 1024 * 1024) throw new IOException("APK слишком большой");
                }
            }
        } catch (IOException e) {
            to.delete();
            throw e;
        } finally {
            c.disconnect();
        }
    }

    private static String sha256(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder b = new StringBuilder();
            for (byte x : md.digest()) b.append(String.format(Locale.US, "%02x", x & 0xff));
            return b.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("нет SHA-256");
        }
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toByteArray();
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
