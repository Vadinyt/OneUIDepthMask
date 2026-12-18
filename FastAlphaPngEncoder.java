package dev.denver.dressroomadvanced;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Pure-Java fast lossless 8-bit RGBA PNG encoder (colorType=6, filter=0, Deflater.BEST_SPEED).
 *
 * Designed for video depth alpha masks where Android's Skia Bitmap.compress(PNG, 100) spends
 * ~24 ms/frame evaluating PNG filters at zlib level 6. This encoder writes spec-compliant RGBA
 * PNG bytes directly from ARGB_8888 int[] pixels with reusable scanline and deflate buffers.
 *
 * Zero Android dependencies so it is directly benchmarked and verified on host JVM with ImageIO.
 */
final class FastAlphaPngEncoder {
    private static final byte[] PNG_SIGNATURE = {
        (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };
    private static final byte[] IHDR_TYPE = {'I', 'H', 'D', 'R'};
    private static final byte[] IDAT_TYPE = {'I', 'D', 'A', 'T'};
    private static final byte[] IEND_TYPE = {'I', 'E', 'N', 'D'};

    private final Deflater deflater;
    private final CRC32 crc = new CRC32();
    private final byte[] deflateBuf = new byte[16384];
    private final byte[] ihdrData = new byte[13];
    private final ByteArrayOutputStream idatOut = new ByteArrayOutputStream(16384);
    private final ByteArrayOutputStream pngOut = new ByteArrayOutputStream(16384);
    private byte[] rowBuf = new byte[0];

    FastAlphaPngEncoder() {
        this(Deflater.BEST_SPEED);
    }

    FastAlphaPngEncoder(int compressionLevel) {
        this.deflater = new Deflater(compressionLevel);
    }

    /** Encodes ARGB_8888 pixels into a valid lossless 8-bit RGBA PNG (colorType=6). */
    byte[] encodeRgba(int[] argbPixels, int width, int height) throws IOException {
        if (argbPixels == null || width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Invalid image dimensions");
        }
        long expected = (long) width * height;
        if (expected > argbPixels.length) {
            throw new IllegalArgumentException("Pixel buffer too small");
        }

        int stride = 1 + width * 4;
        if (rowBuf.length < stride) {
            rowBuf = new byte[stride];
        }

        idatOut.reset();
        deflater.reset();
        rowBuf[0] = 0; // Filter type 0 (None)

        for (int y = 0; y < height; y++) {
            int rowStart = y * width;
            int outIdx = 1;
            for (int x = 0; x < width; x++) {
                int argb = argbPixels[rowStart + x];
                rowBuf[outIdx++] = (byte) ((argb >>> 16) & 0xFF); // R
                rowBuf[outIdx++] = (byte) ((argb >>> 8) & 0xFF);  // G
                rowBuf[outIdx++] = (byte) (argb & 0xFF);          // B
                rowBuf[outIdx++] = (byte) ((argb >>> 24) & 0xFF); // A
            }
            deflater.setInput(rowBuf, 0, stride);
            while (!deflater.needsInput()) {
                int count = deflater.deflate(deflateBuf);
                if (count > 0) idatOut.write(deflateBuf, 0, count);
            }
        }
        deflater.finish();
        while (!deflater.finished()) {
            int count = deflater.deflate(deflateBuf);
            if (count > 0) idatOut.write(deflateBuf, 0, count);
        }

        pngOut.reset();
        pngOut.write(PNG_SIGNATURE);

        writeInt(ihdrData, 0, width);
        writeInt(ihdrData, 4, height);
        ihdrData[8] = 8; // bit depth
        ihdrData[9] = 6; // color type RGBA
        ihdrData[10] = 0; // compression method
        ihdrData[11] = 0; // filter method
        ihdrData[12] = 0; // interlace method
        writeChunk(pngOut, IHDR_TYPE, ihdrData, 13);

        byte[] idat = idatOut.toByteArray();
        writeChunk(pngOut, IDAT_TYPE, idat, idat.length);
        writeChunk(pngOut, IEND_TYPE, null, 0);
        return pngOut.toByteArray();
    }

    void close() {
        deflater.end();
    }

    private void writeChunk(ByteArrayOutputStream out, byte[] type, byte[] data, int len) {
        writeIntToStream(out, len);
        out.write(type, 0, 4);
        crc.reset();
        crc.update(type, 0, 4);
        if (len > 0) {
            out.write(data, 0, len);
            crc.update(data, 0, len);
        }
        writeIntToStream(out, (int) crc.getValue());
    }

    private static void writeInt(byte[] dst, int offset, int v) {
        dst[offset] = (byte) (v >>> 24);
        dst[offset + 1] = (byte) (v >>> 16);
        dst[offset + 2] = (byte) (v >>> 8);
        dst[offset + 3] = (byte) v;
    }

    private static void writeIntToStream(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }
}
