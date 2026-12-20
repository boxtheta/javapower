package org.boxtheta.javapower.wsconsole;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import java.util.function.IntUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * The frame reader without sockets: whatever the client declares and however its bytes are split
 * into reads, the reader does work linear in what it reads, holds no more than the limits allow,
 * and rejects what RFC 6455 and the limits forbid before reading the payload.
 */
class FrameReaderTest {
    private static final byte[] M = {0x11, 0x22, 0x33, 0x44};

    /**
     * A source over {@code data} that hands out at most {@code piece.applyAsInt(k)} bytes on its
     * k-th read (at least 1), and counts what it handed out.
     */
    private static final class Pieces implements FrameReader.Source {
        final byte[] data;
        final IntUnaryOperator piece;
        int pos;
        int reads;
        int maxAsked;

        Pieces(byte[] data, IntUnaryOperator piece) {
            this.data = data;
            this.piece = piece;
        }

        @Override
        public int read(ByteBuffer dst) {
            assertTrue(dst.hasRemaining(), "read with no room");
            maxAsked = Math.max(maxAsked, dst.remaining());
            if (pos == data.length) {
                return -1;
            }
            int n = Math.min(Math.min(dst.remaining(), Math.max(1, piece.applyAsInt(reads++))), data.length - pos);
            dst.put(data, pos, n);
            pos += n;
            return n;
        }
    }

    private static byte[] pattern(int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            b[i] = (byte) (i * 31 + i / 251);
        }
        return b;
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    /** A header with the given length encoding (7, 16 or 64 bits) whatever the length, masked with {@link #M}. */
    private static byte[] header(int firstByte, long len, int bits) {
        ByteArrayOutputStream h = new ByteArrayOutputStream();
        h.write(firstByte);
        switch (bits) {
            case 7 -> h.write(0x80 | (int) len);
            case 16 -> {
                h.write(0x80 | 126);
                h.write((int) (len >> 8));
                h.write((int) len);
            }
            default -> {
                h.write(0x80 | 127);
                for (int k = 7; k >= 0; k--) {
                    h.write((int) (len >>> (8 * k)));
                }
            }
        }
        h.writeBytes(M);
        return h.toByteArray();
    }

    private static FrameReader.Event readOne(byte[] wire, int maxMessage, IntUnaryOperator piece) {
        return new FrameReader(new Pieces(wire, piece), new byte[0], maxMessage).next();
    }

    /**
     * Reading a frame costs work linear in its size however it is split: a 1 MiB frame read a
     * byte, 16 bytes or a random number of bytes at a time moves at most three times its size
     * between arrays (the first port moved the whole partial frame on every read).
     */
    @Test
    void workIsLinearInTheFrameSize() {
        byte[] payload = pattern(1 << 20);
        byte[] wire = TestClient.encodeFrame(0x82, payload, M);
        Random rnd = new Random(1);
        IntUnaryOperator[] splits = {k -> 1, k -> 16, k -> 1 + rnd.nextInt(3000), k -> 1 << 20};
        for (IntUnaryOperator split : splits) {
            Pieces src = new Pieces(wire, split);
            FrameReader r = new FrameReader(src, new byte[0], 1 << 20);
            FrameReader.Message m = assertInstanceOf(FrameReader.Message.class, r.next());
            assertArrayEquals(payload, m.bytes());
            assertTrue(r.copied() <= 3L * payload.length, r.copied() + " bytes moved for " + payload.length);
            assertNull(r.next());
        }
    }

    /** A message in many small fragments is linear too: the message grows by doubling. */
    @Test
    void fragmentedMessageWorkIsLinear() {
        byte[] payload = pattern(1 << 20);
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        int piece = 100;
        for (int off = 0; off < payload.length; off += piece) {
            int n = Math.min(piece, payload.length - off);
            boolean last = off + n == payload.length;
            int op = off == 0 ? Frame.OP_BINARY : Frame.OP_CONTINUATION;
            wire.writeBytes(TestClient.encodeFrame((last ? 0x80 : 0) | op, Arrays.copyOfRange(payload, off, off + n), M));
            if (off % (piece * 1000) == 0) {
                wire.writeBytes(TestClient.encodeFrame(0x89, new byte[] {7}, M)); // a ping in between
            }
        }
        FrameReader r = new FrameReader(new Pieces(wire.toByteArray(), k -> 7), new byte[0], 1 << 20);
        FrameReader.Event e;
        int pings = 0;
        while ((e = r.next()) instanceof FrameReader.Control c) {
            assertEquals(Frame.OP_PING, c.opcode());
            assertArrayEquals(new byte[] {7}, c.payload());
            pings++;
        }
        assertEquals(11, pings);
        assertArrayEquals(payload, assertInstanceOf(FrameReader.Message.class, e).bytes());
        assertTrue(r.copied() <= 4L * payload.length, r.copied() + " bytes moved for " + payload.length);
    }

    /**
     * A continuation frame whose declared length would overflow past the limit when added to
     * the message so far is refused with 1009 from its header, before anything more is read.
     */
    @Test
    void continuationOverflowIsRefusedFromTheHeader() {
        long[][] cases = {{1, Long.MAX_VALUE}, {256, Long.MAX_VALUE - 100}, {600, 401}, {1, 1L << 40}};
        for (long[] c : cases) {
            byte[] first = TestClient.encodeFrame(0x02, new byte[(int) c[0]], M);
            byte[] cont = TestClient.encodeFrame(0x80, new byte[0], M, c[1]);
            byte[] junk = new byte[1 << 20];
            Pieces src = new Pieces(concat(first, cont, junk), k -> 4096);
            FrameReader.Failure f = assertInstanceOf(FrameReader.Failure.class,
                    new FrameReader(src, new byte[0], 1000).next());
            assertEquals(new FrameReader.Failure(1009, "message too big"), f, Arrays.toString(c));
            assertTrue(src.pos <= first.length + cont.length + FrameReader.CHUNK, src.pos + " bytes read");
        }
        // Exactly the limit with a continuation is fine.
        byte[] ok = concat(TestClient.encodeFrame(0x02, new byte[600], M), TestClient.encodeFrame(0x80, new byte[400], M));
        assertEquals(1000, assertInstanceOf(FrameReader.Message.class, readOne(ok, 1000, k -> 3)).length());
    }

    /** What the reader holds grows with the data received, not with the length a header declares. */
    @Test
    void memoryFollowsTheDataNotTheDeclaredLength() {
        byte[] head = TestClient.encodeFrame(0x82, new byte[0], M, (1 << 30) - 1);
        byte[] some = new byte[1000];
        FrameReader r = new FrameReader(new Pieces(concat(head, some), k -> 100), new byte[0], 1 << 30);
        assertNull(r.next()); // the stream ends inside the payload
        assertTrue(r.footprint() <= 2L * FrameReader.CHUNK + 2048, r.footprint() + " bytes held");
    }

    /** Lengths in a longer encoding than they need are a protocol error, on data and control frames. */
    @Test
    void nonMinimalLengthsAreRefused() {
        Object[][] cases = {{0x82, 5L, 16}, {0x82, 125L, 16}, {0x82, 5L, 64}, {0x82, 0xffffL, 64}, {0x89, 1L, 16},
            {0x88, 2L, 64}};
        for (Object[] c : cases) {
            long len = (Long) c[1];
            byte[] wire = concat(header((Integer) c[0], len, (Integer) c[2]), new byte[(int) len]);
            assertEquals(new FrameReader.Failure(1002, "bad length"), readOne(wire, 1 << 20, k -> 64), Arrays.toString(c));
        }
        // The shortest encodings at their boundaries are fine.
        for (long len : new long[] {125, 126, 0xffff, 0x10000}) {
            int bits = len < 126 ? 7 : len <= 0xffff ? 16 : 64;
            byte[] wire = concat(header(0x82, len, bits), new byte[(int) len]);
            assertEquals(len, assertInstanceOf(FrameReader.Message.class, readOne(wire, 1 << 20, k -> 999)).length());
        }
    }

    /**
     * Bytes that followed the request head, more than the read buffer holds and ending in a
     * partial header, are read first; the reader never asks for a read with no room.
     */
    @Test
    void leftoverLargerThanTheBufferAndASplitHeader() {
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        // Cut 3 bytes into the header of the first frame that ends past the split.
        int split = FrameReader.CHUNK + 5000;
        int cut = -1;
        for (int i = 0; i < 300; i++) {
            byte[] f = TestClient.encodeFrame(0x82, pattern(100 + i), M);
            if (cut < 0 && wire.size() + f.length > split) {
                cut = wire.size() + 3;
            }
            wire.writeBytes(f);
        }
        byte[] all = wire.toByteArray();
        assertTrue(cut > FrameReader.CHUNK);
        byte[] leftover = Arrays.copyOf(all, cut);
        FrameReader r = new FrameReader(new Pieces(Arrays.copyOfRange(all, cut, all.length), k -> 1), leftover, 1 << 20);
        for (int k = 0; k < 300; k++) {
            assertArrayEquals(pattern(100 + k), assertInstanceOf(FrameReader.Message.class, r.next()).bytes(), "frame " + k);
        }
        assertNull(r.next());
    }

    /**
     * What reading a text message of {@code maxMessage - 1} bytes allocates, measured, with the
     * UTF-8 check: about twice the message (the doubling), nothing for the check, and no copy
     * to trim the message (it is handed over in the array it was assembled in). The most held
     * at once is the old and the new array during the last doubling, 1.5 times the limit.
     */
    @Test
    void allocationIsAboutTwiceTheMessage() {
        java.lang.management.ThreadMXBean bean = java.lang.management.ManagementFactory.getThreadMXBean();
        org.junit.jupiter.api.Assumptions.assumeTrue(bean instanceof com.sun.management.ThreadMXBean m
                && m.isThreadAllocatedMemorySupported() && m.isThreadAllocatedMemoryEnabled(), "no allocation counter");
        com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) bean;
        int max = 1 << 20;
        byte[] text = new byte[max - 1];
        Arrays.fill(text, (byte) 'a');
        byte[] wire = TestClient.encodeFrame(0x81, text, M);
        // The least of a few runs, the first ones loading classes, which allocates too.
        long readMin = Long.MAX_VALUE;
        long checkMin = Long.MAX_VALUE;
        int maxAsked = 0;
        for (int run = 0; run < 5; run++) {
            Pieces src = new Pieces(wire, k -> FrameReader.CHUNK);
            long before = mx.getCurrentThreadAllocatedBytes();
            FrameReader r = new FrameReader(src, new byte[0], max);
            FrameReader.Message m = assertInstanceOf(FrameReader.Message.class, r.next());
            long read = mx.getCurrentThreadAllocatedBytes();
            boolean utf8 = Http.isUtf8(m.data(), 0, m.length());
            long checked = mx.getCurrentThreadAllocatedBytes();
            assertTrue(utf8);
            assertEquals(text.length, m.length());
            readMin = Math.min(readMin, read - before);
            checkMin = Math.min(checkMin, checked - read);
            maxAsked = Math.max(maxAsked, src.maxAsked);
        }
        System.out.println("reading a " + text.length + "-byte text message allocated " + readMin
                + " bytes; checking it " + checkMin);
        // The doubling (2 MiB less 256 bytes), the 16 KiB read buffer, and small change.
        assertTrue(readMin <= 2L * max + 64 * 1024, readMin + " bytes allocated to read " + text.length);
        assertTrue(checkMin < 1024, checkMin + " bytes allocated to check UTF-8");
        // Every read asked for at most CHUNK bytes.
        assertTrue(maxAsked <= FrameReader.CHUNK, maxAsked + " bytes asked for");
    }
}
