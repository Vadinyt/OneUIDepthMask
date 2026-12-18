package dev.denver.dressroomadvanced;

import android.util.Log;
import java.util.concurrent.atomic.AtomicBoolean;

/** Keep framework resource caches warm only during the first lock editor creation. */
final class EditorResourceWarmup implements AutoCloseable {
    interface Loader { Object load(String pkg) throws Exception; }
    private static final AtomicBoolean started = new AtomicBoolean();
    private final Object[] retained = new Object[2];
    private volatile boolean closed;

    static EditorResourceWarmup start(Loader loader) {
        if (!started.compareAndSet(false, true)) return null;
        EditorResourceWarmup scope = new EditorResourceWarmup();
        Thread worker = new Thread(() -> {
            // Samsung loads the clock plugin first, then qd.d requests SystemUI.
            scope.load(loader, 0, "com.samsung.android.app.aodservice");
            scope.load(loader, 1, "com.android.systemui");
        }, "OneUI-editor-resources");
        worker.setDaemon(true);
        worker.start();
        return scope;
    }

    private void load(Loader loader, int index, String pkg) {
        if (closed) return;
        long begin = System.nanoTime();
        String result;
        try {
            Object value = loader.load(pkg);
            synchronized (this) {
                if (!closed) retained[index] = value;
                result = closed ? "late" : value == null ? "missing" : "ready";
            }
        } catch (Exception | LinkageError failure) {
            result = failure.getClass().getSimpleName();
        }
        Log.i("OneUIDepthMask", "EDITOR_RESOURCE_WARM package=" + pkg + " result=" + result
                + " elapsedMs=" + StartupProfiler.formatMs(System.nanoTime() - begin));
    }

    @Override public synchronized void close() {
        closed = true;
        java.util.Arrays.fill(retained, null);
    }
}
