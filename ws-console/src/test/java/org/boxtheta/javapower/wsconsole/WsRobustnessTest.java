package org.boxtheta.javapower.wsconsole;

import static org.boxtheta.javapower.wsconsole.TestClient.BIN;
import static org.boxtheta.javapower.wsconsole.TestClient.TIMEOUT;
import static org.boxtheta.javapower.wsconsole.TestClient.bytes;
import static org.boxtheta.javapower.wsconsole.TestClient.latin1;
import static org.boxtheta.javapower.wsconsole.TestClient.rawHttp;
import static org.boxtheta.javapower.wsconsole.TestClient.upgradeRequest;
import static org.boxtheta.javapower.wsconsole.TestClient.waitUntil;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.boxtheta.javapower.wsconsole.TestClient.Input;
import org.boxtheta.javapower.wsconsole.TestClient.Ws;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Clients and options at the edges, and failures in the middle of taking a connection: IPv6
 * zones in {@code Host}, the longest timeouts and largest limits, a connection thread that
 * cannot start, and a connection evicted just as it upgrades.
 */
class WsRobustnessTest extends ServerTestBase {
    private static String get(InetSocketAddress addr, String host, String... extra) {
        StringBuilder req = new StringBuilder("GET /consoles HTTP/1.1\r\nHost: " + host + "\r\n");
        for (String h : extra) {
            req.append(h).append("\r\n");
        }
        return String.valueOf(rawHttp(addr, req.append("\r\n").toString()).status);
    }

    /**
     * An IPv6 address with a zone is valid in {@code Host}, in the forms clients send: Python's
     * {@code websockets} sends {@code [::1%1]} for {@code ws://[::1%1]:port/} and {@code [::1%251]}
     * for {@code ws://[::1%251]:port/}, the JDK's client {@code [::1%251]}, and RFC 6874 writes
     * {@code [fe80::1%25eth0]}. It is an IP address for the host rule as without the zone.
     */
    @Test
    void ipv6ZonesInHost() {
        Rig r = server();
        InetSocketAddress addr = r.addr();
        for (String host : new String[] {"[::1%1]:8023", "[::1%251]:8023", "[fe80::1%25eth0]:8023", "[fe80::1%eth0]",
            "[::1%25en%30]"}) {
            assertEquals("200", get(addr, host), host);
            assertEquals(101, TestClient.statusOfUpgrade(addr,
                    upgradeRequest(addr, "/console/0", "Origin: http://" + host)
                            .replace("Host: " + TestClient.hostPort(addr), "Host: " + host)), host);
        }
        for (String host : new String[] {"[::1%]:80", "[::1%25%zz]", "[1.2.3.4%1]", "[::1%a/b]", "[%1]", "[::1%1"}) {
            assertEquals("400", get(addr, host), host);
        }
        // With a token as well.
        String token = TestClient.randomToken();
        Rig t = server(new WsConsoleOptions().token(token));
        assertEquals("200", get(t.addr(), "[fe80::1%25eth0]:8023", "Authorization: Bearer " + token));
    }

    /** The JDK's WebSocket client, connecting to {@code ws://[::1%25<loopback index>]:port/}. */
    @Test
    void jdkClientWithAZone() throws Exception {
        NetworkInterface lo;
        try {
            lo = NetworkInterface.getByInetAddress(InetAddress.getByName("::1"));
        } catch (IOException e) {
            lo = null;
        }
        Assumptions.assumeTrue(lo != null, "no IPv6 loopback interface");
        WsConsoleServer s;
        try {
            s = WsConsoleServer.bind("::1", 0, new WsConsoleOptions());
        } catch (IOException e) {
            Assumptions.abort("cannot listen on ::1: " + e);
            return;
        }
        try {
            WsConsole c = s.addConsole();
            Input input = new Input();
            c.start(input.sink());
            URI uri = URI.create("ws://[::1%25" + lo.getIndex() + "]:" + s.localAddress().getPort() + "/console/0");
            WebSocket ws = HttpClient.newHttpClient().newWebSocketBuilder()
                    .buildAsync(uri, new WebSocket.Listener() {}).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            ws.sendBinary(ByteBuffer.wrap(bytes("zone")), true).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            input.expect(bytes("zone"));
            ws.abort();
        } finally {
            s.close();
        }
    }

    /** Only spaces and tabs are trimmed around a value: a Host behind a no-break space is malformed. */
    @Test
    void onlyOwsIsTrimmed() {
        Rig r = server();
        assertEquals("200", get(r.addr(), " \t127.0.0.1\t "));
        assertEquals("400", get(r.addr(), " 127.0.0.1"));
        assertEquals("400", get(r.addr(), "127.0.0.1　"));
    }

    /**
     * No option value makes a connection fail: the longest timeouts (taken as
     * {@link WsConsoleOptions#MAX_TIMEOUT}, so that no deadline overflows) and the largest
     * limits serve requests and WebSockets as usual.
     */
    @Test
    void extremeOptionsServeAsUsual() {
        Duration forever = Duration.ofSeconds(Long.MAX_VALUE);
        WsConsoleOptions o = new WsConsoleOptions().requestTimeout(forever).stallTimeout(forever)
                .scrollback(Integer.MAX_VALUE).clientQueueLimit(Integer.MAX_VALUE).maxMessage(Integer.MAX_VALUE)
                .maxConnections(Integer.MAX_VALUE).maxClients(Integer.MAX_VALUE);
        assertEquals(WsConsoleOptions.MAX_TIMEOUT, o.requestTimeout());
        assertEquals(WsConsoleOptions.MAX_TIMEOUT, o.stallTimeout());
        List<Throwable> uncaught = new CopyOnWriteArrayList<>();
        Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> uncaught.add(e));
        try {
            Rig r = server(o);
            assertEquals(200, TestClient.get(r.addr(), "/consoles").status);
            assertEquals(200, TestClient.get(r.addr(), "/").status);
            Ws ws = connect(r.addr(), "/console/0");
            waitClients(r.console(), 1);
            write(r.console(), "out");
            ws.expectOutput("out");
            ws.send(true, BIN, bytes("in"));
            r.input().expect(bytes("in"));
            ws.sendClose(1000, "");
            assertEquals(1000, ws.expectClose().code());
            // The smallest values too (but the request timeout, which a loaded machine may miss).
            Rig small = server(new WsConsoleOptions().scrollback(0).maxMessage(0).maxClients(0).clientQueueLimit(0)
                    .maxConnections(0).stallTimeout(Duration.ofSeconds(-1)));
            assertEquals(Duration.ofMillis(1), small.server().options().stallTimeout());
            assertEquals(503, TestClient.tryConnect(small.addr(), "/console/0").err().status);
            assertTrue(uncaught.isEmpty(), uncaught.toString());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(old);
        }
    }

    /** The number of open file descriptors of this process, or -1 where it cannot be told. */
    private static long openFds() {
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.UnixOperatingSystemMXBean u) {
            return u.getOpenFileDescriptorCount();
        }
        return -1;
    }

    /**
     * A connection whose thread cannot start (an OutOfMemoryError just before the start, made by
     * a test hook) leaves no trace: it leaves the registry and its selectors are closed, however
     * many there are, and the server goes on.
     */
    @Test
    void failedThreadStartLeavesNoTrace() throws IOException {
        Rig r = server();
        AtomicInteger faults = new AtomicInteger(40);
        // One connection first, so that the descriptors the JDK opens once are open already.
        assertEquals(200, TestClient.get(r.addr(), "/consoles").status);
        long before = openFds();
        WsConsoleServer.acceptHook = s -> {
            if (faults.getAndDecrement() > 0) {
                throw new OutOfMemoryError("made by the test");
            }
        };
        try {
            for (int i = 0; i < 40; i++) {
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
                // The registry let go of it before its socket closed.
                assertEquals(0, r.server().connectionCount(), "a connection that was never served is counted");
            }
        } finally {
            WsConsoleServer.acceptHook = null;
        }
        long after = openFds();
        if (before >= 0) {
            // Each connection that leaked its two selectors would leave four descriptors behind.
            assertTrue(after - before < 40, (after - before) + " descriptors more after 40 failed connections");
        }
        assertEquals(200, TestClient.get(r.addr(), "/consoles").status);
        assertFalse(r.server().isClosed());
    }

    /**
     * A connection evicted (to make room for a newer one) just as its upgrade is about to be
     * registered does not become a WebSocket: its client is never registered with the console.
     */
    @Test
    void evictedConnectionDoesNotUpgrade() throws Exception {
        WsConsoleServer srv = bind(new WsConsoleOptions().maxConnections(1).requestTimeout(Duration.ofSeconds(60)));
        WsConsole console = srv.addConsole();
        AtomicReference<Connection.Ctl> held = new AtomicReference<>();
        CountDownLatch atHook = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Connection.beforeRegisterHook = ctl -> {
            if (held.compareAndSet(null, ctl)) {
                atHook.countDown();
                try {
                    release.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
        };
        try {
            Socket a = keep(TestClient.open(srv.localAddress()));
            a.getOutputStream().write(bytes(upgradeRequest(srv.localAddress(), "/console/0")));
            assertTrue(atHook.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
            // A second connection is over the limit of one: the first, not yet a WebSocket, makes room.
            keep(TestClient.open(srv.localAddress()));
            assertTrue(waitUntil(() -> held.get().isEvicted()), "not evicted");
            release.countDown();
            byte[] got;
            try {
                got = a.getInputStream().readAllBytes();
            } catch (IOException e) {
                got = new byte[0];
            }
            assertFalse(latin1(got).startsWith("HTTP/1.1 101"), latin1(got));
            assertTrue(waitUntil(() -> srv.connectionCount() == 1), srv.connectionCount() + " connections");
            assertEquals(0, console.registrations(), "the evicted connection registered its client");
        } finally {
            Connection.beforeRegisterHook = null;
            release.countDown();
        }
    }
}
