package org.boxtheta.javapower.wsconsole;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The HTTP helpers; rhyp's {@code http.rs} tests, plus the ones Java's string API needs. */
class HttpTest {
    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void parsesAHandshakeHead() throws Exception {
        Http.Request r = Http.parseHead(b("GET /console/0?replay=0&token=a%2Bb+c HTTP/1.1\r\n"
                + "Host: 127.0.0.1:8080\r\nUpgrade: websocket\r\nConnection: keep-alive, Upgrade\r\n"
                + "X-Twice: a\r\nx-twice: b\r\n\r\n"));
        assertEquals("GET", r.method());
        assertEquals("/console/0", r.path());
        assertTrue(r.http11());
        assertEquals("127.0.0.1:8080", r.header("host"));
        assertTrue(r.headerHasToken("connection", "upgrade"));
        assertTrue(r.headerHasToken("upgrade", "WebSocket"));
        assertTrue(r.headerHasProtocol("upgrade", "WEBSOCKET"));
        assertFalse(r.headerHasToken("connection", "close"));
        assertEquals("a, b", r.header("x-twice"));
        assertArrayEquals(b("0"), r.queryParam("replay"));
        assertArrayEquals(b("a+b+c"), r.queryParam("token"));
        assertNull(r.queryParam("missing"));
    }

    @Test
    void rejectsMalformedHeads() {
        byte[][] bad = {
            b("GET / HTTP/1.1 extra\r\n\r\n"),
            b("GET /\r\n\r\n"),
            b("get / HTTP/1.1\r\n\r\n"),
            b("GET / HTTP/2.0\r\n\r\n"),
            b("GET example.com HTTP/1.1\r\n\r\n"),
            b("GET / HTTP/1.1\r\nNo colon\r\n\r\n"),
            b("GET / HTTP/1.1\r\nBad name: x\r\n\r\n"),
            b("GET / HTTP/1.1\r\nA: b\r\n folded\r\n\r\n"),
            b("GET / HTTP/1.1\r\nA: ÿ\r\n\r\n"),
            // Control characters other than tab, anywhere in a header line.
            b("GET / HTTP/1.1\r\nA: x\ry\r\n\r\n"),
            b("GET / HTTP/1.1\r\nA: x\ny\r\n\r\n"),
            b("GET / HTTP/1.1\r\nA: x\u0000y\r\n\r\n"),
            b("GET / HTTP/1.1\r\nA: x\u007f\r\n\r\n"),
            b("GET / HTTP/1.1\r\nA: \u0001\r\n\r\n"),
            b("GET / HTTP/1.1\r\nA: x\r\r\n\r\n"),
        };
        for (byte[] head : bad) {
            Http.BadRequest e = assertThrows(Http.BadRequest.class, () -> Http.parseHead(head),
                    new String(head, StandardCharsets.ISO_8859_1));
            assertEquals(Http.ReadError.MALFORMED, e.error);
        }
        StringBuilder many = new StringBuilder();
        for (int i = 0; i <= Http.MAX_HEADERS; i++) {
            many.append("H").append(i).append(": x\r\n");
        }
        Http.BadRequest e = assertThrows(Http.BadRequest.class,
                () -> Http.parseHead(b("GET / HTTP/1.1\r\n" + many + "\r\n")));
        assertEquals(Http.ReadError.TOO_LARGE, e.error);
        assertFalse(assertDoesNotThrowParse("GET / HTTP/1.0\r\n\r\n").http11());
        // Tabs and non-ASCII text are fine in a value.
        assertEquals("a\tb", assertDoesNotThrowParse("GET / HTTP/1.1\r\nA:\ta\tb \r\n\r\n").header("a"));
        Http.Request utf8;
        try {
            utf8 = Http.parseHead("GET / HTTP/1.1\r\nA: été\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        } catch (Http.BadRequest x) {
            throw new AssertionError(x);
        }
        assertEquals("été", utf8.header("a"));
    }

    private static Http.Request assertDoesNotThrowParse(String head) {
        try {
            return Http.parseHead(b(head));
        } catch (Http.BadRequest e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void percentDecoding() {
        assertArrayEquals(b("a b/c"), Http.percentDecode("a%20b%2Fc"));
        assertArrayEquals(new byte[] {(byte) 0xc3, (byte) 0xa9}, Http.percentDecode("%C3%a9"));
        assertNull(Http.percentDecode("%2"));
        assertNull(Http.percentDecode("%zz"));
        assertNull(Http.percentDecode("%+1"));
        // Non-ASCII digits are not hex digits.
        assertNull(Http.percentDecode("%١٢"));
        assertArrayEquals("é".getBytes(StandardCharsets.UTF_8), Http.percentDecode("é"));
    }

    @Test
    void jsonStrings() {
        assertEquals("\"a\\\"b\\\\c\\n\\u0001\\u003c\"", Http.jsonString("a\"b\\c\n\u0001<"));
        assertEquals("\"é\"", Http.jsonString("é"));
        assertEquals("\"\\u2028\\u0026\"", Http.jsonString(" &"));
    }

    @Test
    void constantTimeComparison() {
        assertTrue(Http.constantTimeEq(b("secret"), b("secret")));
        assertTrue(Http.constantTimeEq(b(""), b("")));
        assertFalse(Http.constantTimeEq(b("secret"), b("secreT")));
        assertFalse(Http.constantTimeEq(b("secret"), b("secret2")));
        assertFalse(Http.constantTimeEq(b("secret"), b("")));
        assertFalse(Http.constantTimeEq(b(""), b("x")));
    }

    /**
     * Trimming removes only HTTP's optional white space (spaces and tabs), stricter than rhyp's
     * Unicode trim; case folding follows Rust's ASCII rules, not Java's.
     */
    @Test
    void trimOwsAndCaseAsRhypDoes() {
        assertEquals("a", Http.trim(" \t a \t "));
        assertEquals("\u00a0a\u3000", Http.trim(" \u00a0a\u3000 "), "other white space is part of the value");
        assertEquals("\u0001a\u0001", Http.trim("\u0001a\u0001"), "control characters are not white space");
        assertTrue(Http.eqIgnoreAsciiCase("WebSocket", "websocket"));
        assertFalse(Http.eqIgnoreAsciiCase("K", "k"), "the Kelvin sign is not K");
        assertEquals("İx", Http.asciiLower("İX"));
    }

    @Test
    void utf8Checks() {
        assertTrue(Http.isUtf8(b("plain"), 0, 5));
        assertFalse(Http.isUtf8(new byte[] {(byte) 0xc3, 0x28}, 0, 2));
        // An encoded surrogate and an overlong form are not UTF-8.
        assertFalse(Http.isUtf8(new byte[] {(byte) 0xed, (byte) 0xa0, (byte) 0x80}, 0, 3));
        assertFalse(Http.isUtf8(new byte[] {(byte) 0xc0, (byte) 0xaf}, 0, 2));
        assertNull(Http.utf8(new byte[] {(byte) 0xff}));
    }

    /** A source that hands out {@code data} in the pieces {@code cuts} marks, then 1 byte at a time. */
    private static Http.Source pieces(byte[] data, int... cuts) {
        int[] pos = {0};
        int[] k = {0};
        return (dst, deadline) -> {
            if (pos[0] == data.length) {
                return -1;
            }
            int upTo = k[0] < cuts.length ? cuts[k[0]++] : pos[0] + 1;
            int n = Math.min(dst.remaining(), Math.max(1, upTo - pos[0]));
            dst.put(data, pos[0], n);
            pos[0] += n;
            return n;
        };
    }

    /**
     * The blank line that ends the head is found however the reads split it: at every cut in the
     * last bytes, and with one byte per read. Then the rest after the head is kept.
     */
    @Test
    void headEndSplitAcrossReads() throws Exception {
        byte[] req = b("GET /consoles HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\nxyz");
        int head = req.length - 3;
        for (int cut = 1; cut < req.length; cut++) {
            Http.Head h = Http.readRequest(pieces(req, cut, req.length), Long.MAX_VALUE);
            assertEquals("/consoles", h.request().path(), "cut at " + cut);
        }
        for (int cut = head - 5; cut < head; cut++) {
            for (int cut2 = cut + 1; cut2 <= head; cut2++) {
                Http.Head h = Http.readRequest(pieces(req, cut, cut2, req.length), Long.MAX_VALUE);
                assertEquals("/consoles", h.request().path(), "cuts at " + cut + ", " + cut2);
            }
        }
        // A byte at a time: nothing is read past the head.
        Http.Head h = Http.readRequest(pieces(req), Long.MAX_VALUE);
        assertEquals("127.0.0.1", h.request().header("host"));
        assertEquals(0, h.rest().length);
        // In one read, what follows the head is kept.
        assertArrayEquals(b("xyz"), Http.readRequest(pieces(req, req.length), Long.MAX_VALUE).rest());
    }

    /** The in-place UTF-8 check agrees with the JDK's strict decoder, and allocates nothing. */
    @Test
    void utf8CheckAgreesWithTheJdk() {
        java.util.Random rnd = new java.util.Random(5);
        java.nio.charset.CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
        int[] interesting = {0x00, 0x7f, 0x80, 0xbf, 0xc0, 0xc1, 0xc2, 0xdf, 0xe0, 0xa0, 0x9f, 0xed, 0xef, 0xf0, 0x90,
            0x8f, 0xf4, 0xf5, 0xff, 'a'};
        for (int i = 0; i < 200_000; i++) {
            byte[] b = new byte[1 + rnd.nextInt(6)];
            for (int k = 0; k < b.length; k++) {
                b[k] = (byte) (rnd.nextBoolean() ? interesting[rnd.nextInt(interesting.length)] : rnd.nextInt(256));
            }
            boolean jdk;
            try {
                dec.reset().decode(java.nio.ByteBuffer.wrap(b));
                jdk = true;
            } catch (java.nio.charset.CharacterCodingException e) {
                jdk = false;
            }
            assertEquals(jdk, Http.isUtf8(b, 0, b.length), java.util.Arrays.toString(b));
        }
        // Offsets are honoured.
        assertTrue(Http.isUtf8(new byte[] {'x', (byte) 0xc3, (byte) 0xa9, (byte) 0xff}, 1, 2));
        assertFalse(Http.isUtf8(new byte[] {'x', (byte) 0xc3, (byte) 0xa9, (byte) 0xff}, 1, 3));
        assertFalse(Http.isUtf8(new byte[] {'x', (byte) 0xc3, (byte) 0xa9}, 0, 2), "cut inside a character");
    }
}
