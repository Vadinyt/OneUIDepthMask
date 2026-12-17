package dev.denver.dressroomadvanced;

/**
 * Pure-Java deterministic generation state machine for video depth masks.
 * Single authoritative source of truth for job state, counters, preview readiness,
 * and pending-vs-committed confirmation lifecycle.
 *
 * Canonical progression:
 *   IDLE -> SOURCE_SELECTED -> VALIDATING -> CACHE_LOOKUP -> GENERATING -> PARTIALLY_READY -> READY -> APPLIED
 *
 * Legitimate shortcuts:
 *   CACHE_LOOKUP -> READY (cache hit)
 *   CACHE_LOOKUP -> APPLIED (cache hit for already-committed source)
 *
 * Direct VALIDATING -> GENERATING transitions are intentionally rejected.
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
                    int detections, int reused, boolean previewReady, boolean committed, String message) {
        boolean isStale(long currentJobId) {
            return jobId != currentJobId;
        }

        boolean isActive() {
            return state.isActive();
        }
    }

    private long nextJobId;
    private long activeJobId;
    private State state = State.IDLE;
    private String sourceKey = "";
    private int completed, total, detections, reused;
    private boolean previewReady;
    private boolean committed;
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
        committed = false;
        message = "";
        return snapshotLocked();
    }

    /** Deterministic recovery after :video_depth process recreation. */
    synchronized Snapshot recoverFromRestart(String latestSha, boolean hasValidPack, boolean hasFailedAttempt) {
        String safe = latestSha == null ? "" : latestSha;
        activeJobId = ++nextJobId;
        sourceKey = safe;
        completed = total = detections = reused = 0;
        if (safe.isEmpty()) {
            state = State.IDLE;
            previewReady = false;
            committed = false;
            message = "";
        } else if (hasValidPack) {
            state = State.APPLIED;
            previewReady = true;
            committed = true;
            message = "recovered_ready";
        } else if (hasFailedAttempt) {
            state = State.FAILED;
            previewReady = false;
            committed = true;
            message = "recovered_failed";
        } else {
            state = State.IDLE;
            previewReady = false;
            committed = true;
            message = "recovered_waiting";
        }
        return snapshotLocked();
    }

    synchronized boolean transition(long jobId, State target, String detail) {
        if (jobId != activeJobId) return false;
        // If this job was already confirmed by the user, READY auto-promotes straight to APPLIED.
        State effective = (target == State.READY && committed) ? State.APPLIED : target;
        if (!canTransition(state, effective)) return false;
        state = effective;
        if (detail != null) message = detail;
        if (effective == State.PARTIALLY_READY || effective == State.READY || effective == State.APPLIED) {
            previewReady = true;
        } else if (effective == State.CANCELLED || effective == State.FAILED
                || effective == State.INVALID_GEOMETRY || effective == State.SUPERSEDED || effective == State.IDLE) {
            previewReady = false;
        }
        if (effective == State.APPLIED) committed = true;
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

    /**
     * Records that the user has confirmed wallpaper application for this job.
     * - If READY or PARTIALLY_READY -> transitions immediately to APPLIED.
     * - If still validating/lookup/generating -> keeps active state with committed=true so
     *   editor exit will NOT cancel it and READY will auto-promote to APPLIED.
     */
    synchronized boolean markCommitted(long jobId) {
        if (jobId != activeJobId) return false;
        if (state.isTerminal() || state == State.IDLE) return false;
        committed = true;
        if (state == State.READY || state == State.PARTIALLY_READY) {
            state = State.APPLIED;
            previewReady = true;
        }
        return true;
    }

    synchronized boolean promoteApplied(long jobId) {
        if (jobId != activeJobId) return false;
        if (state == State.APPLIED) {
            committed = true;
            previewReady = true;
            return true;
        }
        if (state != State.READY && state != State.PARTIALLY_READY) return false;
        state = State.APPLIED;
        previewReady = true;
        committed = true;
        return true;
    }

    synchronized boolean shouldCancelOnEditorExit(long jobId) {
        return jobId == activeJobId && state.isActive() && !committed;
    }

    synchronized boolean cancel(long jobId, String reason) {
        if (jobId != activeJobId) return false;
        state = State.CANCELLED;
        previewReady = false;
        message = reason == null ? "cancelled" : reason;
        return true;
    }

    synchronized boolean cancelIfUncommitted(long jobId, String reason) {
        if (!shouldCancelOnEditorExit(jobId)) return false;
        state = State.CANCELLED;
        previewReady = false;
        message = reason == null ? "editor_exit" : reason;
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
        return new Snapshot(activeJobId, state, sourceKey, completed, total, detections, reused,
                previewReady, committed, message);
    }
}
