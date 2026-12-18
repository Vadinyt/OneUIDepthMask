package dev.denver.dressroomadvanced;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.KeyguardManager;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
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
    private final ValueAnimator motion = ValueAnimator.ofFloat(0f, 1f);
    private final ViewTreeObserver.OnDrawListener draws = () -> countDraw();
    private int frames;
    private boolean done, started;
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
            view.addOnAttachStateChangeListener(this);
            view.getViewTreeObserver().addOnWindowFocusChangeListener(focusListener);
            view.postDelayed(timeout, EditorEntryPolicy.WAIT_MS);
            if (view.hasWindowFocus()) run();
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
                    view.postDelayed(timeout, 2000);
                    view.getViewTreeObserver().addOnDrawListener(draws);
                    Log.i(TAG, "EDITOR_ENTRY_BEGIN waitMs=" + wait + " focus=true");
                    motion.setInterpolator(new PathInterpolator(.18f,.76f,.24f,1f));
                    motion.setDuration(EditorEntryPolicy.DURATION_MS);
                    motion.addUpdateListener(anim -> {
                        if (!valid() || !view.hasWindowFocus()) { finish("interrupted"); return; }
                        set(anim.getAnimatedFraction());
                    });
                    motion.addListener(new android.animation.AnimatorListenerAdapter() {
                        @Override public void onAnimationEnd(android.animation.Animator a) { finish("end"); }
                    });
                    set(0f);
                    motion.start();
                }
            }
        } catch (Throwable err) { finish("error"); }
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
        motion.removeAllUpdateListeners();
        motion.removeAllListeners();
        if (motion.isStarted()) motion.cancel();
        if (started && view.getScaleX() == ownScale) view.setScaleX(1f);
        if (started && view.getScaleY() == ownScale) view.setScaleY(1f);
        Log.i(TAG, "EDITOR_ENTRY_FINISH reason=" + reason + " draws=" + frames
                + " totalMs=" + (SystemClock.uptimeMillis()-armed));
    }

    @Override public void onViewAttachedToWindow(View v) {}
    @Override public void onViewDetachedFromWindow(View v) { finish("detach"); }
}
