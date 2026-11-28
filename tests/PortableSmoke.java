package dev.magicvoice.local;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;

public final class PortableSmoke {
    private static void require(boolean condition, String note) {
        if (!condition) throw new AssertionError(note);
    }
    public static void main(String[] args) throws Exception {
        require(NativeEngine.create(44100, 0) == 0, "reject unsupported rate");
        for (int rate : new int[]{16000, 48000}) {
            long h = NativeEngine.create(rate, 9000);
            require(h != 0, "create");
            try {
                require(NativeEngine.warmUp(h) == 0 && NativeEngine.start(h, 0, 2) == 0, "start");
                ByteBuffer in = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder());
                ByteBuffer out = ByteBuffer.allocateDirect(12).order(ByteOrder.nativeOrder());
                in.putShort(0, Short.MIN_VALUE).putShort(2, Short.MAX_VALUE)
                    .putShort(4, (short)123).putShort(6, (short)-456);
                require(NativeEngine.status(NativeEngine.push(h, ByteBuffer.allocate(8), 0, 4)) == 1,
                        "reject heap buffer");
                require(NativeEngine.status(NativeEngine.push(h, in, 3, 2)) == 1,
                        "reject range overflow");
                require(NativeEngine.frames(NativeEngine.push(h, in, 0, 4)) == 4, "push");
                require(NativeEngine.process(h) == 0, "process");
                require(NativeEngine.frames(NativeEngine.render(h, out, 6)) == 4, "render");
                require(out.getShort(0) == 0 && out.getShort(2) == 0, "preroll");
                for (int i = 0; i < 4; i++)
                    require(out.getShort((i+2)*2) == in.getShort(i*2), "bit-exact original");
                require(NativeEngine.status(NativeEngine.render(h, out, 6)) == 6, "underrun");
                long[] stats = new long[4];
                require(NativeEngine.stats(h, stats) == 0 && stats[0] == 6 && stats[3] == 2,
                        "stats");
                for (int effect = 1; effect <= 3; effect++) {
                    require(NativeEngine.setEffect(h, effect) == 0, "switch");
                    int result;
                    do { result = NativeEngine.process(h); } while (result == NativeEngine.PENDING);
                    require(result == NativeEngine.OK, "process switch");
                }
            } finally { NativeEngine.destroy(h); }
        }

        File path = File.createTempFile("test-wav-", ".wav", new File("."));
        try {
            WavSink writer = new WavSink(path, 16000, 4);
            ByteBuffer pcm = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder());
            pcm.putShort(0, (short)1).putShort(2, (short)-2);
            require(writer.offer(pcm) && writer.offer(pcm), "queue WAV");
            writer.closeAfterPlayback();
            require(writer.failure == null, "write WAV");
            try (RandomAccessFile wav = new RandomAccessFile(path, "r")) {
                require(wav.length() == 52, "WAV file length");
                require(wav.readInt() == 0x52494646, "RIFF");
                wav.seek(40);
                require(Integer.reverseBytes(wav.readInt()) == 8, "data length");
                require(wav.readInt() == 0x0100feff && wav.readInt() == 0x0100feff, "WAV PCM");
            }
        } finally { Files.deleteIfExists(path.toPath()); }
        System.out.println("Portable JNI/PCM/WAV smoke PASS at 16000 and 48000 Hz");
    }
}
