package dev.denver.dressroomadvanced;

final class EditorEntryPolicy {
    static final long WAIT_MS = 1500;
    static final int DURATION_MS = 300;
    enum Action { WAIT, BEGIN, CANCEL }

    static Action decide(long age, boolean focused, boolean unlocked, boolean valid) {
        if (!valid || age < 0 || age >= WAIT_MS) return Action.CANCEL;
        return focused && unlocked ? Action.BEGIN : Action.WAIT;
    }

    // Only the observed Samsung API 37 normal-mode timeout is eligible.
    static long previewDeadline(long stock, int sdk, long sinceLaunch, boolean sameController) {
        return sameController && sdk == 37 && stock == 4000L
                && sinceLaunch >= 0 && sinceLaunch < 100 ? 7500L : stock;
    }

    static boolean needsEntry(boolean bouncer, boolean unlocked, boolean enabled) {
        return bouncer && unlocked && enabled;
    }

    static boolean plugin(String pkg, long sinceStart) {
        return "com.samsung.systemui.lockstar".equals(pkg) && sinceStart >= 0 && sinceStart < 6000;
    }

    // Bound a single visual step during startup stalls. A separate deadline limits total duration.
    static float advance(float previous, long deltaMs, float durationScale) {
        if (!(durationScale > 0f)) return 1f;
        float step = Math.max(0L, deltaMs) / (DURATION_MS * durationScale);
        return Math.min(1f, previous + Math.min(.09f, step));
    }

    static float scale(float fraction) {
        return 1f + .085f * (1f - Math.max(0f, Math.min(1f, fraction)));
    }

    private EditorEntryPolicy() {}
}
