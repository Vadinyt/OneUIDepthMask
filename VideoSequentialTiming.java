package dev.denver.dressroomadvanced;

import java.util.List;

/**
 * Pure-JVM timestamp matching and decoder-only timeout/timing clock for VideoSequentialDecoder (v0.5.9).
 *
 * Kept free of Android framework imports so host CI regression suites exercise the exact
 * production bytecode without mocking MediaCodec.
 */
final class VideoSequentialTiming {
    static final long MAX_DECODE_WALL_MS = 30_000L;
    static final long PTS_TOLERANCE_US = 20_000L;

    private VideoSequentialTiming() {}

    /**
     * Timestamp matcher enforcing absolute PTS tolerance and strict one-to-one target ownership.
     * Targets skipped when decoded PTS advances past (target + toleranceUs) remain unmatched so
     * the caller fills only those exact timestamps via fallback instead of assigning wrong frames.
     */
    static final class TargetMatcher {
        private final List<Long> targetsUs;
        private final long toleranceUs;
        private int nextIdx = 0;
        private int matchedCount = 0;

        TargetMatcher(List<Long> targetsUs, long toleranceUs) {
            this.targetsUs = targetsUs;
            this.toleranceUs = Math.max(0L, toleranceUs);
        }

        /**
         * Returns the matched target timestamp if {@code ptsUs} falls within absolute tolerance
         * of the next pending target, or {@code -1L} if no target owns this frame.
         */
        long matchFrame(long ptsUs) {
            if (targetsUs == null) return -1L;
            while (nextIdx < targetsUs.size() && ptsUs - targetsUs.get(nextIdx) > toleranceUs) {
                nextIdx++;
            }
            if (nextIdx >= targetsUs.size()) return -1L;
            long targetUs = targetsUs.get(nextIdx);
            if (Math.abs(ptsUs - targetUs) <= toleranceUs) {
                nextIdx++;
                matchedCount++;
                return targetUs;
            }
            return -1L;
        }

        boolean isDone() {
            return targetsUs == null || nextIdx >= targetsUs.size();
        }

        boolean isComplete() {
            return targetsUs != null && matchedCount == targetsUs.size();
        }

        int matchedCount() {
            return matchedCount;
        }

        int nextIndex() {
            return nextIdx;
        }
    }

    /**
     * Decoder clock that excludes consumer callback time (segmentation, encoding, ZIP)
     * from both {@code decodeTimeNs} and the bounded decode timeout check.
     */
    static final class DecodeClock {
        private final long startNs;
        private final long maxDecodeNs;
        private long consumerNs = 0L;

        DecodeClock(long startNs, long maxDecodeMs) {
            this.startNs = startNs;
            this.maxDecodeNs = maxDecodeMs * 1_000_000L;
        }

        void addConsumerDurationNs(long durationNs) {
            if (durationNs > 0L) consumerNs += durationNs;
        }

        long decoderElapsedNs(long nowNs) {
            long total = nowNs - startNs;
            long net = total - consumerNs;
            return Math.max(0L, net);
        }

        long consumerTimeNs() {
            return consumerNs;
        }

        boolean isTimedOut(long nowNs) {
            return decoderElapsedNs(nowNs) > maxDecodeNs;
        }
    }
}
