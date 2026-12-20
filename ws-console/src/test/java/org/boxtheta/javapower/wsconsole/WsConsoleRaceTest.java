package org.boxtheta.javapower.wsconsole;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.boxtheta.javapower.papr.CharBackend.InputSink;
import org.junit.jupiter.api.Test;

/**
 * The input side of {@link WsConsole} under races (from the second review's race probe):
 * deliveries from several threads whose sinks close the console or the server, {@code start}
 * with input pending, and closes from outside, all at once. Checked in every round: no sink call
 * starts after a close from outside has returned; when such a close returns, every sink call
 * still in progress is inside a close of its own; each thread's input reaches the sink in order
 * and once; nothing hangs. The rounds run for a fixed time with a fresh seed (in the failure
 * message, to repeat a failure).
 */
class WsConsoleRaceTest {
    /** How long the rounds run. */
    private static final long BUDGET_NANOS = TimeUnit.SECONDS.toNanos(6);

    /** One sink call: whether it is inside its own close, and when that close returned. */
    private static final class Call {
        volatile boolean inClose;
        volatile boolean closed;
        volatile long closeReturned;
    }

    @Test
    void sinksClosesAndStartRace() throws Exception {
        long runSeed = new Random().nextLong();
        Random seeds = new Random(runSeed);
        List<String> problems = new CopyOnWriteArrayList<>();
        ExecutorService pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "race");
            t.setDaemon(true);
            return t;
        });
        Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> problems.add("uncaught in " + t.getName() + ": " + e));
        int rounds = 0;
        long end = System.nanoTime() + BUDGET_NANOS;
        try {
            while (System.nanoTime() - end < 0 && problems.isEmpty()) {
                round(seeds.nextLong(), pool, problems);
                rounds++;
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(old);
            pool.shutdownNow();
        }
        assertTrue(problems.isEmpty(), "run seed " + runSeed + ", " + rounds + " rounds: " + problems);
        assertTrue(rounds >= 50, "only " + rounds + " rounds");
    }

    private static void round(long seed, ExecutorService pool, List<String> problems) throws IOException {
        Random rnd = new Random(seed);
        String tag = "seed " + seed;
        boolean useServer = rnd.nextInt(8) == 0;
        WsConsoleServer server = useServer
                ? WsConsoleServer.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), new WsConsoleOptions())
                : null;
        WsConsole console = useServer ? server.addConsole() : new WsConsole(0, null, 1024, 8, 1024);
        AtomicBoolean closeReturned = new AtomicBoolean();
        Map<Thread, Call> calls = new ConcurrentHashMap<>();
        Map<Integer, List<Integer>> seen = new ConcurrentHashMap<>();
        int closeRate = rnd.nextInt(4) == 0 ? 0 : 2 + rnd.nextInt(200);
        InputSink sink = (b, off, len) -> {
            if (closeReturned.get()) {
                problems.add(tag + ": sink called after a close from outside returned");
            }
            Call me = new Call();
            Call outer = calls.put(Thread.currentThread(), me);
            try {
                for (int i = off; i + 3 <= off + len; i += 3) {
                    seen.computeIfAbsent((int) b[i], k -> Collections.synchronizedList(new ArrayList<>()))
                            .add(((b[i + 1] & 0xff) << 8) | (b[i + 2] & 0xff));
                }
                ThreadLocalRandom r = ThreadLocalRandom.current();
                if (closeRate > 0 && r.nextInt(closeRate) == 0) {
                    me.inClose = true;
                    if (server != null && r.nextBoolean()) {
                        server.close();
                    } else {
                        console.close();
                    }
                    me.closeReturned = System.nanoTime();
                    me.closed = true;
                    me.inClose = false;
                    // Stay in the sink a while after its own close has returned.
                    if (r.nextBoolean()) {
                        long until = System.nanoTime() + r.nextInt(400_000);
                        while (System.nanoTime() - until < 0) {
                            Thread.onSpinWait();
                        }
                    }
                } else if (r.nextInt(4) == 0) {
                    Thread.yield();
                }
            } finally {
                if (outer == null) {
                    calls.remove(Thread.currentThread());
                } else {
                    calls.put(Thread.currentThread(), outer);
                }
            }
        };
        int threads = 2 + rnd.nextInt(4);
        int perThread = 20 + rnd.nextInt(300);
        boolean lateStart = rnd.nextBoolean();
        if (!lateStart) {
            console.start(sink);
        }
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int who = t;
            fs.add(pool.submit(() -> {
                go.await();
                for (int s = 0; s < perThread; s++) {
                    console.deliver(new byte[] {(byte) who, (byte) (s >> 8), (byte) s});
                }
                return null;
            }));
        }
        if (lateStart) {
            fs.add(pool.submit(() -> {
                go.await();
                console.start(sink);
                return null;
            }));
        }
        int closers = 1 + rnd.nextInt(2);
        int spin = rnd.nextBoolean() ? rnd.nextInt(2000) : rnd.nextInt(400_000);
        for (int c = 0; c < closers; c++) {
            fs.add(pool.submit(() -> {
                go.await();
                for (int k = 0; k < spin; k++) {
                    Thread.onSpinWait();
                }
                long started = System.nanoTime();
                console.close();
                for (Map.Entry<Thread, Call> e : calls.entrySet()) {
                    Call cl = e.getValue();
                    // In progress and not inside a close: it never closed, or its close returned
                    // before this one began (a sink call parked in its close at the time is fine).
                    boolean outsideClose = !cl.inClose && (!cl.closed || cl.closeReturned - started < 0);
                    if (outsideClose && calls.get(e.getKey()) == cl) {
                        problems.add(tag + ": a close from outside returned while a sink call not inside a close"
                                + " ran on another thread");
                    }
                }
                closeReturned.set(true);
                return null;
            }));
        }
        go.countDown();
        for (Future<?> f : fs) {
            try {
                f.get(20, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                problems.add(tag + ": hung (" + threads + " threads, late start " + lateStart + ", server " + useServer
                        + ")");
                return;
            } catch (ExecutionException e) {
                problems.add(tag + ": " + e.getCause());
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
        for (Map.Entry<Integer, List<Integer>> e : seen.entrySet()) {
            int last = -1;
            synchronized (e.getValue()) {
                for (int s : e.getValue()) {
                    if (s <= last) {
                        problems.add(tag + ": input of thread " + e.getKey() + " out of order or twice");
                        break;
                    }
                    last = s;
                }
            }
        }
        if (server != null) {
            server.close();
        }
        if (!console.isClosed()) {
            problems.add(tag + ": console not closed");
        }
    }

    /**
     * Not in rhyp (where it deadlocks): two sinks on different consoles that each close both
     * consoles, as a sink that closes the whole machine does, while the other is still in its
     * sink. Each closes its own console first; then, once both have, each closes the other's,
     * which waits for the other sink call unless that one, waiting in a close itself, is parked.
     * Both return. A second round closes in the same order on both, as a machine does.
     */
    @Test
    void sinksOnTwoConsolesClosingBoth() throws Exception {
        for (boolean sameOrder : new boolean[] {false, true}) {
            WsConsole x = new WsConsole(0, null, 1024, 8, 1024);
            WsConsole y = new WsConsole(1, null, 1024, 8, 1024);
            CyclicBarrier inSinks = new CyclicBarrier(2);
            CyclicBarrier ownClosed = new CyclicBarrier(2);
            CountDownLatch done = new CountDownLatch(2);
            for (WsConsole c : new WsConsole[] {x, y}) {
                WsConsole other = c == x ? y : x;
                c.start((b, off, len) -> {
                    try {
                        inSinks.await(10, TimeUnit.SECONDS);
                        if (sameOrder) {
                            x.close();
                            y.close();
                        } else {
                            c.close();
                            ownClosed.await(10, TimeUnit.SECONDS);
                            other.close();
                        }
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                    done.countDown();
                });
            }
            Thread t1 = Thread.ofPlatform().daemon().start(() -> x.deliver(new byte[] {1}));
            Thread t2 = Thread.ofPlatform().daemon().start(() -> y.deliver(new byte[] {1}));
            assertTrue(done.await(10, TimeUnit.SECONDS), "the closes waited for each other (same order " + sameOrder + ")");
            t1.join(10_000);
            t2.join(10_000);
            assertTrue(x.isClosed() && y.isClosed());
        }
    }
}
