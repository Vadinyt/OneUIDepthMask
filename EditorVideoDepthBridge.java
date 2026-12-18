package dev.denver.dressroomadvanced;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import android.util.LruCache;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import io.github.libxposed.api.XposedModule;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Firmware-gated passive playback bridge for Samsung Dressroom's native video wallpaper preview.
 *
 * Uses the verified One UI 9 (S916BXXUAGZIF) bindings:
 *   - LockVideoTextureView extends CropTextureView
 *   - CropTextureView.getCurrentVideoPosition()I / getDuration()I / getWhich()I
 *   - CropTextureView.a (u9.c) -> d()I, e()I, h()Z
 *   - v9.f (TextureView.SurfaceTextureListener) with field a: CropTextureView
 *
 * Never replaces Samsung's listener, never controls SemMediaPlayer, never decodes PNGs or
 * performs Binder IPC on the UI/draw thread, and never logs private video paths.
 */
final class EditorVideoDepthBridge {
    private static final String TAG = "OneUIDepthMask";
    private static final String LOCK_VIDEO_CLASS =
            "com.samsung.android.app.dressroom.presentation.preview.widget.LockVideoTextureView";
    private static final String CROP_VIDEO_CLASS =
            "com.samsung.android.app.dressroom.presentation.preview.widget.CropTextureView";
    private static final String SURFACE_LISTENER_CLASS = "v9.f";
    private static final long MIN_SAMPLE_MS = 66L;     // <= 15 Hz passive position observation.
    private static final long INDEX_REFRESH_MS = 450L; // Refresh progressive preview index while generating.
    private static final long LOG_COOLDOWN_MS = 2000L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OneUI-editor-preview");
        t.setDaemon(true);
        return t;
    });

    private static final AtomicLong SESSION_TOKEN = new AtomicLong();
    private static final LruCache<Integer, DepthEffects.PreparedVideo> MASK_CACHE = new LruCache<>(12);

    private static volatile boolean installed;
    private static volatile boolean available;
    private static volatile boolean previewEnabled = true;
    private static final java.util.concurrent.atomic.AtomicInteger IN_FLIGHT_IDX = new java.util.concurrent.atomic.AtomicInteger(-1);
    private static final java.util.concurrent.atomic.AtomicInteger PENDING_IDX = new java.util.concurrent.atomic.AtomicInteger(-1);
    private static volatile Method getPositionMethod;
    private static volatile Method getDurationMethod;
    private static volatile Method getWhichMethod;
    private static volatile Field listenerViewField;

    private static volatile WeakReference<Context> appRef = new WeakReference<>(null);
    private static volatile WeakReference<TextureView> videoViewRef = new WeakReference<>(null);
    private static volatile WeakReference<View> clockPreviewRef = new WeakReference<>(null);
    private static volatile String activeSha = "";
    private static volatile long activeJobId;
    private static volatile long[] timelinePtsUs;
    private static volatile int[] timelineIndices;
    private static volatile int maskWidth;
    private static volatile int maskHeight;
    private static volatile boolean packComplete;
    private static volatile long lastSampleMs;
    private static volatile long lastIndexFetchMs;
    private static volatile int lastAppliedIndex = -1;
    private static volatile long lastLogPosMs;
    private static volatile long lastLogGeomMs;
    private static volatile long lastLogMaskMs;
    private static volatile long lastLogAppliedMs;
    private static volatile RectF cachedSurfaceScreenRect = new RectF();

    private EditorVideoDepthBridge() {}

    static synchronized void install(XposedModule module, ClassLoader loader) {
        if (installed) return;
        installed = true;
        try {
            Class<?> lockCls = Class.forName(LOCK_VIDEO_CLASS, false, loader);
            Class<?> cropCls = Class.forName(CROP_VIDEO_CLASS, false, loader);
            if (!cropCls.isAssignableFrom(lockCls)) {
                Log.w(TAG, "EDITOR_VIDEO_BRIDGE_SKIPPED class hierarchy mismatch");
                return;
            }
            Method pos = cropCls.getDeclaredMethod("getCurrentVideoPosition");
            Method dur = cropCls.getDeclaredMethod("getDuration");
            Method which = cropCls.getDeclaredMethod("getWhich");
            pos.setAccessible(true);
            dur.setAccessible(true);
            which.setAccessible(true);
            if (pos.getReturnType() != int.class || dur.getReturnType() != int.class || which.getReturnType() != int.class) {
                Log.w(TAG, "EDITOR_VIDEO_BRIDGE_SKIPPED unexpected method return types");
                return;
            }

            Class<?> listenerCls = Class.forName(SURFACE_LISTENER_CLASS, false, loader);
            Field viewField = listenerCls.getDeclaredField("a");
            viewField.setAccessible(true);
            if (!cropCls.isAssignableFrom(viewField.getType())) {
                Log.w(TAG, "EDITOR_VIDEO_BRIDGE_SKIPPED listener field mismatch");
                return;
            }

            Method onAvail = listenerCls.getDeclaredMethod(
                    "onSurfaceTextureAvailable", android.graphics.SurfaceTexture.class, int.class, int.class);
            Method onSize = listenerCls.getDeclaredMethod(
                    "onSurfaceTextureSizeChanged", android.graphics.SurfaceTexture.class, int.class, int.class);
            Method onUpdated = listenerCls.getDeclaredMethod(
                    "onSurfaceTextureUpdated", android.graphics.SurfaceTexture.class);
            Method onDestroyed = listenerCls.getDeclaredMethod(
                    "onSurfaceTextureDestroyed", android.graphics.SurfaceTexture.class);

            getPositionMethod = pos;
            getDurationMethod = dur;
            getWhichMethod = which;
            listenerViewField = viewField;
            available = true;

            module.hook(onAvail).setId("oneuidepth.editor-surface-available").intercept(chain -> {
                Object result = chain.proceed();
                onSurfaceReady(chain.getThisObject());
                return result;
            });
            module.hook(onSize).setId("oneuidepth.editor-surface-size").intercept(chain -> {
                Object result = chain.proceed();
                onSurfaceReady(chain.getThisObject());
                return result;
            });
            module.hook(onUpdated).setId("oneuidepth.editor-surface-updated").intercept(chain -> {
                Object result = chain.proceed();
                onFrameUpdated(chain.getThisObject());
                return result;
            });
            module.hook(onDestroyed).setId("oneuidepth.editor-surface-destroyed").intercept(chain -> {
                Object result = chain.proceed();
                onSurfaceDestroyed(chain.getThisObject());
                return result;
            });

            Log.i(TAG, "EDITOR_VIDEO_BRIDGE_BOUND");
            if (VideoAutoGeometry.supportedDevice()) {
                if (StartupProfiler.isHookGroupDisabled("trace_slow_create")) {
                    traceClock(module, loader, "p8.a", "d", "dc.p", "wait_and_resume");
                    traceClock(module, loader, "com.samsung.android.clockpack.plugins.clock.ClockManager",
                            "initClockProvider", "void", "provider_init");
                }
                if (!StartupProfiler.isHookGroupDisabled("disable_clock_prewarm")) {
                    CLOCK_WARM.execute(() -> warmClockClasses(loader));
                }
            }
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailableError) {
            available = false;
            Log.i(TAG, "EDITOR_VIDEO_BRIDGE_UNAVAILABLE " + unavailableError.getClass().getSimpleName());
        }
    }

    // Install runs once in the main Dressroom process. Never construct another ClockManager.
    private static final java.util.concurrent.Executor CLOCK_WARM = command -> {
        try {
            Thread worker = new Thread(command, "OneUI-clock-classes");
            worker.setDaemon(true);
            worker.start();
        } catch (RuntimeException ignored) {}
    };

    private static void warmClockClasses(ClassLoader loader) {
        long start = System.nanoTime();
        int loaded = 0;
        for (String name : new String[] {
                "com.samsung.android.clockpack.plugins.clock.ClockManager",
                "com.samsung.android.clockpack.plugins.clock.ClockProvider",
                "com.samsung.android.clockpack.plugins.Plugin" }) {
            try {
                Class.forName(name, false, loader);
                loaded++;
            } catch (ClassNotFoundException | LinkageError | RuntimeException ignored) {}
        }
        Log.i(TAG, "EDITOR_CLOCK_PREWARM loaded=" + loaded + " elapsedMs="
                + StartupProfiler.formatMs(System.nanoTime() - start));
    }

    private static void traceClock(XposedModule module, ClassLoader loader, String owner,
                                   String methodName, String resultType, String phase) {
        try {
            Method method = Class.forName(owner, false, loader).getDeclaredMethod(methodName);
            if (!method.getReturnType().getName().equals(resultType)
                    || java.lang.reflect.Modifier.isStatic(method.getModifiers())) return;
            module.hook(method).setId("oneuidepth.clock." + phase).intercept(chain -> {
                long start = System.nanoTime();
                try {
                    return chain.proceed();
                } finally {
                    if (StartupProfiler.isHookGroupDisabled("trace_slow_create"))
                        Log.i(TAG, "EDITOR_CLOCK_PHASE phase=" + phase + " elapsedMs="
                                + StartupProfiler.formatMs(System.nanoTime() - start)
                                + " main=" + (Looper.myLooper() == Looper.getMainLooper()));
                }
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            Log.i(TAG, "EDITOR_CLOCK_TRACE_SKIPPED phase=" + phase);
        }
    }

    static boolean isAvailable() { return available; }

    /** Called by VideoDepthEditorController once the broker accepts a source SHA. */
    static void onSourceAccepted(Context context, String sha) {
        if (context == null || sha == null || !sha.matches("[0-9a-f]{64}")) return;
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        appRef = new WeakReference<>(app);
        previewEnabled = true;
        if (!sha.equals(activeSha)) {
            SESSION_TOKEN.incrementAndGet();
            MASK_CACHE.evictAll();
            activeSha = sha;
            activeJobId = 0L;
            timelinePtsUs = null;
            timelineIndices = null;
            packComplete = false;
            lastAppliedIndex = -1;
            lastIndexFetchMs = 0L;
        }
        requestIndexRefreshAsync(SESSION_TOKEN.get());
    }

    /** Returns the active editor preview surface bounds in screen coordinates, or null if unbound. */
    static RectF editorSurfaceScreenRect() {
        TextureView tv = videoViewRef.get();
        if (tv == null || !tv.isAttachedToWindow() || tv.getWidth() <= 0 || tv.getHeight() <= 0) {
            return cachedSurfaceScreenRect.isEmpty() ? null : new RectF(cachedSurfaceScreenRect);
        }
        int[] loc = new int[2];
        tv.getLocationOnScreen(loc);
        RectF r = new RectF(loc[0], loc[1], loc[0] + tv.getWidth(), loc[1] + tv.getHeight());
        cachedSurfaceScreenRect.set(r);
        return r;
    }

    private static void onSurfaceReady(Object listener) {
        try {
            Object raw = listenerViewField.get(listener);
            if (!(raw instanceof TextureView tv) || !LOCK_VIDEO_CLASS.equals(raw.getClass().getName())) return;
            View root = tv.getRootView();
            if (root == null) return;
            View clockPreview = findByName(root, "clock_preview");
            if (clockPreview == null) return; // Ignore non-lockscreen video croppers.

            videoViewRef = new WeakReference<>(tv);
            clockPreviewRef = new WeakReference<>(clockPreview);
            Context app = tv.getContext().getApplicationContext();
            appRef = new WeakReference<>(app != null ? app : tv.getContext());
            updateGeometryCache(tv);
            Log.i(TAG, "EDITOR_VIDEO_SURFACE_READY " + tv.getWidth() + "x" + tv.getHeight());
            if (!activeSha.isEmpty()) requestIndexRefreshAsync(SESSION_TOKEN.get());
        } catch (ReflectiveOperationException | RuntimeException ignored) {}
    }

    private static void onSurfaceDestroyed(Object listener) {
        try {
            Object raw = listenerViewField.get(listener);
            TextureView current = videoViewRef.get();
            if (raw != null && raw == current) {
                clearPreview();
                videoViewRef.clear();
                clockPreviewRef.clear();
                cachedSurfaceScreenRect.setEmpty();
                Log.i(TAG, "EDITOR_VIDEO_SESSION_RELEASED surface_destroyed");
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {}
    }

    private static void onFrameUpdated(Object listener) {
        if (!available || !previewEnabled || activeSha.isEmpty()) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastSampleMs < MIN_SAMPLE_MS) return;
        lastSampleMs = now;

        try {
            Object raw = listenerViewField.get(listener);
            TextureView current = videoViewRef.get();
            if (raw == null || raw != current || !current.isAttachedToWindow()) return;

            int posMs = (int) getPositionMethod.invoke(raw);
            int durMs = (int) getDurationMethod.invoke(raw);
            if (posMs < 0 || durMs <= 0) return;

            if (now - lastLogPosMs >= LOG_COOLDOWN_MS) {
                lastLogPosMs = now;
                Log.i(TAG, "EDITOR_VIDEO_POSITION_VALID posMs=" + posMs + " durMs=" + durMs);
            }

            updateGeometryCache(current);

            if (!packComplete && now - lastIndexFetchMs >= INDEX_REFRESH_MS) {
                requestIndexRefreshAsync(SESSION_TOKEN.get());
            }

            long[] pts = timelinePtsUs;
            int[] idxs = timelineIndices;
            if (pts == null || idxs == null || pts.length == 0 || pts.length != idxs.length) return;
            long ptsUs = (posMs % durMs) * 1000L;
            int pos = java.util.Arrays.binarySearch(pts, ptsUs);
            int slot;
            if (pos >= 0) {
                slot = pos;
            } else {
                int ins = -pos - 1;
                if (ins <= 0) slot = 0;
                else if (ins >= pts.length) slot = pts.length - 1;
                else slot = (ptsUs - pts[ins - 1]) <= (pts[ins] - ptsUs) ? ins - 1 : ins;
            }
            int idx = idxs[slot];
            if (idx < 0 || idx == lastAppliedIndex) return;

            DepthEffects.PreparedVideo cached = MASK_CACHE.get(idx);
            if (cached != null) {
                applyMaskToEditorClock(idx, cached);
            } else {
                scheduleMaskFetch(SESSION_TOKEN.get(), activeSha, activeJobId, idx);
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {}
    }

    private static void updateGeometryCache(TextureView tv) {
        int[] loc = new int[2];
        tv.getLocationOnScreen(loc);
        if (tv.getWidth() > 0 && tv.getHeight() > 0) {
            cachedSurfaceScreenRect.set(loc[0], loc[1], loc[0] + tv.getWidth(), loc[1] + tv.getHeight());
            long now = SystemClock.elapsedRealtime();
            if (now - lastLogGeomMs >= LOG_COOLDOWN_MS) {
                lastLogGeomMs = now;
                Log.i(TAG, "EDITOR_VIDEO_GEOMETRY_VALID " + tv.getWidth() + "x" + tv.getHeight());
            }
        }
    }

    private static void requestIndexRefreshAsync(long token) {
        final Context app = appRef.get();
        final String sha = activeSha;
        if (app == null || sha.isEmpty()) return;
        lastIndexFetchMs = SystemClock.elapsedRealtime();
        IO.execute(() -> {
            if (token != SESSION_TOKEN.get() || !sha.equals(activeSha)) return;
            try {
                Bundle reply = app.getContentResolver().call(VideoDepthBroker.URI, "previewIndex", sha, null);
                if (reply == null || token != SESSION_TOKEN.get() || !sha.equals(activeSha)) return;
                String status = reply.getString("status", "missing");
                if (!"ready".equals(status) && !"generating".equals(status) && !"partially_ready".equals(status)) return;
                long[] ts = reply.getLongArray("timestamps");
                int[] idxs = reply.getIntArray("indices");
                int mw = reply.getInt("maskWidth");
                int mh = reply.getInt("maskHeight");
                long jobId = reply.getLong("jobId");
                if (ts == null || idxs == null || ts.length == 0 || ts.length != idxs.length || mw <= 0 || mh <= 0) return;

                if (activeJobId != 0 && jobId != activeJobId) {
                    MASK_CACHE.evictAll();
                    lastAppliedIndex = -1;
                }
                activeJobId = jobId;
                maskWidth = mw;
                maskHeight = mh;
                timelinePtsUs = ts;
                timelineIndices = idxs;
                packComplete = reply.getBoolean("complete", false);
                long now = SystemClock.elapsedRealtime();
                if (now - lastLogMaskMs >= LOG_COOLDOWN_MS) {
                    lastLogMaskMs = now;
                    Log.i(TAG, "EDITOR_VIDEO_MASK_READY frames=" + ts.length + " complete=" + packComplete);
                }
            } catch (Exception | LinkageError ignored) {}
        });
    }

    private static void scheduleMaskFetch(long token, String sha, long jobId, int idx) {
        if (IN_FLIGHT_IDX.compareAndSet(-1, idx)) {
            fetchAndApplyMaskAsync(token, sha, jobId, idx);
        } else {
            PENDING_IDX.set(idx); // Conflate rapid seeks/updates to the latest requested index.
        }
    }

    private static void fetchAndApplyMaskAsync(long token, String sha, long jobId, int idx) {
        final Context app = appRef.get();
        if (app == null) return;
        IO.execute(() -> {
            if (token != SESSION_TOKEN.get() || !sha.equals(activeSha)) return;
            try {
                Bundle extras = new Bundle();
                extras.putInt("index", idx);
                extras.putLong("jobId", jobId);
                Bundle reply = app.getContentResolver().call(VideoDepthBroker.URI, "previewMask", sha, extras);
                if (reply == null || !"ready".equals(reply.getString("status"))) return;
                if (token != SESSION_TOKEN.get() || !sha.equals(activeSha)) return;
                ParcelFileDescriptor fd = reply.getParcelable("mask", ParcelFileDescriptor.class);
                if (fd == null) return;
                byte[] png;
                try (ParcelFileDescriptor.AutoCloseInputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
                    png = in.readNBytes(VideoMaskPack.MAX_PNG);
                }
                if (png.length == 0 || maskWidth <= 0 || maskHeight <= 0) return;
                DepthEffects.PreparedVideo prepared = DepthEffects.prepareVideo(png, new Rect(0, 0, maskWidth, maskHeight));
                if (prepared == null) return;
                if (token != SESSION_TOKEN.get() || !sha.equals(activeSha)) return;
                MASK_CACHE.put(idx, prepared);
                MAIN.post(() -> {
                    if (previewEnabled && token == SESSION_TOKEN.get() && sha.equals(activeSha)) {
                        applyMaskToEditorClock(idx, prepared);
                    }
                });
            } catch (Exception | LinkageError ignored) {
            } finally {
                IN_FLIGHT_IDX.set(-1);
                int next = PENDING_IDX.getAndSet(-1);
                if (next >= 0 && next != idx && previewEnabled && token == SESSION_TOKEN.get() && sha.equals(activeSha)) {
                    scheduleMaskFetch(token, sha, jobId, next);
                }
            }
        });
    }

    private static void applyMaskToEditorClock(int idx, DepthEffects.PreparedVideo prepared) {
        View clockPreview = clockPreviewRef.get();
        if (clockPreview == null || !clockPreview.isAttachedToWindow()) return;
        RectF bounds = editorSurfaceScreenRect();
        if (bounds == null || bounds.isEmpty()) return;
        DepthEffects.applyVideoEditor(clockPreview, prepared, bounds);
        lastAppliedIndex = idx;
        long now = SystemClock.elapsedRealtime();
        if (now - lastLogAppliedMs >= LOG_COOLDOWN_MS) {
            lastLogAppliedMs = now;
            Log.i(TAG, "EDITOR_VIDEO_DEPTH_APPLIED idx=" + idx);
            Log.i(TAG, "EDITOR_VIDEO_GLASS_UPDATED");
        }
    }

    static void clearPreview() {
        previewEnabled = false;
        SESSION_TOKEN.incrementAndGet();
        PENDING_IDX.set(-1);
        View clockPreview = clockPreviewRef.get();
        if (clockPreview != null) {
            MAIN.post(() -> DepthEffects.clearVideo(clockPreview));
        }
        MASK_CACHE.evictAll();
        lastAppliedIndex = -1;
    }

    static void releaseSession() {
        SESSION_TOKEN.incrementAndGet();
        clearPreview();
        activeSha = "";
        activeJobId = 0L;
        timelinePtsUs = null;
        timelineIndices = null;
        packComplete = false;
        videoViewRef.clear();
        clockPreviewRef.clear();
        cachedSurfaceScreenRect.setEmpty();
        Log.i(TAG, "EDITOR_VIDEO_SESSION_RELEASED session_reset");
    }

    private static View findByName(View root, String name) {
        if (root.getId() != View.NO_ID) {
            try {
                if (name.equals(root.getResources().getResourceEntryName(root.getId()))) return root;
            } catch (android.content.res.Resources.NotFoundException ignored) {}
        }
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findByName(group.getChildAt(i), name);
                if (found != null) return found;
            }
        }
        return null;
    }
}
