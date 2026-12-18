package dev.denver.dressroomadvanced;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

public final class V060VideoEngineTest {
    private static int checks;
    private static void check(boolean b, String message) {
        if (!b) throw new AssertionError(message);
        checks++;
    }
    private static int rgb(int value) { return 0xff000000 | value * 0x010101; }
    private static int[] reference() {
        int[] ref = new int[4096];
        Arrays.fill(ref, rgb(40));
        // Textured foreground, well inside the frame.
        for (int y = 22; y < 42; y++) for (int x = 20; x < 44; x++)
            ref[y * 64 + x] = rgb(70 + ((x * 19 + y * 31 + x * y * 7) % 120));
        return ref;
    }
    private static boolean[] region() {
        int[] alpha = new int[4096];
        for (int y = 22; y < 42; y++) for (int x = 20; x < 44; x++) alpha[y * 64 + x] = -1;
        return VideoTemporalPropagator.subjectRegion(alpha, 64, 64);
    }
    public static void main(String[] args) throws Exception {
        int[] ref = reference();
        boolean[] roi = region();
        check(roi != null && roi[20 * 64 + 18] && !roi[19 * 64 + 17], "two pixel contour padding");
        check(VideoTemporalPropagator.subjectRegion(new int[4096], 64, 64) == null, "empty mask rejected");
        int[] now = ref.clone();
        for (int i = 0; i < now.length; i++) if (!roi[i]) now[i] = rgb(64);
        check(VideoTemporalPropagator.analyze(ref, now, 125000L, true).decision
                == VideoTemporalPropagator.Decision.KEYFRAME_DETECT, "old global gate rejects background change");
        VideoTemporalPropagator.MotionPlan reuse = VideoTemporalPropagator.analyze(ref, now, 125000L, true, roi);
        check(reuse.decision == VideoTemporalPropagator.Decision.REUSE_EXACT
                && "subject_static".equals(reuse.reason), "stable subject survives background-only change");
        check(VideoTemporalPropagator.analyze(ref, now, 500000L, true, roi).decision
                == VideoTemporalPropagator.Decision.KEYFRAME_DETECT, "subject age limit");
        check(VideoTemporalPropagator.analyze(ref, now, 125000L, false, roi).decision
                == VideoTemporalPropagator.Decision.KEYFRAME_DETECT, "invalid reference rejected");
        int[] changed = now.clone();
        for (int y = 30; y < 35; y++) for (int x = 27; x < 33; x++) changed[y * 64 + x] = rgb(250);
        check(VideoTemporalPropagator.analyze(ref, changed, 125000L, true, roi).decision
                == VideoTemporalPropagator.Decision.KEYFRAME_DETECT, "subject deformation or occlusion forces detector");
        int[] cut = new int[4096];
        Arrays.fill(cut, rgb(240));
        check(VideoTemporalPropagator.analyze(ref, cut, 125000L, true, roi).decision
                == VideoTemporalPropagator.Decision.KEYFRAME_DETECT, "scene cut forces detector");
        int[] shifted = new int[4096];
        Arrays.fill(shifted, rgb(64));
        for (int i = 0; i < roi.length; i++) if (roi[i]) shifted[i + 1] = ref[i];
        VideoTemporalPropagator.MotionPlan shift = VideoTemporalPropagator.analyze(ref, shifted, 125000L, true, roi);
        check(shift.decision == VideoTemporalPropagator.Decision.PROPAGATE_SHIFT
                && shift.shiftThumbX == 1 && shift.shiftThumbY == 0, "subject translation with changed background");
        check(!VideoTemporalPropagator.hasUsefulCoverage(new int[4096], 64, 64),
                "transparent warp rejected");
        int[] covered = new int[4096];
        Arrays.fill(covered, -1);
        check(!VideoTemporalPropagator.hasUsefulCoverage(covered, 64, 64), "fully opaque warp rejected");
        for (int i = 0; i < covered.length; i++) if (!roi[i]) covered[i] = 0;
        check(VideoTemporalPropagator.hasUsefulCoverage(covered, 64, 64), "useful partial mask accepted");
        check(!VideoGenerationCheckpoint.shouldSave(0) && !VideoGenerationCheckpoint.shouldSave(11)
                && VideoGenerationCheckpoint.shouldSave(12) && !VideoGenerationCheckpoint.shouldSave(13)
                && VideoGenerationCheckpoint.shouldSave(24), "checkpoint cadence counts all completed frames");
        String broker = Files.readString(Path.of("VideoDepthBroker.java"));
        check(broker.split("finishFrame\\.run\\(\\)", -1).length == 4, "all three frame completion paths share checkpoint/progress");
        check(broker.contains("subjectRegion[0]);") && broker.contains("VIDEO_MOTION_DECISIONS"), "production region and diagnostics wired");
        check(broker.contains("VIDEO_CKPT_RECOVERY_ALLOWED"), "process death recovery path");
        check(broker.contains("VIDEO_SOURCE_GEOMETRY"), "geometry rejection telemetry");
        // Default property stub has no Android SystemProperties; the diagnostic must safely no-op.
        try (StartupProfiler.SlowCreateTrace ignored = StartupProfiler.traceSlowCreate()) {}
        System.out.println("V060VideoEngineTest: " + checks + " checks passed");
    }
}
