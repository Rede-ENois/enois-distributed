package internal.gateway;

import java.util.concurrent.*;

/** Byte-valued completion primitive; the Kof owner supplies deadlines and policy. */
public final class ResponseWait {
    private final CompletableFuture<byte[]> future = new CompletableFuture<>();
    // 1 completed, 0 deadline elapsed, -1 interrupted/cancelled.
    public int await(long deadlineNanos) {
        try { future.get(Math.max(0, deadlineNanos-System.nanoTime()), TimeUnit.NANOSECONDS); return 1; }
        catch (TimeoutException e) { return 0; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return -1; }
        catch (ExecutionException | CancellationException e) { return -1; }
    }
    public byte[] payload() { return future.getNow(new byte[0]); }
    public boolean complete(byte[] payload) { return future.complete(payload); }
    public boolean done() { return future.isDone(); }
    public void cancel() { future.cancel(false); }
}
