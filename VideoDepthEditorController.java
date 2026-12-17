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
 * tracks pending vs. committed video sources distinctly, and cancels uncommitted work
 * safely on editor shutdown without aborting confirmed wallpaper generations.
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
    private static volatile String committedSourceSha = "";
    private static volatile WeakReference<Context> lastAppContext = new WeakReference<>(null);

    private VideoDepthEditorController() {}

    static int cachedMode() { return cachedMode; }
    static String activeSourceKey() { return activeSourceKey; }
    static String activeSourceSha() { return activeSourceSha; }

    static void observeSourceKey(String key) {
        observeSourceKey(null, key);
    }

    static void observeSourceKey(Context context, String key) {
        String safe = key == null ? "" : key;
        if (safe.equals(activeSourceKey)) return;
        activeSourceKey = safe;
        activeSourceSha = "";
        final long gen = SOURCE_GEN.incrementAndGet();
        if (safe.isEmpty() || context == null) return;
        final Context app = appContext(context);
        lastAppContext = new WeakReference<>(app);
        submitEditorVideoAsync(app, safe, gen);
    }

    private static Context appContext(Context context) {
        Context app = context.getApplicationContext();
        return app != null ? app : context;
    }

    private static void submitEditorVideoAsync(Context app, String rawKey, long gen) {
        IO.execute(() -> {
            if (gen != SOURCE_GEN.get()) return;
            try {
                int currentMode = cachedMode;
                if (currentMode < 0) {
                    currentMode = VideoDepthBroker.readMode(app);
                    cachedMode = currentMode;
                }
                if (currentMode != 1 || gen != SOURCE_GEN.get()) return;

                String sha;
                try (ParcelFileDescriptor fd = openVideoFd(app, rawKey)) {
                    if (fd == null) return;
                    long statSize = fd.getStatSize();
                    if (statSize > VideoDepthBroker.LIMIT) return;

                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                    try (InputStream in = new FileInputStream(fd.getFileDescriptor())) {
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
                // Avoid duplicate submissions for the exact same uncommitted SHA.
                if (sha.equals(activeSourceSha)) return;
                activeSourceSha = sha;

                int w = 0, h = 0;
                try (ParcelFileDescriptor submitFd = openVideoFd(app, rawKey)) {
                    if (submitFd == null) return;
                    MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                    try {
                        mmr.setDataSource(submitFd.getFileDescriptor());
                        String ws = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                        String hs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                        if (ws != null && hs != null) {
                            w = Integer.parseInt(ws);
                            h = Integer.parseInt(hs);
                        }
                    } finally {
                        mmr.release();
                    }
                    if (gen != SOURCE_GEN.get() || w < 1 || h < 1) return;

                    Bundle extras = new Bundle();
                    extras.putInt("width", w);
                    extras.putInt("height", h);
                    extras.putParcelable("media", submitFd);
                    Bundle reply = app.getContentResolver().call(VideoDepthBroker.URI, "submitEditor", sha, extras);
                    String status = reply == null ? "no_reply" : reply.getString("status", "unknown");
                    Log.i(TAG, "VIDEO_EDITOR_SUBMITTED sha=" + sha.substring(0, 8) + " " + w + "x" + h + " status=" + status);
                }
            } catch (Exception | LinkageError error) {
                Log.i(TAG, "VIDEO_EDITOR_SUBMIT_SKIPPED " + error.getClass().getSimpleName());
            }
        });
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
                    submitEditorVideoAsync(app, activeSourceKey, SOURCE_GEN.incrementAndGet());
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
                if (!activeSourceKey.isEmpty()) {
                    activeSourceSha = "";
                    submitEditorVideoAsync(app, activeSourceKey, SOURCE_GEN.incrementAndGet());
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
            // Mark committed synchronously so an immediate shutdown() will not cancel this job.
            committedSourceSha = targetSha;
        }
        IO.execute(() -> {
            try {
                Bundle reply = app.getContentResolver().call(VideoDepthBroker.URI, "promote",
                        targetSha.matches("[0-9a-f]{64}") ? targetSha : null, null);
                String status = reply == null ? "no_reply" : reply.getString("status", "unknown");
                Log.i(TAG, "VIDEO_EDITOR_PROMOTE status=" + status);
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

    /** Called when Dressroom closes; cancels only uncommitted pending generation. */
    static void shutdown() {
        shutdown(lastAppContext.get());
    }

    static void shutdown(Context context) {
        final String pendingSha = activeSourceSha;
        final String committedSha = committedSourceSha;
        SOURCE_GEN.incrementAndGet();
        activeSourceKey = "";
        activeSourceSha = "";
        committedSourceSha = "";
        if (context != null && pendingSha.matches("[0-9a-f]{64}") && !pendingSha.equals(committedSha)) {
            cancelAsync(context, pendingSha, true);
        }
    }
}
