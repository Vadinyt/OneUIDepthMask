package dev.denver.dressroomadvanced;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.KeyguardManager;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.Choreographer;
import android.view.ViewTreeObserver;
import android.view.animation.PathInterpolator;

/** Scoped to a fresh lock editor launch. Never touches the keyguard, wallpaper or window flags. */
final class EditorEntry implements View.OnAttachStateChangeListener, Runnable {
    private static final String TAG = "OneUIDepthMask";
    static long begin(Activity a, boolean restored) {

        try {
            if (!restored && a.getIntent() != null
                    && EditorTransitionPolicy.EDIT_MAIN_ACTIVITY.equals(a.getClass().getName())
                    && EditorTransitionPolicy.EDITOR_PACKAGE.equals(a.getPackageName())
                    && EditorTransitionPolicy.shouldInstrumentIntent(a.getIntent().getAction(), a.getIntent().getPackage()))
                return SystemClock.uptimeMillis();
        } catch (RuntimeException ignored) {}
        return -1;
    }

    static void firstPreDraw(Activity a, long token) {

        try {
            if (token < 0 || SystemClock.uptimeMillis()-token > 10000
                    || StartupProfiler.isHookGroupDisabled("disable_editor_transition")) return;
            if (!a.getIntent().getBooleanExtra("lock_bouncer_enabled", false)) {
                Log.i(TAG, "EDITOR_ENTRY_SKIP native_or_unknown");
                return;
            }
            View root = a.findViewById(android.R.id.content);
            if (root == null || !root.isAttachedToWindow() || !root.isShown()
                    || root.getWidth() == 0 || root.getHeight() == 0
                    || root.getScaleX() != 1f || root.getScaleY() != 1f || root.getAnimation()!=null) {
                Log.i(TAG,"EDITOR_ENTRY_SKIP target");
                return;
            }
            EditorEntry entry = new EditorEntry(a, root);
            entry.arm();
        } catch (Throwable err) { Log.i(TAG,"EDITOR_ENTRY_SKIP " + err.getClass().getSimpleName()); }
    }

    private final Activity activity;
    private final View view;
    private final KeyguardManager keyguard;
    private final int orientation;
    private final long armed = SystemClock.uptimeMillis();
    private final Choreographer.FrameCallback step = this::onFrame;
    private final PathInterpolator ease = new PathInterpolator(.25f,.45f,.34f,1f);
    private long previousNs;
    private float progress, durationScale;
    private long startedAt;
    private final ViewTreeObserver.OnDrawListener draws = () -> countDraw();
    private int frames;
    private boolean done, started, primed;
    private float ownScale = 1f;
    private final Runnable timeout = () -> finish(started ? "animation_timeout" : "focus_timeout");
    private final ViewTreeObserver.OnWindowFocusChangeListener focusListener = this::focusChanged;

    private void focusChanged(boolean focused) {
        if (done) return;
        if (!focused && started) finish("focus_lost");
        else if (focused && !started) run();
    }

    private EditorEntry(Activity a, View root) {
        activity = a;
        view = root;
        keyguard = a.getSystemService(KeyguardManager.class);
        orientation = a.getResources().getConfiguration().orientation;
    }

    private boolean allowed() {
        PowerManager pm = activity.getSystemService(PowerManager.class);
        return pm != null && !pm.isPowerSaveMode() && keyguard != null && !keyguard.isDeviceLocked()
                && ValueAnimator.areAnimatorsEnabled()
                && Settings.System.getInt(activity.getContentResolver(),"remove_animations",0) != 1
                && Settings.Global.getFloat(activity.getContentResolver(),"transition_animation_scale",1f)>0f;
    }

    private boolean valid() {
        return !activity.isFinishing() && !activity.isDestroyed() && !activity.isChangingConfigurations()
                && view.isAttachedToWindow() && view.isShown()
                && activity.getResources().getConfiguration().orientation == orientation
                && view.getScaleX() == ownScale && view.getScaleY() == ownScale;
    }

    private void arm() {
        try {
            if (!valid()) { finish("invalid"); return; }
            // The intent selects the visual path only. Android decides whether we are unlocked.
            if (!EditorEntryPolicy.needsEntry(activity.getIntent().getBooleanExtra("lock_bouncer_enabled", false),
                    keyguard != null && !keyguard.isDeviceLocked(), allowed())) {
                finish("not_ready_at_predraw");
                return;
            }
            view.addOnAttachStateChangeListener(this);
            view.getViewTreeObserver().addOnWindowFocusChangeListener(focusListener);
            view.postDelayed(timeout, EditorEntryPolicy.WAIT_MS);
            if (view.hasWindowFocus()) run();
            else {
                primed = true;
                set(0f);
                Log.i(TAG, "EDITOR_ENTRY_PRIMED post_auth");
            }
        } catch (Throwable err) { finish("arm_error"); }
    }

    @Override public void run() {
        if (done || started) return;
        try {
            long wait = SystemClock.uptimeMillis()-armed;
            boolean focus = view.hasWindowFocus();
            boolean unlocked = focus && keyguard != null && !keyguard.isDeviceLocked();
            switch (EditorEntryPolicy.decide(wait, focus, unlocked, valid())) {
                case WAIT -> {
                    if (focus) finish("device_locked");
                }
                case CANCEL -> finish("invalid_or_expired");
                case BEGIN -> {
                    if (!allowed() || view.getAnimation() != null) { finish("policy"); return; }
                    started = true;
                    view.removeCallbacks(timeout);
                    durationScale = ValueAnimator.getDurationScale();
                    if (!(durationScale > 0f)) { finish("disabled"); return; }
                    startedAt = SystemClock.uptimeMillis();
                    view.postDelayed(timeout, (long)(EditorEntryPolicy.DURATION_MS * durationScale) + 650);
                    view.getViewTreeObserver().addOnDrawListener(draws);
                    Log.i(TAG, "EDITOR_ENTRY_BEGIN waitMs=" + wait + " focus=true");
                    if (!primed) set(0f);
                    Choreographer.getInstance().postFrameCallback(step);
                }
            }
        } catch (Throwable err) { finish("error"); }
    }

    private void onFrame(long frameNs) {
        if (done) return;
        try {
            if (!valid() || !view.hasWindowFocus() || !ValueAnimator.areAnimatorsEnabled()) {
                finish("interrupted");
                return;
            }
            if (previousNs != 0) {
                progress = EditorEntryPolicy.advance(progress, (frameNs-previousNs)/1_000_000L, durationScale);
                set(ease.getInterpolation(progress));
            }
            previousNs = frameNs;
            if (progress >= 1f) finish("end");
            else Choreographer.getInstance().postFrameCallback(step);
        } catch (RuntimeException error) { finish("frame_error"); }
    }

    private void countDraw() { if (started && !done) frames++; }
    private void set(float fraction) {
        ownScale = EditorEntryPolicy.scale(fraction);
        view.setScaleX(ownScale);
        view.setScaleY(ownScale);
    }

    private void finish(String reason) {
        if (done) return;
        done = true;
        view.removeCallbacks(this);
        view.removeCallbacks(timeout);
        view.removeOnAttachStateChangeListener(this);
        ViewTreeObserver observer = view.getViewTreeObserver();
        if (observer.isAlive()) {
            observer.removeOnWindowFocusChangeListener(focusListener);
            if (started) observer.removeOnDrawListener(draws);
        }
        if (started) Choreographer.getInstance().removeFrameCallback(step);
        if ((started || primed) && view.getScaleX() == ownScale) view.setScaleX(1f);
        if ((started || primed) && view.getScaleY() == ownScale) view.setScaleY(1f);
        Log.i(TAG, "EDITOR_ENTRY_FINISH reason=" + reason + " draws=" + frames
                + " motionMs=" + (startedAt == 0 ? 0 : SystemClock.uptimeMillis()-startedAt)
                + " totalMs=" + (SystemClock.uptimeMillis()-armed));
    }

    @Override public void onViewAttachedToWindow(View v) {}
    @Override public void onViewDetachedFromWindow(View v) { finish("detach"); }
}
