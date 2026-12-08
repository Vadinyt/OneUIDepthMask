package dev.denver.dressroomadvanced;
/** Bounded low-latency retry policy, independent of Android for unit tests. */
final class VideoWakePolicy {
    static final long WAKE_PROBE_MS=1500;
    private static final long FAST_RETRY_MS=32;
    static final long STARTUP_SAMPLE_MS=500;
    // Measured native sleep completion reached 478 ms in v0.4.9 logs.
    // The deadline is a hard fallback, never extended by another hide event.
    static final long EXIT_HOLD_MS=650;
    static final long CONTINUITY_MS=600;
    static final long EXIT_SNAPSHOT_MS=750;
    static boolean recent(long sampledAt,long now,long limit){
        return sampledAt>0&&now>=sampledAt&&now-sampledAt<=limit;
    }
    // Mapping from KeyguardLifecycleHandler.getTraceName(Message), exact
    // S916BXXUAGZIF classes2.dex packed-switch 0..7.
    static int lifecycleKind(int what){
        return switch(what){
            case 2,6 -> 1; // SCREEN_TURNING_OFF / STARTED_GOING_TO_SLEEP
            case 3 -> 2; // SCREEN_TURNED_OFF
            case 0,4 -> 3; // SCREEN_TURNING_ON / STARTED_WAKING_UP
            case 7 -> 4; // FINISHED_GOING_TO_SLEEP
            default -> 0;
        };
    }
    static boolean exitValid(long until,long now){
        return until>0&&now<until&&until-now<=EXIT_HOLD_MS;
    }
    static final int STARTUP_MAX_POSITION_MS=500;
    // A permit is only a provisional fast path; every wake still revalidates.
    static final long PERMIT_MAX_MS=30L*60*1000;
    static boolean permitFresh(long verifiedAt,long now){
        return verifiedAt>0&&now>=verifiedAt&&now-verifiedAt<=PERMIT_MAX_MS;
    }
    static boolean warmWindow(long wakeAt,long now,long expires){
        return startupWindow(wakeAt,now)&&now<expires;
    }
    static boolean startupWindow(long wakeAt,long now){
        return wakeAt>0&&now>=wakeAt&&now-wakeAt<WAKE_PROBE_MS;
    }
    static boolean startupValid(long wakeAt,long sampledAt,long now){
        return startupWindow(wakeAt,now)&&sampledAt>=wakeAt&&now>=sampledAt
                &&now-sampledAt<=STARTUP_SAMPLE_MS;
    }
    static long retry(long now,long wakeAt,long steady) {
        if(wakeAt>0&&now>=wakeAt&&now-wakeAt<WAKE_PROBE_MS)
            return Math.min(steady,FAST_RETRY_MS);
        return steady;
    }
    static long afterReadyPulse(long delay,boolean pulse,boolean applied) {
        return pulse&&!applied?0:delay;
    }
    static boolean fresh(long sampledAt,long now,boolean isStatic) {
        return sampledAt>0&&now>=sampledAt&&now-sampledAt<=(isStatic?500:250);
    }
}
