package dev.magicvoice.local;

import java.util.concurrent.atomic.AtomicBoolean;

final class Threading {
    static final long STOP_TIMEOUT_NS = 6_000_000_000L;
    private Threading() {}

    static void join(Thread thread) {
        awaitWorkers(thread, null, new AtomicBoolean(true), () -> {}, STOP_TIMEOUT_NS);
    }

    static void awaitWorkers(Thread first, Thread second, AtomicBoolean stopping,
                             Runnable onTimeout, long timeoutNs) {
        boolean interrupted = false, notified = false;
        long waitingSince = 0;
        while ((first != null && first.isAlive()) || (second != null && second.isAlive())) {
            if (stopping.get()) {
                if (waitingSince == 0) waitingSince = System.nanoTime();
                if (!notified && System.nanoTime() - waitingSince >= timeoutNs) {
                    notified = true;
                    onTimeout.run();
                    if (first != null) first.interrupt();
                    if (second != null) second.interrupt();
                }
            }
            try {
                if (first != null) first.join(25);
                if (second != null) second.join(25);
            } catch (InterruptedException e) {
                interrupted = true;
                stopping.set(true);
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
