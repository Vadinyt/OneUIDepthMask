package dev.denver.dressroomadvanced;

import android.app.Application;
import android.app.KeyguardManager;
import android.content.*;
import android.graphics.Rect;
import android.graphics.Point;
import android.os.*;
import android.util.Log;
import android.view.Display;
import android.view.View;
import android.view.WindowManager;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** Opt-in runtime. No calibrated config = no rendering, no playback sampling. */
final class VideoDepthRuntime {
    private static final String TAG = "OneUIDepthMask";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<View> CLOCKS = Collections.newSetFromMap(new WeakHashMap<>());
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r,"OneUI-video-depth"); t.setDaemon(true); return t;
    });
    // Identity checks must not queue behind decoding, hashing or mask preparation.
    private static final ExecutorService WARM_IO=Executors.newSingleThreadExecutor(r->{
        Thread t=new Thread(r,"OneUI-warm-identity");t.setDaemon(true);return t;
    });
    private static Context context;
    private static volatile boolean initialized, loading, enabled;
    private static boolean inFlight, listenersRegistered;
    private static BroadcastReceiver lifecycleReceiver;
    private static android.hardware.display.DisplayManager.DisplayListener displayListener;
    private static android.database.ContentObserver modeObserver;
    private static long generation;
    private static long confirmedAt, retryUntil, wakeAt, wakeProbeUntil;
    private static long scheduledAt=Long.MAX_VALUE;
    private static boolean wakeReported,nativeReported,prewarmAttempted,prepareReported,readyPulse,readyEventReported,staleReported;
    private static long nextHashAttempt;
    private static String lastStatus = "", lastWorkerStatus = "";
    private static boolean applied;
    // Keep only an already submitted matte during an outgoing visibility
    // transition. No position extrapolation or decoder work while asleep.
    private static long exitUntil;
    private static WarmGuard exitGuard;
    // A single, bounded reference to the last actually submitted automatic
    // temporal matte. It is not a new sample and cannot refresh its own age.
    private record ConfirmedFrame(DepthEffects.PreparedVideo frame,long sampledAt,long epoch){}
    private static ConfirmedFrame lastConfirmed;
    private static boolean guardedSnapshot(long maxAge){
        ConfirmedFrame frame=lastConfirmed;
        return frame!=null&&frame.epoch()==wallpaperEpoch&&modeObserverReady
                &&warmFrame!=null&&warmGuard!=null&&warmGuard.candidate==warmFrame
                &&!warmGuard.invalid.get()&&VideoWakePolicy.permitFresh(armedAt,SystemClock.elapsedRealtime())
                &&VideoWakePolicy.recent(frame.sampledAt(),SystemClock.elapsedRealtime(),maxAge);
    }
    private static boolean continuityValid(){
        return applied&&confirmedAt>0&&guardedSnapshot(VideoWakePolicy.CONTINUITY_MS);
    }
    // Explicit, early native sleep phase. Never treat a completed sleep as
    // an interactive lockscreen simply because PowerManager lags a callback.
    private static boolean nativeSleeping;
    private static boolean exitAttempted;
    static void nativeLifecycle(int what){
        if(Looper.myLooper()!=Looper.getMainLooper()){
            MAIN.post(()->nativeLifecycle(what));return;
        }
        if(!enabled)return;
        int kind=VideoWakePolicy.lifecycleKind(what);
        if(kind==0)return;
        Log.i(TAG,"VIDEO_TRANSITION_NATIVE what="+what+" kind="+kind);
        if(kind==1){ // started going to sleep / screen turning off
            if(!nativeSleeping){
                nativeSleeping=true;exitAttempted=false;
                stopForSleep();
                armWarm();
            }
        }else if(kind==2){ // screen turned off
            nativeSleeping=true;
            finishSleep("screen_off"); // explicit screen-off terminates all rendering
        }else if(kind==3){ // started waking / screen turning on
            if(nativeSleeping){
                nativeSleeping=false;exitAttempted=false;
                cancelExit();
                // Only clear if this is still the outgoing entry. If the
                // broadcast raced ahead and attached a valid warm matte, retain it.
                if(!confirmedFresh()&&!warmValid()&&!startupValid())clear();
            }
            if(lockInteractive())screenOn();
        }else if(kind==4){ // finished going to sleep
            nativeSleeping=true;
            finishSleep("native_finished");
        }
    }
    private static void finishSleep(String reason){
        if(exitUntil!=0)Log.i(TAG,"VIDEO_TRANSITION_HOLD_END reason="+reason);
        stop();
    }
    private static final Runnable EXIT_EXPIRE=()->{
        if(exitUntil!=0&&SystemClock.elapsedRealtime()>=exitUntil){
            cancelExit();
            if(!applied&&!warmValid()&&!startupValid())clear();
            Log.i(TAG,"VIDEO_TRANSITION_HOLD_END reason=deadline");
        }
    };
    private static final Runnable FRAME_EXPIRE=VideoDepthRuntime::expireFrame;
    private static void expireFrame(){
        if(applied&&!confirmedFresh()){
            if(continuityValid()){
                long remaining=lastConfirmed.sampledAt()+VideoWakePolicy.CONTINUITY_MS-SystemClock.elapsedRealtime();
                MAIN.postDelayed(FRAME_EXPIRE,Math.max(1,remaining+1));
                return;
            }
            confirmedAt=0;applied=false;
            if(!exitValid()&&!warmValid()&&!startupValid())clearUnlessExit();
        }
    }
    private static boolean confirmedFresh(){
        long now=SystemClock.elapsedRealtime();
        return confirmedAt>0&&now>=confirmedAt&&now-confirmedAt<=(staticPack?650:250);
    }
    private static boolean keyguardLocked(){
        if(context==null)return false;
        try{
            KeyguardManager km=context.getSystemService(KeyguardManager.class);
            return km!=null&&km.isKeyguardLocked();
        }catch(RuntimeException error){return false;}
    }
    private static boolean mainDisplayOn(){
        try{
            android.hardware.display.DisplayManager dm=context.getSystemService(android.hardware.display.DisplayManager.class);
            Display d=dm==null?null:dm.getDisplay(Display.DEFAULT_DISPLAY);
            return d!=null&&d.getState()==Display.STATE_ON;
        }catch(RuntimeException error){return false;}
    }
    private static boolean exitValid(){
        return VideoWakePolicy.exitValid(exitUntil,SystemClock.elapsedRealtime())
                &&(exitGuard==null||!exitGuard.invalid.get())&&keyguardLocked()&&mainDisplayOn();
    }
    private static void cancelExit(){
        exitUntil=0;exitGuard=null;MAIN.removeCallbacks(EXIT_EXPIRE);
    }
    private static boolean beginExit(){
        if(exitValid())return true; // never extend a hold on repeated callbacks
        cancelExit();
        if(nativeSleeping&&exitAttempted)return false;
        if(nativeSleeping)exitAttempted=true;
        boolean fresh=confirmedFresh()||continuityValid()||warmValid()||startupValid();
        // Restore only a recently submitted, source-observed automatic
        // frame, and only at the early native sleep boundary.
        boolean retained=nativeSleeping&&guardedSnapshot(VideoWakePolicy.EXIT_SNAPSHOT_MS);
        boolean locked=keyguardLocked(),on=mainDisplayOn();
        if((!fresh&&!retained)||!locked||!on){
            if(nativeSleeping)Log.i(TAG,"VIDEO_TRANSITION_HOLD_SKIP fresh="+fresh+" retained="+retained+" locked="+locked+" displayOn="+on);
            return false;
        }
        if(warmFromPermit&&(warmGuard==null||warmGuard.invalid.get()))return false;
        boolean present=false,restored=false;
        try{
            for(View v:new ArrayList<>(CLOCKS)){
                if(!displayEligible(v)||!compatible(v))continue;
                if((!fresh||!DepthEffects.hasVideo(v))&&retained){
                    DepthEffects.applyVideo(v,lastConfirmed.frame());restored=true;
                }
                if(DepthEffects.hasVideo(v))present=true;
            }
        }catch(RuntimeException|LinkageError failure){clear();return false;}
        if(!present){
            if(nativeSleeping)Log.i(TAG,"VIDEO_TRANSITION_HOLD_SKIP noSubmittedClock");
            return false;
        }
        if(retained||warmFromPermit||continuityValid())exitGuard=warmGuard;
        long age=lastConfirmed==null?-1:SystemClock.elapsedRealtime()-lastConfirmed.sampledAt();
        exitUntil=SystemClock.elapsedRealtime()+VideoWakePolicy.EXIT_HOLD_MS;
        MAIN.postDelayed(EXIT_EXPIRE,VideoWakePolicy.EXIT_HOLD_MS+1);
        Log.i(TAG,"VIDEO_TRANSITION_HOLD_BEGIN restored="+restored+" sampleAgeMs="+age);
        return true;
    }
    private static void clearUnlessExit(){
        if(exitValid())return;
        if(!guardedSnapshot(VideoWakePolicy.EXIT_SNAPSHOT_MS))lastConfirmed=null;
        clearEntries();
    }
    private static String lastSamplePath;
    private static Rect lastSampleSurface;
    private static int lastSampleWidth,lastSampleHeight;
    // Main-thread provisional render state. Never survives a generation change.
    private static DepthEffects.PreparedVideo startupFrame;
    private static long startupSampleAt;
    private static boolean startupReported;
    // A snapshot is created only after a successful synchronized automatic
    // sample and a stable, positive Android lock-wallpaper ID.
    private record WarmFrame(int wallpaperId,String path,long length,long modified,
                             int width,int height,Rect surface,DepthEffects.PreparedVideo frame){}
    private static WarmFrame warmFrame;
    private static long wallpaperEpoch;
    private static boolean warmPending,warmAttempted,firstDrawReported;
    private static boolean warmApplied,warmFromPermit,warmArmPending,modeObserverReady;
    private static long warmExpiry,armedAt;
    private static WarmGuard warmGuard;
    // Event-driven invalidation: no background polling or keeping the player awake.
    private static final class WarmGuard {
        final WarmFrame candidate;
        final java.util.concurrent.atomic.AtomicBoolean invalid=new java.util.concurrent.atomic.AtomicBoolean();
        final FileObserver observer;
        WarmGuard(WarmFrame candidate) throws IOException {
            this.candidate=candidate;
            File file=new File(candidate.path()),parent=file.getParentFile();
            if(parent==null||!parent.isDirectory()||!file.isFile())throw new IOException("Missing wallpaper");
            observer=new FileObserver(parent,FileObserver.MODIFY|FileObserver.CLOSE_WRITE
                    |FileObserver.ATTRIB|FileObserver.MOVED_FROM|FileObserver.MOVED_TO
                    |FileObserver.CREATE|FileObserver.DELETE|FileObserver.DELETE_SELF|FileObserver.MOVE_SELF){
                @Override public void onEvent(int event,String name){
                    if(file.getName().equals(name)||(event&(FileObserver.DELETE_SELF|FileObserver.MOVE_SELF))!=0){
                        invalid.set(true);
                        MAIN.post(()->{
                            if(warmGuard==WarmGuard.this&&warmFrame==candidate){
                                forgetWarm();discardStartup();clear();poke(0);
                                Log.i(TAG,"VIDEO_WARM_FILE_CHANGED");
                            }
                        });
                    }
                }
            };
            observer.startWatching();
        }
        void close(){invalid.set(true);observer.stopWatching();}
    }
    private static boolean identityMatches(WarmFrame candidate) {
        try {
            File file=new File(candidate.path());
            return VideoDepthBroker.readMode(context)==1&&lockWallpaperId()==candidate.wallpaperId()
                    &&file.length()==candidate.length()&&file.lastModified()==candidate.modified();
        }catch(Exception|LinkageError unavailable){return false;}
    }
    private static void armWarm(){
        if(!modeObserverReady||warmFrame==null||warmArmPending)return;
        WarmFrame candidate=warmFrame;WarmGuard existing=warmGuard;long epoch=wallpaperEpoch;
        warmArmPending=true;
        WARM_IO.execute(()->{
            WarmGuard guard=existing;
            boolean ok=false;
            try {
                if(guard==null||guard.invalid.get())guard=new WarmGuard(candidate);
                ok=!guard.invalid.get()&&identityMatches(candidate)&&!guard.invalid.get();
            }catch(Exception|LinkageError ignored){}
            if(!ok&&guard!=null)guard.invalid.set(true);
            final WarmGuard result=guard;final boolean verified=ok;final long when=SystemClock.elapsedRealtime();
            MAIN.post(()->{
                if(epoch!=wallpaperEpoch||candidate!=warmFrame){
                    if(result!=null&&result!=warmGuard)result.close();
                    return;
                }
                warmArmPending=false;
                if(!verified||result==null||result.invalid.get()){
                    if(result!=null&&result!=warmGuard)result.close();
                    forgetWarm();discardStartup();clear();Log.i(TAG,"VIDEO_WARM_ARM_REJECTED");return;
                }
                if(warmGuard!=null&&warmGuard!=result)warmGuard.close();
                warmGuard=result;armedAt=when;
                Log.i(TAG,"VIDEO_WARM_ARMED");
            });
        });
    }
    private static final Runnable WARM_EXPIRE=()->{
        if(warmApplied&&SystemClock.elapsedRealtime()>=warmExpiry){
            warmApplied=false;if(!applied)clearUnlessExit();
        }
    };
    private static int lockWallpaperId(){
        try{
            android.app.WallpaperManager wm=context.getSystemService(android.app.WallpaperManager.class);
            return wm==null?-1:wm.getWallpaperId(android.app.WallpaperManager.FLAG_LOCK);
        }catch(RuntimeException|LinkageError unavailable){return -1;}
    }
    private static void forgetWarm(){
        wallpaperEpoch++;lastConfirmed=null;warmFrame=null;warmPending=false;warmAttempted=false;warmArmPending=false;armedAt=0;
        if(warmGuard!=null){warmGuard.close();warmGuard=null;}
        dropWarm();
    }
    private static void dropWarm(){
        warmApplied=false;warmFromPermit=false;warmExpiry=0;MAIN.removeCallbacks(WARM_EXPIRE);
    }
    private static boolean warmValid(){
        return warmApplied&&warmFrame!=null
                &&(!warmFromPermit||(warmGuard!=null&&!warmGuard.invalid.get()))
                &&VideoWakePolicy.warmWindow(wakeAt,SystemClock.elapsedRealtime(),warmExpiry);
    }
    private static void activateWarm(boolean fromPermit){
        if(!VideoWakePolicy.startupWindow(wakeAt,SystemClock.elapsedRealtime()))return;
        warmApplied=true;warmFromPermit=fromPermit;warmExpiry=wakeAt+VideoWakePolicy.WAKE_PROBE_MS;
        MAIN.removeCallbacks(WARM_EXPIRE);
        MAIN.postDelayed(WARM_EXPIRE,Math.max(1,warmExpiry-SystemClock.elapsedRealtime()+1));
        drawWarm();
    }
    private static void tryWarm(){
        if(warmAttempted||warmFrame==null||applied||wakeReported||nativeReported||!lockInteractive())return;
        long now=SystemClock.elapsedRealtime();
        if(!VideoWakePolicy.startupWindow(wakeAt,now))return;
        warmAttempted=true;
        WarmFrame candidate=warmFrame;long token=generation,epoch=wallpaperEpoch;
        // A recently armed, observed snapshot can be used provisionally now.
        // Revalidate the actual ID/mode/file asynchronously in every case.
        if(modeObserverReady&&warmGuard!=null&&warmGuard.candidate==candidate
                &&!warmGuard.invalid.get()&&VideoWakePolicy.permitFresh(armedAt,now)){
            activateWarm(true);
            Log.i(TAG,"VIDEO_WAKE_ARMED_FAST_PATH elapsedMs="+(SystemClock.elapsedRealtime()-wakeAt));
        }
        WARM_IO.execute(()->{
            final boolean match=identityMatches(candidate);
            MAIN.post(()->{
                if(epoch!=wallpaperEpoch||candidate!=warmFrame)return;
                if(!match){forgetWarm();discardStartup();clear();Log.i(TAG,"VIDEO_WAKE_WARM_REJECTED");poke(0);return;}
                if(token!=generation||applied||nativeReported||wakeReported||!lockInteractive())return;
                if(!VideoWakePolicy.startupWindow(wakeAt,SystemClock.elapsedRealtime()))return;
                activateWarm(false);
            });
        });
    }
    private static boolean drawWarm(){
        if(!warmValid()||!lockInteractive())return false;
        boolean rendered=false;
        try{
            for(View v:new ArrayList<>(CLOCKS)){
                if(displayEligible(v)&&compatible(v)){
                    DepthEffects.applyVideo(v,warmFrame.frame());rendered=true;
                }
            }
            if(rendered&&!startupReported){
                startupReported=true;
                Log.i(TAG,"VIDEO_WAKE_WARM_DEPTH elapsedMs="+(SystemClock.elapsedRealtime()-wakeAt));
            }
        }catch(RuntimeException|LinkageError failure){dropWarm();clear();return false;}
        return rendered;
    }
    private static void primeWarm(VideoPlaybackBridge.Sample sample){
        // Called once after a successful synchronized sample, off the draw path.
        if(warmPending||warmFrame!=null)return;
        warmPending=true;
        long epoch=wallpaperEpoch;
        IO.execute(()->{
            WarmFrame next=null;
            try{
                int id=lockWallpaperId();
                File file=new File(sample.sourcePath());
                long length=file.length(),modified=file.lastModified();
                if(id>0&&length>0&&modified>0&&AUTO.mode(context)==1){
                    DepthEffects.PreparedVideo frame=AUTO.startup(context,sample,displayWidth(),displayHeight());
                    if(frame!=null&&frame.mask().getAllocationByteCount()<=4L*1024*1024
                            &&id==lockWallpaperId()&&length==file.length()&&modified==file.lastModified())
                        next=new WarmFrame(id,sample.sourcePath(),length,modified,sample.videoWidth(),
                                sample.videoHeight(),new Rect(sample.visibleSurface()),frame);
                }
            }catch(Exception|LinkageError error){workerStatus("VIDEO_WARM_PRIME_ERROR "+error.getClass().getSimpleName());}
            final WarmFrame result=next;
            MAIN.post(()->{
                if(epoch!=wallpaperEpoch)return;
                warmPending=false;
                if(result!=null){
                    warmFrame=result;
                    Log.i(TAG,"VIDEO_WARM_CACHE_READY");armWarm();
                }
            });
        });
    }
    private static final Runnable STARTUP_EXPIRE=()->{
        if(startupFrame!=null&&!startupValid()){discardStartup();if(!applied)clearUnlessExit();}
    };
    // Worker-owned after initial load. Configuration is immutable until SystemUI restart.
    private static Config config;
    private static VideoMaskPack pack;
    private static String verifiedPath;
    private static long verifiedLength, verifiedModified;
    private static boolean identityValid;
    private static int preparedId = -1;
    private static DepthEffects.PreparedVideo prepared;
    private static boolean staticPack;
    private record SelectionResult(DepthEffects.PreparedVideo frame, boolean isStatic, boolean automatic) {}
    private static final VideoAutoClient AUTO = new VideoAutoClient();
    private static final Runnable TICK = () -> {
        scheduledAt=Long.MAX_VALUE;
        tick();
    };
    private static final class Config {
        final Rect crop, surface;
        final int displayWidth, displayHeight;
        Config(File dir) throws IOException {
            File file = new File(dir,"config.properties");
            if (!file.isFile() || file.length()>8192) throw new IOException("No opt-in configuration");
            Properties p = new Properties();
            try (InputStream in = new FileInputStream(file)) { p.load(in); }
            if (!"true".equals(p.getProperty("enabled"))) throw new IOException("Disabled");
            crop = rect(p,"crop",0,4096); surface = rect(p,"surface",-8192,8192);
            displayWidth = VideoMaskPack.number(p,"display.width",1,4096);
            displayHeight = VideoMaskPack.number(p,"display.height",1,4096);
        }
        private static Rect rect(Properties p,String prefix,int lo,int hi) throws IOException {
            Rect r = new Rect(VideoMaskPack.number(p,prefix+".left",lo,hi),
                    VideoMaskPack.number(p,prefix+".top",lo,hi),
                    VideoMaskPack.number(p,prefix+".right",lo,hi),
                    VideoMaskPack.number(p,prefix+".bottom",lo,hi));
            if(r.isEmpty()) throw new IOException("Empty "+prefix);
            return r;
        }
    }
    private VideoDepthRuntime() {}
    static boolean isReady() { return enabled && initialized; }
    static boolean renderEnabled() { return enabled || loading; }
    private static void status(String message) {
        if (!message.equals(lastStatus)) { lastStatus = message; Log.i(TAG, message); }
    }
    private static void workerStatus(String message) {
        if (!message.equals(lastWorkerStatus)) { lastWorkerStatus = message; Log.i(TAG, message); }
    }
    // Called on the main looper from the actual Samsung video visibility hook.
    static void nativeVisibilityChanged(boolean visible) {
        if (!enabled) return;
        if(nativeSleeping){
            if(!visible)stopForSleep();
            return;
        }
        if (visible) {
            if (lockInteractive()) beginWake();
            poke(0);
        } else {
            // Invalidate immediately on loss of the visible native engine,
            // but do not reset a physical wake's timer on transient hide/show.
            if(lockInteractive()) suspendNative();
            else stopForSleep();
        }
    }
    static void nativePlayerReady() {
        if(!enabled || !lockInteractive() || applied)return;
        beginWake();
        if(!readyEventReported) {
            readyEventReported=true;
            Log.i(TAG,"VIDEO_WAKE_NATIVE_EVENT elapsedMs="+(SystemClock.elapsedRealtime()-wakeAt));
        }
        // Never start concurrent native/IO requests. If one is already in
        // flight, consume this pulse when it completes.
        if(inFlight){readyPulse=true;return;}
        poke(0);
    }
    private static void beginWake() {
        long now=SystemClock.elapsedRealtime();
        if(wakeAt==0){
            wakeAt=now;lastConfirmed=null;
            wakeReported=nativeReported=prewarmAttempted=prepareReported=readyEventReported=staleReported=readyPulse=false;
            startupReported=false;firstDrawReported=false;warmAttempted=false;dropWarm();discardStartup();
            Log.i(TAG,"VIDEO_WAKE_BEGIN");
        }
    }
    private static void screenOn() {
        // The broadcast is a fallback when a native lifecycle callback is
        // missing. It must not be gated by the prior sleep phase.
        nativeSleeping=false;exitAttempted=false;
        // Resume from the existing warm cache, not the outgoing frame.
        if(exitUntil!=0){cancelExit();if(!applied&&!warmValid()&&!startupValid())clear();}
        beginWake();
        wakeProbeUntil=SystemClock.elapsedRealtime()+VideoWakePolicy.WAKE_PROBE_MS;
        tryWarm();poke(0);
    }
    private static void poke(long delay) {
        if (!enabled || nativeSleeping) return;
        if(lockInteractive()){beginWake();tryWarm();}
        retryUntil = SystemClock.elapsedRealtime() + 10_000;
        schedule(delay);
    }
    private static long retryDelay(long steady) {
        return VideoWakePolicy.retry(SystemClock.elapsedRealtime(),wakeAt,steady);
    }
    private static boolean lockInteractive() {
        if (!enabled || context == null || nativeSleeping) return false;
        try {
            PowerManager pm = context.getSystemService(PowerManager.class);
            KeyguardManager km = context.getSystemService(KeyguardManager.class);
            return pm != null && km != null && pm.isInteractive() && km.isKeyguardLocked();
        } catch (RuntimeException error) { return false; }
    }
    private static void retryIfWaiting() {
        long now=SystemClock.elapsedRealtime();
        if(now<retryUntil && (lockInteractive() || now<wakeProbeUntil))
            schedule(retryDelay(250));
    }
    static int displayWidth() { return config == null ? 1080 : config.displayWidth; }
    static int displayHeight() { return config == null ? 2340 : config.displayHeight; }
    static void watch(View v) {
        if (Looper.myLooper()!=Looper.getMainLooper()) { MAIN.post(() -> watch(v)); return; }
        if (!"com.android.systemui".equals(Application.getProcessName()) || !VideoAutoGeometry.supportedDevice()) return;
        try { if (!DepthBinding.provider(v)) return; }
        catch (RuntimeException | LinkageError error) { return; }
        if (CLOCKS.add(v)) {
            v.addOnLayoutChangeListener((view,l,t,r,b,ol,ot,or,ob) -> {
                if (l!=ol || t!=ot || r!=or || b!=ob) poke(0);
            });
            // Pre-draw is an opportunity to attach an already validated matte
            // to newly created clock views. Never block or cancel native drawing.
            final java.lang.ref.WeakReference<View> clockRef=new java.lang.ref.WeakReference<>(v);
            final android.view.ViewTreeObserver observer=v.getViewTreeObserver();
            observer.addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener(){
                @Override public boolean onPreDraw(){
                View v=clockRef.get();
                if(v==null){if(observer.isAlive())observer.removeOnPreDrawListener(this);return true;}
                if((!firstDrawReported||!DepthEffects.hasVideo(v)||(warmValid()&&!applied))
                        &&displayEligible(v)&&compatible(v)&&lockInteractive()){
                    beginWake();tryWarm();
                    try{
                        if(warmValid()&&!applied)DepthEffects.applyVideo(v,warmFrame.frame());
                        else if(!DepthEffects.hasVideo(v)&&(confirmedFresh()||continuityValid())
                                &&guardedSnapshot(VideoWakePolicy.CONTINUITY_MS)){
                            DepthEffects.applyVideo(v,lastConfirmed.frame());
                            Log.i(TAG,"VIDEO_TRANSITION_CLOCK_REATTACHED");
                        }
                    }catch(RuntimeException|LinkageError failure){dropWarm();clear();}
                    if(!firstDrawReported&&wakeAt>0){
                        firstDrawReported=true;
                        Log.i(TAG,"VIDEO_WAKE_FIRST_PREDRAW elapsedMs="+(SystemClock.elapsedRealtime()-wakeAt)
                                +" depthReady="+(DepthEffects.hasVideo(v)&&drawable(v)));
                    }
                }
                return true;
                }
            });
            Log.i(TAG, "VIDEO_CLOCK_WATCH " + v.getClass().getSimpleName());
            v.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View view) { poke(0); }
                @Override public void onViewDetachedFromWindow(View view) { DepthEffects.clearVideo(view); if(!anyEligible()) { clearUnlessExit(); retryIfWaiting(); } }
            });
        }
        if (!initialized && !loading) initialize(v.getContext());
        else if (!applied) poke(0);
    }
    private static void initialize(Context host) {
        loading = true;
        try {
            context = host.createPackageContext("com.android.systemui",0).createDeviceProtectedStorageContext();
        } catch (Exception e) { initialized=true; loading=false; return; }
        IO.execute(() -> {
            boolean ok = false;
            try {
                File dir = new File(context.getFilesDir(),"oneui-depth");
                config = new Config(dir); pack = new VideoMaskPack(new File(dir,"maskpack.zip"));
                if(config.crop.right>pack.width || config.crop.bottom>pack.height) throw new IOException("Crop outside source");
                staticPack = pack.unique==1;
                ok = true;
            } catch (Exception | LinkageError e) {
                if(pack!=null) try {pack.close();}catch(IOException ignored){}
                pack=null; config=null; Log.i(TAG,"VIDEO_LEGACY_PACK_UNAVAILABLE: "+e.getClass().getSimpleName());
            }
            // Prime the on-disk ZIP index before the first native sample. Source
            // validation and real playback position remain mandatory for rendering.
            try{AUTO.primeLocal(context);}catch(RuntimeException|LinkageError ignored){}
            final boolean available = ok;
            MAIN.post(() -> {
                loading=false; initialized=true;
                try {
                    if (listenersRegistered) { enabled = true; poke(0); return; }
                    IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_ON);
                    filter.addAction(Intent.ACTION_SCREEN_OFF); filter.addAction(Intent.ACTION_USER_PRESENT);
                    filter.addAction(Intent.ACTION_WALLPAPER_CHANGED);
                    lifecycleReceiver = new BroadcastReceiver() {
                        @Override public void onReceive(Context c,Intent intent) {
                            String action=intent.getAction();
                            if(Intent.ACTION_WALLPAPER_CHANGED.equals(action)){
                                generation++;forgetWarm();discardStartup();clear();prewarmAttempted=false;poke(0);
                            }else if(Intent.ACTION_SCREEN_ON.equals(action)) screenOn();
                            else {
                                if(Intent.ACTION_SCREEN_OFF.equals(action)){
                                    // Broadcast fallback, but do not reopen an already
                                    // completed native sleep transition.
                                    stopForSleep();armWarm();
                                }else {
                                    nativeSleeping=false;exitAttempted=false;
                                    stop(); // explicit user-present is a hard clear
                                }
                            }
                        }
                    };
                    context.registerReceiver(lifecycleReceiver,filter,Context.RECEIVER_NOT_EXPORTED);
                    listenersRegistered=true;
                    enabled=true;
                    try {
                        android.hardware.display.DisplayManager dm=context.getSystemService(android.hardware.display.DisplayManager.class);
                        displayListener=new android.hardware.display.DisplayManager.DisplayListener(){
                            @Override public void onDisplayAdded(int id){}
                            @Override public void onDisplayRemoved(int id){if(id==Display.DEFAULT_DISPLAY)stop();}
                            @Override public void onDisplayChanged(int id){
                                if(id==Display.DEFAULT_DISPLAY&&!mainDisplayOn()){
                                    // Stable DOZE/OFF never receives a video matte.
                                    if(exitUntil!=0)Log.i(TAG,"VIDEO_TRANSITION_HOLD_END reason=display_off");
                                    cancelExit();discardStartup();dropWarm();clear();
                                }
                            }
                        };
                        if(dm!=null)dm.registerDisplayListener(displayListener,MAIN);
                    }catch(RuntimeException error){Log.i(TAG,"VIDEO_TRANSITION_DISPLAY_LISTENER_UNAVAILABLE");}
                    try {
                        modeObserver=new android.database.ContentObserver(MAIN) {
                                @Override public void onChange(boolean selfChange) {
                                    // Mode changes or broker notifications invalidate provisional state.
                                    generation++;forgetWarm();discardStartup();clear();prewarmAttempted=false;
                                    IO.execute(AUTO::invalidateMode);
                                    poke(0);
                                }
                            };
                        context.getContentResolver().registerContentObserver(VideoDepthBroker.URI,false,modeObserver);
                        modeObserverReady=true;
                    } catch (RuntimeException error) { Log.i(TAG,"VIDEO_AUTO_OBSERVER_UNAVAILABLE"); }
                    poke(0);
                    if (available) Log.i(TAG,"VIDEO_DEPTH_PACK_READY");
                    Log.i(TAG,"VIDEO_AUTO_RUNTIME_READY");
                } catch (RuntimeException e) { Log.w(TAG,"VIDEO_DEPTH_LIFECYCLE_UNAVAILABLE",e); }
            });
        });
    }
    /** Pure display check, safe to call from a draw hook. Keyguard verified by scheduler. */
    static boolean drawable(View v) {
        return displayEligible(v) && (warmValid()||startupValid()||confirmedFresh()||continuityValid()||exitValid());
    }
    private static boolean displayEligible(View v) {
        Display d=v.getDisplay(); return enabled && v.isAttachedToWindow() && v.isShown()
                && d!=null && d.getState()==Display.STATE_ON && v.getWindowVisibility()==View.VISIBLE;
    }
    private static boolean anyEligible() {
        if (!lockInteractive()) { status("VIDEO_WAIT_LOCK_INTERACTIVE"); return false; }
        String reason = "VIDEO_WAIT_CLOCK_VISIBLE";
        for (View v : CLOCKS) {
            if (!displayEligible(v)) continue;
            reason = compatibilityIssue(v);
            if (reason == null) return true;
        }
        status(reason);
        return false;
    }
    private static boolean compatible(View v) { return compatibilityIssue(v) == null; }
    private static String compatibilityIssue(View v) {
        try {
            Display d = v.getDisplay();
            if (d == null || d.getDisplayId() != Display.DEFAULT_DISPLAY)
                return "VIDEO_WAIT_MAIN_DISPLAY";
            // CurrentWindowMetrics can be a clock window rather than the wallpaper display.
            Point real = new Point(); d.getRealSize(real);
            if (real.x != displayWidth() || real.y != displayHeight())
                return "VIDEO_DISPLAY_MISMATCH actual=" + real.x + "x" + real.y
                        + " expected=" + displayWidth() + "x" + displayHeight();
            for (Class<?> c = v.getClass(); c != null; c = c.getSuperclass())
                if ("com.samsung.android.uniform.widget.clock.AbsClockView".equals(c.getName()))
                    return DepthBlurHooks.ready(c.getClassLoader()) ? null : "VIDEO_WAIT_NATIVE_BLUR";
        } catch (Exception | LinkageError error) { return "VIDEO_CLOCK_CHECK_ERROR " + error.getClass().getSimpleName(); }
        return "VIDEO_CLOCK_PROVIDER_UNSUPPORTED";
    }
    private static void schedule(long ms) {
        if(!enabled || inFlight || nativeSleeping) return;
        long due=SystemClock.uptimeMillis()+Math.max(0,ms);
        // A later layout/visibility event must not postpone an already scheduled sample.
        if(due>=scheduledAt)return;
        MAIN.removeCallbacks(TICK);scheduledAt=due;MAIN.postAtTime(TICK,due);
    }
    private static boolean startupValid() {
        return startupFrame!=null&&VideoWakePolicy.startupValid(wakeAt,startupSampleAt,SystemClock.elapsedRealtime());
    }
    private static void discardStartup() {
        startupFrame=null;startupSampleAt=0;MAIN.removeCallbacks(STARTUP_EXPIRE);
    }
    private static void setStartup(DepthEffects.PreparedVideo frame,long sampledAt) {
        discardStartup();
        if(frame==null||!VideoWakePolicy.startupValid(wakeAt,sampledAt,SystemClock.elapsedRealtime()))return;
        startupFrame=frame;startupSampleAt=sampledAt;
        long expires=Math.min(wakeAt+VideoWakePolicy.WAKE_PROBE_MS,sampledAt+VideoWakePolicy.STARTUP_SAMPLE_MS);
        MAIN.postDelayed(STARTUP_EXPIRE,Math.max(1,expires-SystemClock.elapsedRealtime()+1));
    }
    private static boolean drawStartup() {
        if(!startupValid()||!lockInteractive())return false;
        boolean rendered=false;
        try {
            for(View v:new ArrayList<>(CLOCKS)) {
                if(displayEligible(v)&&compatible(v)){DepthEffects.applyVideo(v,startupFrame);rendered=true;}
                else DepthEffects.clearVideo(v);
            }
            if(rendered&&!startupReported){
                startupReported=true;
                Log.i(TAG,"VIDEO_WAKE_STARTUP_DEPTH elapsedMs="+(SystemClock.elapsedRealtime()-wakeAt));
            }
        }catch(RuntimeException|LinkageError error){
            discardStartup();clear();status("VIDEO_STARTUP_RENDER_ERROR");return false;
        }
        return rendered;
    }
    private static void clear() {
        lastConfirmed=null;
        clearEntries();
    }
    private static void clearEntries() {
        cancelExit();MAIN.removeCallbacks(FRAME_EXPIRE);
        confirmedAt=0; applied=false;
        for(View v:new ArrayList<>(CLOCKS)) DepthEffects.clearVideo(v);
    }
    private static void suspendNative() {
        // A brief native hide/show during the incoming animation is not
        // evidence of another source. Keep the existing bounded startup
        // matte, but reject all old in-flight samples and recheck geometry.
        if(warmValid()&&!nativeReported&&!wakeReported&&lockInteractive()){
            generation++;readyPulse=false;prewarmAttempted=false;discardStartup();
            MAIN.removeCallbacks(TICK);scheduledAt=Long.MAX_VALUE;
            Log.i(TAG,"VIDEO_TRANSITION_WAKE_RETAIN");
            retryIfWaiting();return;
        }
        boolean hold=beginExit();
        generation++;readyPulse=false;prewarmAttempted=false;discardStartup();dropWarm();warmAttempted=false;
        MAIN.removeCallbacks(TICK);scheduledAt=Long.MAX_VALUE;
        MAIN.removeCallbacks(FRAME_EXPIRE);confirmedAt=0;applied=false;
        if(!hold)clear();
        // Keep the existing retry deadline and wake timestamp. Visibility
        // notifications or the bounded fallback can resume sampling.
        retryIfWaiting();
    }
    private static void stopForSleep(){
        boolean hold=beginExit();
        resetScheduler();
        if(!hold)clear();
    }
    private static void resetScheduler(){
        generation++; retryUntil=0;wakeAt=0;wakeProbeUntil=0;discardStartup();dropWarm();warmAttempted=false;
        wakeReported=nativeReported=prewarmAttempted=prepareReported=readyEventReported=staleReported=readyPulse=false;
        MAIN.removeCallbacks(TICK);scheduledAt=Long.MAX_VALUE;
        MAIN.removeCallbacks(FRAME_EXPIRE);confirmedAt=0;applied=false;
    }
    private static void stop() {resetScheduler();clear();}
    private static void tick() {
        // Prepare the verified mask while the interactive lock screen is waking,
        // even before its clock view becomes visible. Never render in AOD.
        if(!lockInteractive()) {dropWarm();discardStartup();clearUnlessExit(); retryIfWaiting(); return;}
        beginWake();tryWarm();
        boolean visible=anyEligible();
        if(!visible) {
            clearUnlessExit();
            if(SystemClock.elapsedRealtime()>=retryUntil)return;
        }
        VideoPlaybackBridge bridge=VideoPlaybackBridge.activeBridge();
        if(bridge==null) {status("VIDEO_WAIT_BRIDGE"); discardStartup();
            if(!warmValid()&&!confirmedFresh()&&!continuityValid())clearUnlessExit();
            schedule(retryDelay(500));return;}
        inFlight=true; long token=generation;
        bridge.request(MAIN, sample -> {
            if(token!=generation || !lockInteractive()) {done(token,null,250); return;}
            if(sample==null) {status("VIDEO_WAIT_NATIVE_SAMPLE"); done(token,null,retryDelay(250)); return;}
            if(!sample.sourcePath().equals(lastSamplePath)||!sample.visibleSurface().equals(lastSampleSurface)
                    ||sample.videoWidth()!=lastSampleWidth||sample.videoHeight()!=lastSampleHeight) {
                forgetWarm();discardStartup();clear();prewarmAttempted=false;
            }
            // A remembered wallpaper must still agree with native geometry
            // as soon as the engine supplies it.
            if(warmFrame!=null&&(!sample.sourcePath().equals(warmFrame.path())
                    ||sample.videoWidth()!=warmFrame.width()||sample.videoHeight()!=warmFrame.height()
                    ||!sample.visibleSurface().equals(warmFrame.surface()))){
                forgetWarm();discardStartup();clear();
            }
            lastSamplePath=sample.sourcePath();lastSampleSurface=new Rect(sample.visibleSurface());
            lastSampleWidth=sample.videoWidth();lastSampleHeight=sample.videoHeight();
            if(!sample.hasPosition()) {
                status("VIDEO_WAIT_PLAYER_READY");
                long now=SystemClock.elapsedRealtime();
                // Refresh the verified source metadata while the bounded startup
                // approximation is active; do not generate or poll new packs.
                if(nativeReported||!VideoWakePolicy.startupWindow(wakeAt,now)
                        ||(prewarmAttempted&&startupFrame==null)){
                    done(token,null,retryDelay(250));return;
                }
                boolean first=!prewarmAttempted;prewarmAttempted=true;
                final long started=now;
                IO.execute(()->{
                    DepthEffects.PreparedVideo result=null;
                    try{result=AUTO.startup(context,sample,displayWidth(),displayHeight());}
                    catch(Exception|LinkageError e){workerStatus("VIDEO_PREWARM_ERROR "+e.getClass().getSimpleName());}
                    DepthEffects.PreparedVideo frame=result;
                    MAIN.post(()->{
                        if(token==generation){
                            setStartup(frame,sample.sampledAtMs());
                            if(first)Log.i(TAG,"VIDEO_WAKE_PREWARM workerMs="+(SystemClock.elapsedRealtime()-started));
                        }
                        done(token,null,retryDelay(80));
                    });
                });
                return;
            }
            // An unexpectedly resumed position must not use a first-frame matte.
            if(sample.positionMs()>VideoWakePolicy.STARTUP_MAX_POSITION_MS){
                dropWarm();discardStartup();warmAttempted=true;if(!applied)clear();
            }
            if(!nativeReported&&wakeAt>0){
                nativeReported=true;
                Log.i(TAG,"VIDEO_WAKE_NATIVE_READY elapsedMs="+(SystemClock.elapsedRealtime()-wakeAt)
                        +" positionMs="+sample.positionMs());
            }
            IO.execute(() -> {
                long started=SystemClock.elapsedRealtime();
                SelectionResult sel=null;
                try {sel=select(sample);} catch(Exception | LinkageError e) { workerStatus("VIDEO_SELECT_ERROR " + e.getClass().getSimpleName()); }
                final SelectionResult result=sel==null?new SelectionResult(null,false,false):sel;
                final DepthEffects.PreparedVideo frame=result.frame();
                final boolean isStatic=result.isStatic();
                final boolean isAuto=result.automatic();
                long workerMs=SystemClock.elapsedRealtime()-started;
                MAIN.post(() -> {
                    if(token==generation)staticPack=isStatic;
                    if(token==generation&&frame!=null&&!prepareReported&&wakeAt>0){
                        prepareReported=true;
                        Log.i(TAG,"VIDEO_WAKE_MASK_PREPARED elapsedMs="+(SystemClock.elapsedRealtime()-wakeAt)
                                +" workerMs="+workerMs);
                    }
                    // A slow cache load must not display an outdated temporal mask.
                    boolean fresh=VideoWakePolicy.fresh(sample.sampledAtMs(),SystemClock.elapsedRealtime(),isStatic);
                    if(token==generation&&!fresh&&!staleReported&&wakeAt>0) {
                        staleReported=true;
                        Log.i(TAG,"VIDEO_WAKE_STALE_SAMPLE ageMs="+(SystemClock.elapsedRealtime()-sample.sampledAtMs())
                                +" workerMs="+workerMs);
                    }
                    long delay=frame==null ? retryDelay(isAuto?100:500)
                            : !fresh ? 0 : (isStatic?250:80);
                    done(token,fresh?frame:null,delay,sample.sampledAtMs(),isAuto);
                    if(token==generation&&fresh&&frame!=null&&applied&&isAuto)
                        primeWarm(sample);
                });
            });
        });
    }
    private static void done(long token,DepthEffects.PreparedVideo frame,long delay) {
        done(token,frame,delay,0,false);
    }
    private static void done(long token,DepthEffects.PreparedVideo frame,long delay,long sampledAt,boolean automatic) {
        inFlight=false;
        boolean pulse=readyPulse;readyPulse=false;
        if(token!=generation) {
            // A stale callback may arrive after a new warm mask was attached.
            // Never clear a newer generation's valid frame here.
            if(!warmValid()&&!startupValid()&&!confirmedFresh()&&!continuityValid())clearUnlessExit();
            if(lockInteractive())schedule(0);else retryIfWaiting(); return;
        }
        if(!anyEligible()) {
            clearUnlessExit();
            if(pulse&&lockInteractive()&&SystemClock.elapsedRealtime()<retryUntil)schedule(0);
            else retryIfWaiting();
            return;
        }
        if(frame==null) {
            if(!drawWarm()&&!drawStartup()&&!confirmedFresh()&&!continuityValid()){
                discardStartup();clearUnlessExit();
            }
        } else {
            cancelExit();dropWarm();discardStartup();
            confirmedAt=SystemClock.elapsedRealtime();
            MAIN.removeCallbacks(FRAME_EXPIRE);
            MAIN.postDelayed(FRAME_EXPIRE,(staticPack?650:250)+1);
            try {
                for(View v:new ArrayList<>(CLOCKS)) {
                    if(displayEligible(v) && compatible(v)) DepthEffects.applyVideo(v,frame); else DepthEffects.clearVideo(v);
                }
                lastConfirmed=automatic&&sampledAt>0&&frame.mask().getAllocationByteCount()<=4L*1024*1024
                        ?new ConfirmedFrame(frame,sampledAt,wallpaperEpoch):null;
                if (!applied) status("VIDEO_DEPTH_APPLIED");
                applied=true;
                if(!wakeReported&&wakeAt>0) {
                    wakeReported=true;
                    Log.i(TAG,"VIDEO_WAKE_DEPTH_READY elapsedMs="+(SystemClock.elapsedRealtime()-wakeAt));
                }
            } catch (RuntimeException | LinkageError error) {
                status("VIDEO_RENDER_ERROR " + error.getClass().getSimpleName());
                clear();
            }
        }
        schedule(VideoWakePolicy.afterReadyPulse(delay,pulse,applied));
    }
    private static SelectionResult select(VideoPlaybackBridge.Sample sample) throws Exception {
        int mode=AUTO.mode(context);
        if(mode==2){workerStatus("VIDEO_AUTO_DISABLED");return new SelectionResult(null,false,false);}
        // Preserve the already validated manual pack for its exact source.
        if(pack!=null&&config!=null) {
            boolean legacyStatic=pack.unique==1;
            DepthEffects.PreparedVideo legacy=selectLegacy(sample);
            if(legacy!=null)return new SelectionResult(legacy,legacyStatic,false);
        }
        if(mode!=1)return new SelectionResult(null,false,false);
        DepthEffects.PreparedVideo auto=AUTO.select(context,sample,displayWidth(),displayHeight());
        return new SelectionResult(auto,AUTO.isStatic(),AUTO.hasPack());
    }
    private static DepthEffects.PreparedVideo selectLegacy(VideoPlaybackBridge.Sample sample) throws Exception {
        if(sample.videoWidth()!=pack.width || sample.videoHeight()!=pack.height || !config.surface.equals(sample.visibleSurface())) {
            workerStatus("VIDEO_SOURCE_GEOMETRY_MISMATCH source=" + sample.videoWidth() + "x" + sample.videoHeight() + " surface=" + sample.visibleSurface());
            return null;
        }
        File media=new File(sample.sourcePath()); long length=media.length(), modified=media.lastModified();
        if(!sample.sourcePath().equals(verifiedPath) || length!=verifiedLength || modified!=verifiedModified) {
            identityValid=false; verifiedPath=sample.sourcePath(); verifiedLength=length; verifiedModified=modified; nextHashAttempt=0;
        }
        if(!identityValid && SystemClock.elapsedRealtime() >= nextHashAttempt) {
            nextHashAttempt = SystemClock.elapsedRealtime() + 5000;
            try {
                String actual = VideoMaskPack.hash(media);
                if (media.length()!=length || media.lastModified()!=modified) {
                    workerStatus("VIDEO_SOURCE_CHANGED"); return null;
                }
                identityValid=pack.sha256.equals(actual);
                if (!identityValid) {
                    workerStatus("VIDEO_SOURCE_HASH_MISMATCH sha256=" + actual);
                    nextHashAttempt=Long.MAX_VALUE;
                } else workerStatus("VIDEO_SOURCE_HASH_OK");
            } catch (Exception error) {
                workerStatus("VIDEO_SOURCE_UNREADABLE " + error.getClass().getSimpleName());
                return null;
            }
        }
        if(!identityValid) return null;
        int id=pack.maskAt(sample.positionMs()); if(id<0) {workerStatus("VIDEO_FRAME_OUTSIDE_TIMELINE"); return null;}
        if(id!=preparedId || prepared==null) {
            DepthEffects.PreparedVideo next=DepthEffects.prepareVideo(pack.png(id),config.crop);
            if(next==null) {workerStatus("VIDEO_MASK_PREPARE_FAILED"); return null;}
            prepared=next; preparedId=id;
        }
        if(SystemClock.elapsedRealtime()-sample.sampledAtMs()>(staticPack?500:100)) {workerStatus("VIDEO_SAMPLE_STALE"); return null;}
        workerStatus("VIDEO_MASK_SELECTED"); return prepared;
    }
}
