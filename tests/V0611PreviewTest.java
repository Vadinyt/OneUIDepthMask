package dev.denver.dressroomadvanced;
import static dev.denver.dressroomadvanced.EditorEntryPolicy.*;
final class V0611PreviewTest {
    public static void main(String[] args) {
        for (int mask=0;mask<8;mask++)
            if (needsEntry((mask&1)!=0,(mask&2)!=0,(mask&4)!=0)!=(mask==7))
                throw new AssertionError("entry gate "+mask);
        for (int sdk : new int[]{36,37,38})
            for(long stock : new long[]{1000,3999,4000,4001})
                for(long age : new long[]{-1,0,99,100,999})
                    for(boolean same : new boolean[]{true,false}) {
                        long actual=previewDeadline(stock,sdk,age,same);
                        boolean eligible=sdk==37 && stock==4000 && (age==0 || age==99) && same;
                        if(actual!=(eligible?7500:stock)) throw new AssertionError("deadline "+actual);
                    }
        System.out.println("V0611PreviewTest 128 cases passed");
    }
}
