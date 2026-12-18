package dev.denver.dressroomadvanced;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Random;
import javax.imageio.ImageIO;

/**
 * Host-JVM behavioral verification and benchmark for OneUIDepthMask v0.6.6 optimizations.
 * Tests actual production classes: FastAlphaPngEncoder, VideoFrameMemo, VideoTemporalPropagator.
 */
public final class V066PerfTest {
    private static int passed = 0;

    private static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL: " + label);
        passed++;
        System.out.println("PASS: " + label);
    }

    public static void main(String[] args) throws Exception {
        testFastAlphaPngRoundTrip();
        testFastAlphaPngBenchmark();
        testVideoFrameMemoPreFilter();
        testVideoTemporalPropagatorZeroShift();
        System.out.println("\nALL V066PerfTest CHECKS PASSED: " + passed + "/" + passed);
    }

    private static void testFastAlphaPngRoundTrip() throws Exception {
        int w = 405, h = 720;
        FastAlphaPngEncoder encoder = new FastAlphaPngEncoder();
        try {
            // 1. Realistic subject silhouette with soft anti-aliased edge
            int[] mask = new int[w * h];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    double dx = (x - w * 0.5) / 110.0;
                    double dy = (y - h * 0.52) / 210.0;
                    double d = Math.sqrt(dx * dx + dy * dy);
                    int a = d < 0.92 ? 255 : (d < 1.0 ? (int) ((1.0 - d) / 0.08 * 255) : 0);
                    mask[y * w + x] = a == 0 ? 0 : ((a << 24) | 0x00FFFFFF);
                }
            }
            byte[] png = encoder.encodeRgba(mask, w, h);
            check(png.length > 33 && png[25] == 6, "PNG header has colorType=6 (RGBA)");
            check(VideoGenerationCheckpoint.isValidMaskPngHeader(png, w, h, VideoMaskPack.MAX_PNG),
                    "PNG passes VideoGenerationCheckpoint.isValidMaskPngHeader");
            BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(png));
            check(decoded != null && decoded.getWidth() == w && decoded.getHeight() == h,
                    "ImageIO decodes PNG with exact 405x720 dimensions");
            boolean exactMatch = true;
            for (int y = 0; y < h && exactMatch; y++) {
                for (int x = 0; x < w; x++) {
                    if (decoded.getRGB(x, y) != mask[y * w + x]) {
                        exactMatch = false;
                        break;
                    }
                }
            }
            check(exactMatch, "Decoded RGBA pixels match source mask 100% bit-for-bit (lossless)");

            // 2. Empty transparent mask
            int[] empty = new int[w * h];
            byte[] emptyPng = encoder.encodeRgba(empty, w, h);
            check(VideoGenerationCheckpoint.isValidMaskPngHeader(emptyPng, w, h, VideoMaskPack.MAX_PNG),
                    "Empty transparent mask PNG passes header check");
            BufferedImage decodedEmpty = ImageIO.read(new ByteArrayInputStream(emptyPng));
            check(decodedEmpty.getRGB(0, 0) == 0 && decodedEmpty.getRGB(w - 1, h - 1) == 0,
                    "Empty transparent mask decodes cleanly to 0");

            // 3. Full opaque white mask
            int[] full = new int[w * h];
            Arrays.fill(full, 0xFFFFFFFF);
            byte[] fullPng = encoder.encodeRgba(full, w, h);
            check(VideoGenerationCheckpoint.isValidMaskPngHeader(fullPng, w, h, VideoMaskPack.MAX_PNG),
                    "Full opaque mask PNG passes header check");
            BufferedImage decodedFull = ImageIO.read(new ByteArrayInputStream(fullPng));
            check(decodedFull.getRGB(w / 2, h / 2) == 0xFFFFFFFF,
                    "Full opaque mask decodes cleanly to 0xFFFFFFFF");
        } finally {
            encoder.close();
        }
    }

    private static void testFastAlphaPngBenchmark() throws Exception {
        int w = 405, h = 720;
        int[] mask = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double dx = (x - w * 0.5) / 110.0;
                double dy = (y - h * 0.52) / 210.0;
                double d = Math.sqrt(dx * dx + dy * dy);
                int a = d < 0.95 ? 255 : (d < 1.0 ? (int) ((1.0 - d) / 0.05 * 255) : 0);
                mask[y * w + x] = a == 0 ? 0 : ((a << 24) | 0x00FFFFFF);
            }
        }
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        img.setRGB(0, 0, w, h, mask, 0, w);

        // Warmup
        FastAlphaPngEncoder fast = new FastAlphaPngEncoder();
        try {
            fast.encodeRgba(mask, w, h);
            ByteArrayOutputStream warm = new ByteArrayOutputStream();
            ImageIO.write(img, "png", warm);

            int runs = 20;
            long t0 = System.nanoTime();
            byte[] fastBytes = null;
            for (int i = 0; i < runs; i++) fastBytes = fast.encodeRgba(mask, w, h);
            long fastMs = (System.nanoTime() - t0) / 1_000_000L;

            long t1 = System.nanoTime();
            byte[] stdBytes = null;
            for (int i = 0; i < runs; i++) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ImageIO.write(img, "png", out);
                stdBytes = out.toByteArray();
            }
            long stdMs = (System.nanoTime() - t1) / 1_000_000L;

            System.out.printf("BENCH (host JVM, %dx %dx%d): FastAlphaPngEncoder=%d ms (%d B), ImageIO=%d ms (%d B), speedup=%.2fx%n",
                    runs, w, h, fastMs, fastBytes.length, stdMs, stdBytes.length,
                    stdMs / (double) Math.max(1L, fastMs));
            check(fastMs < stdMs, "FastAlphaPngEncoder is faster than standard ImageIO PNG encoder on host JVM");
        } finally {
            fast.close();
        }
    }

    private static void testVideoFrameMemoPreFilter() throws Exception {
        VideoFrameMemo memo = new VideoFrameMemo(1024 * 1024);
        int w = 405, h = 720;
        int[] thumbA = new int[4096];
        int[] thumbB = new int[4096];
        Random rng = new Random(42);
        for (int i = 0; i < 4096; i++) {
            thumbA[i] = rng.nextInt();
            thumbB[i] = thumbA[i] ^ 0x00010101;
        }
        long sigA = VideoFrameMemo.thumbSignature("ArcSoft", w, h, thumbA);
        long sigB = VideoFrameMemo.thumbSignature("ArcSoft", w, h, thumbB);
        check(sigA != sigB, "Distinct thumbnails produce distinct thumbSignatures");
        check(!memo.mightMatch(sigA), "Empty memo returns mightMatch=false");

        int[] pixels = new int[w * h];
        Arrays.fill(pixels, 0xFF224466);
        String keyA = memo.key("ArcSoft", w, h, pixels);
        byte[] fakePng = new byte[] {1, 2, 3, 4};
        memo.put(keyA, fakePng, sigA);

        check(memo.mightMatch(sigA), "Memo reports mightMatch=true for cached thumbSignature");
        check(!memo.mightMatch(sigB), "Memo reports mightMatch=false for uncached thumbSignature");
        check(memo.get(keyA) == fakePng, "Exact key returns cached PNG");

        // Collision safety: same thumbSignature but different full-res pixels must NOT hit
        int[] pixelsOther = Arrays.copyOf(pixels, pixels.length);
        pixelsOther[12345] ^= 1;
        String keyOther = memo.key("ArcSoft", w, h, pixelsOther);
        check(memo.get(keyOther) == null, "Different full-res pixels with same thumbSig never false-hit");

        memo.put(keyA, fakePng, sigB);
        check(!memo.mightMatch(sigA) && memo.mightMatch(sigB),
                "Replacing a signature removes the old index");
        memo.put(keyA, fakePng);
        check(!memo.mightMatch(sigB), "Unindexed replacement removes previous signature");
        // Eviction test
        VideoFrameMemo tiny = new VideoFrameMemo(4);
        tiny.put("k1", new byte[] {1, 2, 3, 4}, sigA);
        check(tiny.mightMatch(sigA), "Tiny memo has sigA before eviction");
        tiny.put("k2", new byte[] {5, 6, 7, 8}, sigB);
        check(!tiny.mightMatch(sigA) && tiny.mightMatch(sigB), "Eviction drops evicted thumbSignature cleanly");
    }

    private static void testVideoTemporalPropagatorZeroShift() {
        int[] ref = new int[VideoTemporalPropagator.THUMB_LEN];
        int[] shimmer = new int[VideoTemporalPropagator.THUMB_LEN];
        for (int i = 0; i < ref.length; i++) {
            int gx = i % 64, gy = i / 64;
            // High-contrast structured texture so any non-zero shift incurs large SAD.
            int base = (((gx * 37 + gy * 91) ^ (gx * gy * 13)) & 0x7F) + 64;
            ref[i] = 0xFF000000 | (base << 16) | (base << 8) | base;
            int noisy = Math.min(255, base + 6); // Uniform brightness shimmer (zero spatial shift)
            shimmer[i] = 0xFF000000 | (noisy << 16) | (noisy << 8) | noisy;
        }
        VideoTemporalPropagator.MotionPlan plan =
                VideoTemporalPropagator.analyze(ref, shimmer, 200_000L, true);
        check(plan.decision == VideoTemporalPropagator.Decision.REUSE_EXACT
                        && "zero_shift_coherent".equals(plan.reason),
                "Zero-shift shimmer reuses keyframe with reason=zero_shift_coherent (got "
                        + plan.decision + "/" + plan.reason + ")");

        // Localized occlusion must STILL trigger fresh KEYFRAME_DETECT
        int[] occluded = Arrays.copyOf(ref, ref.length);
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                occluded[y * 64 + x] = 0xFFFFFFFF;
            }
        }
        VideoTemporalPropagator.MotionPlan occPlan =
                VideoTemporalPropagator.analyze(ref, occluded, 200_000L, true);
        check(occPlan.decision == VideoTemporalPropagator.Decision.KEYFRAME_DETECT,
                "Localized occlusion strictly triggers KEYFRAME_DETECT (got " + occPlan.decision + "/" + occPlan.reason + ")");

        // Scene change must STILL trigger fresh KEYFRAME_DETECT
        int[] cut = new int[ref.length];
        Arrays.fill(cut, 0xFFEEEEEE);
        VideoTemporalPropagator.MotionPlan cutPlan =
                VideoTemporalPropagator.analyze(ref, cut, 200_000L, true);
        check(cutPlan.decision == VideoTemporalPropagator.Decision.KEYFRAME_DETECT
                        && "scene_change".equals(cutPlan.reason),
                "Scene change strictly triggers KEYFRAME_DETECT/scene_change");

        // Max age must STILL trigger fresh KEYFRAME_DETECT
        VideoTemporalPropagator.MotionPlan agePlan =
                VideoTemporalPropagator.analyze(ref, shimmer, VideoTemporalPropagator.MAX_PROPAGATE_AGE_US, true);
        check(agePlan.decision == VideoTemporalPropagator.Decision.KEYFRAME_DETECT
                        && "max_age".equals(agePlan.reason),
                "Max age strictly triggers KEYFRAME_DETECT/max_age");
    }
}
