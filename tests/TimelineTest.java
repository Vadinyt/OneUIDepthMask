package dev.denver.dressroomadvanced;
public final class TimelineTest {
    static void eq(int expected, int actual) { if (expected != actual) throw new AssertionError(expected + " != " + actual); }
    public static void main(String[] args) {
        VideoMaskTimeline t = new VideoMaskTimeline(new long[]{0,33333,66667,100000}, 133333);
        eq(-1,t.frameAtMs(-1)); eq(0,t.frameAtMs(0)); eq(0,t.frameAtMs(33)); eq(1,t.frameAtMs(34));
        eq(1,t.frameAtMs(66)); eq(2,t.frameAtMs(67)); eq(3,t.frameAtMs(100)); eq(3,t.frameAtMs(133)); eq(-1,t.frameAtMs(134));
        eq(-1,t.frameAtMs(Integer.MAX_VALUE)); eq(4,t.count());
        eq(0,t.frameAtMs(1)); // native loop/seek backwards
        try { new VideoMaskTimeline(new long[]{0,0},10); throw new AssertionError("duplicate accepted"); } catch (IllegalArgumentException expected) {}
        try { new VideoMaskTimeline(new long[]{0,10},10); throw new AssertionError("out of range accepted"); } catch (IllegalArgumentException expected) {}
        long[] pts = {1000,2000}; VideoMaskTimeline copy = new VideoMaskTimeline(pts,3000); pts[0]=0;
        eq(-1,copy.frameAtMs(0)); eq(0,copy.frameAtMs(1));
        System.out.println("PASS: timeline boundary, seek, loop, invalid input, defensive copy");
    }
}
