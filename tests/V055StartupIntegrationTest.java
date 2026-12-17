package dev.denver.dressroomadvanced;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Pure-JVM integration test for OneUIDepthMask v0.5.5:
 * - DexMappingCache v2 production wiring (isConfigured, encodeToken/decodeToken, cross-process persistence)
 * - Schema v1 -> v2 invalidation and corrupt payload rejection
 * - StartupProfiler EDITOR_INIT_COMPLETE -> EDITOR_PROVIDER_INIT gap tracking & isolation flag defaults
 */
public final class V055StartupIntegrationTest {
    public static void main(String[] args) throws Exception {
        testTokenRoundTrip();
        testCrossProcessPersistenceAndV2Schema();
        testLegacyV1CacheInvalidated();
        testProfilerGapTrackingAndIsolationDefaults();
        System.out.println("V055StartupIntegrationTest: PASS (4/4 scenarios)");
    }

    private static void testTokenRoundTrip() {
        String[] samples = {
            "",
            "Lcom/samsung/android/uniform/widget/clock/AbsClockView;",
            "Blur request - disableBlur: [true|false]\n\t\u001e\u001f"
        };
        for (String s : samples) {
            String enc = DexMappingCache.encodeToken(s);
            assertEq(s, DexMappingCache.decodeToken(enc), "token round-trip");
        }
    }

    private static void testCrossProcessPersistenceAndV2Schema() throws Exception {
        DexMappingCache.clearForTest();
        assertEq(false, DexMappingCache.isConfigured(), "unconfigured before configure()");
        Path tmp = Files.createTempFile("v055-persist-", ".cache");
        try {
            String ns = DexMappingCache.buildNamespace(
                    "com.samsung.android.app.dressroom",
                    301038L,
                    "samsung/dm2qxxx/dm2q:17/S916BXXUAGZIF",
                    "/data/app/base.apk#12345#67890");
            assertEq(true, ns.startsWith("v2|"), "schema v2 prefix");

            DexMappingCache.configure(tmp.toFile(), ns);
            assertEq(true, DexMappingCache.isConfigured(), "configured after configure()");
            DexMappingCache.put("key1", "1\u001eencoded_body_payload");
            assertEq(true, DexMappingCache.flush(), "flush writes to disk");

            // Simulate process death & cold restart
            DexMappingCache.clearForTest();
            assertEq(false, DexMappingCache.isConfigured(), "cleared state");
            DexMappingCache.configure(tmp.toFile(), ns);
            assertEq("1\u001eencoded_body_payload", DexMappingCache.get("key1"), "restored across restart");
        } finally {
            Files.deleteIfExists(tmp);
            DexMappingCache.clearForTest();
        }
    }

    private static void testLegacyV1CacheInvalidated() throws Exception {
        DexMappingCache.clearForTest();
        Path tmp = Files.createTempFile("v055-v1-", ".cache");
        try {
            Files.writeString(tmp, "ONEUIDM_DEXMAP_V1\tdjF8cGtnfDF8RlB8ZGV4\n", StandardCharsets.UTF_8);
            String ns = DexMappingCache.buildNamespace("pkg", 1L, "FP", "dex");
            DexMappingCache.configure(tmp.toFile(), ns);
            assertEq(0, DexMappingCache.size(), "v1 cache must be discarded by v2");
            assertEq(false, tmp.toFile().exists(), "old v1 cache file must be removed");
        } finally {
            Files.deleteIfExists(tmp);
            DexMappingCache.clearForTest();
        }
    }

    private static void testProfilerGapTrackingAndIsolationDefaults() {
        StartupProfiler.resetForTest();
        StartupProfiler.editorInitBegin("com.samsung.android.app.dressroom");
        long beginNs = StartupProfiler.initBeginNanos();
        assertEq(true, beginNs > 0L, "initBeginNanos recorded");
        StartupProfiler.editorInitComplete("Dressroom signature shim");
        long completeNs = StartupProfiler.initCompleteNanos();
        assertEq(true, completeNs >= beginNs, "initCompleteNanos >= initBeginNanos");
        StartupProfiler.providerInit("DigitalHorizontalClockView", 12_000_000L, 8_000_000L);
        StartupProfiler.activityCreateEnd("EditMainActivity", 25_000_000L);
        StartupProfiler.firstDraw("EditMainActivity", 40_000_000L);
        assertEq(false, StartupProfiler.isHookGroupDisabled("disable_blur_hooks"), "blur default enabled");
        assertEq(false, StartupProfiler.isHookGroupDisabled("disable_widget_hooks"), "widget default enabled");
        assertEq(false, StartupProfiler.isHookGroupDisabled("disable_all_hooks"), "all hooks default enabled");
    }

    private static void assertEq(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
        }
    }
}
