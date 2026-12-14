package cz.davnozdu.mtgaru;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.PowerManager;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/**
 * Один экран: локальный веб-интерфейс лаунчера.
 * Всё управление (импорт архива с переводом, выбор пака, запуск игры) идёт через него.
 */
public class MainActivity extends Activity {

    private RuServer server;
    private WebView web;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        server = new RuServer(this);
        int port = server.start();

        Fgs.start(this);
        askBattery();

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        web.setWebViewClient(new WebViewClient());

        if (port < 0) {
            web.loadData("<html><body style='background:#111;color:#eee;font:16px sans-serif;padding:24px'>"
                    + "Не удалось занять порт для локального интерфейса.</body></html>",
                    "text/html; charset=utf-8", "UTF-8");
        } else {
            web.loadUrl("http://127.0.0.1:" + port + "/");
        }

        setContentView(web, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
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
        Fgs.visible = true;
        Fgs.start(this);
    }

    @Override
    protected void onPause() {
        Fgs.visible = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (server != null) server.stop();
        Fgs.visible = false;
        Fgs.stopIfIdle(this, false);
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
