package android.os;

/** Android tracing is unavailable on the host JVM. */
public final class Trace {
    private Trace() {}
    public static void beginSection(String name) {}
    public static void endSection() {}
}
