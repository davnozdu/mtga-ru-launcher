package cz.davnozdu.mtgaru;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.FileObserver;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.File;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Кнопка поверх игры: маленький приглушённый полупрозрачный кружок, наполовину спрятанный
 * у края экрана. Никаких анимаций, звуков и всплывающих окон по своей инициативе: при касании
 * кнопка становится чуть заметнее, её можно перетащить, она прилипает к ближайшему краю и помнит место. Нажатие открывает панель с картами соперника в текущем
 * матче (страница /journal?live=1), нажатие мимо панели её закрывает.
 *
 * Только чтение лога: игре не посылается ничего, никаких подсказок по ходу партии.
 * Экономно: кнопка видна, пока запущена игра (метку game-running ставит модуль), панель
 * создаётся при открытии и уничтожается при закрытии — WebView не висит в памяти.
 */
public class BubbleService extends Service {

    private static final String CHANNEL = "mtgaru-bubble";
    private static final int ID = 8738;
    private static final String ACTION_OFF = "cz.davnozdu.mtgaru.BUBBLE_OFF";
    private static final String PREFS = "bubble";

    public static volatile boolean running = false;

    private static boolean starting;
    public static synchronized void start(Context c) {
        if (starting || running || !Journal.bubbleOn(c) || !Journal.canOverlay(c)) return;
        starting = true;
        Intent i = new Intent(c, BubbleService.class);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) c.startForegroundService(i);
            else c.startService(i);
        } catch (Exception ignored) {
            starting = false;
            // запуск из фона запрещён — кнопка появится при следующем открытии лаунчера
        }
    }

    public static synchronized void stop(Context c) {
        if (starting) return; // onStartCommand проверит флаг после startForeground
        try {
            c.stopService(new Intent(c, BubbleService.class));
        } catch (Exception ignored) {
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private TextView bubble;
    private WindowManager.LayoutParams bp;
    private FrameLayout panel;
    private WebView web;
    private long panelClosedAt = 0;
    private FileObserver observer;
    private volatile boolean gameAware = false;

    private static final float IDLE = 0.35f;      // в покое почти незаметна
    private static final float TOUCHED = 0.8f;    // под пальцем — видна

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private DisplayMetrics screen() {
        DisplayMetrics m = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(m);
        return m;
    }

    private static int overlayType() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_OFF.equals(intent.getAction())) {
            Journal.setBubble(this, false);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!foreground()) {
            synchronized (BubbleService.class) { starting = false; }
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        synchronized (BubbleService.class) { starting = false; }
        if (!Journal.bubbleOn(this) || !Journal.canOverlay(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        running = true;
        if (wm == null) {
            wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            // сервер страниц журнала — тот же, что у лаунчера
            RuServer.obtain(this);
            createBubble();
            watchGame();
        }
        return START_STICKY;
    }

    private boolean foreground() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "Кнопка журнала поверх игры",
                        NotificationManager.IMPORTANCE_MIN);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        int fl = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        Intent off = new Intent(this, BubbleService.class).setAction(ACTION_OFF);
        PendingIntent offPi = PendingIntent.getService(this, 1, off, fl);
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent openPi = PendingIntent.getActivity(this, 2, open, fl);
        b.setContentTitle("MTGA RU: кнопка поверх игры")
                .setContentText("Видна, пока запущена игра. Нажмите «Выключить», чтобы убрать.")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(null, "Выключить", offPi).build());
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(ID, b.build(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(ID, b.build());
            }
        } catch (RuntimeException e) {
            return false;
        }
        return true;
    }

    /* ------------------------------------------------------------------ кнопка */

    @SuppressLint("ClickableViewAccessibility")
    private void createBubble() {
        // 48 dp — удобная цель для пальца; цвет нейтральный серый, без ярких значков
        final int size = dp(48);
        bubble = new TextView(this);
        bubble.setText("▣");
        bubble.setTextSize(17);
        bubble.setTextColor(Color.argb(210, 225, 225, 225));
        bubble.setGravity(Gravity.CENTER);
        bubble.setContentDescription("Карты соперника");
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(Color.argb(150, 35, 35, 35));
        bg.setStroke(dp(1), Color.argb(70, 255, 255, 255));
        bubble.setBackground(bg);
        bubble.setAlpha(IDLE);
        bubble.setVisibility(View.GONE);

        bp = new WindowManager.LayoutParams(size, size, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        bp.gravity = Gravity.TOP | Gravity.START;
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        DisplayMetrics m = screen();
        boolean left = p.getBoolean("left", p.getInt("x", 1) < 0);
        bp.x = left ? -size / 3 : m.widthPixels - size + size / 3;
        bp.y = p.getInt("y", m.heightPixels / 3);
        clamp();

        final int slop = ViewConfiguration.get(this).getScaledTouchSlop();
        bubble.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            int startX, startY;
            boolean drag;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        startX = bp.x;
                        startY = bp.y;
                        drag = false;
                        bubble.setAlpha(TOUCHED);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                        if (!drag && Math.hypot(dx, dy) > slop) drag = true;
                        if (drag) {
                            bp.x = startX + Math.round(dx);
                            bp.y = startY + Math.round(dy);
                            clamp();
                            update();
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        bubble.setAlpha(IDLE);
                        if (drag) snap();
                        else if (System.currentTimeMillis() - panelClosedAt > 400) togglePanel();
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        bubble.setAlpha(IDLE);
                        if (drag) snap();
                        return true;
                }
                return false;
            }
        });
        try {
            wm.addView(bubble, bp);
        } catch (Exception e) {
            // нет разрешения «поверх других окон»
            stopSelf();
        }
    }

    private void clamp() {
        DisplayMetrics m = screen();
        int size = bp.width;
        // у края треть кнопки уходит за экран: меньше закрывает игру, но палец попадает легко
        bp.x = Math.max(-size / 3, Math.min(bp.x, m.widthPixels - size + size / 3));
        bp.y = Math.max(0, Math.min(bp.y, m.heightPixels - size));
    }

    private void update() {
        try {
            if (bubble != null && bubble.isAttachedToWindow()) wm.updateViewLayout(bubble, bp);
        } catch (Exception ignored) {
        }
    }

    /** Прилипание к ближайшему боковому краю (сразу, без анимации), место запоминается. */
    private void snap() {
        DisplayMetrics m = screen();
        int size = bp.width;
        int target = bp.x + size / 2 < m.widthPixels / 2 ? -size / 3 : m.widthPixels - size + size / 3;
        bp.x = target;
        update();
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("left", target < 0).putInt("x", target).putInt("y", bp.y).apply();
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        if (bubble == null) return;
        // поворот экрана: кнопка остаётся у своего края и в пределах экрана
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (bubble == null) return;
                bp.x = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("left", bp.x < 0) ? -bp.width / 3 : screen().widthPixels - bp.width + bp.width / 3;
                clamp();
                update();
                if (panel != null) closePanel();
            }
        }, 300);
    }

    /* ------------------------------------------------------------------ видимость: только пока идёт игра */

    private File appDir() {
        return new Module(this).ext();
    }

    private boolean moduleTracksGame() {
        File f = new File(appDir(), "module-caps");
        try {
            if (!f.exists()) return false;
            String caps = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            return caps.contains("game-tracking") || caps.contains("journal");
        } catch (Exception e) {
            return false;
        }
    }

    private void refreshVisibility() {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (bubble == null) return;
                // Кнопка показывается после получения метки от модуля.
                boolean show = gameAware && new File(appDir(), "game-running").exists();
                bubble.setVisibility(show ? View.VISIBLE : View.GONE);
                if (!show && panel != null) closePanel();
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void watchGame() {
        gameAware = moduleTracksGame();
        // события файлов, без опроса: модуль создаёт и удаляет game-running
        observer = new FileObserver(appDir().getAbsolutePath(),
                FileObserver.CREATE | FileObserver.DELETE | FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO | FileObserver.MOVED_FROM) {
            @Override
            public void onEvent(int event, String path) {
                if (path == null) return;
                if (path.equals("module-caps")) gameAware = moduleTracksGame();
                if (path.equals("game-running") || path.equals("module-caps")) refreshVisibility();
            }
        };
        observer.startWatching();
        gameAware = moduleTracksGame();
        refreshVisibility();
    }

    /* ------------------------------------------------------------------ панель */

    private void togglePanel() {
        if (panel != null) closePanel();
        else openPanel();
    }

    @SuppressLint({"SetJavaScriptEnabled", "ClickableViewAccessibility"})
    private void openPanel() {
        RuServer s = RuServer.obtain(this);
        if (s == null || s.port() < 0) return;
        DisplayMetrics m = screen();
        int w = Math.min(Math.round(m.widthPixels * 0.92f), dp(460));
        int h = Math.round(m.heightPixels * (m.widthPixels > m.heightPixels ? 0.86f : 0.72f));

        panel = new FrameLayout(this) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                    closePanel();
                    return true;
                }
                return super.dispatchTouchEvent(event);
            }
        };
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.rgb(16, 16, 16));
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), Color.rgb(44, 44, 44));
        panel.setBackground(bg);
        panel.setPadding(dp(2), dp(2), dp(2), dp(2));
        panel.setClipToOutline(true);

        web = new WebView(this);
        web.setBackgroundColor(Color.rgb(16, 16, 16));
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                // панель показывает только страницы лаунчера
                Uri u = req.getUrl();
                return !("127.0.0.1".equals(u.getHost()) || "localhost".equals(u.getHost()));
            }
        });
        web.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void close() {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        closePanel();
                    }
                });
            }
        }, "MtgaRuPanel");
        panel.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.CENTER;
        try {
            wm.addView(panel, lp);
        } catch (Exception e) {
            panel = null;
            web.destroy();
            web = null;
            return;
        }
        String next;
        try {
            next = URLEncoder.encode("/journal?live=1", "UTF-8");
        } catch (Exception e) {
            next = "%2Fjournal%3Flive%3D1";
        }
        web.loadUrl("http://127.0.0.1:" + s.port() + "/auth?t=" + s.token() + "&next=" + next);
    }

    private void closePanel() {
        panelClosedAt = System.currentTimeMillis();
        if (panel == null) return;
        try {
            wm.removeView(panel);
        } catch (Exception ignored) {
        }
        if (web != null) {
            web.stopLoading();
            panel.removeView(web);
            web.destroy();      // освобождаем память сразу, а не держим WebView скрытым
            web = null;
        }
        panel = null;
    }

    @Override
    public void onDestroy() {
        running = false;
        main.removeCallbacksAndMessages(null);
        if (observer != null) observer.stopWatching();
        closePanel();
        if (bubble != null) {
            try {
                wm.removeView(bubble);
            } catch (Exception ignored) {
            }
            bubble = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
