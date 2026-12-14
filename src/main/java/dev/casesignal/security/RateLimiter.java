package dev.casesignal.security;

import java.time.Clock;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Objects;

/**
 * Bounded fixed-window limits; used before password hashing and expensive HTTP work.
 *
 * <p>At most {@code maxKeys} windows are tracked. Entries are kept in window-start order, so
 * expired windows are dropped from the head in amortised constant time. When the table is full of
 * live windows the oldest window is evicted rather than refusing every new client. That eviction
 * can reset the counter of the oldest key early; per-account lockout in {@link AuthStore} is the
 * defence that does not depend on this table.
 */
public final class RateLimiter {
    private record Window(long start, long length, int count) {
        boolean expired(long now) { return now < start || now - start >= length; }
    }
    private final LinkedHashMap<String, Window> windows = new LinkedHashMap<>();
    private final Clock clock;
    private final int maxKeys;

    public RateLimiter(Clock clock, int maxKeys) {
        this.clock = Objects.requireNonNull(clock);
        if (maxKeys < 1) throw new IllegalArgumentException("maxKeys must be positive");
        this.maxKeys = maxKeys;
    }

    public synchronized boolean allow(String key, int limit, long windowMillis) {
        Objects.requireNonNull(key);
        if (limit < 1 || windowMillis < 1) throw new IllegalArgumentException("limit and window must be positive");
        long now = clock.millis();
        Window current = windows.get(key);
        if (current != null && !current.expired(now)) {
            if (current.count() >= limit) return false;
            windows.put(key, new Window(current.start(), current.length(), current.count() + 1)); // keeps its position
            return true;
        }
        if (current != null) windows.remove(key);
        Iterator<Window> oldest = windows.values().iterator();
        while (oldest.hasNext() && oldest.next().expired(now)) oldest.remove();
        Iterator<String> evict = windows.keySet().iterator();
        while (windows.size() >= maxKeys && evict.hasNext()) { evict.next(); evict.remove(); }
        windows.put(key, new Window(now, windowMillis, 1));
        return true;
    }

    synchronized int trackedKeys() { return windows.size(); }
}
