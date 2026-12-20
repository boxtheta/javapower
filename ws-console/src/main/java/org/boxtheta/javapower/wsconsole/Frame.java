package org.boxtheta.javapower.wsconsole;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The RFC 6455 frame format (section 5.2): encoding the server's frames and parsing the
 * client's.
 *
 * <pre>
 *  0                   1                   2                   3
 *  0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1
 * +-+-+-+-+-------+-+-------------+-------------------------------+
 * |F|R|R|R| opcode|M| Payload len |    Extended payload length    |
 * |I|S|S|S|  (4)  |A|     (7)     |             (16/64)           |
 * |N|V|V|V|       |S|             |   (if payload len==126/127)   |
 * | |1|2|3|       |K|             |                               |
 * +-+-+-+-+-------+-+-------------+ - - - - - - - - - - - - - - - +
 * |     Extended payload length continued, if payload len == 127  |
 * + - - - - - - - - - - - - - - - +-------------------------------+
 * |                               |Masking-key, if MASK set to 1  |
 * +-------------------------------+-------------------------------+
 * | Masking-key (continued)       |          Payload Data         |
 * +-------------------------------- - - - - - - - - - - - - - - - +
 * </pre>
 */
final class Frame {
    private Frame() {}

    /** Continuation frame. */
    static final int OP_CONTINUATION = 0x0;
    /** Text frame (UTF-8 payload). */
    static final int OP_TEXT = 0x1;
    /** Binary frame. */
    static final int OP_BINARY = 0x2;
    /** Close frame. */
    static final int OP_CLOSE = 0x8;
    /** Ping frame. */
    static final int OP_PING = 0x9;
    /** Pong frame. */
    static final int OP_PONG = 0xA;

    /** The largest payload of a control frame (section 5.5). */
    static final int MAX_CONTROL_PAYLOAD = 125;

    /**
     * A parsed frame header.
     *
     * @param rsv RSV1-3, as the three bits below FIN (non-zero is a protocol error without
     *     extensions)
     * @param mask the masking key, or null for an unmasked frame
     * @param headerLen bytes of the header itself, before the payload
     */
    record Header(boolean fin, int rsv, int opcode, byte[] mask, long payloadLen, int headerLen) {}

    /**
     * What {@link #parseHeader} returns for a length section 5.2 forbids: a 64-bit length with
     * the most significant bit set, or a length not in its shortest encoding.
     */
    static final Header BAD_LENGTH = new Header(false, 0, 0, null, -1, 0);

    /**
     * The header at {@code buf[off..off+len)}; null if those bytes do not hold all of it yet, and
     * {@link #BAD_LENGTH} for a 64-bit length with its most significant bit set or a length in a
     * longer encoding than it needs ("the minimal number of bytes MUST be used", section 5.2:
     * a 16-bit length below 126, a 64-bit one below 65536).
     */
    static Header parseHeader(byte[] buf, int off, int len) {
        if (len < 2) {
            return null;
        }
        int b0 = buf[off] & 0xff;
        int b1 = buf[off + 1] & 0xff;
        boolean fin = (b0 & 0x80) != 0;
        int rsv = (b0 >> 4) & 0x7;
        int opcode = b0 & 0xf;
        boolean masked = (b1 & 0x80) != 0;
        long payloadLen;
        int pos;
        switch (b1 & 0x7f) {
            case 126 -> {
                if (len < 4) {
                    return null;
                }
                payloadLen = ((buf[off + 2] & 0xff) << 8) | (buf[off + 3] & 0xff);
                if (payloadLen < 126) {
                    return BAD_LENGTH;
                }
                pos = 4;
            }
            case 127 -> {
                if (len < 10) {
                    return null;
                }
                long n = 0;
                for (int k = 0; k < 8; k++) {
                    n = (n << 8) | (buf[off + 2 + k] & 0xff);
                }
                if (n < 0x10000) { // negative too: the most significant bit is set
                    return BAD_LENGTH;
                }
                payloadLen = n;
                pos = 10;
            }
            default -> {
                payloadLen = b1 & 0x7f;
                pos = 2;
            }
        }
        byte[] mask = null;
        if (masked) {
            if (len < pos + 4) {
                return null;
            }
            mask = new byte[] {buf[off + pos], buf[off + pos + 1], buf[off + pos + 2], buf[off + pos + 3]};
            pos += 4;
        }
        return new Header(fin, rsv, opcode, mask, payloadLen, pos);
    }

    /** XOR {@code data} with the masking key (section 5.3). Masking and unmasking are the same. */
    static void applyMask(byte[] data, byte[] key) {
        for (int i = 0; i < data.length; i++) {
            data[i] ^= key[i & 3];
        }
    }

    /**
     * The header of an unmasked frame carrying {@code payloadLen} bytes: FIN as given and the
     * shortest length encoding.
     */
    static byte[] header(boolean fin, int opcode, long payloadLen) {
        int first = (fin ? 0x80 : 0) | (opcode & 0xf);
        if (payloadLen < 126) {
            return new byte[] {(byte) first, (byte) payloadLen};
        }
        if (payloadLen <= 0xffff) {
            return new byte[] {(byte) first, 126, (byte) (payloadLen >> 8), (byte) payloadLen};
        }
        byte[] h = new byte[10];
        h[0] = (byte) first;
        h[1] = 127;
        for (int k = 0; k < 8; k++) {
            h[2 + k] = (byte) (payloadLen >>> (56 - 8 * k));
        }
        return h;
    }

    /** Append an unmasked frame (the server does not mask) to {@code out}. */
    static void encode(ByteArrayOutputStream out, boolean fin, int opcode, byte[] payload) {
        out.writeBytes(header(fin, opcode, payload.length));
        out.writeBytes(payload);
    }

    /** An unmasked frame as one array. */
    static byte[] encode(boolean fin, int opcode, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(payload.length + 10);
        encode(out, fin, opcode, payload);
        return out.toByteArray();
    }

    /**
     * The payload of a close frame: the status code and a reason, which is cut to keep the
     * payload within the control frame limit (on a character boundary).
     */
    static byte[] closePayload(int code, String reason) {
        byte[] r = reason.getBytes(StandardCharsets.UTF_8);
        int end = Math.min(r.length, MAX_CONTROL_PAYLOAD - 2);
        // Back up to the first byte of a character: continuation bytes are 10xxxxxx.
        while (end < r.length && end > 0 && (r[end] & 0xc0) == 0x80) {
            end--;
        }
        byte[] p = new byte[2 + end];
        p[0] = (byte) (code >> 8);
        p[1] = (byte) code;
        System.arraycopy(r, 0, p, 2, end);
        return p;
    }

    /**
     * Whether a client may send {@code code} in a close frame (section 7.4): the defined codes
     * other than those reserved for local use (1004, 1005, 1006, 1015), and the ranges 3000-4999
     * for libraries and applications.
     */
    static boolean validCloseCode(int code) {
        return (code >= 1000 && code <= 1003) || (code >= 1007 && code <= 1014) || (code >= 3000 && code <= 4999);
    }
}
