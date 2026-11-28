package dev.magicvoice.local;

/** Keeps the lease until the owning worker actually finishes. */
final class SessionGate<T> {
    private T active;
    synchronized boolean acquire(T candidate) {
        if (candidate == null || active != null) return false;
        active = candidate;
        return true;
    }
    synchronized T get() { return active; }
    synchronized boolean release(T candidate) {
        if (active != candidate || candidate == null) return false;
        active = null;
        return true;
    }
}
