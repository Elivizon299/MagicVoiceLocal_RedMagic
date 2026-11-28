package dev.magicvoice.local;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Process-wide owner. UI, preferences and service transitions run on the main looper. */
final class VoiceController {
    private static VoiceController instance;
    static VoiceController get(Context context) {
        if (instance == null) instance = new VoiceController(context.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final SessionGate<AudioSession> sessions = new SessionGate<>();
    private final Runnable endTest = this::stopTest;
    private AudioSession latest;
    private boolean testing;
    private Runnable onIdle;
    String problem;

    private VoiceController(Context context) {
        this.context = context;
        prefs = context.getSharedPreferences("voice_controls_v012", Context.MODE_PRIVATE);
    }

    int rate() { return prefs.getInt("rate", 48000); }
    int reserve() { return prefs.getInt("reserve", 120); }
    int headroom() { return prefs.getInt("headroom", 6); }
    int effect() { return prefs.getInt("effect", 0); }
    int volume() { return prefs.getInt("volume", 25); }
    boolean monitor() { return prefs.getBoolean("monitor", false); }
    boolean record() { return prefs.getBoolean("record", false); }
    boolean testing() { return testing; }
    AudioSession active() { return sessions.get(); }
    AudioSession latest() { return latest; }
    void listenForIdle(Runnable listener) { onIdle = listener; }
    void unlisten(Runnable listener) { if (onIdle == listener) onIdle = null; }

    void configure(int rate, int reserve, int headroom, boolean record) {
        prefs.edit().putInt("rate", rate).putInt("reserve", reserve)
            .putInt("headroom", headroom).putBoolean("record", record).apply();
    }
    void choose(int index) {
        if (index < 0 || index > 3) return;
        prefs.edit().putInt("effect", index).apply();
        AudioSession run = active();
        if (run != null) run.effect = index;
    }
    void setVolume(int value) {
        prefs.edit().putInt("volume", Math.max(0, Math.min(100, value))).apply();
        applyVolume();
    }
    void setMonitor(boolean enabled) {
        prefs.edit().putBoolean("monitor", enabled).apply();
        stopTest();
    }
    void resetPanel() {
        choose(0);
        prefs.edit().putInt("volume", 25).putBoolean("monitor", false).apply();
        stopTest();
    }
    boolean testVoice() {
        AudioSession run = active();
        if (run == null || !run.mic || run.stopping.get()) return false;
        main.removeCallbacks(endTest);
        testing = true;
        applyVolume();
        main.postDelayed(endTest, 5000);
        return true;
    }
    private void stopTest() {
        main.removeCallbacks(endTest);
        testing = false;
        applyVolume();
    }
    private float outputGain() { return monitor() || testing ? volume() / 100f : 0f; }
    private void applyVolume() {
        AudioSession run = active();
        if (run != null) run.volume = outputGain();
    }

    // Called only by the foreground service, after promotion to microphone FGS.
    boolean start() {
        if (active() != null) return false;
        problem = null;
        try {
            final File destination;
            if (record()) {
                File dir = new File(context.getFilesDir(), "recordings");
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Папка WAV недоступна");
                destination = File.createTempFile("MagicVoice-", ".wav", dir);
            } else destination = null;
            AudioSession session = new AudioSession(rate(), reserve(), headroom() * 1000,
                    effect(), outputGain(), destination);
            if (!sessions.acquire(session)) return false;
            latest = null;
            worker.execute(() -> {
                try { session.run(); }
                finally { main.post(() -> completed(session, destination)); }
            });
            return true;
        } catch (IOException e) {
            problem = e.getMessage();
            return false;
        }
    }
    void stop() {
        AudioSession session = active();
        if (session != null) session.requestStop();
        stopTest();
    }
    private void completed(AudioSession session, File destination) {
        if (!sessions.release(session)) return;
        stopTest();
        latest = session;
        if (session.savedWav != null)
            prefs.edit().putString("lastWav", session.savedWav.getName()).apply();
        else if (destination != null && destination.length() == 0) destination.delete();
        if (onIdle != null) onIdle.run();
    }
    File lastWav() { return restore(prefs.getString("lastWav", null)); }
    File restore(String name) {
        if (name == null || !name.matches("MagicVoice-[A-Za-z0-9-]+\\.wav")) return null;
        File file = new File(new File(context.getFilesDir(), "recordings"), name);
        return file.isFile() ? file : null;
    }
}
