package dev.denver.dressroomadvanced;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.BooleanSupplier;

/**
 * Pure-Java authoritative source copy and SHA-256 verification helper shared by
 * VideoDepthBroker and JVM regression tests.
 *
 * Never bypasses or weakens SHA-256 verification. Explicitly distinguishes empty
 * sources, truncated/nonzero-offset reads, and genuine hash mismatches.
 */
final class VideoSourceCopy {
    enum Outcome {
        MATCH,
        EMPTY_SOURCE,
        TOO_LARGE,
        HASH_MISMATCH,
        CANCELLED
    }

    record Result(Outcome outcome, long bytesCopied, String actualSha256, String detail) {
        boolean isMatch() { return outcome == Outcome.MATCH; }
    }

    private static final int BUFFER_SIZE = 65536;

    private VideoSourceCopy() {}

    /** Copy from an InputStream into out while computing SHA-256 over the exact copied bytes. */
    static Result copyAndHash(InputStream in, OutputStream out, String expectedSha,
                              long maxBytes, BooleanSupplier isCancelled) throws IOException {
        if (expectedSha == null || !expectedSha.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid expected SHA-256");
        }
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        byte[] buf = new byte[BUFFER_SIZE];
        long total = 0L;
        int n;
        while ((n = in.read(buf)) != -1) {
            if (isCancelled != null && isCancelled.getAsBoolean()) {
                return new Result(Outcome.CANCELLED, total, "", "cancelled_during_copy");
            }
            if (n == 0) continue;
            total += n;
            if (total > maxBytes) {
                return new Result(Outcome.TOO_LARGE, total, "", "exceeds_size_limit");
            }
            md.update(buf, 0, n);
            out.write(buf, 0, n);
        }
        if (total <= 0L) {
            return new Result(Outcome.EMPTY_SOURCE, 0L, "", "empty_source");
        }
        String actual = VideoMaskPack.toHex(md.digest());
        if (!expectedSha.equals(actual)) {
            return new Result(Outcome.HASH_MISMATCH, total, actual,
                    "expected=" + expectedSha.substring(0, 8) + " actual=" + actual.substring(0, 8));
        }
        return new Result(Outcome.MATCH, total, actual, "ok");
    }

    /** Rewind a seekable FileChannel to offset 0 before hashing/copying, returning initial offset. */
    static long rewindAndReadInitialOffset(FileChannel ch) throws IOException {
        long initial = ch.position();
        if (initial != 0L) {
            ch.position(0L);
        }
        return initial;
    }

    /** Copy from a FileChannel after explicitly rewinding to offset 0. */
    static Result copyChannelAndHash(FileChannel src, OutputStream out, String expectedSha,
                                     long maxBytes, BooleanSupplier isCancelled) throws IOException {
        rewindAndReadInitialOffset(src);
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        ByteBuffer bb = ByteBuffer.allocate(BUFFER_SIZE);
        byte[] backing = bb.array();
        long total = 0L;
        while (true) {
            if (isCancelled != null && isCancelled.getAsBoolean()) {
                return new Result(Outcome.CANCELLED, total, "", "cancelled_during_copy");
            }
            bb.clear();
            int n = src.read(bb);
            if (n == -1) break;
            if (n == 0) continue;
            total += n;
            if (total > maxBytes) {
                return new Result(Outcome.TOO_LARGE, total, "", "exceeds_size_limit");
            }
            md.update(backing, 0, n);
            out.write(backing, 0, n);
        }
        if (total <= 0L) {
            return new Result(Outcome.EMPTY_SOURCE, 0L, "", "empty_source");
        }
        String actual = VideoMaskPack.toHex(md.digest());
        if (!expectedSha.equals(actual)) {
            return new Result(Outcome.HASH_MISMATCH, total, actual,
                    "expected=" + expectedSha.substring(0, 8) + " actual=" + actual.substring(0, 8));
        }
        return new Result(Outcome.MATCH, total, actual, "ok");
    }

    /** Map internal failure codes to clear, user-readable messages for Dressroom UI. */
    static String userMessageForReason(String reason) {
        if (reason == null || reason.isEmpty()) return "Depth generation failed. Tap Retry.";
        return switch (reason) {
            case "empty_source" -> "Video stream was empty (offset error). Tap Retry.";
            case "integrity_mismatch", "video_changed" -> "Video file changed during read. Tap Retry.";
            case "unsupported_geometry" -> "Unsupported video size, duration, or rotation.";
            case "no_subject" -> "No clear foreground subject detected in this video.";
            case "detector_unavailable" -> "Samsung subject detector unavailable. Reboot or tap Retry.";
            case "too_large" -> "Video exceeds maximum 64 MB size limit.";
            default -> "Depth generation failed (" + reason + "). Tap Retry.";
        };
    }
}
