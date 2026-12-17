package dev.denver.dressroomadvanced;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.List;

/**
 * Sequential hardware-preferred MediaExtractor + MediaCodec frame extractor (v0.5.9).
 *
 * Performs a single forward decode pass instead of repeated random-access MediaMetadataRetriever
 * keyframe seeks. Preserves exact presentation timestamps, crop rectangles, plane strides,
 * rotation, and geometry while exposing decoder metadata for VIDEO_GEN_BENCH.
 *
 * Enforces:
 * - Absolute PTS tolerance and strict one-to-one target ownership (never assigns wrong frames)
 * - Decoder-only elapsed timing and timeout (consumer segmentation/encoding time excluded)
 * - Strict completeness (returns true ONLY when every target timestamp was matched)
 * - Safe resource cleanup on cancel, error, or timeout so caller can fall back cleanly.
 */
final class VideoSequentialDecoder implements AutoCloseable {
    static final long MAX_DECODE_WALL_MS = VideoSequentialTiming.MAX_DECODE_WALL_MS;
    static final long PTS_TOLERANCE_US = VideoSequentialTiming.PTS_TOLERANCE_US;

    interface FrameConsumer {
        void onFrame(long targetPtsUs, Bitmap frame) throws Exception;
    }

    interface CancelCheck {
        boolean isCancelled();
    }

    // Pure-JVM matcher and decoder-only clock live in VideoSequentialTiming for direct CI testing.
    private MediaExtractor extractor;
    private MediaCodec codec;
    private MediaFormat format;
    private int trackIndex = -1;
    private int rotationDegrees = 0;
    private String codecName = "none";
    private boolean hardwareAccelerated = false;
    private long initTimeNs = 0L;
    private long decodeTimeNs = 0L;
    private long consumerTimeNs = 0L;
    private int framesDecoded = 0;

    boolean open(File media) {
        long t0 = System.nanoTime();
        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(media.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    trackIndex = i;
                    format = f;
                    break;
                }
            }
            if (trackIndex < 0 || format == null) {
                close();
                return false;
            }
            extractor.selectTrack(trackIndex);
            if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                rotationDegrees = format.getInteger(MediaFormat.KEY_ROTATION);
            }
            format.setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);

            String mime = format.getString(MediaFormat.KEY_MIME);
            codec = createPreferredCodec(mime);
            if (codec == null) {
                close();
                return false;
            }
            MediaCodecInfo info = codec.getCodecInfo();
            codecName = info.getName();
            hardwareAccelerated = info.isHardwareAccelerated();
            codec.configure(format, null, null, 0);
            codec.start();
            initTimeNs = System.nanoTime() - t0;
            return true;
        } catch (Throwable ignored) {
            close();
            return false;
        }
    }

    private static MediaCodec createPreferredCodec(String mime) {
        if (mime == null) return null;
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            String bestHw = null;
            String bestSw = null;
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder()) continue;
                try {
                    MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(mime);
                    if (caps == null) continue;
                    if (info.isHardwareAccelerated()) {
                        if (bestHw == null) bestHw = info.getName();
                    } else if (bestSw == null) {
                        bestSw = info.getName();
                    }
                } catch (IllegalArgumentException ignored) {}
            }
            String chosen = bestHw != null ? bestHw : bestSw;
            if (chosen != null) return MediaCodec.createByCodecName(chosen);
        } catch (Throwable ignored) {}
        try {
            return MediaCodec.createDecoderByType(mime);
        } catch (Throwable ignored) {
            return null;
        }
    }

    String codecName() { return codecName; }
    boolean isHardwareAccelerated() { return hardwareAccelerated; }
    long initTimeNs() { return initTimeNs; }
    long decodeTimeNs() { return decodeTimeNs; }
    long consumerTimeNs() { return consumerTimeNs; }
    int framesDecoded() { return framesDecoded; }

    /**
     * Decodes sequentially in a single forward pass, emitting scaled ARGB_8888 frames matching
     * each sorted timestamp in {@code targetsUs} strictly within {@link #PTS_TOLERANCE_US}
     * with one-to-one target ownership.
     * Returns true ONLY when every requested timestamp has been matched and emitted.
     */
    boolean decodeSelected(
            List<Long> targetsUs,
            int targetW,
            int targetH,
            CancelCheck cancelCheck,
            FrameConsumer consumer) throws Exception {
        if (codec == null || extractor == null || targetsUs == null || targetsUs.isEmpty()) {
            return false;
        }
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        boolean outputDone = false;
        int delivered = 0;
        VideoSequentialTiming.TargetMatcher matcher = new VideoSequentialTiming.TargetMatcher(targetsUs, PTS_TOLERANCE_US);
        long lastTargetUs = targetsUs.get(targetsUs.size() - 1);
        int[] argbScratch = null;
        Bitmap rawBitmap = null;
        final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        final VideoSequentialTiming.DecodeClock clock = new VideoSequentialTiming.DecodeClock(System.nanoTime(), MAX_DECODE_WALL_MS);

        try {
            while (!outputDone && !matcher.isDone()) {
                if (cancelCheck != null && cancelCheck.isCancelled()) {
                    throw new InterruptedException("Cancelled during sequential decode");
                }
                if (clock.isTimedOut(System.nanoTime())) {
                    // Bounded decoder-only timeout: abort cleanly so caller can fall back.
                    return false;
                }
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10_000L);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        int sampleSize = inBuf == null ? -1 : extractor.readSampleData(inBuf, 0);
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long pts = extractor.getSampleTime();
                            codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0);
                            extractor.advance();
                            if (pts > lastTargetUs + 1_000_000L) {
                                int eosIdx = codec.dequeueInputBuffer(10_000L);
                                if (eosIdx >= 0) {
                                    codec.queueInputBuffer(eosIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                    inputDone = true;
                                }
                            }
                        }
                    }
                }

                int outIdx = codec.dequeueOutputBuffer(info, 10_000L);
                if (outIdx >= 0) {
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    long ptsUs = info.presentationTimeUs;
                    long matchedPts = info.size > 0 ? matcher.matchFrame(ptsUs) : -1L;
                    if (matchedPts >= 0L) {
                        // Publish only a contiguous prefix; fallback handles the remaining suffix.
                        if (delivered >= targetsUs.size() || matchedPts != targetsUs.get(delivered)) {
                            codec.releaseOutputBuffer(outIdx, false);
                            return false;
                        }
                        Image img = codec.getOutputImage(outIdx);
                        Bitmap scaled = null;
                        if (img != null) {
                            try {
                                Rect crop = img.getCropRect();
                                int cropLeft = crop != null ? Math.max(0, crop.left) : 0;
                                int cropTop = crop != null ? Math.max(0, crop.top) : 0;
                                int cropW = crop != null ? Math.max(1, Math.min(img.getWidth() - cropLeft, crop.width())) : img.getWidth();
                                int cropH = crop != null ? Math.max(1, Math.min(img.getHeight() - cropTop, crop.height())) : img.getHeight();
                                int pixelCount = cropW * cropH;
                                if (argbScratch == null || argbScratch.length != pixelCount) {
                                    argbScratch = new int[pixelCount];
                                }
                                if (rawBitmap == null || rawBitmap.getWidth() != cropW || rawBitmap.getHeight() != cropH) {
                                    if (rawBitmap != null) rawBitmap.recycle();
                                    rawBitmap = Bitmap.createBitmap(cropW, cropH, Bitmap.Config.ARGB_8888);
                                }
                                yuv420ToArgb(img, cropLeft, cropTop, cropW, cropH, argbScratch);
                                rawBitmap.setPixels(argbScratch, 0, cropW, 0, 0, cropW, cropH);
                                scaled = createOrientedScaled(rawBitmap, targetW, targetH, rotationDegrees, paint);
                                framesDecoded++;
                            } finally {
                                img.close();
                            }
                        }
                        // Release output buffer before invoking consumer so codec pipeline isn't stalled.
                        codec.releaseOutputBuffer(outIdx, false);
                        if (scaled == null) return false;
                        {
                            long c0 = System.nanoTime();
                            try {
                                consumer.onFrame(matchedPts, scaled);
                                delivered++;
                            } finally {
                                clock.addConsumerDurationNs(System.nanoTime() - c0);
                            }
                        }
                    } else {
                        codec.releaseOutputBuffer(outIdx, false);
                    }
                    if (eos) outputDone = true;
                }
            }
            // Strict completeness check: returns true ONLY when every target was matched.
            return matcher.isComplete() && delivered == targetsUs.size();
        } finally {
            long now = System.nanoTime();
            decodeTimeNs = clock.decoderElapsedNs(now);
            consumerTimeNs = clock.consumerTimeNs();
            if (rawBitmap != null) rawBitmap.recycle();
        }
    }

    private static Bitmap createOrientedScaled(
            Bitmap src, int targetW, int targetH, int rotation, Paint paint) {
        Bitmap out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        if (rotation != 0) {
            c.translate(targetW * 0.5f, targetH * 0.5f);
            c.rotate(rotation);
            boolean swap = (rotation == 90 || rotation == 270);
            float dw = swap ? targetH : targetW;
            float dh = swap ? targetW : targetH;
            c.drawBitmap(src, null, new Rect((int) (-dw * 0.5f), (int) (-dh * 0.5f), (int) (dw * 0.5f), (int) (dh * 0.5f)), paint);
        } else {
            c.drawBitmap(src, null, new Rect(0, 0, targetW, targetH), paint);
        }
        return out;
    }

    private static void yuv420ToArgb(
            Image image, int cropLeft, int cropTop, int cropW, int cropH, int[] out) {
        Image.Plane[] planes = image.getPlanes();
        if (planes == null || planes.length < 3) {
            throw new IllegalArgumentException("Unsupported YUV plane count");
        }
        ByteBuffer yBuf = planes[0].getBuffer();
        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();
        int yRowStride = planes[0].getRowStride();
        int yPixStride = planes[0].getPixelStride();
        int uRowStride = planes[1].getRowStride();
        int uPixStride = planes[1].getPixelStride();
        int vRowStride = planes[2].getRowStride();
        int vPixStride = planes[2].getPixelStride();
        int yLim = yBuf.limit();
        int uLim = uBuf.limit();
        int vLim = vBuf.limit();

        for (int y = 0; y < cropH; y++) {
            int sy = cropTop + y;
            int yRow = sy * yRowStride;
            int uvRow = sy >> 1;
            int uRow = uvRow * uRowStride;
            int vRow = uvRow * vRowStride;
            int outRow = y * cropW;
            for (int x = 0; x < cropW; x++) {
                int sx = cropLeft + x;
                int uvX = sx >> 1;
                int yi = yRow + sx * yPixStride;
                int ui = uRow + uvX * uPixStride;
                int vi = vRow + uvX * vPixStride;
                int yVal = (yi >= 0 && yi < yLim) ? (yBuf.get(yi) & 0xFF) : 0;
                int uVal = (ui >= 0 && ui < uLim) ? ((uBuf.get(ui) & 0xFF) - 128) : 0;
                int vVal = (vi >= 0 && vi < vLim) ? ((vBuf.get(vi) & 0xFF) - 128) : 0;

                int r = (int) (yVal + 1.402f * vVal);
                int g = (int) (yVal - 0.344136f * uVal - 0.714136f * vVal);
                int b = (int) (yVal + 1.772f * uVal);

                if (r < 0) r = 0; else if (r > 255) r = 255;
                if (g < 0) g = 0; else if (g > 255) g = 255;
                if (b < 0) b = 0; else if (b > 255) b = 255;
                out[outRow + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
    }

    @Override
    public void close() {
        if (codec != null) {
            try { codec.stop(); } catch (Throwable ignored) {}
            try { codec.release(); } catch (Throwable ignored) {}
            codec = null;
        }
        if (extractor != null) {
            try { extractor.release(); } catch (Throwable ignored) {}
            extractor = null;
        }
    }
}
