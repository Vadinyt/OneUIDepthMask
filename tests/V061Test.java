package dev.denver.dressroomadvanced;

import java.util.Arrays;

public final class V061Test {
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        check(VideoFrameMemo.canRecover("in_progress", false));
        check(!VideoFrameMemo.canRecover("restarted_once", false));
        check(VideoFrameMemo.canRecover("restarted_once", true));
        check(!VideoFrameMemo.canRecover("unsupported_geometry", true));
        VideoFrameMemo memo = new VideoFrameMemo(5);
        int[] pixels = new int[64 * 64];
        String key = memo.key("A", 64, 64, pixels);
        memo.put(key, new byte[]{1,2,3});
        check(memo.get(memo.key("A", 64, 64, pixels.clone()))[2] == 3);
        check(memo.get(memo.key("A", 32, 128, pixels)) == null);
        check(memo.get(memo.key("B", 64, 64, pixels)) == null);
        pixels[4095]++;
        check(memo.get(memo.key("A", 64, 64, pixels)) == null);
        memo.put("other", new byte[3]);
        check(memo.get(key) == null);
        int[] ref = new int[4096], now = new int[4096], alpha = new int[4096];
        Arrays.fill(ref, 0xff505050);
        Arrays.fill(now, 0xff686868);
        for (int y=16;y<48;y++) Arrays.fill(alpha,y*64+16,y*64+48,-1);
        boolean[] region = VideoTemporalPropagator.subjectRegion(alpha,64,64);
        for (int i=0;i<4096;i++) if (region[i]) now[i] = ref[i];
        for (int y=28;y<34;y++) Arrays.fill(now,y*64+28,y*64+34,0xff888888);
        check(VideoTemporalPropagator.analyze(ref,now,150000,true,region).reason.equals("stable_contour"));
        check(VideoTemporalPropagator.analyze(ref,now,350000,true,region).decision
                == VideoTemporalPropagator.Decision.KEYFRAME_DETECT);
        now[16*64+25] = 0xffaaaaaa;
        check(VideoTemporalPropagator.analyze(ref,now,150000,true,region).decision
                == VideoTemporalPropagator.Decision.KEYFRAME_DETECT);
        System.out.println("V061Test: PASS");
    }
}
