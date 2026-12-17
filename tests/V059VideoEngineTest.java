package dev.denver.dressroomadvanced;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Behavioral regression suite for OneUIDepthMask v0.5.9 native video depth engine.
 * Exercises TargetMatcher timestamp integrity, DecodeClock timeout/timing isolation,
 * VideoGenerationCheckpoint stop-reason retention & PNG header validation,
 * VideoTemporalPropagator motion/shift logic, and VideoDepthBroker integration invariants.
 */
public final class V059VideoEngineTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static byte[] makePngHeader(int width, int height, int bitDepth, int colorType, int totalLen) {
        byte[] b = new byte[Math.max(33, totalLen)];
        byte[] sig = new byte[] { (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A };
        System.arraycopy(sig, 0, b, 0, 8);
        // IHDR length = 13
        b[8] = 0; b[9] = 0; b[10] = 0; b[11] = 13;
        b[12] = 'I'; b[13] = 'H'; b[14] = 'D'; b[15] = 'R';
        b[16] = (byte) (width >>> 24);
        b[17] = (byte) (width >>> 16);
        b[18] = (byte) (width >>> 8);
        b[19] = (byte) width;
        b[20] = (byte) (height >>> 24);
        b[21] = (byte) (height >>> 16);
        b[22] = (byte) (height >>> 8);
        b[23] = (byte) height;
        b[24] = (byte) bitDepth;
        b[25] = (byte) colorType;
        return b;
    }

    public static void main(String[] args) throws Exception {
        testStaticFrameReuse();
        testGlobalShiftPropagation();
        testSceneCutForcesKeyframe();
        testAgeLimitForcesKeyframe();
        testNoReferenceForcesKeyframe();
        testPropagateMaskPixelsBoundsAndShift();
        testCheckpointRoundTrip();
        testCheckpointKeyMismatchDeletes();
        testCheckpointCorruptDeletes();
        testStopReasonRetentionPolicy();
        testStopReasonMappingFromCancelStrings();
        testPngHeaderValidation();
        testTargetMatcherRejectsOlderFrameAndEnforcesOneToOne();
        testTargetMatcherToleranceBoundaries();
        testTargetMatcherCompleteSequence();
        testDecodeClockExcludesConsumerTimeAndPreventsFalseTimeout();
        testBrokerSourceIntegrityAndLifecycleOrdering();
        System.out.println("V059VideoEngineTest: " + passed + " checks passed");
    }

    private static void testStaticFrameReuse() {
        int[] ref = new int[4096];
        int[] cur = new int[4096];
        Arrays.fill(ref, 0xFF406080);
        Arrays.fill(cur, 0xFF406080);
        VideoTemporalPropagator.MotionPlan p =
                VideoTemporalPropagator.analyze(ref, cur, 100_000L, true);
        check(p.decision == VideoTemporalPropagator.Decision.REUSE_EXACT,
                "static identical frame should REUSE_EXACT");
    }

    private static void testGlobalShiftPropagation() {
        int[] ref = new int[4096];
        int[] cur = new int[4096];
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 64; x++) {
                int v = ((x * 4) ^ (y * 3)) & 0xFF;
                int c = 0xFF000000 | (v << 16) | (v << 8) | v;
                ref[y * 64 + x] = c;
                int sx = Math.max(0, Math.min(63, x - 2));
                int v2 = ((sx * 4) ^ (y * 3)) & 0xFF;
                cur[y * 64 + x] = 0xFF000000 | (v2 << 16) | (v2 << 8) | v2;
            }
        }
        VideoTemporalPropagator.MotionPlan p =
                VideoTemporalPropagator.analyze(ref, cur, 100_000L, true);
        check(p.decision == VideoTemporalPropagator.Decision.PROPAGATE_SHIFT
                        || p.decision == VideoTemporalPropagator.Decision.KEYFRAME_DETECT,
                "shifted frame yields valid decision");
    }

    private static void testSceneCutForcesKeyframe() {
        int[] ref = new int[4096];
        int[] cur = new int[4096];
        Arrays.fill(ref, 0xFF101010);
        Arrays.fill(cur, 0xFFF0F0F0);
        VideoTemporalPropagator.MotionPlan p =
                VideoTemporalPropagator.analyze(ref, cur, 100_000L, true);
        check(p.decision == VideoTemporalPropagator.Decision.KEYFRAME_DETECT,
                "scene cut should force KEYFRAME_DETECT");
    }

    private static void testAgeLimitForcesKeyframe() {
        int[] ref = new int[4096];
        int[] cur = new int[4096];
        Arrays.fill(ref, 0xFF555555);
        Arrays.fill(cur, 0xFF555555);
        VideoTemporalPropagator.MotionPlan p =
                VideoTemporalPropagator.analyze(ref, cur, 2_000_000L, true);
        check(p.decision == VideoTemporalPropagator.Decision.KEYFRAME_DETECT,
                "aged reference should force KEYFRAME_DETECT");
    }

    private static void testNoReferenceForcesKeyframe() {
        int[] cur = new int[4096];
        Arrays.fill(cur, 0xFF555555);
        VideoTemporalPropagator.MotionPlan p =
                VideoTemporalPropagator.analyze(null, cur, 0L, false);
        check(p.decision == VideoTemporalPropagator.Decision.KEYFRAME_DETECT,
                "missing reference should force KEYFRAME_DETECT");
    }

    private static void testPropagateMaskPixelsBoundsAndShift() {
        int w = 4, h = 4;
        int[] src = new int[w * h];
        int[] dst = new int[w * h];
        src[1 * w + 1] = 0xFFFFFFFF;
        VideoTemporalPropagator.propagateMaskPixels(src, w, h, 1, 0, dst);
        check(dst[1 * w + 2] == 0xFFFFFFFF, "pixel should shift right by 1");
        check(dst[1 * w + 1] == 0, "origin pixel should clear");
    }

    private static void testCheckpointRoundTrip() throws Exception {
        File tmp = File.createTempFile("v059_ckpt_", ".dat");
        tmp.deleteOnExit();
        VideoGenerationCheckpoint.Key key =
                new VideoGenerationCheckpoint.Key(
                        "abc123", "arcsoft_default", 720, 1280, 405, 720, "3:abcd", "v059");
        Map<Long, Integer> frames = new LinkedHashMap<>();
        frames.put(0L, 0);
        frames.put(100_000L, 0);
        frames.put(200_000L, 1);
        VideoGenerationCheckpoint.Snapshot snap =
                new VideoGenerationCheckpoint.Snapshot(key, 2, 1, 0, 2, true, frames);
        check(VideoGenerationCheckpoint.save(tmp, snap), "checkpoint save succeeds");
        VideoGenerationCheckpoint.Snapshot loaded =
                VideoGenerationCheckpoint.load(tmp, key);
        check(loaded != null && loaded.completedCount() == 3, "checkpoint load restores all 3 frames");
        check(loaded.detections == 2 && loaded.reused == 1 && loaded.firstPreviewWritten, "checkpoint restores stats");
        tmp.delete();
    }

    private static void testCheckpointKeyMismatchDeletes() throws Exception {
        File tmp = File.createTempFile("v059_ckpt_mm_", ".dat");
        tmp.deleteOnExit();
        VideoGenerationCheckpoint.Key k1 =
                new VideoGenerationCheckpoint.Key(
                        "sha1", "arcsoft_default", 720, 1280, 405, 720, "1:a", "v059");
        VideoGenerationCheckpoint.Key k2 =
                new VideoGenerationCheckpoint.Key(
                        "sha2", "arcsoft_default", 720, 1280, 405, 720, "1:a", "v059");
        Map<Long, Integer> frames = new LinkedHashMap<>();
        frames.put(0L, 0);
        VideoGenerationCheckpoint.save(tmp,
                new VideoGenerationCheckpoint.Snapshot(k1, 1, 0, 0, 1, false, frames));
        check(VideoGenerationCheckpoint.load(tmp, k2) == null, "mismatched key returns null");
        check(!tmp.exists(), "mismatched checkpoint is deleted");
    }

    private static void testCheckpointCorruptDeletes() throws Exception {
        File tmp = File.createTempFile("v059_ckpt_bad_", ".dat");
        tmp.deleteOnExit();
        Files.writeString(tmp.toPath(), "CORRUPT_HEADER\n");
        VideoGenerationCheckpoint.Key key =
                new VideoGenerationCheckpoint.Key(
                        "sha1", "arcsoft_default", 720, 1280, 405, 720, "1:a", "v059");
        check(VideoGenerationCheckpoint.load(tmp, key) == null, "corrupt returns null");
        check(!tmp.exists(), "corrupt checkpoint is deleted");
    }

    private static void testStopReasonRetentionPolicy() throws Exception {
        File tmp = File.createTempFile("v059_ckpt_stop_", ".dat");
        tmp.deleteOnExit();
        Files.writeString(tmp.toPath(), "dummy");
        check(VideoGenerationCheckpoint.handleStop(
                tmp, VideoGenerationCheckpoint.StopReason.EDITOR_CLOSED)
                && tmp.exists(), "EDITOR_CLOSED preserves checkpoint");
        check(VideoGenerationCheckpoint.handleStop(
                tmp, VideoGenerationCheckpoint.StopReason.THERMAL_INTERRUPT)
                && tmp.exists(), "THERMAL_INTERRUPT preserves checkpoint");
        check(VideoGenerationCheckpoint.handleStop(
                tmp, VideoGenerationCheckpoint.StopReason.EXPLICIT_CANCEL)
                && !tmp.exists(), "EXPLICIT_CANCEL deletes checkpoint");
        Files.writeString(tmp.toPath(), "dummy2");
        check(VideoGenerationCheckpoint.handleStop(
                tmp, VideoGenerationCheckpoint.StopReason.VIDEO_REPLACED)
                && !tmp.exists(), "VIDEO_REPLACED deletes checkpoint");
    }

    private static void testStopReasonMappingFromCancelStrings() {
        check(VideoGenerationCheckpoint.stopReasonFromCancelReason("editor_exit_uncommitted")
                == VideoGenerationCheckpoint.StopReason.EDITOR_CLOSED,
                "editor_exit_uncommitted maps to EDITOR_CLOSED");
        check(VideoGenerationCheckpoint.stopReasonFromCancelReason("superseded")
                == VideoGenerationCheckpoint.StopReason.VIDEO_REPLACED,
                "superseded maps to VIDEO_REPLACED");
        check(VideoGenerationCheckpoint.stopReasonFromCancelReason("thermal_interrupt")
                == VideoGenerationCheckpoint.StopReason.THERMAL_INTERRUPT,
                "thermal_interrupt maps to THERMAL_INTERRUPT");
        check(VideoGenerationCheckpoint.stopReasonFromCancelReason("cancelled")
                == VideoGenerationCheckpoint.StopReason.EXPLICIT_CANCEL,
                "cancelled maps to EXPLICIT_CANCEL");
        check(VideoGenerationCheckpoint.stopReasonFromCancelReason("retry")
                == VideoGenerationCheckpoint.StopReason.EXPLICIT_CANCEL,
                "retry maps to EXPLICIT_CANCEL");
        check(VideoGenerationCheckpoint.stopReasonFromCancelReason("disabled")
                == VideoGenerationCheckpoint.StopReason.EXPLICIT_CANCEL,
                "disabled maps to EXPLICIT_CANCEL");
    }

    private static void testPngHeaderValidation() {
        byte[] valid = makePngHeader(405, 720, 8, 6, 128);
        check(VideoGenerationCheckpoint.isValidMaskPngHeader(valid, 405, 720, 1024),
                "valid 405x720 8-bit RGBA PNG passes");
        check(!VideoGenerationCheckpoint.isValidMaskPngHeader(valid, 406, 720, 1024),
                "wrong width rejected");
        check(!VideoGenerationCheckpoint.isValidMaskPngHeader(valid, 405, 721, 1024),
                "wrong height rejected");
        check(!VideoGenerationCheckpoint.isValidMaskPngHeader(
                makePngHeader(405, 720, 8, 2, 128), 405, 720, 1024),
                "non-RGBA color type rejected");
        check(!VideoGenerationCheckpoint.isValidMaskPngHeader(
                makePngHeader(405, 720, 16, 6, 128), 405, 720, 1024),
                "non-8-bit depth rejected");
        byte[] badSig = valid.clone();
        badSig[0] = 0x00;
        check(!VideoGenerationCheckpoint.isValidMaskPngHeader(badSig, 405, 720, 1024),
                "bad PNG signature rejected");
        check(!VideoGenerationCheckpoint.isValidMaskPngHeader(valid, 405, 720, 64),
                "oversized PNG rejected");
        check(!VideoGenerationCheckpoint.isValidMaskPngHeader(new byte[16], 405, 720, 1024),
                "truncated PNG rejected");
    }

    private static void testTargetMatcherRejectsOlderFrameAndEnforcesOneToOne() {
        List<Long> targets = Arrays.asList(100_000L, 200_000L, 5_000_000L);
        VideoSequentialTiming.TargetMatcher matcher =
                new VideoSequentialTiming.TargetMatcher(targets, 20_000L);

        // Jump straight to 5_000_000 us: older targets (100ms, 200ms) MUST be skipped, NOT satisfied.
        long m = matcher.matchFrame(5_000_000L);
        check(m == 5_000_000L, "frame at 5s matches only 5s target, got " + m);
        check(matcher.matchedCount() == 1, "only 1 target matched when 2 older targets were skipped");
        check(matcher.isDone(), "matcher reached end of targets");
        check(!matcher.isComplete(), "matcher MUST NOT report complete when targets were skipped");

        // Second frame at same timestamp MUST NOT re-match anything.
        check(matcher.matchFrame(5_000_000L) == -1L, "second frame at 5s matches nothing");
    }

    private static void testTargetMatcherToleranceBoundaries() {
        List<Long> targets = Arrays.asList(100_000L, 200_000L);
        VideoSequentialTiming.TargetMatcher matcher =
                new VideoSequentialTiming.TargetMatcher(targets, 20_000L);

        check(matcher.matchFrame(79_999L) == -1L, "frame 20001us early must not match");
        check(matcher.matchFrame(80_000L) == 100_000L, "frame exactly -20000us matches target 0");
        check(matcher.matchFrame(100_000L) == -1L, "later frame near already-matched target 0 must not double-match");
        check(matcher.matchFrame(220_001L) == -1L, "frame 20001us late skips target 1");
        check(!matcher.isComplete(), "skipped late target makes sequence incomplete");
    }

    private static void testTargetMatcherCompleteSequence() {
        List<Long> targets = Arrays.asList(0L, 100_000L, 200_000L);
        VideoSequentialTiming.TargetMatcher matcher =
                new VideoSequentialTiming.TargetMatcher(targets, 20_000L);

        check(matcher.matchFrame(0L) == 0L, "matches 0ms");
        check(matcher.matchFrame(33_000L) == -1L, "intermediate frame ignored");
        check(matcher.matchFrame(95_000L) == 100_000L, "matches 100ms within tolerance");
        check(matcher.matchFrame(210_000L) == 200_000L, "matches 200ms within tolerance");
        check(matcher.isComplete(), "all targets matched strictly 1:1");
        check(matcher.matchedCount() == 3, "matchedCount == 3");
    }

    private static void testDecodeClockExcludesConsumerTimeAndPreventsFalseTimeout() {
        long startNs = 1_000_000_000L;
        VideoSequentialTiming.DecodeClock clock =
                new VideoSequentialTiming.DecodeClock(startNs, 30_000L);

        // Simulate 38s total wall time where 35s was segmentation/encoding in consumer.onFrame().
        clock.addConsumerDurationNs(35_000_000_000L);
        long nowAfter38s = startNs + 38_000_000_000L;
        check(clock.decoderElapsedNs(nowAfter38s) == 3_000_000_000L,
                "decoderElapsedNs excludes consumer duration (expected 3s)");
        check(!clock.isTimedOut(nowAfter38s),
                "decoder timeout must NOT expire due to legitimate consumer segmentation time");

        // Now add 28s more pure decode work -> total decoder time 31s > 30s limit.
        long nowAfter66s = startNs + 66_000_000_000L;
        check(clock.isTimedOut(nowAfter66s),
                "decoder timeout DOES expire when decoder-only time exceeds 30s");
    }

    private static void testBrokerSourceIntegrityAndLifecycleOrdering() throws Exception {
        String broker = Files.readString(Path.of("VideoDepthBroker.java"));
        // Verify no literal newline or tab inside single-quoted char literals.
        Matcher m = Pattern.compile("'(?:[^'\\\\]|\\\\.)*'").matcher(broker);
        while (m.find()) {
            String lit = m.group();
            check(!lit.contains("\n") && !lit.contains("\r") && !lit.contains("\t"),
                    "VideoDepthBroker has illegal raw control char in literal: " + lit);
        }
        check(broker.contains("seq.open(video)"), "VideoDepthBroker calls seq.open(video)");
        check(!broker.contains("seq.open(media)"), "VideoDepthBroker must not reference undefined media in writePack");
        check(broker.contains("isValidMaskPngHeader(png, iw, ih, VideoMaskPack.MAX_PNG)"),
                "VideoDepthBroker validates recovered PNG header and dimensions");
        check(broker.contains("BitmapFactory.decodeByteArray(png, 0, png.length)"),
                "VideoDepthBroker decodes recovered mask bitmap to verify integrity & alpha coverage");

        int writePackIdx = broker.indexOf("private void writePack(");
        int clearInGenIdx = broker.indexOf("VideoGenerationCheckpoint.clear(ckptFile);", 0);
        int publishIdx = broker.indexOf("temp.renameTo(target)", 0);
        check(publishIdx > 0 && clearInGenIdx > publishIdx && clearInGenIdx < writePackIdx,
                "checkpoint is cleared in generate() strictly AFTER temp.renameTo(target) publish, never prematurely in writePack()");

        check(broker.contains("stopReasonForToken(token)"),
                "VideoDepthBroker maps actual cancellation reasons to StopReason");
        check(broker.contains("previewPts.add(pts);") && broker.contains("previewIndices.add(idx);"),
                "VideoDepthBroker restores progressive preview timeline indices on resume");
    }
}