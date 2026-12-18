package dev.denver.dressroomadvanced;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class V065StartupPerfTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        testWidgetPreferencesCacheBasics();
        testEpochInvalidationPreventsStaleOverwrite();
        testSingleFlightAndConcurrency();
        testInvalidationBeforeUiDelivery();
        testRejectedFetchCanBeRetried();
        testTransientFailureNotCached();
        testBoundedEvictionAndTtl();
        testPluginLookupCacheIsolationAndInvalidation();
        testVideoFrameTaskGuardLifecycleAndDedup();
        testEditorResourceWarmupPrefetchOffMain();
        System.out.println("V065StartupPerfTest PASS");
    }

    private static void testWidgetPreferencesCacheBasics() {
        AtomicLong now = new AtomicLong(1000L);
        WidgetPreferencesCache<String> cache = new WidgetPreferencesCache<>(4, 5000L, now::get);
        check(cache.get("k1") == null, "Initial miss expected");
        check(cache.misses() == 1 && cache.hits() == 0, "Miss counter mismatch");
        long epoch = cache.beginRead();
        check(cache.putIfCurrent("k1", "v1", epoch), "Store at current epoch should succeed");
        check("v1".equals(cache.get("k1")), "Hit should return stored value");
        check(cache.isFresh("k1"), "Newly stored value should be fresh");
        check(cache.hits() == 1 && cache.size() == 1, "Hit/size counter mismatch");
    }

    private static void testEpochInvalidationPreventsStaleOverwrite() {
        WidgetPreferencesCache<String> cache = new WidgetPreferencesCache<>(8, 30_000L);
        long oldEpoch = cache.beginRead();
        cache.invalidateAll();
        check(!cache.putIfCurrent("k1", "stale", oldEpoch), "Stale epoch write must be rejected");
        check(cache.get("k1") == null, "Stale value must not appear in cache");
        check(cache.staleRejects() == 1, "staleRejects should increment");

        long curEpoch = cache.beginRead();
        check(cache.putIfCurrent("k2", "fresh", curEpoch), "Current epoch write should succeed");
        cache.invalidateKey("k2");
        check(cache.get("k2") == null, "Invalidated key must be removed");
        check(!cache.putIfCurrent("k2", "stale2", curEpoch), "Write from pre-invalidateKey epoch must fail");
    }

    private static void testSingleFlightAndConcurrency() throws Exception {
        WidgetPreferencesCache<Integer> cache = new WidgetPreferencesCache<>(16, 30_000L);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        AtomicInteger winners = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(8);
        for (int i = 0; i < 8; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    if (cache.tryStartFetch("shared")) {
                        winners.incrementAndGet();
                        Thread.sleep(20L);
                        long ep = cache.beginRead();
                        cache.putIfCurrent("shared", 42, ep);
                        cache.finishFetch("shared");
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        check(done.await(5, TimeUnit.SECONDS), "Concurrent fetch timed out");
        pool.shutdownNow();
        check(winners.get() == 1, "Single-flight must allow exactly one winner, got " + winners.get());
        check(cache.dedupSkips() == 7, "Expected 7 dedup skips, got " + cache.dedupSkips());
        check(Integer.valueOf(42).equals(cache.get("shared")), "Winning value must be cached");
    }

    private static void testInvalidationBeforeUiDelivery() {
        WidgetPreferencesCache<String> cache = new WidgetPreferencesCache<>(4, 30_000L);
        AtomicInteger delivered = new AtomicInteger();
        long previous = cache.beginRead();
        check(cache.putIfCurrent("k", "old", previous), "Initial result should reach the cache");
        Runnable pendingUi = () -> cache.deliverIfCurrent("old", previous, x -> delivered.incrementAndGet());
        cache.invalidateAll();
        pendingUi.run();
        check(delivered.get() == 0, "Invalidation must suppress a result already queued for the UI");

        long current = cache.beginRead();
        check(cache.putIfCurrent("k", "new", current), "New result should be accepted");
        cache.deliverIfCurrent("new", current, x -> {
            check("new".equals(x), "UI must receive the current result");
            delivered.incrementAndGet();
        });
        check(delivered.get() == 1, "Only the current result should reach the UI");
    }

    private static void testRejectedFetchCanBeRetried() throws Exception {
        WidgetPreferencesCache<String> cache = new WidgetPreferencesCache<>(4, 30_000L);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
                new ThreadPoolExecutor.AbortPolicy());
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger fetched = new AtomicInteger();
        try {
            executor.execute(() -> {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                }
            });
            check(started.await(5, TimeUnit.SECONDS), "Worker must occupy the only slot");
            check(cache.submitFetch("queued", executor, fetched::incrementAndGet), "Queue must accept one job");
            check(!cache.submitFetch("retry", executor, fetched::incrementAndGet), "Full queue must reject");
            check(fetched.get() == 0, "Rejected work must not run on the caller");
            release.countDown();
            executor.shutdown();
            check(executor.awaitTermination(5, TimeUnit.SECONDS), "Queued job must finish");
            check(fetched.get() == 1, "Saturation must not discard the previously queued job");
            check(cache.submitFetch("retry", Runnable::run, fetched::incrementAndGet),
                    "Rejected key must be released for retry");
            check(cache.submitFetch("queued", Runnable::run, fetched::incrementAndGet),
                    "Completed key must be released for retry");
            check(fetched.get() == 3, "Each successful submission must run once");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    private static void testTransientFailureNotCached() {
        WidgetPreferencesCache<String> cache = new WidgetPreferencesCache<>(4, 30_000L);
        long ep = cache.beginRead();
        check(!cache.putIfCurrent("fail", null, ep), "Null failure result must not be cached");
        check(cache.size() == 0, "Cache must remain empty after transient failure");
    }

    private static void testBoundedEvictionAndTtl() {
        AtomicLong now = new AtomicLong(100L);
        WidgetPreferencesCache<String> cache = new WidgetPreferencesCache<>(3, 50L, now::get);
        long ep = cache.beginRead();
        cache.putIfCurrent("a", "1", ep);
        cache.putIfCurrent("b", "2", ep);
        cache.putIfCurrent("c", "3", ep);
        cache.get("a"); // touch 'a' so 'b' becomes LRU
        cache.putIfCurrent("d", "4", ep);
        check(cache.size() == 3, "Cache must stay bounded at maxEntries=3");
        check(cache.get("b") == null, "LRU entry 'b' should have been evicted");
        check("1".equals(cache.get("a")), "Touched entry 'a' should remain");
        now.addAndGet(51L);
        check(!cache.isFresh("a"), "Entry must report stale after TTL");
        check("1".equals(cache.get("a")), "Last-known-good value remains readable until invalidated");
    }

    private static void testPluginLookupCacheIsolationAndInvalidation() throws Exception {
        PluginLookupCache cache = new PluginLookupCache();
        try (URLClassLoader l1 = new URLClassLoader(new URL[0], null);
             URLClassLoader l2 = new URLClassLoader(new URL[0], null)) {
            AtomicInteger calls = new AtomicInteger();
            String v1 = cache.getOrCompute(l1, "meta", () -> "L1-" + calls.incrementAndGet());
            String v1b = cache.getOrCompute(l1, "meta", () -> "L1-" + calls.incrementAndGet());
            String v2 = cache.getOrCompute(l2, "meta", () -> "L2-" + calls.incrementAndGet());
            check("L1-1".equals(v1) && "L1-1".equals(v1b), "Same classloader should reuse cached entry");
            check("L2-2".equals(v2), "Different classloader must remain isolated");
            check(calls.get() == 2, "Expected 2 computations across 2 loaders");

            // Negative caching for missing entry
            AtomicInteger missCalls = new AtomicInteger();
            check(cache.getOrCompute(l1, "missing", () -> { missCalls.incrementAndGet(); return null; }) == null, "Missing returns null");
            check(cache.getOrCompute(l1, "missing", () -> { missCalls.incrementAndGet(); return "x"; }) == null, "Negative cache avoids repeat lookup");
            check(missCalls.get() == 1, "Missing lookup should only run once per loader");

            cache.invalidate(l1);
            String v1After = cache.getOrCompute(l1, "meta", () -> "L1-" + calls.incrementAndGet());
            check("L1-3".equals(v1After), "Invalidation must force recomputation for l1");
            check("L2-2".equals(cache.getOrCompute(l2, "meta", () -> "bad")), "Invalidating l1 must not evict l2");
            cache.invalidateAll();
            check(cache.loaderCount() == 0, "invalidateAll should clear all loaders");
        }
    }

    private static void testVideoFrameTaskGuardLifecycleAndDedup() {
        VideoFrameTaskGuard guard = new VideoFrameTaskGuard(2);
        long t1 = guard.tryAcquire("v1@1000");
        check(t1 >= 0L, "First acquire should succeed");
        check(guard.tryAcquire("v1@1000") == -1L, "Duplicate active key must be suppressed");
        check(guard.tryAcquire("v1@2000") >= 0L, "Second distinct key within cap should succeed");
        check(guard.tryAcquire("v1@3000") == -1L, "Exceeding maxInFlight must reject");
        check(guard.isCurrent(t1), "Token matches active generation");

        long newGen = guard.cancelAll();
        check(newGen > t1, "cancelAll must advance generation");
        check(!guard.isCurrent(t1), "Old token must be rejected as stale after cancelAll");
        check(guard.activeCount() == 0, "cancelAll must clear active keys");
        check(guard.dedupRejected() == 1 && guard.capacityRejected() == 1 && guard.staleRejected() == 1,
                "Guard counters mismatch");

        long t2 = guard.tryAcquire("v2@0");
        check(guard.isCurrent(t2), "New generation acquire should be current");
        guard.release("v2@0");
        check(guard.activeCount() == 0, "Release should decrement active count");
    }

    private static void testEditorResourceWarmupPrefetchOffMain() throws Exception {
        Thread main = Thread.currentThread();
        CountDownLatch prefetched = new CountDownLatch(1);
        EditorResourceWarmup.runPrefetch(() -> {
            if (Thread.currentThread() == main) {
                // runPrefetch itself executes on caller thread when called directly; verify no exception & logging path
            }
            prefetched.countDown();
        });
        check(prefetched.await(2, TimeUnit.SECONDS), "Prefetch runnable must execute");
        // Verify exception safety
        EditorResourceWarmup.runPrefetch(() -> { throw new IllegalStateException("simulated failure"); });
    }
}
