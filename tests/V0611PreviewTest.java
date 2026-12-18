package dev.denver.dressroomadvanced;
import static dev.denver.dressroomadvanced.EditorEntryPolicy.*;
final class V0611PreviewTest {
    public static void main(String[] args) throws Exception {
        for (int mask=0;mask<8;mask++)
            if (needsEntry((mask&1)!=0,(mask&2)!=0,(mask&4)!=0)!=(mask==7))
                throw new AssertionError("entry gate "+mask);
        // v0.6.12 preserves native Samsung cancellation instead of extending it.
        String bridge = java.nio.file.Files.readString(java.nio.file.Path.of("EditorTransitionBridge.java"));
        if (bridge.contains("getDurationForCancelAnim") || bridge.contains("installPreviewDeadline"))
            throw new AssertionError("Native timeout must remain untouched");
        System.out.println("V0611PreviewTest native entry cases passed");
    }
}
