package dev.denver.dressroomadvanced;

/**
 * Pure-Java safety, authentication, accessibility, and lifecycle policy for
 * OneUIDepthMask v0.6.7 native lockscreen-to-editor transition handling.
 *
 * Zero Android dependencies so every security, accessibility, cancellation, rotation,
 * and null-backup-PFD rule is directly host-JVM verified.
 */
final class EditorTransitionPolicy {
    static final String ACTION_SHOW_LOCK_EDITOR =
            "com.samsung.dressroom.intent.action.SHOW_LOCK_EDITOR";
    static final String EDITOR_PACKAGE = "com.samsung.android.app.dressroom";
    static final String EDIT_MAIN_ACTIVITY =
            "com.samsung.android.app.dressroom.presentation.preview.activity.EditMainActivity";
    static final String SYSTEMUI_PACKAGE = "com.android.systemui";
    static final String LOG_TAG = "OneUIDepthMask";
    static final long MAX_AUTH_WAIT_MS = 10_000L;

    enum State {
        IDLE,
        REQUESTED,
        AWAITING_AUTH,
        AUTH_SUCCEEDED,
        LAUNCHING,
        FIRST_DRAW,
        CANCELLED,
        ROTATED,
        DISMISSED
    }

    private EditorTransitionPolicy() {}

    static boolean isSupportedSdk(int sdkInt) {
        return sdkInt >= 36;
    }

    /** Strict editor-intent scope check; prevents any global SystemUI interception. */
    static boolean shouldInstrumentIntent(String action, String targetPackage) {
        if (!ACTION_SHOW_LOCK_EDITOR.equals(action)) return false;
        return targetPackage == null || targetPackage.isEmpty()
                || EDITOR_PACKAGE.equals(targetPackage);
    }

    /** Strictly honors accessibility remove_animations and ultra power saving. */
    static boolean isAnimationAllowed(boolean removeAnimations, boolean ultraPowerSaving) {
        return !removeAnimations && !ultraPowerSaving;
    }

    /** Real activity-local inputs; no fabricated cross-process auth or timing state. */
    static boolean canApplyNativeOpenTransition(boolean deviceLocked, boolean removeAnimations,
            boolean powerSave, boolean validActivity) {
        return !deviceLocked && isAnimationAllowed(removeAnimations, powerSave) && validActivity;
    }

    /**
     * Authorizes the genuine post-authentication native compositor transition ONLY when:
     *  - keyguard authentication has succeeded (authenticated && !locked)
     *  - launch was not cancelled or interrupted by rotation/timeout
     *  - accessibility remove_animations and ultra power saving are disabled
     *  - a valid target activity/surface exists
     */
    static boolean canApplyPostAuthTransition(
            boolean authenticated,
            boolean locked,
            boolean cancelled,
            boolean rotationChanged,
            boolean removeAnimations,
            boolean ultraPowerSaving,
            boolean hasValidTarget,
            long elapsedSinceRequestMs) {
        if (!authenticated || locked) return false;
        if (cancelled || rotationChanged) return false;
        if (!isAnimationAllowed(removeAnimations, ultraPowerSaving)) return false;
        if (!hasValidTarget) return false;
        return elapsedSinceRequestMs >= 0L && elapsedSinceRequestMs <= MAX_AUTH_WAIT_MS;
    }

    /**
     * Detects Samsung KeyguardEditModeControllerImpl.getWallpaperBitmap's confirmed
     * null-PFD exit path (OneUIDepthMask-v067-transition.txt 13:32:01.981:
     * backupWallpaperPreviewPFD == null -> BitmapFactory.decodeFileDescriptor(null) -> NPE).
     */
    static boolean needsNullBackupPfdFallback(boolean backupPfdPresent, String requestId) {
        return !backupPfdPresent && (requestId == null || requestId.isEmpty());
    }

    /** Validates lifecycle transitions so stale/cancelled auth callbacks cannot trigger animation. */
    static State nextState(State current, String event) {
        if (current == null) current = State.IDLE;
        if (event == null) return current;
        return switch (event) {
            case "request" -> State.REQUESTED;
            case "await_auth" -> current == State.REQUESTED ? State.AWAITING_AUTH : current;
            case "auth_ok" -> (current == State.AWAITING_AUTH || current == State.REQUESTED)
                    ? State.AUTH_SUCCEEDED : current;
            case "launch" -> (current == State.AUTH_SUCCEEDED || current == State.REQUESTED)
                    ? State.LAUNCHING : current;
            case "first_draw" -> current == State.LAUNCHING ? State.FIRST_DRAW : current;
            case "cancel" -> State.CANCELLED;
            case "rotate" -> (current == State.REQUESTED || current == State.AWAITING_AUTH
                    || current == State.AUTH_SUCCEEDED) ? State.ROTATED : current;
            case "dismiss" -> State.DISMISSED;
            default -> current;
        };
    }

    /** Strictly non-sensitive diagnostic formatting: booleans & timings only (no PII/URI/userId). */
    static String formatStartDiag(boolean dismissKeyguard, boolean removeAnim, boolean ups, int sdk) {
        return "EDITOR_TRANSITION_START dismissKeyguard=" + dismissKeyguard
                + " removeAnim=" + removeAnim
                + " ups=" + ups
                + " sdk=" + sdk;
    }

    static String formatGateDiag(boolean result, boolean secure, boolean canSkipBouncer, boolean removeAnim) {
        return "EDITOR_ANIM_GATE result=" + result
                + " secure=" + secure
                + " canSkipBouncer=" + canSkipBouncer
                + " removeAnim=" + removeAnim;
    }

    static String formatStarterDiag(
            boolean dismissShade,
            boolean afterKeyguardGone,
            boolean hasController,
            boolean removeAnim) {
        return "EDITOR_TRANSITION_STARTER starter=Legacy"
                + " dismissShade=" + dismissShade
                + " afterKeyguardGone=" + afterKeyguardGone
                + " hasController=" + hasController
                + " removeAnim=" + removeAnim;
    }
}
