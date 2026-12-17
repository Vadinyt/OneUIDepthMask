package dev.denver.dressroomadvanced;

/**
 * Host JVM regression suite for OneUIDepthMask v0.5.7:
 * - Adaptive 4x4 spatial block motion-gated reuse (reuses subtle grain, rejects localized motion)
 * - Scene change and MAX_REUSE_AGE_US expiry rejection
 * - nextIntervalUs scaling across motion tiers
 * - StartupProfiler transition phase & wall/CPU telemetry
 * - DexMappingCache v0.5.6 persistent-vs-memory contract preserved
 */
public final class V057StartupAndVideoTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static int rgb(int r, int g, int b) {
        return 0xFF000000 | ((r & 255) << 16) | ((g & 255) << 8) | (b & 255);
    }

    public static void main(String[] args) {
        testAdaptiveReuseSubtleNoise();
        testAdaptiveRejectsLocalizedBlockMotion();
        testAdaptiveRejectsSceneChangeAndExpiry();
        testAdaptiveIntervalScaling();
        testStartupProfilerPhaseTelemetry();
        testDexMappingCacheContractPreserved();
        System.out.println("V057StartupAndVideoTest: PASS (" + passed + "/6 scenarios)");
    }

    private static void testAdaptiveReuseSubtleNoise() {
        int[] ref = new int[64 * 64];
        int[] now = new int[64 * 64];
        for (int i = 0; i < ref.length; i++) {
            ref[i] = rgb(100, 100, 100);
            now[i] = rgb(103, 102, 101); // subtle compression grain, delta=3
        }
        check(!VideoFramePolicy.reuse(ref, now, 125_000L),
                "legacy reuse rejects global delta=3");
        check(VideoFramePolicy.reuseAdaptive(ref, now, 125_000L),
                "reuseAdaptive reuses subtle global delta=3 noise");
        passed++;
    }

    private static void testAdaptiveRejectsLocalizedBlockMotion() {
        int[] ref = new int[64 * 64];
        int[] now = new int[64 * 64];
        for (int i = 0; i < ref.length; i++) {
            ref[i] = rgb(80, 80, 80);
            now[i] = rgb(80, 80, 80);
        }
        // Strong motion confined to a small 8x8 patch (64 px = 1.56% of frame, inside one 16x16 block)
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                now[y * 64 + x] = rgb(240, 240, 240); // delta=160
            }
        }
        check(VideoFramePolicy.maxBlockMotionScore(ref, now) > VideoFramePolicy.ADAPTIVE_MAX_BLOCK_DELTA,
                "localized block delta must exceed ADAPTIVE_MAX_BLOCK_DELTA");
        check(!VideoFramePolicy.reuseAdaptive(ref, now, 125_000L),
                "reuseAdaptive must reject localized fast motion to prevent ghosting");
        passed++;
    }

    private static void testAdaptiveRejectsSceneChangeAndExpiry() {
        int[] ref = new int[64 * 64];
        int[] cut = new int[64 * 64];
        int[] same = new int[64 * 64];
        for (int i = 0; i < ref.length; i++) {
            ref[i] = rgb(20, 20, 20);
            same[i] = rgb(20, 20, 20);
            cut[i] = rgb(120, 120, 120);
        }
        check(VideoFramePolicy.isSceneChange(ref, cut), "hard cut detected");
        check(!VideoFramePolicy.reuseAdaptive(ref, cut, 125_000L), "scene change must not reuse");
        check(!VideoFramePolicy.reuseAdaptive(ref, same, VideoFramePolicy.MAX_REUSE_AGE_US),
                "expired mask must not reuse");
        check(!VideoFramePolicy.reuseAdaptive(ref, same, 0L), "zero ageUs must not reuse");
        passed++;
    }

    private static void testAdaptiveIntervalScaling() {
        long base = VideoFramePolicy.BASE_INTERVAL_US;
        check(VideoFramePolicy.nextIntervalUs(25, base) == base, "high motion keeps base interval");
        check(VideoFramePolicy.nextIntervalUs(10, base) == base * 3L / 2L, "medium motion scales 1.5x");
        check(VideoFramePolicy.nextIntervalUs(2, base) == base * 3L, "low motion scales 3x");
        passed++;
    }

    private static void testStartupProfilerPhaseTelemetry() {
        StartupProfiler.resetForTest();
        StartupProfiler.setEnabled(false);
        StartupProfiler.recordTransitionPhase("onStart", 10_000_000L);
        StartupProfiler.recordTransitionPhase("onResume", 25_000_000L);
        StartupProfiler.activityCreateEnd("EditMainActivity", 45_000_000L, 15_000_000L);
        check(StartupProfiler.lastActivityCreateNanos() == 45_000_000L,
                "activityCreateEnd retains elapsedNs");
        StartupProfiler.setEnabled(true);
        passed++;
    }

    private static void testDexMappingCacheContractPreserved() {
        DexMappingCache.clearForTest();
        String ns = DexMappingCache.buildNamespace("com.samsung.android.app.dressroom", 296050L, "S916BXXUAGZIF", "apk#1#1");
        DexMappingCache.configure(null, ns);
        check(!DexMappingCache.isPersistentConfigured(), "null backingFile is not persistent");
        check(DexMappingCache.isNamespaceActive(), "namespace stays active for buffering");
        passed++;
    }
}
