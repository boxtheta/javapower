package org.boxtheta.javapower.wsconsole;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.boxtheta.javapower.papr.CharBackend.InputSink;

/**
 * A minimal WebSocket and HTTP client for the tests, written independently of the server's codec
 * (plain blocking sockets, its own framing) so that the two check each other.
 */
final class TestClient {
    private TestClient() {}

    static final Duration TIMEOUT = Duration.ofSeconds(10);

    static final int CONT = 0;
    static final int TEXT = 1;
    static final int BIN = 2;
    static final int CLOSE = 8;
    static final int PING = 9;
    static final int PONG = 10;

    /** The key of RFC 6455 section 1.3; its accept value is {@code s3pPLMBiTxaQ9kYGzzhZRbK+xOo=}. */
    static final String KEY = "dGhlIHNhbXBsZSBub25jZQ==";

    /** Poll {@code f} until it is true or ten seconds pass; returns its last value. */
    static boolean waitUntil(BooleanSupplier f) {
        long end = System.nanoTime() + TIMEOUT.toNanos();
        while (!f.getAsBoolean()) {
            if (System.nanoTime() - end >= 0) {
                return false;
            }
            sleep(5);
        }
        return true;
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** A token of 128 random bits in hexadecimal, from a strong source; not to be printed. */
    static String randomToken() {
        byte[] b = new byte[16];
        new java.security.SecureRandom().nextBytes(b);
        StringBuilder t = new StringBuilder();
        for (byte x : b) {
            t.append(String.format("%02x", x & 0xff));
        }
        return t.toString();
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static String latin1(byte[] b) {
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    /** {@code host:port} of a loopback address, as a {@code Host} header names it. */
    static String hostPort(InetSocketAddress a) {
        return a.getAddress().getHostAddress() + ":" + a.getPort();
    }

    /** Collects what a console's sink receives. */
    static final class Input {
        private final ByteArrayOutputStream got = new ByteArrayOutputStream();

        InputSink sink() {
            return (b, off, len) -> add(b, off, len);
        }

        void add(byte[] b, int off, int len) {
            synchronized (got) {
                got.write(b, off, len);
            }
        }

        byte[] get() {
            synchronized (got) {
                return got.toByteArray();
            }
        }

        /** The number of bytes received so far (without copying them). */
        int size() {
            synchronized (got) {
                return got.size();
            }
        }

        /** Wait until exactly {@code want} has arrived. */
        void expect(byte[] want) {
            assertTrue(waitUntil(() -> size() >= want.length), "input " + latin1(get()) + ", want " + latin1(want));
            assertEquals(latin1(want), latin1(get()));
        }
    }

    /** An HTTP response: status, headers (lower-case names) and body. */
    static final class HttpResponse {
        int status;
        final List<String[]> headers = new ArrayList<>();
        byte[] body = new byte[0];

        String header(String name) {
            for (String[] h : headers) {
                if (h[0].equals(name)) {
                    return h[1];
                }
            }
            return null;
        }

        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        @Override
        public String toString() {
            return status + " " + text();
        }
    }

    /** A response head and the bytes read after it. */
    private record Head(HttpResponse response, byte[] rest) {}

    private static Head readHead(InputStream in) throws IOException {
        byte[] all = new byte[4096];
        int len = 0;
        int end;
        int from = 0;
        while (true) {
            end = indexOf(all, from, len, bytes("\r\n\r\n"));
            if (end >= 0) {
                end += 4;
                break;
            }
            from = Math.max(0, len - 3);
            if (len == all.length) {
                all = Arrays.copyOf(all, all.length * 2);
            }
            int n = in.read(all, len, all.length - len);
            if (n < 0) {
                throw new IOException("eof after " + latin1(Arrays.copyOf(all, len)));
            }
            len += n;
        }
        all = Arrays.copyOf(all, len);
        String head = new String(all, 0, end, StandardCharsets.UTF_8);
        String[] lines = head.split("\r\n");
        HttpResponse r = new HttpResponse();
        r.status = Integer.parseInt(lines[0].split(" ")[1]);
        for (int i = 1; i < lines.length; i++) {
            if (lines[i].isEmpty()) {
                continue;
            }
            int colon = lines[i].indexOf(':');
            r.headers.add(new String[] {lines[i].substring(0, colon).toLowerCase(java.util.Locale.ROOT),
                lines[i].substring(colon + 1).trim()});
        }
        return new Head(r, Arrays.copyOfRange(all, end, all.length));
    }

    /** The first index at or after {@code from} where {@code needle} starts in {@code hay[0..len)}, or -1. */
    static int indexOf(byte[] hay, int from, int len, byte[] needle) {
        outer:
        for (int i = from; i + needle.length <= len; i++) {
            for (int k = 0; k < needle.length; k++) {
                if (hay[i + k] != needle[k]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    static Socket open(InetSocketAddress addr) {
        try {
            Socket s = new Socket(addr.getAddress(), addr.getPort());
            s.setSoTimeout((int) TIMEOUT.toMillis());
            return s;
        } catch (IOException e) {
            throw new AssertionError("cannot connect to " + addr, e);
        }
    }

    /** Send {@code request} as it is and read the whole response (the server closes after it). */
    static HttpResponse rawHttp(InetSocketAddress addr, byte[] request) {
        try (Socket s = open(addr)) {
            s.getOutputStream().write(request);
            Head h = readHead(s.getInputStream());
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.writeBytes(h.rest());
            body.writeBytes(s.getInputStream().readAllBytes());
            h.response().body = body.toByteArray();
            return h.response();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    static HttpResponse rawHttp(InetSocketAddress addr, String request) {
        return rawHttp(addr, bytes(request));
    }

    /** {@code GET path} with extra header lines. */
    static HttpResponse get(InetSocketAddress addr, String path, String... extra) {
        StringBuilder req = new StringBuilder("GET " + path + " HTTP/1.1\r\nHost: " + hostPort(addr) + "\r\n");
        for (String h : extra) {
            req.append(h).append("\r\n");
        }
        return rawHttp(addr, req.append("\r\n").toString());
    }

    /** The request head of an upgrade to {@code path} with extra header lines. */
    static String upgradeRequest(InetSocketAddress addr, String path, String... extra) {
        StringBuilder req = new StringBuilder("GET " + path + " HTTP/1.1\r\nHost: " + hostPort(addr)
                + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + KEY
                + "\r\nSec-WebSocket-Version: 13\r\n");
        for (String h : extra) {
            req.append(h).append("\r\n");
        }
        return req.append("\r\n").toString();
    }

    /** An upgrade's result: a connected client, or the response if it was not a 101. */
    record Upgrade(Ws ws, HttpResponse refused) {
        Ws ok() {
            if (ws == null) {
                fail("upgrade refused: " + refused);
            }
            return ws;
        }

        HttpResponse err() {
            if (ws != null) {
                ws.close();
                fail("upgrade accepted");
            }
            return refused;
        }

        boolean isOk() {
            if (ws != null) {
                ws.close();
            }
            return ws != null;
        }
    }

    /** Upgrade to {@code path}. */
    static Upgrade tryConnect(InetSocketAddress addr, String path, String... extra) {
        Socket s = open(addr);
        try {
            s.getOutputStream().write(bytes(upgradeRequest(addr, path, extra)));
            Head h = readHead(s.getInputStream());
            HttpResponse r = h.response();
            if (r.status != 101) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                body.writeBytes(h.rest());
                body.writeBytes(s.getInputStream().readAllBytes());
                r.body = body.toByteArray();
                s.close();
                return new Upgrade(null, r);
            }
            assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", r.header("sec-websocket-accept"));
            assertEquals("websocket", r.header("upgrade"));
            return new Upgrade(new Ws(s, h.rest()), null);
        } catch (IOException e) {
            try {
                s.close();
            } catch (IOException x) {
                e.addSuppressed(x);
            }
            throw new AssertionError(e);
        }
    }

    static Ws connect(InetSocketAddress addr, String path) {
        return tryConnect(addr, path).ok();
    }

    /** The status of an upgrade request written as it is (read from the status line alone). */
    static int statusOfUpgrade(InetSocketAddress addr, String req) {
        try (Socket s = open(addr)) {
            s.getOutputStream().write(bytes(req));
            byte[] b = s.getInputStream().readNBytes(12);
            return Integer.parseInt(latin1(b).substring(9, 12));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Encode a frame. {@code mask} null sends it unmasked (a protocol error from a client);
     * {@code declaredLen} other than -1 writes that length instead of the payload's (read as
     * unsigned: {@link Long#MIN_VALUE} is 2^63).
     */
    static byte[] encodeFrame(int firstByte, byte[] payload, byte[] mask, long declaredLen) {
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(firstByte);
        int m = mask != null ? 0x80 : 0;
        long len = declaredLen >= 0 || declaredLen == Long.MIN_VALUE ? declaredLen : payload.length;
        if (len >= 0 && len <= 125) {
            f.write(m | (int) len);
        } else if (len >= 0 && len <= 65535) {
            f.write(m | 126);
            f.write((int) (len >> 8));
            f.write((int) len);
        } else {
            f.write(m | 127);
            for (int k = 7; k >= 0; k--) {
                f.write((int) (len >>> (8 * k)));
            }
        }
        if (mask != null) {
            f.writeBytes(mask);
            for (int i = 0; i < payload.length; i++) {
                f.write(payload[i] ^ mask[i % 4]);
            }
        } else {
            f.writeBytes(payload);
        }
        return f.toByteArray();
    }

    static byte[] encodeFrame(int firstByte, byte[] payload, byte[] mask) {
        return encodeFrame(firstByte, payload, mask, -1);
    }

    /** A received frame. */
    record Frame(boolean fin, int opcode, byte[] payload) {
        @Override
        public boolean equals(Object o) {
            return o instanceof Frame f && f.fin == fin && f.opcode == opcode && Arrays.equals(f.payload, payload);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(payload) * 31 + opcode;
        }

        @Override
        public String toString() {
            return "Frame[fin=" + fin + ", opcode=" + opcode + ", " + payload.length + " bytes]";
        }
    }

    /** A close frame's code (null if it had none) and reason. */
    record Close(Integer code, String reason) {}

    /** A connected WebSocket client. */
    static final class Ws implements Closeable {
        final Socket s;
        private final InputStream in;
        private final OutputStream out;
        /** Received bytes not yet returned as frames: {@code buf[start..end)}. */
        private byte[] buf = new byte[65536];
        private int start;
        private int end;
        private int maskCounter = 0x12345678;

        Ws(Socket s, byte[] rest) throws IOException {
            this.s = s;
            this.in = s.getInputStream();
            this.out = s.getOutputStream();
            if (rest.length > buf.length) {
                buf = new byte[rest.length];
            }
            System.arraycopy(rest, 0, buf, 0, rest.length);
            end = rest.length;
        }

        private byte[] nextMask() {
            maskCounter = maskCounter * 1_103_515_245 + 12345;
            return new byte[] {(byte) (maskCounter >>> 24), (byte) (maskCounter >>> 16), (byte) (maskCounter >>> 8),
                (byte) maskCounter};
        }

        /** Send a masked frame. */
        void send(boolean fin, int opcode, byte[] payload) {
            sendRaw(encodeFrame((fin ? 0x80 : 0) | opcode, payload, nextMask()));
        }

        void sendRaw(byte[] b) {
            try {
                out.write(b);
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }

        void sendClose(int code, String reason) {
            ByteArrayOutputStream p = new ByteArrayOutputStream();
            p.write(code >> 8);
            p.write(code);
            p.writeBytes(bytes(reason));
            send(true, CLOSE, p.toByteArray());
        }

        /**
         * The next frame; null at the end of the stream (or a reset). Each received byte is
         * copied a bounded number of times, however the frames are split into reads.
         */
        Frame recv() {
            while (true) {
                int avail = end - start;
                long len = -1;
                int hl = 0;
                if (avail >= 2) {
                    assertEquals(0, buf[start + 1] & 0x80, "server frames are not masked");
                    assertEquals(0, buf[start] & 0x70, "no reserved bits");
                    int l7 = buf[start + 1] & 0x7f;
                    if (l7 == 126 && avail >= 4) {
                        len = ((buf[start + 2] & 0xff) << 8) | (buf[start + 3] & 0xff);
                        hl = 4;
                    } else if (l7 == 127 && avail >= 10) {
                        len = 0;
                        for (int k = 0; k < 8; k++) {
                            len = (len << 8) | (buf[start + 2 + k] & 0xff);
                        }
                        hl = 10;
                    } else if (l7 < 126) {
                        len = l7;
                        hl = 2;
                    }
                    if (len >= 0 && avail >= hl + len) {
                        Frame f = new Frame((buf[start] & 0x80) != 0, buf[start] & 0xf,
                                Arrays.copyOfRange(buf, start + hl, start + hl + (int) len));
                        start += hl + (int) len;
                        return f;
                    }
                }
                // Room after start for the whole frame if its length is known, else for a header
                // and a read's worth; the unread bytes move to the front (once per frame) or to a
                // larger buffer. Then there is room after end, since the frame is incomplete.
                long need = len >= 0 ? hl + len : 14 + 65536;
                if (buf.length - start < need) {
                    byte[] nb = buf.length >= need ? buf : new byte[(int) Math.max(need, 2L * buf.length)];
                    System.arraycopy(buf, start, nb, 0, avail);
                    buf = nb;
                    start = 0;
                    end = avail;
                }
                int n;
                try {
                    n = in.read(buf, end, buf.length - end);
                } catch (SocketException e) {
                    if (String.valueOf(e.getMessage()).contains("reset")) {
                        return null;
                    }
                    throw new AssertionError("read failed", e);
                } catch (IOException e) {
                    throw new AssertionError("read failed", e);
                }
                if (n < 0) {
                    return null;
                }
                end += n;
            }
        }

        /** Read binary frames until {@code want} bytes of output arrived; returns them. */
        byte[] recvOutput(int want) {
            ByteArrayOutputStream got = new ByteArrayOutputStream();
            while (got.size() < want) {
                Frame f = recv();
                if (f == null) {
                    fail("stream ended after " + latin1(got.toByteArray()));
                }
                assertEquals(BIN, f.opcode(), f.toString());
                assertTrue(f.fin());
                got.writeBytes(f.payload());
            }
            return got.toByteArray();
        }

        /** Expect output equal to {@code want}. */
        void expectOutput(byte[] want) {
            assertEquals(latin1(want), latin1(recvOutput(want.length)));
        }

        void expectOutput(String want) {
            expectOutput(bytes(want));
        }

        /** Read until a close frame (skipping output); its code and reason. */
        Close expectClose() {
            while (true) {
                Frame f = recv();
                if (f == null) {
                    fail("stream ended without a close frame");
                }
                if (f.opcode() == CLOSE) {
                    byte[] p = f.payload();
                    Integer code = p.length >= 2 ? ((p[0] & 0xff) << 8) | (p[1] & 0xff) : null;
                    try {
                        String reason = StandardCharsets.UTF_8.newDecoder()
                                .decode(java.nio.ByteBuffer.wrap(p, Math.min(2, p.length), Math.max(0, p.length - 2)))
                                .toString();
                        return new Close(code, reason);
                    } catch (java.nio.charset.CharacterCodingException e) {
                        throw new AssertionError("close reason is not UTF-8", e);
                    }
                }
            }
        }

        /** Expect the end of the stream (after the close frame). */
        void expectEof() {
            Frame f = recv();
            if (f != null) {
                fail("frame after close: " + f);
            }
        }

        @Override
        public void close() {
            try {
                s.close();
            } catch (IOException e) {
                // nothing to do
            }
        }
    }

    /** Byte {@code i} of the numbered output: it names its own position, so a skipped stretch is detectable. */
    static byte numberedAt(long i) {
        return (byte) ((i % 251) ^ (i / 251 % 7));
    }

    /** Bytes {@code from} to {@code from + len} of the numbered output. */
    static byte[] numbered(long from, int len) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) {
            b[i] = numberedAt(from + i);
        }
        return b;
    }

    /**
     * Read a client's frames of numbered output until {@code end} bytes of it are accounted for
     * ({@code end} may grow while this runs; it is read after each frame), checking that every
     * binary frame continues the output where the previous one, plus any skipped bytes, left
     * off. Returns received, skipped, notices.
     */
    static long[] follow(Ws ws, java.util.function.LongSupplier end) {
        long pos = 0;
        long received = 0;
        long skipped = 0;
        long notices = 0;
        while (pos < end.getAsLong()) {
            Frame f = ws.recv();
            if (f == null) {
                fail("disconnected at " + pos);
            }
            switch (f.opcode()) {
                case TEXT -> {
                    int n = skippedNotice(f.payload());
                    assertTrue(n > 0);
                    pos += n;
                    skipped += n;
                    notices++;
                }
                case BIN -> {
                    byte[] p = f.payload();
                    for (int i = 0; i < p.length; i++) {
                        if (p[i] != numberedAt(pos + i)) {
                            fail("output out of step at " + (pos + i));
                        }
                    }
                    pos += p.length;
                    received += p.length;
                }
                default -> fail("unexpected " + f);
            }
        }
        assertEquals(end.getAsLong(), pos);
        return new long[] {received, skipped, notices};
    }

    /** The N of a {@code {"skipped":N}} notice. */
    static int skippedNotice(byte[] payload) {
        String t = new String(payload, StandardCharsets.UTF_8);
        if (!t.startsWith("{\"skipped\":") || !t.endsWith("}")) {
            fail("unexpected notice " + t);
        }
        return Integer.parseInt(t.substring("{\"skipped\":".length(), t.length() - 1));
    }
}
