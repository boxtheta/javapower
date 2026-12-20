package org.boxtheta.javapower.wsconsole;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** The frame format; rhyp's {@code frame.rs} tests. */
class FrameTest {
    private static final byte[] KEY = {0x37, (byte) 0xfa, 0x21, 0x3d};

    private static byte[] masked(int firstByte, byte[] payload, byte[] mask) {
        return TestClient.encodeFrame(firstByte, payload, mask);
    }

    private static void roundTrip(int len, byte[] mask, int expectHeader) {
        byte[] payload = new byte[len];
        for (int i = 0; i < len; i++) {
            payload[i] = (byte) (i * 7 + 3);
        }
        // The server encodes unmasked frames; masked ones come from the independent test encoder.
        byte[] wire = mask == null ? Frame.encode(true, Frame.OP_BINARY, payload) : masked(0x82, payload, mask);
        Frame.Header h = Frame.parseHeader(wire, 0, wire.length);
        assertNotNull(h);
        assertEquals(expectHeader, h.headerLen(), "len " + len);
        assertEquals(len, h.payloadLen());
        assertTrue(h.fin());
        assertEquals(0, h.rsv());
        assertEquals(Frame.OP_BINARY, h.opcode());
        assertArrayEquals(mask, h.mask());
        assertEquals(h.headerLen() + len, wire.length);
        byte[] body = Arrays.copyOfRange(wire, h.headerLen(), wire.length);
        if (h.mask() != null) {
            if (len > 0) {
                assertFalse(Arrays.equals(payload, body), "masked payload is not plain");
            }
            Frame.applyMask(body, h.mask());
        }
        assertArrayEquals(payload, body);
        // Every proper prefix of the header is "incomplete".
        for (int cut = 0; cut < h.headerLen(); cut++) {
            assertNull(Frame.parseHeader(wire, 0, cut));
        }
        // An offset into a larger buffer reads the same header.
        byte[] shifted = new byte[wire.length + 3];
        System.arraycopy(wire, 0, shifted, 3, wire.length);
        assertEquals(h.headerLen(), Frame.parseHeader(shifted, 3, wire.length).headerLen());
    }

    /** 7-bit, 16-bit and 64-bit lengths at their boundaries, masked and not. */
    @Test
    void frameRoundTrips() {
        int[][] cases = {{0, 2}, {1, 2}, {125, 2}, {126, 4}, {127, 4}, {0xffff, 4}, {0x10000, 10}, {200_000, 10}};
        for (byte[] mask : new byte[][] {null, KEY}) {
            int m = mask != null ? 4 : 0;
            for (int[] c : cases) {
                roundTrip(c[0], mask, c[1] + m);
            }
        }
    }

    /** The examples of RFC 6455 section 5.7. */
    @Test
    void rfc6455Examples() {
        byte[] hello = "Hello".getBytes(StandardCharsets.US_ASCII);
        assertArrayEquals(new byte[] {(byte) 0x81, 0x05, 0x48, 0x65, 0x6c, 0x6c, 0x6f},
                Frame.encode(true, Frame.OP_TEXT, hello));
        // The masked example, parsed and unmasked by the server's code.
        byte[] maskedHello = {(byte) 0x81, (byte) 0x85, 0x37, (byte) 0xfa, 0x21, 0x3d, 0x7f, (byte) 0x9f, 0x4d, 0x51,
            0x58};
        Frame.Header h = Frame.parseHeader(maskedHello, 0, maskedHello.length);
        byte[] body = Arrays.copyOfRange(maskedHello, h.headerLen(), maskedHello.length);
        Frame.applyMask(body, h.mask());
        assertArrayEquals(hello, body);

        // A fragmented unmasked text message.
        java.io.ByteArrayOutputStream w = new java.io.ByteArrayOutputStream();
        Frame.encode(w, false, Frame.OP_TEXT, "Hel".getBytes(StandardCharsets.US_ASCII));
        Frame.encode(w, true, Frame.OP_CONTINUATION, "lo".getBytes(StandardCharsets.US_ASCII));
        byte[] frag = w.toByteArray();
        assertArrayEquals(new byte[] {0x01, 0x03, 0x48, 0x65, 0x6c, (byte) 0x80, 0x02, 0x6c, 0x6f}, frag);
        h = Frame.parseHeader(frag, 0, frag.length);
        assertFalse(h.fin());
        assertEquals(Frame.OP_TEXT, h.opcode());

        // Unmasked ping, 256 and 65536 byte binary headers.
        assertArrayEquals(new byte[] {(byte) 0x89, 0x05, 0x48, 0x65, 0x6c, 0x6c, 0x6f},
                Frame.encode(true, Frame.OP_PING, hello));
        assertArrayEquals(new byte[] {(byte) 0x82, 0x7e, 0x01, 0x00},
                Arrays.copyOf(Frame.encode(true, Frame.OP_BINARY, new byte[256]), 4));
        assertArrayEquals(new byte[] {(byte) 0x82, 0x7f, 0, 0, 0, 0, 0, 0x01, 0, 0},
                Arrays.copyOf(Frame.encode(true, Frame.OP_BINARY, new byte[65536]), 10));
    }

    @Test
    void headerBits() {
        // RSV1 and RSV3 set, reserved opcode 0x3.
        byte[] b = {0x53, (byte) 0x80, 1, 2, 3, 4};
        Frame.Header h = Frame.parseHeader(b, 0, b.length);
        assertFalse(h.fin());
        assertEquals(0b101, h.rsv());
        assertEquals(3, h.opcode());
        assertArrayEquals(new byte[] {1, 2, 3, 4}, h.mask());
        // A 64-bit length with the top bit set.
        byte[] big = {(byte) 0x82, 0x7f, (byte) 0x80, 0, 0, 0, 0, 0, 0, 0};
        assertSame(Frame.BAD_LENGTH, Frame.parseHeader(big, 0, big.length));
        // Not the shortest encoding: a 16-bit length below 126, a 64-bit one below 65536.
        byte[][] longer = {{(byte) 0x82, 0x7e, 0, 5}, {(byte) 0x82, 0x7e, 0, 125}, {(byte) 0x89, 0x7e, 0, 1},
            {(byte) 0x82, 0x7f, 0, 0, 0, 0, 0, 0, 0, 5}, {(byte) 0x82, 0x7f, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff}};
        for (byte[] l : longer) {
            assertSame(Frame.BAD_LENGTH, Frame.parseHeader(l, 0, l.length), Arrays.toString(l));
        }
        byte[] shortest16 = {(byte) 0x82, 0x7e, 0, 126};
        assertEquals(126, Frame.parseHeader(shortest16, 0, 4).payloadLen());
        byte[] shortest64 = {(byte) 0x82, 0x7f, 0, 0, 0, 0, 0, 1, 0, 0};
        assertEquals(65536, Frame.parseHeader(shortest64, 0, 10).payloadLen());
    }

    @Test
    void closePayloadsAndCodes() {
        assertArrayEquals(new byte[] {0x03, (byte) 0xe9, 'b', 'y', 'e'}, Frame.closePayload(1001, "bye"));
        String longReason = "é".repeat(100); // 200 bytes
        byte[] p = Frame.closePayload(1000, longReason);
        assertTrue(p.length <= Frame.MAX_CONTROL_PAYLOAD);
        assertTrue(Http.isUtf8(p, 2, p.length - 2));
        assertEquals(2 + 122, p.length, "cut at a character boundary below 123 bytes");
        for (int ok : new int[] {1000, 1001, 1002, 1003, 1007, 1008, 1009, 1010, 1011, 3000, 4999}) {
            assertTrue(Frame.validCloseCode(ok), "" + ok);
        }
        for (int bad : new int[] {0, 999, 1004, 1005, 1006, 1015, 1016, 2999, 5000, 65535}) {
            assertFalse(Frame.validCloseCode(bad), "" + bad);
        }
    }
}
