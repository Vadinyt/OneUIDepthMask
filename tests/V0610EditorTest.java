package dev.denver.dressroomadvanced;
import static dev.denver.dressroomadvanced.EditorEntryPolicy.*;
final class V0610EditorTest {
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        float p=0;
        for(int i=0;i<5;i++) p=advance(p,62,1f);
        check(p>0 && p<.5f);
        check(advance(0,2000,1f)<=.09f);
        check(advance(.25f,-2,1f)==.25f);
        check(advance(.25f,22,0f)==1f);
        check(advance(0,8,2f)<advance(0,8,1f));
        for(int delta : new int[]{8,16,33,90}) {
            p=0;
            for(int i=0;i<60;i++) {
                float next=advance(p,delta,1f);
                check(next>=p && next<=1 && next-p<.091f);
                p=next;
            }
            check(p==1 && scale(p)==1);
        }
        System.out.println("V0610EditorTest passed");
    }
}
