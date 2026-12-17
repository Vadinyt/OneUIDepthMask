package dev.denver.dressroomadvanced;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.*;
import android.view.View;
import android.widget.*;
import java.util.concurrent.*;

/** Reads broker counters and progressive preview matte off the UI thread; never polls while hidden. */
final class VideoDepthProgressRow implements View.OnAttachStateChangeListener, Runnable {
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OneUI-depth-progress");
        t.setDaemon(true);
        return t;
    });

    private final TextView label;
    private final ProgressBar bar;
    private final ImageView preview;
    private int generation;
    private boolean pending;
    private String loadedPreviewKey = "";

    private VideoDepthProgressRow(TextView text) {
        label = text;
        bar = new ProgressBar(text.getContext(), null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setVisibility(View.GONE);

        preview = new ImageView(text.getContext());
        preview.setAdjustViewBounds(true);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setVisibility(View.GONE);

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
            parent.addView(preview, index + 2, plp);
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
        preview.setImageDrawable(null);
        loadedPreviewKey = "";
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
                int done = result == null ? 0 : result.getInt("completed");
                int total = result == null ? 0 : result.getInt("total");
                boolean previewReady = result != null && result.getBoolean("previewReady");
                boolean active = "generating".equals(status) || "partially_ready".equals(status);

                bar.setVisibility(active ? View.VISIBLE : View.GONE);
                bar.setIndeterminate(active && total <= 0);
                if (active && total > 0) bar.setProgress(Math.min(100, done * 100 / total), true);

                String message = switch (status) {
                    case "partially_ready" -> total > 0
                            ? "Preview ready · analyzing: " + done + " / " + total
                            : "Preview ready · finalizing depth…";
                    case "generating" -> total > 0
                            ? "Analyzing video depth: " + done + " / " + total
                            : "Preparing video depth…";
                    case "ready" -> "Depth mask ready · confirm once to apply";
                    case "applied" -> "Depth mask applied";
                    case "failed" -> "Detection failed. Tap Retry.";
                    case "disabled" -> "Video depth disabled";
                    case "manual" -> "Manual mask mode";
                    case "unavailable" -> "Video depth service unavailable";
                    default -> "Select a video and enable depth to begin.";
                };
                if (!message.contentEquals(label.getText())) label.setText(message);

                if (previewReady && sourceKey.matches("[0-9a-f]{64}") && !sourceKey.equals(loadedPreviewKey)) {
                    loadedPreviewKey = sourceKey;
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
                                        preview.setImageBitmap(bmp);
                                        preview.setVisibility(View.VISIBLE);
                                    }
                                });
                            });
                        }
                    });
                } else if (!previewReady && preview.getVisibility() != View.GONE) {
                    preview.setVisibility(View.GONE);
                    preview.setImageDrawable(null);
                    loadedPreviewKey = "";
                }

                label.postDelayed(this, active ? 750 : 2500);
            });
        });
    }
}
