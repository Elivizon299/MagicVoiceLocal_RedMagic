package dev.magicvoice.local;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    static final String FROM_PANEL = "dev.magicvoice.local.FROM_PANEL";
    private static final int MIC_PERMISSION = 10, EXPORT = 11, PANEL_PERMISSION = 12;
    private final Handler main = new Handler(Looper.getMainLooper());
    private VoiceController voice;
    private final ExecutorService files = Executors.newSingleThreadExecutor();
    private Spinner effects, rates, reserve, headroom;
    private CheckBox record, monitor;
    private SeekBar volume;
    private Button start, stop, export;
    private TextView status, metrics, volumeLabel;
    private String grantedAction;
    private File lastWav, exportSource;
    private boolean resumed, destroyed, updating;
    private final Runnable ticker = new Runnable() {
        public void run() {
            refresh();
            main.postDelayed(this, 250);
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        voice = VoiceController.get(this);
        if (state != null) {
            lastWav = restored(state.getString("lastWav"));
            exportSource = restored(state.getString("exportSource"));
        }
        final ScrollView scroll = new ScrollView(this);
        final LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        final int inset = dp(20);
        column.setPadding(inset, inset, inset, inset);
        scroll.addView(column);
        scroll.setOnApplyWindowInsetsListener((view, in) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                final android.graphics.Insets bars = in.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                column.setPadding(inset + bars.left, inset + bars.top,
                                  inset + bars.right, inset + bars.bottom);
            }
            return in;
        });
        setContentView(scroll);

        label(column, "MagicVoice Local", 30);
        label(column, "Для мониторинга используйте наушники: динамик может вызвать обратную связь.", 15);
        effects = choices(column, "Эффект", new String[]{"Original", "Deep", "High", "Demon"}, voice.effect());
        rates = choices(column, "Частота, Гц", new String[]{"16000", "48000"}, voice.rate() == 16000 ? 0 : 1);
        reserve = choices(column, "Резерв, мс", new String[]{"100", "120", "150"}, voice.reserve() == 100 ? 0 : voice.reserve() == 150 ? 2 : 1);
        headroom = choices(column, "Запас для эффектов, дБ", new String[]{"0", "3", "6", "9", "12"}, voice.headroom()/3);
        volumeLabel = label(column, "Громкость мониторинга: " + voice.volume() + "%", 16);
        volume = new SeekBar(this);
        volume.setContentDescription("Громкость мониторинга");
        volume.setMax(100); volume.setProgress(voice.volume()); column.addView(volume);
        record = new CheckBox(this); record.setText("Сохранять обработанный голос в WAV");
        record.setChecked(voice.record());
        column.addView(record);
        monitor = new CheckBox(this); monitor.setText("Мониторинг · прослушать себя");
        monitor.setChecked(voice.monitor());
        monitor.setOnCheckedChangeListener((b, checked) -> { if (!updating) voice.setMonitor(checked); });
        column.addView(monitor);
        if (Build.VERSION.SDK_INT >= 26) {
            button(column, "Открыть плавающую панель", this::requestPanel);
            label(column, "Панель: потяните за заголовок. Нажмите кнопку питания для закрытия. Нажмите «Мониторинг голоса» для громкости.", 13);
        }

        LinearLayout actions = new LinearLayout(this);
        column.addView(actions);
        start = button(actions, "Запустить", this::requestStart);
        stop = button(actions, "Остановить", this::requestStop);
        export = button(column, "Экспортировать WAV", this::chooseExport);
        status = label(column, "Микрофон выключен", 18);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        metrics = label(column, "", 15);

        effects.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int index, long id) {
                if (!updating) voice.choose(index);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int value, boolean user) {
                volumeLabel.setText("Громкость мониторинга: " + value + "%");
                if (user) voice.setVolume(value);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        enableControls();
    }

    @Override protected void onStart() {
        super.onStart();
        main.post(ticker);
    }

    @Override protected void onPostResume() {
        super.onPostResume();
        resumed = true;
        applyGrantedAction();
    }

    @Override protected void onPause() {
        resumed = false;
        if (voice.active() == null) saveConfig();
        super.onPause();
    }

    @Override protected void onStop() {
        main.removeCallbacks(ticker);
        super.onStop();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        files.shutdown();
        super.onDestroy();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent.getBooleanExtra(FROM_PANEL, false)) refresh();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (lastWav != null) out.putString("lastWav", lastWav.getName());
        if (exportSource != null) out.putString("exportSource", exportSource.getName());
    }

    private boolean notificationGranted() {
        return Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPanel() {
        if (!resumed || Build.VERSION.SDK_INT < 26) return;
        if (!Settings.canDrawOverlays(this)) {
            voice.problem = "Разрешите показ поверх приложений, затем снова нажмите «Открыть плавающую панель».";
            status.setText(voice.problem);
            try { startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + getPackageName()))); }
            catch (RuntimeException problem) { status.setText("Настройки оверлея недоступны."); }
            return;
        }
        if (!notificationGranted()) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, PANEL_PERMISSION);
            return;
        }
        voice.problem = null;
        dispatch(OverlayService.SHOW, true);
    }

    private void requestStart() {
        if (!resumed || voice.active() != null) return;
        java.util.ArrayList<String> needs = new java.util.ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            needs.add(Manifest.permission.RECORD_AUDIO);
        if (!notificationGranted()) needs.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!needs.isEmpty()) requestPermissions(needs.toArray(new String[0]), MIC_PERMISSION);
        else {
            saveConfig();
            voice.problem = null;
            getIntent().removeExtra(FROM_PANEL);
            dispatch(OverlayService.START, true);
        }
    }

    private void saveConfig() {
        voice.configure(selected(rates), selected(reserve), selected(headroom), record.isChecked());
    }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] grants) {
        super.onRequestPermissionsResult(request, names, grants);
        if (request != MIC_PERMISSION && request != PANEL_PERMISSION) return;
        if (grants.length == 0 || !notificationGranted() || (request == MIC_PERMISSION &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)) {
            voice.problem = "Для запуска нужны запрошенные разрешения микрофона и/или уведомлений.";
            refresh();
            return;
        }
        grantedAction = request == MIC_PERMISSION ? OverlayService.START : OverlayService.SHOW;
        applyGrantedAction();
    }
    private void applyGrantedAction() {
        if (!resumed || grantedAction == null) return;
        final String action = grantedAction;
        grantedAction = null;
        if (OverlayService.START.equals(action)) requestStart();
        else requestPanel();
    }
    private void dispatch(String action, boolean promote) {
        Intent intent = new Intent(this, OverlayService.class).setAction(action);
        try {
            if (promote && Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
            else startService(intent);
        } catch (RuntimeException error) {
            voice.problem = error.toString();
            refresh();
        }
    }
    private void requestStop() {
        voice.stop();
        refresh();
    }

    private void refresh() {
        final AudioSession active = voice.active();
        final AudioSession shown = active != null ? active : voice.latest();
        if (shown != null) showMetrics(shown);
        final String failure = shown == null ? null : shown.failure();
        final String message;
        if (active != null) message = active.stopping.get() ? "Остановка…" :
                active.mic ? "● Микрофон включён" : "Подготовка микрофона и DSP…";
        else if (voice.problem != null) message = voice.problem;
        else if (failure != null) message = failure;
        else if (shown != null && shown.recordingWarning != null)
            message = "Микрофон выключен. WAV: " + shown.recordingWarning;
        else if (getIntent().getBooleanExtra(FROM_PANEL, false))
            message = "Нажмите «Запустить», чтобы включить микрофон. Для теста используйте наушники.";
        else message = shown != null && shown.savedWav != null
                ? "Микрофон выключен. WAV готов к экспорту." : "Микрофон выключен";
        if (!message.contentEquals(status.getText())) status.setText(message);
        status.setTextColor(active != null && active.mic ? 0xff80cbc4 : Color.WHITE);
        updating = true;
        if (effects.getSelectedItemPosition() != voice.effect()) effects.setSelection(voice.effect());
        if (volume.getProgress() != voice.volume()) volume.setProgress(voice.volume());
        monitor.setChecked(voice.monitor());
        updating = false;
        enableControls();
    }

    private void showMetrics(AudioSession active) {
        final String failure = active.failure();
        final String error = failure != null ? failure :
                active.recordingWarning != null ? active.recordingWarning : "—";
        metrics.setText(String.format(Locale.getDefault(),
            "%d Гц · резерв %d мс\nОценка очередей: %.0f мс · DSP: %.1f%%\n"
            + "Захвачено: %d · принято DSP: %d кадров\n"
            + "Выдано DSP: %d · передано AudioTrack: %d кадров\n"
            + "Воспроизведено AudioTrack: %d кадров\n"
            + "WAV: %d байт PCM · RMS микрофона: %.1f (PCM16)\n"
            + "Underrun DSP: %d кадров · AudioTrack: %d\nOverflow: %d кадров\n"
            + "Потери входа: %d кадров · WAV: %d\nRMS DSP: %.1f · ожиданий очереди: %d\n"
            + "Вход: %s · AudioRecord state=%d recording=%d\n"
            + "Выход: %s · AudioTrack state=%d play=%d\nПоследняя ошибка: %s",
            active.rate, active.reserveMs, active.latencyEstimateMs, active.dspPercent,
            active.capturedFrames, active.acceptedFrames, active.processedFrames,
            active.submittedFrames, active.playedFrames, active.wavBytes(), active.micRms,
            active.dspUnderrun, active.trackUnderrun, active.overflow,
            active.inputLoss, active.wavLoss, active.outputRms, active.backpressure,
            active.inputRoute, active.inputState, active.recordingState,
            active.outputRoute, active.outputState, active.playState, error));
    }

    private void enableControls() {
        File newest = voice.lastWav();
        if (newest != null) lastWav = newest;
        if (lastWav == null) lastWav = restored(getPreferences(MODE_PRIVATE).getString("lastWav", null));
        final boolean idle = voice.active() == null;
        start.setEnabled(idle);
        stop.setEnabled(!idle && !voice.active().stopping.get());
        rates.setEnabled(idle); reserve.setEnabled(idle); headroom.setEnabled(idle);
        record.setEnabled(idle);
        export.setEnabled(idle && lastWav != null);
    }

    private File restored(String name) {
        if (name == null || !name.matches("MagicVoice-[A-Za-z0-9-]+\\.wav")) return null;
        File file = new File(new File(getFilesDir(), "recordings"), name);
        return file.isFile() ? file : null;
    }

    private void chooseExport() {
        if (lastWav == null) return;
        exportSource = lastWav;
        final Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("audio/wav")
                .putExtra(Intent.EXTRA_TITLE, lastWav.getName());
        startActivityForResult(intent, EXPORT);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != EXPORT) return;
        final File source = exportSource;
        exportSource = null;
        if (result != RESULT_OK || data == null || data.getData() == null || source == null) return;
        final Uri target = data.getData();
        files.execute(() -> {
            String message;
            try (FileInputStream input = new FileInputStream(source);
                 OutputStream output = getContentResolver().openOutputStream(target, "wt")) {
                if (output == null) throw new IOException("Хранилище не открылось");
                final byte[] buffer = new byte[32768];
                for (int n; (n = input.read(buffer)) != -1;) output.write(buffer, 0, n);
                message = "WAV экспортирован.";
            } catch (IOException | SecurityException e) {
                message = "Экспорт WAV: " + e.getMessage();
            }
            final String outcome = message;
            main.post(() -> { if (!destroyed && voice.active() == null) status.setText(outcome); });
        });
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
    private int selected(Spinner s) { return Integer.parseInt(s.getSelectedItem().toString()); }

    private TextView label(LinearLayout parent, String value, int size) {
        TextView text = new TextView(this);
        text.setText(value); text.setTextSize(size);
        text.setPadding(0, dp(8), 0, dp(4));
        parent.addView(text);
        return text;
    }

    private Spinner choices(LinearLayout parent, String title, String[] items, int selected) {
        TextView caption = label(parent, title, 16);
        Spinner spinner = new Spinner(this);
        spinner.setId(View.generateViewId());
        caption.setLabelFor(spinner.getId());
        ArrayAdapter<String> options = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(options);
        spinner.setSelection(selected);
        parent.addView(spinner, new LinearLayout.LayoutParams(-1, dp(48)));
        return spinner;
    }

    private Button button(LinearLayout parent, String title, Runnable task) {
        Button button = new Button(this);
        button.setText(title);
        button.setOnClickListener(view -> task.run());
        parent.addView(button);
        return button;
    }
}
