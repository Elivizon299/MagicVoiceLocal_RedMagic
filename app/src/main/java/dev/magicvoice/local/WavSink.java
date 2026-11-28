package dev.magicvoice.local;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

final class WavSink {
    private static final int SLOTS = 128;
    private static final long MAX_DATA = 0xffff_ffffL - 36;
    private final byte[][] ring;
    private final int[] lengths = new int[SLOTS];
    volatile long bytesWritten;
    private final AtomicLong published = new AtomicLong();
    private final AtomicLong consumed = new AtomicLong();
    private final RandomAccessFile output;
    private final Thread writer;
    final File path;
    volatile boolean closing;
    volatile IOException failure;

    WavSink(File path, int rate, int blockBytes) throws IOException {
        this.path = path;
        ring = new byte[SLOTS][blockBytes];
        output = new RandomAccessFile(path, "rw");
        try {
            output.setLength(0);
            output.writeBytes("RIFF"); le(36, 4); output.writeBytes("WAVEfmt ");
            le(16, 4); le(1, 2); le(1, 2); le(rate, 4);
            le(rate * 2L, 4); le(2, 2); le(16, 2); output.writeBytes("data"); le(0, 4);
            writer = new Thread(this::writeLoop, "MagicVoice-WAV");
            writer.start();
        } catch (IOException | RuntimeException | Error e) {
            output.close();
            throw e;
        }
    }

    boolean offer(ByteBuffer source) { return offer(source, source.limit()); }

    boolean offer(ByteBuffer source, int count) {
        if (count <= 0 || (count & 1) != 0 || count > source.limit() ||
            count > ring[0].length || closing) return false;
        final long w = published.get();
        if (failure != null || w - consumed.get() >= SLOTS) return false;
        byte[] slot = ring[(int)(w % SLOTS)];
        for (int i = 0; i < count; i++) slot[i] = source.get(i);
        lengths[(int)(w % SLOTS)] = count;
        published.lazySet(w + 1);
        LockSupport.unpark(writer);
        return true;
    }

    private void writeLoop() {
        long length = 0;
        try {
            for (long r = 0;;) {
                if (r == published.get()) {
                    if (closing) break;
                    LockSupport.parkNanos(3_000_000);
                    continue;
                }
                byte[] slot = ring[(int)(r % SLOTS)];
                int count = lengths[(int)(r % SLOTS)];
                if (length + count > MAX_DATA) throw new IOException("Достигнут лимит RIFF/WAV");
                output.write(slot, 0, count);
                length += count;
                bytesWritten = length;
                consumed.lazySet(++r);
            }
        } catch (IOException e) {
            failure = e;
        } finally {
            try {
                output.setLength(44 + length);
                output.seek(4); le(36 + length, 4);
                output.seek(40); le(length, 4);
            } catch (IOException e) { failure = e; }
            try { output.close(); } catch (IOException e) { failure = e; }
        }
    }

    private void le(long value, int bytes) throws IOException {
        for (int i = 0; i < bytes; i++) output.write((int)(value >>> (8 * i)) & 255);
    }

    void closeAfterPlayback() { closeAfterPlayback(() -> {}); }

    void closeAfterPlayback(Runnable onTimeout) {
        closing = true;
        LockSupport.unpark(writer);
        Threading.awaitWorkers(writer, null, new java.util.concurrent.atomic.AtomicBoolean(true),
                               onTimeout, Threading.STOP_TIMEOUT_NS);
    }
}
