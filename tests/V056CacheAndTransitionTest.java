package dev.denver.dressroomadvanced;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Host JVM verification suite for OneUIDepthMask v0.5.6:
 * - Never reports persistent storage configured when backingFile is null
 * - Late storage attachment preserves mappings buffered in MEMORY_ONLY mode
 * - Unwritable/read-only path reports observable write error without throwing
 * - Process recreation recovery loads persisted v2 mappings
 * - Corrupt cache recovery deletes corrupt file and transitions cleanly
 * - Firmware invalidation discards stale S916BXXUAGZIF entries
 * - Bounded companion snapshot payload export/import validates namespace & schema
 * - StartupProfiler tracks activity create telemetry and defaults diagnostic flags enabled
 */
public final class V056CacheAndTransitionTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) throws Exception {
        testNullBackingFileNotConfigured();
        testLateAttachPreservesMemoryEntries();
        testUnwritablePathObservableError();
        testProcessRecreationRecovery();
        testCorruptFileRecovery();
        testFirmwareInvalidation();
        testCompanionSnapshotValidation();
        testProfilerAndDefaultFlags();
        System.out.println("V056CacheAndTransitionTest: PASS (" + passed + "/8 scenarios)");
    }

    private static void testNullBackingFileNotConfigured() {
        DexMappingCache.clearForTest();
        String ns = DexMappingCache.buildNamespace(
                "com.samsung.android.app.dressroom",
                296050L,
                "samsung/dm2qxxx/dm2q:17/S916BXXUAGZIF",
                "/system/priv-app/DressRoom.apk#123#456");
        DexMappingCache.configure(null, ns);
        check(!DexMappingCache.isConfigured(), "isConfigured() must be false when backingFile is null");
        check(!DexMappingCache.isPersistentConfigured(), "isPersistentConfigured() must be false when backingFile is null");
        check(DexMappingCache.isNamespaceActive(), "isNamespaceActive() must be true for memory buffering");
        check(DexMappingCache.storageState() == DexMappingCache.StorageState.MEMORY_ONLY,
                "storageState must be MEMORY_ONLY");
        DexMappingCache.put("k1", "v1");
        check("v1".equals(DexMappingCache.get("k1")), "MEMORY_ONLY must still serve in-memory entries");
        check(!DexMappingCache.flush(), "flush() must return false without backing file");
        check("no_backing_file".equals(DexMappingCache.lastFlushStatus()),
                "lastFlushStatus must report no_backing_file");
        passed++;
    }

    private static void testLateAttachPreservesMemoryEntries() throws Exception {
        DexMappingCache.clearForTest();
        Path dir = Files.createTempDirectory("oneuidm-v056-late");
        File cacheFile = dir.resolve("dressroom.cache").toFile();
        String ns = DexMappingCache.buildNamespace(
                "com.samsung.android.app.dressroom", 296050L, "S916BXXUAGZIF", "apk#1#2");

        // Pre-seed disk file with an older entry + shared key
        DexMappingCache.configure(cacheFile, ns);
        DexMappingCache.put("diskOnly", "fromDisk");
        DexMappingCache.put("shared", "oldDisk");
        check(DexMappingCache.flush(), "seed flush must succeed");

        // Simulate cold process where backingFile is initially null
        DexMappingCache.clearForTest();
        DexMappingCache.configure(null, ns);
        DexMappingCache.put("memOnly", "fromEarlyMemory");
        DexMappingCache.put("shared", "freshMemory");
        check(!DexMappingCache.isPersistentConfigured(), "not yet persistent");

        // Late storage attachment on same namespace must preserve early memory entries
        DexMappingCache.configure(cacheFile, ns);
        check(DexMappingCache.isPersistentConfigured(), "persistent after late attach");
        check("fromEarlyMemory".equals(DexMappingCache.get("memOnly")), "early memory entry preserved");
        check("freshMemory".equals(DexMappingCache.get("shared")), "fresher memory entry preserved over disk");
        check("fromDisk".equals(DexMappingCache.get("diskOnly")), "disk-only entry merged");
        check(DexMappingCache.flush(), "flush after late attach succeeds");

        Files.deleteIfExists(cacheFile.toPath());
        Files.deleteIfExists(dir);
        passed++;
    }

    private static void testUnwritablePathObservableError() throws Exception {
        DexMappingCache.clearForTest();
        Path dir = Files.createTempDirectory("oneuidm-v056-ro");
        // Use a regular file as a fake "parent directory" so mkdirs/open fails deterministically
        File blocker = dir.resolve("not_a_dir").toFile();
        Files.writeString(blocker.toPath(), "x", StandardCharsets.UTF_8);
        File badTarget = new File(blocker, "cache.bin");
        String ns = DexMappingCache.buildNamespace("com.samsung.android.app.dressroom", 1L, "FW", "apk#1#1");

        DexMappingCache.configure(badTarget, ns);
        DexMappingCache.put("k", "v");
        boolean ok = DexMappingCache.flush();
        check(!ok, "flush to unwritable path must return false");
        check(DexMappingCache.writeErrorCount() == 1L, "writeErrorCount must increment");
        check(DexMappingCache.storageState() == DexMappingCache.StorageState.READ_ONLY_ERROR,
                "storageState must reflect READ_ONLY_ERROR");

        Files.deleteIfExists(blocker.toPath());
        Files.deleteIfExists(dir);
        passed++;
    }

    private static void testProcessRecreationRecovery() throws Exception {
        DexMappingCache.clearForTest();
        Path dir = Files.createTempDirectory("oneuidm-v056-recreate");
        File cacheFile = dir.resolve("recreate.cache").toFile();
        String ns = DexMappingCache.buildNamespace("com.android.systemui", 37L, "S916BXXUAGZIF", "sysui#9#9");

        DexMappingCache.configure(cacheFile, ns);
        DexMappingCache.put("sig:clock", "bodyPayload");
        check(DexMappingCache.flush(), "initial flush succeeds");
        check(DexMappingCache.writeCount() == 1L, "writeCount increments");

        // Fresh process recreation
        DexMappingCache.clearForTest();
        DexMappingCache.configure(cacheFile, ns);
        check(DexMappingCache.isPersistentConfigured(), "persistent after recreation");
        check("bodyPayload".equals(DexMappingCache.get("sig:clock")), "mapping recovered across recreation");
        check(DexMappingCache.hitCount() == 1L, "hitCount recorded");
        check(DexMappingCache.lastLoadStatus().startsWith("loaded:1"), "load status reports imported count");

        Files.deleteIfExists(cacheFile.toPath());
        Files.deleteIfExists(dir);
        passed++;
    }

    private static void testCorruptFileRecovery() throws Exception {
        DexMappingCache.clearForTest();
        Path dir = Files.createTempDirectory("oneuidm-v056-corrupt");
        File cacheFile = dir.resolve("corrupt.cache").toFile();
        Files.writeString(cacheFile.toPath(), "CORRUPT_GARBAGE!!!\nnot_base64", StandardCharsets.UTF_8);
        String ns = DexMappingCache.buildNamespace("com.samsung.android.app.dressroom", 1L, "S916BXXUAGZIF", "apk#1#1");

        DexMappingCache.configure(cacheFile, ns);
        check(DexMappingCache.storageState() == DexMappingCache.StorageState.CORRUPT_RECOVERED,
                "corrupt file transitions to CORRUPT_RECOVERED");
        check(!cacheFile.exists(), "corrupt file deleted cleanly");
        check(DexMappingCache.size() == 0, "no corrupt entries loaded");

        DexMappingCache.put("fresh", "ok");
        check(DexMappingCache.flush(), "rewrite after corruption succeeds");
        check(cacheFile.exists(), "recreated file exists");

        Files.deleteIfExists(cacheFile.toPath());
        Files.deleteIfExists(dir);
        passed++;
    }

    private static void testFirmwareInvalidation() throws Exception {
        DexMappingCache.clearForTest();
        Path dir = Files.createTempDirectory("oneuidm-v056-fw");
        File cacheFile = dir.resolve("fw.cache").toFile();
        String nsOld = DexMappingCache.buildNamespace("com.samsung.android.app.dressroom", 1L, "S916BXXUAGZIF", "apk#1#1");
        String nsNew = DexMappingCache.buildNamespace("com.samsung.android.app.dressroom", 1L, "S916BXXUAGZIG", "apk#1#1");

        DexMappingCache.configure(cacheFile, nsOld);
        DexMappingCache.put("sig:blur", "oldFwBody");
        check(DexMappingCache.flush(), "old fw flush succeeds");

        DexMappingCache.clearForTest();
        DexMappingCache.configure(cacheFile, nsNew);
        check(DexMappingCache.get("sig:blur") == null, "stale firmware mapping must be discarded");
        check(DexMappingCache.storageState() == DexMappingCache.StorageState.CORRUPT_RECOVERED,
                "invalidated file removed cleanly");
        check(!cacheFile.exists(), "stale cache file deleted");

        Files.deleteIfExists(dir);
        passed++;
    }

    private static void testCompanionSnapshotValidation() {
        DexMappingCache.clearForTest();
        String ns = DexMappingCache.buildNamespace("com.samsung.android.app.dressroom", 1L, "S916BXXUAGZIF", "apk#1#1");
        String otherNs = DexMappingCache.buildNamespace("com.samsung.android.app.dressroom", 1L, "OTHER_FW", "apk#1#1");
        DexMappingCache.configure(null, ns);
        DexMappingCache.put("a", "1");
        DexMappingCache.put("b", "2");
        String payload = DexMappingCache.exportSnapshotPayload();

        DexMappingCache.clearForTest();
        check(DexMappingCache.importSnapshotPayload(otherNs, payload, false) == -1,
                "mismatched namespace payload must be rejected");
        check(DexMappingCache.importSnapshotPayload(ns, "BAD_HEADER\t123", false) == -1,
                "bad header payload must be rejected");
        int count = DexMappingCache.importSnapshotPayload(ns, payload, false);
        check(count == 2, "valid payload imports 2 entries");
        check("1".equals(DexMappingCache.get("a")) && "2".equals(DexMappingCache.get("b")),
                "imported values match");
        passed++;
    }

    private static void testProfilerAndDefaultFlags() {
        StartupProfiler.resetForTest();
        StartupProfiler.setEnabled(false);
        StartupProfiler.activityCreateEnd("EditMainActivity", 42_000_000L, 12_000_000L);
        check(StartupProfiler.lastActivityCreateNanos() == 42_000_000L, "activityCreateEnd records elapsedNs");
        check(!StartupProfiler.isHookGroupDisabled("disable_clock_hooks"), "disable_clock_hooks defaults false");
        check(!StartupProfiler.isHookGroupDisabled("disable_blur_hooks"), "disable_blur_hooks defaults false");
        check(!StartupProfiler.isHookGroupDisabled("disable_widget_hooks"), "disable_widget_hooks defaults false");
        check(!StartupProfiler.isHookGroupDisabled("disable_video_depth"), "disable_video_depth defaults false");
        check(!StartupProfiler.isHookGroupDisabled("disable_all_hooks"), "disable_all_hooks defaults false");
        StartupProfiler.setEnabled(true);
        passed++;
    }
}
