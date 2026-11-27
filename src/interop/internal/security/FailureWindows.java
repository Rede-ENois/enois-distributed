package internal.security;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/** Rolling in-memory request counts, called under the native Data Access lock. */
public final class FailureWindows {
    private final long windowMillis;
    private final Map<String, ArrayDeque<Long>> failures = new HashMap<>();
    private long sweptAt;

    public FailureWindows() { this(60_000); }

    public FailureWindows(long windowMillis) { this.windowMillis = windowMillis; }

    public int count(String key, long now) {
        var window = failures.get(key);
        if (window == null) return 0;
        expire(window, now);
        if (window.isEmpty()) failures.remove(key);
        return window.size();
    }

    public void record(String key, long now) {
        if (failures.isEmpty() || now - sweptAt >= windowMillis) {
            failures.values().removeIf(window -> {
                expire(window, now);
                return window.isEmpty();
            });
            sweptAt = now;
        }
        var window = failures.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        expire(window, now);
        window.addLast(now);
    }

    public void clear(String key) { failures.remove(key); }

    private void expire(ArrayDeque<Long> window, long now) {
        while (!window.isEmpty() && now - window.getFirst() > windowMillis) window.removeFirst();
    }
}
