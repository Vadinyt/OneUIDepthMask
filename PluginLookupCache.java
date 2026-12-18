package dev.denver.dressroomadvanced;

import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * ClassLoader-scoped cache for safe reflective lookups and plugin metadata.
 *
 * <p>Uses {@link WeakHashMap} keyed by {@link ClassLoader} so unloaded Samsung
 * plugin classloaders (e.g. LockStar / ClockPack reloads) are reclaimed by GC
 * without leaks, and supports explicit invalidation on reload.
 */
final class PluginLookupCache {
    private static final Object MISSING = new Object();
    private final Object lock = new Object();
    private final WeakHashMap<ClassLoader, ConcurrentHashMap<String, Object>> byLoader =
            new WeakHashMap<>();

    @SuppressWarnings("unchecked")
    <T> T getOrCompute(ClassLoader loader, String key, Supplier<T> supplier) {
        if (loader == null || key == null || supplier == null) return null;
        ConcurrentHashMap<String, Object> bucket;
        synchronized (lock) {
            bucket = byLoader.get(loader);
            if (bucket == null) {
                bucket = new ConcurrentHashMap<>();
                byLoader.put(loader, bucket);
            }
        }
        Object cached = bucket.get(key);
        if (cached != null) {
            return cached == MISSING ? null : (T) cached;
        }
        T computed = supplier.get();
        bucket.putIfAbsent(key, computed == null ? MISSING : computed);
        Object winner = bucket.get(key);
        return winner == MISSING ? null : (T) winner;
    }

    /** Clears all cached entries for a specific plugin classloader. */
    void invalidate(ClassLoader loader) {
        if (loader == null) return;
        synchronized (lock) {
            byLoader.remove(loader);
        }
    }

    /** Clears all cached entries across all classloaders. */
    void invalidateAll() {
        synchronized (lock) {
            byLoader.clear();
        }
    }

    /** Returns the number of tracked classloaders (for diagnostics/tests). */
    int loaderCount() {
        synchronized (lock) {
            return byLoader.size();
        }
    }
}
