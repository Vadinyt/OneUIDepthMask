package dev.denver.dressroomadvanced;
public final class VideoWakePolicyTest {
    static void yes(boolean condition){if(!condition)throw new AssertionError();}
    public static void main(String[] args) {
        yes(VideoWakePolicy.retry(1000,1000,500)==32);
        yes(VideoWakePolicy.retry(2499,1000,250)==32);
        yes(VideoWakePolicy.retry(2500,1000,250)==250);
        yes(VideoWakePolicy.retry(2500,0,500)==500);
        yes(VideoWakePolicy.retry(999,1000,250)==250);
        yes(VideoWakePolicy.retry(1000,1000,16)==16);
        yes(VideoWakePolicy.afterReadyPulse(500,true,false)==0);
        yes(VideoWakePolicy.afterReadyPulse(80,true,true)==80);
        yes(VideoWakePolicy.afterReadyPulse(32,false,false)==32);
        yes(VideoWakePolicy.lifecycleKind(0)==3);
        yes(VideoWakePolicy.lifecycleKind(1)==0);
        yes(VideoWakePolicy.lifecycleKind(2)==1);
        yes(VideoWakePolicy.lifecycleKind(3)==2);
        yes(VideoWakePolicy.lifecycleKind(4)==3);
        yes(VideoWakePolicy.lifecycleKind(5)==0);
        yes(VideoWakePolicy.lifecycleKind(6)==1);
        yes(VideoWakePolicy.lifecycleKind(7)==4);
        yes(VideoWakePolicy.lifecycleKind(11)==0);
        yes(VideoWakePolicy.lifecycleKind(-1)==0);
        yes(VideoWakePolicy.exitValid(1350,1000));
        yes(VideoWakePolicy.exitValid(1350,1349));
        yes(!VideoWakePolicy.exitValid(1350,1350));
        yes(!VideoWakePolicy.exitValid(1350,999));
        yes(!VideoWakePolicy.exitValid(0,1000));
        yes(VideoWakePolicy.permitFresh(1000,1000));
        yes(VideoWakePolicy.permitFresh(1000,1801000));
        yes(!VideoWakePolicy.permitFresh(1000,1801001));
        yes(!VideoWakePolicy.permitFresh(0,1000));
        yes(!VideoWakePolicy.permitFresh(1000,999));
        yes(VideoWakePolicy.warmWindow(1000,1200,2500));
        yes(!VideoWakePolicy.warmWindow(1000,2500,2500));
        yes(!VideoWakePolicy.warmWindow(1000,1200,1200));
        yes(!VideoWakePolicy.warmWindow(0,1000,2500));
        yes(VideoWakePolicy.startupWindow(1000,2499));
        yes(!VideoWakePolicy.startupWindow(1000,2500));
        yes(VideoWakePolicy.startupValid(1000,1100,1600));
        yes(!VideoWakePolicy.startupValid(1000,1100,1601));
        yes(!VideoWakePolicy.startupValid(1000,999,1001));
        yes(!VideoWakePolicy.startupValid(1000,2400,2500));
        yes(!VideoWakePolicy.startupValid(0,1000,1001));
        yes(VideoWakePolicy.fresh(1000,1250,false));
        yes(!VideoWakePolicy.fresh(1000,1251,false));
        yes(VideoWakePolicy.fresh(1000,1500,true));
        yes(!VideoWakePolicy.fresh(1000,1501,true));
        yes(!VideoWakePolicy.fresh(1000,999,true));
        yes(!VideoWakePolicy.fresh(0,100,true));
        System.out.println("PASS: bounded wake retries, steady cadence and sample freshness");
    }
}
