package org.boxtheta.javapower.wsconsole;

import static org.boxtheta.javapower.wsconsole.TestClient.BIN;
import static org.boxtheta.javapower.wsconsole.TestClient.TIMEOUT;
import static org.boxtheta.javapower.wsconsole.TestClient.bytes;
import static org.boxtheta.javapower.wsconsole.TestClient.follow;
import static org.boxtheta.javapower.wsconsole.TestClient.get;
import static org.boxtheta.javapower.wsconsole.TestClient.hostPort;
import static org.boxtheta.javapower.wsconsole.TestClient.latin1;
import static org.boxtheta.javapower.wsconsole.TestClient.numbered;
import static org.boxtheta.javapower.wsconsole.TestClient.rawHttp;
import static org.boxtheta.javapower.wsconsole.TestClient.statusOfUpgrade;
import static org.boxtheta.javapower.wsconsole.TestClient.upgradeRequest;
import static org.boxtheta.javapower.wsconsole.TestClient.waitUntil;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.boxtheta.javapower.wsconsole.TestClient.HttpResponse;
import org.boxtheta.javapower.wsconsole.TestClient.Input;
import org.boxtheta.javapower.wsconsole.TestClient.Ws;
import org.junit.jupiter.api.Test;

/**
 * rhyp's {@code tests/ws_hardening.rs}: regression tests for eight weaknesses its server had
 * ("Finding 1" to "Finding 8", test names {@code f1} to {@code f8}), and for further security and
 * conformance hardening. The Java server never had those weaknesses; it is held to the same
 * behaviour.
 */
class WsHardeningTest extends ServerTestBase {
    /** A request head written as it is, with {@code Host} replaced by {@code host}. */
    private static String withHost(String req, InetSocketAddress addr, String host) {
        return req.replace("Host: " + hostPort(addr), "Host: " + host);
    }

    /** Finding 1: an empty token cannot be configured, and a real one does not let an empty one through. */
    @Test
    void f1EmptyTokenIsRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> WsConsoleServer.bind("127.0.0.1", 0, new WsConsoleOptions().token("")));
        Rig r = server(new WsConsoleOptions().token("t0ken"));
        for (String q : new String[] {"?token=", "?token"}) {
            String req = withHost(upgradeRequest(r.addr(), "/console/0" + q, "Origin: http://evil.example:1"), r.addr(),
                    "evil.example:1");
            assertEquals(401, rawHttp(r.addr(), req).status, q);
        }
    }

    /**
     * Finding 2: connections that get their response but neither read it nor close do not pile
     * up: each ends once its response is written, without waiting for another connection to
     * arrive, and the count of open connections stays bounded.
     */
    @Test
    void f2UnreadResponsesDoNotHoldConnections() throws IOException {
        Rig r = server(new WsConsoleOptions().maxConnections(16));
        List<Socket> held = new ArrayList<>();
        int peak = 0;
        for (int i = 0; i < 200; i++) {
            Socket s = keep(TestClient.open(r.addr()));
            s.getOutputStream().write(bytes("GET /nothing HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"));
            held.add(s);
            peak = Math.max(peak, r.server().connectionCount());
        }
        assertTrue(peak <= 32, peak + " connections open at once");
        // Without any further connection, the server lets go of all of them.
        assertTrue(waitUntil(() -> r.server().connectionCount() == 0),
                r.server().connectionCount() + " connections still open");
        // The responses were written (404) and the sockets closed.
        Socket last = held.get(held.size() - 1);
        String got;
        try {
            got = new String(last.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            got = "";
        }
        assertTrue(got.startsWith("HTTP/1.1 404 ") || got.isEmpty(), got);
        for (Socket s : held) {
            s.close();
        }
        assertEquals(200, get(r.addr(), "/consoles").status);
    }

    /** Finding 2: a response to a client that sent more than its request still lingers to drain it. */
    @Test
    void f2ResponseWithUnreadInputIsDelivered() throws IOException {
        Rig r = server();
        try (Socket s = TestClient.open(r.addr())) {
            byte[] req = bytes("GET /consoles HTTP/1.1\r\nHost: " + hostPort(r.addr()) + "\r\n\r\n");
            byte[] all = Arrays.copyOf(req, req.length + 10_000);
            Arrays.fill(all, req.length, all.length, (byte) 'x');
            s.getOutputStream().write(all);
            byte[] got;
            try {
                got = s.getInputStream().readAllBytes();
            } catch (IOException e) {
                got = new byte[0];
            }
            assertTrue(latin1(got).startsWith("HTTP/1.1 200 "), latin1(got));
        }
    }

    /** Finding 3: idle connections cannot lock others out; the oldest is evicted to make room. */
    @Test
    void f3IdleConnectionsAreEvicted() {
        // A long head timeout, so that only eviction ends the idle connections.
        Rig r = server(new WsConsoleOptions().maxConnections(8).requestTimeout(Duration.ofSeconds(60)));
        // A WebSocket client is never evicted.
        Ws ws = connect(r.addr(), "/console/0");
        for (int i = 0; i < 20; i++) {
            keep(TestClient.open(r.addr()));
        }
        assertTrue(waitUntil(() -> r.server().connectionCount() == 8), r.server().connectionCount() + " connections");
        for (int i = 0; i < 5; i++) {
            assertEquals(200, get(r.addr(), "/consoles").status);
        }
        write(r.console(), "still here");
        ws.expectOutput("still here");
        // With the default limits, 40 idle connections do not lock anyone out either.
        Rig d = server(new WsConsoleOptions().requestTimeout(Duration.ofSeconds(60)));
        for (int i = 0; i < 40; i++) {
            keep(TestClient.open(d.addr()));
        }
        assertTrue(waitUntil(() -> d.server().connectionCount() >= 40));
        assertEquals(200, get(d.addr(), "/consoles").status);
    }

    /**
     * Finding 3: the default request head timeout is a few seconds (3 s): a silent client gets
     * 408, not before the timeout has passed (the server's clock starts after the connection is
     * established, so this bound holds however slowly it runs) and well within the client's own
     * 10 s read timeout.
     */
    @Test
    void f3DefaultHeadTimeoutIsShort() throws IOException {
        assertEquals(Duration.ofSeconds(3), new WsConsoleOptions().requestTimeout());
        Rig r = server();
        try (Socket s = TestClient.open(r.addr())) {
            long t = System.nanoTime();
            String got = new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(got.startsWith("HTTP/1.1 408 "), got);
            assertTrue(System.nanoTime() - t >= Duration.ofSeconds(3).toNanos(), "408 before the timeout");
        }
    }

    /**
     * Finding 4: an attentive client survives an output burst far beyond its queue limit; it
     * skips some output (told by notices) and stays in step with the console. Each write of the
     * burst is twice the queue limit, so every one of them skips output however fast the client
     * reads.
     */
    @Test
    void f4BurstSkipsInsteadOfDisconnecting() throws Exception {
        int limit = 16 * 1024;
        Rig r = server(new WsConsoleOptions().clientQueueLimit(limit));
        Ws ws = connect(r.addr(), "/console/0?replay=0");
        waitClients(r.console(), 1);
        byte[] output = numbered(0, 8 << 20);
        CompletableFuture<long[]> reader = CompletableFuture.supplyAsync(() -> follow(ws, () -> output.length));
        for (int off = 0; off < output.length; off += 2 * limit) {
            r.console().write(output, off, 2 * limit);
        }
        long[] got = reader.get(TIMEOUT.toSeconds() * 3, TimeUnit.SECONDS);
        assertEquals(output.length, got[0] + got[1]);
        assertTrue(got[1] >= (long) limit * (output.length / (2 * limit)), "skipped " + got[1]);
        assertTrue(got[2] >= 1, "no notice");
        assertEquals(1, r.console().clientCount());
        // Still connected and in step.
        write(r.console(), "after");
        ws.expectOutput("after");
    }

    /** Finding 4: a client that pauses resumes with a notice and the newest output. */
    @Test
    void f4PausedClientResumesWithANotice() {
        Rig r = server(new WsConsoleOptions().clientQueueLimit(8 * 1024));
        Ws ws = connect(r.addr(), "/console/0?replay=0");
        waitClients(r.console(), 1);
        // Not reading: the socket buffers fill, then the queue skips.
        byte[] output = numbered(0, 32 << 20);
        for (int off = 0; off < output.length; off += 4096) {
            r.console().write(output, off, 4096);
        }
        long[] got = follow(ws, () -> output.length);
        assertTrue(got[2] >= 1 && got[1] > 0, Arrays.toString(got));
        assertEquals(output.length, got[0] + got[1]);
        assertEquals(1, r.console().clientCount());
    }

    /**
     * Finding 5: the scrollback replay does not count against the queue limit, so a scrollback as
     * large as the limit reaches new clients whole while output goes on.
     */
    @Test
    void f5ReplayDoesNotCutNewClients() {
        int limit = 64 * 1024;
        Rig r = server(new WsConsoleOptions().scrollback(limit).clientQueueLimit(limit));
        write(r.console(), numbered(0, limit));
        for (int round = 0; round < 10; round++) {
            byte[] before = r.console().scrollback();
            assertEquals(limit, before.length);
            Ws ws = connect(r.addr(), "/console/0");
            waitClients(r.console(), 1);
            String extra = "line " + round + "\n";
            for (int k = 0; k < 20; k++) {
                write(r.console(), extra);
            }
            // The whole scrollback as it was at connect, then the new lines, with no notice.
            byte[] got = ws.recvOutput(limit + 20 * extra.length());
            assertArrayEquals(before, Arrays.copyOf(got, limit), "round " + round + ": replay cut");
            assertEquals(extra.repeat(20), latin1(Arrays.copyOfRange(got, limit, got.length)));
            ws.close();
            waitClients(r.console(), 0);
        }
    }

    /**
     * Finding 6: without a token, requests that name a host DNS rebinding could point at the
     * server are refused even without {@code Origin} or {@code Sec-Fetch-*} headers.
     */
    @Test
    void f6HostCheckAppliesToEveryRequest() throws IOException {
        Rig r = server();
        InetSocketAddress addr = r.addr();
        int port = addr.getPort();
        for (String path : new String[] {"/", "/consoles"}) {
            assertEquals(403, rawHttp(addr, "GET " + path + " HTTP/1.1\r\nHost: evil.example:" + port + "\r\n\r\n").status,
                    path);
        }
        assertEquals(403, rawHttp(addr, withHost(upgradeRequest(addr, "/console/0"), addr, "evil.example:" + port)).status);
        // Names under .localhost are not trusted; localhost and IP addresses are.
        assertEquals(403, rawHttp(addr, "GET /consoles HTTP/1.1\r\nHost: vm.localhost:" + port + "\r\n\r\n").status);
        assertEquals(200, rawHttp(addr, "GET /consoles HTTP/1.1\r\nHost: localhost:" + port + "\r\n\r\n").status);

        // A native client using a host name: allowed through the allow list, which names the
        // host and port the client puts in Host (the rule compares those, not the port the
        // server listens on, so the server can listen on any free port)...
        Rig other = server(new WsConsoleOptions().allowOrigin("http://vm.example:8023"));
        assertEquals(403, rawHttp(other.addr(), "GET /consoles HTTP/1.1\r\nHost: vm.example:8024\r\n\r\n").status,
                "port must match");
        assertEquals(403, rawHttp(other.addr(), "GET /consoles HTTP/1.1\r\nHost: vm.example\r\n\r\n").status,
                "port must be there");
        assertEquals(200, rawHttp(other.addr(), "GET /consoles HTTP/1.1\r\nHost: vm.example:8023\r\n\r\n").status);
        // ...or with a token.
        Rig withToken = server(new WsConsoleOptions().token("t0ken-t0ken-t0ken"));
        assertEquals(200, rawHttp(withToken.addr(), "GET /consoles HTTP/1.1\r\nHost: vm.example:"
                + withToken.addr().getPort() + "\r\nAuthorization: Bearer t0ken-t0ken-t0ken\r\n\r\n").status);
    }

    /**
     * Finding 7: a sink that throws (on the connection's thread) does not leak the client slot or
     * the connection. The exception reaches the thread's uncaught exception handler, as a panic
     * unwinds in rhyp.
     */
    @Test
    void f7ThrowingSinkFreesTheSlot() {
        WsConsoleServer server = bind(new WsConsoleOptions().maxClients(1));
        WsConsole console = server.addConsole();
        Input input = new Input();
        console.start((b, off, len) -> {
            if (latin1(Arrays.copyOfRange(b, off, off + len)).equals("boom")) {
                throw new IllegalStateException("sink fails (expected by the test)");
            }
            input.add(b, off, len);
        });
        List<Throwable> uncaught = new CopyOnWriteArrayList<>();
        Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> uncaught.add(e));
        try {
            Ws ws = connect(server.localAddress(), "/console/0");
            waitClients(console, 1);
            ws.send(true, BIN, bytes("boom"));
            waitClients(console, 0);
            assertTrue(waitUntil(() -> server.connectionCount() == 0));
            assertTrue(waitUntil(() -> !uncaught.isEmpty()));
            assertEquals("sink fails (expected by the test)", uncaught.get(0).getMessage());
            Ws again = connect(server.localAddress(), "/console/0");
            again.send(true, BIN, bytes("ok"));
            input.expect(bytes("ok"));
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(old);
        }
    }

    /**
     * Finding 8: the page builds its query with encodeURIComponent (a token with a space or a
     * plus survives), removes the token from the address bar, and is served with a restrictive
     * Content-Security-Policy.
     */
    @Test
    void f8PageQueryAndHardening() {
        Rig r = server();
        HttpResponse page = get(r.addr(), "/");
        String text = page.text();
        assertTrue(text.contains("encodeURIComponent(v)"));
        assertFalse(text.contains("URLSearchParams(more"));
        assertTrue(text.contains("history.replaceState"));
        String csp = page.header("content-security-policy");
        assertNotNull(csp);
        assertTrue(csp.contains("default-src 'none'"), csp);
        assertTrue(csp.contains("frame-ancestors 'none'"), csp);
        assertTrue(csp.contains("connect-src 'self'"), csp);
        assertEquals("DENY", page.header("x-frame-options"));
        assertEquals("no-referrer", page.header("referrer-policy"));
    }

    /** Not in rhyp: the page is rhyp's, with only the product name changed. */
    @Test
    void pageIsRhypsWithTheProductName() {
        String page = new String(Connection.page(), StandardCharsets.UTF_8);
        assertTrue(page.contains("<title>javapower consoles</title>"));
        assertTrue(page.contains("<h1>javapower consoles</h1>"));
        assertFalse(page.contains("rhyp"));
    }

    /** Conformance: a 1.1 request without Host (or with two) is 400, and Upgrade is a list of protocol[/version] tokens. */
    @Test
    void conformanceHostAndUpgradeTokens() {
        Rig r = server();
        InetSocketAddress addr = r.addr();
        String up = upgradeRequest(addr, "/console/0");
        String hostLine = "Host: " + hostPort(addr) + "\r\n";
        assertEquals(400, rawHttp(addr, up.replace(hostLine, "")).status);
        assertEquals(400, rawHttp(addr, "GET /consoles HTTP/1.1\r\n\r\n").status);
        assertEquals(400, rawHttp(addr, up.replace(hostLine, hostLine + hostLine)).status);
        for (String u : new String[] {"websocket/13", "h2c, WebSocket", "WEBSOCKET"}) {
            assertEquals(101, statusOfUpgrade(addr, up.replace("Upgrade: websocket", "Upgrade: " + u)), u);
        }
        assertEquals(426, rawHttp(addr, up.replace("Upgrade: websocket", "Upgrade: websockets")).status);
    }

    /** Hardening: a present Bearer header is decisive; cross-site requests without Origin other than navigations are refused. */
    @Test
    void hardeningCredentialsAndFetchMetadata() {
        Rig r = server(new WsConsoleOptions().token("right-token-123"));
        assertEquals(401, get(r.addr(), "/consoles?token=right-token-123", "Authorization: Bearer wrong").status);
        assertEquals(200, get(r.addr(), "/consoles?token=wrong", "Authorization: Bearer right-token-123").status);
        // Another scheme is not a bearer token: the query decides.
        assertEquals(200, get(r.addr(), "/consoles?token=right-token-123", "Authorization: Basic eDp5").status);

        Rig n = server();
        assertEquals(403, get(n.addr(), "/consoles", "Sec-Fetch-Site: cross-site", "Sec-Fetch-Mode: no-cors").status);
        assertEquals(200, get(n.addr(), "/", "Sec-Fetch-Site: cross-site", "Sec-Fetch-Mode: navigate").status);
        assertEquals(200, get(n.addr(), "/consoles", "Sec-Fetch-Site: same-origin", "Sec-Fetch-Mode: cors").status);
    }

    /** Hardening: server.close() called from an input sink (on a connection thread) returns without joining its own thread. */
    @Test
    void hardeningCloseFromASink() {
        WsConsoleServer srv = bind(new WsConsoleOptions());
        AtomicReference<WsConsoleServer> server = new AtomicReference<>(srv);
        WsConsole console = srv.addConsole();
        AtomicBoolean closed = new AtomicBoolean();
        console.start((b, off, len) -> {
            if (latin1(Arrays.copyOfRange(b, off, off + len)).equals("quit")) {
                server.get().close();
                closed.set(true);
            }
        });
        Ws ws = connect(srv.localAddress(), "/console/0");
        long t = System.nanoTime();
        ws.send(true, BIN, bytes("quit"));
        assertEquals(1001, ws.expectClose().code());
        ws.sendClose(1001, "");
        assertTrue(waitUntil(closed::get));
        assertTrue(System.nanoTime() - t < Duration.ofSeconds(4).toNanos());
        assertTrue(srv.isClosed());
        waitClients(console, 0);
    }

    /**
     * Not in rhyp (where it deadlocks): a sink that closes the server while another thread is
     * already closing it returns at once, and both closes finish.
     */
    @Test
    void closeFromASinkDuringAnotherClose() throws Exception {
        WsConsoleServer srv = bind(new WsConsoleOptions());
        WsConsole console = srv.addConsole();
        java.util.concurrent.CountDownLatch inSink = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch closing = new java.util.concurrent.CountDownLatch(1);
        AtomicBoolean sinkReturned = new AtomicBoolean();
        console.start((b, off, len) -> {
            inSink.countDown();
            try {
                closing.await();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            srv.close();
            sinkReturned.set(true);
        });
        Ws ws = connect(srv.localAddress(), "/console/0");
        ws.send(true, BIN, bytes("x"));
        assertTrue(inSink.await(10, TimeUnit.SECONDS));
        CompletableFuture<Void> other = CompletableFuture.runAsync(srv::close);
        // The other close sets the flag right after it takes its lock, which it holds until it
        // is done (and it waits for this connection's thread, which is in the sink).
        assertTrue(waitUntil(srv::isClosed));
        closing.countDown();
        assertEquals(1001, ws.expectClose().code());
        ws.sendClose(1001, "");
        other.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        assertTrue(waitUntil(sinkReturned::get));
    }

    /**
     * Hardening: /consoles does not wait for the lock guest output takes, so it answers while
     * output goes on. A write is held inside that lock (it blocks on a client's monitor, which
     * this thread holds) while /consoles is asked for.
     */
    @Test
    void hardeningConsolesListIsCheap() throws Exception {
        Rig r = server();
        connect(r.addr(), "/console/0");
        waitClients(r.console(), 1);
        Client held = new Client(-1, null);
        assertNull(r.console().register(held, false));
        Thread writer;
        HttpResponse resp;
        synchronized (held) {
            writer = Thread.ofPlatform().start(() -> write(r.console(), "x"));
            // BLOCKED: inside the console's output lock, waiting for the client's monitor.
            assertTrue(waitUntil(() -> writer.getState() == Thread.State.BLOCKED), writer.getState().toString());
            resp = get(r.addr(), "/consoles");
            assertEquals(Thread.State.BLOCKED, writer.getState(), "the write was not held throughout");
        }
        writer.join(TIMEOUT.toMillis());
        assertFalse(writer.isAlive());
        assertEquals(200, resp.status);
        assertTrue(resp.text().contains("\"clients\":2"), resp.text());
        r.console().unregister(-1);
    }

    /** Stricter than rhyp: control characters other than tab in a header line are a bad request. */
    @Test
    void strictControlCharactersInHeaders() {
        Rig r = server();
        for (String bad : new String[] {"X-A: a\rb", "X-A: a\u0000b", "X-A: a\nX-B: b", "X-A: a\u007fb", "X-A: a\u001bb",
            "X-A: ab\r"}) {
            assertEquals(400, get(r.addr(), "/consoles", bad).status, bad);
        }
        assertEquals(200, get(r.addr(), "/consoles", "X-A: a\tb").status);
        assertEquals(200, get(r.addr(), "/consoles", "X-A: été").status);
        assertEquals(101, statusOfUpgrade(r.addr(), upgradeRequest(r.addr(), "/console/0", "X-A: a\tb")));
    }

    /**
     * Stricter than rhyp: Host is host or host:digits (an IPv6 address in brackets); anything
     * else is a bad request, so a host check cannot be passed with an IP address followed by
     * something that is not a port.
     */
    @Test
    void strictHostSyntax() {
        Rig r = server();
        for (String bad : new String[] {"127.0.0.1:evil.example", "1.2.3.4:80@evil.example", "[::1]:1:2", "[::1]x",
            "::1", "[1.2.3.4]:80", "a b", ":80", "127.0.0.1:8 0", "[::1", "%zz"}) {
            assertEquals(400, rawHttp(r.addr(), "GET /consoles HTTP/1.1\r\nHost: " + bad + "\r\n\r\n").status, bad);
        }
        for (String ok : new String[] {"127.0.0.1", "127.0.0.1:", "127.0.0.1:80", "[::1]", "[::1]:8023", "localhost:9"}) {
            assertEquals(200, rawHttp(r.addr(), "GET /consoles HTTP/1.1\r\nHost: " + ok + "\r\n\r\n").status, ok);
        }
        // Well formed but not trusted without a token.
        assertEquals(403, rawHttp(r.addr(), "GET /consoles HTTP/1.1\r\nHost: evil.example:80\r\n\r\n").status);
        // With a token too, a malformed Host is refused.
        Rig t = server(new WsConsoleOptions().token("t0ken-t0ken-t0ken"));
        assertEquals(400, rawHttp(t.addr(), "GET /consoles HTTP/1.1\r\nHost: vm:x\r\nAuthorization: Bearer t0ken-t0ken-t0ken"
                + "\r\n\r\n").status);
    }

    /**
     * Stricter than rhyp: the headers the access rules read may appear once, so that two lines
     * cannot join into a value the rules do not recognise.
     */
    @Test
    void strictRepeatedAccessHeaders() {
        Rig r = server();
        assertEquals(403, get(r.addr(), "/consoles", "Sec-Fetch-Site: cross-site", "Sec-Fetch-Mode: no-cors").status);
        assertEquals(400, get(r.addr(), "/consoles", "Sec-Fetch-Site: cross-site", "Sec-Fetch-Site: cross-site",
                "Sec-Fetch-Mode: no-cors").status);
        assertEquals(400, get(r.addr(), "/consoles", "Sec-Fetch-Site: cross-site", "Sec-Fetch-Mode: navigate",
                "Sec-Fetch-Mode: navigate").status);
        assertEquals(400, get(r.addr(), "/consoles", "Origin: http://" + hostPort(r.addr()),
                "Origin: http://" + hostPort(r.addr())).status);
        Rig t = server(new WsConsoleOptions().token("right-token-123"));
        assertEquals(400, get(t.addr(), "/consoles", "Authorization: Bearer right-token-123",
                "Authorization: Bearer right-token-123").status);
        assertEquals(200, get(t.addr(), "/consoles", "Authorization: Bearer right-token-123").status);
    }

    /**
     * Stricter than rhyp: an Authorization: Bearer header without a token decides too (the
     * documented rule), so the query's token does not rescue it.
     */
    @Test
    void strictEmptyBearer() {
        Rig r = server(new WsConsoleOptions().token("right-token-123"));
        assertEquals(401, get(r.addr(), "/consoles?token=right-token-123", "Authorization: Bearer").status);
        assertEquals(401, get(r.addr(), "/consoles?token=right-token-123", "Authorization: bearer   ").status);
        assertEquals(200, get(r.addr(), "/consoles?token=right-token-123", "Authorization: Bearerx").status,
                "another scheme: the query decides");
        assertEquals(200, get(r.addr(), "/consoles?token=right-token-123").status);
    }
}
