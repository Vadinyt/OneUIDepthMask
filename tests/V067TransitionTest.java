package dev.denver.dressroomadvanced;

/**
 * Host-JVM behavioral verification for OneUIDepthMask v0.6.7 EditorTransitionPolicy.
 * Verifies security, authentication, accessibility, rotation, cancellation, timeout,
 * null-backup-PFD fallback, and non-sensitive diagnostic formatting.
 */
public final class V067TransitionTest {
    private static int passed = 0;

    private static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL: " + label);
        passed++;
        System.out.println("PASS: " + label);
    }

    public static void main(String[] args) {
        // 1. SDK & intent scoping
        check(!EditorTransitionPolicy.isSupportedSdk(35), "Rejects SDK < 36");
        check(EditorTransitionPolicy.isSupportedSdk(36), "Accepts SDK 36");
        check(EditorTransitionPolicy.isSupportedSdk(37), "Accepts SDK 37 (Android 17 / One UI 9)");

        check(EditorTransitionPolicy.shouldInstrumentIntent(
                EditorTransitionPolicy.ACTION_SHOW_LOCK_EDITOR,
                EditorTransitionPolicy.EDITOR_PACKAGE),
                "Accepts exact SHOW_LOCK_EDITOR + dressroom intent");
        check(!EditorTransitionPolicy.shouldInstrumentIntent(
                "android.intent.action.MAIN",
                EditorTransitionPolicy.EDITOR_PACKAGE),
                "Rejects unrelated action");
        check(!EditorTransitionPolicy.shouldInstrumentIntent(
                EditorTransitionPolicy.ACTION_SHOW_LOCK_EDITOR,
                "com.example.other"),
                "Rejects unrelated target package");
        check(!EditorTransitionPolicy.shouldInstrumentIntent(null, null),
                "Rejects null intent fields");

        // 2. Accessibility & power-saving policy gates
        check(EditorTransitionPolicy.isAnimationAllowed(false, false),
                "Allows animation when remove_animations=false and UPS=false");
        check(!EditorTransitionPolicy.isAnimationAllowed(true, false),
                "Blocks animation when remove_animations=true (accessibility respected)");
        check(!EditorTransitionPolicy.isAnimationAllowed(false, true),
                "Blocks animation in ultra power saving mode");

        check(EditorTransitionPolicy.canApplyNativeOpenTransition(false, false, false, true), "Real unlocked valid editor permits override");
        check(!EditorTransitionPolicy.canApplyNativeOpenTransition(true, false, false, true), "Real device lock blocks override");
        check(!EditorTransitionPolicy.canApplyNativeOpenTransition(false, true, false, true), "Real accessibility blocks override");
        check(!EditorTransitionPolicy.canApplyNativeOpenTransition(false, false, true, true), "Real power save blocks override");
        check(!EditorTransitionPolicy.canApplyNativeOpenTransition(false, false, false, false), "Invalid editor blocks override");
        // 3. Post-auth transition authorization matrix
        check(EditorTransitionPolicy.canApplyPostAuthTransition(
                true, false, false, false, false, false, true, 1200L),
                "Authorizes post-auth native transition under valid conditions");
        check(!EditorTransitionPolicy.canApplyPostAuthTransition(
                false, false, false, false, false, false, true, 1200L),
                "Denies transition before authentication succeeds");
        check(!EditorTransitionPolicy.canApplyPostAuthTransition(
                true, true, false, false, false, false, true, 1200L),
                "Denies transition while keyguard is still locked");
        check(!EditorTransitionPolicy.canApplyPostAuthTransition(
                true, false, true, false, false, false, true, 1200L),
                "Denies transition when cancelled");
        check(!EditorTransitionPolicy.canApplyPostAuthTransition(
                true, false, false, true, false, false, true, 1200L),
                "Denies transition when rotation changed during auth");
        check(!EditorTransitionPolicy.canApplyPostAuthTransition(
                true, false, false, false, true, false, true, 1200L),
                "Denies transition when remove_animations=true");
        check(!EditorTransitionPolicy.canApplyPostAuthTransition(
                true, false, false, false, false, false, false, 1200L),
                "Denies transition without valid target surface");
        check(!EditorTransitionPolicy.canApplyPostAuthTransition(
                true, false, false, false, false, false, true, EditorTransitionPolicy.MAX_AUTH_WAIT_MS + 1L),
                "Denies stale transition after timeout");

        // 4. Lifecycle state machine
        EditorTransitionPolicy.State s = EditorTransitionPolicy.State.IDLE;
        s = EditorTransitionPolicy.nextState(s, "request");
        check(s == EditorTransitionPolicy.State.REQUESTED, "IDLE -> REQUESTED");
        s = EditorTransitionPolicy.nextState(s, "await_auth");
        check(s == EditorTransitionPolicy.State.AWAITING_AUTH, "REQUESTED -> AWAITING_AUTH");
        s = EditorTransitionPolicy.nextState(s, "auth_ok");
        check(s == EditorTransitionPolicy.State.AUTH_SUCCEEDED, "AWAITING_AUTH -> AUTH_SUCCEEDED");
        s = EditorTransitionPolicy.nextState(s, "launch");
        check(s == EditorTransitionPolicy.State.LAUNCHING, "AUTH_SUCCEEDED -> LAUNCHING");
        s = EditorTransitionPolicy.nextState(s, "first_draw");
        check(s == EditorTransitionPolicy.State.FIRST_DRAW, "LAUNCHING -> FIRST_DRAW");

        EditorTransitionPolicy.State rot = EditorTransitionPolicy.nextState(
                EditorTransitionPolicy.State.AWAITING_AUTH, "rotate");
        check(rot == EditorTransitionPolicy.State.ROTATED, "AWAITING_AUTH -> ROTATED");
        check(EditorTransitionPolicy.nextState(rot, "auth_ok") == EditorTransitionPolicy.State.ROTATED,
                "Stale auth_ok ignored after rotation");

        EditorTransitionPolicy.State cxl = EditorTransitionPolicy.nextState(
                EditorTransitionPolicy.State.AWAITING_AUTH, "cancel");
        check(cxl == EditorTransitionPolicy.State.CANCELLED, "AWAITING_AUTH -> CANCELLED");
        check(EditorTransitionPolicy.nextState(cxl, "launch") == EditorTransitionPolicy.State.CANCELLED,
                "Stale launch ignored after cancellation");

        // 5. Null backup PFD fallback check (matches SM-S916B/DS 13:32:01.981 log)
        check(EditorTransitionPolicy.needsNullBackupPfdFallback(false, ""),
                "Triggers native fallback when backupPFD=null and requestId empty");
        check(EditorTransitionPolicy.needsNullBackupPfdFallback(false, null),
                "Triggers native fallback when backupPFD=null and requestId null");
        check(!EditorTransitionPolicy.needsNullBackupPfdFallback(true, ""),
                "Leaves native path intact when backupPFD is present");
        check(!EditorTransitionPolicy.needsNullBackupPfdFallback(false, "67785932"),
                "Leaves native path intact when requestId is non-empty");

        // 6. Non-sensitive diagnostics
        String startDiag = EditorTransitionPolicy.formatStartDiag(true, false, false, 37);
        check(startDiag.contains("dismissKeyguard=true") && startDiag.contains("removeAnim=false")
                && !startDiag.contains("userId") && !startDiag.contains("content://"),
                "Start diagnostic is strictly non-sensitive");
        String gateDiag = EditorTransitionPolicy.formatGateDiag(true, true, false, false);
        check(gateDiag.contains("result=true") && gateDiag.contains("secure=true")
                && gateDiag.contains("canSkipBouncer=false"),
                "Gate diagnostic matches auth-required runtime decision");
        String starterDiag = EditorTransitionPolicy.formatStarterDiag(false, false, false, false);
        check(starterDiag.contains("starter=Legacy") && starterDiag.contains("afterKeyguardGone=false"),
                "Starter diagnostic records LegacyActivityStarterInternalImpl");

        System.out.println("\nALL V067TransitionTest CHECKS PASSED: " + passed + "/" + passed);
    }
}
