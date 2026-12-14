package cz.davnozdu.mtgaru;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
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
            if (store.active() == null) {
                runJs.delete();
                return null;
            }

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

            try (FileOutputStream out = new FileOutputStream(tmpJs)) {
                out.write(("var __RU_DICT__ = ").getBytes(StandardCharsets.UTF_8));
                out.write(dict.getBytes(StandardCharsets.UTF_8));
                out.write(";\n".getBytes(StandardCharsets.UTF_8));
                out.write(agent.getBytes(StandardCharsets.UTF_8));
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
            return null;
        }
    }

    public String launchWithActive(PackStore store) {
        if (store.active() == null) return "Сначала выберите перевод";

        String err = rebuild(store);
        if (err != null) return err;

        PackageManager pm = ctx.getPackageManager();
        Intent i = pm.getLaunchIntentForPackage(RuServer.GAME);
        if (i == null) return "MTG Arena (com.wizards.mtga) не установлена";

        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
        return "Игра запускается. Перевод подключит модуль KernelSU при старте процесса (если игра уже была открыта без перевода — закройте её полностью и запустите снова).";
    }

    public String readLog() {
        return module.log();
    }

    private String readAsset(String name) throws IOException {
        try (InputStream in = ctx.getAssets().open(name)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
