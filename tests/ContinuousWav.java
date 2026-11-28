package dev.magicvoice.local;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.locks.LockSupport;

public final class ContinuousWav {
    private static final int RATE=48000, BLOCK=480, BLOCKS=1020, THRESHOLD=1440;
    static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static final class TrackModel implements PcmOutput.Writer {
        int bytes, calls, empty, shortWrites;
        boolean started;
        public int write(ByteBuffer buffer, int requested) {
            if ((++calls % 19) == 0) { empty++; return 0; }
            int length = Math.min(requested, 200);
            if (length < requested) shortWrites++;
            buffer.position(buffer.position()+length);
            bytes += length;
            if (bytes / 2 >= THRESHOLD) started = true;
            return length;
        }
    }

    private static void errors() {
        ByteBuffer pcm = ByteBuffer.allocateDirect(16);
        for (int code : new int[]{-1,-2,-3,-6,1,18}) {
            pcm.clear();
            try {
                PcmOutput.write(pcm,(b,n)->code,()->false,50_000_000L);
                throw new AssertionError("accepted invalid write");
            } catch (IllegalStateException expected) {
                check(expected.getMessage().contains("(" + code + ")"), "numeric error");
            }
            check(pcm.position()==0, "invalid result advanced");
        }
        try {
            PcmOutput.write(pcm,(b,n)->0,()->false,5_000_000L);
            throw new AssertionError("stalled write did not time out");
        } catch (IllegalStateException expected) {
            check(expected.getMessage().contains("прогресса"), "stalled write");
        }
        PcmOutput.write(pcm,(b,n)->{throw new AssertionError("write after stop");},()->true,1);
    }

    public static void main(String[] args) throws Exception {
        int oldQueued=0, oldHead=0;
        for (int i=0;i<100;i++) {
            if (oldQueued-oldHead < 2*BLOCK) oldQueued+=BLOCK;
            if (oldQueued>=THRESHOLD) oldHead+=BLOCK;
        }
        check(oldQueued==960 && oldHead==0,"old cap reproduces stall");
        System.out.println("old-cap: queued=" + oldQueued + " head=" + oldHead
                + " bytes=" + (oldQueued*2) + " threshold=" + THRESHOLD);
        errors();
        long handle=NativeEngine.create(RATE,9000);
        check(handle!=0,"JNI create");
        check(NativeEngine.warmUp(handle)==0 && NativeEngine.start(handle,0,0)==0,"JNI start");
        TrackModel track=new TrackModel();
        ByteBuffer input=ByteBuffer.allocateDirect(2*BLOCK).order(ByteOrder.nativeOrder());
        ByteBuffer output=ByteBuffer.allocateDirect(2*BLOCK).order(ByteOrder.nativeOrder());
        File path=new File(args[0]);
        WavSink sink=new WavSink(path,RATE,2*BLOCK);
        long begin=System.nanoTime();
        try {
            for (int block=0;block<BLOCKS;block++) {
                long deadline=begin+10_000_000L*block;
                long wait;
                while ((wait=deadline-System.nanoTime())>0) LockSupport.parkNanos(wait);
                for(int i=0;i<BLOCK;i++)input.putShort(2*i,sample(block*BLOCK+i));
                long transfer=NativeEngine.push(handle,input,0,BLOCK);
                check(NativeEngine.status(transfer)==0 && NativeEngine.frames(transfer)==BLOCK,"JNI push");
                int code;
                do { code=NativeEngine.process(handle); } while (code==NativeEngine.PENDING);
                check(code==0,"DSP process");
                transfer=NativeEngine.render(handle,output,BLOCK);
                check(NativeEngine.status(transfer)==0 && NativeEngine.frames(transfer)==BLOCK,"bridge render");
                output.clear();
                PcmOutput.write(output,track,()->false,50_000_000L);
                check(output.position()==2*BLOCK && sink.offer(output,output.position()),"WAV queue");
            }
            check(track.started && track.empty>0 && track.shortWrites>0,"threshold and short transfers");
        } finally {
            sink.closeAfterPlayback();
            NativeEngine.destroy(handle);
        }
        double elapsed=(System.nanoTime()-begin)/1e9;
        check(elapsed>=10 && sink.failure==null && sink.bytesWritten==2L*BLOCK*BLOCKS,"duration/data length");
        try (RandomAccessFile file=new RandomAccessFile(path,"r")) {
            check(file.length()==44+sink.bytesWritten,"RIFF total length");
            file.seek(40);
            check(Integer.reverseBytes(file.readInt())==sink.bytesWritten,"RIFF data length");
            for(int i=0;i<BLOCK*BLOCKS;i++)
                check(Short.reverseBytes(file.readShort())==sample(i),"PCM bit mismatch");
        }
        System.out.printf("continuous WAV PASS: wall=%.3f s, frames=%d bytes=%d short=%d zero=%d%n",
                elapsed,BLOCK*BLOCKS,sink.bytesWritten,track.shortWrites,track.empty);
    }
    private static short sample(int index) { return (short)(index*47%20001-10000); }
}
