package dev.denver.dressroomadvanced;
import static dev.denver.dressroomadvanced.EditorEntryPolicy.*;
import java.nio.file.*;
public final class V069FocusTest {
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        for(long age : new long[]{0, 417, 399, 885, 938, 949}) {
            check(decide(age,true,true,true)==Action.BEGIN);
            check(decide(age,false,true,true)==Action.WAIT);
            check(decide(age,true,false,true)!=Action.BEGIN);
            check(decide(age,true,true,false)==Action.CANCEL);
        }
        check(decide(1500,true,true,true)==Action.CANCEL);
        String s=Files.readString(Path.of("EditorEntry.java"));
        check(s.contains("addOnWindowFocusChangeListener") && s.contains("removeOnWindowFocusChangeListener"));
        check(!s.contains("postOnAnimation") && !s.contains("isKeyguardLocked()"));
        check(s.contains("!keyguard.isDeviceLocked()") && s.contains("view.hasWindowFocus()"));
        check(s.indexOf("set(0f)") > s.indexOf("EditorEntryPolicy.needsEntry(") && s.contains("if (!primed) set(0f);"));
        check(s.indexOf("postFrameCallback(step)") > s.indexOf("case BEGIN") && s.contains("(started || primed)"));
        check(!s.contains("PluginContext") && !s.contains("Class.forName"));
        System.out.println("V069FocusTest OK");
    }
}
