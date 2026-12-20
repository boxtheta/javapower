package org.boxtheta.javapower.wsconsole;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import org.boxtheta.javapower.wsconsole.TestClient.Input;
import org.junit.jupiter.api.AfterEach;

/**
 * What the server tests share: servers on free loopback ports that are closed after each test,
 * after the client sockets the test opened (so that closing does not wait for them).
 */
abstract class ServerTestBase {
    private final List<WsConsoleServer> servers = new ArrayList<>();
    private final List<Closeable> sockets = new ArrayList<>();

    /** A server, its first console (started with a sink that collects input) and that input. */
    record Rig(WsConsoleServer server, WsConsole console, Input input) {
        InetSocketAddress addr() {
            return server.localAddress();
        }
    }

    WsConsoleServer bind(WsConsoleOptions options) {
        try {
            WsConsoleServer s = WsConsoleServer.bind("127.0.0.1", 0, options);
            servers.add(s);
            return s;
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    WsConsoleServer bind(int port, WsConsoleOptions options) throws IOException {
        WsConsoleServer s = WsConsoleServer.bind("127.0.0.1", port, options);
        servers.add(s);
        return s;
    }

    Rig server(WsConsoleOptions options) {
        WsConsoleServer s = bind(options);
        WsConsole c = s.addConsole();
        Input input = new Input();
        c.start(input.sink());
        return new Rig(s, c, input);
    }

    Rig server() {
        return server(new WsConsoleOptions());
    }

    /** Remember {@code c} to close it after the test. */
    <T extends Closeable> T keep(T c) {
        sockets.add(c);
        return c;
    }

    TestClient.Ws connect(InetSocketAddress addr, String path) {
        return keep(TestClient.connect(addr, path));
    }

    static void waitClients(WsConsole c, int n) {
        assertTrue(TestClient.waitUntil(() -> c.clientCount() == n), c.clientCount() + " clients, want " + n);
    }

    static void write(WsConsole c, byte[] b) {
        c.write(b, 0, b.length);
    }

    static void write(WsConsole c, String s) {
        write(c, TestClient.bytes(s));
    }

    /**
     * Close the test's sockets, then its servers. A server's close runs on a thread of its own
     * and must finish within half a minute: a test that leaves the server deadlocked fails
     * instead of hanging the run (the stuck thread is a daemon and is left behind).
     */
    @AfterEach
    void closeEverything() throws Exception {
        for (Closeable c : sockets) {
            c.close();
        }
        for (WsConsoleServer s : servers) {
            Thread closer = Thread.ofPlatform().daemon().name("test-close-" + s.localAddress().getPort()).start(s::close);
            closer.join(30_000);
            assertTrue(!closer.isAlive(), "closing " + s + " did not finish");
        }
    }
}
