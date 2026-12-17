#!/usr/bin/env python3
"""Apply video-depth source changes to the exact clean Dressroom Advanced revision.
Default is dry-run; pass --write to modify the checkout. No Android device changes.
"""
from pathlib import Path
import argparse, subprocess

EXPECTED='7580179633fb6942f689547d3805fd9241424b08'
BASE='app/src/main/java/dev/denver/dressroomadvanced'
NEW=('VideoMaskTimeline.java','VideoPlaybackBridge.java','VideoMaskPack.java','VideoDepthRuntime.java','VideoDepthBroker.java','VideoAutoClient.java','VideoAutoGeometry.java','VideoAutoGeometryMath.java','VideoFramePolicy.java','VideoDepthProgressRow.java','VideoWakePolicy.java','VideoGenerationState.java','VideoDepthEditorController.java','EditorVideoDepthBridge.java','VideoSourceCopy.java','StartupProfiler.java','DexMappingCache.java')

def replace_once(text,old,new):
    if text.count(old)!=1: raise ValueError(f'Unexpected upstream anchor: {old[:100]!r} ({text.count(old)})')
    return text.replace(old,new,1)

def patch_module(s):
    old='public void onPackageReady(PackageReadyParam param) {\n        if (!PlatformGate.supported()) return;'
    s=replace_once(s,old,old+'''
        if ("com.android.systemui".equals(param.getPackageName())
                && "com.android.systemui".equals(processName)) {
            VideoPlaybackBridge.install(this, param.getClassLoader());
        }
        if ("com.samsung.android.app.dressroom".equals(param.getPackageName())
                && "com.samsung.android.app.dressroom".equals(processName)) {
            EditorVideoDepthBridge.install(this, param.getClassLoader());
        }''')
    # Observe uncommitted video source key in Dressroom without affecting image depth behavior.
    s=replace_once(
        s,
        '            state.known = true;\n            state.image = current.image();',
        '            state.known = true;\n            state.image = current.image();\n            if (!current.image() && current.key() != null && !current.key().isEmpty()) {\n                VideoDepthEditorController.observeSourceKey(editorContext, current.key());\n            }'
    )
    # Atomically promote pending video depth mask when user confirms wallpaper save once.
    s=replace_once(
        s,
        '            if (snapshot != null && editorContext != null) {\n                try {\n                    stampSavedSource(snapshot);',
        '            if (editorContext != null && !VideoDepthEditorController.activeSourceSha().isEmpty()) {\n                VideoDepthEditorController.promoteAsync(editorContext, VideoDepthEditorController.activeSourceSha());\n            }\n            if (snapshot != null && editorContext != null) {\n                try {\n                    stampSavedSource(snapshot);'
    )
    s=replace_once(
        s,
        '                                        DepthEffects.resetEditor();\n                                        if (depthAuto != null) depthAuto.reset();',
        '                                        DepthEffects.resetEditor();\n                                        if (depthAuto != null) depthAuto.reset();\n                                        VideoDepthEditorController.shutdown();'
    )
    # v0.5.4 (A1/A3): Wrap prepareRenderer() in DexSignatures.cachedRun() so provider/blur/widget
    # hook installation never re-opens and re-parses APK DEX files repeatedly on EditMainActivity.onCreate().
    s=replace_once(
        s,
        '''    void prepareRenderer(Object renderer) {
        if (renderer == null) return;
        ClassLoader loader = renderer.getClass().getClassLoader();
        synchronized (rendererHooks) {
            if (rendererHooks.contains(loader) || !rendererInstalling.add(loader)) return;
        }
        HookTransaction previousInstallation = editorInstallation.get();
        try (HookTransaction transaction = new HookTransaction()) {
            editorInstallation.set(transaction);
            Class<?> base =
                    Class.forName(
                            "com.samsung.android.uniform.widget.clock.AbsClockView", false, loader);
            ClockBinding binding = ClockBinding.of(base);
            VariableFonts.install(this, base, this::fontSettings);
            DepthEffects.install(this);
            ShadowEffects.install(this);
            if (!binding.legacy) {
                BlurEffects.install(this, base);
                widgetEngine.install(loader);
            } else if (!binding.clockStyle) {
                DepthBlurHooks.install(this, base);
            }''',
        '''    void prepareRenderer(Object renderer) {
        if (renderer == null) return;
        ClassLoader loader = renderer.getClass().getClassLoader();
        synchronized (rendererHooks) {
            if (rendererHooks.contains(loader) || !rendererInstalling.add(loader)) return;
        }
        final long providerStartWall = StartupProfiler.elapsedNanos();
        final long providerStartCpu = StartupProfiler.threadCpuNanos();
        DexSignatures.cachedRun(() -> {
        HookTransaction previousInstallation = editorInstallation.get();
        try (HookTransaction transaction = new HookTransaction()) {
            editorInstallation.set(transaction);
            Class<?> base =
                    Class.forName(
                            "com.samsung.android.uniform.widget.clock.AbsClockView", false, loader);
            ClockBinding binding;
            try (StartupProfiler.Span _s = StartupProfiler.beginGroup("provider_clock_binding")) {
                binding = ClockBinding.of(base);
            }
            try (StartupProfiler.Span _s = StartupProfiler.beginGroup("provider_variable_fonts")) {
                VariableFonts.install(this, base, this::fontSettings);
            }
            try (StartupProfiler.Span _s = StartupProfiler.beginGroup("provider_depth_effects")) {
                DepthEffects.install(this);
            }
            try (StartupProfiler.Span _s = StartupProfiler.beginGroup("provider_shadow_effects")) {
                ShadowEffects.install(this);
            }
            if (!binding.legacy) {
                try (StartupProfiler.Span _s = StartupProfiler.beginGroup("provider_blur_effects")) {
                    BlurEffects.install(this, base);
                }
                try (StartupProfiler.Span _s = StartupProfiler.beginGroup("provider_widget_engine")) {
                    widgetEngine.install(loader);
                }
            } else if (!binding.clockStyle) {
                try (StartupProfiler.Span _s = StartupProfiler.beginGroup("provider_depth_blur_hooks")) {
                    DepthBlurHooks.install(this, base);
                }
            }'''
    )
    s=replace_once(
        s,
        '''            if (previousInstallation == null) editorInstallation.remove();
            else editorInstallation.set(previousInstallation);
        }
    }''',
        '''            if (previousInstallation == null) editorInstallation.remove();
            else editorInstallation.set(previousInstallation);
            StartupProfiler.providerInit(
                    renderer.getClass().getName(),
                    StartupProfiler.elapsedNanos() - providerStartWall,
                    providerStartCpu < 0L ? -1L : (StartupProfiler.threadCpuNanos() - providerStartCpu));
        }
        });
    }'''
    )
    s=replace_once(
        s,
        '''            DexSignatures.cachedRun(() -> {
            try (HookTransaction transaction = new HookTransaction()) {
                editorInstallation.set(transaction);''',
        '''            StartupProfiler.editorInitBegin(processName);
            DexSignatures.cachedRun(() -> {
            try (HookTransaction transaction = new HookTransaction()) {
                editorInstallation.set(transaction);'''
    )
    s=replace_once(
        s,
        '''                log(
                        Log.INFO,
                        TAG,
                        "Editor adapter installed: "
                                + (editorBinding.legacy
                                        ? "Dressroom 2.9.60.50/51 (core controls)"
                                        : "Dressroom signature shim"));''',
        '''                String adapterLabel = editorBinding.legacy
                        ? "Dressroom 2.9.60.50/51 (core controls)"
                        : "Dressroom signature shim";
                log(Log.INFO, TAG, "Editor adapter installed: " + adapterLabel);
                StartupProfiler.editorInitComplete(adapterLabel);'''
    )
    return s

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

    private static final ThreadLocal<Matrix> VIDEO_EXACT_MATRIX = ThreadLocal.withInitial(Matrix::new);
    private static final ThreadLocal<RectF> VIDEO_SRC_RECT = ThreadLocal.withInitial(RectF::new);
    private static final ThreadLocal<RectF> VIDEO_DST_RECT = ThreadLocal.withInitial(RectF::new);
    private static final Map<View, Long> videoBlurTimestamps =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final long VIDEO_BLUR_MIN_INTERVAL_MS = 200L;

    static void applyVideo(View view, PreparedVideo prepared) {
        Entry previous = videoEntries.get(view);
        if (previous != null && previous.mask == prepared.mask()) return;
        boolean firstInstall = previous == null;
        boolean boundsChanged = previous == null || !previous.alphaBounds.equals(prepared.bounds());
        boolean majorShift = previous != null && (
                Math.abs(previous.alphaBounds.left - prepared.bounds().left) > 24
                || Math.abs(previous.alphaBounds.top - prepared.bounds().top) > 24
                || Math.abs(previous.alphaBounds.right - prepared.bounds().right) > 24
                || Math.abs(previous.alphaBounds.bottom - prepared.bounds().bottom) > 24);
        videoEntries.put(view, new Entry(prepared));
        if (firstInstall) {
            DepthViewMotion.watch(view, true);
        }
        view.invalidate();
        // Rebuild native Samsung Glass blur on initial install, on large (>24 px) subject shifts,
        // or on routine bounds changes at most every 200 ms (<= 5 Hz).
        long now = android.os.SystemClock.elapsedRealtime();
        Long last = videoBlurTimestamps.get(view);
        if (firstInstall || majorShift || (boundsChanged && (last == null || now - last >= VIDEO_BLUR_MIN_INTERVAL_MS))) {
            videoBlurTimestamps.put(view, now);
            refreshNativeBlur(view);
        }
    }

    /** Apply a progressive temporal mask inside the Dressroom lock screen preview editor,
     * mapped strictly to the observed LockVideoTextureView surface bounds (never full-screen). */
    static void applyVideoEditor(View view, PreparedVideo prepared, RectF surfaceScreenRect) {
        if (view == null || prepared == null || surfaceScreenRect == null || surfaceScreenRect.isEmpty()) return;
        Entry previous = videoEntries.get(view);
        boolean boundsChanged = previous == null || !previous.alphaBounds.equals(prepared.bounds());
        boolean rectChanged = previous == null || previous.editorSurfaceBounds == null
                || !previous.editorSurfaceBounds.equals(surfaceScreenRect);
        if (previous != null && previous.mask == prepared.mask() && !rectChanged) return;
        boolean firstInstall = previous == null;
        boolean majorShift = previous != null && (
                Math.abs(previous.alphaBounds.left - prepared.bounds().left) > 24
                || Math.abs(previous.alphaBounds.top - prepared.bounds().top) > 24
                || Math.abs(previous.alphaBounds.right - prepared.bounds().right) > 24
                || Math.abs(previous.alphaBounds.bottom - prepared.bounds().bottom) > 24);
        videoEntries.put(view, new Entry(prepared, new RectF(surfaceScreenRect)));
        if (firstInstall) {
            DepthViewMotion.watch(view, true);
        }
        view.invalidate();
        long now = android.os.SystemClock.elapsedRealtime();
        Long last = videoBlurTimestamps.get(view);
        if (firstInstall || majorShift || ((boundsChanged || rectChanged) && (last == null || now - last >= VIDEO_BLUR_MIN_INTERVAL_MS))) {
            videoBlurTimestamps.put(view, now);
            refreshNativeBlur(view);
        }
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
    s=replace_once(s,'return mediaSuspended(view)\n                || entry.runtimeMotion', 'return mediaSuspended(view)\n                || (entry.video && entry.editorSurfaceBounds == null && !VideoDepthRuntime.drawable(view))\n                || entry.runtimeMotion')
    s=replace_once(s,'        float width = screenWidth * entry.previewScale;', '''        if (entry.video) {
            Matrix exact = VIDEO_EXACT_MATRIX.get();
            RectF srcRect = VIDEO_SRC_RECT.get();
            RectF dstRect = VIDEO_DST_RECT.get();
            srcRect.set(0, 0, entry.mask.getWidth(), entry.mask.getHeight());
            if (entry.editorSurfaceBounds != null && !entry.editorSurfaceBounds.isEmpty()) {
                dstRect.set(
                        entry.editorSurfaceBounds.left - hostX,
                        entry.editorSurfaceBounds.top - hostY,
                        entry.editorSurfaceBounds.right - hostX,
                        entry.editorSurfaceBounds.bottom - hostY);
                exact.setRectToRect(srcRect, dstRect, Matrix.ScaleToFit.FILL);
                return exact;
            }
            screenWidth = VideoDepthRuntime.displayWidth();
            screenHeight = VideoDepthRuntime.displayHeight();
            if (screenWidth <= 0 || screenHeight <= 0) return null;
            dstRect.set(-hostX, -hostY, screenWidth - hostX, screenHeight - hostY);
            exact.setRectToRect(srcRect, dstRect, Matrix.ScaleToFit.FILL);
            return exact;
        }
        float width = screenWidth * entry.previewScale;''')
    s=replace_once(s,'        boolean runtimeMotion;\n', '        boolean runtimeMotion;\n        boolean video;\n        RectF editorSurfaceBounds;\n')
    s=replace_once(s,'        Entry(byte[] png, Bitmap mask) {', '''        Entry(PreparedVideo prepared) {
            this(prepared, null);
        }

        Entry(PreparedVideo prepared, RectF editorSurfaceBounds) {
            png = new byte[0];
            mask = prepared.mask();
            alphaBounds = prepared.bounds();
            subject = prepared.path();
            live = null;
            enabled = true;
            wholeDraw = true;
            video = true;
            this.editorSurfaceBounds = editorSurfaceBounds;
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
                        int cachedMode = VideoDepthEditorController.cachedMode();
                        toggle("Clock behind subject (video)", cachedMode == 1, true, enabled -> {
                            VideoDepthEditorController.setModeAsync(context, enabled ? 1 : 2,
                                ok -> setStatus(enabled
                                    ? "Video depth enabled. Preview updates automatically when ready."
                                    : "Video depth disabled."),
                                err -> error(new RuntimeException(err)));
                            if (!enabled) {
                                VideoDepthEditorController.cancelAsync(context, VideoDepthEditorController.activeSourceSha());
                            }
                        });
                        if (cachedMode < 0) {
                            VideoDepthEditorController.readModeAsync(context, resolved -> {
                                if (resolved >= 0 && resolved != cachedMode) refresh();
                            });
                        }
                        label("Samsung native video wallpapers only. Detection runs locally off the UI thread with progressive preview.", 12, false);
                        VideoDepthProgressRow.attach(label("Checking video depth status…", 12, false));
                        if (cachedMode == 0) {
                            label("Existing manual masks still work. Enable automatic video depth for other videos.", 12, false);
                            action("Disable manual video depth", "").setOnClickListener(v -> {
                                VideoDepthEditorController.setModeAsync(context, 2,
                                    ok -> refresh(),
                                    err -> error(new RuntimeException(err)));
                            });
                        }
                        action("Retry video subject detection", "").setOnClickListener(v -> {
                            VideoDepthEditorController.retryAsync(context, VideoDepthEditorController.activeSourceSha(),
                                () -> setStatus("Retry requested. Processing in background…"),
                                err -> error(new RuntimeException(err)));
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


def patch_dex_signatures(s):
    # v0.5.4 (A2): Process-local immutable result cache keyed by (file identity, anchors, target)
    # so repeated lookups across threads and hook phases never re-parse APK DEX bytes.
    s=replace_once(
        s,
        '''    private static final ThreadLocal<Session> session = new ThreadLocal<>();''',
        '''    private static final ThreadLocal<Session> session = new ThreadLocal<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, List<Body>> FIND_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int FIND_CACHE_LIMIT = 512;

    private static String findCacheKey(File source, Set<String> anchors, Target target) {
        StringBuilder sb = new StringBuilder(128);
        sb.append(DexMappingCache.fileIdentity(source)).append('|');
        if (target != null) {
            sb.append(target.owner).append('#').append(target.name)
              .append(target.parameters).append("->").append(target.result)
              .append(target.callers ? "@c" : "@d");
        }
        sb.append('|');
        if (anchors != null && !anchors.isEmpty()) {
            List<String> sorted = new ArrayList<>(anchors);
            java.util.Collections.sort(sorted);
            for (String a : sorted) sb.append(a).append(';');
        }
        return sb.toString();
    }'''
    )
    s=replace_once(
        s,
        '''    private static List<Body> read(File source, Set<String> anchors, Target target)
            throws IOException {
        List<Body> result = new ArrayList<>();
        Session active = session.get();''',
        '''    private static List<Body> read(File source, Set<String> anchors, Target target)
            throws IOException {
        String cacheKey = findCacheKey(source, anchors, target);
        List<Body> cachedResult = FIND_CACHE.get(cacheKey);
        if (cachedResult != null) {
            StartupProfiler.recordCacheHit("mem", source.getName());
            return cachedResult;
        }
        StartupProfiler.recordCacheMiss("mem", source.getName());
        List<Body> result = new ArrayList<>();
        Session active = session.get();'''
    )
    s=replace_once(
        s,
        '''                } catch (IndexOutOfBoundsException
                        | IllegalArgumentException
                        | ArithmeticException error) {
                    throw new IOException("Invalid DEX while resolving editor signatures", error);
                }
            }
            return result;
        }
        visitDex(source, bytes -> {
            result.addAll(inspect(bytes, anchors, target));
            return false;
        });
        return result;''',
        '''                } catch (IndexOutOfBoundsException
                        | IllegalArgumentException
                        | ArithmeticException error) {
                    throw new IOException("Invalid DEX while resolving editor signatures", error);
                }
            }
            List<Body> immutable = List.copyOf(result);
            if (FIND_CACHE.size() < FIND_CACHE_LIMIT) FIND_CACHE.put(cacheKey, immutable);
            return immutable;
        }
        visitDex(source, bytes -> {
            result.addAll(inspect(bytes, anchors, target));
            return false;
        });
        List<Body> immutable = List.copyOf(result);
        if (FIND_CACHE.size() < FIND_CACHE_LIMIT) FIND_CACHE.put(cacheKey, immutable);
        return immutable;'''
    )
    return s

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('checkout');p.add_argument('--write',action='store_true');a=p.parse_args();root=Path(a.checkout).resolve()
    def git(*args):return subprocess.check_output(['git','-C',str(root),*args],text=True).strip()
    if git('rev-parse','HEAD')!=EXPECTED:raise SystemExit('Wrong upstream revision; no files modified.')
    base=root/BASE; edits={base/'DressroomModule.java':patch_module,base/'clock/RuntimeClockHooks.java':patch_runtime,base/'depth/DepthEffects.java':patch_depth,base/'clock/NativeClockPanel.java':patch_panel,base/'compat/shared/DexSignatures.java':patch_dex_signatures}; new={base/'depth'/f:Path(__file__).with_name(f) for f in NEW}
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
