package dev.denver.dressroomadvanced;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.animation.PathInterpolator;
import java.util.concurrent.atomic.AtomicBoolean;

/** Scoped to a fresh lock editor launch. Never touches the keyguard, wallpaper or window flags. */
final class EditorEntry implements View.OnAttachStateChangeListener, Runnable {
    private static final String TAG = "OneUIDepthMask";
    private static final AtomicBoolean busy = new AtomicBoolean();
    private static volatile long launch = -1;
    private static final String[] TYPES = {
        "com.samsung.systemui.lockstar.presentation.lifecycle.PluginLifecycleOwner",
        "androidx.lifecycle.LifecycleRegistry", "androidx.lifecycle.Lifecycle$State",
        "androidx.lifecycle.LifecycleOwner", "androidx.lifecycle.LifecycleObserver",
        "kotlinx.coroutines.internal.ThreadContextKt", "kotlinx.coroutines.internal.DispatchedContinuation",
        "kotlinx.coroutines.CoroutineDispatcher", "kotlinx.coroutines.flow.internal.SafeCollector",
        "kotlinx.coroutines.flow.internal.SafeCollector_commonKt", "kotlinx.coroutines.flow.SafeFlow"
    };

    static void install(DressroomModule module, ClassLoader host) {
        try {
            Class<?> type = Class.forName("com.samsung.android.sdk.lockeditor.support.manager.PluginManager$PluginContext", false, host);
            module.hook(type.getDeclaredConstructor(Context.class, ClassLoader.class))
                    .setId("oneuidm.v068-plugin-warm").intercept(chain -> {
                Object result = chain.proceed();
                try {
                    long start = launch;
                    if (start >= 0 && chain.getArg(0) instanceof Context context
                            && chain.getArg(1) instanceof ClassLoader loader
                            && EditorEntryPolicy.plugin(context.getPackageName(), SystemClock.uptimeMillis()-start)
                            && !StartupProfiler.isHookGroupDisabled("disable_plugin_warm")
                            && busy.compareAndSet(false, true)) {
                        try {
                            Thread worker = new Thread(() -> warm(loader, start), "OneUI-LockStar-warm");
                            worker.setDaemon(true);
                            worker.start();
                        } catch (Throwable failure) { busy.set(false); }
                    }
                } catch (Throwable ignored) {}
                return result;
            });
        } catch (Throwable err) { Log.i(TAG, "EDITOR_PLUGIN_WARM unavailable=" + err.getClass().getSimpleName()); }
    }

    private static void warm(ClassLoader loader, long token) {
        long begin = SystemClock.uptimeMillis();
        int loaded = 0;
        try {
            for (String name : TYPES) {
                if (launch != token || SystemClock.uptimeMillis()-begin > 180) break;
                try {
                    Class.forName(name, false, loader);
                    loaded++;
                } catch (ClassNotFoundException | LinkageError | RuntimeException ignored) {}
            }
        } finally {
            busy.set(false);
            Log.i(TAG,"EDITOR_PLUGIN_WARM loaded=" + loaded + " ms=" + (SystemClock.uptimeMillis()-begin));
        }
    }

    static long begin(Activity a, boolean restored) {
        launch = -1;
        try {
            if (!restored && a.getIntent() != null
                    && EditorTransitionPolicy.EDIT_MAIN_ACTIVITY.equals(a.getClass().getName())
                    && EditorTransitionPolicy.EDITOR_PACKAGE.equals(a.getPackageName())
                    && EditorTransitionPolicy.shouldInstrumentIntent(a.getIntent().getAction(), a.getIntent().getPackage()))
                launch = SystemClock.uptimeMillis();
        } catch (RuntimeException ignored) {}
        return launch;
    }

    static void firstPreDraw(Activity a, long token) {
        if (token != launch) return;
        launch = -1;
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
    private final Runnable timeout = () -> finish("timeout");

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
            if (!allowed() || !valid()) { finish("policy"); return; }
            view.addOnAttachStateChangeListener(this);
            view.getViewTreeObserver().addOnDrawListener(draws);
            view.postDelayed(timeout, EditorEntryPolicy.WAIT_MS + 1500);
            set(0f);
            view.postOnAnimation(this);
        } catch (Throwable err) { finish("arm_error"); }
    }

    @Override public void run() {
        if (done || started) return;
        try {
            long wait = SystemClock.uptimeMillis()-armed;
            boolean focus = view.hasWindowFocus();
            boolean unlocked = focus && !keyguard.isKeyguardLocked() && !keyguard.isDeviceLocked();
            switch (EditorEntryPolicy.decide(wait, focus, unlocked, valid())) {
                case WAIT -> view.postOnAnimation(this);
                case CANCEL -> finish("no_handoff");
                case BEGIN -> {
                    if (!allowed()) { finish("policy"); return; }
                    started = true;
                    Log.i(TAG, "EDITOR_ENTRY_BEGIN waitMs=" + wait);
                    motion.setInterpolator(new PathInterpolator(.18f,.76f,.24f,1f));
                    motion.setDuration(EditorEntryPolicy.DURATION_MS);
                    motion.addUpdateListener(anim -> {
                        if (!valid() || !view.hasWindowFocus()) { finish("interrupted"); return; }
                        set(anim.getAnimatedFraction());
                    });
                    motion.addListener(new android.animation.AnimatorListenerAdapter() {
                        @Override public void onAnimationEnd(android.animation.Animator a) { finish("end"); }
                    });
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
        if (observer.isAlive()) observer.removeOnDrawListener(draws);
        motion.removeAllUpdateListeners();
        motion.removeAllListeners();
        if (motion.isStarted()) motion.cancel();
        if (view.getScaleX() == ownScale) view.setScaleX(1f);
        if (view.getScaleY() == ownScale) view.setScaleY(1f);
        Log.i(TAG, "EDITOR_ENTRY_FINISH reason=" + reason + " draws=" + frames
                + " totalMs=" + (SystemClock.uptimeMillis()-armed));
    }

    @Override public void onViewAttachedToWindow(View v) {}
    @Override public void onViewDetachedFromWindow(View v) { finish("detach"); }
}
