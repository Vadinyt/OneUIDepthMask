package android.util;

/** Host-test adapter only; never packaged into the Android APK. */
public final class Log {
    private Log() {}
    public static int i(String tag, String message) {
        System.out.println(tag + ": " + message);
        return 0;
    }
}
