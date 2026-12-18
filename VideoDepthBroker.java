package dev.denver.dressroomadvanced;

import android.content.*;
import android.content.pm.ApplicationInfo;
import android.database.Cursor;
import android.graphics.*;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.util.Log;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.*;

/** Runs in :video_depth, never in the SystemUI process.
 * Supports SystemUI (committed wallpaper) and Dressroom editor (uncommitted pending selection)
 * with separated segmentation/commit/activation state, non-clobbering cache hits,
 * bounded progressive temporal mask transport (previewIndex / previewMask),
 * motion-adaptive nextIntervalUs sampling, and schema-1/schema-2 compatibility. */
public final class VideoDepthBroker extends ContentProvider {
    static final Uri URI = Uri.parse("content://dev.denver.dressroomadvanced.video_depth");
    static final String TAG = "OneUIDepthMask";
    static final int LIMIT = 64 * 1024 * 1024, MAX_PACK = 48 * 1024 * 1024;
    private static final String EDITOR = "com.samsung.android.app.dressroom";
    private static final String SYSTEMUI = "com.android.systemui";
    private static final int MAX_CACHED_PACKS = 4;
    private static final long MAX_CACHE_BYTES = 96L * 1024 * 1024;
    private static final int MAX_PREVIEW_MASKS = 121;
    private static final long MAX_PREVIEW_BYTES = 16L * 1024 * 1024;

    private final ExecutorService work = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OneUI-depth-broker");
        t.setDaemon(true);
        return t;
    });
    private final VideoGenerationState stateMachine = new VideoGenerationState();
    private final VideoFrameMemo frameMemo = new VideoFrameMemo(8 * 1024 * 1024);
    private final AtomicLong activeJobToken = new AtomicLong();
    private final Map<Long, VideoGenerationCheckpoint.StopReason> cancelReasons = new HashMap<>();

    private Context storage;
    private File directory;
    private String running;
    private Future<?> activeFuture;

    // Progressive temporal preview snapshot guarded by synchronized(this).
    private String previewSha = "";
    private long previewJobId;
    private int previewMaskW, previewMaskH;
    private boolean previewComplete;
    private final ArrayList<Long> previewPts = new ArrayList<>();
    private final ArrayList<Integer> previewIndices = new ArrayList<>();
    private long previewBytesUsed;

    @Override public boolean onCreate() {
        storage = getContext().createDeviceProtectedStorageContext();
        directory = new File(storage.getFilesDir(), "video-depth-cache");
        recoverStateOnStart();
        return true;
    }

    private boolean interruptedAttempt(File marker, String sha) {
        return VideoFrameMemo.canRecover(readAttemptReason(marker), new File(directory, sha + ".v059.ckpt").isFile());
    }

    private void recoverStateOnStart() {
        try {
            ensureDirectory();
            String latest = prefs().getString("latest", "");
            if (isValidSha(latest)) {
                File zip = new File(directory, latest + ".zip");
                File attempt = new File(directory, latest + ".attempt");
                boolean validPack = verifyOrDeleteCorrupt(zip, latest);
                stateMachine.recoverFromRestart(latest, validPack, attempt.isFile() && !interruptedAttempt(attempt, latest));
                Log.i(TAG, "VIDEO_BROKER_RECOVERED state=" + stateMachine.snapshot().state().wireName());
            }
        } catch (RuntimeException ignored) {}
    }

    private File previewDir(String sha) {
        return new File(new File(directory, "preview"), sha);
    }

    private void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) for (File c : children) deleteRecursive(c);
        }
        f.delete();
    }

    private synchronized void resetPreviewLocked(String sha, long jobId, int mw, int mh) {
        if (!previewSha.isEmpty() && !previewSha.equals(sha)) {
            deleteRecursive(previewDir(previewSha));
        }
        previewSha = sha;
        previewJobId = jobId;
        previewMaskW = mw;
        previewMaskH = mh;
        previewComplete = false;
        previewPts.clear();
        previewIndices.clear();
        previewBytesUsed = 0L;
    }

    private String[] callingPackages() {
        return getContext().getPackageManager().getPackagesForUid(Binder.getCallingUid());
    }

    private void caller(String pkg) {
        String[] names = callingPackages();
        if (names == null || !Arrays.asList(names).contains(pkg))
            throw new SecurityException("Unsupported caller");
    }

    private boolean isCaller(String pkg) {
        String[] names = callingPackages();
        return names != null && Arrays.asList(names).contains(pkg);
    }

    private void requireEditorOrSystemUi() {
        if (!isCaller(EDITOR) && !isCaller(SYSTEMUI))
            throw new SecurityException("Unsupported caller");
    }

    private SharedPreferences prefs() { return storage.getSharedPreferences("video_depth", 0); }
    private int mode() { return prefs().getInt("mode", 0); } // 0 legacy, 1 auto, 2 disabled

    static int readMode(Context c) {
        Bundle b = c.getContentResolver().call(URI, "mode", null, null);
        if (b == null) throw new IllegalStateException("Video depth service unavailable");
        return b.getInt("mode", 0);
    }

    static void setMode(Context c, int mode) {
        Bundle b = new Bundle();
        b.putInt("mode", mode);
        Bundle result = c.getContentResolver().call(URI, "setMode", null, b);
        if (result == null || !result.getBoolean("ok"))
            throw new IllegalStateException("Cannot save video depth preference");
    }

    private static Bundle state(String status) {
        Bundle b = new Bundle();
        b.putString("status", status);
        return b;
    }

    private void writeAttemptReason(File attempt, String reason) {
        try (FileOutputStream out = new FileOutputStream(attempt)) {
            String safe = (reason == null || reason.isEmpty()) ? "failed" : reason;
            out.write(safe.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException ignored) {}
    }

    private String readAttemptReason(File attempt) {
        if (!attempt.isFile()) return "";
        try (FileInputStream in = new FileInputStream(attempt)) {
            byte[] buf = in.readNBytes(128);
            String r = new String(buf, java.nio.charset.StandardCharsets.UTF_8).trim();
            return r.isEmpty() ? "failed" : r;
        } catch (IOException ignored) {
            return "failed";
        }
    }

    private void ensureDirectory() {
        if (!directory.isDirectory()) directory.mkdirs();
    }

    private boolean isValidSha(String s) {
        return s != null && s.matches("[0-9a-f]{64}");
    }

    private boolean transitionChecked(long jobId, VideoGenerationState.State target, String detail) {
        boolean ok = stateMachine.transition(jobId, target, detail);
        if (!ok) {
            Log.w(TAG, "VIDEO_STATE_REJECTED job=" + jobId + " target=" + target.wireName()
                    + " current=" + stateMachine.snapshot().state().wireName() + " detail=" + detail);
        }
        return ok;
    }

    private boolean verifyOrDeleteCorrupt(File target, String expectedSha) {
        if (!target.isFile()) return false;
        try (VideoMaskPack check = new VideoMaskPack(target)) {
            if (expectedSha == null || expectedSha.equals(check.sha256)) return true;
        } catch (IOException | RuntimeException corrupt) {
            Log.w(TAG, "VIDEO_AUTO_CACHE_CORRUPT_REMOVED " + target.getName());
        }
        target.delete();
        return false;
    }

    private synchronized VideoGenerationCheckpoint.StopReason stopReasonForToken(long token) {
        VideoGenerationCheckpoint.StopReason explicit = cancelReasons.get(token);
        if (explicit != null) return explicit;
        if (mode() != 1) return VideoGenerationCheckpoint.StopReason.EXPLICIT_CANCEL;
        if (Thread.currentThread().isInterrupted()) return VideoGenerationCheckpoint.StopReason.PROCESS_DEATH;
        return VideoGenerationCheckpoint.StopReason.EXPLICIT_CANCEL;
    }

    private void cancelRunningLocked(String reason) {
        long currentJob = stateMachine.activeJobId();
        long prevToken = activeJobToken.get();
        VideoGenerationCheckpoint.StopReason stopReason = VideoGenerationCheckpoint.stopReasonFromCancelReason(reason);
        cancelReasons.put(prevToken, stopReason);
        if (cancelReasons.size() > 16) {
            Iterator<Long> it = cancelReasons.keySet().iterator();
            if (it.hasNext()) { it.next(); it.remove(); }
        }
        if (!stopReason.shouldPreserveCheckpoint() && isValidSha(running)) {
            File ckptFile = new File(directory, running + ".v059.ckpt");
            File ckptMaskDir = new File(directory, running + ".v059.ckpt.masks");
            VideoGenerationCheckpoint.handleStop(ckptFile, stopReason);
            clearDir(ckptMaskDir);
        }
        activeJobToken.incrementAndGet();
        if (activeFuture != null) {
            activeFuture.cancel(true);
            activeFuture = null;
        }
        running = null;
        if (!stateMachine.cancel(currentJob, reason)) {
            Log.w(TAG, "VIDEO_CANCEL_SKIPPED job=" + currentJob + " reason=" + reason);
        }
    }

    @Override public synchronized Bundle call(String method, String arg, Bundle extras) {
        if ("progress".equals(method)) {
            requireEditorOrSystemUi();
            ensureDirectory();
            VideoGenerationState.Snapshot snap = stateMachine.snapshot();
            String requestedSha = isValidSha(arg) ? arg
                    : (!snap.sourceKey().isEmpty() ? snap.sourceKey() : prefs().getString("latest", ""));
            int currentMode = mode();
            String status = currentMode == 2 ? "disabled" : currentMode == 0 ? "manual" : snap.state().wireName();
            boolean matchingJob = requestedSha.equals(snap.sourceKey());
            boolean hasPreview = matchingJob && snap.previewReady()
                    && isValidSha(requestedSha)
                    && new File(directory, requestedSha + ".preview.png").isFile();
            if (currentMode == 1 && isValidSha(requestedSha) && !matchingJob) {
                File zip = new File(directory, requestedSha + ".zip");
                File attempt = new File(directory, requestedSha + ".attempt");
                if (zip.isFile()) {
                    status = "ready";
                    hasPreview = new File(directory, requestedSha + ".preview.png").isFile();
                } else if (attempt.isFile() && !interruptedAttempt(attempt, requestedSha)) {
                    status = "failed";
                } else if (running == null) {
                    status = "idle";
                }
            }
            Bundle b = state(status);
            b.putString("sourceKey", requestedSha == null ? "" : requestedSha);
            b.putInt("completed", matchingJob ? snap.completed() : 0);
            b.putInt("total", matchingJob ? snap.total() : 0);
            b.putInt("detections", matchingJob ? snap.detections() : 0);
            b.putInt("reused", matchingJob ? snap.reused() : 0);
            b.putBoolean("previewReady", hasPreview);
            b.putBoolean("committed", matchingJob && snap.committed());
            String failReason = "";
            if ("failed".equals(status) || "invalid_geometry".equals(status)) {
                if (isValidSha(requestedSha)) {
                    failReason = readAttemptReason(new File(directory, requestedSha + ".attempt"));
                }
                if (failReason.isEmpty() && matchingJob) failReason = snap.message();
            }
            b.putString("reason", failReason);
            b.putLong("jobId", snap.jobId());
            return b;
        }

        if ("previewIndex".equals(method)) {
            requireEditorOrSystemUi();
            ensureDirectory();
            String sha = isValidSha(arg) ? arg : previewSha;
            if (!isValidSha(sha)) return state("missing");
            if (sha.equals(previewSha) && !previewPts.isEmpty()) {
                long[] ts = new long[previewPts.size()];
                int[] idxs = new int[previewIndices.size()];
                for (int i = 0; i < ts.length; i++) {
                    ts[i] = previewPts.get(i);
                    idxs[i] = previewIndices.get(i);
                }
                Bundle b = state(previewComplete ? "ready" : "partially_ready");
                b.putString("sourceKey", sha);
                b.putLong("jobId", previewJobId);
                b.putInt("maskWidth", previewMaskW);
                b.putInt("maskHeight", previewMaskH);
                b.putBoolean("complete", previewComplete);
                b.putLongArray("timestamps", ts);
                b.putIntArray("indices", idxs);
                return b;
            }
            File zip = new File(directory, sha + ".zip");
            if (zip.isFile() && verifyOrDeleteCorrupt(zip, sha)) {
                try (VideoMaskPack pack = new VideoMaskPack(zip)) {
                    Bundle b = state("ready");
                    b.putString("sourceKey", sha);
                    b.putLong("jobId", stateMachine.activeJobId());
                    b.putInt("maskWidth", pack.maskWidth);
                    b.putInt("maskHeight", pack.maskHeight);
                    b.putBoolean("complete", true);
                    b.putLongArray("timestamps", pack.timeline.timestamps());
                    b.putIntArray("indices", pack.indices());
                    return b;
                } catch (IOException | RuntimeException ignored) {}
            }
            return state(sha.equals(running) ? "generating" : "missing");
        }

        if ("previewMask".equals(method)) {
            requireEditorOrSystemUi();
            ensureDirectory();
            if (!isValidSha(arg)) return state("missing");
            int idx = extras == null ? -1 : extras.getInt("index", -1);
            long reqJob = extras == null ? 0L : extras.getLong("jobId", 0L);
            if (idx < 0) return state("missing");
            if (reqJob != 0L && arg.equals(previewSha) && reqJob != previewJobId) {
                return state("stale");
            }
            File liveMask = new File(previewDir(arg), idx + ".png");
            if (liveMask.isFile() && liveMask.length() <= VideoMaskPack.MAX_PNG) {
                try {
                    Bundle b = state("ready");
                    b.putParcelable("mask", ParcelFileDescriptor.open(liveMask, ParcelFileDescriptor.MODE_READ_ONLY));
                    return b;
                } catch (IOException ignored) {}
            }
            File zip = new File(directory, arg + ".zip");
            if (zip.isFile()) {
                try (VideoMaskPack pack = new VideoMaskPack(zip)) {
                    byte[] png = pack.png(idx);
                    File pdir = previewDir(arg);
                    pdir.mkdirs();
                    File tmp = new File(pdir, idx + ".tmp");
                    File dst = new File(pdir, idx + ".png");
                    try (FileOutputStream fos = new FileOutputStream(tmp)) { fos.write(png); }
                    if (tmp.renameTo(dst) || dst.isFile()) {
                        Bundle b = state("ready");
                        b.putParcelable("mask", ParcelFileDescriptor.open(dst, ParcelFileDescriptor.MODE_READ_ONLY));
                        return b;
                    }
                } catch (IOException | RuntimeException ignored) {}
            }
            return state("missing");
        }

        if ("mode".equals(method)) {
            requireEditorOrSystemUi();
            Bundle b = new Bundle();
            b.putInt("mode", mode());
            return b;
        }

        if ("setMode".equals(method) || "retry".equals(method)) {
            caller(EDITOR);
            ensureDirectory();
            if ("setMode".equals(method)) {
                int value = extras == null ? -1 : extras.getInt("mode", -1);
                if (value < 1 || value > 2) throw new IllegalArgumentException("Invalid mode");
                if (!prefs().edit().putInt("mode", value).commit()) return Bundle.EMPTY;
                if (value == 2 && running != null) cancelRunningLocked("disabled");
            } else {
                if (running != null) cancelRunningLocked("retry");
                if (isValidSha(arg)) {
                    new File(directory, arg + ".attempt").delete();
                    VideoGenerationCheckpoint.clear(new File(directory, arg + ".v059.ckpt"));
                    clearDir(new File(directory, arg + ".v059.ckpt.masks"));
                } else {
                    File[] markers = directory.listFiles((d, n) -> n.endsWith(".attempt"));
                    if (markers != null) for (File marker : markers) marker.delete();
                }
                stateMachine.selectSource("");
            }
            getContext().getContentResolver().notifyChange(URI, null);
            Bundle b = new Bundle();
            b.putBoolean("ok", true);
            return b;
        }

        if ("cancel".equals(method)) {
            requireEditorOrSystemUi();
            boolean onlyIfUncommitted = extras != null && extras.getBoolean("onlyIfUncommitted", false);
            VideoGenerationState.Snapshot snap = stateMachine.snapshot();
            boolean matchesTarget = arg == null || arg.equals(running) || arg.equals(snap.sourceKey());
            boolean cancelled = false;
            if (matchesTarget) {
                if (onlyIfUncommitted) {
                    if (stateMachine.shouldCancelOnEditorExit(snap.jobId())) {
                        cancelRunningLocked("editor_exit_uncommitted");
                        cancelled = true;
                        getContext().getContentResolver().notifyChange(URI, null);
                    }
                } else if (running != null || snap.isActive()) {
                    cancelRunningLocked("cancelled");
                    cancelled = true;
                    getContext().getContentResolver().notifyChange(URI, null);
                }
            }
            Bundle b = new Bundle();
            b.putBoolean("ok", true);
            b.putBoolean("cancelled", cancelled);
            return b;
        }

        if ("promote".equals(method)) {
            caller(EDITOR);
            ensureDirectory();
            String sha = isValidSha(arg) ? arg : prefs().getString("pending", "");
            if (!isValidSha(sha)) return state("invalid_source");
            prefs().edit().putString("latest", sha).putString("pending", "").apply();
            VideoGenerationState.Snapshot snap = stateMachine.snapshot();
            boolean activeMatch = stateMachine.matches(snap.jobId(), sha);
            boolean committedOk = activeMatch && stateMachine.markCommitted(snap.jobId());
            File target = new File(directory, sha + ".zip");
            File attempt = new File(directory, sha + ".attempt");
            boolean isFailed = !target.isFile() && !sha.equals(running)
                    && ((attempt.isFile() && !interruptedAttempt(attempt, sha)) || (activeMatch && (snap.state() == VideoGenerationState.State.FAILED
                    || snap.state() == VideoGenerationState.State.INVALID_GEOMETRY)));
            String resultStatus;
            String failReason = "";
            boolean okFlag = true;
            if (target.isFile()) {
                resultStatus = "applied";
                Log.i(TAG, "VIDEO_RUNTIME_ACTIVATED sha=" + sha.substring(0, 8));
            } else if (isFailed) {
                resultStatus = "failed";
                okFlag = false;
                failReason = readAttemptReason(attempt);
                Log.w(TAG, "VIDEO_JOB_FAILED sha=" + sha.substring(0, 8) + " reason=" + failReason + " promoted_failed=true");
            } else if (sha.equals(running)) {
                resultStatus = committedOk ? "generating" : "pending";
                Log.i(TAG, "VIDEO_JOB_COMMITTED sha=" + sha.substring(0, 8) + " pending_finish=true");
            } else {
                resultStatus = "pending";
                Log.i(TAG, "VIDEO_JOB_COMMITTED sha=" + sha.substring(0, 8));
            }
            getContext().getContentResolver().notifyChange(URI, null);
            Bundle b = state(resultStatus);
            b.putString("sourceKey", sha);
            b.putString("reason", failReason);
            b.putBoolean("committed", committedOk || target.isFile() || isFailed);
            b.putBoolean("ok", okFlag);
            return b;
        }

        if ("previewFrame".equals(method)) {
            requireEditorOrSystemUi();
            ensureDirectory();
            VideoGenerationState.Snapshot snap = stateMachine.snapshot();
            String sha = isValidSha(arg) ? arg : snap.sourceKey();
            if (!isValidSha(sha)) return state("missing");
            File preview = new File(directory, sha + ".preview.png");
            if (!preview.isFile() || preview.length() > VideoMaskPack.MAX_PNG) return state("missing");
            try {
                Bundle b = state("ready");
                b.putParcelable("preview", ParcelFileDescriptor.open(preview, ParcelFileDescriptor.MODE_READ_ONLY));
                b.putString("sourceKey", sha);
                return b;
            } catch (IOException e) {
                return state("preview_unreadable");
            }
        }

        if ("submitEditor".equals(method)) {
            caller(EDITOR);
            return handleLookupOrSubmit(arg, extras, true, true);
        }

        caller(SYSTEMUI);
        if (!"lookup".equals(method) && !"submit".equals(method))
            throw new IllegalArgumentException("Unknown method");
        return handleLookupOrSubmit(arg, extras, "submit".equals(method), false);
    }

    private Bundle handleLookupOrSubmit(String arg, Bundle extras, boolean allowSubmit, boolean fromEditor) {
        if (mode() != 1) return state("disabled");
        if (!isValidSha(arg)) throw new IllegalArgumentException("Invalid source identity");
        int w = extras == null ? 0 : extras.getInt("width");
        int h = extras == null ? 0 : extras.getInt("height");
        if (w < 1 || h < 1 || w > 4096 || h > 4096 || (long) w * h > 4_194_304L)
            return state("unsupported_geometry");
        if (!directory.isDirectory() && !directory.mkdirs()) return state("storage_unavailable");

        File target = new File(directory, arg + ".zip");
        File attempt = new File(directory, arg + ".attempt");
        String prefKey = fromEditor ? "pending" : "latest";
        if (!arg.equals(prefs().getString(prefKey, "")))
            prefs().edit().putString(prefKey, arg).apply();

        if (target.isFile()) {
            if (verifyOrDeleteCorrupt(target, arg)) {
                try {
                    // A6 fix: NEVER clobber an unrelated active generation on a cache hit!
                    VideoGenerationState.Snapshot cur = stateMachine.snapshot();
                    long replyJobId = cur.jobId();
                    if (running == null && !cur.isActive()) {
                        VideoGenerationState.Snapshot hit = stateMachine.selectSource(arg);
                        transitionChecked(hit.jobId(), VideoGenerationState.State.VALIDATING, "cache_hit_check");
                        transitionChecked(hit.jobId(), VideoGenerationState.State.CACHE_LOOKUP, "cache_hit");
                        transitionChecked(hit.jobId(), VideoGenerationState.State.READY, "cache_ready");
                        if (!fromEditor) {
                            stateMachine.markCommitted(hit.jobId());
                            Log.i(TAG, "VIDEO_RUNTIME_ACTIVATED sha=" + arg.substring(0, 8));
                        }
                        replyJobId = hit.jobId();
                    }
                    Bundle b = state("ready");
                    b.putParcelable("pack", ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY));
                    b.putLong("jobId", replyJobId);
                    target.setLastModified(System.currentTimeMillis());
                    return b;
                } catch (IOException e) {
                    return state("cache_unreadable");
                }
            }
            attempt.delete();
        }

        if (arg.equals(running)) {
            VideoGenerationState.Snapshot current = stateMachine.snapshot();
            return state(current.previewReady() ? "partially_ready" : current.state().wireName());
        }

        if (running != null && fromEditor) {
            cancelRunningLocked("superseded");
        } else if (running != null) {
            return state("busy");
        }

        boolean manualRetry = fromEditor && extras != null && extras.getBoolean("manualRetry", false);
        boolean restartOnce = false;
        if (attempt.isFile() && !manualRetry) {
            String prevReason = readAttemptReason(attempt);
            boolean hasCheckpoint = new File(directory, arg + ".v059.ckpt").isFile();
            boolean interrupted = VideoFrameMemo.canRecover(prevReason, hasCheckpoint);
            if (!interrupted) {
                Log.i(TAG, "VIDEO_RETRY_SUPPRESSED sha=" + arg.substring(0, 8) + " reason=" + prevReason);
                Bundle b = state(fromEditor ? "failed" : "failed_retry_in_editor");
                b.putString("reason", prevReason);
                b.putBoolean("retryable", false);
                return b;
            }
            if (allowSubmit) {
                restartOnce = !hasCheckpoint;
                Log.i(TAG, "VIDEO_CKPT_RECOVERY_ALLOWED sha=" + arg.substring(0, 8)
                        + " checkpoint=" + hasCheckpoint);
            }
        }
        if (!allowSubmit) return state("missing");

        ParcelFileDescriptor fd = extras.getParcelable("media", ParcelFileDescriptor.class);
        if (fd == null) return state("no_media");
        ParcelFileDescriptor copy = null;
        boolean fdClosed = false;
        try {
            if (manualRetry || interruptedAttempt(attempt, arg)) attempt.delete();
            if (!attempt.createNewFile()) {
                fd.close();
                fdClosed = true;
                return state("failed_retry_in_editor");
            }
            writeAttemptReason(attempt, restartOnce ? "restarted_once" : "in_progress");
            try {
                copy = ParcelFileDescriptor.dup(fd.getFileDescriptor());
            } finally {
                fd.close();
                fdClosed = true;
            }
            VideoGenerationState.Snapshot snap = stateMachine.selectSource(arg);
            final long jobId = snap.jobId();
            if (!transitionChecked(jobId, VideoGenerationState.State.VALIDATING, "received")
                    || !transitionChecked(jobId, VideoGenerationState.State.CACHE_LOOKUP, "cache_miss")) {
                if (copy != null) copy.close();
                writeAttemptReason(attempt, "submit_failed");
                return state("submit_failed");
            }
            if (!fromEditor) {
                stateMachine.markCommitted(jobId);
            }
            final long token = activeJobToken.incrementAndGet();
            final ParcelFileDescriptor workerFd = copy;
            copy = null;
            running = arg;
            activeFuture = work.submit(() -> generate(arg, w, h, workerFd, target, attempt, token, jobId));
            Bundle b = state("generating");
            b.putLong("jobId", jobId);
            return b;
        } catch (IOException | RuntimeException e) {
            if (!fdClosed) {
                try { fd.close(); } catch (IOException ignored) {}
            }
            if (copy != null) {
                try { copy.close(); } catch (IOException ignored) {}
            }
            return state("submit_failed");
        }
    }

    private void generate(String sha, int w, int h, ParcelFileDescriptor fd, File target,
                          File attempt, long token, long jobId) {
        File media = new File(directory, sha + ".source");
        File temp = new File(directory, sha + ".tmp");
        File previewFile = new File(directory, sha + ".preview.png");
        File previewTemp = new File(directory, sha + ".preview.tmp");
        File ckptFile = new File(directory, sha + ".v059.ckpt");
        File ckptMaskDir = new File(directory, sha + ".v059.ckpt.masks");
        try {
            if (isCancelled(token)) throw new InterruptedException("Superseded before start");
            long statSize = fd.getStatSize();
            boolean seekable = false;
            long initialOffset = -1L;
            try {
                initialOffset = android.system.Os.lseek(fd.getFileDescriptor(), 0L, android.system.OsConstants.SEEK_CUR);
                seekable = true;
                if (initialOffset != 0L) {
                    android.system.Os.lseek(fd.getFileDescriptor(), 0L, android.system.OsConstants.SEEK_SET);
                }
            } catch (android.system.ErrnoException | RuntimeException nonSeekable) {
                seekable = false;
            }
            Log.i(TAG, "VIDEO_SOURCE_VALIDATING sha=" + sha.substring(0, 8) + " statSize=" + statSize);
            Log.i(TAG, "VIDEO_SOURCE_FD_POSITION seekable=" + seekable + " initialOffset=" + initialOffset + " statSize=" + statSize);
            Log.i(TAG, "VIDEO_AUTO_GENERATING sha=" + sha.substring(0, 8));

            VideoSourceCopy.Result copyResult;
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd);
                 OutputStream out = new FileOutputStream(media)) {
                copyResult = VideoSourceCopy.copyAndHash(in, out, sha, LIMIT, () -> isCancelled(token));
            }
            Log.i(TAG, "VIDEO_SOURCE_COPY_COMPLETE bytes=" + copyResult.bytesCopied() + " outcome=" + copyResult.outcome());
            switch (copyResult.outcome()) {
                case CANCELLED -> throw new InterruptedException("Cancelled during copy");
                case EMPTY_SOURCE -> {
                    writeAttemptReason(attempt, "empty_source");
                    Log.w(TAG, "VIDEO_SOURCE_HASH_MISMATCH expected=" + sha.substring(0, 8) + " actual=empty bytes=0");
                    throw new IOException("empty_source");
                }
                case TOO_LARGE -> {
                    writeAttemptReason(attempt, "too_large");
                    throw new IOException("too_large");
                }
                case HASH_MISMATCH -> {
                    writeAttemptReason(attempt, "integrity_mismatch");
                    Log.w(TAG, "VIDEO_SOURCE_HASH_MISMATCH expected=" + sha.substring(0, 8)
                            + " actual=" + copyResult.actualSha256().substring(0, 8)
                            + " bytes=" + copyResult.bytesCopied());
                    throw new IOException("integrity_mismatch");
                }
                case MATCH -> Log.i(TAG, "VIDEO_SOURCE_HASH_MATCH sha=" + sha.substring(0, 8) + " bytes=" + copyResult.bytesCopied());
            }
            if (!transitionChecked(jobId, VideoGenerationState.State.GENERATING, "segmenting")) {
                throw new InterruptedException("Invalid state transition to GENERATING");
            }

            ApplicationInfo info = getContext().getPackageManager().getApplicationInfo(EDITOR, 0);
            if ((info.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) == 0)
                throw new SecurityException("Samsung detector package is not a system app");
            Context samsung = getContext().createPackageContext(EDITOR, Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
            if (!ObjectCaptureBackend.available(samsung.getClassLoader()))
                throw new IOException("Samsung subject detector unavailable in worker");
            Boolean ok = ObjectCaptureBackend.detect(samsung, samsung.getClassLoader(), detector -> {
                writePack(media, temp, previewTemp, previewFile, sha, w, h, detector, token, jobId);
                return Boolean.TRUE;
            });
            if (!Boolean.TRUE.equals(ok)) throw new IOException("No detector");

            try (VideoMaskPack check = new VideoMaskPack(temp)) {
                if (!sha.equals(check.sha256) || check.width != w || check.height != h)
                    throw new IOException("Pack validation failed");
                check.png(0);
                if (check.unique > 1) check.png(check.unique - 1);
            }
            // Atomic cancellation-vs-publish guard.
            synchronized (this) {
                if (isCancelled(token)) throw new InterruptedException("Cancelled before publish");
                if (temp.length() > MAX_PACK || !temp.renameTo(target))
                    throw new IOException("Cache publish failed");
                // Clear checkpoint strictly after final VideoMaskPack validation and atomic publish.
                VideoGenerationCheckpoint.clear(ckptFile);
                clearDir(ckptMaskDir);
                attempt.delete();
                trim(target);
                if (jobId == previewJobId && sha.equals(previewSha)) previewComplete = true;
                transitionChecked(jobId, VideoGenerationState.State.READY, "ready");
                VideoGenerationState.Snapshot done = stateMachine.snapshot();
                Log.i(TAG, "VIDEO_JOB_READY state=" + done.state().wireName()
                        + " detections=" + done.detections() + " reused=" + done.reused());
                if (done.isActivated()) {
                    Log.i(TAG, "VIDEO_RUNTIME_ACTIVATED sha=" + sha.substring(0, 8));
                }
            }
        } catch (InterruptedException cancelled) {
            VideoGenerationCheckpoint.StopReason stopReason = stopReasonForToken(token);
            VideoGenerationCheckpoint.handleStop(ckptFile, stopReason);
            if (!stopReason.shouldPreserveCheckpoint()) {
                clearDir(ckptMaskDir);
            }
            stateMachine.cancel(jobId, cancelled.getMessage());
            Log.i(TAG, "VIDEO_AUTO_CANCELLED " + cancelled.getMessage() + " checkpointStop=" + stopReason);
            attempt.delete();
        } catch (Exception | LinkageError e) {
            if (!isCancelled(token)) {
                String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                String code = msg.contains("No usable subject") ? "no_subject"
                        : msg.contains("Unsupported duration") || msg.contains("Decoder geometry") ? "unsupported_geometry"
                        : msg.contains("detector unavailable") || msg.contains("No detector") ? "detector_unavailable"
                        : msg.contains("empty_source") ? "empty_source"
                        : msg.contains("integrity_mismatch") ? "integrity_mismatch"
                        : msg.contains("too_large") ? "too_large"
                        : "generation_error";
                writeAttemptReason(attempt, code);
                if (stateMachine.snapshot().state() != VideoGenerationState.State.INVALID_GEOMETRY)
                    transitionChecked(jobId, VideoGenerationState.State.FAILED, code);
                Log.w(TAG, "VIDEO_JOB_FAILED sha=" + sha.substring(0, 8) + " reason=" + code + " detail=" + msg);
                Log.w(TAG, "VIDEO_AUTO_FAILED " + e.getClass().getSimpleName() + ": " + msg);
            }
        } finally {
            media.delete();
            temp.delete();
            previewTemp.delete();
            synchronized (this) {
                if (isCancelled(token) && !stopReasonForToken(token).shouldPreserveCheckpoint()) {
                    VideoGenerationCheckpoint.clear(ckptFile);
                    clearDir(ckptMaskDir);
                }
                cancelReasons.remove(token);
                if (activeJobToken.get() == token) {
                    running = null;
                    activeFuture = null;
                }
            }
            getContext().getContentResolver().notifyChange(URI, null);
        }
    }

    private boolean isCancelled(long token) {
        return token != activeJobToken.get() || Thread.currentThread().isInterrupted() || mode() != 1;
    }

    private String currentThermalStatus() {
        if (Build.VERSION.SDK_INT < 29) return "n/a";
        try {
            PowerManager pm = getContext().getSystemService(PowerManager.class);
            return pm == null ? "n/a" : String.valueOf(pm.getCurrentThermalStatus());
        } catch (RuntimeException ignored) {
            return "n/a";
        }
    }

    private void throttleIfHot() {
        if (Build.VERSION.SDK_INT < 29) return;
        try {
            PowerManager pm = getContext().getSystemService(PowerManager.class);
            if (pm != null && pm.getCurrentThermalStatus() >= PowerManager.THERMAL_STATUS_SEVERE) {
                Thread.sleep(60);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ignored) {}
    }

    private void trim(File keep) {
        File[] files = directory.listFiles((d, n) -> n.endsWith(".zip"));
        if (files == null) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        long sum = 0;
        int count = 0;
        for (File f : files) {
            if (f.equals(keep)) {
                sum += f.length();
                count++;
                continue;
            }
            if (count >= MAX_CACHED_PACKS || sum + f.length() > MAX_CACHE_BYTES) {
                f.delete();
                String base = f.getName().substring(0, f.getName().length() - 4);
                new File(directory, base + ".preview.png").delete();
                deleteRecursive(previewDir(base));
            } else {
                sum += f.length();
                count++;
            }
        }
    }

    private void writePack(File video, File out, File previewTemp, File previewFile,
                           String sha, int w, int h, Object detector, long token, long jobId) throws Exception {
        MediaMetadataRetriever reader = new MediaMetadataRetriever();
        MediaExtractor extractor = new MediaExtractor();
        try {
            reader.setDataSource(video.getAbsolutePath());
            extractor.setDataSource(video.getAbsolutePath());
            int durationMs = Integer.parseInt(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            String rotation = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            Log.i(TAG, "VIDEO_SOURCE_GEOMETRY sha=" + sha.substring(0, 8)
                    + " requested=" + w + "x" + h + " durationMs=" + durationMs
                    + " rotation=" + (rotation == null ? "unknown" : rotation));
            if (durationMs < 1 || durationMs > 30000 || (rotation != null && !"0".equals(rotation))) {
                transitionChecked(jobId, VideoGenerationState.State.INVALID_GEOMETRY, "unsupported duration or rotation");
                throw new IOException("Unsupported duration or rotation");
            }
            int track = -1;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) { track = i; break; }
            }
            if (track < 0) throw new IOException("No video track");
            extractor.selectTrack(track);
            TreeSet<Long> points = new TreeSet<>();
            int samples = 0;
            do {
                long t = extractor.getSampleTime();
                if (t < 0) break;
                if (++samples > 21600) throw new IOException("Too many video samples");
                if (t < durationMs * 1000L) points.add(t);
            } while (extractor.advance());
            if (points.isEmpty()) throw new IOException("No timestamps");
            ArrayList<Long> selected = VideoFramePolicy.selectAdaptive(
                    points, VideoFramePolicy.BASE_INTERVAL_US, VideoFramePolicy.MAX_SAMPLES);
            if (selected.isEmpty() || selected.size() > VideoFramePolicy.MAX_SAMPLES)
                throw new IOException("Unsupported timeline");
            int metadataW = Integer.parseInt(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int metadataH = Integer.parseInt(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            Log.i(TAG, "VIDEO_SOURCE_METADATA_READY sha=" + sha.substring(0, 8) + " " + metadataW + "x" + metadataH + " durMs=" + durationMs);
            if (metadataW != w || metadataH != h) {
                transitionChecked(jobId, VideoGenerationState.State.INVALID_GEOMETRY, "decoder geometry differs");
                throw new IOException("Decoder geometry differs");
            }

            float scale = Math.min(1f, 720f / Math.max(w, h));
            int iw = Math.max(1, Math.round(w * scale));
            int ih = Math.max(1, Math.round(h * scale));
            int totalFrames = selected.size();
            int localDetections = 0, localReused = 0;

            resetPreviewLocked(sha, jobId, iw, ih);
            File pdir = previewDir(sha);
            pdir.mkdirs();

            int[] reference = null;
            int[] thumbBuffer = new int[4096];
            int[] rowBuffer = new int[iw];
            long referencePts = -1;
            long recommendedIntervalUs = VideoFramePolicy.BASE_INTERVAL_US;
            int referenceIndex = -1;
            boolean referenceUseful = false;
            boolean firstPreviewWritten = false;

            StringBuilder timeline = new StringBuilder();
            Map<String, Integer> seen = new HashMap<>();
            long bytes = 0;
            int valid = 0, frameIndex = 0;

            final long benchStartNs = System.nanoTime();
            long benchDecoderInitNs = 0L, benchDecodeNs = 0L, benchMotionNs = 0L, benchPropagateNs = 0L;
            long benchDetectNs = 0L, benchEncodeNs = 0L, benchZipNs = 0L;
            long benchFirstPreviewMs = -1L;
            int localKeyframes = 0, localPropagated = 0;
            String benchDecoderBackend = "MediaMetadataRetriever";
            String benchCodecName = "n/a";
            String benchHwAccel = "n/a";
            final File ckptFile = new File(out.getParentFile(), sha + ".v059.ckpt");
            final File ckptMaskDir = new File(out.getParentFile(), sha + ".v059.ckpt.masks");
            final String timelineHash = VideoGenerationCheckpoint.computeTimelineHash(selected);
            final VideoGenerationCheckpoint.Key ckptKey = new VideoGenerationCheckpoint.Key(
                    sha, "arcsoft_default", w, h, iw, ih, timelineHash, VideoTemporalPropagator.ALGO_VERSION);
            final java.util.LinkedHashMap<Long, Integer> ckptFrames = new java.util.LinkedHashMap<>();
            final java.util.HashSet<Long> resumedPts = new java.util.HashSet<>();
            final java.util.HashSet<Long> processedPts = new java.util.HashSet<>();
            final VideoGenerationCheckpoint.Snapshot prevCkpt = VideoGenerationCheckpoint.load(ckptFile, ckptKey);
            String benchCheckpointStatus = "fresh";
            final Bitmap thumbBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
            final Canvas thumbCanvas = new Canvas(thumbBitmap);
            final Rect thumbDst = new Rect(0, 0, 64, 64);
            final Paint thumbPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
            final FastAlphaPngEncoder fastPng = new FastAlphaPngEncoder();
            final java.util.HashSet<Long> seenThumbSigs = new java.util.HashSet<>(128);

            // Mutable state shared across sequential decoder and fallback path.
            final int[][] refState = new int[3][]; // [0]=thumbRef, [1]=refMaskPixels, [2]=propMaskPixels
            final boolean[][] subjectRegion = new boolean[1][];
            final int[] framePixels = new int[iw * ih];
            final String backend = detector.getClass().getName();
            final int[] memoHits = {0};
            final long[] memoNs = {0};
            final Map<String, Integer> motionReasons = new TreeMap<>();
            final long[] metaState = new long[3];  // [0]=bytes, [1]=recommendedIntervalUs, [2]=refPts
            metaState[0] = bytes;
            metaState[1] = recommendedIntervalUs;
            metaState[2] = referencePts;
            final int[] countState = new int[7];   // [0]=valid, [1]=frameIndex, [2]=detections, [3]=reused, [4]=propagated, [5]=keyframes, [6]=refIndex
            countState[2] = localDetections;
            countState[3] = localReused;
            countState[6] = referenceIndex;
            final boolean[] flagState = new boolean[] { false, false, true }; // [0]=firstPreviewWritten, [1]=referenceUseful, [2]=checkpointWritable
            flagState[0] = firstPreviewWritten;
            flagState[1] = referenceUseful;
            final long[] timeState = new long[5]; // [0]=motionNs, [1]=propagateNs, [2]=detectNs, [3]=encodeNs, [4]=zipNs
            final long[] firstPreviewMsRef = new long[] { -1L };

            try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(out))) {
                // PNG payloads are already zlib-compressed; avoid wasted CPU double-deflation.
                zip.setLevel(java.util.zip.Deflater.NO_COMPRESSION);

                // P1: Validate the complete recovered checkpoint BEFORE writing any entries into zip.
                if (prevCkpt != null && prevCkpt.completedCount() > 0 && ckptMaskDir.isDirectory()) {
                    boolean recoverOk = true;
                    long recoveredBytes = 0L;
                    int recoveredValid = 0;
                    byte[] firstUsefulPng = null;
                    int lastRecoveredIdx = -1;
                    long lastRecoveredPts = -1L;
                    boolean lastRecoveredUseful = false;
                    int[] lastRecoveredPixels = null;
                    java.util.ArrayList<long[]> recoveredPrefix = new java.util.ArrayList<>(); // [pts, idx]
                    java.util.Map<Integer, byte[]> recoveredMasks = new java.util.LinkedHashMap<>();
                    java.util.Map<Integer, Boolean> recoveredUseful = new java.util.LinkedHashMap<>();
                    java.util.Map<Integer, String> recoveredDigests = new java.util.LinkedHashMap<>();

                    for (long pts : selected) {
                        Integer idx = prevCkpt.completedFrames.get(pts);
                        if (idx == null) break; // Contiguous prefix only; resume strictly from first unfinished.
                        if (idx < 0) { recoverOk = false; break; }
                        if (!recoveredMasks.containsKey(idx)) {
                            File mf = new File(ckptMaskDir, idx + ".png");
                            byte[] png = readCkptMask(mf);
                            if (!VideoGenerationCheckpoint.isValidMaskPngHeader(png, iw, ih, VideoMaskPack.MAX_PNG)) {
                                recoverOk = false;
                                break;
                            }
                            Bitmap decoded = BitmapFactory.decodeByteArray(png, 0, png.length);
                            if (decoded == null || decoded.getWidth() != iw || decoded.getHeight() != ih) {
                                if (decoded != null) decoded.recycle();
                                recoverOk = false;
                                break;
                            }
                            boolean hasUsefulAlpha = false;
                            try {
                                int covered = 0, sampled = 0;
                                for (int y = 0; y < ih; y += 4) {
                                    decoded.getPixels(rowBuffer, 0, iw, 0, y, iw, 1);
                                    for (int x = 0; x < iw; x += 4) {
                                        sampled++;
                                        if ((rowBuffer[x] >>> 24) > 127) covered++;
                                    }
                                }
                                hasUsefulAlpha = sampled > 0 && covered < sampled * 0.98 && covered > sampled * 0.005;
                                if (pts == selected.get(Math.min(selected.size() - 1, prevCkpt.completedCount() - 1))
                                        && hasUsefulAlpha) {
                                    lastRecoveredPixels = new int[iw * ih];
                                    decoded.getPixels(lastRecoveredPixels, 0, iw, 0, 0, iw, ih);
                                }
                            } finally {
                                decoded.recycle();
                            }
                            recoveredBytes += png.length;
                            if (recoveredBytes > MAX_PACK) { recoverOk = false; break; }
                            recoveredMasks.put(idx, png);
                            recoveredUseful.put(idx, hasUsefulAlpha);
                            recoveredDigests.put(idx, DepthStorage.hash(png));
                            if (hasUsefulAlpha && firstUsefulPng == null) firstUsefulPng = png;
                        }
                        if (Boolean.TRUE.equals(recoveredUseful.get(idx))) recoveredValid++;
                        recoveredPrefix.add(new long[] { pts, idx });
                        lastRecoveredIdx = idx;
                        lastRecoveredPts = pts;
                        lastRecoveredUseful = Boolean.TRUE.equals(recoveredUseful.get(idx));
                    }

                    if (recoverOk && !recoveredPrefix.isEmpty()
                            && recoveredPrefix.size() == prevCkpt.completedCount()
                            && prevCkpt.detections + prevCkpt.reused + prevCkpt.propagated == recoveredPrefix.size()) {
                        // Phase 2: Commit validated masks, timeline, and progressive preview payloads.
                        for (java.util.Map.Entry<Integer, byte[]> e : recoveredMasks.entrySet()) {
                            int idx = e.getKey();
                            byte[] png = e.getValue();
                            seen.put(recoveredDigests.get(idx), idx);
                            metaState[0] += png.length;
                            entry(zip, "masks/" + idx + ".png", png);
                            synchronized (VideoDepthBroker.this) {
                                if (token == activeJobToken.get() && jobId == previewJobId
                                        && idx < MAX_PREVIEW_MASKS && previewBytesUsed + png.length <= MAX_PREVIEW_BYTES) {
                                    File ptmp = new File(pdir, idx + ".tmp");
                                    File pdst = new File(pdir, idx + ".png");
                                    try (FileOutputStream pout = new FileOutputStream(ptmp)) {
                                        pout.write(png);
                                    }
                                    if (ptmp.renameTo(pdst)) previewBytesUsed += png.length;
                                }
                            }
                        }
                        for (long[] pair : recoveredPrefix) {
                            long pts = pair[0];
                            int idx = (int) pair[1];
                            timeline.append(pts).append('\t').append(idx).append('\n');
                            ckptFrames.put(pts, idx);
                            resumedPts.add(pts);
                            processedPts.add(pts);
                            synchronized (VideoDepthBroker.this) {
                                if (token == activeJobToken.get() && jobId == previewJobId) {
                                    previewPts.add(pts);
                                    previewIndices.add(idx);
                                }
                            }
                        }
                        if (firstUsefulPng != null && (!previewFile.isFile() || previewFile.length() == 0L)) {
                            try (FileOutputStream pout = new FileOutputStream(previewTemp)) {
                                pout.write(firstUsefulPng);
                            }
                            if (previewTemp.renameTo(previewFile)) {
                                flagState[0] = true;
                                getContext().getContentResolver().notifyChange(URI, null);
                            }
                        } else if (previewFile.isFile() && previewFile.length() > 0L) {
                            flagState[0] = true;
                        }
                        countState[0] = recoveredValid;
                        countState[1] = recoveredPrefix.size();
                        countState[2] = prevCkpt.detections;
                        countState[3] = prevCkpt.reused;
                        countState[4] = prevCkpt.propagated;
                        countState[5] = prevCkpt.keyframes;
                        countState[6] = lastRecoveredIdx;
                        metaState[2] = lastRecoveredPts;
                        flagState[1] = lastRecoveredUseful;
                        refState[1] = lastRecoveredPixels;
                        benchCheckpointStatus = "resumed:" + resumedPts.size();
                        Log.i(TAG, "VIDEO_CKPT_RESUMED sha=" + sha.substring(0, Math.min(8, sha.length()))
                                + " resumedFrames=" + resumedPts.size() + "/" + totalFrames
                                + " valid=" + recoveredValid);
                    } else {
                        VideoGenerationCheckpoint.clear(ckptFile);
                        clearDir(ckptMaskDir);
                        seen.clear();
                        metaState[0] = 0L;
                        benchCheckpointStatus = recoverOk ? "empty_reset" : "corrupt_reset";
                    }
                } else if (prevCkpt != null) {
                    VideoGenerationCheckpoint.clear(ckptFile);
                    clearDir(ckptMaskDir);
                    benchCheckpointStatus = "missing_masks_reset";
                } else if (ckptMaskDir.isDirectory()) {
                    // Includes invalidated previous algorithm checkpoints and orphan masks.
                    clearDir(ckptMaskDir);
                }

                final Runnable finishFrame = () -> {
                    countState[1]++;
                    if (flagState[2] && VideoGenerationCheckpoint.shouldSave(countState[1])) {
                        synchronized (VideoDepthBroker.this) {
                            if (token == activeJobToken.get() && !isCancelled(token)) {
                                boolean saved = VideoGenerationCheckpoint.save(ckptFile,
                                        new VideoGenerationCheckpoint.Snapshot(ckptKey, countState[2],
                                                countState[3], countState[4], countState[5],
                                                flagState[0], ckptFrames));
                                if (!saved) Log.w(TAG, "VIDEO_CKPT_SAVE_FAILED frames=" + countState[1]);
                            }
                        }
                    }
                    stateMachine.progress(jobId, countState[1], totalFrames, countState[2],
                            countState[3] + countState[4], flagState[0]);
                    if (countState[1] % 12 == 0)
                        Log.i(TAG, "VIDEO_AUTO_PROGRESS " + countState[1] + "/" + totalFrames);
                };

                // Shared production frame processor used by both MediaCodecSequential and MediaMetadataRetriever fallback.
                final VideoSequentialDecoder.FrameConsumer processFrame = (pts, frame) -> {
                    if (isCancelled(token)) {
                        VideoGenerationCheckpoint.StopReason stopReason = stopReasonForToken(token);
                        VideoGenerationCheckpoint.handleStop(ckptFile, stopReason);
                        if (!stopReason.shouldPreserveCheckpoint()) clearDir(ckptMaskDir);
                        throw new InterruptedException("Cancelled during segmentation");
                    }
                    throttleIfHot();
                    Bitmap input = null, mask = null, encodedMask = null;
                    try {
                        input = (frame.getWidth() == iw && frame.getHeight() == ih)
                                ? frame : Bitmap.createScaledBitmap(frame, iw, ih, true);
                        if (input.getConfig() != Bitmap.Config.ARGB_8888) {
                            Bitmap old = input;
                            input = old.copy(Bitmap.Config.ARGB_8888, false);
                            if (old != frame) old.recycle();
                        }
                        if (input == null) throw new IOException("Decoder bitmap unavailable");

                        long tMot0 = System.nanoTime();
                        thumbnailInto(input, thumbBitmap, thumbCanvas, thumbDst, thumbPaint, thumbBuffer);
                        long ageUs = pts - metaState[2];
                        VideoTemporalPropagator.MotionPlan plan = VideoTemporalPropagator.analyze(
                                refState[0], thumbBuffer, ageUs, flagState[1] && countState[6] >= 0,
                                subjectRegion[0]);
                        motionReasons.merge(plan.reason, 1, Integer::sum);
                        int score = plan.globalScore;
                        timeState[0] += System.nanoTime() - tMot0;

                        if (plan.decision == VideoTemporalPropagator.Decision.REUSE_EXACT) {
                            timeline.append(pts).append('\t').append(countState[6]).append('\n');
                            ckptFrames.put(pts, countState[6]);
                            processedPts.add(pts);
                            countState[3]++;
                            countState[0]++;
                            synchronized (VideoDepthBroker.this) {
                                if (token == activeJobToken.get() && jobId == previewJobId) {
                                    previewPts.add(pts);
                                    previewIndices.add(countState[6]);
                                }
                            }
                            finishFrame.run();
                            return;
                        }

                        if (plan.decision == VideoTemporalPropagator.Decision.PROPAGATE_SHIFT
                                && refState[1] != null && refState[1].length == iw * ih) {
                            long tProp0 = System.nanoTime();
                            if (refState[2] == null || refState[2].length != iw * ih) {
                                refState[2] = new int[iw * ih];
                            }
                            int sx = VideoTemporalPropagator.scaleShiftX(plan.shiftThumbX, iw);
                            int sy = VideoTemporalPropagator.scaleShiftY(plan.shiftThumbY, ih);
                            VideoTemporalPropagator.propagateMaskPixels(refState[1], iw, ih, sx, sy, refState[2]);
                            timeState[1] += System.nanoTime() - tProp0;
                            long tEnc0 = System.nanoTime();
                            byte[] propPng = VideoTemporalPropagator.hasUsefulCoverage(refState[2], iw, ih)
                                    ? MaskAlpha.encodeRgba(refState[2], iw, ih, fastPng) : null;
                            timeState[3] += System.nanoTime() - tEnc0;
                            if (VideoGenerationCheckpoint.isValidMaskPngHeader(propPng, iw, ih, VideoMaskPack.MAX_PNG)) {
                                String propDigest = DepthStorage.hash(propPng);
                                Integer propIdx = seen.get(propDigest);
                                boolean isNewProp = (propIdx == null);
                                if (isNewProp) {
                                    propIdx = seen.size();
                                    seen.put(propDigest, propIdx);
                                    metaState[0] += propPng.length;
                                    if (metaState[0] > MAX_PACK) throw new IOException("Mask budget exceeded");
                                    long tZip0 = System.nanoTime();
                                    entry(zip, "masks/" + propIdx + ".png", propPng);
                                    timeState[4] += System.nanoTime() - tZip0;
                                    if (flagState[2] && !saveCkptMask(ckptMaskDir, propIdx, propPng)) {
                                        flagState[2] = false;
                                        Log.w(TAG, "VIDEO_CKPT_MASK_WRITE_FAILED index=" + propIdx);
                                    }
                                }
                                timeline.append(pts).append('\t').append(propIdx).append('\n');
                                ckptFrames.put(pts, propIdx);
                                processedPts.add(pts);
                                countState[4]++;
                                countState[0]++;
                                synchronized (VideoDepthBroker.this) {
                                    if (token == activeJobToken.get() && jobId == previewJobId) {
                                        if (isNewProp && propIdx < MAX_PREVIEW_MASKS && previewBytesUsed + propPng.length <= MAX_PREVIEW_BYTES) {
                                            File ptmp = new File(pdir, propIdx + ".tmp");
                                            File pdst = new File(pdir, propIdx + ".png");
                                            try (FileOutputStream pout = new FileOutputStream(ptmp)) {
                                                pout.write(propPng);
                                            }
                                            if (ptmp.renameTo(pdst)) previewBytesUsed += propPng.length;
                                        }
                                        previewPts.add(pts);
                                        previewIndices.add(propIdx);
                                    }
                                }
                                finishFrame.run();
                                return;
                            }
                            // The tentative warp failed validation; fall through to a real detection.
                            motionReasons.merge("warp_rejected", 1, Integer::sum);
                        }

                        metaState[1] = VideoFramePolicy.nextIntervalUs(score, VideoFramePolicy.BASE_INTERVAL_US);
                        long memoStart = System.nanoTime();
                        long thumbSig = VideoFrameMemo.thumbSignature(backend, iw, ih, thumbBuffer);
                        boolean thumbRepeated = !seenThumbSigs.add(thumbSig);
                        String pixelKey = null;
                        byte[] prior = null;
                        if (thumbRepeated && frameMemo.mightMatch(thumbSig)) {
                            input.getPixels(framePixels, 0, iw, 0, 0, iw, ih);
                            pixelKey = frameMemo.key(backend, iw, ih, framePixels);
                            prior = frameMemo.get(pixelKey);
                            if (prior != null) mask = BitmapFactory.decodeByteArray(prior, 0, prior.length);
                            if (mask != null && (mask.getWidth() != iw || mask.getHeight() != ih || !mask.hasAlpha())) {
                                mask.recycle();
                                mask = null;
                            }
                        }
                        boolean memoHit = mask != null;
                        memoNs[0] += System.nanoTime() - memoStart;
                        if (memoHit) {
                            memoHits[0]++;
                            countState[3]++;
                        } else {
                            countState[5]++;
                            countState[2]++;
                            long tDet0 = System.nanoTime();
                            mask = MaskAlpha.detect(detector, input, "video frame");
                            timeState[2] += System.nanoTime() - tDet0;
                        }
                        boolean useful = mask != null;
                        if (useful && mask.getWidth() == iw && mask.getHeight() == ih && mask.hasAlpha()) {
                            encodedMask = mask;
                        } else {
                            encodedMask = Bitmap.createBitmap(iw, ih, Bitmap.Config.ARGB_8888);
                            encodedMask.setHasAlpha(true);
                            if (useful) {
                                new Canvas(encodedMask).drawBitmap(mask, null, new Rect(0, 0, iw, ih),
                                        new Paint(Paint.FILTER_BITMAP_FLAG));
                            }
                        }

                        // v0.6.6: Single-pass pixel extraction into refState[1] for bounds/coverage/encode/propagation.
                        if (refState[1] == null || refState[1].length != iw * ih) {
                            refState[1] = new int[iw * ih];
                        }
                        if (useful) {
                            encodedMask.getPixels(refState[1], 0, iw, 0, 0, iw, ih);
                            if (VideoTemporalPropagator.hasUsefulCoverage(refState[1], iw, ih)) {
                                countState[0]++;
                            } else {
                                java.util.Arrays.fill(refState[1], 0);
                                useful = false;
                            }
                        } else {
                            java.util.Arrays.fill(refState[1], 0);
                        }

                        long tEnc0 = System.nanoTime();
                        byte[] png = memoHit && useful ? prior : MaskAlpha.encodeRgba(refState[1], iw, ih, fastPng);
                        timeState[3] += System.nanoTime() - tEnc0;
                        if (png.length < 33 || png.length > VideoMaskPack.MAX_PNG || png[25] != 6)
                            throw new IOException("Invalid alpha PNG");
                        if (useful && !memoHit && thumbRepeated) {
                            long memoPutStart = System.nanoTime();
                            if (pixelKey == null) {
                                input.getPixels(framePixels, 0, iw, 0, 0, iw, ih);
                                pixelKey = frameMemo.key(backend, iw, ih, framePixels);
                            }
                            frameMemo.put(pixelKey, png, thumbSig);
                            memoNs[0] += System.nanoTime() - memoPutStart;
                        }
                        String digest = DepthStorage.hash(png);
                        Integer index = seen.get(digest);
                        boolean isNewMask = (index == null);
                        if (isNewMask) {
                            index = seen.size();
                            seen.put(digest, index);
                            metaState[0] += png.length;
                            if (metaState[0] > MAX_PACK) throw new IOException("Mask budget exceeded");
                            long tZip0 = System.nanoTime();
                            entry(zip, "masks/" + index + ".png", png);
                            timeState[4] += System.nanoTime() - tZip0;
                            if (flagState[2] && !saveCkptMask(ckptMaskDir, index, png)) {
                                flagState[2] = false;
                                Log.w(TAG, "VIDEO_CKPT_MASK_WRITE_FAILED index=" + index);
                            }
                        }
                        timeline.append(pts).append('\t').append(index).append('\n');

                        synchronized (VideoDepthBroker.this) {
                            if (token == activeJobToken.get() && jobId == previewJobId) {
                                if (isNewMask && index < MAX_PREVIEW_MASKS && previewBytesUsed + png.length <= MAX_PREVIEW_BYTES) {
                                    File ptmp = new File(pdir, index + ".tmp");
                                    File pdst = new File(pdir, index + ".png");
                                    try (FileOutputStream pout = new FileOutputStream(ptmp)) {
                                        pout.write(png);
                                    }
                                    if (ptmp.renameTo(pdst)) previewBytesUsed += png.length;
                                }
                                previewPts.add(pts);
                                previewIndices.add(index);
                            }
                        }

                        if (useful && !flagState[0]) {
                            try (FileOutputStream pout = new FileOutputStream(previewTemp)) {
                                pout.write(png);
                            }
                            if (previewTemp.renameTo(previewFile)) {
                                flagState[0] = true;
                                if (firstPreviewMsRef[0] < 0L) {
                                    firstPreviewMsRef[0] = (System.nanoTime() - benchStartNs) / 1_000_000L;
                                }
                                getContext().getContentResolver().notifyChange(URI, null);
                            }
                        }

                        if (refState[0] == null) refState[0] = new int[4096];
                        System.arraycopy(thumbBuffer, 0, refState[0], 0, 4096);
                        if (useful && refState[1] != null) {
                            long tRegion = System.nanoTime();
                            subjectRegion[0] = VideoTemporalPropagator.subjectRegion(refState[1], iw, ih);
                            timeState[0] += System.nanoTime() - tRegion;
                        } else {
                            refState[1] = null;
                            subjectRegion[0] = null;
                        }
                        ckptFrames.put(pts, index);
                        processedPts.add(pts);
                        metaState[2] = pts;
                        countState[6] = index;
                        flagState[1] = useful;
                        finishFrame.run();
                    } finally {
                        if (encodedMask != null && encodedMask != mask && encodedMask != input && encodedMask != frame)
                            encodedMask.recycle();
                        if (mask != null && mask != input && mask != frame) mask.recycle();
                        if (input != null && input != frame) input.recycle();
                        if (frame != null) frame.recycle();
                    }
                };

                // Build pending timestamps starting at first unfinished frame.
                java.util.ArrayList<Long> pendingTargets = new java.util.ArrayList<>();
                for (long pts : selected) {
                    if (!processedPts.contains(pts)) pendingTargets.add(pts);
                }

                // P0 #1: Real production invocation of VideoSequentialDecoder with safe fallback.
                boolean sequentialComplete = pendingTargets.isEmpty();
                final Exception[] processingFailure = new Exception[1];
                if (!pendingTargets.isEmpty()) {
                    try (VideoSequentialDecoder seq = new VideoSequentialDecoder()) {
                        if (seq.open(video)) {
                            benchDecoderBackend = "MediaCodecSequential";
                            benchCodecName = seq.codecName();
                            benchHwAccel = String.valueOf(seq.isHardwareAccelerated());
                            benchDecoderInitNs = seq.initTimeNs();
                            sequentialComplete = seq.decodeSelected(
                                    pendingTargets, iw, ih, () -> isCancelled(token), (pts, bitmap) -> {
                                        try { processFrame.onFrame(pts, bitmap); }
                                        catch (Exception failure) { processingFailure[0] = failure; throw failure; }
                                    });
                            benchDecodeNs += seq.decodeTimeNs();
                            if (!sequentialComplete) {
                                Log.w(TAG, "VIDEO_DECODER_FALLBACK reason=incomplete_sequential_decode");
                                benchDecoderBackend = "MediaMetadataRetriever_fallback";
                            }
                        } else {
                            Log.w(TAG, "VIDEO_DECODER_FALLBACK reason=open_failed");
                            benchDecoderBackend = "MediaMetadataRetriever_fallback";
                        }
                    } catch (InterruptedException cancel) {
                        throw cancel;
                    } catch (Exception seqErr) {
                        if (processingFailure[0] != null) throw processingFailure[0];
                        Log.w(TAG, "VIDEO_DECODER_FALLBACK reason=" + seqErr.getClass().getSimpleName());
                        benchDecoderBackend = "MediaMetadataRetriever_fallback";
                    }
                }

                // Safe MediaMetadataRetriever fallback for any remaining unfinished timestamps.
                if (!sequentialComplete || processedPts.size() != selected.size()) {
                    for (long pts : selected) {
                        if (processedPts.contains(pts)) continue;
                        if (isCancelled(token)) {
                            VideoGenerationCheckpoint.StopReason stopReason = stopReasonForToken(token);
                            VideoGenerationCheckpoint.handleStop(ckptFile, stopReason);
                            if (!stopReason.shouldPreserveCheckpoint()) clearDir(ckptMaskDir);
                            throw new InterruptedException("Cancelled during segmentation");
                        }
                        long tDec0 = System.nanoTime();
                        Bitmap frame = reader.getScaledFrameAtTime(pts, MediaMetadataRetriever.OPTION_CLOSEST, iw, ih);
                        if (frame == null || frame.getWidth() != iw || frame.getHeight() != ih) {
                            if (frame != null) frame.recycle();
                            frame = reader.getFrameAtTime(pts, MediaMetadataRetriever.OPTION_CLOSEST);
                            if (frame == null || frame.getWidth() != w || frame.getHeight() != h)
                                throw new IOException("Decoder geometry differs");
                        }
                        benchDecodeNs += System.nanoTime() - tDec0;
                        processFrame.onFrame(pts, frame);
                    }
                }

                valid = countState[0];
                localDetections = countState[2];
                localReused = countState[3];
                localPropagated = countState[4];
                localKeyframes = countState[5];
                benchMotionNs = timeState[0];
                benchPropagateNs = timeState[1];
                benchDetectNs = timeState[2];
                benchEncodeNs = timeState[3];
                benchZipNs = timeState[4];
                benchFirstPreviewMs = firstPreviewMsRef[0];
                if (valid == 0) throw new IOException("No usable subject detected");
                String manifest = "schema=2\nsha256=" + sha + "\nwidth=" + w + "\nheight=" + h
                        + "\nmaskWidth=" + iw + "\nmaskHeight=" + ih
                        + "\ndurationUs=" + (durationMs * 1000L)
                        + "\ncount=" + selected.size() + "\nunique=" + seen.size() + "\n";
                entry(zip, "manifest.properties", manifest.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                entry(zip, "timeline.tsv", timeline.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                long benchTotalMs = (System.nanoTime() - benchStartNs) / 1_000_000L;
                Runtime rt = Runtime.getRuntime();
                long usedHeapMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
                Log.i(TAG, "VIDEO_MOTION_DECISIONS sha=" + sha.substring(0, 8) + " reasons=" + motionReasons);
                Log.i(TAG, "VIDEO_GEN_BENCH sha=" + sha.substring(0, Math.min(8, sha.length()))
                        + " decoderBackend=" + benchDecoderBackend
                        + " codec=" + benchCodecName
                        + " hwAccel=" + benchHwAccel
                        + " decoderInitMs=" + (benchDecoderInitNs / 1_000_000L)
                        + " decodeMs=" + (benchDecodeNs / 1_000_000L)
                        + " memoHits=" + memoHits[0] + " memoMs=" + memoNs[0] / 1_000_000L
                        + " detectorBackend=" + ObjectCaptureBackend.lastBackendName()
                        + " detectorInitMs=" + (ObjectCaptureBackend.lastInitTimeNs() >= 0L
                                ? String.valueOf(ObjectCaptureBackend.lastInitTimeNs() / 1_000_000L) : "n/a")
                        + " detectMs=" + (benchDetectNs / 1_000_000L)
                        + " motionMs=" + (benchMotionNs / 1_000_000L)
                        + " propagateMs=" + (benchPropagateNs / 1_000_000L)
                        + " encodeMs=" + (benchEncodeNs / 1_000_000L)
                        + " zipMs=" + (benchZipNs / 1_000_000L)
                        + " keyframes=" + localKeyframes
                        + " detections=" + localDetections
                        + " reused=" + localReused
                        + " propagated=" + localPropagated
                        + " firstPreviewMs=" + benchFirstPreviewMs
                        + " firstAppliedMs=n/a"
                        + " totalMs=" + benchTotalMs
                        + " frames=" + selected.size()
                        + " unique=" + seen.size()
                        + " usedHeapMb=" + usedHeapMb
                        + " thermalStatus=" + currentThermalStatus()
                        + " checkpoint=" + benchCheckpointStatus);
            } finally {
                fastPng.close();
                thumbBitmap.recycle();
            }
        } finally {
            extractor.release();
            reader.release();
        }
    }

    private static void thumbnailInto(Bitmap input, Bitmap small, Canvas canvas, Rect dst, Paint paint, int[] dest) {
        canvas.drawBitmap(input, null, dst, paint);
        small.getPixels(dest, 0, 64, 0, 0, 64, 64);
    }

    private static boolean saveCkptMask(File dir, int index, byte[] png) {
        if (dir == null || png == null) return false;
        if (!dir.exists() && !dir.mkdirs()) return false;
        File tmp = new File(dir, index + ".tmp");
        File dst = new File(dir, index + ".png");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(png);
        } catch (IOException | SecurityException ignored) {
            tmp.delete();
            return false;
        }
        try {
            java.nio.file.Files.move(tmp.toPath(), dst.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException | SecurityException failure) {
            tmp.delete();
            return false;
        }
    }

    private static byte[] readCkptMask(File file) {
        if (file == null || !file.isFile()) return null;
        long len = file.length();
        if (len <= 0L || len > VideoMaskPack.MAX_PNG) return null;
        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
            byte[] buf = new byte[(int) len];
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r <= 0) break;
                off += r;
            }
            return off == buf.length ? buf : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void clearDir(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) f.delete();
        }
        dir.delete();
    }

    private static void entry(ZipOutputStream z, String name, byte[] content) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(content);
        z.closeEntry();
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { throw new UnsupportedOperationException(); }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
