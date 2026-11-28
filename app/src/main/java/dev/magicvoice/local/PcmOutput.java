package dev.magicvoice.local;

import java.nio.ByteBuffer;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

final class PcmOutput {
    interface Writer { int write(ByteBuffer pcm, int bytes); }

    private PcmOutput() {}

    static void write(ByteBuffer pcm, Writer writer, BooleanSupplier stopping, long timeoutNs) {
        long lastProgress = System.nanoTime();
        while (pcm.hasRemaining() && !stopping.getAsBoolean()) {
            final int offset = pcm.position();
            final int remaining = pcm.remaining();
            final int n = writer.write(pcm, remaining);
            if (n < 0 || n > remaining || (n & 1) != 0 || pcm.position() != offset + n) {
                pcm.position(offset);
                throw new IllegalStateException("AudioTrack.write: " + describe(n));
            }
            if (n == 0) {
                if (System.nanoTime() - lastProgress >= timeoutNs)
                    throw new IllegalStateException("AudioTrack.write: нет прогресса (буфер не освобождается)");
                LockSupport.parkNanos(1_000_000);
            } else lastProgress = System.nanoTime();
        }
    }

    static String describe(int code) {
        switch (code) {
            case -1: return "ERROR (-1)";
            case -2: return "ERROR_BAD_VALUE (-2)";
            case -3: return "ERROR_INVALID_OPERATION (-3)";
            case -6: return "ERROR_DEAD_OBJECT (-6)";
            default: return "некорректный результат (" + code + ")";
        }
    }
}
