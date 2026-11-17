package internal.gateway;

import java.util.concurrent.*;

/** Checked interruption boundary for a waiting Kof tunnel poll. */
public final class PollSignal {
    private final Semaphore signal = new Semaphore(0);
    public void wake() { signal.release(); }
    public boolean await(long deadlineNanos) {
        try { signal.tryAcquire(Math.max(0, deadlineNanos-System.nanoTime()), TimeUnit.NANOSECONDS); return true; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
    }
}
