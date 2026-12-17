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

/**
 * Process-local + persistent validated signature mapping cache.
 *
 * Stores ONLY immutable string-level metadata keyed by:
 *   (mappingSchemaVersion, packageVersion, buildFingerprint, apkPath/size/lastModified, queryKey)
 *
 * Never persists live Class, Method, Field, or ClassLoader objects across processes.
 * Corrupt or stale entries are discarded automatically and trigger clean rediscovery.
 */
final class DexMappingCache {
    static final int SCHEMA_VERSION = 2;
    private static final int MAX_ENTRIES = 1024;
    private static final String HEADER_PREFIX = "ONEUIDM_DEXMAP_V";
    private static final long FLUSH_DELAY_MS = 1_500L;

    private static final ConcurrentHashMap<String, String> MEMORY = new ConcurrentHashMap<>();
    private static final AtomicBoolean FLUSH_SCHEDULED = new AtomicBoolean(false);
    private static final ScheduledExecutorService FLUSHER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "OneUI-dexcache-io");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private static volatile File backingFile;
    private static volatile String activeNamespace = "";
    private static volatile boolean dirty;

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
     * Resolves a writable cache file for the current process without blocking startup on IPC.
     * Prefers app data cache dir if known; returns null cleanly on host JVM or restricted envs.
     */
    static File defaultCacheFile(String packageName, String processName) {
        if (packageName == null || packageName.isEmpty()) return null;
        String safeProc = sanitize(processName == null ? packageName : processName).replace(':', '_');
        String name = "oneuidm_dexmap_v" + SCHEMA_VERSION + "_" + safeProc + ".cache";
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app != null) {
                File cacheDir = (File) app.getClass().getMethod("getCacheDir").invoke(app);
                if (cacheDir != null) return new File(cacheDir, name);
            }
        } catch (Throwable ignored) {}
        File fallbackDir = new File("/data/user/0/" + packageName + "/cache");
        if (fallbackDir.isDirectory() && fallbackDir.canWrite()) {
            return new File(fallbackDir, name);
        }
        return null;
    }

    static void ensureConfigured(
            String packageName,
            String processName,
            long versionCode,
            String buildFingerprint,
            String apkSourcePath) {
        File cacheFile = defaultCacheFile(packageName, processName);
        String dexId = apkSourcePath == null ? "none" : fileIdentity(new File(apkSourcePath));
        String ns = buildNamespace(packageName, versionCode, buildFingerprint, dexId);
        configure(cacheFile, ns);
    }

    static synchronized void configure(File cacheFile, String namespace) {
        String safeNs = namespace == null ? "" : namespace;
        if (backingFile != null && backingFile.equals(cacheFile) && activeNamespace.equals(safeNs)) {
            return;
        }
        backingFile = cacheFile;
        activeNamespace = safeNs;
        MEMORY.clear();
        dirty = false;
        if (cacheFile != null && cacheFile.isFile()) {
            loadFromDisk(cacheFile, safeNs);
        }
    }

    static boolean isConfigured() {
        return !activeNamespace.isEmpty();
    }

    static String activeNamespace() {
        return activeNamespace;
    }

    static String get(String queryKey) {
        if (queryKey == null || queryKey.isEmpty()) return null;
        return MEMORY.get(queryKey);
    }

    static void put(String queryKey, String value) {
        if (queryKey == null || queryKey.isEmpty() || value == null) return;
        if (MEMORY.size() >= MAX_ENTRIES) return;
        String prev = MEMORY.put(queryKey, value);
        if (!value.equals(prev)) {
            dirty = true;
            flushAsync();
        }
    }

    static void flushAsync() {
        if (!dirty || backingFile == null || activeNamespace.isEmpty()) return;
        if (FLUSH_SCHEDULED.compareAndSet(false, true)) {
            try {
                FLUSHER.schedule(() -> {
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
        if (!dirty || backingFile == null || activeNamespace.isEmpty()) return false;
        File target = backingFile;
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) return false;
        File tmp = new File(target.getPath() + ".tmp");
        Base64.Encoder enc = Base64.getEncoder();
        try (BufferedWriter out = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8))) {
            out.write(HEADER_PREFIX + SCHEMA_VERSION + "\t"
                    + enc.encodeToString(activeNamespace.getBytes(StandardCharsets.UTF_8)));
            out.newLine();
            for (Map.Entry<String, String> entry : MEMORY.entrySet()) {
                out.write(enc.encodeToString(entry.getKey().getBytes(StandardCharsets.UTF_8)));
                out.write('\t');
                out.write(enc.encodeToString(entry.getValue().getBytes(StandardCharsets.UTF_8)));
                out.newLine();
            }
            out.flush();
        } catch (IOException ignored) {
            tmp.delete();
            return false;
        }
        if (target.exists() && !target.delete()) {
            tmp.delete();
            return false;
        }
        boolean ok = tmp.renameTo(target);
        if (ok) dirty = false;
        else tmp.delete();
        return ok;
    }

    private static void loadFromDisk(File file, String expectedNamespace) {
        Base64.Decoder dec = Base64.getDecoder();
        Map<String, String> loaded = new LinkedHashMap<>();
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String header = in.readLine();
            String expectedPrefix = HEADER_PREFIX + SCHEMA_VERSION + "\t";
            if (header == null || !header.startsWith(expectedPrefix)) {
                file.delete();
                return;
            }
            String storedNs = new String(
                    dec.decode(header.substring(expectedPrefix.length())),
                    StandardCharsets.UTF_8);
            if (!expectedNamespace.equals(storedNs)) {
                // Firmware, APK, or module schema changed: discard stale cache.
                file.delete();
                return;
            }
            String line;
            while ((line = in.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab <= 0 || tab >= line.length() - 1) continue;
                String k = new String(dec.decode(line.substring(0, tab)), StandardCharsets.UTF_8);
                String v = new String(dec.decode(line.substring(tab + 1)), StandardCharsets.UTF_8);
                if (loaded.size() < MAX_ENTRIES) {
                    loaded.put(k, v);
                }
            }
        } catch (IOException | IllegalArgumentException corrupt) {
            file.delete();
            return;
        }
        MEMORY.putAll(loaded);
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
        dirty = false;
        FLUSH_SCHEDULED.set(false);
    }

    static Map<String, String> snapshot() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(MEMORY));
    }

    private static String sanitize(String s) {
        return s == null ? "" : s.replace('|', '_').replace('\n', '_').replace('\t', '_');
    }
}
