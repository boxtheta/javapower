package org.boxtheta.javapower.wsconsole;

import static org.boxtheta.javapower.wsconsole.TestClient.BIN;
import static org.boxtheta.javapower.wsconsole.TestClient.CLOSE;
import static org.boxtheta.javapower.wsconsole.TestClient.CONT;
import static org.boxtheta.javapower.wsconsole.TestClient.KEY;
import static org.boxtheta.javapower.wsconsole.TestClient.PING;
import static org.boxtheta.javapower.wsconsole.TestClient.PONG;
import static org.boxtheta.javapower.wsconsole.TestClient.TEXT;
import static org.boxtheta.javapower.wsconsole.TestClient.TIMEOUT;
import static org.boxtheta.javapower.wsconsole.TestClient.bytes;
import static org.boxtheta.javapower.wsconsole.TestClient.encodeFrame;
import static org.boxtheta.javapower.wsconsole.TestClient.follow;
import static org.boxtheta.javapower.wsconsole.TestClient.get;
import static org.boxtheta.javapower.wsconsole.TestClient.hostPort;
import static org.boxtheta.javapower.wsconsole.TestClient.latin1;
import static org.boxtheta.javapower.wsconsole.TestClient.numbered;
import static org.boxtheta.javapower.wsconsole.TestClient.rawHttp;
import static org.boxtheta.javapower.wsconsole.TestClient.skippedNotice;
import static org.boxtheta.javapower.wsconsole.TestClient.statusOfUpgrade;
import static org.boxtheta.javapower.wsconsole.TestClient.tryConnect;
import static org.boxtheta.javapower.wsconsole.TestClient.upgradeRequest;
import static org.boxtheta.javapower.wsconsole.TestClient.waitUntil;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.boxtheta.javapower.papr.BufferCharBackend;
import org.boxtheta.javapower.papr.CharBackend.InputSink;
import org.boxtheta.javapower.papr.TeeCharBackend;
import org.boxtheta.javapower.wsconsole.TestClient.Close;
import org.boxtheta.javapower.wsconsole.TestClient.Frame;
import org.boxtheta.javapower.wsconsole.TestClient.HttpResponse;
import org.boxtheta.javapower.wsconsole.TestClient.Input;
import org.boxtheta.javapower.wsconsole.TestClient.Ws;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** End-to-end tests over real sockets: rhyp's {@code tests/ws_server.rs}, test for test. */
class WsServerTest extends ServerTestBase {
    private static final byte[] M = {1, 2, 3, 4};

    @Test
    void outputReachesTheClient() {
        Rig r = server();
        Ws ws = connect(r.addr(), "/console/0");
        waitClients(r.console(), 1);
        write(r.console(), "hello ");
        write(r.console(), "world");
        ws.expectOutput("hello world");
        write(r.console(), new byte[] {(byte) 0xff, 0x00, (byte) 0x80});
        ws.expectOutput(new byte[] {(byte) 0xff, 0x00, (byte) 0x80});
    }

    @Test
    void queuedOutputIsCoalesced() {
        Rig r = server();
        // Output written before the client connects is replayed as one frame.
        for (int i = 0; i < 100; i++) {
            write(r.console(), new byte[] {(byte) ('a' + i % 26)});
        }
        Ws ws = connect(r.addr(), "/console/0");
        Frame f = ws.recv();
        assertEquals(BIN, f.opcode());
        assertEquals(100, f.payload().length);
    }

    @Test
    void scrollbackIsReplayedUnlessReplay0() {
        Rig r = server(new WsConsoleOptions().scrollback(10));
        write(r.console(), "0123456789abc");
        assertEquals("3456789abc", latin1(r.console().scrollback()));
        Ws ws = connect(r.addr(), "/console/0");
        ws.expectOutput("3456789abc");
        Ws quiet = connect(r.addr(), "/console/0?replay=0");
        Ws quiet2 = connect(r.addr(), "/console/0?x=1&replay=false");
        waitClients(r.console(), 3);
        write(r.console(), "new");
        quiet.expectOutput("new");
        quiet2.expectOutput("new");
        ws.expectOutput("new");

        // Scrollback 0: nothing is kept or replayed.
        Rig r0 = server(new WsConsoleOptions().scrollback(0));
        write(r0.console(), "old");
        Ws ws0 = connect(r0.addr(), "/console/0");
        waitClients(r0.console(), 1);
        write(r0.console(), "new");
        ws0.expectOutput("new");
    }

    @Test
    void inputBinaryTextAndFragmented() {
        Rig r = server();
        Ws ws = connect(r.addr(), "/console/0");
        ws.send(true, BIN, bytes("ls\r"));
        r.input().expect(bytes("ls\r"));
        ws.send(true, TEXT, bytes("été"));
        r.input().expect(bytes("ls\rété"));
        // A fragmented binary message with a ping in between.
        ws.send(false, BIN, bytes("ab"));
        ws.send(false, CONT, new byte[0]);
        ws.send(true, PING, bytes("p"));
        ws.send(false, CONT, bytes("cd"));
        ws.send(true, CONT, bytes("ef"));
        Frame pong = ws.recv();
        assertEquals(PONG, pong.opcode());
        assertArrayEquals(bytes("p"), pong.payload());
        r.input().expect(bytes("ls\rétéabcdef"));
        // A fragmented text message split inside a character.
        byte[] e = bytes("€"); // 3 bytes
        ws.send(false, TEXT, Arrays.copyOf(e, 1));
        ws.send(true, CONT, Arrays.copyOfRange(e, 1, 3));
        r.input().expect(bytes("ls\rétéabcdef€"));
        // Large frames with 16- and 64-bit lengths.
        byte[] big = new byte[70_000];
        for (int i = 0; i < big.length; i++) {
            big[i] = (byte) (i % 251);
        }
        ByteArrayOutputStream want = new ByteArrayOutputStream();
        want.writeBytes(r.input().get());
        ws.send(true, BIN, Arrays.copyOf(big, 300));
        ws.send(true, BIN, big);
        want.write(big, 0, 300);
        want.writeBytes(big);
        assertTrue(waitUntil(() -> r.input().get().length == want.size()));
        assertArrayEquals(want.toByteArray(), r.input().get());
    }

    @Test
    void inputBeforeStartIsBuffered() {
        WsConsoleServer server = bind(new WsConsoleOptions());
        WsConsole console = server.addConsole();
        Ws ws = connect(server.localAddress(), "/console/0");
        ws.send(true, BIN, bytes("early"));
        byte[] xs = new byte[WsConsole.PENDING_INPUT_LIMIT];
        Arrays.fill(xs, (byte) 'x');
        ws.send(true, BIN, xs);
        // Wait until the reader has handled both frames: a ping is answered after them.
        ws.send(true, PING, bytes("sync"));
        assertEquals(PONG, ws.recv().opcode());
        Input input = new Input();
        console.start(input.sink());
        ws.send(true, BIN, bytes("late"));
        ByteArrayOutputStream want = new ByteArrayOutputStream();
        want.writeBytes(bytes("early"));
        want.write(xs, 0, WsConsole.PENDING_INPUT_LIMIT - 5);
        want.writeBytes(bytes("late"));
        input.expect(want.toByteArray());
    }

    @Test
    void twoClientsShareAConsole() {
        Rig r = server();
        Ws a = connect(r.addr(), "/console/0");
        Ws b = connect(r.addr(), "/console/0");
        waitClients(r.console(), 2);
        write(r.console(), "both");
        a.expectOutput("both");
        b.expectOutput("both");
        a.send(true, BIN, bytes("A"));
        r.input().expect(bytes("A"));
        b.send(true, BIN, bytes("B"));
        r.input().expect(bytes("AB"));
        // One leaving does not disturb the other.
        a.sendClose(1000, "");
        assertEquals(new Close(1000, ""), a.expectClose());
        waitClients(r.console(), 1);
        write(r.console(), "more");
        b.expectOutput("more");
    }

    @Test
    void twoConsolesAndLookupByName() {
        WsConsoleServer server = bind(new WsConsoleOptions());
        WsConsole c0 = server.addConsole();
        WsConsole c1 = server.addConsole("oc2.rpc.0");
        WsConsole c2 = server.addConsole("a b/c");
        WsConsole c3 = server.addConsole("7");
        WsConsole c4 = server.addConsole("0");
        assertEquals(1, c1.index());
        assertEquals("oc2.rpc.0", c1.name());
        assertEquals("/console/1", c1.path());
        Input i0 = new Input();
        Input i1 = new Input();
        c0.start(i0.sink());
        c1.start(i1.sink());
        InetSocketAddress addr = server.localAddress();
        Ws w0 = connect(addr, "/console/0");
        Ws w1 = connect(addr, "/console/oc2.rpc.0");
        waitClients(c0, 1);
        waitClients(c1, 1);
        write(c0, "zero");
        write(c1, "one");
        w0.expectOutput("zero");
        w1.expectOutput("one");
        w0.send(true, BIN, bytes("to0"));
        w1.send(true, BIN, bytes("to1"));
        i0.expect(bytes("to0"));
        i1.expect(bytes("to1"));

        // Percent-decoded names; digits are an index first, then a name.
        write(c2, "c2");
        connect(addr, "/console/a%20b%2Fc").expectOutput("c2");
        write(c3, "c3");
        connect(addr, "/console/7").expectOutput("c3");
        write(c4, "c4");
        connect(addr, "/console/0?replay=0");
        connect(addr, "/console/4").expectOutput("c4");
        write(c1, "!");
        connect(addr, "/console/%31").expectOutput("one!");

        for (String missing : new String[] {"/console/9", "/console/nope", "/console/", "/console/%zz",
            "/console/%ff"}) {
            assertEquals(404, tryConnect(addr, missing).err().status, missing);
        }
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> server.addConsole("oc2.rpc.0"));
        assertEquals("a console is already named \"oc2.rpc.0\"", e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> server.addConsole(""));
        assertEquals("console name is empty", e.getMessage());
        assertEquals(5, server.consoles().size());
    }

    @Test
    void pingAndPong() {
        Rig r = server();
        Ws ws = connect(r.addr(), "/console/0");
        ws.send(true, PING, new byte[0]);
        assertEquals(new Frame(true, PONG, new byte[0]), ws.recv());
        byte[] p = new byte[125];
        for (int i = 0; i < p.length; i++) {
            p[i] = (byte) i;
        }
        ws.send(true, PING, p);
        assertEquals(new Frame(true, PONG, p), ws.recv());
        // An unsolicited pong is ignored.
        ws.send(true, PONG, bytes("x"));
        ws.send(true, BIN, bytes("ok"));
        r.input().expect(bytes("ok"));
        write(r.console(), "still");
        ws.expectOutput("still");
    }

    @Test
    void clientInitiatedClose() {
        Rig r = server();
        Ws ws = connect(r.addr(), "/console/0");
        waitClients(r.console(), 1);
        ws.sendClose(1000, "bye");
        assertEquals(new Close(1000, ""), ws.expectClose());
        ws.expectEof();
        waitClients(r.console(), 0);

        // An application code is echoed; a close without a code is answered without one.
        ws = connect(r.addr(), "/console/0");
        ws.sendClose(4000, "app");
        assertEquals(new Close(4000, ""), ws.expectClose());
        ws = connect(r.addr(), "/console/0");
        ws.send(true, CLOSE, new byte[0]);
        assertEquals(new Close(null, ""), ws.expectClose());
        ws.expectEof();
    }

    @Test
    void serverInitiatedCloseByTheConsole() {
        Rig r = server();
        Ws ws = connect(r.addr(), "/console/0");
        waitClients(r.console(), 1);
        write(r.console(), "last words");
        r.console().close();
        ws.expectOutput("last words");
        assertEquals(new Close(1001, "console closed"), ws.expectClose());
        // Input after the server's close frame is not delivered.
        ws.send(true, BIN, bytes("ignored"));
        ws.sendClose(1001, "");
        ws.expectEof();
        waitClients(r.console(), 0);
        assertEquals(0, r.input().get().length);
        assertEquals(410, tryConnect(r.addr(), "/console/0").err().status);
        assertTrue(get(r.addr(), "/consoles").text().contains("\"closed\":true"));
    }

    /** A client that never answers the server's close frame is cut off after the closing timeout. */
    @Test
    void unansweredCloseTimesOut() {
        Rig r = server();
        Ws ws = connect(r.addr(), "/console/0");
        waitClients(r.console(), 1);
        long t = System.nanoTime();
        r.console().close();
        assertEquals(1001, ws.expectClose().code());
        waitClients(r.console(), 0);
        assertTrue(System.nanoTime() - t < Duration.ofSeconds(6).toNanos());
    }

    private void expectFailure(InetSocketAddress addr, byte[] frames, int code) {
        Ws ws = connect(addr, "/console/0?replay=0");
        ws.sendRaw(frames);
        Close c = ws.expectClose();
        assertEquals(code, c.code(), c.reason());
        ws.expectEof();
        // rhyp's client is dropped here, which closes it; the server then stops lingering.
        ws.close();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    @Test
    void protocolErrors() {
        Rig r = server(new WsConsoleOptions().maxMessage(1000));
        InetSocketAddress addr = r.addr();
        // Unmasked frame.
        expectFailure(addr, encodeFrame(0x82, bytes("x"), null), 1002);
        // Reserved bits, reserved opcodes.
        expectFailure(addr, encodeFrame(0xC2, bytes("x"), M), 1002);
        expectFailure(addr, encodeFrame(0x83, bytes("x"), M), 1002);
        expectFailure(addr, encodeFrame(0x8B, bytes("x"), M), 1002);
        // Fragmented or over-long control frames.
        expectFailure(addr, encodeFrame(0x09, bytes("x"), M), 1002);
        expectFailure(addr, encodeFrame(0x89, new byte[126], M), 1002);
        // Continuation without a message; a new message inside a fragmented one.
        expectFailure(addr, encodeFrame(0x80, bytes("x"), M), 1002);
        expectFailure(addr, concat(encodeFrame(0x02, bytes("x"), M), encodeFrame(0x82, bytes("y"), M)), 1002);
        // Bad close frames.
        expectFailure(addr, encodeFrame(0x88, new byte[] {3}, M), 1002);
        expectFailure(addr, encodeFrame(0x88, new byte[] {0x03, (byte) 0xed}, M), 1002); // 1005
        expectFailure(addr, encodeFrame(0x88, new byte[] {3, (byte) 232, (byte) 0xff}, M), 1007);
        // Text that is not UTF-8.
        expectFailure(addr, encodeFrame(0x81, new byte[] {(byte) 0xc3, 0x28}, M), 1007);
        // Over the message limit: one frame, judged by its header alone, and a fragmented message.
        expectFailure(addr, encodeFrame(0x82, new byte[0], M, 1001), 1009);
        expectFailure(addr, encodeFrame(0x82, new byte[0], M, 0x7fff_ffff_ffff_ffffL), 1009);
        expectFailure(addr, concat(encodeFrame(0x02, new byte[600], M), encodeFrame(0x80, new byte[401], M)), 1009);
        // A continuation whose declared length overflows when added to the message so far.
        expectFailure(addr, concat(encodeFrame(0x02, bytes("x"), M), encodeFrame(0x80, new byte[0], M, Long.MAX_VALUE)),
                1009);
        expectFailure(addr, concat(encodeFrame(0x02, new byte[256], M),
                encodeFrame(0x80, new byte[0], M, Long.MAX_VALUE - 100), new byte[100_000]), 1009);
        // A 64-bit length with the top bit set.
        expectFailure(addr, encodeFrame(0x82, new byte[0], M, Long.MIN_VALUE), 1002);
        // Lengths not in their shortest encoding, on a data frame and on a ping.
        expectFailure(addr, new byte[] {(byte) 0x82, (byte) 0xfe, 0, 5, 1, 2, 3, 4, 'h', 'e', 'l', 'l', 'o'}, 1002);
        expectFailure(addr, new byte[] {(byte) 0x82, (byte) 0xff, 0, 0, 0, 0, 0, 0, 0, 1, 1, 2, 3, 4, 'x'}, 1002);
        expectFailure(addr, new byte[] {(byte) 0x89, (byte) 0xfe, 0, 1, 1, 2, 3, 4, 'p'}, 1002);
        assertEquals(0, r.input().get().length, latin1(r.input().get()));
        // Exactly the limit is fine.
        Ws ws = connect(addr, "/console/0");
        byte[] k = new byte[1000];
        Arrays.fill(k, (byte) 'k');
        ws.send(true, BIN, k);
        r.input().expect(k);
        ws.close();
        waitClients(r.console(), 0);
    }

    /** The default message limit is 1 MiB. */
    @Test
    void defaultMessageLimit() {
        Rig r = server();
        expectFailure(r.addr(), encodeFrame(0x82, new byte[0], new byte[] {9, 9, 9, 9}, (1 << 20) + 1), 1009);
        Ws ws = connect(r.addr(), "/console/0");
        byte[] big = new byte[1 << 20];
        Arrays.fill(big, (byte) 'z');
        ws.send(true, BIN, big);
        assertTrue(waitUntil(() -> r.input().get().length == big.length));
    }

    @Test
    void originChecks() {
        Rig r = server(new WsConsoleOptions().allowOrigin("https://Console.Example"));
        InetSocketAddress addr = r.addr();
        int port = addr.getPort();
        // Native clients send no Origin.
        connect(addr, "/console/0");
        // Same origin as the Host header (the built-in page).
        assertTrue(tryConnect(addr, "/console/0", "Origin: http://" + hostPort(addr)).isOk());
        // Another page.
        assertEquals(403, tryConnect(addr, "/console/0", "Origin: http://evil.example").err().status);
        assertEquals(403, tryConnect(addr, "/console/0", "Origin: null").err().status);
        // The listed origin, case-insensitively.
        assertTrue(tryConnect(addr, "/console/0", "Origin: https://console.example").isOk());
        // DNS rebinding: a page on a name the attacker controls is "same origin" with itself.
        String host = "evil.example:" + port;
        String req = upgradeRequest(addr, "/console/0", "Origin: http://" + host)
                .replace("Host: " + hostPort(addr), "Host: " + host);
        assertEquals(403, rawHttp(addr, req).status);
        // localhost is fine.
        req = upgradeRequest(addr, "/console/0", "Origin: http://localhost:" + port)
                .replace("Host: " + hostPort(addr), "Host: localhost:" + port);
        assertEquals(101, statusOfUpgrade(addr, req));
        // The page and the list from a browser (Sec-Fetch-Site, no Origin).
        assertEquals(200, get(addr, "/", "Sec-Fetch-Site: none").status);
        HttpResponse resp = rawHttp(addr, "GET /consoles HTTP/1.1\r\nHost: " + host
                + "\r\nSec-Fetch-Site: same-origin\r\n\r\n");
        assertEquals(403, resp.status);
        assertEquals(403, get(addr, "/consoles", "Origin: http://evil.example").status);
    }

    @Test
    void tokenChecks() {
        Rig r = server(new WsConsoleOptions().token("s3cr+t"));
        InetSocketAddress addr = r.addr();
        for (String path : new String[] {"/", "/consoles", "/console/0", "/nothing"}) {
            HttpResponse resp = get(addr, path);
            assertEquals(401, resp.status, path);
            assertEquals("Bearer", resp.header("www-authenticate"));
        }
        assertEquals(401, tryConnect(addr, "/console/0?token=wrong").err().status);
        assertEquals(401, tryConnect(addr, "/console/0?token=s3cr%2B").err().status);
        assertEquals(401, tryConnect(addr, "/console/0", "Authorization: Bearer s3cr+tt").err().status);
        assertEquals(401, tryConnect(addr, "/console/0", "Authorization: Basic s3cr+t").err().status);
        Ws a = keep(tryConnect(addr, "/console/0", "Authorization: Bearer s3cr+t").ok());
        Ws b = connect(addr, "/console/0?token=s3cr%2Bt");
        Ws c = connect(addr, "/console/0?token=s3cr+t");
        a.send(true, BIN, bytes("a"));
        r.input().expect(bytes("a"));
        b.send(true, BIN, bytes("b"));
        r.input().expect(bytes("ab"));
        c.send(true, BIN, bytes("c"));
        r.input().expect(bytes("abc"));
        assertEquals(200, get(addr, "/consoles?token=s3cr%2bt").status);
        // With a token, a browser reaching the server by a host name only needs the same origin.
        String host = "vm.example:" + addr.getPort();
        String req = upgradeRequest(addr, "/console/0?token=s3cr+t", "Origin: http://" + host)
                .replace("Host: " + hostPort(addr), "Host: " + host);
        assertEquals(101, statusOfUpgrade(addr, req));
        // ...but still not another origin.
        assertEquals(403, tryConnect(addr, "/console/0?token=s3cr+t", "Origin: http://evil.example").err().status);
    }

    /** A client that accepts no data at all is dropped after the stall timeout, and write never waits for it. */
    @Test
    void stalledClientIsDroppedWithoutBlockingWrite() {
        // A write that waited for the stalled client would last at least the stall timeout, so the
        // bound on the slowest write is half of it: well clear of a scheduler stall on a loaded
        // machine, and still failing if write ever blocks on the client.
        Duration stall = Duration.ofSeconds(2);
        Rig r = server(new WsConsoleOptions().clientQueueLimit(64 * 1024).stallTimeout(stall));
        Ws stalled = connect(r.addr(), "/console/0");
        waitClients(r.console(), 1);
        byte[] chunk = new byte[4096];
        Arrays.fill(chunk, (byte) '#');
        long worst = 0;
        long start = System.nanoTime();
        long written = 0;
        while (r.console().clientCount() == 1 && System.nanoTime() - start < TIMEOUT.toNanos()) {
            long t = System.nanoTime();
            write(r.console(), chunk);
            worst = Math.max(worst, System.nanoTime() - t);
            written += chunk.length;
            if (written % (1 << 20) == 0) {
                TestClient.sleep(1);
            }
        }
        long total = System.nanoTime() - start;
        assertEquals(0, r.console().clientCount(), "stalled client never dropped");
        assertTrue(worst < stall.toNanos() / 2,
                "a write took " + worst / 1_000_000 + " ms (" + written + " bytes in " + total / 1_000_000 + " ms)");
        // The client sees output and then the end of the stream, without a close frame (the writer
        // was stuck in the middle of a frame).
        long seen = 0;
        Frame f;
        while ((f = stalled.recv()) != null) {
            assertNotEquals(CLOSE, f.opcode(), f.toString());
            seen += f.payload().length;
        }
        assertTrue(seen < written);
        write(r.console(), "more");
    }

    /**
     * A client that keeps up is not disturbed by one that does not read at all: the stalled one
     * is dropped, and the reading one stays connected and receives the output in order (every
     * byte checked against what was written, skipped stretches accounted for).
     */
    @Test
    void stalledClientDoesNotDisturbOthers() throws Exception {
        // The stall timeout is long enough that the reading client is not dropped as stalled when
        // its thread is held up for a while on a loaded machine.
        Rig r = server(new WsConsoleOptions().clientQueueLimit(1 << 20).stallTimeout(Duration.ofSeconds(2)));
        Ws stalled = connect(r.addr(), "/console/0");
        Ws fast = connect(r.addr(), "/console/0?replay=0");
        waitClients(r.console(), 2);
        // The output's length is known once the stalled client is gone; the reader checks it
        // after each frame, and the last chunk is written only after it is set.
        AtomicLong end = new AtomicLong(Long.MAX_VALUE);
        CompletableFuture<long[]> reader = CompletableFuture.supplyAsync(() -> follow(fast, end::get));
        int chunk = 4096;
        long written = 0;
        long start = System.nanoTime();
        // Paced so that a reading client keeps up; the stalled one fills its socket and stalls.
        while (r.console().clientCount() == 2 && System.nanoTime() - start < TIMEOUT.toNanos()) {
            write(r.console(), numbered(written, chunk));
            written += chunk;
            if (written % (64 * 1024) == 0) {
                TestClient.sleep(1);
            }
        }
        assertEquals(1, r.console().clientCount(), "the stalled client was not dropped");
        end.set(written + chunk);
        write(r.console(), numbered(written, chunk));
        long[] got = reader.get(TIMEOUT.toSeconds() * 3, TimeUnit.SECONDS);
        assertEquals(written + chunk, got[0] + got[1]);
        // The client that is left is the reading one, still connected.
        write(r.console(), "after");
        fast.expectOutput("after");
        stalled.close();
    }

    /** bind copies the options: changing them afterwards does not reach the running server. */
    @Test
    void bindTakesACopyOfTheOptions() {
        WsConsoleOptions mine = new WsConsoleOptions().maxClients(1);
        WsConsoleServer server = bind(mine);
        WsConsole c = server.addConsole();
        mine.token("now-a-token-1234").maxClients(5).scrollback(1).allowOrigin("http://evil.example");
        assertEquals(200, get(server.localAddress(), "/consoles").status, "the token reached the server");
        assertEquals(403, get(server.localAddress(), "/consoles", "Origin: http://evil.example").status);
        write(c, "0123456789");
        assertEquals("0123456789", latin1(c.scrollback()));
        connect(server.localAddress(), "/console/0");
        waitClients(c, 1);
        assertEquals(503, tryConnect(server.localAddress(), "/console/0").err().status);
        assertNull(server.options().token());
    }

    /** Whether this host can listen on the IPv6 loopback address. */
    private static boolean hasIpv6Loopback() {
        try (ServerSocketChannel s = ServerSocketChannel.open(StandardProtocolFamily.INET6)) {
            s.bind(new InetSocketAddress(InetAddress.getByName("::1"), 0));
            return true;
        } catch (IOException | UnsupportedOperationException e) {
            return false;
        }
    }

    /** Whether a TCP connection to {@code addr} is accepted (by anyone). */
    private static boolean connects(InetSocketAddress addr) {
        try (Socket s = new Socket()) {
            s.connect(addr, (int) TIMEOUT.toMillis());
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * The token of the wildcard tests, which listen on every address of the host while they run:
     * 128 random bits, new on every run and never printed.
     */
    private static final String WILDCARD_TOKEN = TestClient.randomToken();

    /** GET /consoles on {@code addr} (any address family) with the wildcard tests' token. */
    private static int consolesStatus(InetSocketAddress addr) {
        String host = addr.getAddress() instanceof java.net.Inet6Address ? "[::1]" : "127.0.0.1";
        return rawHttp(addr, "GET /consoles HTTP/1.1\r\nHost: " + host + ":" + addr.getPort()
                + "\r\nAuthorization: Bearer " + WILDCARD_TOKEN + "\r\n\r\n").status;
    }

    /**
     * The IPv4 wildcard listens on IPv4 only, as rhyp's does (the JDK's default socket would be
     * dual-stack). The servers here carry a token, since a wildcard is reachable from other hosts.
     */
    @Test
    void ipv4WildcardListensOnIpv4Only() throws Exception {
        WsConsoleServer s = WsConsoleServer.bind("0.0.0.0", 0, new WsConsoleOptions().token(WILDCARD_TOKEN));
        try {
            InetSocketAddress a = s.localAddress();
            assertTrue(a.getAddress() instanceof java.net.Inet4Address && a.getAddress().isAnyLocalAddress(), a.toString());
            int port = a.getPort();
            assertEquals(200, consolesStatus(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)));
            Assumptions.assumeTrue(hasIpv6Loopback(), "no IPv6 loopback on this host");
            assertFalse(connects(new InetSocketAddress(InetAddress.getByName("::1"), port)), "listening on IPv6 too");
        } finally {
            s.close();
        }
    }

    /**
     * The IPv6 wildcard listens on IPv6 and, as Rust's listener does on Linux by default, on
     * IPv4 as well.
     */
    @Test
    void ipv6WildcardListensOnBothFamilies() throws Exception {
        Assumptions.assumeTrue(hasIpv6Loopback(), "no IPv6 loopback on this host");
        WsConsoleServer s = WsConsoleServer.bind("::", 0, new WsConsoleOptions().token(WILDCARD_TOKEN));
        try {
            InetSocketAddress a = s.localAddress();
            assertTrue(a.getAddress() instanceof java.net.Inet6Address && a.getAddress().isAnyLocalAddress(), a.toString());
            int port = a.getPort();
            assertEquals(200, consolesStatus(new InetSocketAddress(InetAddress.getByName("::1"), port)));
            assertEquals(200, consolesStatus(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)));
        } finally {
            s.close();
        }
    }

    /** A specific address of one family listens there only; a name is tried address by address. */
    @Test
    void loopbackAddressesListenOnTheirFamily() throws Exception {
        WsConsoleServer v4 = bind(new WsConsoleOptions());
        int port = v4.localAddress().getPort();
        assertEquals(200, get(v4.localAddress(), "/consoles").status);
        if (hasIpv6Loopback()) {
            assertFalse(connects(new InetSocketAddress(InetAddress.getByName("::1"), port)));
        }
        // localhost resolves to a loopback address; whichever is bound first is used.
        WsConsoleServer named = WsConsoleServer.bind("localhost", 0, new WsConsoleOptions());
        try {
            assertTrue(named.localAddress().getAddress().isLoopbackAddress(), named.localAddress().toString());
        } finally {
            named.close();
        }
        assertThrows(java.net.UnknownHostException.class,
                () -> WsConsoleServer.bind("no-such-host.invalid", 0, new WsConsoleOptions()));
    }

    /**
     * A connection thread whose interrupt flag is set (here by the sink, on that thread) keeps
     * reading without spinning: while the client is idle, its reader waits once instead of
     * waking up again and again, and the connection works as before.
     */
    @Test
    void interruptedReaderDoesNotSpin() {
        WsConsoleServer server = bind(new WsConsoleOptions());
        WsConsole console = server.addConsole();
        Input input = new Input();
        console.start((b, off, len) -> {
            Thread.currentThread().interrupt();
            input.add(b, off, len);
        });
        Ws ws = connect(server.localAddress(), "/console/0");
        ws.send(true, BIN, bytes("a"));
        input.expect(bytes("a"));
        // A pong shows the reader went past the delivery; then it waits for the client.
        ws.send(true, PING, bytes("p"));
        assertEquals(PONG, ws.recv().opcode());
        long before = Wire.WAITS.sum();
        TestClient.sleep(300);
        long waits = Wire.WAITS.sum() - before;
        // A spinning reader would wait (and return at once) thousands of times in that time.
        assertTrue(waits < 20, waits + " waits while idle");
        ws.send(true, BIN, bytes("b"));
        input.expect(bytes("ab"));
        write(console, "out");
        ws.expectOutput("out");
    }

    /** Interrupting the accept thread does not close the listener or make the thread spin. */
    @Test
    void interruptedAcceptThreadKeepsListening() {
        Rig r = server();
        Thread accept = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().equals("javapower-ws-accept")).findFirst().orElseThrow();
        for (int i = 0; i < 3; i++) {
            accept.interrupt();
            assertEquals(200, get(r.addr(), "/consoles").status);
        }
        assertFalse(r.server().isClosed());
        // Interrupted and then idle, the accept thread waits once instead of again and again.
        accept.interrupt();
        long before = WsConsoleServer.ACCEPT_WAITS.sum();
        TestClient.sleep(300);
        long waits = WsConsoleServer.ACCEPT_WAITS.sum() - before;
        assertTrue(waits < 20, waits + " accept waits while idle");
        assertEquals(200, get(r.addr(), "/consoles").status);
    }

    /**
     * A throwable while a connection is taken (an OutOfMemoryError here, made by a test hook)
     * closes that connection and leaves the server whole: still listening, no connection
     * counted, and the next client served.
     */
    @Test
    void errorInTheAcceptPathLeavesTheServerWhole() throws IOException {
        Rig r = server();
        AtomicInteger faults = new AtomicInteger(2);
        WsConsoleServer.acceptHook = s -> {
            if (faults.getAndDecrement() > 0) {
                throw new OutOfMemoryError("made by the test");
            }
        };
        try {
            for (int i = 0; i < 2; i++) {
                try (Socket s = TestClient.open(r.addr())) {
                    s.getOutputStream().write(bytes("GET /consoles HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"));
                    byte[] got;
                    try {
                        got = s.getInputStream().readAllBytes();
                    } catch (IOException e) {
                        got = new byte[0]; // reset
                    }
                    assertEquals(0, got.length, latin1(got));
                }
            }
            assertEquals(200, get(r.addr(), "/consoles").status);
            Ws ws = connect(r.addr(), "/console/0");
            ws.send(true, BIN, bytes("ok"));
            r.input().expect(bytes("ok"));
            assertFalse(r.server().isClosed());
            ws.close();
            assertTrue(waitUntil(() -> r.server().connectionCount() == 0), r.server().connectionCount() + " connections");
        } finally {
            WsConsoleServer.acceptHook = null;
        }
    }

    /**
     * An Error from a sink (on a connection thread) ends that connection and frees its console
     * slot and its place in the connection count, like an exception.
     */
    @Test
    void errorInAConnectionThreadFreesItsSlot() {
        WsConsoleServer server = bind(new WsConsoleOptions().maxClients(1));
        WsConsole console = server.addConsole();
        Input input = new Input();
        console.start((b, off, len) -> {
            if (len == 4 && b[off] == 'b') {
                throw new OutOfMemoryError("made by the test");
            }
            input.add(b, off, len);
        });
        Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {});
        try {
            Ws ws = connect(server.localAddress(), "/console/0");
            waitClients(console, 1);
            ws.send(true, BIN, bytes("boom"));
            waitClients(console, 0);
            assertTrue(waitUntil(() -> server.connectionCount() == 0));
            Ws again = connect(server.localAddress(), "/console/0");
            again.send(true, BIN, bytes("ok"));
            input.expect(bytes("ok"));
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(old);
        }
    }

    /**
     * Not in rhyp (where it deadlocks): a sink that closes the server while start is handing it
     * the input that came before, with another client's input arriving meanwhile. start does not
     * hold the console's lock while it calls the sink, so that input is taken (and delivered
     * after the earlier input) instead of blocking its connection thread, which the server's
     * close waits for.
     */
    @Test
    void sinkClosesTheServerWhileStartDeliversPendingInput() throws Exception {
        WsConsoleServer server = bind(new WsConsoleOptions());
        WsConsole console = server.addConsole();
        InetSocketAddress addr = server.localAddress();
        Ws a = connect(addr, "/console/0");
        Ws b = connect(addr, "/console/0");
        a.send(true, BIN, bytes("early"));
        a.send(true, PING, bytes("sync"));
        assertEquals(PONG, a.recv().opcode());
        Input input = new Input();
        AtomicBoolean first = new AtomicBoolean(true);
        InputSink sink = (d, off, len) -> {
            input.add(d, off, len);
            if (first.getAndSet(false)) {
                // Another client's input while this call is in progress: its reader gets past it
                // (the pong follows the delivery) instead of waiting for this call to end.
                b.send(true, BIN, bytes("late"));
                b.send(true, PING, bytes("sync"));
                assertEquals(PONG, b.recv().opcode());
                // Both clients answer the server's close frame, so that the close can finish.
                CompletableFuture<Void> answer = CompletableFuture.runAsync(() -> {
                    for (Ws ws : new Ws[] {a, b}) {
                        assertEquals(1001, ws.expectClose().code());
                        ws.sendClose(1001, "");
                    }
                });
                server.close();
                answer.join();
            }
        };
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> console.start(sink));
        assertTrue(server.isClosed());
        input.expect(bytes("earlylate"));
    }

    /**
     * Not in rhyp (where it deadlocks): one client's sink closes the console while another's
     * closes the server, both while the other is still in its sink. Neither close waits for the
     * other's sink call, and both finish.
     */
    @Test
    void sinksClosingTheConsoleAndTheServerAtOnce() throws Exception {
        WsConsoleServer server = bind(new WsConsoleOptions());
        WsConsole console = server.addConsole();
        CyclicBarrier both = new CyclicBarrier(2);
        CountDownLatch returned = new CountDownLatch(2);
        console.start((d, off, len) -> {
            try {
                both.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            if (d[off] == 'c') {
                console.close();
            } else {
                server.close();
            }
            returned.countDown();
        });
        InetSocketAddress addr = server.localAddress();
        Ws a = connect(addr, "/console/0");
        Ws b = connect(addr, "/console/0");
        waitClients(console, 2);
        a.send(true, BIN, bytes("c"));
        b.send(true, BIN, bytes("s"));
        // Each client gets a close frame (from the console or the server) and answers it.
        for (Ws ws : new Ws[] {a, b}) {
            assertEquals(1001, ws.expectClose().code());
            ws.sendClose(1001, "");
        }
        assertTrue(returned.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS), "a close did not return");
        assertTrue(console.isClosed());
        assertTrue(server.isClosed());
    }

    /**
     * close ends every connection: WebSockets get 1001, a connection still sending its request is
     * cut, and the call returns although one client never answers.
     */
    @Test
    void serverCloseWithClientsConnected() throws Exception {
        Rig r = server();
        InetSocketAddress addr = r.addr();
        Ws a = connect(addr, "/console/0");
        Ws b = connect(addr, "/console/0");
        Ws mute = connect(addr, "/console/0");
        Socket idle = keep(TestClient.open(addr));
        idle.getOutputStream().write(bytes("GET /consoles HTTP/1.1\r\n"));
        waitClients(r.console(), 3);
        long t0 = System.nanoTime();
        CompletableFuture<Close[]> replier = CompletableFuture.supplyAsync(() -> {
            Close ca = a.expectClose();
            a.sendClose(1001, "");
            a.expectEof();
            Close cb = b.expectClose();
            b.sendClose(1001, "");
            return new Close[] {ca, cb};
        });
        r.server().close();
        long elapsed = System.nanoTime() - t0;
        assertTrue(elapsed < Duration.ofSeconds(8).toNanos(), "close took " + elapsed / 1_000_000 + " ms");
        Close[] got = replier.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        assertEquals(new Close(1001, "server closing"), got[0]);
        assertEquals(1001, got[1].code());
        assertEquals(1001, mute.expectClose().code());
        mute.expectEof();
        byte[] rest;
        try {
            rest = idle.getInputStream().readAllBytes();
        } catch (IOException e) {
            rest = new byte[0]; // reset
        }
        assertEquals(0, rest.length);
        waitClients(r.console(), 0);
        assertTrue(r.server().isClosed());
        r.server().close(); // idempotent
        assertThrows(IOException.class, () -> new Socket(addr.getAddress(), addr.getPort()).close(), "still listening");
        // The console still works as a backend.
        write(r.console(), "after");
        assertTrue(latin1(r.console().scrollback()).endsWith("after"));
    }

    /**
     * rhyp's {@code dropping_the_server_closes_it}: Java has no destructor, so the server is an
     * {@link AutoCloseable} and leaving a try-with-resources block closes it.
     */
    @Test
    void leavingTryWithResourcesClosesTheServer() throws Exception {
        InetSocketAddress addr;
        CompletableFuture<Close> t;
        try (WsConsoleServer server = WsConsoleServer.bind("127.0.0.1", 0, new WsConsoleOptions())) {
            server.addConsole().start((b, off, len) -> {});
            addr = server.localAddress();
            Ws ws = connect(addr, "/console/0");
            t = CompletableFuture.supplyAsync(() -> {
                Close c = ws.expectClose();
                ws.sendClose(1001, "");
                return c;
            });
        }
        assertEquals(1001, t.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS).code());
        assertThrows(IOException.class, () -> new Socket(addr.getAddress(), addr.getPort()).close());
    }

    @Test
    void teeExposesOneConsoleOnTwoBackends() {
        WsConsoleServer server = bind(new WsConsoleOptions());
        BufferCharBackend local = new BufferCharBackend();
        WsConsole wsConsole = server.addConsole();
        TeeCharBackend tee = new TeeCharBackend(local, wsConsole);
        Input input = new Input();
        tee.start(input.sink());
        Ws ws = connect(server.localAddress(), "/console/0");
        waitClients(wsConsole, 1);
        byte[] boot = bytes("boot");
        tee.write(boot, 0, boot.length);
        assertEquals("boot", local.output());
        ws.expectOutput("boot");
        local.type("1");
        input.expect(bytes("1"));
        ws.send(true, TEXT, bytes("2"));
        input.expect(bytes("12"));
        tee.close();
        assertEquals(1001, ws.expectClose().code());
    }

    @Test
    void consolesJson() {
        WsConsoleServer server = bind(new WsConsoleOptions());
        InetSocketAddress addr = server.localAddress();
        assertEquals("[]\n", get(addr, "/consoles").text());
        WsConsole c0 = server.addConsole();
        server.addConsole("rpc \"x\"");
        connect(addr, "/console/0");
        waitClients(c0, 1);
        HttpResponse r = get(addr, "/consoles");
        assertEquals(200, r.status);
        assertEquals("application/json", r.header("content-type"));
        assertEquals("[{\"index\":0,\"name\":null,\"path\":\"/console/0\",\"clients\":1,\"closed\":false},"
                + "{\"index\":1,\"name\":\"rpc \\\"x\\\"\",\"path\":\"/console/1\",\"clients\":0,\"closed\":false}]\n",
                r.text());
    }

    @Test
    void httpErrorsAndThePage() throws Exception {
        // Long enough that a connection thread held up on a loaded machine still reads a whole
        // request in time; the slow client at the end waits for it.
        Rig r = server(new WsConsoleOptions().requestTimeout(Duration.ofSeconds(2)));
        InetSocketAddress addr = r.addr();
        HttpResponse page = get(addr, "/");
        assertEquals(200, page.status);
        assertTrue(page.header("content-type").startsWith("text/html"));
        assertTrue(page.text().contains("<title>javapower consoles</title>"));
        assertFalse(page.text().contains("http://") || page.text().contains("https://"), "no external resources");
        HttpResponse head = rawHttp(addr, "HEAD / HTTP/1.1\r\nHost: " + hostPort(addr) + "\r\n\r\n");
        assertEquals(200, head.status);
        assertEquals(0, head.body.length);
        assertEquals(String.valueOf(page.body.length), head.header("content-length"));

        assertEquals(404, get(addr, "/index.html").status);
        assertEquals(404, get(addr, "/console").status);
        HttpResponse post = rawHttp(addr, "POST /consoles HTTP/1.1\r\nHost: " + hostPort(addr)
                + "\r\nContent-Length: 0\r\n\r\n");
        assertEquals(405, post.status);
        // A WebSocket path without an upgrade, or with the wrong version or key.
        HttpResponse resp = get(addr, "/console/0");
        assertEquals(426, resp.status);
        assertEquals("13", resp.header("sec-websocket-version"));
        resp = rawHttp(addr, upgradeRequest(addr, "/console/0").replace("Version: 13", "Version: 8"));
        assertEquals(426, resp.status);
        assertEquals("13", resp.header("sec-websocket-version"));
        for (String key : new String[] {"short", "dGhlIHNhbXBsZSBub25jZQ", "AAAAAAAAAAAAAAAAAAAAAAAA"}) {
            assertEquals(400, rawHttp(addr, upgradeRequest(addr, "/console/0").replace(KEY, key)).status, key);
        }
        assertEquals(400, rawHttp(addr, upgradeRequest(addr, "/console/0").replace("HTTP/1.1", "HTTP/1.0")).status);
        // Garbage, an oversized head, a slow client.
        assertEquals(400, rawHttp(addr, new byte[] {0x16, 0x03, 0x01, 0x02, 0x00, 0x01, 0x00, 0x01, (byte) 0xfc, 0x03,
            0x03, '\r', '\n', '\r', '\n'}).status);
        String huge = "GET / HTTP/1.1\r\nX: " + "a".repeat(10_000) + "\r\n\r\n";
        assertEquals(431, rawHttp(addr, huge).status);
        try (Socket endless = TestClient.open(addr)) {
            endless.getOutputStream().write(bytes("GET / HTTP/1.1\r\n"));
            String got = new String(endless.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(got.startsWith("HTTP/1.1 408 "), got);
        }

        // Without the page, / is 404.
        Rig noPage = server(new WsConsoleOptions().servePage(false));
        assertEquals(404, get(noPage.addr(), "/").status);
    }

    /** Idle and garbage connections do not hold up others. */
    @Test
    void idleConnectionsDoNotBlockTheServer() throws IOException {
        Rig r = server();
        List<Socket> idle = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            idle.add(TestClient.open(r.addr()));
        }
        Ws ws = connect(r.addr(), "/console/0");
        waitClients(r.console(), 1);
        write(r.console(), "ok");
        ws.expectOutput("ok");
        for (Socket s : idle) {
            s.close();
        }
    }

    @Test
    void clientLimitPerConsole() {
        Rig r = server(new WsConsoleOptions().maxClients(2));
        Ws a = connect(r.addr(), "/console/0");
        connect(r.addr(), "/console/0");
        waitClients(r.console(), 2);
        assertEquals(503, tryConnect(r.addr(), "/console/0").err().status);
        a.close();
        waitClients(r.console(), 1);
        connect(r.addr(), "/console/0");
    }

    /** A client may send its first frame right behind the handshake. */
    @Test
    void framesPipelinedAfterTheHandshake() throws IOException {
        Rig r = server();
        Socket s = keep(TestClient.open(r.addr()));
        OutputStream out = s.getOutputStream();
        out.write(concat(bytes(upgradeRequest(r.addr(), "/console/0")),
                encodeFrame(0x82, bytes("fast"), new byte[] {5, 6, 7, 8})));
        r.input().expect(bytes("fast"));
    }

    /**
     * Output written just before the console closes reaches the client, followed by the close
     * frame, even when the close arrives while the writer is sending.
     */
    @Test
    void closeRightAfterOutputKeepsTheOutput() {
        WsConsoleServer server = bind(new WsConsoleOptions());
        for (int i = 0; i < 50; i++) {
            WsConsole console = server.addConsole();
            Ws ws = connect(server.localAddress(), "/console/" + i);
            waitClients(console, 1);
            byte[] big = new byte[1000 * (i % 5)];
            Arrays.fill(big, (byte) '.');
            write(console, big);
            write(console, "last");
            console.close();
            ws.expectOutput(concat(big, bytes("last")));
            assertEquals(1001, ws.expectClose().code(), "iteration " + i);
            ws.sendClose(1001, "");
            ws.expectEof();
        }
    }

    /** Not in rhyp: close leaves no thread of the server behind. */
    @Test
    void closeReleasesEveryThread() {
        Rig r = server();
        connect(r.addr(), "/console/0");
        keep(TestClient.open(r.addr()));
        waitClients(r.console(), 1);
        // The accept thread, two connection threads and the WebSocket's writer.
        assertTrue(waitUntil(() -> serverThreads() >= 4), serverThreads() + " threads");
        r.server().close();
        // When close returns, every thread of the server has ended: no waiting.
        assertEquals(0, serverThreads(), "threads left when close returned");
        assertNull(threadNamed("javapower-ws-accept"));
    }

    /**
     * A close from outside, after an earlier close made from a sink (which cannot wait for its
     * own connection thread), still returns only once every thread of the server has ended:
     * here it waits while that sink, its own close done, stays in the sink.
     */
    @Test
    void closeAfterACloseFromASinkWaitsForEveryThread() throws Exception {
        WsConsoleServer srv = bind(new WsConsoleOptions());
        WsConsole console = srv.addConsole();
        CountDownLatch closedFromSink = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> sinkThread = new AtomicReference<>();
        console.start((b, off, len) -> {
            sinkThread.set(Thread.currentThread());
            srv.close();
            closedFromSink.countDown();
            try {
                release.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
        Ws ws = connect(srv.localAddress(), "/console/0");
        waitClients(console, 1);
        ws.send(true, BIN, bytes("quit"));
        assertTrue(closedFromSink.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
        Thread closer = Thread.ofPlatform().start(srv::close);
        try {
            // The outside close waits (in a join) for the sink's thread, still in the sink.
            assertTrue(waitUntil(() -> closer.getState() == Thread.State.WAITING
                    || closer.getState() == Thread.State.TIMED_WAITING), closer.getState().toString());
            assertTrue(sinkThread.get().isAlive());
        } finally {
            release.countDown();
        }
        closer.join(TIMEOUT.toMillis());
        assertFalse(closer.isAlive());
        assertFalse(sinkThread.get().isAlive(), "close returned while the sink's thread was alive");
        assertEquals(0, serverThreads(), "threads left when close returned");
        ws.close();
    }

    static long serverThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("javapower-ws-") && t.isAlive()).count();
    }

    private static Thread threadNamed(String name) {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals(name)).findFirst()
                .orElse(null);
    }
}
