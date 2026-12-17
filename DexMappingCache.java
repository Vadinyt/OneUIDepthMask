package dev.denver.dressroomadvanced;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Process-local + persistent validated signature mapping cache (v0.5.6).
 *
 * Stores ONLY immutable string-level metadata keyed by:
 *   (mappingSchemaVersion, packageVersion, buildFingerprint, apkPath/size/lastModified, queryKey)
 *
 * Key v0.5.6 guarantees:
 * - Never reports persistent storage as configured when backingFile is null.
 * - Supports late context availability and configuration retries without clearing
 *   mappings buffered before storage became writable.
 * - Provides observable read/write telemetry and bounded companion snapshot import/export.
 * - Performs async background I/O on a MIN_PRIORITY daemon thread; never blocks UI paths.
 * - Never creates unauthorized Samsung data directories, weakens SELinux, or alters permissions.
 */
final class DexMappingCache {
    static final int SCHEMA_VERSION = 2;
    private static final int MAX_ENTRIES = 1024;
    private static final String HEADER_PREFIX = "ONEUIDM_DEXMAP_V";
    private static final long FLUSH_DELAY_MS = 1_500L;

    enum StorageState {
        UNCONFIGURED,
        MEMORY_ONLY,
        PERSISTENT,
        READ_ONLY_ERROR,
        CORRUPT_RECOVERED
    }

    private static final ConcurrentHashMap<String, String> MEMORY = new ConcurrentHashMap<>();
    private static final AtomicBoolean FLUSH_SCHEDULED = new AtomicBoolean(false);
    private static final AtomicBoolean RETRY_SCHEDULED = new AtomicBoolean(false);
    private static final ScheduledExecutorService IO_EXECUTOR = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "OneUI-dexcache-io");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private static final AtomicLong HIT_COUNT = new AtomicLong();
    private static final AtomicLong MISS_COUNT = new AtomicLong();
    private static final AtomicLong WRITE_COUNT = new AtomicLong();
    private static final AtomicLong WRITE_ERROR_COUNT = new AtomicLong();

    private static volatile File backingFile;
    private static volatile String activeNamespace = "";
    private static volatile String pendingPackageName = "";
    private static volatile String pendingProcessName = "";
    private static volatile long pendingVersionCode = 0L;
    private static volatile String pendingFingerprint = "";
    private static volatile String pendingApkSourcePath = "";
    private static volatile boolean dirty;
    private static volatile StorageState storageState = StorageState.UNCONFIGURED;
    private static volatile String lastLoadStatus = "none";
    private static volatile String lastFlushStatus = "none";

    private DexMappingCache() {}

    static String buildNamespace(
            String packageName,
            long versionCode,
            String buildFingerprint,
            String dexIdentity) {
        return "v" + SCHEMA_VERSION
                + "|" + sanitize(packageName)
                + "|" + versionCode
                + "|" + sanitize(buildFingerprint)
                + "|" + sanitize(dexIdentity);
    }

    static String fileIdentity(File file) {
        if (file == null) return "none";
        try {
            return file.getAbsolutePath() + "#" + file.length() + "#" + file.lastModified();
        } catch (SecurityException ignored) {
            return file.getPath();
        }
    }

    /**
     * Resolves an already-existing writable cache file for the current process without
     * creating unauthorized Samsung directories or modifying filesystem permissions.
     */
    static File defaultCacheFile(String packageName, String processName) {
        return defaultCacheFile(packageName, processName, null);
    }

    static File defaultCacheFile(String packageName, String processName, Object contextOrActivity) {
        if (packageName == null || packageName.isEmpty()) return null;
        String safeProc = sanitize(processName == null ? packageName : processName).replace(':', '_');
        String name = "oneuidm_dexmap_v" + SCHEMA_VERSION + "_" + safeProc + ".cache";

        File contextCache = extractCacheDir(contextOrActivity);
        if (isWritableDir(contextCache)) {
            return new File(contextCache, name);
        }

        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            File appCache = extractCacheDir(app);
            if (isWritableDir(appCache)) {
                return new File(appCache, name);
            }
        } catch (Throwable ignored) {}

        // Read-only existence check only: never mkdirs() on /data/user/0/<host-pkg>.
        File fallbackDir = new File("/data/user/0/" + packageName + "/cache");
        if (isWritableDir(fallbackDir)) {
            return new File(fallbackDir, name);
        }
        return null;
    }

    private static File extractCacheDir(Object obj) {
        if (obj == null) return null;
        try {
            Object res = obj.getClass().getMethod("getCacheDir").invoke(obj);
            if (res instanceof File) return (File) res;
        } catch (Throwable ignored) {}
        try {
            Object appCtx = obj.getClass().getMethod("getApplicationContext").invoke(obj);
            if (appCtx != null && appCtx != obj) {
                Object res = appCtx.getClass().getMethod("getCacheDir").invoke(appCtx);
                if (res instanceof File) return (File) res;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean isWritableDir(File dir) {
        try {
            return dir != null && dir.isDirectory() && dir.canWrite();
        } catch (SecurityException ignored) {
            return false;
        }
    }

    static void ensureConfigured(
            String packageName,
            String processName,
            long versionCode,
            String buildFingerprint,
            String apkSourcePath) {
        pendingPackageName = packageName == null ? "" : packageName;
        pendingProcessName = processName == null ? "" : processName;
        pendingVersionCode = versionCode;
        pendingFingerprint = buildFingerprint == null ? "" : buildFingerprint;
        pendingApkSourcePath = apkSourcePath == null ? "" : apkSourcePath;

        File cacheFile = defaultCacheFile(packageName, processName, null);
        String dexId = apkSourcePath == null ? "none" : fileIdentity(new File(apkSourcePath));
        String ns = buildNamespace(packageName, versionCode, buildFingerprint, dexId);
        configure(cacheFile, ns);
    }

    /**
     * Late-context retry called from Activity.onCreate() or renderer init.
     * Never blocks the UI thread: resolves & attaches storage on the background IO thread.
     */
    static void retryAttachContextAsync(Object contextOrActivity) {
        if (isPersistentConfigured()) return;
        final String pkg = pendingPackageName;
        if (pkg.isEmpty()) return;
        if (!RETRY_SCHEDULED.compareAndSet(false, true)) return;
        try {
            IO_EXECUTOR.execute(() -> {
                try {
                    File cacheFile = defaultCacheFile(pkg, pendingProcessName, contextOrActivity);
                    if (cacheFile != null) {
                        String dexId = pendingApkSourcePath.isEmpty()
                                ? "none"
                                : fileIdentity(new File(pendingApkSourcePath));
                        String ns = buildNamespace(pkg, pendingVersionCode, pendingFingerprint, dexId);
                        configure(cacheFile, ns);
                    }
                } finally {
                    RETRY_SCHEDULED.set(false);
                }
            });
        } catch (Throwable ignored) {
            RETRY_SCHEDULED.set(false);
        }
    }

    static synchronized void configure(File cacheFile, String namespace) {
        String safeNs = namespace == null ? "" : namespace;
        if (safeNs.isEmpty()) {
            backingFile = null;
            activeNamespace = "";
            MEMORY.clear();
            dirty = false;
            storageState = StorageState.UNCONFIGURED;
            lastLoadStatus = "unconfigured";
            return;
        }

        boolean sameNamespace = activeNamespace.equals(safeNs);
        if (sameNamespace && backingFile != null && backingFile.equals(cacheFile)) {
            return;
        }

        if (!sameNamespace) {
            // Namespace changed (firmware, APK, schema, or process): discard stale entries.
            MEMORY.clear();
            dirty = false;
        }

        activeNamespace = safeNs;
        backingFile = cacheFile;

        if (cacheFile == null) {
            storageState = StorageState.MEMORY_ONLY;
            lastLoadStatus = "no_writable_storage";
            return;
        }

        if (cacheFile.isFile()) {
            loadFromDisk(cacheFile, safeNs, sameNamespace);
        } else {
            storageState = StorageState.PERSISTENT;
            lastLoadStatus = "new_file";
        }

        // If mappings were buffered while MEMORY_ONLY, persist them now.
        if (!MEMORY.isEmpty() && (dirty || !cacheFile.isFile())) {
            dirty = true;
            flushAsync();
        }
    }

    /** True ONLY when persistent backing storage is attached and namespace is valid. */
    static boolean isConfigured() {
        return isPersistentConfigured();
    }

    static boolean isPersistentConfigured() {
        return backingFile != null && !activeNamespace.isEmpty();
    }

    /** True whenever a valid namespace is active (even while buffering in MEMORY_ONLY mode). */
    static boolean isNamespaceActive() {
        return !activeNamespace.isEmpty();
    }

    static StorageState storageState() {
        return storageState;
    }

    static String backingFilePath() {
        File f = backingFile;
        return f == null ? "none" : f.getPath();
    }

    static String activeNamespace() {
        return activeNamespace;
    }

    static String lastLoadStatus() {
        return lastLoadStatus;
    }

    static String lastFlushStatus() {
        return lastFlushStatus;
    }

    static long hitCount() {
        return HIT_COUNT.get();
    }

    static long missCount() {
        return MISS_COUNT.get();
    }

    static long writeCount() {
        return WRITE_COUNT.get();
    }

    static long writeErrorCount() {
        return WRITE_ERROR_COUNT.get();
    }

    static String telemetrySummary() {
        return "state=" + storageState
                + " mem=" + MEMORY.size()
                + " hits=" + HIT_COUNT.get()
                + " misses=" + MISS_COUNT.get()
                + " writes=" + WRITE_COUNT.get()
                + " errs=" + WRITE_ERROR_COUNT.get()
                + " load=" + lastLoadStatus
                + " flush=" + lastFlushStatus;
    }

    static String get(String queryKey) {
        if (queryKey == null || queryKey.isEmpty()) return null;
        String val = MEMORY.get(queryKey);
        if (val != null) HIT_COUNT.incrementAndGet();
        else MISS_COUNT.incrementAndGet();
        return val;
    }

    static void put(String queryKey, String value) {
        if (queryKey == null || queryKey.isEmpty() || value == null) return;
        if (MEMORY.size() >= MAX_ENTRIES && !MEMORY.containsKey(queryKey)) return;
        String prev = MEMORY.put(queryKey, value);
        if (!value.equals(prev)) {
            dirty = true;
            if (isPersistentConfigured()) {
                flushAsync();
            }
        }
    }

    static void flushAsync() {
        if (!dirty || !isPersistentConfigured()) return;
        if (FLUSH_SCHEDULED.compareAndSet(false, true)) {
            try {
                IO_EXECUTOR.schedule(() -> {
                    FLUSH_SCHEDULED.set(false);
                    flush();
                }, FLUSH_DELAY_MS, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
                FLUSH_SCHEDULED.set(false);
            }
        }
    }

    static int size() {
        return MEMORY.size();
    }

    static synchronized boolean flush() {
        if (!dirty) {
            lastFlushStatus = "clean";
            return false;
        }
        if (backingFile == null || activeNamespace.isEmpty()) {
            lastFlushStatus = "no_backing_file";
            return false;
        }
        File target = backingFile;
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            WRITE_ERROR_COUNT.incrementAndGet();
            storageState = StorageState.READ_ONLY_ERROR;
            lastFlushStatus = "parent_unwritable";
            return false;
        }
        File tmp = new File(target.getPath() + ".tmp");
        try (BufferedWriter out = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8))) {
            out.write(exportSnapshotPayload());
            out.flush();
        } catch (IOException | SecurityException e) {
            tmp.delete();
            WRITE_ERROR_COUNT.incrementAndGet();
            storageState = StorageState.READ_ONLY_ERROR;
            lastFlushStatus = "write_io_error";
            return false;
        }
        if (target.exists() && !target.delete()) {
            tmp.delete();
            WRITE_ERROR_COUNT.incrementAndGet();
            storageState = StorageState.READ_ONLY_ERROR;
            lastFlushStatus = "replace_failed";
            return false;
        }
        boolean ok = tmp.renameTo(target);
        if (ok) {
            dirty = false;
            WRITE_COUNT.incrementAndGet();
            storageState = StorageState.PERSISTENT;
            lastFlushStatus = "ok:" + MEMORY.size();
        } else {
            tmp.delete();
            WRITE_ERROR_COUNT.incrementAndGet();
            storageState = StorageState.READ_ONLY_ERROR;
            lastFlushStatus = "rename_failed";
        }
        return ok;
    }

    /** Serializes current cache entries into a bounded, schema-validated payload for disk or IPC. */
    static String exportSnapshotPayload() {
        Base64.Encoder enc = Base64.getEncoder();
        StringBuilder sb = new StringBuilder();
        sb.append(HEADER_PREFIX).append(SCHEMA_VERSION).append('\t')
                .append(enc.encodeToString(activeNamespace.getBytes(StandardCharsets.UTF_8)))
                .append('\n');
        int count = 0;
        for (Map.Entry<String, String> entry : MEMORY.entrySet()) {
            if (count++ >= MAX_ENTRIES) break;
            sb.append(enc.encodeToString(entry.getKey().getBytes(StandardCharsets.UTF_8)))
                    .append('\t')
                    .append(enc.encodeToString(entry.getValue().getBytes(StandardCharsets.UTF_8)))
                    .append('\n');
        }
        return sb.toString();
    }

    /**
     * Validates and imports a bounded snapshot payload (companion IPC or precomputed mapping).
     * Returns number of entries imported, or -1 if header/schema/namespace invalid or corrupt.
     */
    static synchronized int importSnapshotPayload(String expectedNamespace, String payload, boolean preserveExisting) {
        if (expectedNamespace == null || expectedNamespace.isEmpty() || payload == null || payload.isEmpty()) {
            return -1;
        }
        Base64.Decoder dec = Base64.getDecoder();
        String[] lines = payload.split("\\r?\\n");
        if (lines.length == 0) return -1;
        String header = lines[0];
        String expectedPrefix = HEADER_PREFIX + SCHEMA_VERSION + "\t";
        if (!header.startsWith(expectedPrefix)) return -1;
        final String storedNs;
        try {
            storedNs = new String(
                    dec.decode(header.substring(expectedPrefix.length())),
                    StandardCharsets.UTF_8);
        } catch (IllegalArgumentException bad) {
            return -1;
        }
        if (!expectedNamespace.equals(storedNs)) return -1;

        Map<String, String> loaded = new LinkedHashMap<>();
        try {
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i];
                if (line.isEmpty()) continue;
                int tab = line.indexOf('\t');
                if (tab <= 0 || tab >= line.length() - 1) return -1;
                String k = new String(dec.decode(line.substring(0, tab)), StandardCharsets.UTF_8);
                String v = new String(dec.decode(line.substring(tab + 1)), StandardCharsets.UTF_8);
                if (loaded.size() < MAX_ENTRIES) {
                    loaded.put(k, v);
                }
            }
        } catch (IllegalArgumentException corrupt) {
            return -1;
        }

        int imported = 0;
        if (preserveExisting) {
            for (Map.Entry<String, String> e : loaded.entrySet()) {
                if (MEMORY.size() >= MAX_ENTRIES && !MEMORY.containsKey(e.getKey())) break;
                if (MEMORY.putIfAbsent(e.getKey(), e.getValue()) == null) imported++;
            }
        } else {
            MEMORY.clear();
            MEMORY.putAll(loaded);
            imported = loaded.size();
        }
        return imported;
    }

    private static void loadFromDisk(File file, String expectedNamespace, boolean preserveExisting) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                sb.append(line).append('\n');
            }
        } catch (IOException | SecurityException e) {
            file.delete();
            storageState = StorageState.CORRUPT_RECOVERED;
            lastLoadStatus = "io_error_deleted";
            return;
        }
        int imported = importSnapshotPayload(expectedNamespace, sb.toString(), preserveExisting);
        if (imported < 0) {
            // Schema, firmware, APK mismatch, or corrupt payload: discard stale cache cleanly.
            file.delete();
            storageState = StorageState.CORRUPT_RECOVERED;
            lastLoadStatus = "invalid_deleted";
            return;
        }
        storageState = StorageState.PERSISTENT;
        lastLoadStatus = "loaded:" + imported;
    }

    static String encodeToken(String s) {
        return Base64.getEncoder().encodeToString((s == null ? "" : s).getBytes(StandardCharsets.UTF_8));
    }

    static String decodeToken(String b64) {
        return new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
    }

    static synchronized void clearForTest() {
        MEMORY.clear();
        backingFile = null;
        activeNamespace = "";
        pendingPackageName = "";
        pendingProcessName = "";
        pendingVersionCode = 0L;
        pendingFingerprint = "";
        pendingApkSourcePath = "";
        dirty = false;
        storageState = StorageState.UNCONFIGURED;
        lastLoadStatus = "none";
        lastFlushStatus = "none";
        HIT_COUNT.set(0L);
        MISS_COUNT.set(0L);
        WRITE_COUNT.set(0L);
        WRITE_ERROR_COUNT.set(0L);
        FLUSH_SCHEDULED.set(false);
        RETRY_SCHEDULED.set(false);
    }

    static Map<String, String> snapshot() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(MEMORY));
    }

    private static String sanitize(String s) {
        return s == null ? "" : s.replace('|', '_').replace('\n', '_').replace('\t', '_');
    }
}
