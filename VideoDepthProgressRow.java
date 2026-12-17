package dev.denver.dressroomadvanced;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.*;
import android.view.View;
import android.widget.*;
import java.util.concurrent.*;

/**
 * Reads broker counters and displays a static progressive subject-mask status thumbnail
 * off the UI thread. Never polls while hidden.
 *
 * Note (v0.5.1): Upstream Dressroom Advanced does not expose Samsung's internal editor
 * video preview player/surface position, so this row honestly renders a status thumbnail
 * rather than claiming to composite an animated preview on the native editor clock.
 */
final class VideoDepthProgressRow implements View.OnAttachStateChangeListener, Runnable {
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OneUI-depth-progress");
        t.setDaemon(true);
        return t;
    });

    private final TextView label;
    private final ProgressBar bar;
    private final ImageView thumbnail;
    private int generation;
    private boolean pending;
    private String loadedThumbnailKey = "";

    private VideoDepthProgressRow(TextView text) {
        label = text;
        bar = new ProgressBar(text.getContext(), null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setVisibility(View.GONE);

        thumbnail = new ImageView(text.getContext());
        thumbnail.setAdjustViewBounds(true);
        thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
        thumbnail.setContentDescription("Detected subject mask thumbnail (static status preview)");
        thumbnail.setVisibility(View.GONE);

        if (text.getParent() instanceof LinearLayout parent) {
            int index = parent.indexOfChild(text);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            if (text.getLayoutParams() instanceof LinearLayout.LayoutParams old) {
                lp.setMarginStart(old.getMarginStart());
                lp.setMarginEnd(old.getMarginEnd());
            }
            parent.addView(bar, index + 1, lp);

            float density = text.getResources().getDisplayMetrics().density;
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    Math.round(72 * density), Math.round(128 * density));
            plp.topMargin = Math.round(6 * density);
            plp.bottomMargin = Math.round(4 * density);
            if (text.getLayoutParams() instanceof LinearLayout.LayoutParams old) {
                plp.setMarginStart(old.getMarginStart());
            }
            parent.addView(thumbnail, index + 2, plp);
        }
        label.addOnAttachStateChangeListener(this);
        if (label.isAttachedToWindow()) onViewAttachedToWindow(label);
    }

    static void attach(TextView text) { new VideoDepthProgressRow(text); }

    @Override public void onViewAttachedToWindow(View view) {
        generation++;
        label.removeCallbacks(this);
        label.post(this);
    }

    @Override public void onViewDetachedFromWindow(View view) {
        generation++;
        label.removeCallbacks(this);
        pending = false;
        thumbnail.setImageDrawable(null);
        loadedThumbnailKey = "";
    }

    @Override public void run() {
        if (!label.isAttachedToWindow()) return;
        if (!label.isShown() || label.getWindowVisibility() != View.VISIBLE) {
            label.postDelayed(this, 2500);
            return;
        }
        if (pending) return;
        pending = true;
        final int token = generation;
        final Context c = label.getContext().getApplicationContext() != null
                ? label.getContext().getApplicationContext() : label.getContext();
        final String requestedKey = VideoDepthEditorController.activeSourceSha();

        IO.execute(() -> {
            Bundle b = null;
            try {
                String arg = requestedKey.matches("[0-9a-f]{64}") ? requestedKey : null;
                b = c.getContentResolver().call(VideoDepthBroker.URI, "progress", arg, null);
            } catch (RuntimeException | LinkageError ignored) {}
            final Bundle result = b;
            label.post(() -> {
                if (token != generation || !label.isAttachedToWindow()) return;
                pending = false;
                String status = result == null ? "unavailable" : result.getString("status", "idle");
                String sourceKey = result == null ? "" : result.getString("sourceKey", "");
                String reason = result == null ? "" : result.getString("reason", "");
                int done = result == null ? 0 : result.getInt("completed");
                int total = result == null ? 0 : result.getInt("total");
                boolean previewReady = result != null && result.getBoolean("previewReady");
                boolean committed = result != null && result.getBoolean("committed");
                boolean active = "validating".equals(status) || "cache_lookup".equals(status)
                        || "generating".equals(status) || "partially_ready".equals(status);

                bar.setVisibility(active ? View.VISIBLE : View.GONE);
                bar.setIndeterminate(active && total <= 0);
                if (active && total > 0) bar.setProgress(Math.min(100, done * 100 / total), true);

                String message = switch (status) {
                    case "partially_ready" -> {
                        String prefix = committed ? "Applied · finalizing depth: " : "Mask thumbnail ready · analyzing: ";
                        yield total > 0 ? prefix + done + " / " + total : prefix + "working…";
                    }
                    case "generating" -> {
                        String prefix = committed ? "Applied · analyzing depth: " : "Analyzing video depth: ";
                        yield total > 0 ? prefix + done + " / " + total : prefix + "preparing…";
                    }
                    case "validating", "cache_lookup" -> committed ? "Applied · checking depth cache…" : "Checking video depth cache…";
                    case "ready" -> "Depth mask ready · confirm once to apply";
                    case "applied" -> "Depth mask applied";
                    case "failed", "invalid_geometry" -> VideoSourceCopy.userMessageForReason(reason);
                    case "cancelled" -> "Video depth generation cancelled";
                    case "disabled" -> "Video depth disabled";
                    case "manual" -> "Manual mask mode";
                    case "unavailable" -> "Video depth service unavailable";
                    default -> "Select a video and enable depth to begin.";
                };
                if (!message.contentEquals(label.getText())) label.setText(message);

                if (previewReady && sourceKey.matches("[0-9a-f]{64}") && !sourceKey.equals(loadedThumbnailKey)) {
                    loadedThumbnailKey = sourceKey;
                    VideoDepthEditorController.fetchPreviewBytesAsync(c, sourceKey, bytes -> {
                        if (token != generation || !label.isAttachedToWindow()) return;
                        if (bytes != null && bytes.length > 0) {
                            IO.execute(() -> {
                                Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                                label.post(() -> {
                                    if (token != generation || !label.isAttachedToWindow()) {
                                        if (bmp != null) bmp.recycle();
                                        return;
                                    }
                                    if (bmp != null) {
                                        thumbnail.setImageBitmap(bmp);
                                        thumbnail.setVisibility(View.VISIBLE);
                                    }
                                });
                            });
                        }
                    });
                } else if (!previewReady && thumbnail.getVisibility() != View.GONE) {
                    thumbnail.setVisibility(View.GONE);
                    thumbnail.setImageDrawable(null);
                    loadedThumbnailKey = "";
                }

                label.postDelayed(this, active ? 750 : 2500);
            });
        });
    }
}
