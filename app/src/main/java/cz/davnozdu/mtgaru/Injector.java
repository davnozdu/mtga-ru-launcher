package cz.davnozdu.mtgaru;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Запуск игры. Приложению root не нужен: оно собирает run.js (словарь + агент)
 * во внешний каталог, а подключает его модуль KernelSU при старте игры.
 */
public class Injector {

    private final Context ctx;
    private final Module module;

    public Injector(Context context) {
        this.ctx = context.getApplicationContext();
        this.module = new Module(this.ctx);
    }

    private static final Object LOCK = new Object();

    /**
     * Пересобирает run.js (словарь активного перевода + агент) во внешнем каталоге — его
     * подключает модуль при любом старте игры, в том числе не через лаунчер. Вызывается при
     * каждой смене активного перевода. Нет активного перевода — run.js удаляется, чтобы модуль
     * не подключал удалённый или старый словарь.
     *
     * @return null при успехе, иначе текст ошибки
     */
    public String rebuild(PackStore store) {
        synchronized (LOCK) {
            File runJs = new File(module.ext(), "run.js");
            File tmpJs = new File(module.ext(), "run.js.tmp");
            File stampFile = new File(module.ext(), "run.js.stamp");
            File bin = new File(module.ext(), "dict.bin");
            File tmpBin = new File(module.ext(), "dict.bin.tmp");
            File dict = store.activeFile();
            if (dict == null) {
                runJs.delete();
                bin.delete();
                stampFile.delete();
                return null;
            }

            // dict.bin — для нативного агента (Zygisk): он отображает файл в память, ничего не разбирая
            try {
                File cardDb = new File(module.dbDir(), "Raw_CardDatabase.mtga");
                DictBin.fromPack(dict, cardDb, tmpBin, GameOpts.flags(ctx), 8737);
            } catch (IOException | RuntimeException e) {
                tmpBin.delete();
                return "Не удалось собрать dict.bin: " + e.getMessage();
            }
            if (!tmpBin.renameTo(bin)) {
                bin.delete();
                if (!tmpBin.renameTo(bin)) {
                    tmpBin.delete();
                    return "Не удалось записать dict.bin";
                }
            }
            if (module.nativeAgent()) {
                // при нативном агенте run.js (словарь для Frida) не нужен — не держим лишние 19 МБ
                runJs.delete();
                writeText(stampFile, stamp(dict));
                return null;
            }

            // словарь и агент копируются потоком: 13 МБ словаря не поднимаются в память строкой
            try (OutputStream out = new FileOutputStream(tmpJs)) {
                out.write(("var __RU_OPTS__ = " + GameOpts.js(ctx) + ";\n").getBytes(StandardCharsets.UTF_8));
                out.write("var __RU_DICT__ = ".getBytes(StandardCharsets.UTF_8));
                try (InputStream in = new FileInputStream(dict)) {
                    copy(in, out);
                }
                out.write(";\n".getBytes(StandardCharsets.UTF_8));
                try (InputStream in = ctx.getAssets().open("agent.js")) {
                    copy(in, out);
                } catch (IOException e) {
                    throw new IOException("в APK нет агента (assets/agent.js): " + e.getMessage());
                }
                out.flush();
            } catch (IOException e) {
                tmpJs.delete();
                return "Не удалось собрать run.js: " + e.getMessage();
            }
            if (!tmpJs.renameTo(runJs)) {
                runJs.delete();
                if (!tmpJs.renameTo(runJs)) {
                    tmpJs.delete();
                    return "Не удалось записать run.js";
                }
            }
            writeText(stampFile, stamp(dict));
            return null;
        }
    }

    /**
     * При старте процесса: пересобрать, только если run.js не соответствует активному
     * переводу или версии приложения (после обновления APK агент мог измениться).
     */
    public String rebuildIfStale(PackStore store) {
        File dict = store.activeFile();
        File runJs = new File(module.ext(), "run.js");
        File bin = new File(module.ext(), "dict.bin");
        if (dict == null) return runJs.exists() || bin.exists() ? rebuild(store) : null;
        String want = stamp(dict);
        String have = readText(new File(module.ext(), "run.js.stamp"));
        if (bin.exists() && (module.nativeAgent() || runJs.exists()) && want.equals(have)) return null;
        return rebuild(store);
    }

    private String stamp(File dict) {
        return Updater.currentCode(ctx) + ":" + dict.getAbsolutePath() + ":" + dict.length() + ":" + dict.lastModified()
                + ":" + GameOpts.js(ctx) + ":" + (module.nativeAgent() ? "native" : "frida");
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private static void writeText(File f, String s) {
        try (OutputStream o = new FileOutputStream(f)) {
            o.write(s.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    private static String readText(File f) {
        if (!f.exists()) return "";
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            copy(in, b);
            return new String(b.toByteArray(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "";
        }
    }

    public String launchWithActive(PackStore store) {
        if (store.active() == null) return "Сначала выберите перевод";

        String err = rebuild(store);
        if (err != null) return err;

        PackageManager pm = ctx.getPackageManager();
        Intent i = pm.getLaunchIntentForPackage(RuServer.GAME);
        if (i == null) return "MTG Arena (com.wizards.mtga) не найдена: она не установлена или система скрывает её от приложения";

        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            ctx.startActivity(i);
        } catch (RuntimeException e) {
            return "Не удалось запустить игру: " + e.getMessage();
        }
        return "Игра запускается. Перевод подключит модуль KernelSU при старте процесса (если игра уже была открыта без перевода — закройте её полностью и запустите снова).";
    }

    public String readLog() {
        return module.log();
    }
}
