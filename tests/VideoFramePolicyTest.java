package dev.denver.dressroomadvanced;
import java.util.*;
public final class VideoFramePolicyTest {
    static void yes(boolean condition){if(!condition)throw new AssertionError();}
    public static void main(String[] args) {
        TreeSet<Long> points=new TreeSet<>();
        for(int i=0;i<360;i++)points.add(i*1000000L/30);
        var selected=VideoFramePolicy.select(points,250000);
        yes(selected.size()==48);yes(selected.get(0)==0);
        yes(selected.get(47)>=11750000&&selected.get(47)<11783334);
        int[] a=new int[4096],b=new int[4096];
        Arrays.fill(a,0xff121212);Arrays.fill(b,0xff131313);
        yes(VideoFramePolicy.reuse(a,b,250000));
        yes(!VideoFramePolicy.reuse(a,b,750000));
        yes(!VideoFramePolicy.reuse(a,b,-1));
        Arrays.fill(b,0,200,0xffdddddd);yes(!VideoFramePolicy.reuse(a,b,250000));
        yes(!VideoFramePolicy.reuse(null,b,250000));
        var t=new VideoMaskTimeline(new long[]{0,250000,500000},750000);
        yes(t.nearestFrameAtMs(124)==0);yes(t.nearestFrameAtMs(126)==1);
        yes(t.frameAtMs(126)==0);yes(t.nearestFrameAtMs(749)==2);
        yes(t.nearestFrameAtMs(750)==-1);yes(t.nearestFrameAtMs(-1)==-1);
        System.out.println("PASS: fixed-grid PTS, conservative reuse, expiry and nearest-sample selection");
    }
}
