package dev.denver.dressroomadvanced;

import android.os.Debug;
import android.os.SystemClock;
import android.os.Trace;
import android.util.Log;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight startup timing and Trace instrumentation for OneUIDepthMask v0.5.6.
 *
 * Uses monotonic elapsedRealtimeNanos() and threadCpuTimeNanos() with Android Trace sections
 * where available. Produces structured logs for cold/warm editor startup attribution without
 * adding per-frame logging overhead.
 */
final class StartupProfiler {
    static final String TAG = "OneUIDepthMask";

    private static final ConcurrentHashMap<String, Long> GROUP_DURATIONS_NS = new ConcurrentHashMap<>();
    private static final AtomicLong CACHE_HITS = new AtomicLong();
    private static final AtomicLong CACHE_MISSES = new AtomicLong();
    private static final AtomicLong DEDUP_COUNT = new AtomicLong();
    private static final ConcurrentHashMap<String, Long> LAST_DEDUP_LOG_MS = new ConcurrentHashMap<>();
    private static final long DEDUP_LOG_INTERVAL_MS = 5_000L;

    private static volatile boolean enabled = true;
    private static volatile long initBeginNs = 0L;
    private static volatile long initCompleteNs = 0L;
    private static volatile long lastActivityCreateNs = 0L;

    private StartupProfiler() {}

    static void setEnabled(boolean value) {
        enabled = value;
    }

    static boolean isEnabled() {
        return enabled;
    }

    static long elapsedNanos() {
        try {
            return SystemClock.elapsedRealtimeNanos();
        } catch (Throwable ignored) {
            return System.nanoTime();
        }
    }

    static long threadCpuNanos() {
        try {
            return Debug.threadCpuTimeNanos();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static String threadLabel() {
        Thread t = Thread.currentThread();
        return t.getName() + "#" + t.getId();
    }

    static void traceBegin(String section) {
        if (!enabled) return;
        try {
            Trace.beginSection(section.length() > 120 ? section.substring(0, 120) : section);
        } catch (Throwable ignored) {}
    }

    static void traceEnd() {
        if (!enabled) return;
        try {
            Trace.endSection();
        } catch (Throwable ignored) {}
    }

    static Span beginGroup(String group) {
        long startWall = elapsedNanos();
        long startCpu = threadCpuNanos();
        traceBegin("OneUI:" + group);
        if (enabled) {
            Log.i(TAG, "EDITOR_HOOK_GROUP_BEGIN group=" + group + " thread=" + threadLabel());
        }
        return new Span(group, startWall, startCpu);
    }

    static void editorInitBegin(String targetProcess) {
        long now = elapsedNanos();
        initBeginNs = now;
        GROUP_DURATIONS_NS.clear();
        traceBegin("OneUI:editorInit");
        if (enabled) {
            Log.i(TAG, "EDITOR_INIT_BEGIN process=" + targetProcess + " thread=" + threadLabel());
        }
    }

    static void editorInitComplete(String adapterLabel) {
        traceEnd();
        if (!enabled) return;
        long now = elapsedNanos();
        initCompleteNs = now;
        long totalNs = initBeginNs > 0L ? (now - initBeginNs) : 0L;
        Log.i(
                TAG,
                "EDITOR_INIT_COMPLETE adapter=" + adapterLabel
                        + " totalMs=" + formatMs(totalNs)
                        + " cacheHits=" + CACHE_HITS.get()
                        + " cacheMisses=" + CACHE_MISSES.get()
                        + " " + DexMappingCache.telemetrySummary()
                        + " thread=" + threadLabel());
    }

    static void providerInit(String rendererClass, long elapsedNs, long cpuNs) {
        if (!enabled) return;
        long now = elapsedNanos();
        long sinceInitComplete = initCompleteNs > 0L ? (now - initCompleteNs) : -1L;
        long sinceInitBegin = initBeginNs > 0L ? (now - initBeginNs) : -1L;
        Log.i(
                TAG,
                "EDITOR_PROVIDER_INIT renderer=" + rendererClass
                        + " elapsedMs=" + formatMs(elapsedNs)
                        + " cpuMs=" + formatCpuMs(cpuNs)
                        + " gapSinceInitCompleteMs=" + (sinceInitComplete < 0L ? "n/a" : formatMs(sinceInitComplete))
                        + " totalSinceInitBeginMs=" + (sinceInitBegin < 0L ? "n/a" : formatMs(sinceInitBegin))
                        + " cacheHits=" + CACHE_HITS.get()
                        + " cacheMisses=" + CACHE_MISSES.get()
                        + " " + DexMappingCache.telemetrySummary()
                        + " thread=" + threadLabel());
    }

    static void activityCreateEnd(String activityName, long elapsedNs) {
        activityCreateEnd(activityName, elapsedNs, -1L);
    }

    static void activityCreateEnd(String activityName, long elapsedNs, long cpuNs) {
        lastActivityCreateNs = elapsedNs;
        if (!enabled) return;
        Log.i(
                TAG,
                "EDITOR_ACTIVITY_CREATE_END activity=" + activityName
                        + " elapsedMs=" + formatMs(elapsedNs)
                        + " cpuMs=" + formatCpuMs(cpuNs)
                        + " " + DexMappingCache.telemetrySummary()
                        + " thread=" + threadLabel());
    }

    static void firstDraw(String surfaceName, long elapsedNs) {
        if (!enabled) return;
        Log.i(
                TAG,
                "EDITOR_FIRST_DRAW surface=" + surfaceName
                        + " elapsedMs=" + formatMs(elapsedNs)
                        + " thread=" + threadLabel());
    }

    static void recordTransitionPhase(String phase, long elapsedNs) {
        if (!enabled) return;
        Log.i(
                TAG,
                "EDITOR_TRANSITION_PHASE phase=" + phase
                        + " elapsedMs=" + formatMs(elapsedNs)
                        + " thread=" + threadLabel());
    }

    static void recordCacheHit(String layer, String keyPrefix) {
        long hits = CACHE_HITS.incrementAndGet();
        if (enabled && (hits <= 8 || (hits & 15) == 0)) {
            Log.i(
                    TAG,
                    "EDITOR_MAPPING_CACHE_HIT layer=" + layer
                            + " key=" + keyPrefix
                            + " hits=" + hits
                            + " thread=" + threadLabel());
        }
    }

    static void recordCacheMiss(String layer, String keyPrefix) {
        long misses = CACHE_MISSES.incrementAndGet();
        if (enabled && (misses <= 8 || (misses & 15) == 0)) {
            Log.i(
                    TAG,
                    "EDITOR_MAPPING_CACHE_MISS layer=" + layer
                            + " key=" + keyPrefix
                            + " misses=" + misses
                            + " thread=" + threadLabel());
        }
    }

    static void recordSourceDeduplicated(String key, String reason) {
        long total = DEDUP_COUNT.incrementAndGet();
        if (!enabled) return;
        long nowMs = elapsedNanos() / 1_000_000L;
        String bucket = key == null ? "" : key;
        Long prev = LAST_DEDUP_LOG_MS.get(bucket);
        if (prev == null || nowMs - prev >= DEDUP_LOG_INTERVAL_MS) {
            LAST_DEDUP_LOG_MS.put(bucket, nowMs);
            Log.i(
                    TAG,
                    "EDITOR_SOURCE_DEDUPLICATED reason=" + reason
                            + " count=" + total
                            + " thread=" + threadLabel());
        }
    }

    static long cacheHits() {
        return CACHE_HITS.get();
    }

    static long cacheMisses() {
        return CACHE_MISSES.get();
    }

    static long dedupCount() {
        return DEDUP_COUNT.get();
    }

    static long lastActivityCreateNanos() {
        return lastActivityCreateNs;
    }

    /** Diagnostic isolation flags via optional system properties (all default false = normal mode). */
    static boolean isHookGroupDisabled(String groupProp) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object val = sp.getMethod("getBoolean", String.class, boolean.class)
                    .invoke(null, "debug.oneuidm." + groupProp, false);
            return Boolean.TRUE.equals(val);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static long initBeginNanos() {
        return initBeginNs;
    }

    static long initCompleteNanos() {
        return initCompleteNs;
    }

    static void resetForTest() {
        initBeginNs = 0L;
        initCompleteNs = 0L;
        lastActivityCreateNs = 0L;
        GROUP_DURATIONS_NS.clear();
    }

    static String formatMs(long ns) {
        return String.format(java.util.Locale.US, "%.2f", ns / 1_000_000.0);
    }

    static String formatCpuMs(long ns) {
        return ns < 0L ? "n/a" : formatMs(ns);
    }

    static final class Span implements AutoCloseable {
        final String group;
        final long startWallNs;
        final long startCpuNs;
        private boolean closed;

        Span(String group, long startWallNs, long startCpuNs) {
            this.group = group;
            this.startWallNs = startWallNs;
            this.startCpuNs = startCpuNs;
        }

        long elapsedNs() {
            return StartupProfiler.elapsedNanos() - startWallNs;
        }

        long cpuElapsedNs() {
            long endCpu = threadCpuNanos();
            return (startCpuNs < 0L || endCpu < 0L) ? -1L : (endCpu - startCpuNs);
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            long elapsed = elapsedNs();
            long cpu = cpuElapsedNs();
            GROUP_DURATIONS_NS.put(group, elapsed);
            traceEnd();
            if (enabled) {
                Log.i(
                        TAG,
                        "EDITOR_HOOK_GROUP_END group=" + group
                                + " elapsedMs=" + formatMs(elapsed)
                                + " cpuMs=" + formatCpuMs(cpu)
                                + " thread=" + threadLabel());
            }
        }
    }
}
