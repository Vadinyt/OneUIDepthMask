package dev.denver.dressroomadvanced;
import static dev.denver.dressroomadvanced.EditorEntryPolicy.*;
public final class V068EntryTest {
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        check(decide(0,false,false,true)==Action.WAIT);
        check(decide(174,true,false,true)==Action.WAIT);
        check(decide(210,false,true,true)==Action.WAIT);
        check(decide(215,true,true,true)==Action.BEGIN);
        check(decide(200,true,true,false)==Action.CANCEL);
        check(decide(WAIT_MS,true,true,true)==Action.CANCEL);
        check(decide(-1,true,true,true)==Action.CANCEL);
        check(plugin("com.samsung.systemui.lockstar", 20));
        check(!plugin("com.samsung.systemui.lockstar", 6000));
        check(!plugin("other", 20));
        check(scale(0)>1 && scale(1)==1 && scale(3)==1);
        for(int i=1;i<=100;i++) check(scale(i/100f)<=scale((i-1)/100f));
        System.out.println("V068EntryTest OK");
    }
}
