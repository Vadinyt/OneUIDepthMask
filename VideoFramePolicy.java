package dev.denver.dressroomadvanced;

import java.util.ArrayList;

/**
 * Pure-Java temporal frame sampling and motion-gated mask reuse policy.
 * Distinguishes segmentation sampling rate (typically 4-12 Hz bounded by budget)
 * from the display refresh rate (120 Hz). Uses discrete mask reuse rather than
 * naive alpha blending to avoid subject ghosting.
 */
final class VideoFramePolicy {
    static final long BASE_INTERVAL_US = 125_000L;     // Up to 8 Hz on short/high-motion clips.
    static final long MAX_REUSE_AGE_US = 750_000L;     // Refresh mask at least every 750 ms even when static.
    static final int MAX_SAMPLES = 121;                // Bounded budget per clip.
    static final int SCENE_CHANGE_SCORE = 28;          // Mean max-channel delta threshold for hard cuts/pans.

    private VideoFramePolicy() {}

    static ArrayList<Long> select(Iterable<Long> points, long interval) {
        if (interval <= 0) throw new IllegalArgumentException("Invalid interval");
        ArrayList<Long> out = new ArrayList<>();
        long next = -1;
        for (long pts : points) {
            if (pts < 0) continue;
            if (out.isEmpty()) {
                out.add(pts);
                next = pts + interval;
            } else if (pts >= next) {
                out.add(pts);
                while (next <= pts) next += interval;
            }
        }
        return out;
    }

    /**
     * Produces a bounded candidate timeline adapted to clip duration so short clips
     * receive finer temporal resolution (up to 1 / minIntervalUs Hz) while longer clips
     * stay strictly within maxSamples.
     */
    static ArrayList<Long> selectAdaptive(Iterable<Long> points, long minIntervalUs, int maxSamples) {
        if (minIntervalUs <= 0) throw new IllegalArgumentException("Invalid minIntervalUs");
        if (maxSamples < 2) throw new IllegalArgumentException("maxSamples must be >= 2");
        ArrayList<Long> sorted = new ArrayList<>();
        long first = -1, last = -1;
        for (long pts : points) {
            if (pts < 0) continue;
            if (sorted.isEmpty() || pts > last) {
                sorted.add(pts);
                if (first < 0) first = pts;
                last = pts;
            }
        }
        if (sorted.isEmpty()) return new ArrayList<>();
        if (sorted.size() == 1) return sorted;

        long spanUs = last - first;
        long targetInterval = Math.max(minIntervalUs, (spanUs + maxSamples - 2) / (maxSamples - 1));
        ArrayList<Long> out = select(sorted, targetInterval);
        // Ensure final frame timestamp is represented when within budget.
        if (!out.isEmpty() && out.get(out.size() - 1) != last && out.size() < maxSamples) {
            out.add(last);
        }
        return out;
    }

    /** Computes mean per-pixel max-channel RGB delta (0..255) between two equal-length thumbnails. */
    static int motionScore(int[] reference, int[] now) {
        if (reference == null || now == null || reference.length != now.length || now.length == 0) {
            return 255;
        }
        long sum = 0;
        for (int i = 0; i < now.length; i++) {
            int a = reference[i], b = now[i];
            int r = Math.abs((a >> 16 & 255) - (b >> 16 & 255));
            int g = Math.abs((a >> 8 & 255) - (b >> 8 & 255));
            int blue = Math.abs((a & 255) - (b & 255));
            sum += Math.max(r, Math.max(g, blue));
        }
        return (int) (sum / now.length);
    }

    static boolean isSceneChange(int[] reference, int[] now) {
        return motionScore(reference, now) >= SCENE_CHANGE_SCORE;
    }

    /** Recommends next sampling spacing based on observed thumbnail motion score. */
    static long nextIntervalUs(int motionScore, long baseIntervalUs) {
        long base = Math.max(66_667L, baseIntervalUs); // Cap at 15 Hz upper bound.
        if (motionScore >= 18) return base;
        if (motionScore >= 6) return Math.min(MAX_REUSE_AGE_US, base * 3L / 2L);
        return Math.min(MAX_REUSE_AGE_US, base * 3L);
    }

    // Compare the entire thumbnail with the last actual detector input.
    // Re-run inference at least every 750 ms even on nearly static clips.
    static boolean reuse(int[] reference, int[] now, long ageUs) {
        if (reference == null || now == null || reference.length != now.length
                || now.length == 0 || ageUs <= 0 || ageUs >= MAX_REUSE_AGE_US) return false;
        long sum = 0;
        int changed = 0;
        for (int i = 0; i < now.length; i++) {
            int a = reference[i], b = now[i];
            int r = Math.abs((a >> 16 & 255) - (b >> 16 & 255));
            int g = Math.abs((a >> 8 & 255) - (b >> 8 & 255));
            int blue = Math.abs((a & 255) - (b & 255));
            int d = Math.max(r, Math.max(g, blue));
            sum += d;
            if (d > 12) changed++;
        }
        return sum <= 2L * now.length && changed * 200L <= now.length;
    }
}
