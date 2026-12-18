package dev.denver.dressroomadvanced;

/**
 * Pure-Java hybrid keyframe scheduling and motion-compensated alpha-mask propagation (v0.5.9).
 *
 * Uses a 4x4 spatial block grid over 64x64 thumbnails (16x16 px per block) with bounded
 * block-matching translation estimation (radius +/-4 thumbnail px) to distinguish:
 *   - REUSE_EXACT: static/near-static frames (no detector call, no warp)
 *   - PROPAGATE_SHIFT: coherent translation with high confidence (fast integer/edge-clamped warp)
 *   - KEYFRAME_DETECT: first frame, scene cut, occlusion/high residual, low confidence, or max age
 *
 * Zero Android dependencies so every threshold and warp path is directly host-tested.
 */
final class VideoTemporalPropagator {
    static final int THUMB_SIDE = 64;
    static final int THUMB_LEN = THUMB_SIDE * THUMB_SIDE;
    static final int GRID = 4;
    static final int BLOCK = THUMB_SIDE / GRID; // 16
    static final int SEARCH_RADIUS = 4;
    static final long MAX_PROPAGATE_AGE_US = 625_000L; // Force fresh ArcSoft keyframe at least every 625 ms.
    static final long MAX_EXACT_AGE_US = 750_000L;
    static final int SCENE_CHANGE_SCORE = VideoFramePolicy.SCENE_CHANGE_SCORE; // 28
    static final int EXACT_MEAN_MAX = 4;
    static final int EXACT_BLOCK_MAX = 24;
    static final int PROPAGATE_RESIDUAL_MAX = 11;
    static final int PROPAGATE_BLOCK_RESIDUAL_MAX = 22;
    static final double PROPAGATE_MIN_CONFIDENCE = 0.72;
    static final String ALGO_VERSION = "v066_zero_shift";

    enum Decision {
        KEYFRAME_DETECT,
        REUSE_EXACT,
        PROPAGATE_SHIFT
    }

    static final class MotionPlan {
        final Decision decision;
        final int globalScore;
        final int maxBlockResidual;
        final int meanResidual;
        final int shiftThumbX;
        final int shiftThumbY;
        final double confidence;
        final String reason;

        MotionPlan(
                Decision decision,
                int globalScore,
                int maxBlockResidual,
                int meanResidual,
                int shiftThumbX,
                int shiftThumbY,
                double confidence,
                String reason) {
            this.decision = decision;
            this.globalScore = globalScore;
            this.maxBlockResidual = maxBlockResidual;
            this.meanResidual = meanResidual;
            this.shiftThumbX = shiftThumbX;
            this.shiftThumbY = shiftThumbY;
            this.confidence = confidence;
            this.reason = reason;
        }
    }

    private VideoTemporalPropagator() {}

    static MotionPlan analyze(int[] reference, int[] current, long ageUs, boolean referenceUseful) {
        if (reference == null || current == null
                || reference.length != THUMB_LEN || current.length != THUMB_LEN
                || !referenceUseful) {
            return new MotionPlan(Decision.KEYFRAME_DETECT, 255, 255, 255, 0, 0, 0.0, "no_reference");
        }
        if (ageUs <= 0L) {
            return new MotionPlan(Decision.KEYFRAME_DETECT, 255, 255, 255, 0, 0, 0.0, "non_positive_age");
        }

        int globalScore = VideoFramePolicy.motionScore(reference, current);
        if (globalScore >= SCENE_CHANGE_SCORE) {
            return new MotionPlan(Decision.KEYFRAME_DETECT, globalScore, 255, globalScore, 0, 0, 0.0, "scene_change");
        }

        if (ageUs < MAX_EXACT_AGE_US
                && globalScore <= EXACT_MEAN_MAX
                && VideoFramePolicy.reuseAdaptive(reference, current, ageUs)) {
            int maxBlk = VideoFramePolicy.maxBlockMotionScore(reference, current);
            return new MotionPlan(Decision.REUSE_EXACT, globalScore, maxBlk, globalScore, 0, 0, 1.0, "static_reuse");
        }

        if (ageUs >= MAX_PROPAGATE_AGE_US) {
            return new MotionPlan(Decision.KEYFRAME_DETECT, globalScore, 255, globalScore, 0, 0, 0.0, "max_age");
        }

        // Coarse global translation search using 4x4 sampled stride inside [-SEARCH_RADIUS, +SEARCH_RADIUS].
        int bestDx = 0, bestDy = 0;
        int bestMean = Integer.MAX_VALUE;
        for (int dy = -SEARCH_RADIUS; dy <= SEARCH_RADIUS; dy++) {
            for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx++) {
                int sad = meanShiftedDelta(reference, current, dx, dy, 2);
                if (sad < bestMean || (sad == bestMean && (Math.abs(dx) + Math.abs(dy) < Math.abs(bestDx) + Math.abs(bestDy)))) {
                    bestMean = sad;
                    bestDx = dx;
                    bestDy = dy;
                }
            }
        }

        // Refine block residuals under the winning translation vector to catch occlusions/non-rigid motion.
        int maxBlockRes = 0;
        long totalBlockRes = 0L;
        int coherentBlocks = 0;
        for (int by = 0; by < GRID; by++) {
            for (int bx = 0; bx < GRID; bx++) {
                int blkRes = blockShiftedDelta(reference, current, bx, by, bestDx, bestDy);
                totalBlockRes += blkRes;
                if (blkRes > maxBlockRes) maxBlockRes = blkRes;
                if (blkRes <= PROPAGATE_BLOCK_RESIDUAL_MAX) coherentBlocks++;
            }
        }
        int meanRes = (int) (totalBlockRes / (GRID * GRID));
        double confidence = Math.max(0.0, Math.min(1.0,
                (coherentBlocks / (double) (GRID * GRID)) * (1.0 - Math.min(1.0, meanRes / 48.0))));

        boolean nonZeroShift = (bestDx != 0 || bestDy != 0);
        if (nonZeroShift
                && meanRes <= PROPAGATE_RESIDUAL_MAX
                && maxBlockRes <= PROPAGATE_BLOCK_RESIDUAL_MAX
                && confidence >= PROPAGATE_MIN_CONFIDENCE
                && meanRes < globalScore) {
            return new MotionPlan(
                    Decision.PROPAGATE_SHIFT,
                    globalScore,
                    maxBlockRes,
                    meanRes,
                    bestDx,
                    bestDy,
                    confidence,
                    "coherent_shift");
        }

        // v0.6.6: When the winning global shift is (0, 0) and every block stays coherent with
        // low shimmer residual, reuse the last real keyframe instead of falling through to
        // low_confidence and paying a full ~433 ms ArcSoft detection. Never weakens occlusion,
        // scene-cut, or max_age gates.
        if (!nonZeroShift
                && globalScore <= 10
                && meanRes <= 8
                && maxBlockRes <= 18
                && confidence >= 0.875) {
            return new MotionPlan(
                    Decision.REUSE_EXACT,
                    globalScore,
                    maxBlockRes,
                    meanRes,
                    0,
                    0,
                    confidence,
                    "zero_shift_coherent");
        }

        return new MotionPlan(
                Decision.KEYFRAME_DETECT,
                globalScore,
                maxBlockRes,
                meanRes,
                bestDx,
                bestDy,
                confidence,
                maxBlockRes > PROPAGATE_BLOCK_RESIDUAL_MAX ? "occlusion_or_local_motion" : "low_confidence");
    }

    // Extra conservative subject-guided path. Keep the existing whole-frame scene gate and
    // shorter refresh interval; never extend the age of the last real ArcSoft keyframe.
    static final long SUBJECT_MAX_AGE_US = 500_000L;
    private static final int SUBJECT_MIN_PIXELS = 64;
    private static final int SUBJECT_PAD = 2;

    /** Project all non-trivial alpha into thumbnail cells, then protect the surrounding contour. */
    static boolean[] subjectRegion(int[] mask, int width, int height) {
        if (mask == null || width <= 0 || height <= 0 || (long) width * height != mask.length) return null;
        boolean[] occupied = new boolean[THUMB_LEN];
        for (int y = 0; y < height; y++) {
            int ty = (int) ((long) y * THUMB_SIDE / height);
            for (int x = 0; x < width; x++) {
                if ((mask[y * width + x] >>> 24) > 32) {
                    int tx = (int) ((long) x * THUMB_SIDE / width);
                    occupied[ty * THUMB_SIDE + tx] = true;
                }
            }
        }
        boolean[] region = new boolean[THUMB_LEN];
        int foreground = 0;
        for (int i = 0; i < THUMB_LEN; i++) {
            if (!occupied[i]) continue;
            foreground++;
            int x = i % THUMB_SIDE, y = i / THUMB_SIDE;
            for (int yy = Math.max(0, y - SUBJECT_PAD); yy <= Math.min(THUMB_SIDE - 1, y + SUBJECT_PAD); yy++) {
                java.util.Arrays.fill(region, yy * THUMB_SIDE + Math.max(0, x - SUBJECT_PAD),
                        yy * THUMB_SIDE + Math.min(THUMB_SIDE - 1, x + SUBJECT_PAD) + 1, true);
            }
        }
        return foreground >= SUBJECT_MIN_PIXELS && foreground < THUMB_LEN * 9 / 10 ? region : null;
    }

    static MotionPlan analyze(int[] reference, int[] current, long ageUs, boolean referenceUseful,
                              boolean[] region) {
        MotionPlan normal = analyze(reference, current, ageUs, referenceUseful);
        if (normal.decision != Decision.KEYFRAME_DETECT || region == null || region.length != THUMB_LEN
                || !referenceUseful || ageUs <= 0 || ageUs >= SUBJECT_MAX_AGE_US
                || normal.globalScore >= SCENE_CHANGE_SCORE) return normal;
        // Unaligned background may move, but a very strong localized change can signal a new subject.
        if (VideoFramePolicy.maxBlockMotionScore(reference, current) > 48) return normal;
        int n = 0;
        for (boolean included : region) if (included) n++;
        if (n < SUBJECT_MIN_PIXELS || n >= THUMB_LEN) return normal;
        int[] points = new int[n];
        int next = 0;
        for (int i = 0; i < region.length; i++) if (region[i]) points[next++] = i;
        RegionScore still = regionScore(reference, current, points, 0, 0);
        if (still.safe()) {
            return new MotionPlan(Decision.REUSE_EXACT, normal.globalScore, still.max, still.mean(),
                    0, 0, 1.0, "subject_static");
        }
        // Permit modest interior movement only when a thick band on BOTH sides of
        // the last detected silhouette is stable. Never propagate from another warp.
        if (ageUs <= 300_000L && still.mean() <= 10 && still.max <= 96
                && stableContour(reference, current, region, points)) {
            return new MotionPlan(Decision.REUSE_EXACT, normal.globalScore, still.max, still.mean(),
                    0, 0, 1.0 - still.mean() / 48.0, "stable_contour");
        }
        RegionScore best = still;
        int bestDx = 0, bestDy = 0, second = Integer.MAX_VALUE;
        for (int dy = -SEARCH_RADIUS; dy <= SEARCH_RADIUS; dy++) {
            for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx++) {
                if (dx == 0 && dy == 0) continue;
                RegionScore candidate = regionScore(reference, current, points, dx, dy);
                if (candidate.sum < best.sum) {
                    second = best.sum;
                    best = candidate;
                    bestDx = dx; bestDy = dy;
                } else if (candidate.sum < second) second = candidate.sum;
            }
        }
        // Require unique best translation (reject repeating textures) and a strict contour match.
        if ((bestDx != 0 || bestDy != 0) && best.safe() && second != Integer.MAX_VALUE
                && (long) second - best.sum >= 2L * n && (long) still.sum - best.sum >= 2L * n) {
            return new MotionPlan(Decision.PROPAGATE_SHIFT, normal.globalScore, best.max, best.mean(),
                    bestDx, bestDy, 1.0 - best.mean() / 48.0, "subject_shift");
        }
        return normal;
    }

    private static boolean stableContour(int[] ref, int[] cur, boolean[] region, int[] points) {
        int border = 0, sum = 0, interior = 0, changed = 0;
        for (int i : points) {
            int x = i % THUMB_SIDE, y = i / THUMB_SIDE;
            boolean edge = x < 4 || y < 4 || x >= THUMB_SIDE - 4 || y >= THUMB_SIDE - 4;
            for (int dy = -4; !edge && dy <= 4; dy++) {
                for (int dx = -4; dx <= 4; dx++) {
                    if (!region[i + dy * THUMB_SIDE + dx]) { edge = true; break; }
                }
            }
            int delta = pixelDelta(ref[i], cur[i]);
            if (edge) {
                if (delta > 18) return false;
                sum += delta;
                border++;
            } else {
                interior++;
                if (delta > 24) changed++;
            }
        }
        return border >= 64 && sum <= 3 * border && interior >= 64 && changed * 10 <= interior;
    }

    private static final class RegionScore {
        final int sum, changed, max, count;
        RegionScore(int sum, int changed, int max, int count) {
            this.sum = sum; this.changed = changed; this.max = max; this.count = count;
        }
        int mean() { return sum / count; }
        boolean safe() { return sum <= 4L * count && changed * 50L <= count && max <= 32; }
    }

    private static RegionScore regionScore(int[] ref, int[] cur, int[] points, int dx, int dy) {
        int sum = 0, changed = 0, max = 0;
        for (int i : points) {
            int x = i % THUMB_SIDE + dx, y = i / THUMB_SIDE + dy;
            // Avoid clipping the subject or accepting less overlap as a better candidate.
            if (x < 0 || x >= THUMB_SIDE || y < 0 || y >= THUMB_SIDE)
                return new RegionScore(Integer.MAX_VALUE, points.length, 255, points.length);
            int d = pixelDelta(ref[i], cur[y * THUMB_SIDE + x]);
            sum += d;
            if (d > 16) changed++;
            max = Math.max(max, d);
        }
        return new RegionScore(sum, changed, max, points.length);
    }

    /** Same coverage gate used for newly detected alpha masks in the broker. */
    static boolean hasUsefulCoverage(int[] mask, int width, int height) {
        if (mask == null || width <= 0 || height <= 0 || (long) width * height != mask.length) return false;
        int covered = 0, sampled = 0;
        for (int y = 0; y < height; y += 4) {
            for (int x = 0; x < width; x += 4) {
                sampled++;
                if ((mask[y * width + x] >>> 24) > 127) covered++;
            }
        }
        return sampled > 0 && covered < sampled * 0.98 && covered > sampled * 0.005;
    }

    /** Scales a thumbnail-space translation vector (64x64) to target mask dimensions (width x height). */
    static int scaleShiftX(int thumbDx, int maskWidth) {
        return Math.round(thumbDx * (maskWidth / (float) THUMB_SIDE));
    }

    static int scaleShiftY(int thumbDy, int maskHeight) {
        return Math.round(thumbDy * (maskHeight / (float) THUMB_SIDE));
    }

    /**
     * Shifts an ARGB_8888 mask array by (shiftX, shiftY) into a reusable destination buffer.
     * Out-of-bounds pixels are cleared to transparent (0x00000000) to prevent edge smearing/ghosting.
     */
    static void propagateMaskPixels(int[] src, int width, int height, int shiftX, int shiftY, int[] dst) {
        if (src == null || dst == null || width <= 0 || height <= 0) return;
        int len = width * height;
        if (src.length < len || dst.length < len) return;
        for (int y = 0; y < height; y++) {
            int sy = y - shiftY;
            int dstRow = y * width;
            if (sy < 0 || sy >= height) {
                java.util.Arrays.fill(dst, dstRow, dstRow + width, 0);
                continue;
            }
            int srcRow = sy * width;
            for (int x = 0; x < width; x++) {
                int sx = x - shiftX;
                dst[dstRow + x] = (sx < 0 || sx >= width) ? 0 : src[srcRow + sx];
            }
        }
    }

    private static int meanShiftedDelta(int[] ref, int[] cur, int dx, int dy, int step) {
        long sum = 0L;
        int count = 0;
        int minY = Math.max(0, -dy);
        int maxY = Math.min(THUMB_SIDE, THUMB_SIDE - dy);
        int minX = Math.max(0, -dx);
        int maxX = Math.min(THUMB_SIDE, THUMB_SIDE - dx);
        for (int y = minY; y < maxY; y += step) {
            int rRow = y * THUMB_SIDE;
            int cRow = (y + dy) * THUMB_SIDE;
            for (int x = minX; x < maxX; x += step) {
                sum += pixelDelta(ref[rRow + x], cur[cRow + x + dx]);
                count++;
            }
        }
        return count == 0 ? 255 : (int) (sum / count);
    }

    private static int blockShiftedDelta(int[] ref, int[] cur, int bx, int by, int dx, int dy) {
        int startX = bx * BLOCK;
        int startY = by * BLOCK;
        long sum = 0L;
        int count = 0;
        for (int y = startY; y < startY + BLOCK; y += 2) {
            int cy = y + dy;
            if (cy < 0 || cy >= THUMB_SIDE) continue;
            int rRow = y * THUMB_SIDE;
            int cRow = cy * THUMB_SIDE;
            for (int x = startX; x < startX + BLOCK; x += 2) {
                int cx = x + dx;
                if (cx < 0 || cx >= THUMB_SIDE) continue;
                sum += pixelDelta(ref[rRow + x], cur[cRow + cx]);
                count++;
            }
        }
        return count == 0 ? 255 : (int) (sum / count);
    }

    private static int pixelDelta(int a, int b) {
        int r = Math.abs((a >> 16 & 255) - (b >> 16 & 255));
        int g = Math.abs((a >> 8 & 255) - (b >> 8 & 255));
        int blue = Math.abs((a & 255) - (b & 255));
        return Math.max(r, Math.max(g, blue));
    }
}
