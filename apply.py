#!/usr/bin/env python3
"""Apply video-depth source changes to the exact clean Dressroom Advanced revision.
Default is dry-run; pass --write to modify the checkout. No Android device changes.
"""
from pathlib import Path
import argparse, subprocess

EXPECTED='7580179633fb6942f689547d3805fd9241424b08'
BASE='app/src/main/java/dev/denver/dressroomadvanced'
NEW=('VideoMaskTimeline.java','VideoPlaybackBridge.java','VideoMaskPack.java','VideoDepthRuntime.java','VideoDepthBroker.java','VideoAutoClient.java','VideoAutoGeometry.java','VideoAutoGeometryMath.java','VideoFramePolicy.java','VideoDepthProgressRow.java','VideoWakePolicy.java')

def replace_once(text,old,new):
    if text.count(old)!=1: raise ValueError(f'Unexpected upstream anchor: {old[:100]!r} ({text.count(old)})')
    return text.replace(old,new,1)

def patch_module(s):
    old='public void onPackageReady(PackageReadyParam param) {\n        if (!PlatformGate.supported()) return;'
    return replace_once(s,old,old+'''
        if ("com.android.systemui".equals(param.getPackageName())) {
            VideoPlaybackBridge.install(this, param.getClassLoader());
        }''')

def patch_runtime(s):
    old='    private void apply(View view) {\n        boolean providerReady = false;\n        try {'
    return replace_once(s,old,old+'\n            VideoDepthRuntime.watch(view);')

def patch_depth(s):
    old='    private static final Map<View, Entry> entries =\n            Collections.synchronizedMap(new WeakHashMap<>());'
    s=replace_once(s,old,old+'''
    // Dynamic entries are independent: native still-image state is never overwritten.
    private static final Map<View, Entry> videoEntries =
            Collections.synchronizedMap(new WeakHashMap<>());

    record PreparedVideo(Bitmap mask, Rect bounds, Path path) {}

    /** Called only by the video worker; no shared static mask cache is mutated. */
    static PreparedVideo prepareVideo(byte[] png, Rect crop) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap raw = BitmapFactory.decodeByteArray(png, 0, png.length, options);
        if (raw == null) return null;
        Bitmap matte = raw;
        boolean published = false;
        try {
            if (crop.left < 0 || crop.top < 0 || crop.right > raw.getWidth()
                    || crop.bottom > raw.getHeight() || crop.isEmpty()) return null;
            matte = Bitmap.createBitmap(raw, crop.left, crop.top, crop.width(), crop.height());
            Rect bounds = MaskAlpha.bounds(matte);
            if (bounds.isEmpty()) return null;
            PreparedVideo result = new PreparedVideo(matte, bounds, contour(matte));
            published = true;
            return result;
        } finally {
            if (matte != raw) raw.recycle();
            if (!published) matte.recycle();
            // Successfully published bitmaps are reclaimed by GC only, never recycled while HWUI may read them.
        }
    }

    static void applyVideo(View view, PreparedVideo prepared) {
        Entry previous = videoEntries.get(view);
        if (previous != null && previous.mask == prepared.mask()) return;
        videoEntries.put(view, new Entry(prepared));
        // Reuse upstream geometry tracking. Parent RenderNode animation can
        // move digits without rerecording the children's display lists.
        DepthViewMotion.watch(view, true);
        invalidateTree(view);
        refreshNativeBlur(view);
    }

    static boolean hasVideo(View view) { return videoEntries.containsKey(view); }

    static void clearVideo(View view) {
        if (videoEntries.remove(view) != null) {
            Entry still = entries.get(view);
            if (still == null || !still.runtimeMotion || !still.wholeDraw)
                DepthViewMotion.watch(view, false);
            invalidateTree(view);
            refreshNativeBlur(view);
        }
    }

    private static Entry renderEntry(View view) {
        Entry video = videoEntries.get(view);
        return video != null ? video : entries.get(view);
    }
''')
    # The static-image disable path must not detach the independent video
    # geometry observer while a video entry is installed.
    if s.count('DepthViewMotion.watch(view, false);') != 3:
        raise ValueError('Unexpected depth motion disable count')
    s=s.replace('DepthViewMotion.watch(view, false);',
                'DepthViewMotion.watch(view, hasVideo(view));')
    # Only the three draw hooks should select a dynamic override.
    start=s.index('    static synchronized void install(XposedModule module)'); end=s.index('    private static Matrix visibleMask',start)
    section=s[start:end]
    if section.count('Entry entry = entries.get(view);')!=3: raise ValueError('Unexpected draw hook count')
    section=section.replace('Entry entry = entries.get(view);','Entry entry = renderEntry(view);')
    s=s[:start]+section+s[end:]
    s=replace_once(s,'    private static Entry inheritedSubject(View view) {\n        for (View current = view; current != null; ) {\n            Entry entry = entries.get(current);','    private static Entry inheritedSubject(View view) {\n        for (View current = view; current != null; ) {\n            Entry entry = renderEntry(current);')
    s=replace_once(s,'return mediaSuspended(view)\n                || entry.runtimeMotion', 'return mediaSuspended(view)\n                || (entry.video && !VideoDepthRuntime.drawable(view))\n                || entry.runtimeMotion')
    s=replace_once(s,'        float width = screenWidth * entry.previewScale;', '''        if (entry.video) {
            screenWidth = VideoDepthRuntime.displayWidth();
            screenHeight = VideoDepthRuntime.displayHeight();
            if (screenWidth <= 0 || screenHeight <= 0) return null;
            Matrix exact = new Matrix();
            exact.setRectToRect(new RectF(0, 0, entry.mask.getWidth(), entry.mask.getHeight()),
                    new RectF(-hostX, -hostY, screenWidth - hostX, screenHeight - hostY),
                    Matrix.ScaleToFit.FILL);
            return exact;
        }
        float width = screenWidth * entry.previewScale;''')
    s=replace_once(s,'        boolean runtimeMotion;\n', '        boolean runtimeMotion;\n        boolean video;\n')
    s=replace_once(s,'        Entry(byte[] png, Bitmap mask) {', '''        Entry(PreparedVideo prepared) {
            png = new byte[0];
            mask = prepared.mask();
            alphaBounds = prepared.bounds();
            subject = prepared.path();
            live = null;
            enabled = true;
            wholeDraw = true;
            video = true;
        }

        Entry(byte[] png, Bitmap mask) {''')
    return s

def patch_panel(s):
    old='''                boolean imageAvailable = module.depthImageAvailable();
                toggle(
                        "Clock behind subject",'''
    new='''                boolean imageAvailable = module.depthImageAvailable();
                if (!imageAvailable && VideoAutoGeometry.supportedDevice()) {
                    try {
                        int videoMode = VideoDepthBroker.readMode(context);
                        toggle("Clock behind subject (video)", videoMode == 1, true, enabled -> {
                            VideoDepthBroker.setMode(context, enabled ? 1 : 2);
                            setStatus(enabled ? "Video depth enabled. Apply wallpaper and lock the phone to detect." : "Video depth disabled.");
                        });
                        label("Samsung native video wallpapers only. Detection runs locally after applying the wallpaper. Preview does not show the generated video matte.", 12, false);
                        VideoDepthProgressRow.attach(label("Last applied video: checking…", 12, false));
                        if (videoMode == 0) {
                            label("Existing manual masks still work. Enable automatic video depth for other videos.", 12, false);
                            action("Disable manual video depth", "").setOnClickListener(v -> {
                                try { VideoDepthBroker.setMode(context, 2); refresh(); }
                                catch (Exception e) { error(e); }
                            });
                        }
                        action("Retry video subject detection", "").setOnClickListener(v -> {
                            try {
                                context.getContentResolver().call(VideoDepthBroker.URI, "retry", null, null);
                                setStatus("Retry requested. Lock the phone with the applied video.");
                            } catch (Exception e) { error(e); }
                        });
                    } catch (Exception | LinkageError unavailable) {
                        label("Video depth worker unavailable: " + unavailable.getClass().getSimpleName(), 12, false);
                    }
                } else {
                toggle(
                        "Clock behind subject",'''
    s=replace_once(s,old,new)
    return replace_once(s,'''            }
            section("Typography");''','''                }
            }
            section("Typography");''')

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('checkout');p.add_argument('--write',action='store_true');a=p.parse_args();root=Path(a.checkout).resolve()
    def git(*args):return subprocess.check_output(['git','-C',str(root),*args],text=True).strip()
    if git('rev-parse','HEAD')!=EXPECTED:raise SystemExit('Wrong upstream revision; no files modified.')
    base=root/BASE; edits={base/'DressroomModule.java':patch_module,base/'clock/RuntimeClockHooks.java':patch_runtime,base/'depth/DepthEffects.java':patch_depth,base/'clock/NativeClockPanel.java':patch_panel}; new={base/'depth'/f:Path(__file__).with_name(f) for f in NEW}
    if any(f.exists() for f in new) or git('status','--porcelain','--',*[str(x.relative_to(root)) for x in [*edits,*new]]):raise SystemExit('Dirty target or patch already applied; no files modified.')
    old={f:f.read_text(encoding='utf-8') for f in edits}; updated={f:edits[f](s) for f,s in old.items()}; additions={f:src.read_text(encoding='utf-8') for f,src in new.items()}
    for f in [*updated,*additions]: print(f.relative_to(root))
    if not a.write: print('Dry-run passed. Nothing written.');return
    created=[]
    try:
        for f,s in additions.items():
            with f.open('x',encoding='utf-8') as out:created.append(f);out.write(s)
        for f,s in updated.items():f.write_text(s,encoding='utf-8')
    except BaseException:
        for f,s in old.items():f.write_text(s,encoding='utf-8')
        for f in created:f.unlink(missing_ok=True)
        raise
    print('Applied guarded v0.3 source patch. Runtime stays disabled without explicit calibration.')
if __name__=='__main__':main()
