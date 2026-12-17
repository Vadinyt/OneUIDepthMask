package dev.denver.dressroomadvanced;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Pure-JVM regression suite for OneUIDepthMask v0.5.3 source integrity,
 * nonzero-offset/duplicated-channel rewind, empty/truncated rejection,
 * genuine SHA-256 mismatch rejection, and user-readable failure mapping.
 */
public final class V053SourceIntegrityTest {
    public static void main(String[] args) throws Exception {
        byte[] portraitFixture = buildSyntheticFixture(234, 416, 4096);
        String expectedSha = sha256(portraitFixture);

        testSeekableAtZero(portraitFixture, expectedSha);
        testSeekableAtNonzeroAndEofOffset(portraitFixture, expectedSha);
        testEmptySourceRejected(expectedSha);
        testTruncatedSourceRejected(portraitFixture, expectedSha);
        testGenuineMutationRejected(portraitFixture, expectedSha);
        testNonSeekableStreamCopyAndHash(portraitFixture, expectedSha);
        testOversizedSourceRejected(expectedSha);
        testCancelledCopyStopsEarly(portraitFixture, expectedSha);
        testFailureReasonMessages();

        System.out.println("V053SourceIntegrityTest: PASS (9/9 scenarios)");
    }

    private static void testSeekableAtZero(byte[] data, String sha) throws Exception {
        Path tmp = Files.createTempFile("v053-zero-", ".bin");
        try {
            Files.write(tmp, data);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.READ)) {
                assertEq(ch.position(), 0L, "initial offset 0");
                VideoSourceCopy.Result r = VideoSourceCopy.copyChannelAndHash(ch, out, sha, 64 * 1024 * 1024, () -> false);
                assertTrue(r.isMatch(), "MATCH at offset 0");
                assertEq(r.bytesCopied(), (long) data.length, "exact bytes copied");
                assertTrue(Arrays.equals(data, out.toByteArray()), "exact content preserved");
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Reproduces the exact v0.5.2 S23+ bug: metadata reader leaves shared FD at EOF / mid-file. */
    private static void testSeekableAtNonzeroAndEofOffset(byte[] data, String sha) throws Exception {
        Path tmp = Files.createTempFile("v053-offset-", ".bin");
        try {
            Files.write(tmp, data);
            // Mid-file offset
            ByteArrayOutputStream out1 = new ByteArrayOutputStream();
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.READ)) {
                ch.position(data.length / 2);
                VideoSourceCopy.Result r = VideoSourceCopy.copyChannelAndHash(ch, out1, sha, 64 * 1024 * 1024, () -> false);
                assertTrue(r.isMatch(), "rewound mid-file offset MATCHES");
                assertEq(r.bytesCopied(), (long) data.length, "full bytes copied after rewind");
            }
            // EOF offset (exact v0.5.2 regression!)
            ByteArrayOutputStream out2 = new ByteArrayOutputStream();
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.READ)) {
                ch.position(data.length); // simulates MediaMetadataRetriever reading to EOF
                VideoSourceCopy.Result r = VideoSourceCopy.copyChannelAndHash(ch, out2, sha, 64 * 1024 * 1024, () -> false);
                assertTrue(r.isMatch(), "rewound EOF offset MATCHES");
                assertEq(r.bytesCopied(), (long) data.length, "full bytes copied from EOF after rewind");
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void testEmptySourceRejected(String sha) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        VideoSourceCopy.Result r = VideoSourceCopy.copyAndHash(
                new ByteArrayInputStream(new byte[0]), out, sha, 64 * 1024 * 1024, () -> false);
        assertEq(r.outcome(), VideoSourceCopy.Outcome.EMPTY_SOURCE, "empty source rejected");
        assertEq(r.bytesCopied(), 0L, "0 bytes copied");
    }

    private static void testTruncatedSourceRejected(byte[] data, String sha) throws Exception {
        byte[] truncated = Arrays.copyOf(data, data.length - 128);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        VideoSourceCopy.Result r = VideoSourceCopy.copyAndHash(
                new ByteArrayInputStream(truncated), out, sha, 64 * 1024 * 1024, () -> false);
        assertEq(r.outcome(), VideoSourceCopy.Outcome.HASH_MISMATCH, "truncated source rejected as HASH_MISMATCH");
        assertEq(r.bytesCopied(), (long) truncated.length, "truncated length recorded");
    }

    private static void testGenuineMutationRejected(byte[] data, String sha) throws Exception {
        byte[] mutated = data.clone();
        mutated[42] ^= 0x55;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        VideoSourceCopy.Result r = VideoSourceCopy.copyAndHash(
                new ByteArrayInputStream(mutated), out, sha, 64 * 1024 * 1024, () -> false);
        assertEq(r.outcome(), VideoSourceCopy.Outcome.HASH_MISMATCH, "mutated source rejected");
        assertTrue(!r.actualSha256().equals(sha), "actual hash differs");
    }

    private static void testNonSeekableStreamCopyAndHash(byte[] data, String sha) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        VideoSourceCopy.Result r = VideoSourceCopy.copyAndHash(
                new ByteArrayInputStream(data), out, sha, 64 * 1024 * 1024, () -> false);
        assertTrue(r.isMatch(), "non-seekable stream MATCHES");
        assertTrue(Arrays.equals(data, out.toByteArray()), "non-seekable content preserved");
    }

    private static void testOversizedSourceRejected(String sha) throws Exception {
        byte[] data = new byte[1024];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        VideoSourceCopy.Result r = VideoSourceCopy.copyAndHash(
                new ByteArrayInputStream(data), out, sha, 512, () -> false);
        assertEq(r.outcome(), VideoSourceCopy.Outcome.TOO_LARGE, "oversized source rejected");
    }

    private static void testCancelledCopyStopsEarly(byte[] data, String sha) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        VideoSourceCopy.Result r = VideoSourceCopy.copyAndHash(
                new ByteArrayInputStream(data), out, sha, 64 * 1024 * 1024, () -> true);
        assertEq(r.outcome(), VideoSourceCopy.Outcome.CANCELLED, "cancelled copy stops cleanly");
    }

    private static void testFailureReasonMessages() {
        assertTrue(VideoSourceCopy.userMessageForReason("empty_source").contains("empty"), "empty message");
        assertTrue(VideoSourceCopy.userMessageForReason("integrity_mismatch").contains("changed"), "mismatch message");
        assertTrue(VideoSourceCopy.userMessageForReason("no_subject").contains("foreground subject"), "no_subject message");
        assertTrue(VideoSourceCopy.userMessageForReason("unsupported_geometry").contains("size"), "geometry message");
    }

    private static byte[] buildSyntheticFixture(int w, int h, int len) {
        byte[] out = new byte[len];
        byte[] header = ("SYNTH_PORTRAIT_" + w + "x" + h + "_").getBytes(StandardCharsets.UTF_8);
        System.arraycopy(header, 0, out, 0, header.length);
        for (int i = header.length; i < len; i++) out[i] = (byte) ((i * 31) & 0xff);
        return out;
    }

    private static String sha256(byte[] data) throws Exception {
        return VideoMaskPack.toHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static void assertTrue(boolean ok, String msg) {
        if (!ok) throw new AssertionError("FAIL: " + msg);
    }

    private static void assertEq(Object actual, Object expected, String msg) {
        if (!java.util.Objects.equals(actual, expected)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }
}
