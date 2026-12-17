package android.os;

/** Host-test adapter only; never packaged into the Android APK. */
public final class Debug {
    private Debug() {}
    public static long threadCpuTimeNanos() {
        return java.lang.management.ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime();
    }
}
