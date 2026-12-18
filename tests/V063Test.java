package dev.denver.dressroomadvanced;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class V063Test {
    public static void main(String[] args) throws Exception {
        Thread main = Thread.currentThread();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        Thread[] worker = new Thread[1];
        EditorResourceWarmup scope = EditorResourceWarmup.start(pkg -> {
            worker[0] = Thread.currentThread();
            int call = calls.incrementAndGet();
            if (call == 1 && args.length == 0) {
                if (!pkg.endsWith(".aodservice")) throw new AssertionError(pkg);
                throw new SecurityException();
            }
            if (args.length == 0 && !pkg.equals("com.android.systemui")) throw new AssertionError(pkg);
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new Object();
        });
        if (!entered.await(3, TimeUnit.SECONDS) || worker[0] == main) throw new AssertionError();
        if (EditorResourceWarmup.start(pkg -> null) != null) throw new AssertionError();
        long before = System.nanoTime();
        scope.close();
        release.countDown();
        worker[0].join(2000);
        if (worker[0].isAlive() || System.nanoTime() - before > 3000000000L
                || calls.get() != (args.length == 0 ? 2 : 1)) throw new AssertionError();
        System.out.println("V063Test PASS");
    }
}
