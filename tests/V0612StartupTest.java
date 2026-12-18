package dev.denver.dressroomadvanced;

import java.nio.file.Files;
import java.nio.file.Path;
import static dev.denver.dressroomadvanced.EditorEntryPolicy.*;

public final class V0612StartupTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
    public static void main(String[] args) throws Exception {
        check(!allowSpeculativeWarmup(false, false));
        check(!allowSpeculativeWarmup(false, true));
        check(!allowSpeculativeWarmup(true, true));
        check(allowSpeculativeWarmup(true, false));

        String patch = Files.readString(Path.of("apply.py"));
        int warm = patch.indexOf("private static EditorResourceWarmup warmEditorResources(");
        int gate = patch.indexOf("EditorEntryPolicy.allowSpeculativeWarmup(", warm);
        int start = patch.indexOf("return EditorResourceWarmup.start(", warm);
        check(warm >= 0 && gate > warm && start > gate);
        check(patch.substring(gate, start).contains("enable_editor_warmup"));
        check(patch.substring(gate, start).contains("disable_editor_warmup"));
        check(patch.substring(gate, start).contains("if (!enabled)"));
        check(patch.contains("registerFrameCommitCallback") && patch.contains("createToFrameCommit"));

        String profiler = Files.readString(Path.of("StartupProfiler.java"));
        check(profiler.contains("firstDrawTrace.getAndSet(false)"));
        check(profiler.contains("EDITOR_COLD_POLICY speculativeWarmup=false"));
        System.out.println("V0612StartupTest passed");
    }
}
