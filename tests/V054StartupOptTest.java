package dev.denver.dressroomadvanced;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Pure-JVM regression suite for OneUIDepthMask v0.5.4:
 * - DexMappingCache round-trip, namespace/schema/firmware/APK invalidation, corrupt recovery
 * - No live Class/Method/Field persistence (string-only metadata)
 * - StartupProfiler span timing, cache hit/miss counters, source deduplication counter
 */
public final class V054StartupOptTest {
    public static void main(String[] args) throws Exception {
        testMappingCacheRoundTrip();
        testMappingCacheInvalidatesOnFingerprintChange();
        testMappingCacheInvalidatesOnFileIdentityChange();
        testMappingCacheDiscardsCorruptFile();
        testMappingCacheSanitizesDelimiters();
        testStartupProfilerCountersAndDisabledMode();
        System.out.println("V054StartupOptTest: PASS (6/6 scenarios)");
    }

    private static void testMappingCacheRoundTrip() throws Exception {
        DexMappingCache.clearForTest();
        Path tmp = Files.createTempFile("v054-dexmap-", ".cache");
        try {
            String ns = DexMappingCache.buildNamespace(
                    "com.samsung.android.app.dressroom",
                    301038L,
                    "samsung/dm2qxxx/dm2q:17/S916BXXUAGZIF",
                    "/data/app/base.apk#1000#2000");
            DexMappingCache.configure(tmp.toFile(), ns);
            assertEq(0, DexMappingCache.size(), "initial size");

            DexMappingCache.put("find|Blur request - disableBlur", "Lcom/samsung/Clock;->disableBlur()V");
            DexMappingCache.put("body|AbsClockView#setFontType", "anchors=none;reads=1");
            assertEq(true, DexMappingCache.flush(), "flush should write dirty cache");
            assertEq(false, DexMappingCache.flush(), "second flush should be no-op");

            DexMappingCache.clearForTest();
            DexMappingCache.configure(tmp.toFile(), ns);
            assertEq(2, DexMappingCache.size(), "reloaded size");
            assertEq(
                    "Lcom/samsung/Clock;->disableBlur()V",
                    DexMappingCache.get("find|Blur request - disableBlur"),
                    "reloaded blur mapping");
        } finally {
            Files.deleteIfExists(tmp);
            DexMappingCache.clearForTest();
        }
    }

    private static void testMappingCacheInvalidatesOnFingerprintChange() throws Exception {
        DexMappingCache.clearForTest();
        Path tmp = Files.createTempFile("v054-fp-", ".cache");
        try {
            String ns1 = DexMappingCache.buildNamespace("pkg", 100L, "FP_OLD", "dex#1#1");
            DexMappingCache.configure(tmp.toFile(), ns1);
            DexMappingCache.put("k", "v");
            assertEq(true, DexMappingCache.flush(), "flush old fp");

            String ns2 = DexMappingCache.buildNamespace("pkg", 100L, "FP_NEW", "dex#1#1");
            DexMappingCache.configure(tmp.toFile(), ns2);
            assertEq(0, DexMappingCache.size(), "must invalidate on fingerprint change");
            assertEq(null, DexMappingCache.get("k"), "stale value must be gone");
            assertEq(false, tmp.toFile().exists(), "stale cache file must be deleted");
        } finally {
            Files.deleteIfExists(tmp);
            DexMappingCache.clearForTest();
        }
    }

    private static void testMappingCacheInvalidatesOnFileIdentityChange() throws Exception {
        DexMappingCache.clearForTest();
        Path fakeApk = Files.createTempFile("v054-apk-", ".apk");
        Path tmp = Files.createTempFile("v054-id-", ".cache");
        try {
            Files.write(fakeApk, "abc".getBytes(StandardCharsets.UTF_8));
            String id1 = DexMappingCache.fileIdentity(fakeApk.toFile());
            String ns1 = DexMappingCache.buildNamespace("pkg", 100L, "FP", id1);
            DexMappingCache.configure(tmp.toFile(), ns1);
            DexMappingCache.put("k", "v");
            DexMappingCache.flush();

            Files.write(fakeApk, "abcdef".getBytes(StandardCharsets.UTF_8));
            String id2 = DexMappingCache.fileIdentity(fakeApk.toFile());
            assertEq(false, id1.equals(id2), "file identity must change on size change");
            String ns2 = DexMappingCache.buildNamespace("pkg", 100L, "FP", id2);
            DexMappingCache.configure(tmp.toFile(), ns2);
            assertEq(0, DexMappingCache.size(), "must invalidate on APK change");
        } finally {
            Files.deleteIfExists(fakeApk);
            Files.deleteIfExists(tmp);
            DexMappingCache.clearForTest();
        }
    }

    private static void testMappingCacheDiscardsCorruptFile() throws Exception {
        DexMappingCache.clearForTest();
        Path tmp = Files.createTempFile("v054-corrupt-", ".cache");
        try {
            Files.writeString(tmp, "GARBAGE_NOT_A_VALID_HEADER\t!!!bad_base64!!!\n");
            String ns = DexMappingCache.buildNamespace("pkg", 1L, "FP", "dex");
            DexMappingCache.configure(tmp.toFile(), ns);
            assertEq(0, DexMappingCache.size(), "corrupt file must yield empty cache");
            assertEq(false, tmp.toFile().exists(), "corrupt file must be deleted");
        } finally {
            Files.deleteIfExists(tmp);
            DexMappingCache.clearForTest();
        }
    }

    private static void testMappingCacheSanitizesDelimiters() {
        String ns = DexMappingCache.buildNamespace("a|b\nc", 42L, "f\tp", "d|e");
        assertEq(false, ns.contains("\n") || ns.contains("\t"), "namespace must not contain raw newlines/tabs");
        assertEq(true, ns.startsWith("v" + DexMappingCache.SCHEMA_VERSION + "|"), "schema prefix");
    }

    private static void testStartupProfilerCountersAndDisabledMode() {
        long hitsBefore = StartupProfiler.cacheHits();
        long missesBefore = StartupProfiler.cacheMisses();
        long dedupBefore = StartupProfiler.dedupCount();

        StartupProfiler.setEnabled(false);
        StartupProfiler.recordCacheHit("mem", "base.apk");
        StartupProfiler.recordCacheMiss("mem", "base.apk");
        StartupProfiler.recordSourceDeduplicated("sha123", "session_submitted");
        try (StartupProfiler.Span s = StartupProfiler.beginGroup("test_group")) {
            assertEq(true, s.elapsedNs() >= 0L, "elapsedNs non-negative");
        }
        StartupProfiler.setEnabled(true);

        assertEq(hitsBefore + 1L, StartupProfiler.cacheHits(), "hit counter increments");
        assertEq(missesBefore + 1L, StartupProfiler.cacheMisses(), "miss counter increments");
        assertEq(dedupBefore + 1L, StartupProfiler.dedupCount(), "dedup counter increments");
        assertEq("1.50", StartupProfiler.formatMs(1_500_000L), "formatMs");
        assertEq("n/a", StartupProfiler.formatCpuMs(-1L), "formatCpuMs unavailable");
    }

    private static void assertEq(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
        }
    }
}
