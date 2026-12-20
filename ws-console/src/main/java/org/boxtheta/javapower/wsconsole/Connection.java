package org.boxtheta.javapower.wsconsole;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import org.boxtheta.javapower.wsconsole.Http.Request;
import org.boxtheta.javapower.wsconsole.Http.Response;

/**
 * One accepted connection: the request (with the access checks and routing), and for a
 * WebSocket the reader loop on the connection thread and the writer loop on a thread of its own.
 */
final class Connection {
    /** The GUID of RFC 6455 section 1.3, appended to the key for {@code Sec-WebSocket-Accept}. */
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    /**
     * How long a close frame may take to write, and how long either side of the closing handshake
     * waits for the other before the connection is shut down.
     */
    static final long CLOSE_TIMEOUT_NANOS = 2_000_000_000L;

    /**
     * How long the end of a connection drains what the client still sends, so that closing the
     * socket does not reset the connection before the client has read the last response or
     * close frame.
     */
    private static final long LINGER_NANOS = 1_000_000_000L;

    /** The built-in page. */
    private static final byte[] PAGE = loadPage();

    private static byte[] loadPage() {
        try (InputStream in = Connection.class.getResourceAsStream("page.html")) {
            if (in == null) {
                throw new IllegalStateException("page.html is missing from the javapower-ws-console jar");
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The built-in page (for tests). */
    static byte[] page() {
        return PAGE.clone();
    }

    /** The server's handle on a connection, for {@link WsConsoleServer#close} and eviction. */
    static final class Ctl {
        final Wire wire;
        /** The client, once the connection is a WebSocket. Guarded by this object. */
        private Client client;
        /** Whether the connection has become a WebSocket (it then never counts as evictable). */
        private volatile boolean upgraded;
        /** Whether the accept thread has shut the connection down to make room for a new one. */
        private volatile boolean evicted;
        /** The connection thread, once started. */
        Thread thread;

        Ctl(Wire wire) {
            this.wire = wire;
        }

        boolean isUpgraded() {
            return upgraded;
        }

        boolean isEvicted() {
            return evicted;
        }

        /** Shut the connection down to make room for a new one. */
        void evict() {
            evicted = true;
            shutDown();
        }

        /** The server is closing: a WebSocket gets close code 1001, anything else is shut down. */
        synchronized void serverClosing() {
            if (client != null) {
                client.requestClose(Frame.closePayload(WsConsole.GOING_AWAY, "server closing"));
            } else {
                shutDown();
            }
        }

        /** End the connection now, whatever state it is in. */
        void shutDown() {
            wire.shutDown();
        }
    }

    /**
     * For tests: called on the connection thread when an upgrade is about to register its
     * client, so a test can evict the connection at that moment. Null outside tests.
     */
    static volatile java.util.function.Consumer<Ctl> beforeRegisterHook;

    /** What a request turned out to be: a response, or an upgrade to {@code console}. */
    private record Outcome(Response response, WsConsole console, String accept, boolean replay) {}

    private Connection() {}

    /** Serve one connection (on its own thread). */
    static void serve(WsConsoleServer server, Ctl ctl, long id) {
        Wire w = ctl.wire;
        WsConsole console = null;
        Client client = null;
        Thread writer = null;
        try {
            server.connectionStarted();
            WsConsoleOptions opts = server.options();
            long deadline = System.nanoTime() + Math.min(opts.requestTimeout().toNanos(), Long.MAX_VALUE / 4);
            Http.Head head;
            try {
                head = Http.readRequest(w::read, deadline);
            } catch (Http.BadRequest e) {
                Response r = switch (e.error) {
                    case TOO_LARGE -> Response.text(431, "request head too large");
                    case MALFORMED -> Response.text(400, "malformed request");
                    case TIMEOUT -> Response.text(408, "request timeout");
                    case IO -> null;
                };
                if (r != null) {
                    respond(w, r, false);
                }
                return;
            }
            Request req = head.request();
            boolean headOnly = req.method().equals("HEAD");
            Outcome o = handle(server, req);
            if (o.response() != null) {
                respond(w, o.response(), headOnly);
                return;
            }

            Client c = new Client(id, w);
            java.util.function.Consumer<Ctl> hook = beforeRegisterHook;
            if (hook != null) {
                hook.accept(ctl);
            }
            WsConsole.Refusal refusal;
            synchronized (ctl) {
                if (server.isClosed() || ctl.isEvicted()) {
                    return;
                }
                refusal = o.console().register(c, o.replay());
                if (refusal == null) {
                    ctl.client = c;
                    ctl.upgraded = true;
                    console = o.console();
                    client = c;
                }
            }
            if (refusal != null) {
                respond(w, switch (refusal) {
                    case CLOSED -> Response.text(410, "console closed");
                    case FULL -> Response.text(503, "too many clients on this console");
                }, false);
                return;
            }

            byte[] response = ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + o.accept() + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
            if (w.write(response, Http.RESPONSE_TIMEOUT_NANOS)) {
                long stall = opts.stallTimeout().toNanos();
                Client wc = c;
                try {
                    writer = Thread.ofPlatform().daemon().name("javapower-ws-" + id + "-out")
                            .start(() -> runWriter(wc, w, stall));
                } catch (OutOfMemoryError e) {
                    // No thread for the writer: the connection ends.
                }
            }
            if (writer != null) {
                readerLoop(console, c, w, head.rest(), opts.maxMessage());
            }
            c.readerFinished();
            linger(w);
        } finally {
            // Each step runs even if an earlier one throws (an OutOfMemoryError, say), so that a
            // connection that ends abnormally still frees its console slot, its socket and its
            // place in the server's count.
            try {
                if (client != null) {
                    try {
                        client.readerFinished();
                        ctl.shutDown();
                        if (writer != null) {
                            joinUninterruptibly(writer);
                        }
                    } finally {
                        try {
                            console.unregister(id);
                        } finally {
                            synchronized (ctl) {
                                ctl.client = null;
                            }
                        }
                    }
                }
            } finally {
                try {
                    ctl.shutDown();
                    w.close();
                } finally {
                    server.connectionEnded(id);
                }
            }
        }
    }

    private static void joinUninterruptibly(Thread t) {
        boolean interrupted = false;
        while (true) {
            try {
                t.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Write a response to a request that does not become a WebSocket, then end the connection.
     * Only when the client has sent more than the request (unread input would make closing the
     * socket reset the connection, and the client could lose the response) does the connection
     * linger to drain it; otherwise it closes at once, so an unresponsive client costs nothing
     * once its response is written.
     */
    private static void respond(Wire w, Response r, boolean headOnly) {
        if (r.writeTo(w, headOnly) && w.hasUnread()) {
            linger(w);
        }
        w.shutDown();
    }

    /**
     * Half-close the connection and read (and discard) what the client still sends until it
     * closes its side, for at most {@link #LINGER_NANOS}.
     */
    private static void linger(Wire w) {
        w.shutdownOutput();
        long end = System.nanoTime() + LINGER_NANOS;
        ByteBuffer buf = ByteBuffer.allocate(4096);
        while (true) {
            buf.clear();
            if (w.read(buf, end) < 0) {
                return;
            }
        }
    }

    /** Check access, then route the request. */
    private static Outcome handle(WsConsoleServer server, Request req) {
        // RFC 9112 section 3.2: a 1.1 request without Host, or with several, is a bad request.
        int hosts = req.headerCount("host");
        if ((req.http11() && hosts == 0) || hosts > 1) {
            return respond(Response.text(400, "exactly one Host header is required"));
        }
        // RFC 9112 section 3.2 again: a Host that is not host[:port] is a bad request too.
        String hostHeader = req.header("host");
        if (hostHeader != null && !Access.hostIsWellFormed(hostHeader)) {
            return respond(Response.text(400, "malformed Host header"));
        }
        // The headers the access rules read may appear once: joined, two lines could make a
        // value the rules do not recognise (two "Sec-Fetch-Site: cross-site" are not equal to
        // "cross-site"), and no client has a reason to send them twice.
        for (String name : Access.SINGLE_HEADERS) {
            if (req.headerCount(name) > 1) {
                return respond(Response.text(400, "repeated " + name + " header"));
            }
        }
        WsConsoleOptions opts = server.options();
        Response refused = Access.check(opts, req);
        if (refused != null) {
            return respond(refused);
        }
        String path = req.path();
        if ((path.equals("/") && opts.servePage()) || path.equals("/consoles")) {
            if (!req.method().equals("GET") && !req.method().equals("HEAD")) {
                return respond(Response.text(405, "method not allowed").header("Allow", "GET, HEAD"));
            }
            if (path.equals("/")) {
                String host = req.header("host");
                return respond(new Response(200, "text/html; charset=utf-8", PAGE)
                        .header("X-Frame-Options", "DENY")
                        .header("Referrer-Policy", "no-referrer")
                        .header("Content-Security-Policy", Access.pageCsp(host == null ? "" : host)));
            }
            return respond(new Response(200, "application/json",
                    consolesJson(server.consoles()).getBytes(StandardCharsets.UTF_8)));
        }
        if (!path.startsWith("/console/")) {
            return respond(Response.text(404, "not found"));
        }
        WsConsole console = lookup(server.consoles(), path.substring("/console/".length()));
        if (console == null) {
            return respond(Response.text(404, "no such console"));
        }
        if (!req.method().equals("GET")) {
            return respond(Response.text(405, "method not allowed").header("Allow", "GET"));
        }
        if (!req.headerHasProtocol("upgrade", "websocket") || !req.headerHasToken("connection", "upgrade")) {
            return respond(Response.text(426, "this is a WebSocket endpoint")
                    .header("Upgrade", "websocket")
                    .header("Sec-WebSocket-Version", "13"));
        }
        if (!req.http11()) {
            return respond(Response.text(400, "WebSocket needs HTTP/1.1"));
        }
        if (!"13".equals(req.header("sec-websocket-version"))) {
            return respond(Response.text(426, "unsupported WebSocket version").header("Sec-WebSocket-Version", "13"));
        }
        String key = req.header("sec-websocket-key");
        if (key == null) {
            return respond(Response.text(400, "missing Sec-WebSocket-Key"));
        }
        if (!isWebSocketKey(key)) {
            return respond(Response.text(400, "malformed Sec-WebSocket-Key"));
        }
        byte[] replay = req.queryParam("replay");
        boolean noReplay = replay != null && (Arrays.equals(replay, new byte[] {'0'})
                || Arrays.equals(replay, "false".getBytes(StandardCharsets.US_ASCII)));
        return new Outcome(null, console, acceptKey(key), !noReplay);
    }

    private static Outcome respond(Response r) {
        return new Outcome(r, null, null, false);
    }

    /**
     * Whether {@code key} is 16 bytes in padded base64 (RFC 4648, standard alphabet): it must
     * decode, and encode back to itself, which rules out missing padding and non-zero bits after
     * the last byte.
     */
    static boolean isWebSocketKey(String key) {
        byte[] k;
        try {
            k = Base64.getDecoder().decode(key);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return k.length == 16 && Base64.getEncoder().encodeToString(k).equals(key);
    }

    /** {@code Sec-WebSocket-Accept} for a {@code Sec-WebSocket-Key}. */
    static String acceptKey(String key) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(h);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java platform has SHA-1", e);
        }
    }

    /**
     * The console a {@code /console/<target>} path names: percent-decoded, all digits is an index
     * (and a name if there is no console with that index), anything else a name.
     */
    private static WsConsole lookup(List<WsConsole> consoles, String target) {
        byte[] decoded = Http.percentDecode(target);
        if (decoded == null) {
            return null;
        }
        String name = Http.utf8(decoded);
        if (name == null || name.isEmpty()) {
            return null;
        }
        if (name.chars().allMatch(c -> c >= '0' && c <= '9')) {
            try {
                int i = Integer.parseInt(name);
                if (i < consoles.size()) {
                    return consoles.get(i);
                }
            } catch (NumberFormatException e) {
                // too large to be an index: a name
            }
        }
        for (WsConsole c : consoles) {
            if (name.equals(c.name())) {
                return c;
            }
        }
        return null;
    }

    /** The {@code /consoles} document. */
    static String consolesJson(List<WsConsole> consoles) {
        StringBuilder out = new StringBuilder("[");
        for (WsConsole c : consoles) {
            if (out.length() > 1) {
                out.append(',');
            }
            out.append("{\"index\":").append(c.index())
                    .append(",\"name\":").append(c.name() == null ? "null" : Http.jsonString(c.name()))
                    .append(",\"path\":").append(Http.jsonString(c.path()))
                    .append(",\"clients\":").append(c.clientCount())
                    .append(",\"closed\":").append(c.isClosed())
                    .append('}');
        }
        return out.append("]\n").toString();
    }

    /**
     * The reader: parse the client's frames and deliver input until the connection ends or the
     * closing handshake is done.
     */
    private static void readerLoop(WsConsole console, Client client, Wire w, byte[] leftover, int maxMessage) {
        FrameReader r = new FrameReader(dst -> w.read(dst, Wire.NO_DEADLINE), leftover, maxMessage);
        while (true) {
            switch (r.next()) {
                case null -> {
                    return;
                }
                case FrameReader.Failure f -> {
                    fail(client, f.code(), f.reason());
                    return;
                }
                case FrameReader.Control c -> {
                    if (c.opcode() == Frame.OP_PING) {
                        client.queuePong(c.payload());
                    } else if (c.opcode() == Frame.OP_CLOSE) {
                        closedByClient(client, c.payload());
                        return;
                    }
                    // A pong is ignored.
                }
                case FrameReader.Message m -> {
                    if (m.text() && !Http.isUtf8(m.data(), 0, m.length())) {
                        fail(client, WsConsole.INVALID_DATA, "text is not UTF-8");
                        return;
                    }
                    if (!client.isClosing()) {
                        console.deliver(m.data(), m.length());
                    }
                }
            }
        }
    }

    /**
     * Fail the connection (RFC 6455 section 7.1.7): send a close frame with {@code code} and stop
     * reading.
     */
    private static void fail(Client client, int code, String why) {
        client.requestClose(Frame.closePayload(code, why));
        client.awaitWriter(CLOSE_TIMEOUT_NANOS * 2);
    }

    /** The client sent a close frame: answer it (unless this is the answer to ours) and end. */
    private static void closedByClient(Client client, byte[] payload) {
        byte[] reply;
        if (payload.length == 0) {
            reply = new byte[0];
        } else if (payload.length == 1) {
            reply = Frame.closePayload(WsConsole.PROTOCOL_ERROR, "bad close frame");
        } else {
            int code = ((payload[0] & 0xff) << 8) | (payload[1] & 0xff);
            if (!Frame.validCloseCode(code)) {
                reply = Frame.closePayload(WsConsole.PROTOCOL_ERROR, "bad close code");
            } else if (!Http.isUtf8(payload, 2, payload.length - 2)) {
                reply = Frame.closePayload(WsConsole.INVALID_DATA, "close reason is not UTF-8");
            } else {
                reply = new byte[] {payload[0], payload[1]};
            }
        }
        client.requestClose(reply);
        client.awaitWriter(CLOSE_TIMEOUT_NANOS * 2);
    }

    /**
     * The writer thread: {@link #writerLoop}, and if that ends with a throwable (an
     * {@link OutOfMemoryError}, say), the client is dropped as after a failed write, so that the
     * reader is not left with a client nobody writes to.
     */
    private static void runWriter(Client client, Wire w, long stallNanos) {
        boolean ended = false;
        try {
            writerLoop(client, w, stallNanos);
            ended = true;
        } finally {
            if (!ended) {
                client.batchDone(false, false);
            }
        }
    }

    /**
     * The writer: send queued control frames, a {@code {"skipped":N}} notice if output was
     * dropped, the output (coalesced into one binary frame), and finally the close frame. A write
     * that makes no progress for {@code stallNanos} fails, which drops the client.
     */
    static void writerLoop(Client client, Wire w, long stallNanos) {
        Client.Batch batch;
        while ((batch = client.nextBatch()) != null) {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            head.writeBytes(batch.control());
            if (batch.skipped() > 0) {
                Frame.encode(head, true, Frame.OP_TEXT,
                        ("{\"skipped\":" + batch.skipped() + "}").getBytes(StandardCharsets.US_ASCII));
            }
            byte[] out = batch.out();
            if (out.length > 0) {
                head.writeBytes(Frame.header(true, Frame.OP_BINARY, out.length));
            }
            boolean ok = w.write(head.toByteArray(), stallNanos) && w.write(out, stallNanos);
            boolean sentClose = ok && batch.close() != null;
            if (sentClose) {
                ok = w.write(Frame.encode(true, Frame.OP_CLOSE, batch.close()), CLOSE_TIMEOUT_NANOS);
                // No more data after the close frame; the client sees the end of the stream.
                w.shutdownOutput();
            }
            if (!client.batchDone(ok, sentClose && ok)) {
                if (sentClose && ok) {
                    client.awaitReader(CLOSE_TIMEOUT_NANOS);
                }
                return;
            }
        }
    }
}
