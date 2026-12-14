package cz.davnozdu.mtgaru;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Приложение обновилось (вручную или автообновлением). run.js содержит агент из APK,
 * поэтому пересобираем его сразу: иначе до первого открытия лаунчера модуль подключал бы
 * к игре старый агент.
 */
public class ReplacedReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) return;
        final Context app = context.getApplicationContext();
        final PendingResult pending = goAsync();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    new Injector(app).rebuildIfStale(new PackStore(app));
                } catch (Throwable ignored) {
                } finally {
                    pending.finish();
                }
            }
        }, "mtgaru-rebuild").start();
    }
}
