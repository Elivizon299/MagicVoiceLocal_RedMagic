package dev.magicvoice.local;

import java.nio.ByteBuffer;

final class NativeEngine {
    static final int OK = 0, WOULD_BLOCK = 3, PENDING = 4, UNDERRUN = 6, OVERFLOW = 7;
    static { System.loadLibrary("magicvoice_jni"); }
    private NativeEngine() {}
    static native long create(int rate, int millidb);
    static native int warmUp(long h);
    static native int start(long h, int effect, int reserveFrames);
    static native int setEffect(long h, int effect);
    static native long push(long h, ByteBuffer pcm, int offset, int frames);
    static native int process(long h);
    static native long processTap(long h, ByteBuffer pcm, int frames);
    static native int disableMonitor(long h);
    static native int finish(long h);
    static native long render(long h, ByteBuffer pcm, int frames);
    static native int stats(long h, long[] values);
    static native void destroy(long h);
    static int status(long transfer) { return (int)(transfer >>> 32); }
    static int frames(long transfer) { return (int)transfer; }
}
