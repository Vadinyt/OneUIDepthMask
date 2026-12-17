package dev.denver.dressroomadvanced;

/**
 * Pure-Java deterministic generation state machine for video depth masks.
 * Thread-safe via synchronized transitions and immutable Snapshot reads.
 * Rejects stale worker results using monotonic job identifiers.
 */
final class VideoGenerationState {
    enum State {
        IDLE,
        SOURCE_SELECTED,
        VALIDATING,
        CACHE_LOOKUP,
        GENERATING,
        PARTIALLY_READY,
        READY,
        APPLIED,
        CANCELLED,
        FAILED,
        INVALID_GEOMETRY,
        SUPERSEDED;

        boolean isTerminal() {
            return this == CANCELLED || this == FAILED || this == INVALID_GEOMETRY || this == SUPERSEDED;
        }

        boolean isActive() {
            return this == SOURCE_SELECTED || this == VALIDATING || this == CACHE_LOOKUP
                    || this == GENERATING || this == PARTIALLY_READY;
        }

        boolean hasPreview() {
            return this == PARTIALLY_READY || this == READY || this == APPLIED;
        }

        String wireName() {
            return switch (this) {
                case IDLE -> "idle";
                case SOURCE_SELECTED -> "source_selected";
                case VALIDATING -> "validating";
                case CACHE_LOOKUP -> "cache_lookup";
                case GENERATING -> "generating";
                case PARTIALLY_READY -> "partially_ready";
                case READY -> "ready";
                case APPLIED -> "applied";
                case CANCELLED -> "cancelled";
                case FAILED -> "failed";
                case INVALID_GEOMETRY -> "invalid_geometry";
                case SUPERSEDED -> "superseded";
            };
        }
    }

    record Snapshot(long jobId, State state, String sourceKey, int completed, int total,
                    int detections, int reused, boolean previewReady, String message) {
        boolean isStale(long currentJobId) {
            return jobId != currentJobId;
        }
    }

    private long nextJobId;
    private long activeJobId;
    private State state = State.IDLE;
    private String sourceKey = "";
    private int completed, total, detections, reused;
    private boolean previewReady;
    private String message = "";

    static boolean canTransition(State from, State to) {
        if (from == to) return true;
        if (to == State.SOURCE_SELECTED || to == State.SUPERSEDED || to == State.IDLE) return true;
        return switch (from) {
            case IDLE -> to == State.SOURCE_SELECTED || to == State.CACHE_LOOKUP;
            case SOURCE_SELECTED -> to == State.VALIDATING || to == State.CANCELLED
                    || to == State.FAILED || to == State.INVALID_GEOMETRY;
            case VALIDATING -> to == State.CACHE_LOOKUP || to == State.INVALID_GEOMETRY
                    || to == State.CANCELLED || to == State.FAILED;
            case CACHE_LOOKUP -> to == State.GENERATING || to == State.READY
                    || to == State.APPLIED || to == State.CANCELLED || to == State.FAILED;
            case GENERATING -> to == State.PARTIALLY_READY || to == State.READY
                    || to == State.CANCELLED || to == State.FAILED || to == State.INVALID_GEOMETRY;
            case PARTIALLY_READY -> to == State.PARTIALLY_READY || to == State.READY
                    || to == State.APPLIED || to == State.CANCELLED || to == State.FAILED;
            case READY -> to == State.APPLIED || to == State.CANCELLED || to == State.FAILED;
            case APPLIED -> to == State.CANCELLED || to == State.FAILED || to == State.CACHE_LOOKUP;
            case CANCELLED, FAILED, INVALID_GEOMETRY, SUPERSEDED ->
                    to == State.SOURCE_SELECTED || to == State.VALIDATING || to == State.CACHE_LOOKUP;
        };
    }

    synchronized Snapshot selectSource(String newSourceKey) {
        String safe = newSourceKey == null ? "" : newSourceKey;
        activeJobId = ++nextJobId;
        sourceKey = safe;
        state = safe.isEmpty() ? State.IDLE : State.SOURCE_SELECTED;
        completed = total = detections = reused = 0;
        previewReady = false;
        message = "";
        return snapshotLocked();
    }

    synchronized boolean transition(long jobId, State target, String detail) {
        if (jobId != activeJobId) return false;
        if (!canTransition(state, target)) return false;
        state = target;
        if (detail != null) message = detail;
        if (target == State.PARTIALLY_READY || target == State.READY || target == State.APPLIED) {
            previewReady = true;
        } else if (target == State.CANCELLED || target == State.FAILED
                || target == State.INVALID_GEOMETRY || target == State.SUPERSEDED || target == State.IDLE) {
            previewReady = false;
        }
        return true;
    }

    synchronized boolean progress(long jobId, int done, int count, int detected, int reuseCount, boolean hasFirstPreview) {
        if (jobId != activeJobId) return false;
        if (state != State.GENERATING && state != State.PARTIALLY_READY) return false;
        completed = Math.max(0, done);
        total = Math.max(0, count);
        detections = Math.max(0, detected);
        reused = Math.max(0, reuseCount);
        if (hasFirstPreview) {
            previewReady = true;
            if (state == State.GENERATING) state = State.PARTIALLY_READY;
        }
        return true;
    }

    synchronized boolean promoteApplied(long jobId) {
        if (jobId != activeJobId) return false;
        if (state != State.READY && state != State.PARTIALLY_READY) return false;
        state = State.APPLIED;
        previewReady = true;
        return true;
    }

    synchronized boolean cancel(long jobId, String reason) {
        if (jobId != activeJobId) return false;
        state = State.CANCELLED;
        previewReady = false;
        message = reason == null ? "cancelled" : reason;
        return true;
    }

    synchronized boolean matches(long jobId, String key) {
        return jobId == activeJobId && sourceKey.equals(key == null ? "" : key);
    }

    synchronized long activeJobId() {
        return activeJobId;
    }

    synchronized Snapshot snapshot() {
        return snapshotLocked();
    }

    private Snapshot snapshotLocked() {
        return new Snapshot(activeJobId, state, sourceKey, completed, total, detections, reused, previewReady, message);
    }
}
