package dev.denver.dressroomadvanced;

/** Unit tests for the deterministic VideoGenerationState machine. */
public final class VideoGenerationStateTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        VideoGenerationState sm = new VideoGenerationState();
        check(sm.snapshot().state() == VideoGenerationState.State.IDLE, "Initial state must be IDLE");

        // Happy path: IDLE -> SOURCE_SELECTED -> VALIDATING -> CACHE_LOOKUP -> GENERATING -> PARTIALLY_READY -> READY -> APPLIED
        var s1 = sm.selectSource("abc123");
        long j1 = s1.jobId();
        check(s1.state() == VideoGenerationState.State.SOURCE_SELECTED, "Expected SOURCE_SELECTED");
        check(sm.transition(j1, VideoGenerationState.State.VALIDATING, "checking"), "VALIDATING failed");
        check(sm.transition(j1, VideoGenerationState.State.CACHE_LOOKUP, "lookup"), "CACHE_LOOKUP failed");
        check(sm.transition(j1, VideoGenerationState.State.GENERATING, "start"), "GENERATING failed");
        check(!sm.snapshot().previewReady(), "Preview should not be ready yet");
        check(sm.progress(j1, 1, 10, 1, 0, true), "First preview progress should succeed");
        check(sm.snapshot().state() == VideoGenerationState.State.PARTIALLY_READY, "Expected PARTIALLY_READY");
        check(sm.snapshot().previewReady(), "Preview must be ready after first frame");
        check(sm.transition(j1, VideoGenerationState.State.READY, "done"), "READY failed");
        check(sm.promoteApplied(j1), "promoteApplied should succeed from READY");
        check(sm.snapshot().state() == VideoGenerationState.State.APPLIED, "Expected APPLIED");

        // Source replacement cancels/supersedes stale worker results
        var s2 = sm.selectSource("def456");
        long j2 = s2.jobId();
        check(j2 > j1, "Job ID must monotonically increase");
        check(!sm.transition(j1, VideoGenerationState.State.READY, "stale"), "Stale job transition must be rejected");
        check(!sm.progress(j1, 10, 10, 10, 0, true), "Stale job progress must be rejected");
        check(!sm.matches(j1, "abc123"), "Stale job must not match");
        check(sm.matches(j2, "def456"), "Current job must match");

        // Invalid geometry handling
        check(sm.transition(j2, VideoGenerationState.State.VALIDATING, "v"), "VALIDATING j2 failed");
        check(sm.transition(j2, VideoGenerationState.State.INVALID_GEOMETRY, "rotated"), "INVALID_GEOMETRY failed");
        check(sm.snapshot().state().isTerminal(), "INVALID_GEOMETRY must be terminal");
        check(!sm.snapshot().previewReady(), "Preview must be false after invalid geometry");
        check(!sm.promoteApplied(j2), "Cannot promote INVALID_GEOMETRY");

        // Cancellation & recovery
        var s3 = sm.selectSource("ghi789");
        long j3 = s3.jobId();
        check(sm.transition(j3, VideoGenerationState.State.VALIDATING, "v"), "VALIDATING j3 failed");
        check(sm.cancel(j3, "user switched"), "Cancel failed");
        check(sm.snapshot().state() == VideoGenerationState.State.CANCELLED, "Expected CANCELLED");
        check(!sm.transition(j3, VideoGenerationState.State.READY, "illegal"), "Illegal CANCELLED->READY must fail");

        System.out.println("PASS: deterministic generation state machine, stale-job rejection, partial preview, geometry & cancellation");
    }
}
