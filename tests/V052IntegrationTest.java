package dev.denver.dressroomadvanced;

import java.util.Arrays;

/** Pure-JVM verification suite for OneUIDepthMask v0.5.2 critical state, concurrency,
 * timeline accessor, and motion-adaptive sampling invariants. */
public final class V052IntegrationTest {
    public static void main(String[] args) {
        testBugAConfirmDuringGenerating();
        testBugBConfirmDuringPartiallyReady();
        testCommitAfterReady();
        testCancelBeforePublishAndStaleJobRejection();
        testSourceReplaceAndRetryAfterFailure();
        testTimelineTimestampsDefensiveCopy();
        testAdaptiveIntervalAndSceneChange();
        System.out.println("V052IntegrationTest: PASS (7/7 scenarios)");
    }

    private static void startGenerating(VideoGenerationState sm, long jobId, String label) {
        assertTrue(sm.transition(jobId, VideoGenerationState.State.VALIDATING, "validate"), label + " VALIDATING");
        assertTrue(sm.transition(jobId, VideoGenerationState.State.CACHE_LOOKUP, "lookup"), label + " CACHE_LOOKUP");
        assertTrue(sm.transition(jobId, VideoGenerationState.State.GENERATING, "gen"), label + " GENERATING");
    }

    private static void testBugAConfirmDuringGenerating() {
        VideoGenerationState sm = new VideoGenerationState();
        String sha = repeat('a', 64);
        long j1 = sm.selectSource(sha).jobId();
        startGenerating(sm, j1, "BUG-A");
        // User confirms wallpaper before first preview mask exists.
        assertTrue(sm.markCommitted(j1), "BUG-A markCommitted during GENERATING");
        VideoGenerationState.Snapshot s1 = sm.snapshot();
        assertEq(s1.state(), VideoGenerationState.State.GENERATING, "BUG-A state stays GENERATING");
        assertTrue(s1.committed(), "BUG-A committed flag set");
        assertTrue(!s1.isActivated(), "BUG-A not activated before READY");
        // Subsequent progress update and first preview must succeed.
        assertTrue(sm.progress(j1, 1, 10, 1, 0, true), "BUG-A progress to PARTIALLY_READY");
        assertEq(sm.snapshot().state(), VideoGenerationState.State.PARTIALLY_READY, "BUG-A now PARTIALLY_READY");
        // Final READY transition auto-promotes to APPLIED because committed==true.
        assertTrue(sm.transition(j1, VideoGenerationState.State.READY, "done"), "BUG-A transition READY");
        VideoGenerationState.Snapshot done = sm.snapshot();
        assertEq(done.state(), VideoGenerationState.State.APPLIED, "BUG-A auto-promoted to APPLIED");
        assertTrue(done.isActivated(), "BUG-A activated");
    }

    private static void testBugBConfirmDuringPartiallyReady() {
        VideoGenerationState sm = new VideoGenerationState();
        String sha = repeat('b', 64);
        long j1 = sm.selectSource(sha).jobId();
        startGenerating(sm, j1, "BUG-B");
        assertTrue(sm.progress(j1, 2, 10, 2, 0, true), "enter PARTIALLY_READY");
        assertTrue(sm.markCommitted(j1), "BUG-B markCommitted during PARTIALLY_READY");
        VideoGenerationState.Snapshot mid = sm.snapshot();
        assertEq(mid.state(), VideoGenerationState.State.PARTIALLY_READY, "BUG-B stays PARTIALLY_READY");
        assertTrue(mid.committed(), "BUG-B committed flag set");
        assertTrue(!mid.isActivated(), "BUG-B not activated prematurely");
        assertTrue(sm.progress(j1, 5, 10, 4, 1, true), "BUG-B subsequent progress succeeds");
        assertTrue(sm.progress(j1, 10, 10, 7, 3, true), "BUG-B final progress succeeds");
        assertTrue(sm.transition(j1, VideoGenerationState.State.READY, "done"), "BUG-B transition READY");
        VideoGenerationState.Snapshot done = sm.snapshot();
        assertEq(done.state(), VideoGenerationState.State.APPLIED, "BUG-B auto-promoted to APPLIED");
        assertTrue(done.isActivated(), "BUG-B activated");
    }

    private static void testCommitAfterReady() {
        VideoGenerationState sm = new VideoGenerationState();
        String sha = repeat('c', 64);
        long j1 = sm.selectSource(sha).jobId();
        startGenerating(sm, j1, "BUG-B");
        assertTrue(sm.transition(j1, VideoGenerationState.State.READY, "done"), "READY");
        assertTrue(!sm.snapshot().isActivated(), "not activated before commit");
        assertTrue(sm.markCommitted(j1), "commit after READY");
        assertEq(sm.snapshot().state(), VideoGenerationState.State.APPLIED, "promoted directly to APPLIED");
        assertTrue(sm.snapshot().isActivated(), "activated");
    }

    private static void testCancelBeforePublishAndStaleJobRejection() {
        VideoGenerationState sm = new VideoGenerationState();
        String sha1 = repeat('d', 64);
        String sha2 = repeat('e', 64);
        long j1 = sm.selectSource(sha1).jobId();
        startGenerating(sm, j1, "j1");
        assertTrue(sm.cancel(j1, "user_cancelled"), "j1 cancel");
        assertEq(sm.snapshot().state(), VideoGenerationState.State.CANCELLED, "j1 cancelled");
        // Late publish from cancelled job must be rejected.
        assertTrue(!sm.transition(j1, VideoGenerationState.State.READY, "late"), "late j1 READY rejected");
        assertTrue(!sm.progress(j1, 1, 1, 1, 0, true), "late j1 progress rejected");
        // New job succeeds and ignores old jobId.
        long j2 = sm.selectSource(sha2).jobId();
        assertTrue(j2 > j1, "monotonic jobId");
        assertTrue(!sm.matches(j1, sha1), "stale jobId does not match");
        startGenerating(sm, j2, "j2");
        assertTrue(sm.transition(j2, VideoGenerationState.State.READY, "j2 ready"), "j2 ready");
        assertEq(sm.snapshot().state(), VideoGenerationState.State.READY, "j2 READY");
    }

    private static void testSourceReplaceAndRetryAfterFailure() {
        VideoGenerationState sm = new VideoGenerationState();
        String sha = repeat('f', 64);
        long j1 = sm.selectSource(sha).jobId();
        startGenerating(sm, j1, "j1");
        assertTrue(sm.transition(j1, VideoGenerationState.State.FAILED, "oom"), "j1 failed");
        long j2 = sm.selectSource(sha).jobId();
        assertTrue(j2 > j1, "retry allocates new jobId");
        assertTrue(!sm.snapshot().committed(), "new job starts uncommitted");
        startGenerating(sm, j2, "j2 retry");
        assertTrue(sm.markCommitted(j2), "j2 commit");
        assertTrue(sm.transition(j2, VideoGenerationState.State.READY, "ok"), "j2 ready");
        assertEq(sm.snapshot().state(), VideoGenerationState.State.APPLIED, "j2 auto-activated");
    }

    private static void testTimelineTimestampsDefensiveCopy() {
        long[] input = {0L, 125_000L, 250_000L, 500_000L};
        VideoMaskTimeline tl = new VideoMaskTimeline(input, 1_000_000L);
        long[] copy = tl.timestamps();
        assertTrue(Arrays.equals(input, copy), "timestamps match input");
        copy[0] = 999_999L;
        assertTrue(tl.timestampUs(0) == 0L, "defensive copy protects internal array");
    }

    private static void testAdaptiveIntervalAndSceneChange() {
        long base = VideoFramePolicy.BASE_INTERVAL_US;
        long staticGap = VideoFramePolicy.nextIntervalUs(0, base);
        long highMotionGap = VideoFramePolicy.nextIntervalUs(20, base);
        assertTrue(staticGap > highMotionGap, "static motion stretches interval beyond high motion");
        int[] dark = {0, 0, 0, 0};
        int[] bright = {255, 255, 255, 255};
        assertTrue(VideoFramePolicy.isSceneChange(dark, bright), "hard cut detected as scene change");
        assertTrue(!VideoFramePolicy.reuse(dark, bright, 1_000L), "scene change bypasses frame reuse");
    }

    private static String repeat(char c, int n) {
        char[] arr = new char[n];
        Arrays.fill(arr, c);
        return new String(arr);
    }

    private static void assertTrue(boolean ok, String msg) {
        if (!ok) throw new AssertionError("FAIL: " + msg);
    }

    private static void assertEq(Object actual, Object expected, String msg) {
        if (!java.util.Objects.equals(actual, expected)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }
}
