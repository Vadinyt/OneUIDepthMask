package android.os;

/** Host-test adapter only; never packaged into the Android APK. */
public final class SystemClock {
    private SystemClock() {}
    public static long elapsedRealtimeNanos() { return System.nanoTime(); }
}
