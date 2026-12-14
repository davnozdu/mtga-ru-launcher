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
            if (s.startsWith("watching")) return "работает (ожидает игру)";
            if (s.startsWith("ready")) return "работает (" + s + ")";
            if (s.startsWith("dbs")) return "базы собраны";
            return s.isEmpty() ? "не установлен" : s;
        } catch (IOException e) {
            return "не установлен";
        }
    }

    public String log() {
        File f = new File(ext(), "module.log");
        if (!f.exists()) return "(лог модуля пуст)";
        try {
            String s = read(f);
            return s.length() > 8000 ? s.substring(s.length() - 8000) : s;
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
            put(zos, "service.sh", service());
        } finally {
            zos.close();
        }
        return out;
    }

    private String service() {
        return "#!/system/bin/sh\n"
                + "MODDIR=${0%/*}\n"
                + "D=/data/adb/mtga-ru\n"
                + "mkdir -p $D\n"
                + "i=0\n"
                + "while [ $i -lt 60 ]; do\n"
                + "  [ \"$(getprop sys.boot_completed)\" = \"1\" ] && break\n"
                + "  sleep 2\n"
                + "  i=$((i+1))\n"
                + "done\n"
                + "PKG=\"\"\n"
                + "i=0\n"
                + "while [ $i -lt 30 ]; do\n"
                + "  PKG=$(pm path cz.davnozdu.mtgaru 2>/dev/null | head -1 | sed 's/^package://')\n"
                + "  [ -n \"$PKG\" ] && break\n"
                + "  sleep 2\n"
                + "  i=$((i+1))\n"
                + "done\n"
                + "if [ -n \"$PKG\" ]; then\n"
                + "  LIB=$(dirname \"$PKG\")/lib/arm64/libfridainject.so\n"
                + "  [ -f \"$LIB\" ] && cp -f \"$LIB\" $D/frida-inject && chmod 755 $D/frida-inject\n"
                + "fi\n"
                + "cp -f \"$MODDIR/watch.sh\" $D/watch.sh && chmod 755 $D/watch.sh\n"
                + "setsid \"$D/watch.sh\" >/dev/null 2>&1 &\n";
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
