package dev.magicvoice.local;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Build;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Toast;

public final class OverlayService extends Service {
    static final String SHOW = "dev.magicvoice.local.SHOW";
    static final String START = "dev.magicvoice.local.START";
    static final String STOP = "dev.magicvoice.local.STOP";
    private static final String CLOSE = "dev.magicvoice.local.CLOSE";
    private static final String CHANNEL = "magicvoice_panel";
    private static final int NOTICE = 120;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable idle = this::onIdle;
    private VoiceController controller;
    private WindowManager window;
    private WindowManager.LayoutParams layout;
    private MagicVoicePanel panel;
    private boolean micForeground;
    private boolean foreground;
    private boolean bridgeOwnsPanel;

    final class PanelBinding extends Binder {
        void command(int command) {
            if (command == GameBridgeGateway.CLOSE_PANEL
                    || (command == GameBridgeGateway.TOGGLE_PANEL && panel != null)) {
                if (panel != null) closePanel();
                return;
            }
            if (panel != null || !Settings.canDrawOverlays(OverlayService.this)) return;
            try {
                attachPanel();
                bridgeOwnsPanel = true;
                closing = false;
            } catch (RuntimeException error) {
                controller.problem = error.getLocalizedMessage();
            }
        }

        void disconnected() {
            if (bridgeOwnsPanel && panel != null) closePanel();
        }
    }
    private boolean closing;
    private final Runnable repaint = new Runnable() {
        @Override public void run() {
            if (panel == null) return;
            if (!Settings.canDrawOverlays(OverlayService.this)) { closePanel(); return; }
            panel.refresh();
            main.postDelayed(this, 180);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        controller = VoiceController.get(this);
        controller.listenForIdle(idle);
        window = getSystemService(WindowManager.class);
        if (Build.VERSION.SDK_INT >= 26)
            getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "MagicVoice Local", NotificationManager.IMPORTANCE_LOW));
    }
    @Override public IBinder onBind(Intent intent) { return new PanelBinding(); }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) { closePanel(); return START_NOT_STICKY; }
        final String action = intent.getAction();
        try {
            if (SHOW.equals(action)) {
                if (Build.VERSION.SDK_INT < 26 || !Settings.canDrawOverlays(this)) {
                    if (controller.active() == null) stopSelf();
                    return START_NOT_STICKY;
                }
                // A microphone lease may still belong to a destroyed service.
                promote(micForeground);
                attachPanel();
                bridgeOwnsPanel = false;
                closing = false;
            } else if (START.equals(action)) {
                if (closing && controller.active() != null) return START_NOT_STICKY;
                if (controller.active() != null) {
                    if (!micForeground && panel == null) stopSelf();
                    return START_NOT_STICKY;
                }
                closing = false;
                promote(true);
                if (!controller.start()) onIdle();
            } else if (STOP.equals(action)) {
                controller.stop();
                if (controller.active() == null) onIdle();
            } else if (CLOSE.equals(action)) {
                closePanel();
            }
        } catch (RuntimeException error) {
            controller.problem = error.getLocalizedMessage();
            Toast.makeText(this, "MagicVoice: " + controller.problem, Toast.LENGTH_LONG).show();
            closePanel();
        }
        return START_NOT_STICKY;
    }

    private PendingIntent action(String action, int code) {
        return PendingIntent.getService(this, code, new Intent(this, OverlayService.class).setAction(action),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private void promote(boolean mic) {
        Intent home = new Intent(this, MainActivity.class);
        home.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent open = PendingIntent.getActivity(this, 121, home,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        Notification notice = builder.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("MagicVoice Local")
                .setContentText(mic ? "Локальная обработка микрофона" : "Плавающая панель · микрофон выключен")
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(mic ? android.R.drawable.ic_media_pause : android.R.drawable.ic_menu_close_clear_cancel,
                           mic ? "Остановить микрофон" : "Закрыть панель",
                           action(mic ? STOP : CLOSE, mic ? 122 : 123)).build();
        if (Build.VERSION.SDK_INT >= 34) {
            int type = mic ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                           : ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            startForeground(NOTICE, notice, type);
        } else if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTICE, notice, mic ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0);
        } else startForeground(NOTICE, notice);
        micForeground = mic;
        foreground = true;
    }

    private void onIdle() {
        if (!closing && panel != null) {
            if (!foreground) return;
            try { promote(false); }
            catch (RuntimeException problem) { closePanel(); }
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE);
            micForeground = foreground = false;
            stopSelf();
        }
    }

    private void closePanel() {
        if (closing) return;
        closing = true;
        bridgeOwnsPanel = false;
        detachPanel();
        controller.stop();
        if (controller.active() == null) onIdle();
    }

    private void openStartScreen() {
        Intent show = new Intent(this, MainActivity.class).putExtra(MainActivity.FROM_PANEL, true);
        show.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try { startActivity(show); }
        catch (RuntimeException error) {
            Toast.makeText(this, "Откройте MagicVoice Local из списка приложений", Toast.LENGTH_LONG).show();
        }
    }

    private void attachPanel() {
        if (panel != null) return;
        Rect available = area();
        boolean landscape = available.width() > available.height();
        int preferred = landscape ? Math.max(dp(300), available.height() * 574 / 874) : dp(390);
        int width = Math.max(1, Math.min(preferred, available.width() - dp(16)));
        MagicVoicePanel nextPanel = new MagicVoicePanel(this, controller, width, available.height() - dp(12),
            this::closePanel,

            () -> {
                if (!controller.testVoice()) {
                    if (bridgeOwnsPanel) {
                        Toast.makeText(this, "Запустите микрофон в MagicVoice Local",
                                Toast.LENGTH_SHORT).show();
                    } else openStartScreen();
                }
            }, this::movePanel);
        layout = new WindowManager.LayoutParams(width, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        layout.gravity = Gravity.LEFT | Gravity.TOP;
        layout.x = Math.max(0, available.width() - width - dp(12));
        layout.y = dp(6);
        layout.alpha = 0.97f;
        window.addView(nextPanel, layout);
        panel = nextPanel;
        main.post(repaint);
    }
    private void movePanel(int dx, int dy) {
        if (panel == null || layout == null) return;
        Rect a = area();
        layout.x = Math.max(0, Math.min(layout.x + dx, a.width() - layout.width));
        layout.y = Math.max(0, Math.min(layout.y + dy, a.height() - panel.getHeight()));
        try { window.updateViewLayout(panel, layout); }
        catch (RuntimeException e) { closePanel(); }
    }
    private void detachPanel() {
        main.removeCallbacks(repaint);
        final MagicVoicePanel previous = panel;
        panel = null;
        if (previous != null) {
            try { window.removeViewImmediate(previous); }
            catch (IllegalArgumentException ignored) {}
        }
        layout = null;
    }
    private Rect area() {
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowMetrics metrics = window.getCurrentWindowMetrics();
            Rect bounds = new Rect(metrics.getBounds());
            Insets margins = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            bounds.inset(margins.left, margins.top, margins.right, margins.bottom);
            return bounds;
        }
        Point point = new Point();
        window.getDefaultDisplay().getSize(point);
        return new Rect(0, 0, point.x, point.y);
    }
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (panel != null) {
            detachPanel();
            try { attachPanel(); }
            catch (RuntimeException problem) { closePanel(); }
        }
    }
    @Override public void onDestroy() {
        detachPanel();
        controller.unlisten(idle);
        if (micForeground) controller.stop();
        super.onDestroy();
    }
}
