package dev.denver.dressroomadvanced;

/**
 * Pure-Java deterministic generation state machine for video depth masks.
 *
 * Separates three independent concerns:
 *  1. Segmentation lifecycle (`state`):
 *       IDLE -> SOURCE_SELECTED -> VALIDATING -> CACHE_LOOKUP -> GENERATING -> PARTIALLY_READY -> READY
 *     (plus terminal states CANCELLED, FAILED, INVALID_GEOMETRY, SUPERSEDED).
 *  2. Wallpaper commitment (`committed`):
 *     Whether the user confirmed applying this video source. Confirmation NEVER terminates
 *     segmentation and NEVER prematurely reports APPLIED before a complete validated pack is READY.
 *  3. Runtime activation (`activated` / `State.APPLIED`):
 *     Entered ONLY when BOTH a complete validated pack is READY AND `committed == true`.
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

        boolean isActivated() {
            return state == State.APPLIED;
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
                    || to == State.CANCELLED || to == State.FAILED;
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
        // Validate the direct segmentation transition FIRST (fixes BUG-A: GENERATING -> READY -> APPLIED).
        if (!canTransition(state, target)) return false;
        state = target;
        if (detail != null) message = detail;
        if (target == State.PARTIALLY_READY || target == State.READY || target == State.APPLIED) {
            previewReady = true;
        } else if (target == State.CANCELLED || target == State.FAILED
                || target == State.INVALID_GEOMETRY || target == State.SUPERSEDED || target == State.IDLE) {
            previewReady = false;
        }
        // Only promote to APPLIED once the complete validated pack reaches READY and user confirmed it.
        if (target == State.READY && committed) {
            state = State.APPLIED;
        }
        if (state == State.APPLIED) committed = true;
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
     * Records user confirmation of wallpaper application without terminating ongoing segmentation.
     * - If READY -> immediately promotes to APPLIED (fixes BUG-A & BUG-B).
     * - If GENERATING / PARTIALLY_READY / VALIDATING / CACHE_LOOKUP -> sets committed=true and
     *   keeps the current segmentation state intact so progress updates continue normally and
     *   transition(READY) auto-promotes to APPLIED upon completion.
     */
    synchronized boolean markCommitted(long jobId) {
        if (jobId != activeJobId) return false;
        if (state.isTerminal() || state == State.IDLE) return false;
        committed = true;
        if (state == State.READY) {
            state = State.APPLIED;
            previewReady = true;
        }
        return true;
    }

    /** Explicit runtime activation; allowed only from READY or already APPLIED. */
    synchronized boolean promoteApplied(long jobId) {
        if (jobId != activeJobId) return false;
        if (state == State.APPLIED) {
            committed = true;
            previewReady = true;
            return true;
        }
        if (state != State.READY) return false;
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
