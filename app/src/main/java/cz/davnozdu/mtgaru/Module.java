package cz.davnozdu.mtgaru;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * KernelSU-модуль: ставится один раз вручную, дальше приложению root не нужен.
 *
 * Модуль держит watcher, который спит на событиях (logcat + inotifyd) и
 * подключает перевод при запуске игры, а также копирует базы игры по запросу
 * приложения. Общение — через внешний каталог приложения.
 */
public class Module {

    public static final String ZIP = "mtga_ru_module.zip";

    private final Context ctx;

    public Module(Context context) {
        this.ctx = context.getApplicationContext();
    }

    public File ext() {
        File d = ctx.getExternalFilesDir(null);
        return d == null ? ctx.getFilesDir() : d;
    }

    /** Состояние, которое пишет модуль: "watching <pid>" / "ready <pid>" / "dbs <ts>" / пусто. */
    public String status() {
        File f = new File(ext(), "module-status");
        if (!f.exists()) return "не установлен";
        try {
            String s = read(f).trim();
            if (s.startsWith("watching")) return nativeAgent() ? "работает (нативный агент Zygisk, ожидает игру)" : "работает (ожидает игру)";
            if (s.startsWith("ready") && s.endsWith("native")) return "работает (нативный агент Zygisk, перевод подключён)";
            if (s.startsWith("ready")) return "работает (" + s + ")";
            if (s.startsWith("dbs")) return "базы собраны";
            return s.isEmpty() ? "не установлен" : s;
        } catch (IOException e) {
            return "не установлен";
        }
    }

    /**
     * Модуль сообщает в module-caps слово native, если в игру перевод подключает нативный агент
     * (Zygisk): тогда нужен только dict.bin, а run.js и Frida — нет.
     */
    public boolean nativeAgent() {
        try {
            File f = new File(ext(), "module-caps");
            return f.exists() && read(f).contains("native");
        } catch (IOException e) {
            return false;
        }
    }

    /** Последние ~8 КБ лога: читаем только хвост файла, а не весь лог целиком. */
    public String log() {
        File f = new File(ext(), "module.log");
        if (!f.exists()) return "(лог модуля пуст)";
        try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "r")) {
            long len = r.length();
            int n = (int) Math.min(len, 8192);
            byte[] buf = new byte[n];
            r.seek(len - n);
            r.readFully(buf);
            String s = new String(buf, StandardCharsets.UTF_8);
            if (len > n) {
                int nl = s.indexOf('\n');          // начинаем с целой строки (и не с середины UTF-8)
                if (nl >= 0) s = s.substring(nl + 1);
            }
            return s;
        } catch (IOException e) {
            return "ошибка чтения: " + e.getMessage();
        }
    }

    /** Собирает zip модуля для установки через KernelSU Manager. */
    public File buildZip() throws IOException {
        File out = new File(ext(), ZIP);
        ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(out));
        try {
            put(zos, "module.prop", asset("module.prop"));
            put(zos, "watch.sh", asset("watch.sh"));
            zos.putNextEntry(new ZipEntry("journal-buffer"));
            try (InputStream in = ctx.getAssets().open("journal-buffer")) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
            }
            zos.closeEntry();
            put(zos, "service.sh", asset("service.sh"));
            put(zos, "sepolicy.rule", asset("sepolicy.rule"));
            // нативный агент (Zygisk) — из библиотек самого APK
            File so = new File(ctx.getApplicationInfo().nativeLibraryDir, "libmtgaru_native.so");
            if (so.exists()) {
                zos.putNextEntry(new ZipEntry("zygisk/arm64-v8a.so"));
                try (InputStream in = new FileInputStream(so)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
                }
                zos.closeEntry();
            }
        } finally {
            zos.close();
        }
        return out;
    }

    /** Просит модуль скопировать базы игры (root нужен только модулю). */
    public String requestDbs() {
        File f = new File(ext(), "db-request");
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(String.valueOf(System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8));
            o.flush();
            return "запрос отправлен модулю";
        } catch (IOException e) {
            return "не удалось создать запрос: " + e.getMessage();
        }
    }

    public File dbDir() {
        File d = new File(ext(), "db");
        d.mkdirs();
        return d;
    }

    private static void put(ZipOutputStream zos, String name, String text) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(text.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    private String asset(String name) throws IOException {
        try (InputStream in = ctx.getAssets().open(name)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String read(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
