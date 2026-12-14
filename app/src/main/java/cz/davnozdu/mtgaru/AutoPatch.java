package cz.davnozdu.mtgaru;

import android.content.Context;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Автоподхват запуска игры.
 *
 * Ставит KernelSU-модуль, который держит один watcher: он блокируется на потоке
 * logcat (событие am_proc_start) и просыпается только при старте MTG Arena.
 * Никакого опроса и таймеров — когда игру не запускают, работы нет.
 */
public class AutoPatch {

    private static final String DIR = "/data/adb/mtga-ru";
    private static final String MODDIR = "/data/adb/modules/mtga_ru";

    private final Context ctx;

    public AutoPatch(Context context) {
        this.ctx = context.getApplicationContext();
    }

    /** "ON" / "OFF" (+ текст ошибки, если root недоступен). */
    public String status() {
        String out = runRoot("if [ -f " + DIR + "/watch.pid ] && kill -0 $(cat " + DIR + "/watch.pid) 2>/dev/null; "
                + "then echo ON; else echo OFF; fi");
        if (out.contains("ON")) return "ON";
        if (out.contains("OFF")) return "OFF";
        return out.trim().length() == 0 ? "OFF" : out.trim();
    }

    /** Кладёт словарь/агент/скрипт в /data/adb, ставит модуль и запускает watcher. */
    public String enable(PackStore store) {
        String dict;
        try {
            dict = store.activeJson();
        } catch (IOException e) {
            return "перевод не выбран";
        }
        String agent;
        try {
            agent = asset("agent.js");
        } catch (IOException e) {
            return "нет агента в APK";
        }

        File runJs = new File(ctx.getCacheDir(), "run.js");
        try {
            FileOutputStream o = new FileOutputStream(runJs);
            o.write(("var __RU_DICT__ = ").getBytes(StandardCharsets.UTF_8));
            o.write(dict.getBytes(StandardCharsets.UTF_8));
            o.write(";\n".getBytes(StandardCharsets.UTF_8));
            o.write(agent.getBytes(StandardCharsets.UTF_8));
            o.close();
        } catch (IOException e) {
            return "не собрался run.js";
        }

        File watch = new File(ctx.getCacheDir(), "watch.sh");
        File prop = new File(ctx.getCacheDir(), "module.prop");
        File service = new File(ctx.getCacheDir(), "service.sh");
        try {
            write(watch, asset("watch.sh"));
            write(prop, asset("module.prop"));
            write(service, "#!/system/bin/sh\nsleep 20\nsetsid " + DIR + "/watch.sh >/dev/null 2>&1 &\n");
        } catch (IOException e) {
            return "нет ресурсов модуля в APK";
        }

        String inj = ctx.getApplicationInfo().nativeLibraryDir + "/libfridainject.so";
        String script =
                "D=" + DIR + "\n" +
                "M=" + MODDIR + "\n" +
                "mkdir -p $D $M\n" +
                "cp '" + runJs.getAbsolutePath() + "' $D/run.js\n" +
                "cp '" + inj + "' $D/frida-inject\n" +
                "cp '" + watch.getAbsolutePath() + "' $D/watch.sh\n" +
                "cp '" + prop.getAbsolutePath() + "' $M/module.prop\n" +
                "cp '" + service.getAbsolutePath() + "' $M/service.sh\n" +
                "chmod 755 $D/frida-inject $D/watch.sh $M/service.sh\n" +
                "chmod 644 $D/run.js $M/module.prop\n" +
                "if [ -f $D/watch.pid ]; then kill $(cat $D/watch.pid) 2>/dev/null; rm -f $D/watch.pid; fi\n" +
                "setsid \"$D/watch.sh\" >/dev/null 2>&1 &\n" +
                "sleep 1\n" +
                "pgrep -f \"$D/watch.sh\" >/dev/null 2>&1 && echo ON || echo OFF\n";

        String out = runRoot(script);
        if (out.contains("ON")) return "ON";
        return "OFF: " + out.trim();
    }

    /** Обновить run.js после смены перевода, если автоподхват включён. */
    public void refreshIfEnabled(PackStore store) {
        if (!"ON".equals(status())) return;
        enable(store);
    }

    public String disable() {
        String out = runRoot("if [ -f " + DIR + "/watch.pid ]; then kill $(cat " + DIR + "/watch.pid) 2>/dev/null; fi; "
                + "rm -f " + DIR + "/watch.pid; rm -rf " + MODDIR + "; echo OFF");
        return out.contains("OFF") ? "OFF" : "OFF";
    }

    /* ------------------------------------------------------------------ */


    /** su в приложении не виден через PATH — нужен абсолютный путь. */
    private static String su() {
        String[] candidates = {"/system/bin/su", "/system/xbin/su", "/data/adb/ksu/bin/su", "/sbin/su"};
        for (int i = 0; i < candidates.length; i++) {
            java.io.File f = new java.io.File(candidates[i]);
            if (f.exists() && f.canExecute()) return candidates[i];
        }
        return "su";
    }

    private String runRoot(String script) {
        File sh = new File(ctx.getCacheDir(), "root.sh");
        try {
            write(sh, "#!/system/bin/sh\n" + script);
        } catch (IOException e) {
            return "ошибка записи скрипта: " + e.getMessage();
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(su(), "-c", "/system/bin/sh " + sh.getAbsolutePath());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                b.append(line).append('\n');
                if (b.length() > 4000) break;
            }
            p.waitFor();
            return b.toString();
        } catch (Exception e) {
            return "root недоступен: " + e.getMessage();
        }
    }

    private String asset(String name) throws IOException {
        InputStream in = ctx.getAssets().open(name);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        in.close();
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void write(File f, String text) throws IOException {
        FileOutputStream o = new FileOutputStream(f);
        o.write(text.getBytes(StandardCharsets.UTF_8));
        o.flush();
        o.close();
    }
}
