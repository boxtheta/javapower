package org.boxtheta.javapower.wsconsole;

import static org.boxtheta.javapower.wsconsole.TestClient.bytes;
import static org.boxtheta.javapower.wsconsole.TestClient.latin1;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** The console and client queues without sockets; rhyp's {@code console.rs} and {@code server.rs} unit tests. */
class WsConsoleTest {
    private static WsConsole console(int scrollback) {
        return new WsConsole(0, null, scrollback, 4, 1 << 20);
    }

    private static void write(WsConsole c, String s) {
        byte[] b = bytes(s);
        c.write(b, 0, b.length);
    }

    @Test
    void scrollbackKeepsTheLastBytes() {
        WsConsole c = console(8);
        write(c, "abc");
        write(c, "defgh");
        assertEquals("abcdefgh", latin1(c.scrollback()));
        write(c, "ij");
        assertEquals("cdefghij", latin1(c.scrollback()));
        write(c, "0123456789xy");
        assertEquals("456789xy", latin1(c.scrollback()));
        // write honours its offset and length.
        c.write(bytes("--AB--"), 2, 2);
        assertEquals("6789xyAB", latin1(c.scrollback()));
        WsConsole off = console(0);
        write(off, "abc");
        assertEquals(0, off.scrollback().length);
    }

    @Test
    void inputBeforeStartIsBufferedUpToTheLimit() {
        WsConsole c = console(0);
        c.deliver(bytes("early "));
        byte[] xs = new byte[WsConsole.PENDING_INPUT_LIMIT];
        Arrays.fill(xs, (byte) 'x');
        c.deliver(xs);
        TestClient.Input got = new TestClient.Input();
        c.start(got.sink());
        c.deliver(bytes("late"));
        String s = latin1(got.get());
        assertEquals(WsConsole.PENDING_INPUT_LIMIT + 4, s.length());
        assertTrue(s.startsWith("early xxx"));
        assertTrue(s.endsWith("xlate"));
    }

    @Test
    void inputAfterCloseIsDroppedAndStartIsOnce() {
        WsConsole c = console(0);
        TestClient.Input got = new TestClient.Input();
        c.start(got.sink());
        c.start((b, off, len) -> {
            throw new AssertionError("second sink");
        });
        c.deliver(bytes("a"));
        c.close();
        c.close();
        c.deliver(bytes("b"));
        assertEquals("a", latin1(got.get()));
        assertTrue(c.isClosed());
        // Output after close still reaches the scrollback.
        WsConsole c2 = console(16);
        c2.close();
        write(c2, "after");
        assertEquals("after", latin1(c2.scrollback()));
        // A console closed before it was started never starts.
        WsConsole c3 = console(0);
        c3.close();
        c3.start((b, off, len) -> {
            throw new AssertionError("started after close");
        });
        c3.deliver(bytes("x"));
    }

    @Test
    void registrationLimitsAndReplay() {
        WsConsole c = new WsConsole(0, null, 64, 1, 4);
        write(c, "0123456789");
        Client a = new Client(1, null);
        assertNull(c.register(a, true));
        assertEquals(1, c.clientCount());
        // The whole replay is queued although it exceeds the queue limit (finding 5)...
        assertEquals("0123456789", latin1(a.queued()));
        // ...and output that follows it does not cut into it until the limit is exceeded on top
        // of it.
        write(c, "ab");
        assertEquals(0, a.skipped());
        Client b = new Client(2, null);
        assertEquals(WsConsole.Refusal.FULL, c.register(b, true));
        c.unregister(1);
        assertEquals(0, c.clientCount());
        assertNull(c.register(b, false));
        assertEquals(0, b.queued().length);
        c.close();
        assertTrue(c.isClosed());
        assertTrue(b.isClosing());
        WsConsole c2 = new WsConsole(0, null, 64, 1, 4);
        c2.close();
        assertEquals(WsConsole.Refusal.CLOSED, c2.register(a, false));
    }

    /** A client that falls behind loses the oldest queued output, counted as skipped, and is not disconnected (finding 4). */
    @Test
    void overflowSkipsTheOldestOutput() {
        WsConsole c = new WsConsole(0, null, 0, 4, 8);
        Client a = new Client(1, null);
        assertNull(c.register(a, true));
        write(c, "01234");
        write(c, "56789");
        write(c, "abc");
        assertFalse(a.isClosing());
        Client.Batch batch = a.nextBatch();
        assertEquals(5, batch.skipped());
        assertEquals("56789abc", latin1(batch.out()));
        assertNull(batch.close());
        assertTrue(a.batchDone(true, false));
        // One write larger than the limit keeps its last bytes.
        write(c, "0123456789xy");
        batch = a.nextBatch();
        assertEquals(4, batch.skipped());
        assertEquals("456789xy", latin1(batch.out()));
        assertTrue(a.batchDone(true, false));
        c.close();
        batch = a.nextBatch();
        assertArrayEquals(Frame.closePayload(1001, "console closed"), batch.close());
        assertFalse(a.batchDone(true, true));
        assertTrue(a.closeSent());
        assertNull(a.nextBatch());
    }

    /** A replay larger than the queue limit is cut only by what exceeds the limit on top of it. */
    @Test
    void replayAllowanceShrinksAsOutputIsDropped() {
        WsConsole c = new WsConsole(0, null, 10, 4, 4);
        write(c, "0123456789");
        Client a = new Client(1, null);
        assertNull(c.register(a, true));
        write(c, "abcd"); // 10 + 4 queued: exactly the limit on top of the replay
        assertEquals(0, a.skipped());
        write(c, "ef"); // two more: the two oldest replay bytes go
        assertEquals(2, a.skipped());
        assertEquals("23456789abcdef", latin1(a.queued()));
    }

    /**
     * {@code close} waits for a delivery in progress on another thread, and a sink that closes the
     * console from inside its callback does not wait for itself.
     */
    @Test
    void closeWaitsForDeliveriesButNotItsOwn() throws Exception {
        WsConsole c = console(0);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger delivered = new AtomicInteger();
        c.start((b, off, len) -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            delivered.incrementAndGet();
        });
        Thread t = Thread.ofPlatform().start(() -> c.deliver(bytes("x")));
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        Thread closer = Thread.ofPlatform().start(c::close);
        // WAITING is the closer inside close, waiting for the delivery (close waits nowhere else).
        assertTrue(TestClient.waitUntil(() -> closer.getState() == Thread.State.WAITING), closer.getState().toString());
        assertFalse(c.isClosed(), "close finished during a delivery");
        assertEquals(0, delivered.get());
        release.countDown();
        closer.join(10_000);
        assertFalse(closer.isAlive());
        assertEquals(1, delivered.get());
        t.join(10_000);
        c.deliver(bytes("y"));
        assertEquals(1, delivered.get());

        WsConsole c2 = console(0);
        AtomicReference<WsConsole> self = new AtomicReference<>(c2);
        c2.start((b, off, len) -> self.get().close());
        c2.deliver(bytes("quit"));
        assertTrue(c2.isClosed());
    }

    /**
     * Not in rhyp (where it deadlocks): two deliveries whose sinks both close the console, each
     * while the other is still in its sink, do not wait for each other; both closes return.
     */
    @Test
    void twoSinksClosingTheConsoleAtOnce() throws Exception {
        WsConsole c = console(0);
        CyclicBarrier both = new CyclicBarrier(2);
        CountDownLatch closed = new CountDownLatch(2);
        c.start((b, off, len) -> {
            try {
                both.await(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            c.close();
            closed.countDown();
        });
        Thread a = Thread.ofPlatform().daemon().start(() -> c.deliver(bytes("a")));
        Thread b = Thread.ofPlatform().daemon().start(() -> c.deliver(bytes("b")));
        assertTrue(closed.await(10, TimeUnit.SECONDS), "the two closes waited for each other");
        a.join(10_000);
        b.join(10_000);
        assertFalse(a.isAlive() || b.isAlive());
        assertTrue(c.isClosed());
    }

    /** A sink that throws ends its delivery, so close does not wait for it forever. */
    @Test
    void aThrowingSinkEndsItsDelivery() {
        WsConsole c = console(0);
        c.start((b, off, len) -> {
            throw new IllegalStateException("sink fails (expected by the test)");
        });
        assertThrows(IllegalStateException.class, () -> c.deliver(bytes("x")));
        c.close();
        assertTrue(c.isClosed());
    }

    @Test
    void emptyTokenIsRefused() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> WsConsoleServer.bind("127.0.0.1", 0, new WsConsoleOptions().token("")));
        assertEquals("the access token is empty", e.getMessage());
    }

    @Test
    void optionsDefaultsAndBounds() {
        WsConsoleOptions o = new WsConsoleOptions();
        assertEquals(64 * 1024, o.scrollback());
        assertEquals(8, o.maxClients());
        assertEquals(256 * 1024, o.clientQueueLimit());
        assertEquals(1024 * 1024, o.maxMessage());
        assertEquals(Duration.ofSeconds(3), o.requestTimeout());
        assertEquals(64, o.maxConnections());
        assertEquals(Duration.ofSeconds(10), o.stallTimeout());
        assertTrue(o.servePage());
        assertNull(o.token());
        assertTrue(o.allowedOrigins().isEmpty());
        // The same lower bounds as rhyp's.
        o.clientQueueLimit(0).maxConnections(0).requestTimeout(Duration.ZERO).stallTimeout(Duration.ZERO);
        assertEquals(1, o.clientQueueLimit());
        assertEquals(1, o.maxConnections());
        assertEquals(Duration.ofMillis(1), o.requestTimeout());
        assertEquals(Duration.ofMillis(1), o.stallTimeout());
        assertThrows(IllegalArgumentException.class, () -> new WsConsoleOptions().scrollback(-1));
        assertEquals(WsConsoleOptions.MAX_MESSAGE_LIMIT, new WsConsoleOptions().maxMessage(Integer.MAX_VALUE).maxMessage());
        // The token is not shown.
        String shown = new WsConsoleOptions().token("s3cret").toString();
        assertFalse(shown.contains("s3cret"), shown);
        assertNotNull(shown);
        // The copy constructor copies (bind's use of it: WsServerTest.bindTakesACopyOfTheOptions).
        WsConsoleOptions mine = new WsConsoleOptions();
        WsConsoleOptions copy = new WsConsoleOptions(mine);
        mine.allowOrigin("http://a").scrollback(1);
        assertTrue(copy.allowedOrigins().isEmpty());
        assertEquals(64 * 1024, copy.scrollback());
    }
}
