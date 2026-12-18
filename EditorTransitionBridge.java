package dev.denver.dressroomadvanced;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Point;
import android.os.Build;
import android.os.PowerManager;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

/** SystemUI preview timeout, diagnostics and wallpaper recovery. Never changes keyguard authentication or launch arguments. */
final class EditorTransitionBridge {
    private static final String TAG = EditorTransitionPolicy.LOG_TAG;
    private static final AtomicBoolean installed = new AtomicBoolean();

    private EditorTransitionBridge() {}

    static void install(DressroomModule module, ClassLoader loader) {
        if (!EditorTransitionPolicy.isSupportedSdk(Build.VERSION.SDK_INT)
                || disabled() || !installed.compareAndSet(false, true)) return;
        installPreviewDeadline(module, loader);
        installStartTelemetry(module, loader);
        if (StartupProfiler.isHookGroupDisabled("trace_editor_gate")) installGateTelemetry(module, loader);
        installStarterTelemetry(module, loader);
        installWallpaperFallback(module, loader);
    }

    private static boolean disabled() {
        return StartupProfiler.isHookGroupDisabled("disable_editor_transition");
    }

    // Samsung queries this synchronously after startEditActivity(false). Consume once.
    private record Preview(java.lang.ref.WeakReference<Object> owner, long time) {}
    private static final ThreadLocal<Preview> preview = new ThreadLocal<>();

    private static void installPreviewDeadline(DressroomModule module, ClassLoader loader) {
        if (Build.VERSION.SDK_INT != 37) return;
        try {
            Class<?> cls = Class.forName("com.android.systemui.keyguard.KeyguardEditModeControllerImpl", false, loader);
            Method m = cls.getDeclaredMethod("getDurationForCancelAnim");
            if (m.getReturnType() != long.class) return;
            module.hook(m).setId("oneuidepth.v0611-preview").intercept(chain -> {
                Preview pending = preview.get();
                preview.remove();
                Object result = chain.proceed();
                if (pending != null && result instanceof Long stock && !disabled()) {
                    long duration = EditorEntryPolicy.previewDeadline(stock, Build.VERSION.SDK_INT,
                            android.os.SystemClock.uptimeMillis() - pending.time(),
                            pending.owner().get() == chain.getThisObject());
                    Log.i(TAG, "EDITOR_PREVIEW_TIMEOUT stockMs=" + stock + " effectiveMs=" + duration);
                    return duration;
                }
                return result;
            });
        } catch (Throwable t) { hookSkip("getDurationForCancelAnim", t); }
    }

    private static void installStartTelemetry(DressroomModule module, ClassLoader loader) {
        try {
            Class<?> cls = Class.forName("com.android.systemui.keyguard.KeyguardEditModeControllerImpl", false, loader);
            Method m = cls.getDeclaredMethod("startEditActivity", Context.class, boolean.class);
            module.hook(m).setId("oneuidepth.v067-sysui-edit-start").intercept(chain -> {
                preview.remove();
                boolean nativePreview = false;
                try {
                    if (!disabled() && chain.getArg(0) instanceof Context ctx) {
                        boolean ups = ultraPowerSaving(chain.getThisObject());
                        boolean reduced = removeAnimations(ctx);
                        nativePreview = Build.VERSION.SDK_INT == 37 && Boolean.FALSE.equals(chain.getArg(1))
                                && !ups && !reduced && android.animation.ValueAnimator.areAnimatorsEnabled()
                                && !StartupProfiler.isHookGroupDisabled("disable_preview_grace");
                        Log.i(TAG, EditorTransitionPolicy.formatStartDiag(
                                Boolean.TRUE.equals(chain.getArg(1)), reduced, ups,
                                Build.VERSION.SDK_INT));
                    }
                } catch (Throwable ignored) {}
                Object controller = chain.getThisObject();
                Object result = chain.proceed();
                if (nativePreview) preview.set(new Preview(new java.lang.ref.WeakReference<>(controller),
                        android.os.SystemClock.uptimeMillis()));
                return result;
            });
        } catch (Throwable t) { hookSkip("startEditActivity", t); }
    }

    private static void installGateTelemetry(DressroomModule module, ClassLoader loader) {
        try {
            Class<?> cls = Class.forName("com.android.systemui.keyguard.animator.KeyguardEditModeAnimatorController", false, loader);
            Method m = cls.getDeclaredMethod("isNotSupportedAnimation");
            module.hook(m).setId("oneuidepth.v067-sysui-anim-gate").intercept(chain -> {
                Object result = chain.proceed();
                if (!disabled()) Log.i(TAG, "EDITOR_ANIM_GATE nativeResult=" + result);
                return result;
            });
        } catch (Throwable t) { hookSkip("isNotSupportedAnimation", t); }
    }

    private static void installStarterTelemetry(DressroomModule module, ClassLoader loader) {
        try {
            Class<?> cls = Class.forName("com.android.systemui.statusbar.phone.LegacyActivityStarterInternalImpl", false, loader);
            Class<?> cb = Class.forName("com.android.systemui.plugins.ActivityStarter$Callback", false, loader);
            Class<?> ctrl = Class.forName("com.android.systemui.animation.ActivityTransitionAnimator$Controller", false, loader);
            Method m = cls.getDeclaredMethod("startActivityDismissingKeyguard",
                    Intent.class, boolean.class, boolean.class, boolean.class,
                    cb, int.class, ctrl, UserHandle.class, int.class);
            module.hook(m).setId("oneuidepth.v067-sysui-legacy-starter").intercept(chain -> {
                try {
                    if (!disabled() && chain.getArg(0) instanceof Intent intent
                            && EditorTransitionPolicy.shouldInstrumentIntent(intent.getAction(), intent.getPackage())) {
                        Log.i(TAG, "EDITOR_TRANSITION_STARTER starter=Legacy hasController="
                                + (chain.getArg(6) != null));
                    }
                } catch (Throwable ignored) {}
                return chain.proceed();
            });
        } catch (Throwable t) { hookSkip("LegacyActivityStarter", t); }
    }

    /** Reuse the same native creator/options as the screenshot branch, without replaying pause commands. */
    private static void installWallpaperFallback(DressroomModule module, ClassLoader loader) {
        try {
            Class<?> cls = Class.forName("com.android.systemui.keyguard.KeyguardEditModeControllerImpl", false, loader);
            Method m = cls.getDeclaredMethod("getWallpaperBitmap", Context.class, boolean.class);
            Field pfd = field(cls, "backupWallpaperPreviewPFD");
            Field request = field(cls, "backupWallpaperRequestId");
            Field creatorField = field(cls, "wallpaperImageCreator");
            Field displayField = field(cls, "displayLifecycle");
            Class<?> optCls = Class.forName("com.android.systemui.keyguardimage.ImageOptionCreator$ImageOption", false, loader);
            Field width = field(optCls, "width"), height = field(optCls, "height");
            Field rotation = field(optCls, "rotation"), screenshot = field(optCls, "useScreenshot");
            Class<?> ds = Class.forName("com.android.systemui.util.DeviceState", false, loader);
            Method mapRotation = ds.getMethod("getRotation", int.class);
            // Resolve hidden configuration field reflectively, not via non-SDK compile references.
            Field wc = field(Configuration.class, "windowConfiguration");
            Method getRotation = wc.getType().getMethod("getRotation");
            module.hook(m).setId("oneuidepth.v067-sysui-wallpaper-null-pfd").intercept(chain -> {
                try {
                    Object self = chain.getThisObject();
                    if (!disabled() && Boolean.FALSE.equals(chain.getArg(1))
                            && chain.getArg(0) instanceof Context ctx && !ultraPowerSaving(self)
                            && EditorTransitionPolicy.needsNullBackupPfdFallback(
                                    pfd.get(self) != null, (String) request.get(self))) {
                        Object creator = creatorField.get(self);
                        Object display = displayField.get(self);
                        Point size = (Point) Reflect.call(display, "getRealSize");
                        if (creator != null && size != null && size.x > 0 && size.y > 0) {
                            Configuration cfg = ctx.getResources().getConfiguration();
                            Object opt = optCls.getDeclaredConstructor().newInstance();
                            boolean landscape = cfg.orientation == Configuration.ORIENTATION_LANDSCAPE;
                            width.setInt(opt, landscape ? Math.max(size.x, size.y) : Math.min(size.x, size.y));
                            height.setInt(opt, landscape ? Math.min(size.x, size.y) : Math.max(size.x, size.y));
                            rotation.setInt(opt, (Integer) mapRotation.invoke(null, getRotation.invoke(wc.get(cfg))));
                            screenshot.setBoolean(opt, true);
                            Method create = creator.getClass().getMethod("createImage", optCls, Point.class);
                            // Check again in case a wallpaper callback delivered a backup while preparing options.
                            if (pfd.get(self) == null && EditorTransitionPolicy.needsNullBackupPfdFallback(
                                    false, (String) request.get(self))) {
                                Object result = create.invoke(creator, opt, null);
                                if (result instanceof Bitmap bitmap) {
                                    Log.i(TAG, "WALLPAPER_PREVIEW_FALLBACK reason=null_backup_pfd result=ok");
                                    return bitmap;
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "WALLPAPER_PREVIEW_FALLBACK delegated=" + t.getClass().getSimpleName());
                }
                return chain.proceed();
            });
        } catch (Throwable t) { hookSkip("getWallpaperBitmap", t); }
    }

    private static boolean removeAnimations(Context ctx) {
        return Settings.System.getInt(ctx.getContentResolver(), "remove_animations", 0) == 1;
    }

    private static boolean ultraPowerSaving(Object controller) throws Exception {
        Object helper = field(controller.getClass(), "settingsHelper").get(controller);
        if (helper == null) throw new IllegalStateException("settingsHelper unavailable");
        return Boolean.TRUE.equals(Reflect.call(helper, "isUltraPowerSavingMode"));
    }

    private static Field field(Class<?> cls, String name) throws NoSuchFieldException {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static void hookSkip(String target, Throwable t) {
        Log.w(TAG, "EDITOR_TRANSITION_HOOK_SKIP target=" + target + " err=" + t.getClass().getSimpleName());
    }
}
