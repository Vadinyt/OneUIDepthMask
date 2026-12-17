package dev.denver.dressroomadvanced;

import android.content.Context;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Non-blocking editor controller for Dressroom (com.samsung.android.app.dressroom).
 * Eliminates synchronous cross-process ContentResolver.call() IPC from the UI thread,
 * tracks pending vs. committed video sources distinctly, only marks sources submitted
 * after broker acceptance, and cancels uncommitted work safely on editor shutdown.
 */
final class VideoDepthEditorController {
    private static final String TAG = "OneUIDepthMask";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OneUI-editor-ipc");
        t.setDaemon(true);
        return t;
    });

    private static final AtomicLong SOURCE_GEN = new AtomicLong();
    private static volatile int cachedMode = -1;
    private static volatile String activeSourceKey = "";
    private static volatile String activeSourceSha = "";
    private static volatile String submittedSourceSha = "";
    private static volatile String committedSourceSha = "";
    private static volatile String failedSourceSha = "";
    private static volatile String activeSourceFingerprint = "";
    private static volatile String inFlightSourceFingerprint = "";
    private static volatile String failedSourceKey = "";
    private static volatile long lastRetryLogMs = 0L;
    private static final long RETRY_LOG_MIN_INTERVAL_MS = 5_000L;
    private static volatile WeakReference<Context> lastAppContext = new WeakReference<>(null);

    private VideoDepthEditorController() {}

    static int cachedMode() { return cachedMode; }
    static String activeSourceKey() { return activeSourceKey; }
    static String activeSourceSha() { return activeSourceSha; }
    static String submittedSourceSha() { return submittedSourceSha; }

    static void observeSourceKey(String key) {
        observeSourceKey(null, key);
    }

    static String sourceFingerprint(String rawKey) {
        if (rawKey == null || rawKey.isEmpty()) return "";
        if (!rawKey.startsWith("content://") && !rawKey.startsWith("file://")) {
            File f = new File(rawKey);
            if (f.isFile()) {
                return rawKey + "#" + f.length() + "#" + f.lastModified();
            }
        }
        return rawKey;
    }

    private static void logRetrySuppressedRateLimited(String sha, String reason) {
        long now = System.currentTimeMillis();
        if (now - lastRetryLogMs >= RETRY_LOG_MIN_INTERVAL_MS) {
            lastRetryLogMs = now;
            Log.i(TAG, "VIDEO_RETRY_SUPPRESSED sha=" + sha.substring(0, Math.min(8, sha.length())) + " " + reason);
        }
        StartupProfiler.recordSourceDeduplicated(sha, reason);
    }

    static void observeSourceKey(Context context, String key) {
        String safe = key == null ? "" : key;
        String fp = sourceFingerprint(safe);
        // Early session deduplication BEFORE opening any FD, hashing, metadata extraction, or IPC.
        if (!safe.isEmpty() && fp.equals(inFlightSourceFingerprint)) {
            StartupProfiler.recordSourceDeduplicated(safe, "in_flight");
            return;
        }
        if (!safe.isEmpty() && fp.equals(activeSourceFingerprint)) {
            if (!submittedSourceSha.isEmpty()) {
                StartupProfiler.recordSourceDeduplicated(safe, "session_submitted");
                return;
            }
            if (safe.equals(failedSourceKey) && !failedSourceSha.isEmpty()) {
                logRetrySuppressedRateLimited(failedSourceSha, "reason=early_failed_dedup");
                return;
            }
        }
        if (!fp.equals(activeSourceFingerprint)) {
            activeSourceKey = safe;
            activeSourceFingerprint = fp;
            activeSourceSha = "";
            submittedSourceSha = "";
            failedSourceSha = "";
            failedSourceKey = "";
        }
        final long gen = SOURCE_GEN.incrementAndGet();
        if (safe.isEmpty() || context == null) return;
        inFlightSourceFingerprint = fp;
        final Context app = appContext(context);
        lastAppContext = new WeakReference<>(app);
        submitEditorVideoAsync(app, safe, fp, gen, false);
    }

    private static Context appContext(Context context) {
        Context app = context.getApplicationContext();
        return app != null ? app : context;
    }

    private static boolean isAcceptedStatus(String status) {
        return "generating".equals(status) || "partially_ready".equals(status)
                || "ready".equals(status) || "applied".equals(status)
                || "validating".equals(status) || "cache_lookup".equals(status);
    }

    private static void submitEditorVideoAsync(Context app, String rawKey, long gen, boolean manualRetry) {
        submitEditorVideoAsync(app, rawKey, sourceFingerprint(rawKey), gen, manualRetry);
    }

    private static void submitEditorVideoAsync(Context app, String rawKey, String fp, long gen, boolean manualRetry) {
        IO.execute(() -> {
            if (gen != SOURCE_GEN.get()) return;
            try {
                int currentMode = cachedMode;
                if (currentMode < 0) {
                    currentMode = VideoDepthBroker.readMode(app);
                    cachedMode = currentMode;
                }
                if (currentMode != 1 || gen != SOURCE_GEN.get()) return;

                // 1) Hash using an independent descriptor rewound to offset 0 when seekable.
                String sha;
                try (ParcelFileDescriptor hashFd = openVideoFd(app, rawKey)) {
                    if (hashFd == null) return;
                    long statSize = hashFd.getStatSize();
                    if (statSize > VideoDepthBroker.LIMIT) return;
                    rewindIfSeekable(hashFd);
                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                    try (InputStream in = new FileInputStream(hashFd.getFileDescriptor())) {
                        byte[] buf = new byte[65536];
                        long total = 0;
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            if (gen != SOURCE_GEN.get()) return;
                            total += n;
                            if (total > VideoDepthBroker.LIMIT) return;
                            md.update(buf, 0, n);
                        }
                        if (total <= 0) return;
                    }
                    sha = VideoMaskPack.toHex(md.digest());
                }

                if (gen != SOURCE_GEN.get()) return;
                if (!manualRetry && sha.equals(failedSourceSha)) {
                    logRetrySuppressedRateLimited(sha, "reason=editor_failed_cache");
                    return;
                }
                if (!manualRetry && sha.equals(submittedSourceSha)) return;
                activeSourceSha = sha;

                // 2) Extract geometry from its OWN independent descriptor (never reuse with submitEditor!).
                int w = 0, h = 0;
                try (ParcelFileDescriptor metaFd = openVideoFd(app, rawKey)) {
                    if (metaFd == null) {
                        activeSourceSha = "";
                        return;
                    }
                    rewindIfSeekable(metaFd);
                    MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                    try {
                        mmr.setDataSource(metaFd.getFileDescriptor());
                        String ws = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                        String hs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                        if (ws != null && hs != null) {
                            w = Integer.parseInt(ws);
                            h = Integer.parseInt(hs);
                        }
                    } finally {
                        mmr.release();
                    }
                }
                if (gen != SOURCE_GEN.get() || w < 1 || h < 1) {
                    activeSourceSha = "";
                    return;
                }

                // 3) Transport using a FRESH independent descriptor rewound to offset 0.
                try (ParcelFileDescriptor submitFd = openVideoFd(app, rawKey)) {
                    if (submitFd == null) {
                        activeSourceSha = "";
                        return;
                    }
                    rewindIfSeekable(submitFd);
                    Bundle extras = new Bundle();
                    extras.putInt("width", w);
                    extras.putInt("height", h);
                    extras.putBoolean("manualRetry", manualRetry);
                    extras.putParcelable("media", submitFd);
                    Bundle reply = app.getContentResolver().call(VideoDepthBroker.URI, "submitEditor", sha, extras);
                    String status = reply == null ? "no_reply" : reply.getString("status", "unknown");
                    if (isAcceptedStatus(status)) {
                        failedSourceSha = "";
                        submittedSourceSha = sha;
                        EditorVideoDepthBridge.onSourceAccepted(app, sha);
                    } else if ("failed".equals(status) || "invalid_geometry".equals(status)
                            || "unsupported_geometry".equals(status) || "failed_retry_in_editor".equals(status)) {
                        failedSourceSha = sha;
                        failedSourceKey = rawKey;
                        submittedSourceSha = "";
                        logRetrySuppressedRateLimited(sha, "status=" + status);
                    } else {
                        activeSourceSha = "";
                        submittedSourceSha = "";
                    }
                    Log.i(TAG, "VIDEO_EDITOR_SUBMITTED sha=" + sha.substring(0, 8) + " " + w + "x" + h + " status=" + status);
                }
            } catch (Exception | LinkageError error) {
                activeSourceSha = "";
                submittedSourceSha = "";
                Log.i(TAG, "VIDEO_EDITOR_SUBMIT_SKIPPED " + error.getClass().getSimpleName());
            } finally {
                if (fp != null && fp.equals(inFlightSourceFingerprint)) {
                    inFlightSourceFingerprint = "";
                }
            }
        });
    }

    private static void rewindIfSeekable(ParcelFileDescriptor pfd) {
        try {
            android.system.Os.lseek(pfd.getFileDescriptor(), 0L, android.system.OsConstants.SEEK_SET);
        } catch (android.system.ErrnoException | RuntimeException ignored) {
            // Non-seekable stream (pipe/socket): caller reads from start directly.
        }
    }

    private static ParcelFileDescriptor openVideoFd(Context app, String rawKey) {
        try {
            if (rawKey.startsWith("content://") || rawKey.startsWith("file://")) {
                return app.getContentResolver().openFileDescriptor(Uri.parse(rawKey), "r");
            }
            File file = new File(rawKey);
            if (file.isFile() && file.canRead()) {
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
            }
        } catch (Exception ignored) {}
        return null;
    }

    static void readModeAsync(Context context, IntConsumer callback) {
        final Context app = appContext(context);
        lastAppContext = new WeakReference<>(app);
        IO.execute(() -> {
            int result = cachedMode;
            try {
                result = VideoDepthBroker.readMode(app);
                cachedMode = result;
            } catch (Exception | LinkageError ignored) {
                if (result < 0) result = -1;
            }
            final int mode = result;
            MAIN.post(() -> callback.accept(mode));
        });
    }

    static void setModeAsync(Context context, int mode, Consumer<Boolean> callback, Consumer<Throwable> onError) {
        final Context app = appContext(context);
        lastAppContext = new WeakReference<>(app);
        IO.execute(() -> {
            try {
                VideoDepthBroker.setMode(app, mode);
                cachedMode = mode;
                if (mode == 1 && !activeSourceKey.isEmpty()) {
                    activeSourceSha = "";
                    submittedSourceSha = "";
                    submitEditorVideoAsync(app, activeSourceKey, SOURCE_GEN.incrementAndGet(), false);
                } else if (mode != 1) {
                    EditorVideoDepthBridge.clearPreview();
                }
                MAIN.post(() -> { if (callback != null) callback.accept(true); });
            } catch (Throwable error) {
                MAIN.post(() -> {
                    if (onError != null) onError.accept(error);
                    else if (callback != null) callback.accept(false);
                });
            }
        });
    }

    static void retryAsync(Context context, String sha, Runnable onDone, Consumer<Throwable> onError) {
        final Context app = appContext(context);
        lastAppContext = new WeakReference<>(app);
        IO.execute(() -> {
            try {
                String targetSha = sha != null && sha.matches("[0-9a-f]{64}") ? sha : activeSourceSha;
                app.getContentResolver().call(VideoDepthBroker.URI, "retry",
                        targetSha.matches("[0-9a-f]{64}") ? targetSha : null, null);
                failedSourceSha = "";
                if (!activeSourceKey.isEmpty()) {
                    activeSourceSha = "";
                    submittedSourceSha = "";
                    submitEditorVideoAsync(app, activeSourceKey, SOURCE_GEN.incrementAndGet(), true);
                }
                MAIN.post(() -> { if (onDone != null) onDone.run(); });
            } catch (Throwable error) {
                MAIN.post(() -> { if (onError != null) onError.accept(error); });
            }
        });
    }

    static void cancelAsync(Context context, String sha) {
        cancelAsync(context, sha, false);
    }

    static void cancelAsync(Context context, String sha, boolean onlyIfUncommitted) {
        final Context app = appContext(context);
        IO.execute(() -> {
            try {
                String targetSha = sha != null && sha.matches("[0-9a-f]{64}") ? sha : null;
                Bundle extras = new Bundle();
                extras.putBoolean("onlyIfUncommitted", onlyIfUncommitted);
                app.getContentResolver().call(VideoDepthBroker.URI, "cancel", targetSha, extras);
            } catch (RuntimeException | LinkageError ignored) {}
        });
    }

    static void promoteAsync(Context context, String sha) {
        final Context app = appContext(context);
        lastAppContext = new WeakReference<>(app);
        final String targetSha = sha != null && sha.matches("[0-9a-f]{64}") ? sha : activeSourceSha;
        if (targetSha.matches("[0-9a-f]{64}")) {
            committedSourceSha = targetSha;
        }
        IO.execute(() -> {
            try {
                Bundle reply = app.getContentResolver().call(VideoDepthBroker.URI, "promote",
                        targetSha.matches("[0-9a-f]{64}") ? targetSha : null, null);
                boolean ok = reply != null && reply.getBoolean("ok");
                String status = reply == null ? "no_reply" : reply.getString("status", "unknown");
                if (!ok && targetSha.equals(committedSourceSha)) {
                    committedSourceSha = "";
                }
                Log.i(TAG, "VIDEO_EDITOR_PROMOTE ok=" + ok + " status=" + status);
            } catch (RuntimeException | LinkageError ignored) {}
        });
    }

    static void fetchPreviewBytesAsync(Context context, String sha, Consumer<byte[]> callback) {
        final Context app = appContext(context);
        IO.execute(() -> {
            byte[] data = null;
            try {
                Bundle reply = app.getContentResolver().call(VideoDepthBroker.URI, "previewFrame", sha, null);
                if (reply != null && "ready".equals(reply.getString("status"))) {
                    ParcelFileDescriptor fd = reply.getParcelable("preview", ParcelFileDescriptor.class);
                    if (fd != null) {
                        try (ParcelFileDescriptor.AutoCloseInputStream in =
                                     new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
                            data = in.readNBytes(VideoMaskPack.MAX_PNG);
                        }
                    }
                }
            } catch (Exception | LinkageError ignored) {}
            final byte[] result = data;
            MAIN.post(() -> callback.accept(result));
        });
    }

    /** Called when Dressroom closes; releases preview session and cancels only uncommitted work. */
    static void shutdown() {
        shutdown(lastAppContext.get());
    }

    static void shutdown(Context context) {
        final String pendingSha = submittedSourceSha.isEmpty() ? activeSourceSha : submittedSourceSha;
        final String committedSha = committedSourceSha;
        SOURCE_GEN.incrementAndGet();
        activeSourceKey = "";
        activeSourceFingerprint = "";
        inFlightSourceFingerprint = "";
        failedSourceKey = "";
        activeSourceSha = "";
        submittedSourceSha = "";
        committedSourceSha = "";
        failedSourceSha = "";
        EditorVideoDepthBridge.releaseSession();
        if (context != null && pendingSha.matches("[0-9a-f]{64}") && !pendingSha.equals(committedSha)) {
            cancelAsync(context, pendingSha, true);
        }
    }
}
