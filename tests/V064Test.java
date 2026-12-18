package dev.denver.dressroomadvanced;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class V064Test {
    public static void main(String[] args) throws Exception {
        Thread main = Thread.currentThread();
        AtomicInteger resources = new AtomicInteger(), closes = new AtomicInteger();
        CountDownLatch connected = new CountDownLatch(1), release = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        EditorResourceWarmup scope = EditorResourceWarmup.start(pkg -> resources.incrementAndGet(), () -> {
            if (Thread.currentThread() == main || resources.get() != 2) throw new AssertionError();
            connected.countDown();
            if (!release.await(3, TimeUnit.SECONDS)) throw new AssertionError("blocking close");
            return () -> {
                if (Thread.currentThread() == main) throw new AssertionError();
                closes.incrementAndGet();
                closed.countDown();
            };
        });
        if (!connected.await(3, TimeUnit.SECONDS)) throw new AssertionError();
        scope.close();
        release.countDown();
        if (!closed.await(3, TimeUnit.SECONDS) || closes.get() != 1) throw new AssertionError();
        EditorResourceWarmup.warmProvider(() -> null);
        EditorResourceWarmup.warmProvider(() -> { throw new SecurityException(); });
        EditorResourceWarmup.warmProvider(() -> () -> { throw new IllegalStateException(); });
        StartupProfiler.traceBeforeDraw().close();
        System.out.println("V064Test PASS");
    }
}
