package dev.denver.dressroomadvanced;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * Thread-safe, bounded, epoch-guarded cache for widget preferences IPC reads.
 *
 * <p>Prevents blocking main-thread {@code ContentResolver.call} round-trips while
 * guaranteeing that an in-flight background read from an older epoch can never
 * overwrite a newer commit or {@code ContentObserver} invalidation.
 */
final class WidgetPreferencesCache<T> {
    interface Clock {
        long nowMs();
    }

    private static final class Entry<V> {
        final V value;
        final long storedAtMs;

        Entry(V value, long storedAtMs) {
            this.value = value;
            this.storedAtMs = storedAtMs;
        }
    }

    private final int maxEntries;
    private final long ttlMs;
    private final Clock clock;
    private final Object lock = new Object();
    private final LinkedHashMap<String, Entry<T>> entries;
    private final Set<String> inFlight = new HashSet<>();
    private long epoch = 0L;
    private long hits = 0L;
    private long misses = 0L;
    private long staleRejects = 0L;
    private long dedupSkips = 0L;

    WidgetPreferencesCache(int maxEntries, long ttlMs) {
        this(maxEntries, ttlMs, () -> System.nanoTime() / 1_000_000L);
    }

    WidgetPreferencesCache(int maxEntries, long ttlMs, Clock clock) {
        if (maxEntries <= 0) throw new IllegalArgumentException("maxEntries must be > 0");
        if (ttlMs < 0L) throw new IllegalArgumentException("ttlMs must be >= 0");
        this.maxEntries = maxEntries;
        this.ttlMs = ttlMs;
        this.clock = clock;
        this.entries = new LinkedHashMap<>(Math.min(maxEntries, 16), 0.75f, true);
    }

    /** Returns the cached value for {@code key}, or {@code null} on miss. */
    T get(String key) {
        if (key == null) return null;
        synchronized (lock) {
            Entry<T> entry = entries.get(key);
            if (entry == null) {
                misses++;
                return null;
            }
            hits++;
            return entry.value;
        }
    }

    /** Returns {@code true} if {@code key} is cached and within {@code ttlMs}. */
    boolean isFresh(String key) {
        if (key == null) return false;
        long now = clock.nowMs();
        synchronized (lock) {
            Entry<T> entry = entries.get(key);
            if (entry == null) return false;
            return ttlMs == 0L || (now - entry.storedAtMs) < ttlMs;
        }
    }

    /** Captures the current invalidation epoch before starting an IPC read. */
    long beginRead() {
        synchronized (lock) {
            return epoch;
        }
    }

    /**
     * Marks {@code key} as currently fetching (single-flight deduplication).
     * Returns {@code true} if the caller owns the fetch, or {@code false} if a
     * fetch for {@code key} is already in flight.
     */
    boolean tryStartFetch(String key) {
        if (key == null) return false;
        synchronized (lock) {
            if (!inFlight.add(key)) {
                dedupSkips++;
                return false;
            }
            return true;
        }
    }

    /**
     * Submits one fetch per key. The executor must signal saturation by throwing
     * RejectedExecutionException, never silently discard or run work on the caller.
     */
    boolean submitFetch(String key, Executor executor, Runnable fetch) {
        if (!tryStartFetch(key)) return false;
        try {
            executor.execute(() -> {
                try {
                    fetch.run();
                } finally {
                    finishFetch(key);
                }
            });
            return true;
        } catch (RejectedExecutionException unavailable) {
            finishFetch(key);
            return false;
        }
    }

    /**
     * Checks the epoch on the receiving thread, not just when the IPC result was
     * received. Invalidation can happen while the delivery waits on the UI queue.
     */
    void deliverIfCurrent(T value, long readEpoch, Consumer<T> deliver) {
        if (value == null || deliver == null) return;
        synchronized (lock) {
            if (readEpoch != epoch) return;
        }
        // Do not hold the cache lock while running UI code.
        deliver.accept(value);
    }

    /** Releases single-flight ownership for {@code key}. */
    void finishFetch(String key) {
        if (key == null) return;
        synchronized (lock) {
            inFlight.remove(key);
        }
    }

    /**
     * Stores {@code value} only if no invalidation occurred since {@code readEpoch}
     * and {@code value} is non-null (transient failures are never cached).
     *
     * @return {@code true} if the value was stored, {@code false} if rejected as stale or null
     */
    boolean putIfCurrent(String key, T value, long readEpoch) {
        if (key == null || value == null) return false;
        long now = clock.nowMs();
        synchronized (lock) {
            if (readEpoch != epoch) {
                staleRejects++;
                return false;
            }
            entries.put(key, new Entry<>(value, now));
            evictIfNeededLocked();
            return true;
        }
    }

    /** Invalidates a single key and bumps the epoch so stale in-flight reads cannot restore it. */
    void invalidateKey(String key) {
        synchronized (lock) {
            epoch++;
            if (key != null) entries.remove(key);
        }
    }

    /** Invalidates all entries and bumps the epoch so all in-flight reads are discarded on arrival. */
    void invalidateAll() {
        synchronized (lock) {
            epoch++;
            entries.clear();
        }
    }

    int size() {
        synchronized (lock) {
            return entries.size();
        }
    }

    long hits() {
        synchronized (lock) {
            return hits;
        }
    }

    long misses() {
        synchronized (lock) {
            return misses;
        }
    }

    long staleRejects() {
        synchronized (lock) {
            return staleRejects;
        }
    }

    long dedupSkips() {
        synchronized (lock) {
            return dedupSkips;
        }
    }

    long currentEpoch() {
        synchronized (lock) {
            return epoch;
        }
    }

    private void evictIfNeededLocked() {
        Iterator<Map.Entry<String, Entry<T>>> it = entries.entrySet().iterator();
        while (entries.size() > maxEntries && it.hasNext()) {
            it.next();
            it.remove();
        }
    }
}
