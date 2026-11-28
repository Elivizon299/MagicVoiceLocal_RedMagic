package dev.magicvoice.local;

import android.app.Service;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayDeque;


public final class GameBridgeGateway extends Service {
    static final int OPEN_PANEL = 1;
    static final int CLOSE_PANEL = 2;
    static final int TOGGLE_PANEL = 3;
    private static final int PROTOCOL = 13;
    private static final String GAME_ASSIST = "cn.nubia.gameassist";
    private static final String TAG = "MVGameBridge";
    private static final byte[] CERT = decodeCertificate(
            "b8d7a192798225d729378c636622eb7e25257437bde51c0787d2a1319672bb8e");

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Messenger messenger = new Messenger(new Handler(Looper.getMainLooper(), this::receive));
    private final ArrayDeque<PendingCommand> pending = new ArrayDeque<>();
    private OverlayService.PanelBinding panel;
    private boolean binding;
    private final Runnable timeout = this::disconnect;
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            main.removeCallbacks(timeout);
            if (!binding) return;
            panel = (OverlayService.PanelBinding) binder;
            while (!pending.isEmpty()) {
                PendingCommand command = pending.removeFirst();
                if (SystemClock.uptimeMillis() - command.arrived < 2000) {
                    panel.command(command.code);
                }
            }
        }

        @Override public void onServiceDisconnected(ComponentName name) { disconnect(); }
        @Override public void onBindingDied(ComponentName name) { disconnect(); }
        @Override public void onNullBinding(ComponentName name) { disconnect(); }
    };

    @Override public IBinder onBind(Intent intent) { return messenger.getBinder(); }

    private boolean receive(Message message) {
        if (message.arg1 != PROTOCOL || message.what < OPEN_PANEL || message.what > TOGGLE_PANEL) return true;
        PackageManager packages = getPackageManager();
        String[] callers = packages.getPackagesForUid(message.sendingUid);
        if (callers == null || callers.length != 1 || !GAME_ASSIST.equals(callers[0])
                || !packages.hasSigningCertificate(GAME_ASSIST, CERT, PackageManager.CERT_INPUT_SHA256)) {
            Log.w(TAG, "rejected caller uid=" + message.sendingUid);
            return true;
        }
        if (panel != null) {
            panel.command(message.what);
            return true;
        }
        if (pending.size() >= 32) return true;
        // Store arrival time without retaining IPC payloads or caller-supplied objects.
        pending.addLast(new PendingCommand(message.what));
        if (!binding) {
            binding = bindService(new Intent(this, OverlayService.class), connection, BIND_AUTO_CREATE);
            if (binding) main.postDelayed(timeout, 2000);
            else disconnect();
        }
        return true;
    }

    private static final class PendingCommand {
        final int code;
        final long arrived = SystemClock.uptimeMillis();

        PendingCommand(int code) { this.code = code; }
    }

    private static byte[] decodeCertificate(String hex) {
        byte[] result = new byte[hex.length() / 2];
        for (int index = 0; index < result.length; index++) {
            result[index] = (byte) Integer.parseInt(hex.substring(index * 2, index * 2 + 2), 16);
        }
        return result;
    }

    private void disconnect() {
        main.removeCallbacks(timeout);
        pending.clear();
        if (panel != null) panel.disconnected();
        panel = null;
        if (binding) {
            binding = false;
            unbindService(connection);
        }
    }

    @Override public void onDestroy() {
        disconnect();
        super.onDestroy();
    }
}