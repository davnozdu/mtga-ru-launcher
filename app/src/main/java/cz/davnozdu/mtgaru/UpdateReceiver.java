package cz.davnozdu.mtgaru;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

/** Результат PackageInstaller: успех, ошибка или нужно подтверждение пользователя. */
public class UpdateReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        switch (status) {
            case PackageInstaller.STATUS_PENDING_USER_ACTION: {
                // Android не дал поставить молча (первое обновление или нет права «установка
                // неизвестных приложений») — показываем системный диалог подтверждения
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    // из фона Android 10+ молча не откроет окно — тогда покажем при открытии лаунчера
                    if (!Fgs.visible) {
                        Updater.pendingConfirm = confirm;
                        Updater.setNotice("обновление скачано — откройте приложение, чтобы подтвердить установку");
                        break;
                    }
                    try {
                        context.startActivity(confirm);
                        Updater.setNotice("подтвердите установку обновления в системном окне");
                    } catch (Exception e) {
                        Updater.pendingConfirm = confirm;   // покажем, когда пользователь откроет лаунчер
                        Updater.setNotice("обновление скачано — откройте приложение, чтобы подтвердить установку");
                    }
                }
                break;
            }
            case PackageInstaller.STATUS_SUCCESS:
                Updater.setNotice("обновление установлено");
                break;
            default:
                Updater.setNotice("установка не удалась: " + (msg == null ? ("код " + status) : msg));
        }
    }
}
