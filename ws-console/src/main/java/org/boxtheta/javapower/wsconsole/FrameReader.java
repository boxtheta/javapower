package org.boxtheta.javapower.wsconsole;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Reads a client's frames (RFC 6455 section 5) from a byte source and returns whole messages and
 * control frames, checking every header against the protocol and the message size limit before
 * any of its payload is read.
 *
 * <p>Memory and work are bounded by the limits, whatever the client declares or however it
 * splits its data: the read buffer has a fixed size ({@link #CHUNK}, or the bytes that followed
 * the request head if those are more); a payload is copied out of it, or read straight into the
 * message being assembled, which grows by doubling as data arrives and never beyond
 * {@code maxMessage}. The whole message is handed over in the array it was assembled in. So
 * reading a message costs time linear in its size, and allocates about twice its size in all;
 * the most a reader holds at once is during the last doubling, the old array and the new one:
 * at most 1.5 times {@code maxMessage} plus the read buffer.
 */
final class FrameReader {
    /** The read buffer's size, and the most a single read asks the source for. */
    static final int CHUNK = 16 * 1024;

    /** The longest frame header: 2 bytes, a 64-bit length and a masking key. */
    private static final int MAX_HEADER = 14;

    /** Where the bytes come from. */
    @FunctionalInterface
    interface Source {
        /** Read into {@code dst}, which has room: the number of bytes read (at least 1), or a negative number at the end. */
        int read(ByteBuffer dst);
    }

    /** What {@link #next} found; null stands for the end of the stream. */
    sealed interface Event permits Message, Control, Failure {}

    /**
     * A whole data message, {@code data[0..length)} ({@code data} may be longer: it is the
     * array the message was assembled in, handed over without a trimming copy); {@code text}
     * for a text message (not yet checked for UTF-8).
     */
    record Message(boolean text, byte[] data, int length) implements Event {
        /** The message as an array of its own length (a copy only if {@code data} is longer). */
        byte[] bytes() {
            return data.length == length ? data : Arrays.copyOf(data, length);
        }
    }

    /** A control frame (close, ping or pong) and its unmasked payload. */
    record Control(int opcode, byte[] payload) implements Event {}

    /** The client broke the protocol or a limit: fail the connection with {@code code}. */
    record Failure(int code, String reason) implements Event {}

    private final Source src;
    private final int maxMessage;

    /** Received bytes not yet consumed: {@code buf[rpos..wpos)}. */
    private final byte[] buf;
    private int rpos;
    private int wpos;

    /** The message being assembled: its opcode (-1 for none) and data, {@code msg[0..msgLen)}. */
    private int msgOp = -1;
    private byte[] msg;
    private int msgLen;

    /** Bytes moved between arrays (buffer to payload, growth, compaction), for tests that check the work is linear. */
    private long copied;

    /**
     * A reader of {@code src}. {@code leftover} is what the client sent right after its request
     * head; it is read first.
     */
    FrameReader(Source src, byte[] leftover, int maxMessage) {
        this.src = src;
        this.maxMessage = maxMessage;
        buf = new byte[Math.max(CHUNK, leftover.length)];
        System.arraycopy(leftover, 0, buf, 0, leftover.length);
        wpos = leftover.length;
    }

    /** Bytes moved between arrays so far. */
    long copied() {
        return copied;
    }

    /** The bytes the reader holds now: its buffer and the message being assembled. */
    long footprint() {
        return buf.length + (msg == null ? 0 : msg.length);
    }

    /** The next message, control frame or failure; null at the end of the stream. */
    Event next() {
        while (true) {
            Frame.Header h = Frame.parseHeader(buf, rpos, wpos - rpos);
            if (h == null) {
                if (!fill()) {
                    return null;
                }
                continue;
            }
            if (h == Frame.BAD_LENGTH) {
                return new Failure(WsConsole.PROTOCOL_ERROR, "bad length");
            }
            String why = checkHeader(h, msgOp >= 0 ? msgLen : -1, maxMessage);
            if (why != null) {
                return new Failure(why.equals("message too big") ? WsConsole.TOO_BIG : WsConsole.PROTOCOL_ERROR, why);
            }
            rpos += h.headerLen();
            // checkHeader bounds the length by MAX_CONTROL_PAYLOAD or by what the limit leaves.
            int len = (int) h.payloadLen();
            if (isControl(h.opcode())) {
                byte[] payload = new byte[len];
                if (!readPayload(payload, 0, len, h.mask(), false)) {
                    return null;
                }
                return new Control(h.opcode(), payload);
            }
            if (msgOp < 0) {
                msgOp = h.opcode();
                msgLen = 0;
                msg = new byte[0];
            }
            if (!readPayload(null, msgLen, len, h.mask(), true)) {
                return null;
            }
            if (h.fin()) {
                Message m = new Message(msgOp == Frame.OP_TEXT, msg, msgLen);
                msgOp = -1;
                msg = null;
                msgLen = 0;
                return m;
            }
        }
    }

    private static boolean isControl(int opcode) {
        return opcode == Frame.OP_CLOSE || opcode == Frame.OP_PING || opcode == Frame.OP_PONG;
    }

    /**
     * Read more into the buffer, which holds less than a header: false at the end of the stream.
     * What is left of the buffer is at most a partial header, moved to the front when the
     * buffer is full, so there is always room.
     */
    private boolean fill() {
        if (rpos == wpos) {
            rpos = 0;
            wpos = 0;
        } else if (buf.length - wpos < MAX_HEADER) {
            int n = wpos - rpos;
            System.arraycopy(buf, rpos, buf, 0, n);
            copied += n;
            rpos = 0;
            wpos = n;
        }
        int n = src.read(ByteBuffer.wrap(buf, wpos, Math.min(CHUNK, buf.length - wpos)));
        if (n <= 0) {
            return false;
        }
        wpos += n;
        return true;
    }

    /**
     * Read {@code len} payload bytes and unmask them: into {@code dst} at {@code off}, or with
     * {@code intoMessage} at the end of the message (which grows as they arrive). Bytes already
     * in the buffer are copied from it; once it is empty, the rest is read straight into the
     * destination, never past the end of the frame. False at the end of the stream.
     */
    private boolean readPayload(byte[] dst, int off, int len, byte[] mask, boolean intoMessage) {
        int done = 0;
        while (done < len) {
            int at = off + done;
            if (intoMessage) {
                if (msg.length == at) {
                    growMessage();
                }
                dst = msg;
            }
            // Within the frame and the room the destination has.
            int want = Math.min(len - done, dst.length - at);
            int n;
            if (rpos < wpos) {
                n = Math.min(want, wpos - rpos);
                System.arraycopy(buf, rpos, dst, at, n);
                copied += n;
                rpos += n;
            } else {
                n = src.read(ByteBuffer.wrap(dst, at, Math.min(want, CHUNK)));
                if (n <= 0) {
                    return false;
                }
            }
            for (int i = 0; i < n; i++) {
                dst[at + i] ^= mask[(done + i) & 3];
            }
            done += n;
            if (intoMessage) {
                msgLen += n;
            }
        }
        return true;
    }

    /**
     * The message array is full: double it (to 256 bytes at first, and at most to
     * {@code maxMessage}, which the header check keeps the message within, so a byte more always
     * fits).
     */
    private void growMessage() {
        long want = Math.max(2L * msg.length, 256);
        int cap = (int) Math.min(want, Math.max(maxMessage, msgLen + 1L));
        msg = Arrays.copyOf(msg, cap);
        copied += msgLen;
    }

    /**
     * Check a client frame header against RFC 6455 and the message size limit: null if it is
     * fine, else the reason, {@code "message too big"} for close code 1009 and anything else for
     * 1002. {@code soFar} is the size of the message being assembled (at most
     * {@code maxMessage}), or -1 if there is none.
     */
    static String checkHeader(Frame.Header h, int soFar, int maxMessage) {
        if (h.rsv() != 0) {
            return "reserved bits set";
        }
        if (h.mask() == null) {
            return "client frames must be masked";
        }
        switch (h.opcode()) {
            case Frame.OP_CLOSE, Frame.OP_PING, Frame.OP_PONG -> {
                if (!h.fin()) {
                    return "fragmented control frame";
                }
                if (h.payloadLen() > Frame.MAX_CONTROL_PAYLOAD) {
                    return "control frame too long";
                }
                return null;
            }
            case Frame.OP_TEXT, Frame.OP_BINARY, Frame.OP_CONTINUATION -> {
                int before;
                if (h.opcode() == Frame.OP_CONTINUATION) {
                    if (soFar < 0) {
                        return "continuation without a message";
                    }
                    before = soFar;
                } else {
                    if (soFar >= 0) {
                        return "new message inside a fragmented one";
                    }
                    before = 0;
                }
                // Compared with what the limit leaves rather than added up, so that a declared
                // length near 2^63 cannot overflow past the check.
                if (h.payloadLen() > (long) maxMessage - before) {
                    return "message too big";
                }
                return null;
            }
            default -> {
                return "reserved opcode";
            }
        }
    }
}
