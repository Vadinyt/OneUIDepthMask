#!/usr/bin/env python3
"""Apply video-depth source changes to the exact clean Dressroom Advanced revision.
Default is dry-run; pass --write to modify the checkout. No Android device changes.
"""
from pathlib import Path
import argparse, subprocess

EXPECTED='7580179633fb6942f689547d3805fd9241424b08'
BASE='app/src/main/java/dev/denver/dressroomadvanced'
NEW=('EditorEntry.java','EditorEntryPolicy.java','EditorTransitionBridge.java','EditorTransitionPolicy.java','FastAlphaPngEncoder.java','EditorResourceWarmup.java','VideoFrameMemo.java','VideoMaskTimeline.java','VideoPlaybackBridge.java','VideoMaskPack.java','VideoDepthRuntime.java','VideoDepthBroker.java','VideoAutoClient.java','VideoAutoGeometry.java','VideoAutoGeometryMath.java','VideoFramePolicy.java','VideoDepthProgressRow.java','VideoWakePolicy.java','VideoGenerationState.java','VideoDepthEditorController.java','EditorVideoDepthBridge.java','VideoSourceCopy.java','StartupProfiler.java','DexMappingCache.java','VideoSequentialTiming.java', 'VideoSequentialDecoder.java','VideoTemporalPropagator.java','VideoGenerationCheckpoint.java','WidgetPreferencesCache.java','PluginLookupCache.java','VideoFrameTaskGuard.java')

def replace_once(text,old,new):
    if text.count(old)!=1: raise ValueError(f'Unexpected upstream anchor: {old[:100]!r} ({text.count(old)})')
    return text.replace(old,new,1)

def patch_module(s):
    # This fork has its own signing key and release stream. Never offer an upstream APK.
    s=replace_once(s,'                                        android.app.Activity activity =\n                                                (android.app.Activity) chain.getThisObject();\n                                        activity.getWindow().getDecorView().postDelayed(\n                                                () -> UpdatePrompt.check(activity), 500);\n','')
    s=replace_once(s,'                                        UpdatePrompt.close((android.app.Activity) chain.getThisObject());\n','')
    if 'UpdatePrompt.' in s: raise ValueError('Unexpected upstream update prompt call')
    old='public void onPackageReady(PackageReadyParam param) {\n        if (!PlatformGate.supported()) return;'
    s=replace_once(s,old,old+'''
        if (StartupProfiler.isHookGroupDisabled("disable_all_hooks")) return;
        try {
            long vc = ((Number) Reflect.field(param.getApplicationInfo(), "longVersionCode")).longValue();
            String srcDir = (String) Reflect.field(param.getApplicationInfo(), "sourceDir");
            DexMappingCache.ensureConfigured(
                    param.getPackageName(),
                    processName,
                    vc,
                    android.os.Build.FINGERPRINT,
                    srcDir);
        } catch (Throwable ignored) {}
        if (!StartupProfiler.isHookGroupDisabled("disable_video_depth")) {
            if ("com.android.systemui".equals(param.getPackageName())
                    && "com.android.systemui".equals(processName)) {
                VideoPlaybackBridge.install(this, param.getClassLoader());
            }
            if ("com.samsung.android.app.dressroom".equals(param.getPackageName())
                    && "com.samsung.android.app.dressroom".equals(processName)) {
                EditorVideoDepthBridge.install(this, param.getClassLoader());
            }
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
        DexMappingCache.retryAttachContextAsync(renderer);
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
            if (!StartupProfiler.isHookGroupDisabled("disable_clock_hooks")) {
                try (StartupProfiler.Span _s = StartupProfiler.beginGroup("provider_variable_fonts")) {
                    VariableFonts.install(this, base, this::fontSettings);
                }
            }
            try (StartupProfiler.Span _s = StartupProfiler.beginGroup("provider_depth_effects")) {
                DepthEffects.install(this);
            }
            if (!StartupProfiler.isHookGroupDisabled("disable_clock_hooks")) {
                try (StartupProfiler.Span _s = StartupProfiler.beginGroup("provider_shadow_effects")) {
                    ShadowEffects.install(this);
                }
            }
            if (!binding.legacy) {
                if (!StartupProfiler.isHookGroupDisabled("disable_blur_hooks")) {
                    try (StartupProfiler.Span _s = StartupProfiler.beginGroup("provider_blur_effects")) {
                        BlurEffects.install(this, base);
                    }
                }
                if (!StartupProfiler.isHookGroupDisabled("disable_widget_hooks")) {
                    try (StartupProfiler.Span _s = StartupProfiler.beginGroup("provider_widget_engine")) {
                        widgetEngine.install(loader);
                    }
                }
            } else if (!binding.clockStyle && !StartupProfiler.isHookGroupDisabled("disable_blur_hooks")) {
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
                StartupProfiler.editorInitComplete(adapterLabel);
                try {
                    Class<?> editAct = Class.forName(
                            "com.samsung.android.app.dressroom.presentation.preview.activity.EditMainActivity",
                            false, loader);
                    Method onCreate = editAct.getDeclaredMethod("onCreate", android.os.Bundle.class);
                    record(hook(onCreate)
                            .setId("dressroom-advanced.v055-editor-timing")
                            .intercept(chain -> {
                                Object self = chain.getThisObject();
                                final long entryToken = self instanceof android.app.Activity entryActivity
                                        ? EditorEntry.begin(entryActivity, chain.getArg(0) != null) : -1L;
                                if (self instanceof android.app.Activity preActivity) {
                                    DexMappingCache.retryAttachContextAsync(preActivity);
                                }
                                long createStart = StartupProfiler.elapsedNanos();
                                long createCpuStart = StartupProfiler.threadCpuNanos();
                                Object res;
                                try (StartupProfiler.SlowCreateTrace _trace = StartupProfiler.traceSlowCreate();
                                     EditorResourceWarmup _warm = warmEditorResources(self)) {
                                    res = chain.proceed();
                                }
                                long createElapsed = StartupProfiler.elapsedNanos() - createStart;
                                long createCpuElapsed = createCpuStart < 0L ? -1L : (StartupProfiler.threadCpuNanos() - createCpuStart);
                                StartupProfiler.activityCreateEnd("EditMainActivity", createElapsed, createCpuElapsed);
                                if (self instanceof android.app.Activity activity) {
                                    android.view.Window w = activity.getWindow();
                                    if (w != null && w.getDecorView() != null) {
                                        final android.view.View decor = w.getDecorView();
                                        final android.view.ViewTreeObserver vto = decor.getViewTreeObserver();
                                        if (vto != null && vto.isAlive()) {
                                            final long launchStart = createStart;
                                            final long afterCreate = StartupProfiler.elapsedNanos();
                                            final StartupProfiler.SlowCreateTrace drawTrace = StartupProfiler.traceBeforeDraw();
                                            vto.addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                                                @Override
                                                public boolean onPreDraw() {
                                                    android.view.ViewTreeObserver cur = decor.getViewTreeObserver();
                                                    if (cur != null && cur.isAlive()) cur.removeOnPreDrawListener(this);
                                                    drawTrace.close();
                                                    StartupProfiler.recordTransitionPhase("createToPreDraw",
                                                            StartupProfiler.elapsedNanos() - afterCreate);
                                                    StartupProfiler.firstDraw(
                                                            "EditMainActivity",
                                                            StartupProfiler.elapsedNanos() - launchStart);
                                                    EditorEntry.firstPreDraw(activity, entryToken);
                                                    if (cur != null && cur.isAlive()
                                                            && decor.isHardwareAccelerated()) {
                                                        try {
                                                            cur.registerFrameCommitCallback(() ->
                                                                    StartupProfiler.recordTransitionPhase("createToFrameCommit",
                                                                            StartupProfiler.elapsedNanos() - launchStart));
                                                        } catch (RuntimeException ignored) {}
                                                    }
                                                    return true;
                                                }
                                            });
                                        }
                                    }
                                }
                                return res;
                            }));
                } catch (Throwable ignored) {}'''
    )
    s=s.rstrip()
    if not s.endswith('}'): raise ValueError('Unexpected module ending')
    s=s[:-1]+'''
    private static EditorResourceWarmup warmEditorResources(Object self) {
        try {
            if (!(self instanceof android.app.Activity activity)
                    || activity.getIntent() == null
                    || !"com.samsung.dressroom.intent.action.SHOW_LOCK_EDITOR".equals(activity.getIntent().getAction())) return null;
            boolean enabled = EditorEntryPolicy.allowSpeculativeWarmup(
                    StartupProfiler.isHookGroupDisabled("enable_editor_warmup"),
                    StartupProfiler.isHookGroupDisabled("disable_editor_warmup"));
            if (!enabled) {
                StartupProfiler.coldPolicy();
                return null;
            }
            android.content.Context app = activity.getApplicationContext();
            if (app == null) return null;
            return EditorResourceWarmup.start(
                    pkg -> app.getPackageManager().getResourcesForApplication(pkg),
                    () -> {
                        if (StartupProfiler.isHookGroupDisabled("disable_aod_connect")
                                || app.checkSelfPermission("com.samsung.android.app.aodservice.permission.ACCESS_LOCK_SCREEN_DATA")
                                        != android.content.pm.PackageManager.PERMISSION_GRANTED) return null;
                        return app.getContentResolver().acquireUnstableContentProviderClient(
                                "com.samsung.android.app.aodservice.provider.LockScreenDataContent");
                    },
                    () -> WidgetPreferences.prefetchAsync(app, "", LayoutOrientation.current(app)));
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }
}
'''
    anchor='                            BuiltInWallpaperMotion.install(this, classes);'
    s=replace_once(s,anchor,'                            EditorTransitionBridge.install(this, classes);\n'+anchor)
    return s

def patch_runtime(s):
    old='    private void apply(View view) {\n        boolean providerReady = false;\n        try {'
    s=replace_once(s,old,old+'\n            VideoDepthRuntime.watch(view);')
    old_def=(
        '                                android.util.Log.i(\n'
        '                                        DressroomModule.TAG,\n'
        '                                        "Deferred provider installation starting");\n'
        '                                installProvider(\n'
        '                                        Class.forName(\n'
        '                                                "com.samsung.android.uniform.widget.clock.AbsClockView",\n'
        '                                                false,\n'
        '                                                loader));'
    )
    new_def=(
        '                                android.util.Log.i(\n'
        '                                        DressroomModule.TAG,\n'
        '                                        "Deferred provider installation starting");\n'
        '                                if (!StartupProfiler.isHookGroupDisabled("disable_all_hooks") && !StartupProfiler.isHookGroupDisabled("disable_clock_hooks")) {\n'
        '                                DexSignatures.cachedRun(() -> {\n'
        '                                    try (StartupProfiler.Span _s = StartupProfiler.beginGroup("deferred_provider")) {\n'
        '                                        installProvider(\n'
        '                                                Class.forName(\n'
        '                                                        "com.samsung.android.uniform.widget.clock.AbsClockView",\n'
        '                                                        false,\n'
        '                                                        loader));\n'
        '                                    } catch (Exception | LinkageError inner) {\n'
        '                                        throw new RuntimeException(inner);\n'
        '                                    }\n'
        '                                });\n'
        '                                }'
    )
    if s.count(old_def) == 1:
        s=replace_once(s,old_def,new_def)
    return s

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
        '''    static String serializeBodies(List<Body> bodies) {
        StringBuilder sb = new StringBuilder();
        sb.append(bodies.size());
        for (Body b : bodies) {
            sb.append('\u001e')
              .append(DexMappingCache.encodeToken(b.owner)).append('\u001f')
              .append(DexMappingCache.encodeToken(b.name)).append('\u001f')
              .append(b.parameters.size());
            for (String param : b.parameters) sb.append(',').append(DexMappingCache.encodeToken(param));
            sb.append('\u001f').append(DexMappingCache.encodeToken(b.result))
              .append('\u001f').append(b.access)
              .append('\u001f').append(b.anchors.size());
            for (Map.Entry<String, Integer> e : b.anchors.entrySet())
                sb.append(',').append(DexMappingCache.encodeToken(e.getKey())).append(':').append(e.getValue());
            sb.append('\u001f').append(b.reads.size());
            for (Read r : b.reads)
                sb.append(',').append(r.offset()).append(':')
                  .append(DexMappingCache.encodeToken(r.field().owner)).append(':')
                  .append(DexMappingCache.encodeToken(r.field().name)).append(':')
                  .append(DexMappingCache.encodeToken(r.field().type));
            sb.append('\u001f').append(b.writes.size());
            for (Write w : b.writes)
                sb.append(',').append(w.offset()).append(':')
                  .append(DexMappingCache.encodeToken(w.field().owner)).append(':')
                  .append(DexMappingCache.encodeToken(w.field().name)).append(':')
                  .append(DexMappingCache.encodeToken(w.field().type));
            sb.append('\u001f').append(b.calls.size());
            for (Call c : b.calls) {
                sb.append(',').append(c.offset()).append(':')
                  .append(DexMappingCache.encodeToken(c.owner())).append(':')
                  .append(DexMappingCache.encodeToken(c.name())).append(':')
                  .append(DexMappingCache.encodeToken(c.result())).append(':')
                  .append(c.isStatic() ? '1' : '0').append(':')
                  .append(c.parameters().size());
                for (String cp : c.parameters()) sb.append(';').append(DexMappingCache.encodeToken(cp));
            }
        }
        return sb.toString();
    }

    static List<Body> deserializeBodies(String encoded) {
        if (encoded == null || encoded.isEmpty()) return null;
        try {
            String[] recs = encoded.split("\u001e", -1);
            int count = Integer.parseInt(recs[0]);
            if (count < 0 || recs.length != count + 1) return null;
            List<Body> out = new ArrayList<>(count);
            for (int i = 1; i <= count; i++) {
                String[] f = recs[i].split("\u001f", -1);
                if (f.length != 9) return null;
                String owner = DexMappingCache.decodeToken(f[0]);
                String name = DexMappingCache.decodeToken(f[1]);
                String[] pParts = f[2].split(",", -1);
                int pCount = Integer.parseInt(pParts[0]);
                List<String> params = new ArrayList<>(pCount);
                for (int j = 0; j < pCount; j++) params.add(DexMappingCache.decodeToken(pParts[j + 1]));
                String result = DexMappingCache.decodeToken(f[3]);
                int access = Integer.parseInt(f[4]);
                String[] aParts = f[5].split(",", -1);
                int aCount = Integer.parseInt(aParts[0]);
                Map<String, Integer> anchors = new LinkedHashMap<>();
                for (int j = 0; j < aCount; j++) {
                    String[] kv = aParts[j + 1].split(":", 2);
                    anchors.put(DexMappingCache.decodeToken(kv[0]), Integer.parseInt(kv[1]));
                }
                String[] rParts = f[6].split(",", -1);
                int rCount = Integer.parseInt(rParts[0]);
                List<Read> reads = new ArrayList<>(rCount);
                for (int j = 0; j < rCount; j++) {
                    String[] x = rParts[j + 1].split(":", 4);
                    reads.add(new Read(Integer.parseInt(x[0]), new Member(
                            DexMappingCache.decodeToken(x[1]),
                            DexMappingCache.decodeToken(x[2]),
                            DexMappingCache.decodeToken(x[3]))));
                }
                String[] wParts = f[7].split(",", -1);
                int wCount = Integer.parseInt(wParts[0]);
                List<Write> writes = new ArrayList<>(wCount);
                for (int j = 0; j < wCount; j++) {
                    String[] x = wParts[j + 1].split(":", 4);
                    writes.add(new Write(Integer.parseInt(x[0]), new Member(
                            DexMappingCache.decodeToken(x[1]),
                            DexMappingCache.decodeToken(x[2]),
                            DexMappingCache.decodeToken(x[3]))));
                }
                String[] cParts = f[8].split(",", -1);
                int cCount = Integer.parseInt(cParts[0]);
                List<Call> calls = new ArrayList<>(cCount);
                for (int j = 0; j < cCount; j++) {
                    String[] x = cParts[j + 1].split(":", 6);
                    String[] cpParts = x[5].split(";", -1);
                    int cpCount = Integer.parseInt(cpParts[0]);
                    List<String> cParams = new ArrayList<>(cpCount);
                    for (int k = 0; k < cpCount; k++) cParams.add(DexMappingCache.decodeToken(cpParts[k + 1]));
                    calls.add(new Call(
                            Integer.parseInt(x[0]),
                            DexMappingCache.decodeToken(x[1]),
                            DexMappingCache.decodeToken(x[2]),
                            List.copyOf(cParams),
                            DexMappingCache.decodeToken(x[3]),
                            "1".equals(x[4])));
                }
                out.add(new Body(owner, name, List.copyOf(params), result, access,
                        java.util.Collections.unmodifiableMap(anchors),
                        List.copyOf(reads), List.copyOf(writes), List.copyOf(calls)));
            }
            return List.copyOf(out);
        } catch (RuntimeException corrupt) {
            return null;
        }
    }

    private static List<Body> read(File source, Set<String> anchors, Target target)
            throws IOException {
        String cacheKey = findCacheKey(source, anchors, target);
        List<Body> cachedResult = FIND_CACHE.get(cacheKey);
        if (cachedResult != null) {
            StartupProfiler.recordCacheHit("mem", source.getName());
            return cachedResult;
        }
        String diskVal = DexMappingCache.get(cacheKey);
        if (diskVal != null) {
            List<Body> restored = deserializeBodies(diskVal);
            if (restored != null) {
                if (FIND_CACHE.size() < FIND_CACHE_LIMIT) FIND_CACHE.put(cacheKey, restored);
                StartupProfiler.recordCacheHit("disk", source.getName());
                return restored;
            }
        }
        StartupProfiler.recordCacheMiss("disk", source.getName());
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
            if (DexMappingCache.isNamespaceActive()) DexMappingCache.put(cacheKey, serializeBodies(immutable));
            return immutable;
        }
        visitDex(source, bytes -> {
            result.addAll(inspect(bytes, anchors, target));
            return false;
        });
        List<Body> immutable = List.copyOf(result);
        if (FIND_CACHE.size() < FIND_CACHE_LIMIT) FIND_CACHE.put(cacheKey, immutable);
            if (DexMappingCache.isNamespaceActive()) DexMappingCache.put(cacheKey, serializeBodies(immutable));
        return immutable;'''
    )
    return s

def patch_widget_preferences(s):
    old_hdr = 'final class WidgetPreferences {\n    private WidgetPreferences() {}'
    new_hdr = """final class WidgetPreferences {
    private static final WidgetPreferencesCache<Bundle> CACHE =
            new WidgetPreferencesCache<>(64, 30_000L);
    private static final java.util.concurrent.atomic.AtomicBoolean OBSERVER_REGISTERED =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static final android.os.Handler MAIN_HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static final java.util.concurrent.ThreadPoolExecutor PREF_EXECUTOR =
            new java.util.concurrent.ThreadPoolExecutor(
                    1,
                    1,
                    15L,
                    java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<>(8),
                    r -> {
                        Thread t = new Thread(r, "OneUI-widget-prefs");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    private WidgetPreferences() {}

    static {
        PREF_EXECUTOR.allowCoreThreadTimeOut(true);
    }

    private static void ensureObserver(Context context) {
        if (context == null || !OBSERVER_REGISTERED.compareAndSet(false, true)) return;
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        try {
            app.getContentResolver().registerContentObserver(
                    SettingsProvider.URI,
                    true,
                    new android.database.ContentObserver(MAIN_HANDLER) {
                        @Override
                        public void onChange(boolean selfChange) {
                            CACHE.invalidateAll();
                        }
                    });
        } catch (RuntimeException | LinkageError unavailable) {
            OBSERVER_REGISTERED.set(false);
        }
    }

    private static Bundle buildQuery(Context context, String scene, int orientation) {
        Bundle query = new Bundle();
        query.putString("scene", scene == null ? "" : scene);
        query.putInt(LayoutOrientation.FIELD, orientation);
        LayoutOrientation.stamp(context, query);
        query.putInt("wallpaperId", SettingsBridge.wallpaperId(context, ScreenIdentity.value(query)));
        query.putInt("legacyWallpaperId", SettingsBridge.wallpaperId(context, 0));
        return query;
    }

    private static String cacheKey(Bundle query) {
        return query.getInt("wallpaperId", -1)
                + "|" + query.getInt("legacyWallpaperId", -1)
                + "|" + query.getString("scene", "")
                + "|" + query.getInt(LayoutOrientation.FIELD, 0)
                + "|" + ScreenIdentity.value(query);
    }

    private static Bundle copyBundle(Bundle b) {
        return b == null ? null : new Bundle(b);
    }

    static Bundle defaultsStamped(Context context, int orientation) {
        Bundle result = defaults();
        Bundle query = new Bundle();
        query.putInt(LayoutOrientation.FIELD, orientation);
        LayoutOrientation.stamp(context, query);
        LayoutOrientation.copy(query, result);
        return result;
    }

    static void invalidateCache() {
        CACHE.invalidateAll();
    }

    static void prefetchAsync(Context context, String scene, int orientation) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Context target = app == null ? context : app;
        ensureObserver(target);
        try {
            PREF_EXECUTOR.execute(() -> {
                try {
                    read(target, scene == null ? "" : scene, orientation);
                } catch (RuntimeException | LinkageError ignored) {}
            });
        } catch (java.util.concurrent.RejectedExecutionException unavailable) {
            // Speculative warmup must not displace an editor read or block its caller.
        }
    }

    static Bundle readNonBlocking(
            Context context,
            String scene,
            int orientation,
            java.util.function.Consumer<Bundle> onLoaded) {
        ensureObserver(context);
        Bundle query = buildQuery(context, scene, orientation);
        if (query.getInt("wallpaperId", -1) < 0) return defaultsStamped(context, orientation);
        String key = cacheKey(query);
        Bundle cached = CACHE.get(key);
        if (cached != null && CACHE.isFresh(key)) return copyBundle(cached);
        if (cached == null
                && android.os.Looper.getMainLooper() != android.os.Looper.myLooper()) {
            return read(context, scene, orientation);
        }
        Context app = context.getApplicationContext();
        Context target = app == null ? context : app;
        CACHE.submitFetch(key, PREF_EXECUTOR, () -> {
            long epoch = CACHE.beginRead();
            Bundle fetched = readFromProvider(target, query, key, epoch);
            if (fetched != null && onLoaded != null) {
                MAIN_HANDLER.post(() -> CACHE.deliverIfCurrent(copyBundle(fetched), epoch, onLoaded));
            }
        });
        return copyBundle(cached);
    }

    private static Bundle readFromProvider(Context context, Bundle query, String key, long epoch) {
        Bundle saved;
        try {
            saved = context.getContentResolver().call(SettingsProvider.URI, "readWidgets", null, query);
        } catch (RuntimeException | LinkageError failure) {
            return null;
        }
        Bundle result = saved == null ? defaults() : clean(DepthStorage.unpack(context, saved));
        LayoutOrientation.copy(query, result);
        result.putInt("wallpaperId", query.getInt("wallpaperId", -1));
        return CACHE.putIfCurrent(key, copyBundle(result), epoch) ? result : null;
    }"""
    s = replace_once(s, old_hdr, new_hdr)

    old_read = """    static Bundle read(Context context, String scene, int orientation) {
        Bundle query = new Bundle();
        query.putString("scene", scene);
        query.putInt(LayoutOrientation.FIELD, orientation);
        LayoutOrientation.stamp(context, query);
        query.putInt("wallpaperId", SettingsBridge.wallpaperId(context, ScreenIdentity.value(query)));
        query.putInt("legacyWallpaperId", SettingsBridge.wallpaperId(context, 0));
        if (query.getInt("wallpaperId", -1) < 0) return defaults();
        Bundle saved =
                context.getContentResolver().call(SettingsProvider.URI, "readWidgets", null, query);
        Bundle result = saved == null ? defaults() : clean(DepthStorage.unpack(context, saved));
        LayoutOrientation.copy(query, result);
        result.putInt("wallpaperId", query.getInt("wallpaperId", -1));
        return result;
    }"""
    new_read = """    static Bundle read(Context context, String scene, int orientation) {
        ensureObserver(context);
        Bundle query = buildQuery(context, scene, orientation);
        if (query.getInt("wallpaperId", -1) < 0) return defaults();
        String key = cacheKey(query);
        Bundle cached = CACHE.get(key);
        if (cached != null && CACHE.isFresh(key)) return copyBundle(cached);
        Bundle fetched = readFromProvider(context, query, key, CACHE.beginRead());
        if (fetched != null) return copyBundle(fetched);
        Bundle fallback = CACHE.get(key);
        return fallback != null ? copyBundle(fallback) : defaultsStamped(context, orientation);
    }"""
    s = replace_once(s, old_read, new_read)

    old_commit = """        Bundle result =
                context.getContentResolver()
                        .call(
                                SettingsProvider.URI,
                                "commitWidgets",
                                null,
                                DepthStorage.pack(context, b));
        if (result == null || !result.getBoolean("saved"))
            throw new IllegalStateException("Widget settings were not saved");"""
    new_commit = """        CACHE.invalidateAll();
        Bundle result =
                context.getContentResolver()
                        .call(
                                SettingsProvider.URI,
                                "commitWidgets",
                                null,
                                DepthStorage.pack(context, b));
        CACHE.invalidateAll();
        if (result == null || !result.getBoolean("saved"))
            throw new IllegalStateException("Widget settings were not saved");"""
    s = replace_once(s, old_commit, new_commit)
    return s

def patch_editor_widgets(s):
    old_settings = """            Bundle previous = layoutDrafts.get(key);
            draft =
                    previous == null
                            ? WidgetPreferences.read(context, current, orientation)
                            : new Bundle(previous);
            scene = current;
            if (previous == null && module.depthProfileInvalid(draft)) {
                DepthSafety.clearMask(draft);
                if (draft.getInt("depth") == 1) draft.putInt("depth", 2);
            }"""
    new_settings = """            Bundle previous = layoutDrafts.get(key);
            final String expectedKey = key;
            if (previous != null) {
                draft = new Bundle(previous);
            } else {
                Bundle cached = WidgetPreferences.readNonBlocking(context, current, orientation, loaded -> {
                    if (loaded == null || dirty || dirtyLayouts.contains(expectedKey)) return;
                    if (!current.equals(scene)
                            || draft == null
                            || draft.getInt(LayoutOrientation.FIELD) != orientation
                            || ScreenIdentity.value(draft) != screen) return;
                    draft = new Bundle(loaded);
                    if (module.depthProfileInvalid(draft)) {
                        DepthSafety.clearMask(draft);
                        if (draft.getInt("depth") == 1) draft.putInt("depth", 2);
                    }
                    depthPolicies.clear();
                    adoptDepthPolicy(draft);
                    overlayDepthPolicy(draft);
                    applyPolicy();
                    applyEffects();
                });
                draft = cached != null ? cached : WidgetPreferences.defaultsStamped(context, orientation);
            }
            scene = current;
            if (previous == null && module.depthProfileInvalid(draft)) {
                DepthSafety.clearMask(draft);
                if (draft.getInt("depth") == 1) draft.putInt("depth", 2);
            }"""
    return replace_once(s, old_settings, new_settings)


def patch_mask_alpha_v066(s):
    s=replace_once(s, '        mask.compress(Bitmap.CompressFormat.PNG, 100, bytes);\n        return bytes.toByteArray();\n    }\n}\n', '        mask.compress(Bitmap.CompressFormat.PNG, 100, bytes);\n        return bytes.toByteArray();\n    }\n\n    /** Fast lossless RGBA PNG encode directly from ARGB_8888 pixels (no Bitmap allocation). */\n    static byte[] encodeRgba(int[] argbPixels, int width, int height, FastAlphaPngEncoder encoder)\n            throws java.io.IOException {\n        if (encoder == null) {\n            FastAlphaPngEncoder local = new FastAlphaPngEncoder();\n            try {\n                return local.encodeRgba(argbPixels, width, height);\n            } finally {\n                local.close();\n            }\n        }\n        return encoder.encodeRgba(argbPixels, width, height);\n    }\n\n    /** Fast lossless RGBA PNG encode from a software ARGB_8888 Bitmap, falling back to Skia. */\n    static byte[] encodeFast(Bitmap mask, FastAlphaPngEncoder encoder, int[] scratchPixels) {\n        if (mask != null && encoder != null\n                && mask.getConfig() == Bitmap.Config.ARGB_8888\n                && scratchPixels != null) {\n            int w = mask.getWidth();\n            int h = mask.getHeight();\n            if (w > 0 && h > 0 && (long) w * h <= scratchPixels.length) {\n                try {\n                    mask.getPixels(scratchPixels, 0, w, 0, 0, w, h);\n                    return encoder.encodeRgba(scratchPixels, w, h);\n                } catch (Exception ignored) {\n                }\n            }\n        }\n        return encode(mask);\n    }\n}\n')
    return s

def patch_capture_telemetry_v066(s):
    s=replace_once(s, 'final class ObjectCaptureBackend {\n    private static final String SDK = "com.samsung.android.app.sdk.deepsky.objectcapture.";\n    private static volatile String unavailable;\n\n    interface Detection<T> {\n        T run(Object detector) throws Exception;\n', 'final class ObjectCaptureBackend {\n    private static final String SDK = "com.samsung.android.app.sdk.deepsky.objectcapture.";\n    private static volatile String unavailable;\n    private static volatile long lastInitTimeNs = -1L;\n    private static volatile String lastBackendName = "unknown";\n\n    static long lastInitTimeNs() { return lastInitTimeNs; }\n    static String lastBackendName() { return lastBackendName; }\n\n    interface Detection<T> {\n        T run(Object detector) throws Exception;\n')
    s=replace_once(s, '                owned = true;\n                // Support-report APIs contain model/SoC policy gates. Native init is the\n                // authority here; do not fake successful initialization or touch its state.\n                try {\n                    Reflect.call(detector, "init");\n                } catch (Exception | LinkageError initError) {\n                    if (!recover.test(detector)) throw initError;\n                }\n                initialized = true;\n                try {\n                    T result = scan.run(detector);\n', '                owned = true;\n                // Support-report APIs contain model/SoC policy gates. Native init is the\n                // authority here; do not fake successful initialization or touch its state.\n                long initStartNs = System.nanoTime();\n                try {\n                    Reflect.call(detector, "init");\n                } catch (Exception | LinkageError initError) {\n                    if (!recover.test(detector)) throw initError;\n                }\n                lastInitTimeNs = System.nanoTime() - initStartNs;\n                lastBackendName = detector.getClass().getSimpleName();\n                initialized = true;\n                try {\n                    T result = scan.run(detector);\n')
    return s

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('checkout');p.add_argument('--write',action='store_true');a=p.parse_args();root=Path(a.checkout).resolve()
    def git(*args):return subprocess.check_output(['git','-C',str(root),*args],text=True).strip()
    if git('rev-parse','HEAD')!=EXPECTED:raise SystemExit('Wrong upstream revision; no files modified.')
    base=root/BASE; edits={base/'depth/MaskAlpha.java':patch_mask_alpha_v066,base/'depth/ObjectCaptureBackend.java':patch_capture_telemetry_v066,base/'DressroomModule.java':patch_module,base/'clock/RuntimeClockHooks.java':patch_runtime,base/'depth/DepthEffects.java':patch_depth,base/'clock/NativeClockPanel.java':patch_panel,base/'compat/shared/DexSignatures.java':patch_dex_signatures,base/'widget/WidgetPreferences.java':patch_widget_preferences,base/'widget/EditorWidgets.java':patch_editor_widgets}; new={base/'depth'/f:Path(__file__).with_name(f) for f in NEW}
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
