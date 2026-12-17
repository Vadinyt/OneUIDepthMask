package dev.denver.dressroomadvanced;

import android.graphics.Rect;
import android.graphics.Point;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** S916BXXUAGZIF only. Passive lifecycle observation + on-demand native playback sampling.
 * Does not replace or control Samsung playback. Consumers must request samples explicitly. */
final class VideoPlaybackBridge {
    private static final String TAG = "OneUIDepthMask";
    private static final String ENGINE = "com.android.systemui.wallpaper.engines.video.VideoEngine";
    private static final String CONTROLLER = "com.android.systemui.wallpaper.engines.video.VideoController";
    private static final String SESSION = CONTROLLER + "$PlayerSession";
    private static final String SOURCE = "com.android.systemui.wallpaper.engines.video.VideoSource";
    private static final Map<ClassLoader, VideoPlaybackBridge> INSTALLED = new WeakHashMap<>();
    private final Map<Object, Boolean> visible = new WeakHashMap<>();
    private final AtomicBoolean pending = new AtomicBoolean();
    // Diagnostic runs only without an enabled render configuration; max 3 samples per wake.
    private static final Handler PROBE_MAIN = new Handler(Looper.getMainLooper());
    private long probeGeneration;
    private boolean probeSucceeded;
    private final Field controller, source, which, handler, session, size, location, filePath;
    private final Class<?> videoFile;
    private final Method ready, released, position, surfaceRect;
    record Sample(int positionMs, int videoWidth, int videoHeight,
                  Rect visibleSurface, String sourcePath, long sampledAtMs) {
        boolean hasPosition() { return positionMs >= 0; }
    }

    private static Field field(Class<?> owner, String name, Class<?> type) throws Exception {
        Field f = owner.getDeclaredField(name);
        if (f.getType() != type) throw new NoSuchFieldException(name + " type mismatch");
        f.setAccessible(true);
        return f;
    }
    private static Method method(Class<?> owner, String name, Class<?> result, Class<?>... args) throws Exception {
        Method m = owner.getDeclaredMethod(name, args);
        if (m.getReturnType() != result) throw new NoSuchMethodException(name + " type mismatch");
        m.setAccessible(true);
        return m;
    }
    private VideoPlaybackBridge(ClassLoader loader) throws Exception {
        Class<?> e = Class.forName(ENGINE, false, loader);
        Class<?> c = Class.forName(CONTROLLER, false, loader);
        Class<?> s = Class.forName(SESSION, false, loader);
        Class<?> src = Class.forName(SOURCE, false, loader);
        controller = field(e, "mVideoController", c);
        source = field(e, "mVideoSource", src);
        which = field(src, "mWhich", int.class);
        location = field(src, "mVideoLocation", Class.forName(SOURCE + "$VideoLocation", false, loader));
        videoFile = Class.forName(SOURCE + "$VideoFile", false, loader);
        filePath = field(videoFile, "mFilePathName", String.class);
        handler = field(e, "mWorkerHandler", Handler.class);
        session = field(c, "mActiveSession", s);
        size = field(e, "mVideoSize", Point.class);
        ready = method(s, "isPlayerReady", boolean.class);
        released = method(s, "isReleased", boolean.class);
        position = method(s, "getCurrentPosition", int.class);
        surfaceRect = method(e, "getVisibleRectOfSurface", Rect.class);
    }
    static synchronized void install(DressroomModule module, ClassLoader loader) {
        if (!"com.android.systemui".equals(android.app.Application.getProcessName())) return;
        if (INSTALLED.containsKey(loader)) return;
        if (!"SM-S916B".equals(android.os.Build.MODEL)
                || android.os.Build.VERSION.SDK_INT != 37
                || !android.os.Build.VERSION.INCREMENTAL.endsWith("S916BXXUAGZIF")) return;
        var handles = new ArrayList<io.github.libxposed.api.XposedInterface.HookHandle>();
        try {
            var bridge = new VideoPlaybackBridge(loader);
            Class<?> e = Class.forName(ENGINE, false, loader);
            handles.add(module.hook(method(e, "onVisibilityChanged", void.class, boolean.class))
                    .setId("oneui-depth.video.visibility").intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            boolean shown = (boolean) chain.getArg(0);
                            if (bridge.observe(chain.getThisObject(), shown))
                                bridge.probeVisibilityChanged();
                        }
                        catch (Exception | LinkageError ignored) { }
                        return result;
                    }));
            handles.add(module.hook(method(e, "onDestroy", void.class))
                    .setId("oneui-depth.video.destroy").intercept(chain -> {
                        try { return chain.proceed(); }
                        finally { if (bridge.remove(chain.getThisObject())) bridge.probeVisibilityChanged(); }
                    }));
            // Optional low-latency signal. This exact signature exists in the
            // supplied S916BXXUAGZIF SystemUI classes4.dex. Keep polling if the
            // hook cannot be installed; it must never disable the base bridge.
            try {
                Class<?> playerSession = Class.forName(SESSION, false, loader);
                handles.add(module.hook(method(playerSession, "onSurfaceAndPlayerReady",
                                void.class, android.view.Surface.class))
                        .setId("oneui-depth.video.player-ready").intercept(chain -> {
                            Object result = chain.proceed();
                            try { bridge.signalReady(chain.getThisObject()); }
                            catch (Exception | LinkageError ignored) {}
                            return result;
                        }));
                Log.i(TAG, "VIDEO_READY_CALLBACK_BOUND");
            } catch (Exception | LinkageError error) {
                Log.i(TAG, "VIDEO_READY_CALLBACK_UNAVAILABLE " + error.getClass().getSimpleName());
            }
            // Exact Handler and Message signatures verified against the supplied
            // S916BXXUAGZIF SystemUI classes2.dex. The native handler executes
            // unchanged, once, after our optional early lifecycle notification.
            try {
                Class<?> lifecycle=Class.forName(
                        "com.android.systemui.keyguard.KeyguardLifecyclesDispatcher$KeyguardLifecycleHandler",
                        false,loader);
                Method handle=method(lifecycle,"handleMessage",void.class,android.os.Message.class);
                handles.add(module.hook(handle).setId("oneui-depth.keyguard.lifecycle")
                        .intercept(chain->{
                            android.os.Message msg=(android.os.Message)chain.getArg(0);
                            int kind=msg==null?0:VideoWakePolicy.lifecycleKind(msg.what);
                            // Never delay or risk native Keyguard transitions during soft restart/boot.
                            // Only emit early sleep-start notification when the runtime is already active.
                            if(kind==1&&VideoDepthRuntime.isReady()){
                                try{VideoDepthRuntime.nativeLifecycle(msg.what);}
                                catch(RuntimeException|LinkageError failure){
                                    Log.w(TAG,"VIDEO_TRANSITION_CALLBACK_ERROR",failure);
                                }
                                return chain.proceed();
                            }
                            Object result=chain.proceed();
                            if(kind!=0&&VideoDepthRuntime.isReady()){
                                try{VideoDepthRuntime.nativeLifecycle(msg.what);}
                                catch(RuntimeException|LinkageError failure){
                                    Log.w(TAG,"VIDEO_TRANSITION_CALLBACK_ERROR",failure);
                                }
                            }
                            return result;
                        }));
                Log.i(TAG,"VIDEO_TRANSITION_HOOK_BOUND");
            }catch(Exception|LinkageError unavailable){
                Log.i(TAG,"VIDEO_TRANSITION_HOOK_UNAVAILABLE "+unavailable.getClass().getSimpleName());
            }
            INSTALLED.put(loader, bridge);
            Log.i(TAG, "VIDEO_BRIDGE_BOUND");
        } catch (Exception | LinkageError error) {
            for (var h : handles) { try { h.unhook(); } catch (RuntimeException ignored) {} }
            Log.w(TAG, "VIDEO_BRIDGE_UNAVAILABLE", error);
        }
    }
    private synchronized boolean observe(Object engine, boolean shown) throws Exception {
        Object src = source.get(engine);
        // Ignore home/other-display engines, and duplicate visibility events.
        // Removal still matters if a previously tracked engine changed its source.
        if (shown && src != null && which.getInt(src) == 6)
            return visible.put(engine, true) == null;
        return visible.remove(engine) != null;
    }
    private synchronized boolean remove(Object engine) { return visible.remove(engine) != null; }
    private void signalReady(Object reportedSession) throws Exception {
        Object engine=uniqueVisible();
        if(engine==null || reportedSession==null)return;
        Handler worker=(Handler)handler.get(engine);
        if(worker==null)return;
        WeakReference<Object> engineRef=new WeakReference<>(engine);
        WeakReference<Object> sessionRef=new WeakReference<>(reportedSession);
        Runnable check=()->{
            try {
                Object current=engineRef.get(), reported=sessionRef.get();
                if(current==null||reported==null||current!=uniqueVisible())return;
                Object c=controller.get(current);
                if(c==null||session.get(c)!=reported)return;
                Object src=source.get(current);
                if(src==null||which.getInt(src)!=6)return;
                // This notification only expedites a normal sample; never
                // assume a position or modify the native playback state.
                if((boolean)ready.invoke(reported)&&!(boolean)released.invoke(reported))
                    PROBE_MAIN.post(VideoDepthRuntime::nativePlayerReady);
            } catch(Exception|LinkageError ignored){}
        };
        if(Looper.myLooper()==worker.getLooper())check.run();
        else worker.post(check);
    }
    private synchronized Object uniqueVisible() {
        return visible.size() == 1 ? visible.keySet().iterator().next() : null;
    }
    private void probeVisibilityChanged() {
        PROBE_MAIN.post(() -> {
            long token = ++probeGeneration;
            VideoDepthRuntime.nativeVisibilityChanged(uniqueVisible() != null);
            if (uniqueVisible() != null && !probeSucceeded && !VideoDepthRuntime.renderEnabled())
                PROBE_MAIN.postDelayed(() -> probe(token, 0), 350);
        });
    }
    private void probe(long token, int attempt) {
        if (token != probeGeneration || probeSucceeded || uniqueVisible() == null
                || VideoDepthRuntime.renderEnabled()) return;
        request(PROBE_MAIN, sample -> {
            if (token != probeGeneration || VideoDepthRuntime.renderEnabled()) return;
            if (sample != null && sample.hasPosition()) {
                probeSucceeded = true;
                Rect r = sample.visibleSurface();
                // No paths or media contents in logs. The surface rectangle is not a source crop.
                Log.i(TAG, "VIDEO_PROBE_OK positionMs=" + sample.positionMs()
                        + " source=" + sample.videoWidth() + "x" + sample.videoHeight()
                        + " surface=" + r.left + "," + r.top + "," + r.right + "," + r.bottom);
            } else if (attempt < 2) {
                PROBE_MAIN.postDelayed(() -> probe(token, attempt + 1), 650);
            } else {
                Log.i(TAG, "VIDEO_PROBE_NO_READY_SESSION");
            }
        });
    }
    static synchronized VideoPlaybackBridge forLoader(ClassLoader loader) {
        return INSTALLED.get(loader);
    }
    static synchronized VideoPlaybackBridge activeBridge() {
        return INSTALLED.size() == 1 ? INSTALLED.values().iterator().next() : null;
    }
    /** Callbacks are posted to caller's chosen Handler. Null = unavailable. No auto polling. */
    void request(Handler destination, Consumer<Sample> callback) {
        if (!pending.compareAndSet(false, true)) { destination.post(() -> callback.accept(null)); return; }
        Object engine = uniqueVisible();
        if (engine == null) { pending.set(false); destination.post(() -> callback.accept(null)); return; }
        WeakReference<Object> ref = new WeakReference<>(engine);
        AtomicBoolean completed = new AtomicBoolean();
        final Runnable[] timeout = new Runnable[1];
        Consumer<Sample> finish = sample -> {
            if (!completed.compareAndSet(false, true)) return;
            destination.removeCallbacks(timeout[0]);
            pending.set(false);
            destination.post(() -> callback.accept(sample));
        };
        // Cancel completed requests' timeouts to reduce wake-time main queue traffic.
        timeout[0] = () -> finish.accept(null);
        if (!destination.postDelayed(timeout[0], 250)) { pending.set(false); return; }
        try {
            Handler worker = (Handler) handler.get(engine);
            if (worker == null || !worker.post(() -> {
                Sample sample = null;
                try {
                    Object current = ref.get();
                    if (current != null && current == uniqueVisible() && !completed.get()) {
                        Object c = controller.get(current);
                        Object s = c == null ? null : session.get(c);
                        // Geometry and source may exist before the native session reports ready.
                        // A negative position is metadata-only; it can authorize a bounded source-verified provisional startup matte, never synchronized playback.
                        Object src = source.get(current);
                        Object loc = src == null ? null : location.get(src);
                        String path = videoFile.isInstance(loc) ? (String) filePath.get(loc) : null;
                        Point dimensions = (Point) size.get(current);
                        Rect rect = (Rect) surfaceRect.invoke(current);
                        if(src != null && which.getInt(src)==6 && path!=null && !path.isEmpty()
                                && dimensions!=null && dimensions.x>0 && dimensions.y>0
                                && rect!=null && !rect.isEmpty()) {
                            int ms=-1;
                            if(s!=null && (boolean)ready.invoke(s) && !(boolean)released.invoke(s))
                                ms=(int)position.invoke(s);
                            if(src==source.get(current) && current==uniqueVisible()
                                    && c==controller.get(current) && (c==null||s==session.get(c)))
                                sample=new Sample(ms,dimensions.x,dimensions.y,new Rect(rect),path,SystemClock.elapsedRealtime());
                        }
                    }
                } catch (Exception | LinkageError ignored) { }
                finish.accept(sample);
            })) finish.accept(null);
        } catch (Exception | LinkageError error) { finish.accept(null); }
    }
}
