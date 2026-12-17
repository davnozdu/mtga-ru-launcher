package cz.davnozdu.mtgaru;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.webkit.DownloadListener;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/**
 * Один экран: локальный веб-интерфейс лаунчера.
 * Всё управление (импорт архива с переводом, выбор пака, запуск игры) идёт через него.
 */
public class MainActivity extends Activity {

    private static final int REQ_FILE = 1001;
    private static final int REQ_NOTIF = 1002;

    private RuServer server;
    private WebView web;
    private ValueCallback<Uri[]> fileCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        server = RuServer.obtain(this);
        int port = server.port();

        askNotifications();
        askBattery();

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(i, REQ_FILE);
                    return true;
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
            }
        });
        web.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String ua, String cd, String mime, long len) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception ignored) {
                }
            }
        });

        if (port < 0) {
            web.loadData("<html><body style='background:#111;color:#eee;font:16px sans-serif;padding:24px'>"
                    + "Не удалось занять порт для локального интерфейса.</body></html>",
                    "text/html; charset=utf-8", "UTF-8");
        } else {
            // токен сессии уходит в cookie; без него сервер не отвечает другим приложениям и сайтам
            web.loadUrl("http://127.0.0.1:" + port + "/auth?t=" + server.token());
        }

        setContentView(web, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE) {
            if (fileCallback != null) {
                Uri[] res = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                fileCallback.onReceiveValue(res);
                fileCallback = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void askNotifications() {
        if (Build.VERSION.SDK_INT < 33) return;
        try {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
            android.content.SharedPreferences p = getSharedPreferences("launcher", MODE_PRIVATE);
            if (p.getBoolean("asked_notif", false)) return;
            p.edit().putBoolean("asked_notif", true).apply();
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        } catch (Exception ignored) {
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && web != null && web.canGoBack()) {
            web.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    /** Один раз просим исключить приложение из оптимизации батареи. */
    private void askBattery() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName())) return;
            android.content.SharedPreferences p = getSharedPreferences("launcher", MODE_PRIVATE);
            if (p.getBoolean("asked_battery", false)) return;
            p.edit().putBoolean("asked_battery", true).apply();
            Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(android.net.Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) {
            web.onResume();
            web.resumeTimers();
        }
        Fgs.visible = true;
        Fgs.start(this);
        // кнопка поверх игры (журнал партий): поднимаем, если включена и разрешена
        if (Journal.bubbleOn(this) && !BubbleService.running) BubbleService.start(this);
        Intent confirm = Updater.pendingConfirm;
        if (confirm != null) {
            Updater.pendingConfirm = null;
            try {
                startActivity(confirm);
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onPause() {
        Fgs.visible = false;
        // свернули без фоновой работы — уведомление службы не нужно
        Fgs.stopIfIdle(this);
        // страница опрашивает прогресс раз в 2.5 с; в фоне (экран выключен, приложение свёрнуто)
        // это лишь будит процесс — ставим WebView и его таймеры на паузу
        if (web != null) {
            web.onPause();
            web.pauseTimers();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (fileCallback != null) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }
        Fgs.visible = false;
        Fgs.stopIfIdle(this);
        RuServer.release(server);      // занятый работой сервер остаётся жить в службе
        server = null;
        if (web != null) {
            // WebView держит активность: отцепляем от окна и уничтожаем, чтобы её не удерживать
            ViewGroup parent = (ViewGroup) web.getParent();
            if (parent != null) parent.removeView(web);
            web.setWebChromeClient(null);
            web.setDownloadListener(null);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
