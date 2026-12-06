package tictactoe;

import java.util.*;

/** Sliding-window rate limiter keyed by an arbitrary string (e.g. "login|1.2.3.4"). */
public final class RateLimiter {
    private final Map<String, ArrayDeque<Long>> hits = new HashMap<>();
    private long lastSweep = System.currentTimeMillis();

    public synchronized boolean allow(String key, int limit, long windowMs) {
        long now = System.currentTimeMillis();
        if (now - lastSweep > 60_000) sweep(now);
        ArrayDeque<Long> q = hits.computeIfAbsent(key, k -> new ArrayDeque<>());
        while (!q.isEmpty() && now - q.peekFirst() > windowMs) q.pollFirst();
        if (q.size() >= limit) return false;
        q.addLast(now);
        return true;
    }

    private void sweep(long now) {
        lastSweep = now;
        hits.values().removeIf(q -> q.isEmpty() || now - q.peekLast() > 3_600_000);
    }
}
