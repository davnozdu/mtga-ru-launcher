package cz.davnozdu.mtgaru;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Запуск команд от root.
 *
 * Важно: у приложения в PATH нет su, а в его mount namespace файла /system/bin/su
 * вообще не видно — KernelSU подставляет бинарь в момент execve по абсолютному пути.
 * Поэтому пробуем именно абсолютные кандидаты (а не «su» из PATH): exec «su» без пути
 * падает с ENOENT ещё в userspace, и запрос root-доступа даже не появляется.
 */
public final class Shell {

    private static final String[] CANDIDATES = {
            "/system/bin/su", "/system/xbin/su", "/data/adb/ksu/bin/su", "/sbin/su", "su"
    };

    private Shell() {
    }

    public static final class Result {
        public String output = "";
        public int code = -1;
        public String path = "";
    }

    /** Выполняет скрипт от root, пробуя кандидатов su по очереди. */
    public static Result run(File workDir, String script) {
        File sh = new File(workDir, "root.sh");
        try {
            FileOutputStream o = new FileOutputStream(sh);
            o.write(("#!/system/bin/sh\n" + script).getBytes(StandardCharsets.UTF_8));
            o.flush();
            o.close();
        } catch (IOException e) {
            Result r = new Result();
            r.output = "не записался скрипт: " + e.getMessage();
            return r;
        }

        Result last = new Result();
        for (int i = 0; i < CANDIDATES.length; i++) {
            Result r = attempt(CANDIDATES[i], sh);
            r.path = CANDIDATES[i];
            if (r.code != -2) return r;      // -2 = процесс не запустился, пробуем следующего
            last = r;
        }
        return last;
    }

    private static Result attempt(String su, File script) {
        Result r = new Result();
        Process p;
        try {
            ProcessBuilder pb = new ProcessBuilder(su, "-c", "/system/bin/sh " + script.getAbsolutePath());
            pb.redirectErrorStream(true);
            p = pb.start();
        } catch (IOException e) {
            r.code = -2;
            r.output = e.getMessage() == null ? "exec failed" : e.getMessage();
            return r;
        }
        StringBuilder b = new StringBuilder();
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                b.append(line).append('\n');
                if (b.length() > 8000) break;
            }
            r.code = p.waitFor();
        } catch (Exception e) {
            b.append("ошибка чтения: ").append(e.getMessage());
        }
        r.output = b.toString();
        return r;
    }
}
