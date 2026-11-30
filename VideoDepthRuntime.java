package dev.denver.dressroomadvanced;

import android.app.Application;
import android.app.KeyguardManager;
import android.content.*;
import android.graphics.Rect;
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
    private static Context context;
    private static boolean initialized, loading, enabled, inFlight;
    private static long generation;
    private static long confirmedAt;
    private static String lastSamplePath;
    // Worker-owned after initial load. Configuration is immutable until SystemUI restart.
    private static Config config;
    private static VideoMaskPack pack;
    private static String verifiedPath;
    private static long verifiedLength, verifiedModified;
    private static boolean identityValid;
    private static int preparedId = -1;
    private static DepthEffects.PreparedVideo prepared;
    private static boolean staticPack;
    private static final Runnable TICK = VideoDepthRuntime::tick;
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
    static boolean renderEnabled() { return enabled || loading; }
    static void watch(View v) {
        if (Looper.myLooper()!=Looper.getMainLooper()) { MAIN.post(() -> watch(v)); return; }
        if (!"com.android.systemui".equals(Application.getProcessName())) return;
        try { if (!DepthBinding.provider(v)) return; }
        catch (RuntimeException | LinkageError error) { return; }
        if (CLOCKS.add(v)) {
            v.addOnLayoutChangeListener((view,l,t,r,b,ol,ot,or,ob) -> {
                if (l!=ol || t!=ot || r!=or || b!=ob) schedule(0);
            });
            v.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View view) { schedule(0); }
                @Override public void onViewDetachedFromWindow(View view) { DepthEffects.clearVideo(view); if(!anyEligible()) stop(); }
            });
        }
        if (!initialized && !loading) initialize(v.getContext());
        else schedule(0);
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
                pack=null; Log.i(TAG,"VIDEO_DEPTH_DISABLED: "+e.getClass().getSimpleName());
            }
            final boolean available = ok;
            MAIN.post(() -> {
                loading=false; initialized=true;
                if(!available) return;
                try {
                    IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_ON);
                    filter.addAction(Intent.ACTION_SCREEN_OFF); filter.addAction(Intent.ACTION_USER_PRESENT);
                    context.registerReceiver(new BroadcastReceiver() {
                        @Override public void onReceive(Context c,Intent intent) {
                            if(Intent.ACTION_SCREEN_ON.equals(intent.getAction())) schedule(150); else stop();
                        }
                    },filter,Context.RECEIVER_NOT_EXPORTED);
                    enabled=true; schedule(0);
                    Log.i(TAG,"VIDEO_DEPTH_PACK_READY");
                } catch (RuntimeException e) { Log.w(TAG,"VIDEO_DEPTH_LIFECYCLE_UNAVAILABLE",e); }
            });
        });
    }
    /** Pure display check, safe to call from a draw hook. Keyguard verified by scheduler. */
    static boolean drawable(View v) {
        return displayEligible(v) && confirmedAt>0 && SystemClock.elapsedRealtime()-confirmedAt <= (staticPack?650:150);
    }
    private static boolean displayEligible(View v) {
        Display d=v.getDisplay(); return enabled && v.isAttachedToWindow() && v.isShown()
                && d!=null && d.getState()==Display.STATE_ON && v.getWindowVisibility()==View.VISIBLE;
    }
    private static boolean anyEligible() {
        if(!enabled || context==null) return false;
        try {
            PowerManager pm=context.getSystemService(PowerManager.class);
            KeyguardManager km=context.getSystemService(KeyguardManager.class);
            if(pm==null || km==null || !pm.isInteractive() || !km.isKeyguardLocked()) return false;
            for(View v: CLOCKS) if(displayEligible(v) && compatible(v)) return true;
        } catch(RuntimeException ignored){}
        return false;
    }
    private static boolean compatible(View v) {
        try {
            WindowManager wm=v.getContext().getSystemService(WindowManager.class);
            if(wm==null || config==null) return false;
            Rect b=wm.getCurrentWindowMetrics().getBounds();
            if (b.width()!=config.displayWidth || b.height()!=config.displayHeight) return false;
            for(Class<?> c=v.getClass();c!=null;c=c.getSuperclass())
                if("com.samsung.android.uniform.widget.clock.AbsClockView".equals(c.getName()))
                    return DepthBlurHooks.ready(c.getClassLoader());
        } catch(Exception | LinkageError ignored){}
        return false;
    }
    private static void schedule(long ms) {
        if(!enabled || inFlight) return;
        MAIN.removeCallbacks(TICK); MAIN.postDelayed(TICK,ms);
    }
    private static void clear() { confirmedAt=0; for(View v:new ArrayList<>(CLOCKS)) DepthEffects.clearVideo(v); }
    private static void stop() { generation++; MAIN.removeCallbacks(TICK); clear(); }
    private static void tick() {
        if(!anyEligible()) {clear(); return;}
        VideoPlaybackBridge bridge=VideoPlaybackBridge.activeBridge();
        if(bridge==null) {clear(); schedule(500); return;}
        inFlight=true; long token=generation;
        bridge.request(MAIN, sample -> {
            if(token!=generation || !anyEligible()) {done(token,null,500); return;}
            if(sample==null) {done(token,null,250); return;}
            if(!sample.sourcePath().equals(lastSamplePath) || !config.surface.equals(sample.visibleSurface())) clear();
            lastSamplePath=sample.sourcePath();
            IO.execute(() -> {
                DepthEffects.PreparedVideo result=null;
                try {result=select(sample);} catch(Exception | LinkageError e) { /* fail closed */ }
                DepthEffects.PreparedVideo frame=result;
                MAIN.post(() -> done(token,frame,staticPack?250:33));
            });
        });
    }
    private static void done(long token,DepthEffects.PreparedVideo frame,long delay) {
        inFlight=false;
        if(token!=generation || !anyEligible()) {clear(); if(anyEligible()) schedule(0); return;}
        if(frame==null) clear();
        else {
            confirmedAt=SystemClock.elapsedRealtime();
            for(View v:new ArrayList<>(CLOCKS)) {
                if(displayEligible(v) && compatible(v)) DepthEffects.applyVideo(v,frame); else DepthEffects.clearVideo(v);
            }
        }
        schedule(delay);
    }
    private static DepthEffects.PreparedVideo select(VideoPlaybackBridge.Sample sample) throws Exception {
        if(sample.videoWidth()!=pack.width || sample.videoHeight()!=pack.height || !config.surface.equals(sample.visibleSurface())) return null;
        File media=new File(sample.sourcePath()); long length=media.length(), modified=media.lastModified();
        if(!sample.sourcePath().equals(verifiedPath) || length!=verifiedLength || modified!=verifiedModified) {
            identityValid=false; verifiedPath=sample.sourcePath(); verifiedLength=length; verifiedModified=modified;
            identityValid=pack.sha256.equals(VideoMaskPack.hash(media)) && media.length()==length && media.lastModified()==modified;
        }
        if(!identityValid) return null;
        int id=pack.maskAt(sample.positionMs()); if(id<0) return null;
        if(id!=preparedId || prepared==null) {
            DepthEffects.PreparedVideo next=DepthEffects.prepareVideo(pack.png(id),config.crop);
            if(next==null) return null;
            prepared=next; preparedId=id;
        }
        if(SystemClock.elapsedRealtime()-sample.sampledAtMs()>(staticPack?500:100)) return null;
        return prepared;
    }
}
