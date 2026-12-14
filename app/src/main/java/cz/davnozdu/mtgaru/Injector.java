package cz.davnozdu.mtgaru;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Запуск игры и подключение агента.
 *
 * Словарь не попадает в файловую систему игры: он сериализуется в run.js на стороне
 * лаунчера, а frida-inject (root) отдаёт текст скрипта внутрь процесса игры.
 * Поэтому игра не видит ни одного нашего файла в своих каталогах.
 */
public class Injector {

    private static final int LOG_LIMIT = 12000;

    private final Context ctx;

    public Injector(Context context) {
        this.ctx = context.getApplicationContext();
    }

    /* ------------------------------------------------------------------ публичное */

    public String launchWithActive(PackStore store) {
        String slug = store.active();
        if (slug == null) return "Сначала выберите перевод";

        String dict;
        try {
            dict = store.activeJson();
        } catch (IOException e) {
            return "Не читается выбранный пак: " + e.getMessage();
        }

        String agent;
        try {
            agent = readAsset("agent.js");
        } catch (IOException e) {
            return "В APK нет агента (assets/agent.js): " + e.getMessage();
        }

        File runJs = new File(ctx.getCacheDir(), "run.js");
        try {
            FileOutputStream out = new FileOutputStream(runJs);
            out.write(("var __RU_DICT__ = ").getBytes(StandardCharsets.UTF_8));
            out.write(dict.getBytes(StandardCharsets.UTF_8));
            out.write(";\n".getBytes(StandardCharsets.UTF_8));
            out.write(agent.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.close();
        } catch (IOException e) {
            return "Не удалось собрать run.js: " + e.getMessage();
        }

        if (ctx.getPackageManager().getLaunchIntentForPackage(RuServer.GAME) == null) {
            return "MTG Arena (com.wizards.mtga) не установлена";
        }

        final String js = runJs.getAbsolutePath();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runInjector(js);
            }
        });
        t.setDaemon(true);
        t.start();

        return "Перезапускаю игру с переводом";
    }

    public String readLog() {
        File f = new File(ctx.getCacheDir(), "last.log");
        if (!f.exists()) return "(лог пуст)";
        try {
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            in.close();
            String s = new String(b.toByteArray(), StandardCharsets.UTF_8);
            return s.length() > LOG_LIMIT ? s.substring(s.length() - LOG_LIMIT) : s;
        } catch (IOException e) {
            return "ошибка чтения лога: " + e.getMessage();
        }
    }

    /* ------------------------------------------------------------------ внутреннее */


    /** su в приложении не виден через PATH — нужен абсолютный путь. */
    private static String su() {
        String[] candidates = {"/system/bin/su", "/system/xbin/su", "/data/adb/ksu/bin/su", "/sbin/su"};
        for (int i = 0; i < candidates.length; i++) {
            java.io.File f = new java.io.File(candidates[i]);
            if (f.exists() && f.canExecute()) return candidates[i];
        }
        return "su";
    }

    private void runInjector(String jsPath) {
        String inj = ctx.getApplicationInfo().nativeLibraryDir + "/libfridainject.so";
        File injFile = new File(inj);
        appendLog("\n=== " + new SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.US).format(new Date()) + " ===");
        appendLog("инжектор: " + inj + (injFile.exists() ? " (есть)" : " (НЕТ!)"));

        String state = new File(ctx.getCacheDir(), "last_inject").getAbsolutePath();
        String script =
                "#!/system/bin/sh\n" +
                "GAME=" + RuServer.GAME + "\n" +
                "INJ=" + quote(inj) + "\n" +
                "JS=" + quote(jsPath) + "\n" +
                "STATE=" + quote(state) + "\n" +
                "JS_MT=$(stat -c %Y \"$JS\" 2>/dev/null)\n" +
                "patched() {\n" +
                "  for t in /proc/$1/task/*/comm; do\n" +
                "    n=$(cat \"$t\" 2>/dev/null)\n" +
                "    case \"$n\" in gum-js-loop|pool-frida) return 0;; esac\n" +
                "  done\n" +
                "  return 1\n" +
                "}\n" +
                "PID=$(pidof $GAME | awk '{print $1}')\n" +
                "PREV_PID=''; PREV_MT=''\n" +
                "if [ -f \"$STATE\" ]; then read PREV_PID PREV_MT < \"$STATE\"; fi\n" +
                "if [ -n \"$PID\" ]; then\n" +
                "  if [ \"$PID\" = \"$PREV_PID\" ] && [ \"$JS_MT\" = \"$PREV_MT\" ]; then\n" +
                "    echo 'игра уже запущена с этим переводом — просто открываю'\n" +
                "    monkey -p $GAME -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1\n" +
                "    exit 0; fi\n" +
                "  if patched $PID && [ \"$JS_MT\" = \"$PREV_MT\" ]; then\n" +
                "    echo 'игра уже с переводом — открываю'\n" +
                "    monkey -p $GAME -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1\n" +
                "    echo \"$PID $JS_MT\" > \"$STATE\"\n" +
                "    exit 0; fi\n" +
                "  echo 'игра запущена без нужного перевода — останавливаю'\n" +
                "  am force-stop $GAME\n" +
                "  i=0\n" +
                "  while pidof $GAME >/dev/null 2>&1 && [ $i -lt 20 ]; do sleep 0.5; i=$((i+1)); done\n" +
                "fi\n" +
                "echo 'запускаю MTG Arena'\n" +
                "monkey -p $GAME -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1\n" +
                "i=0\n" +
                "while [ $i -lt 120 ]; do\n" +
                "  pidof $GAME >/dev/null 2>&1 && break\n" +
                "  sleep 1; i=$((i+1))\n" +
                "done\n" +
                "if ! pidof $GAME >/dev/null 2>&1; then echo 'процесс игры не появился за 120 с'; exit 3; fi\n" +
                "PID=$(pidof $GAME | awk '{print $1}')\n" +
                "echo \"pid=$PID\"\n" +
                "i=0\n" +
                "while [ $i -lt 90 ]; do\n" +
                "  grep -q libil2cpp.so /proc/$PID/maps 2>/dev/null && break\n" +
                "  sleep 1; i=$((i+1))\n" +
                "done\n" +
                "echo 'libil2cpp загружен, подключаюсь'\n" +
                "$INJ -p $PID -s \"$JS\" -e\n" +
                "code=$?\n" +
                "echo \"[инжектор завершился: $code]\"\n" +
                "if [ $code -eq 0 ]; then echo \"$PID $JS_MT\" > \"$STATE\"; fi\n";

        File shFile = new File(ctx.getCacheDir(), "run.sh");
        try {
            FileOutputStream o = new FileOutputStream(shFile);
            o.write(script.getBytes(StandardCharsets.UTF_8));
            o.flush();
            o.close();
        } catch (IOException e) {
            appendLog("не записался run.sh: " + e.getMessage());
            return;
        }

        String cmd = "/system/bin/sh " + quote(shFile.getAbsolutePath());
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(su(), "-c", cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
        } catch (IOException e) {
            appendLog("su недоступен: " + e.getMessage());
            return;
        }

        StringBuilder out = new StringBuilder();
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                out.append(line).append('\n');
                if (out.length() > LOG_LIMIT) break;
            }
            int code = p.waitFor();
            appendLog(out.toString());
            appendLog("[su exit " + code + "]");
        } catch (Exception e) {
            appendLog("ошибка чтения вывода: " + e.getMessage());
        }
    }

    private void appendLog(String text) {
        try {
            File f = new File(ctx.getCacheDir(), "last.log");
            FileOutputStream o = new FileOutputStream(f, true);
            o.write((text.endsWith("\n") ? text : text + "\n").getBytes(StandardCharsets.UTF_8));
            o.flush();
            o.close();
        } catch (IOException ignored) {
        }
    }

    private String readAsset(String name) throws IOException {
        InputStream in = ctx.getAssets().open(name);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        in.close();
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String quote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
