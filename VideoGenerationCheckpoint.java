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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Atomic resumable checkpoint store for interrupted video depth generation (v0.5.9).
 *
 * Keyed by source SHA-256, detector configuration, processing geometry, timeline identity,
 * mask format, and algorithm version. Corrupt or mismatched checkpoints are deleted cleanly
 * and never activate incomplete or unconfirmed wallpaper selections.
 */
final class VideoGenerationCheckpoint {
    static final int SCHEMA_VERSION = 1;
    private static final String HEADER = "ONEUIDM_VIDCKPT_V" + SCHEMA_VERSION;

    private static final byte[] PNG_SIG = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };

    enum StopReason {
        EXPLICIT_CANCEL,
        VIDEO_REPLACED,
        EDITOR_CLOSED,
        CONFIRMED_BACKGROUND,
        PROCESS_DEATH,
        THERMAL_INTERRUPT;

        boolean shouldPreserveCheckpoint() {
            return this == EDITOR_CLOSED
                    || this == CONFIRMED_BACKGROUND
                    || this == PROCESS_DEATH
                    || this == THERMAL_INTERRUPT;
        }
    }

    static StopReason stopReasonFromCancelReason(String reason) {
        if (reason == null || reason.isEmpty()) return StopReason.EXPLICIT_CANCEL;
        switch (reason) {
            case "editor_exit_uncommitted":
            case "editor_closed":
                return StopReason.EDITOR_CLOSED;
            case "confirmed_background":
                return StopReason.CONFIRMED_BACKGROUND;
            case "process_death":
                return StopReason.PROCESS_DEATH;
            case "thermal_interrupt":
                return StopReason.THERMAL_INTERRUPT;
            case "superseded":
            case "video_replaced":
                return StopReason.VIDEO_REPLACED;
            case "cancelled":
            case "disabled":
            case "retry":
            default:
                return StopReason.EXPLICIT_CANCEL;
        }
    }

    /**
     * Pure-JVM validation of a recovered RGBA PNG checkpoint mask header.
     * Verifies PNG signature, IHDR length/type, exact dimensions, 8-bit RGBA format, and size bounds.
     */
    static boolean isValidMaskPngHeader(byte[] png, int expectedW, int expectedH, int maxBytes) {
        if (png == null || png.length < 33 || png.length > maxBytes) return false;
        for (int i = 0; i < PNG_SIG.length; i++) {
            if (png[i] != PNG_SIG[i]) return false;
        }
        // IHDR chunk length must be 13 and type must be "IHDR".
        int ihdrLen = readIntBE(png, 8);
        if (ihdrLen != 13) return false;
        if (png[12] != 'I' || png[13] != 'H' || png[14] != 'D' || png[15] != 'R') return false;
        int w = readIntBE(png, 16);
        int h = readIntBE(png, 20);
        if (expectedW > 0 && w != expectedW) return false;
        if (expectedH > 0 && h != expectedH) return false;
        if (w <= 0 || h <= 0) return false;
        int bitDepth = png[24] & 0xFF;
        int colorType = png[25] & 0xFF;
        return bitDepth == 8 && colorType == 6;
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    static final class Key {
        final String sourceSha256;
        final String detectorConfig;
        final int width;
        final int height;
        final int maskWidth;
        final int maskHeight;
        final String timelineHash;
        final String algorithmVersion;

        Key(
                String sourceSha256,
                String detectorConfig,
                int width,
                int height,
                int maskWidth,
                int maskHeight,
                String timelineHash,
                String algorithmVersion) {
            this.sourceSha256 = safe(sourceSha256);
            this.detectorConfig = safe(detectorConfig);
            this.width = width;
            this.height = height;
            this.maskWidth = maskWidth;
            this.maskHeight = maskHeight;
            this.timelineHash = safe(timelineHash);
            this.algorithmVersion = safe(algorithmVersion);
        }

        String serialize() {
            return sourceSha256 + "|" + detectorConfig + "|" + width + "x" + height
                    + "|" + maskWidth + "x" + maskHeight + "|" + timelineHash + "|" + algorithmVersion;
        }

        private static String safe(String s) {
            return s == null ? "" : s.replace('|', '_').replace('\n', '_').replace('\t', '_');
        }
    }

    static final class Snapshot {
        final Key key;
        final int detections;
        final int reused;
        final int propagated;
        final int keyframes;
        final boolean firstPreviewWritten;
        final Map<Long, Integer> completedFrames; // ptsUs -> unique mask index

        Snapshot(
                Key key,
                int detections,
                int reused,
                int propagated,
                int keyframes,
                boolean firstPreviewWritten,
                Map<Long, Integer> completedFrames) {
            this.key = key;
            this.detections = detections;
            this.reused = reused;
            this.propagated = propagated;
            this.keyframes = keyframes;
            this.firstPreviewWritten = firstPreviewWritten;
            this.completedFrames = Collections.unmodifiableMap(new LinkedHashMap<>(completedFrames));
        }

        int completedCount() {
            return completedFrames.size();
        }
    }

    private VideoGenerationCheckpoint() {}

    static boolean shouldSave(int completedFrames) {
        return completedFrames > 0 && completedFrames % 12 == 0;
    }

    static boolean save(File target, Snapshot snapshot) {
        if (target == null || snapshot == null) return false;
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) return false;
        File tmp = new File(target.getPath() + ".tmp");
        try (BufferedWriter out = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8))) {
            out.write(HEADER);
            out.newLine();
            out.write("key\t" + snapshot.key.serialize());
            out.newLine();
            out.write("stats\t" + snapshot.detections
                    + "\t" + snapshot.reused
                    + "\t" + snapshot.propagated
                    + "\t" + snapshot.keyframes
                    + "\t" + snapshot.firstPreviewWritten);
            out.newLine();
            for (Map.Entry<Long, Integer> e : snapshot.completedFrames.entrySet()) {
                out.write("f\t" + e.getKey() + "\t" + e.getValue());
                out.newLine();
            }
            out.flush();
        } catch (IOException | SecurityException e) {
            tmp.delete();
            return false;
        }
        try {
            java.nio.file.Files.move(tmp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            // Keep the previous checkpoint intact on filesystems without atomic replacement.
            tmp.delete();
            return false;
        } catch (IOException | SecurityException failure) {
            tmp.delete();
            return false;
        }
    }

    static Snapshot load(File target, Key expectedKey) {
        if (target == null || !target.isFile() || expectedKey == null) return null;
        String expected = expectedKey.serialize();
        int detections = 0, reused = 0, propagated = 0, keyframes = 0;
        boolean firstPreview = false;
        boolean keyMatched = false;
        Map<Long, Integer> frames = new LinkedHashMap<>();

        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(new FileInputStream(target), StandardCharsets.UTF_8))) {
            String header = in.readLine();
            if (!HEADER.equals(header)) {
                throw new IOException("Invalid or incompatible checkpoint");
            }
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] parts = line.split("\t");
                if ("key".equals(parts[0]) && parts.length == 2) {
                    if (!expected.equals(parts[1])) {
                        throw new IOException("Invalid or incompatible checkpoint");
                    }
                    keyMatched = true;
                } else if ("stats".equals(parts[0]) && parts.length == 6) {
                    detections = Integer.parseInt(parts[1]);
                    reused = Integer.parseInt(parts[2]);
                    propagated = Integer.parseInt(parts[3]);
                    keyframes = Integer.parseInt(parts[4]);
                    firstPreview = Boolean.parseBoolean(parts[5]);
                } else if ("f".equals(parts[0]) && parts.length == 3) {
                    long pts = Long.parseLong(parts[1]);
                    int idx = Integer.parseInt(parts[2]);
                    if (pts < 0L || idx < 0) {
                        throw new IOException("Invalid or incompatible checkpoint");
                    }
                    frames.put(pts, idx);
                } else {
                    throw new IOException("Invalid or incompatible checkpoint");
                }
            }
        } catch (IOException | RuntimeException corrupt) {
            target.delete();
            return null;
        }
        if (!keyMatched) {
            target.delete();
            return null;
        }
        return new Snapshot(expectedKey, detections, reused, propagated, keyframes, firstPreview, frames);
    }

    static boolean handleStop(File target, StopReason reason) {
        if (target == null || reason == null) return false;
        if (!reason.shouldPreserveCheckpoint()) {
            return !target.exists() || target.delete();
        }
        return target.isFile();
    }

    static void clear(File target) {
        if (target != null && target.exists()) target.delete();
        if (target != null) {
            File tmp = new File(target.getPath() + ".tmp");
            if (tmp.exists()) tmp.delete();
        }
    }

    static String computeTimelineHash(Iterable<Long> ptsList) {
        long h = 1125899906842597L;
        int count = 0;
        for (long pts : ptsList) {
            h = 31L * h + pts;
            count++;
        }
        return count + ":" + Long.toHexString(h);
    }
}
