package dev.magicvoice.local;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Process;
import android.os.Build;
import android.util.Log;
import java.util.function.BooleanSupplier;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

final class AudioSession {
    private static final long RETRY_NS = 1_000_000L, STALL_NS = 3_000_000_000L;
    private static final String TAG = "MagicVoice";
    private static final int DSP_SLICES = 4, TAP_FRAMES = 2048;
    private final AtomicBoolean monitorOff = new AtomicBoolean();
    volatile double outputRms;
    volatile int inputState, recordingState, outputState, playState;
    volatile String inputRoute = "—", outputRoute = "—";
    volatile long backpressure;
    final AtomicBoolean stopping = new AtomicBoolean();
    private final AtomicReference<Throwable> error = new AtomicReference<>();
    final int rate, reserveMs;
    private final int millidb, quantum;
    private final File wav;
    volatile int effect;
    volatile float volume;
    volatile boolean mic, ready;
    volatile long dspUnderrun, overflow, trackUnderrun, inputLoss, wavLoss;
    volatile long capturedFrames, acceptedFrames, processedFrames, submittedFrames, playedFrames;
    volatile double micRms, dspPercent, latencyEstimateMs;
    volatile WavSink wavSink;
    volatile String recordingWarning;
    File savedWav;

    AudioSession(int rate, int reserveMs, int millidb, int effect, float volume, File wav) {
        this.rate = rate; this.reserveMs = reserveMs; this.millidb = millidb;
        this.effect = effect; this.volume = volume; this.wav = wav;
        quantum = rate / 100;
        latencyEstimateMs = reserveMs;
    }

    void requestStop() { stopping.set(true); }

    void run() {
        long h = 0;
        AudioRecord recorder = null;
        AudioTrack player = null;
        WavSink sink = null;
        Thread capture = null, playback = null;
        try {
            h = NativeEngine.create(rate, millidb);
            if (h == 0) throw new IllegalStateException("Не удалось создать DSP");
            require(NativeEngine.warmUp(h), "Прогрев DSP");
            require(NativeEngine.start(h, effect, rate * reserveMs / 1000), "Запуск DSP");
            if (stopping.get()) return;

            final int inMin = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO,
                                                           AudioFormat.ENCODING_PCM_16BIT);
            final int outMin = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO,
                                                           AudioFormat.ENCODING_PCM_16BIT);
            if (inMin <= 0 || outMin <= 0) throw new IllegalStateException("Формат аудио недоступен");
            recorder = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(format(AudioFormat.CHANNEL_IN_MONO))
                    .setBufferSizeInBytes(Math.max(inMin, quantum * 8)).build();
            player = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(format(AudioFormat.CHANNEL_OUT_MONO))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(Math.max(outMin, quantum * 6)).build();
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED ||
                player.getState() != AudioTrack.STATE_INITIALIZED)
                throw new IllegalStateException("Android не открыл аудиоустройства");

            if (wav != null) wavSink = sink = new WavSink(wav, rate, quantum * 2);
            final long engine = h;
            final AudioRecord input = recorder;
            final AudioTrack output = player;
            final WavSink recording = sink;
            if (stopping.get()) return;
            recorder.startRecording();
            if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                throw new IllegalStateException("Микрофон не запустился");
            mic = true;
            capture = new Thread(() -> guarded(() -> captureLoop(engine, input, recording)), "MagicVoice-Capture");
            playback = new Thread(() -> monitorLoop(engine, output, recording),
                                  "MagicVoice-Playback");
            capture.start();
            playback.start();
            ready = true;
            awaitWorkers(capture, playback);
        } catch (RuntimeException | LinkageError | IOException e) {
            report(e);
        } finally {
            stopping.set(true);
            awaitWorkers(capture, playback);
            ready = mic = false;
            final AudioRecord openedRecorder = recorder;
            if (openedRecorder != null) {
                cleanup(() -> {
                    if (openedRecorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING)
                        openedRecorder.stop();
                });
                cleanup(openedRecorder::release);
            }
            final AudioTrack openedPlayer = player;
            if (openedPlayer != null) {
                cleanup(() -> {
                    if (openedPlayer.getPlayState() == AudioTrack.PLAYSTATE_PLAYING)
                        openedPlayer.pause();
                });
                cleanup(openedPlayer::release);
            }
            final long openedHandle = h;
            final WavSink openSink = sink;
            if (openedHandle != 0) {
                if (openSink != null && openSink.failure == null)
                    cleanup(() -> drainRecording(openedHandle, openSink));
                cleanup(() -> NativeEngine.destroy(openedHandle));
            }
            if (sink != null) {
                sink.closeAfterPlayback(() -> report(new IllegalStateException("Финализация WAV занимает более 6 с")));
                if (sink.failure == null) savedWav = sink.path;
                else recordingWarning = sink.failure.getMessage();
            }
        }
    }

    private void cleanup(Runnable task) {
        try { task.run(); }
        catch (RuntimeException | LinkageError e) { report(e); }
    }

    private void report(Throwable problem) {
        if (error.compareAndSet(null, problem)) Log.e(TAG, "Audio session failed", problem);
    }

    long wavBytes() {
        final WavSink sink = wavSink;
        return sink == null ? 0 : sink.bytesWritten;
    }

    String failure() {
        final Throwable problem = error.get();
        return problem == null ? null : problem.toString();
    }

    private AudioFormat format(int mask) {
        return new AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
    }

    private void guarded(Runnable body) {
        try { body.run(); }
        catch (RuntimeException | LinkageError e) { report(e); }
        finally { stopping.set(true); }
    }

    private void awaitWorkers(Thread capture, Thread playback) {
        Threading.awaitWorkers(capture, playback, stopping,
                () -> report(new IllegalStateException("Поток аудио не завершился за 6 с; буферы ещё заняты")),
                Threading.STOP_TIMEOUT_NS);
    }

    private void monitorLoop(long h, AudioTrack output, WavSink recording) {
        try { playbackLoop(h, output); }
        catch (RuntimeException | LinkageError problem) {
            report(problem);
            monitorOff.set(true);
            if (recording == null) requestStop();
        } finally {
            if (monitorOff.get()) {
                try { output.pause(); playState = output.getPlayState(); }
                catch (RuntimeException ignored) {}
            }
        }
    }

    private void captureLoop(long h, AudioRecord input, WavSink recording) {
        priority();
        ByteBuffer pcm = buffer(), tap = tapBuffer();
        int active = -1, count = 0, offset = 0;
        boolean monitorDisabled = false;
        int pending = NativeEngine.OK;
        long cycleStart = System.nanoTime(), lastCapture = cycleStart, dspNanos = 0;
        long nextStats = 0, waitStart = 0;
        while (!stopping.get()) {
            long now = System.nanoTime();
            if (now >= nextStats) {
                final String actual = route(input.getRoutedDevice());
                if (!actual.equals(inputRoute)) Log.i(TAG, "AudioRecord route: " + actual);
                inputRoute = actual;
                inputState = input.getState();
                recordingState = input.getRecordingState();
                mic = recordingState == AudioRecord.RECORDSTATE_RECORDING;
                nextStats = now + 250_000_000;
            }
            if (!monitorDisabled && monitorOff.get()) {
                require(NativeEngine.disableMonitor(h), "Отключение мониторинга");
                monitorDisabled = true;
            }
            final long begin = System.nanoTime();
            if (pending != NativeEngine.OK) {
                pending = pump(h, tap, recording);
                dspNanos += System.nanoTime() - begin;
                if (pending == NativeEngine.WOULD_BLOCK) {
                    ++backpressure;
                    if (waitStart == 0) waitStart = now;
                    if (now - waitStart >= 30_000_000 && recording != null && !monitorDisabled) {
                        report(new IllegalStateException("Мониторинг отстаёт; запись WAV продолжается"));
                        monitorOff.set(true);
                    } else if (now - waitStart >= STALL_NS && recording == null) {
                        throw new IllegalStateException("Очередь мониторинга не освобождается");
                    }
                    LockSupport.parkNanos(RETRY_NS);
                    continue;
                }
                waitStart = 0;
                if (pending == NativeEngine.PENDING) Thread.yield();
                continue;
            }
            final int desired = effect;
            if (desired != active) {
                require(NativeEngine.setEffect(h, desired), "Смена эффекта");
                active = desired;
            }
            if (offset == count) {
                pcm.clear();
                final int bytes = input.read(pcm, pcm.capacity(), AudioRecord.READ_NON_BLOCKING);
                if (bytes == 0) {
                    if (now - lastCapture >= STALL_NS)
                        throw new IllegalStateException("AudioRecord.read: нет кадров в течение 3 с");
                    LockSupport.parkNanos(RETRY_NS);
                    continue;
                }
                if (bytes < 0 || bytes > pcm.capacity() || (bytes & 1) != 0)
                    throw new IllegalStateException("AudioRecord.read: " + PcmOutput.describe(bytes));
                lastCapture = now;
                count = bytes / 2;
                offset = 0;
                capturedFrames += count;
                micRms = rms(pcm, count);
            }
            final long result = NativeEngine.push(h, pcm, offset, count - offset);
            final int status = NativeEngine.status(result), accepted = NativeEngine.frames(result);
            if (status != NativeEngine.OK && status != NativeEngine.WOULD_BLOCK)
                require(status, "Передача PCM");
            offset += accepted;
            acceptedFrames += accepted;
            final long work = System.nanoTime();
            pending = pump(h, tap, recording);
            dspNanos += System.nanoTime() - work;
            if (offset < count && pending == NativeEngine.OK) {
                pending = NativeEngine.PENDING;
                Thread.yield();
            }
            final long elapsed = System.nanoTime() - cycleStart;
            if (elapsed >= 500_000_000) {
                dspPercent = 100.0 * dspNanos / elapsed;
                dspNanos = 0;
                cycleStart = System.nanoTime();
            }
        }
        inputLoss += count - offset;
    }

    private ByteBuffer tapBuffer() {
        return ByteBuffer.allocateDirect(2*TAP_FRAMES).order(ByteOrder.nativeOrder());
    }

    private static double rms(ByteBuffer pcm, int frames) {
        long sum = 0;
        for (int i = 0; i < frames; ++i) {
            final int sample = pcm.getShort(i * 2);
            sum += (long)sample * sample;
        }
        return Math.sqrt((double)sum / frames);
    }

    private int pump(long h, ByteBuffer tap, WavSink recording) {
        for (int i = 0; i < DSP_SLICES; ++i) {
            final long result = NativeEngine.processTap(h, tap, TAP_FRAMES);
            final int count = NativeEngine.frames(result);
            if (count > 0) {
                processedFrames += count;
                outputRms = rms(tap, count);
                if (recording != null && !recording.offer(tap, 2*count)) wavLoss += count;
            }
            final int status = NativeEngine.status(result);
            if (status == NativeEngine.OK || status == NativeEngine.WOULD_BLOCK) return status;
            if (status != NativeEngine.PENDING) require(status, "Обработка PCM");
        }
        return NativeEngine.PENDING;
    }

    private void drainRecording(long h, WavSink recording) {
        if (acceptedFrames == 0) return;
        require(NativeEngine.disableMonitor(h), "Отключение мониторинга");
        require(NativeEngine.finish(h), "Дренирование записи");
        ByteBuffer tap = tapBuffer();
        for (int i = 0; i < 128; ++i) {
            if (pump(h, tap, recording) == NativeEngine.OK) return;
            Thread.yield();
        }
        throw new IllegalStateException("Дренирование записи превысило лимит");
    }

    private static String route(AudioDeviceInfo device) {
        if (device == null) return "не назначен";
        String type;
        switch (device.getType()) {
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: type = "встроенный микрофон"; break;
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: type = "динамик"; break;
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: type = "разговорный динамик"; break;
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: type = "Bluetooth A2DP"; break;
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: type = "Bluetooth SCO"; break;
            case AudioDeviceInfo.TYPE_BLE_HEADSET: type = "Bluetooth LE headset"; break;
            case AudioDeviceInfo.TYPE_BLE_SPEAKER: type = "Bluetooth LE speaker"; break;
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: type = "проводная гарнитура"; break;
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: type = "проводные наушники"; break;
            case AudioDeviceInfo.TYPE_USB_HEADSET: type = "USB-гарнитура"; break;
            default: type = "тип " + device.getType();
        }
        return type + " #" + device.getId();
    }

    private void playbackLoop(long h, AudioTrack output) {
        priority();
        ByteBuffer pcm = buffer();
        long[] stats = new long[4];
        long written = 0, previousHead = 0, played = 0;
        long nextStats = 0, lastHeadProgress = System.nanoTime();
        float appliedVolume = -1;
        final int threshold = Build.VERSION.SDK_INT >= 31 ? output.getStartThresholdInFrames() : -1;
        Log.i(TAG, "Playback " + rate + " Hz; buffer=" + output.getBufferSizeInFrames()
                + " frames; startThreshold=" + threshold + "; quantum=" + quantum);
        final PcmOutput.Writer writer =
                (block, size) -> output.write(block, size, AudioTrack.WRITE_NON_BLOCKING);
        final BooleanSupplier stopRequested = () -> stopping.get() || monitorOff.get();
        try {
            output.play();
            while (!stopRequested.getAsBoolean()) {
                final long raw = Integer.toUnsignedLong(output.getPlaybackHeadPosition());
                final long delta = (raw - previousHead) & 0xffff_ffffL;
                if (delta > 0 && delta <= 0x7fff_ffffL) {
                    played = Math.min(written, played + delta);
                    playedFrames = played;
                    lastHeadProgress = System.nanoTime();
                }
                previousHead = raw;
                final long queued = written - played;
                final long now = System.nanoTime();
                if (queued > 0 && now - lastHeadProgress >= STALL_NS)
                    throw new IllegalStateException("AudioTrack: позиция не меняется 3 с; queued="
                            + queued + ", threshold=" + threshold);
                if (now >= nextStats) {
                    readStats(h, output, stats);
                    latencyEstimateMs = reserveMs + 1000.0 * queued / rate;
                    nextStats = now + 250_000_000L;
                }
                final float level = volume;
                if (level != appliedVolume) {
                    require(output.setVolume(level), "Громкость AudioTrack");
                    appliedVolume = level;
                }
                // The sink sets the pace. A software cap below AudioTrack's
                // start threshold prevents the playback head from moving at all.
                pcm.clear();
                final long result = NativeEngine.render(h, pcm, quantum);
                final int status = NativeEngine.status(result);
                if (status != NativeEngine.OK && status != NativeEngine.UNDERRUN)
                    require(status, "Чтение PCM");
                try {
                    PcmOutput.write(pcm, writer, stopRequested, STALL_NS);
                } finally {
                    final int accepted = pcm.position();
                    written += accepted / 2;
                    submittedFrames = written;
                }
            }
        } finally {
            try { readStats(h, output, stats); }
            catch (RuntimeException | LinkageError problem) { report(problem); }
        }
    }

    private void readStats(long h, AudioTrack output, long[] stats) {
        if (NativeEngine.stats(h, stats) == NativeEngine.OK) {
            dspUnderrun = stats[0];
            overflow = stats[1];
        }
        trackUnderrun = output.getUnderrunCount();
        final String actual = route(output.getRoutedDevice());
        if (!actual.equals(outputRoute)) Log.i(TAG, "AudioTrack route: " + actual);
        outputRoute = actual;
        outputState = output.getState();
        playState = output.getPlayState();
    }

    private ByteBuffer buffer() {
        return ByteBuffer.allocateDirect(quantum * 2).order(ByteOrder.nativeOrder());
    }

    private static void priority() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO); }
        catch (SecurityException ignored) {}
    }

    private static void require(int status, String operation) {
        if (status != NativeEngine.OK) throw new IllegalStateException(operation + ": " + status);
    }

}
