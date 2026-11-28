package dev.magicvoice.local;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class WorkerStopSmoke {
    public static void main(String[] args) throws Exception {
        AtomicBoolean stop = new AtomicBoolean(true), exited = new AtomicBoolean();
        AtomicInteger alerts = new AtomicInteger();
        CountDownLatch running = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            running.countDown();
            try { Thread.sleep(5000); } catch (InterruptedException expected) {}
            exited.set(true);
        });
        worker.start();
        running.await();
        Threading.awaitWorkers(worker, null, stop, alerts::incrementAndGet, 10_000_000L);
        if (!exited.get() || worker.isAlive() || alerts.get()!=1)
            throw new AssertionError("join returned before exit or timeout missing");
        Thread done = new Thread(() -> {});
        done.start();
        Threading.awaitWorkers(null, done, stop, ()->{throw new AssertionError();}, 1_000_000_000L);
        System.out.println("worker stop PASS: normal exit, one timeout alert, interrupt, safe join");
    }
}
