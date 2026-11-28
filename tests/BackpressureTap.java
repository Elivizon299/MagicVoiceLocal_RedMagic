package dev.magicvoice.local;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.locks.LockSupport;

public final class BackpressureTap {
    static final int BLOCK=480, RATE=48000;
    static short[] speech;
    static void require(boolean pass,String label) { if (!pass) throw new AssertionError(label); }
    static ByteBuffer buf(int samples) {
        return ByteBuffer.allocateDirect(samples*2).order(ByteOrder.nativeOrder());
    }
    static short value(int frame) { return speech==null ? (short)(frame * 31 % 20011 - 10005) : speech[frame%speech.length]; }

    static void feed(long h, ByteBuffer input, int first) {
        for(int i=0;i<BLOCK;i++) input.putShort(i*2,value(first+i));
        long transfer=NativeEngine.push(h,input,0,BLOCK);
        require(NativeEngine.status(transfer)==0 && NativeEngine.frames(transfer)==BLOCK,"push");
    }

    static void verify(ByteBuffer pcm,int n,int first) {
        for(int i=0;i<n;i++) require(pcm.getShort(i*2)==value(first+i),"PCM order");
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 1) {
            byte[] recorded = java.nio.file.Files.readAllBytes(new File(args[1]).toPath());
            require(recorded.length>0 && recorded.length%2==0,"recorded PCM format");
            speech=new short[recorded.length/2];
            ByteBuffer.wrap(recorded).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(speech);
            System.out.println("input fixture: actual previously recorded PCM; loop length=" + speech.length);
        }
        final long h=NativeEngine.create(RATE,0);
        require(h!=0 && NativeEngine.start(h,0,0)==0,"start");
        final ByteBuffer input=buf(BLOCK), tap=buf(2048), out=buf(2048);
        int counted=0, got=0;
        try {
            for (int block=0;block<35;block++) {
                feed(h,input,block*BLOCK);
                final long result=NativeEngine.processTap(h,tap,2048);
                require(NativeEngine.status(result)==(block==34 ? NativeEngine.WOULD_BLOCK : NativeEngine.OK),"backpressure status");
                final int frames=NativeEngine.frames(result);
                require(frames==BLOCK,"tap block");
                verify(tap,frames,counted);
                counted+=frames;
            }
            for(int i=0;i<8;i++) {
                final long retry=NativeEngine.processTap(h,tap,2048);
                require(NativeEngine.status(retry)==NativeEngine.WOULD_BLOCK &&
                        NativeEngine.frames(retry)==0,"retry must not duplicate the tap");
            }
            final long first=NativeEngine.render(h,out,2048);
            require(NativeEngine.frames(first)==2048,"release ring capacity");
            verify(out,2048,0);
            got=2048;
            final long retry=NativeEngine.processTap(h,tap,2048);
            require(NativeEngine.status(retry)==NativeEngine.OK && NativeEngine.frames(retry)==0,
                    "flush retained tail without tap duplication");
            while (got<counted) {
                final int frames=Math.min(2048,counted-got);
                final long render=NativeEngine.render(h,out,frames);
                require(NativeEngine.status(render)==0 && NativeEngine.frames(render)==frames,"full playback after retry");
                verify(out,frames,got);
                got+=frames;
            }
            long[] stats=new long[4];
            require(NativeEngine.stats(h,stats)==0 && stats[1]==0,"no lost monitor frames");
            System.out.println("retention passed: rendered "+got+" distinct frames, 8 blocked retries, overflow=0");
            require(NativeEngine.disableMonitor(h)==0,"disable monitor");
            WavSink wav=new WavSink(new File(args[0]),RATE,4096);
            final long begin=System.nanoTime();
            try {
                for(int block=0;block<1010;block++) {
                    long remaining;
                    while((remaining=begin+10_000_000L*block-System.nanoTime())>0) LockSupport.parkNanos(remaining);
                    feed(h,input,counted);
                    long result=NativeEngine.processTap(h,tap,2048);
                    require(NativeEngine.status(result)==0 && NativeEngine.frames(result)==BLOCK,"recording without render");
                    verify(tap,BLOCK,counted);
                    require(wav.offer(tap,BLOCK*2),"WAV offer");
                    counted+=BLOCK;
                }
                require(NativeEngine.finish(h)==0,"finish");
                require(NativeEngine.status(NativeEngine.processTap(h,tap,2048))==0,"drain");
            } finally { wav.closeAfterPlayback(); }
            require(wav.failure==null && wav.bytesWritten==969600,"WAV bytes");
            try(RandomAccessFile f=new RandomAccessFile(wav.path,"r")){
                f.seek(44);
                for(int i=0;i<484800;i++)
                    require(Short.reverseBytes(f.readShort())==value(got+i),"WAV PCM");
            }
            System.out.printf("recording independent of monitor: %d bytes, %.3f s elapsed, bit-exact%n",
                    wav.bytesWritten,(System.nanoTime()-begin)/1e9);
        } finally { NativeEngine.destroy(h); }
    }
}
