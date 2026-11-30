package dev.denver.dressroomadvanced;

/** A bounded timeline using actual media presentation timestamps (microseconds). */
final class VideoMaskTimeline {
    private final long[] pts;
    private final long durationUs;
    VideoMaskTimeline(long[] timestampsUs, long durationUs) {
        if (timestampsUs == null || timestampsUs.length == 0 || durationUs <= 0)
            throw new IllegalArgumentException("Empty timeline");
        pts = timestampsUs.clone();
        long previous = -1;
        for (long t : pts) {
            if (t <= previous || t >= durationUs)
                throw new IllegalArgumentException("Invalid timestamp order/range");
            previous = t;
        }
        this.durationUs = durationUs;
    }
    /** Select the last presented frame, never extrapolate or invent looping. */
    int frameAtMs(int positionMs) {
        if (positionMs < 0) return -1;
        long us = positionMs * 1000L;
        if (us >= durationUs || us < pts[0]) return -1;
        int index = java.util.Arrays.binarySearch(pts, us);
        return index >= 0 ? index : -index - 2;
    }
    int count() { return pts.length; }
    long timestampUs(int index) { return pts[index]; }
}
