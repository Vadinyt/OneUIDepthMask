package dev.denver.dressroomadvanced;

import java.util.HashSet;
import java.util.Set;

/**
 * Bounded lifecycle guard for asynchronous video preview frame requests.
 *
 * <p>Provides generation-based cancellation, duplicate-key suppression, and
 * stale-frame rejection so background preview decodes never publish outdated
 * frames or pile up unboundedly during rapid editor reopening.
 */
final class VideoFrameTaskGuard {
    private final int maxInFlight;
    private final Object lock = new Object();
    private final Set<String> activeKeys = new HashSet<>();
    private long generation = 0L;
    private long accepted = 0L;
    private long dedupRejected = 0L;
    private long capacityRejected = 0L;
    private long staleRejected = 0L;

    VideoFrameTaskGuard(int maxInFlight) {
        if (maxInFlight <= 0) throw new IllegalArgumentException("maxInFlight must be > 0");
        this.maxInFlight = maxInFlight;
    }

    /** Advances generation and clears active tracking on editor stop/destroy or source change. */
    long cancelAll() {
        synchronized (lock) {
            generation++;
            activeKeys.clear();
            return generation;
        }
    }

    /** Attempts to reserve execution for {@code key} at the current generation. Returns -1 if rejected. */
    long tryAcquire(String key) {
        if (key == null || key.isEmpty()) return -1L;
        synchronized (lock) {
            if (activeKeys.contains(key)) {
                dedupRejected++;
                return -1L;
            }
            if (activeKeys.size() >= maxInFlight) {
                capacityRejected++;
                return -1L;
            }
            activeKeys.add(key);
            accepted++;
            return generation;
        }
    }

    /** Releases tracking for {@code key} when a worker finishes or fails. */
    void release(String key) {
        if (key == null) return;
        synchronized (lock) {
            activeKeys.remove(key);
        }
    }

    /** Returns {@code true} only if the decoded result still matches the current lifecycle generation. */
    boolean isCurrent(long token) {
        synchronized (lock) {
            boolean ok = token >= 0L && token == generation;
            if (!ok) staleRejected++;
            return ok;
        }
    }

    int activeCount() {
        synchronized (lock) {
            return activeKeys.size();
        }
    }

    long accepted() { synchronized (lock) { return accepted; } }
    long dedupRejected() { synchronized (lock) { return dedupRejected; } }
    long capacityRejected() { synchronized (lock) { return capacityRejected; } }
    long staleRejected() { synchronized (lock) { return staleRejected; } }
}
