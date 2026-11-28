package dev.magicvoice.local;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

public final class OverlayEngineSmoke {
    static void expect(boolean value, String msg) { if (!value) throw new AssertionError(msg); }
    static void gate() throws Exception {
        SessionGate<Object> gate = new SessionGate<>();
        for (int run=0;run<32;run++) {
            AtomicInteger owners=new AtomicInteger();
            CountDownLatch begin=new CountDownLatch(1);
            Thread[] threads=new Thread[8];
            for(int i=0;i<threads.length;i++) {
                threads[i]=new Thread(() -> {
                    try { begin.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    if(gate.acquire(new Object())) owners.incrementAndGet();
                });
                threads[i].start();
            }
            begin.countDown();
            for(Thread thread:threads) thread.join(1000);
            for(Thread thread:threads) expect(!thread.isAlive(),"gate timeout");
            Object lease=gate.get();
            expect(owners.get()==1 && !gate.acquire(new Object()),"only one session including stopping");
            expect(!gate.release(new Object()) && gate.release(lease),"release actual owner only");
        }
        System.out.println("32 rounds, eight contenders: one session lease per round");
    }

    static ByteBuffer pcm(int frames) { return ByteBuffer.allocateDirect(2*frames).order(ByteOrder.nativeOrder()); }
    static short sample(int frame) {
        return (short)Math.round(11000*Math.sin(2*Math.PI*frame*220/16000));
    }
    static void pump(long h, ByteBuffer out, ArrayList<Short> result) {
        for (int count=0;count<64;count++) {
            long transfer=NativeEngine.processTap(h,out,out.capacity()/2);
            int status=NativeEngine.status(transfer);
            expect(status==NativeEngine.OK || status==NativeEngine.PENDING,"native DSP status "+status);
            for(int i=0;i<NativeEngine.frames(transfer);i++) result.add(out.getShort(i*2));
            if(status==NativeEngine.OK) return;
        }
        throw new AssertionError("pump limit");
    }

    static void effects() {
        long h=NativeEngine.create(16000,6000);
        expect(h!=0,"handle");
        try {
            expect(NativeEngine.warmUp(h)==0 && NativeEngine.start(h,0,0)==0 &&
                   NativeEngine.disableMonitor(h)==0,"start tap");
            ByteBuffer src=pcm(320), dst=pcm(2048);
            ArrayList<Short> rendered=new ArrayList<>();
            final int frames=16000;
            for(int effect : new int[]{0,1,2,3}) {
                expect(NativeEngine.setEffect(h,effect)==0,"setEffect "+effect);
                for(int f=0;f<frames;f+=320){
                    for(int i=0;i<320;i++) src.putShort(i*2,sample(f+i));
                    expect(NativeEngine.frames(NativeEngine.push(h,src,0,320))==320,"input");
                    pump(h,dst,rendered);
                }
            }
            expect(NativeEngine.finish(h)==0,"finish");
            pump(h,dst,rendered);
            expect(rendered.size()==4*frames,"all output frames");
            for(int i=0;i<frames;i++) expect(rendered.get(i)==sample(i),"Original");
            int[] expected={0,165,294,139};
            for(int e=1;e<=3;e++){
                int crossings=0;
                final int quarter=frames/4, start=e*frames+quarter;
                for(int i=start+1;i<start+2*quarter;i++)
                    if(rendered.get(i-1)<=0 && rendered.get(i)>0) crossings++;
                expect(Math.abs(crossings*2-expected[e])<=expected[e]*0.11,
                        "effect "+e+" frequency "+crossings*2);
                System.out.println("effect "+e+" sign crossings/s = "+crossings*2);
            }
            System.out.println("Original bit-exact; Bass/High/Demon switched on one native handle");
        } finally { NativeEngine.destroy(h); }
    }
    public static void main(String[] args) throws Exception { gate(); effects(); }
}
