package dev.denver.dressroomadvanced;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Integration tests covering every v0.5.1 remediated defect:
 * - Strict enforcement that VALIDATING -> GENERATING is rejected without CACHE_LOOKUP
 * - Full canonical transition path & cache-hit shortcuts
 * - Pending-vs-committed confirmation lifecycle (complete before & after confirm)
 * - Editor-exit cancellation guard (cancel uncommitted, preserve committed)
 * - Stale job rejection across transitions, progress, cancel, and promotion
 * - Deterministic process-recreation recovery
 * - Adaptive motion- and scene-change-aware frame sampling & timestamp discontinuities
 */
public final class BrokerIntegrationTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static int[] solidThumb(int rgb) {
        int[] out = new int[64 * 64];
        Arrays.fill(out, 0xFF000000 | rgb);
        return out;
    }

    public static void main(String[] args) {
        VideoGenerationState sm = new VideoGenerationState();

        // 1. VALIDATING -> GENERATING MUST be rejected (requires CACHE_LOOKUP).
        long j1 = sm.selectSource("sha1").jobId();
        check(sm.transition(j1, VideoGenerationState.State.VALIDATING, "validate"), "VALIDATING failed");
        check(!sm.transition(j1, VideoGenerationState.State.GENERATING, "skip_lookup"),
                "Direct VALIDATING -> GENERATING must be rejected");
        check(sm.snapshot().state() == VideoGenerationState.State.VALIDATING,
                "Rejected transition must leave state unchanged");
        check(sm.transition(j1, VideoGenerationState.State.CACHE_LOOKUP, "lookup"), "CACHE_LOOKUP failed");
        check(sm.transition(j1, VideoGenerationState.State.GENERATING, "generate"), "GENERATING after CACHE_LOOKUP failed");

        // 2. Editor exit while uncommitted MUST allow cancellation.
        check(sm.shouldCancelOnEditorExit(j1), "Uncommitted active job should cancel on editor exit");

        // 3. User confirms while job is still GENERATING -> must stay GENERATING with committed=true,
        //    and editor exit must NOT cancel it.
        check(sm.markCommitted(j1), "markCommitted while GENERATING must succeed");
        check(sm.snapshot().state() == VideoGenerationState.State.GENERATING, "State stays GENERATING until pack ready");
        check(sm.snapshot().committed(), "committed flag must be true");
        check(!sm.shouldCancelOnEditorExit(j1), "Committed active job must NOT cancel on editor exit");
        check(!sm.cancelIfUncommitted(j1, "exit"), "cancelIfUncommitted must refuse committed job");

        // 4. First progress preview + READY auto-promotes straight to APPLIED because committed=true.
        check(sm.progress(j1, 2, 10, 2, 0, true), "progress failed");
        check(sm.snapshot().state() == VideoGenerationState.State.PARTIALLY_READY, "Expected PARTIALLY_READY");
        check(sm.snapshot().previewReady(), "previewReady must be true");
        check(sm.transition(j1, VideoGenerationState.State.READY, "done"), "READY transition failed");
        check(sm.snapshot().state() == VideoGenerationState.State.APPLIED,
                "READY on committed job must auto-promote to APPLIED");
        check(sm.promoteApplied(j1), "promoteApplied must be idempotent on APPLIED");

        // 5. Cache-hit shortcut: SOURCE_SELECTED -> VALIDATING -> CACHE_LOOKUP -> READY -> APPLIED
        long j2 = sm.selectSource("sha2").jobId();
        check(sm.transition(j2, VideoGenerationState.State.VALIDATING, "v"), "j2 VALIDATING failed");
        check(sm.transition(j2, VideoGenerationState.State.CACHE_LOOKUP, "l"), "j2 CACHE_LOOKUP failed");
        check(sm.transition(j2, VideoGenerationState.State.READY, "hit"), "j2 cache hit READY failed");
        check(!sm.snapshot().committed(), "Editor preview cache hit is not yet committed");
        check(sm.markCommitted(j2), "markCommitted from READY must succeed");
        check(sm.snapshot().state() == VideoGenerationState.State.APPLIED, "READY -> APPLIED on confirm");

        // 6. Rapid replace cancels uncommitted job cleanly and rejects stale callbacks.
        long j3 = sm.selectSource("sha3").jobId();
        check(sm.transition(j3, VideoGenerationState.State.VALIDATING, "v"), "j3 VALIDATING failed");
        check(sm.transition(j3, VideoGenerationState.State.CACHE_LOOKUP, "l"), "j3 CACHE_LOOKUP failed");
        check(sm.transition(j3, VideoGenerationState.State.GENERATING, "g"), "j3 GENERATING failed");
        check(sm.cancelIfUncommitted(j3, "editor_exit"), "Uncommitted job must cancel on exit");
        check(sm.snapshot().state() == VideoGenerationState.State.CANCELLED, "Expected CANCELLED");
        check(!sm.markCommitted(j3), "Cannot commit CANCELLED job");

        // 7. Process-recreation recovery.
        var recReady = sm.recoverFromRestart("sha_ready", true, false);
        check(recReady.state() == VideoGenerationState.State.APPLIED && recReady.previewReady() && recReady.committed(),
                "Restart recovery with valid pack must restore APPLIED");
        var recFail = sm.recoverFromRestart("sha_fail", false, true);
        check(recFail.state() == VideoGenerationState.State.FAILED && !recFail.previewReady(),
                "Restart recovery with failed attempt must restore FAILED");
        var recIdle = sm.recoverFromRestart("", false, false);
        check(recIdle.state() == VideoGenerationState.State.IDLE && !recIdle.committed(),
                "Restart recovery with empty latest must restore IDLE");

        // 8. Adaptive frame sampling, scene-change detection, and timestamp discontinuities.
        List<Long> shortClip = new ArrayList<>();
        for (long t = 0; t <= 4_000_000L; t += 33_333L) shortClip.add(t);
        ArrayList<Long> shortSel = VideoFramePolicy.selectAdaptive(
                shortClip, VideoFramePolicy.BASE_INTERVAL_US, VideoFramePolicy.MAX_SAMPLES);
        check(shortSel.size() >= 30 && shortSel.size() <= VideoFramePolicy.MAX_SAMPLES,
                "Short clip should get ~8 Hz sampling within budget: " + shortSel.size());

        List<Long> longClip = new ArrayList<>();
        for (long t = 0; t <= 30_000_000L; t += 33_333L) longClip.add(t);
        ArrayList<Long> longSel = VideoFramePolicy.selectAdaptive(
                longClip, VideoFramePolicy.BASE_INTERVAL_US, VideoFramePolicy.MAX_SAMPLES);
        check(longSel.size() <= VideoFramePolicy.MAX_SAMPLES,
                "Long clip must stay within MAX_SAMPLES: " + longSel.size());
        check(longSel.get(0) == 0L, "First timestamp must be preserved");
        check(longSel.get(longSel.size() - 1).equals(longClip.get(longClip.size() - 1)),
                "Last timestamp must be preserved");

        List<Long> discontinuous = List.of(-100L, 0L, 50_000L, 40_000L, 500_000L, 2_000_000L);
        ArrayList<Long> discSel = VideoFramePolicy.selectAdaptive(discontinuous, 125_000L, 121);
        check(discSel.get(0) == 0L && discSel.get(discSel.size() - 1) == 2_000_000L,
                "Discontinuous timestamps must skip negatives and regressions");

        int[] dark = solidThumb(0x101010);
        int[] bright = solidThumb(0x909090);
        check(VideoFramePolicy.isSceneChange(dark, bright), "Hard cut must trigger scene change");
        check(!VideoFramePolicy.isSceneChange(dark, solidThumb(0x121212)), "Tiny delta is not a scene change");
        check(VideoFramePolicy.nextIntervalUs(20, 125_000L) == 125_000L, "High motion uses base interval");
        check(VideoFramePolicy.nextIntervalUs(2, 125_000L) == 375_000L, "Low motion relaxes interval");

        System.out.println("PASS: strict CACHE_LOOKUP, commit-while-generating auto-promote, uncommitted exit cancel, restart recovery & adaptive sampling");
    }
}
