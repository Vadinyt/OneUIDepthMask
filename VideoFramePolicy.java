package dev.denver.dressroomadvanced;
import java.util.ArrayList;
final class VideoFramePolicy {
    static ArrayList<Long> select(Iterable<Long> points,long interval) {
        if(interval<=0)throw new IllegalArgumentException("Invalid interval");
        ArrayList<Long> out=new ArrayList<>();long next=-1;
        for(long pts:points) {
            if(pts<0)continue;
            if(out.isEmpty()){out.add(pts);next=pts+interval;}
            else if(pts>=next){out.add(pts);while(next<=pts)next+=interval;}
        }
        return out;
    }
    // Compare the entire thumbnail with the last actual detector input.
    // Re-run inference at least every 750 ms even on nearly static clips.
    static boolean reuse(int[] reference,int[] now,long ageUs) {
        if(reference==null||now==null||reference.length!=now.length||now.length==0||ageUs<=0||ageUs>=750000)return false;
        long sum=0;int changed=0;
        for(int i=0;i<now.length;i++){
            int a=reference[i],b=now[i];
            int r=Math.abs((a>>16&255)-(b>>16&255));
            int g=Math.abs((a>>8&255)-(b>>8&255));
            int blue=Math.abs((a&255)-(b&255));
            int d=Math.max(r,Math.max(g,blue));
            sum+=d;if(d>12)changed++;
        }
        return sum<=2L*now.length&&changed*200L<=now.length;
    }
}
