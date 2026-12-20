package org.boxtheta.javapower.wsconsole;

/**
 * A queue of bytes in a growable ring buffer: appended at the back, dropped from the front, taken
 * whole. Not thread-safe; its owner locks.
 */
final class ByteQueue {
    /** A buffer larger than this is let go when the queue is taken, so an idle queue stays small. */
    private static final int KEEP = 64 * 1024;

    private byte[] buf = new byte[0];
    private int head;
    private int size;

    int size() {
        return size;
    }

    boolean isEmpty() {
        return size == 0;
    }

    void append(byte[] b, int off, int len) {
        ensure(size + len);
        int tail = (head + size) % Math.max(1, buf.length);
        int first = Math.min(len, buf.length - tail);
        System.arraycopy(b, off, buf, tail, first);
        System.arraycopy(b, off + first, buf, 0, len - first);
        size += len;
    }

    /** Append all of {@code q}. */
    void append(ByteQueue q) {
        int first = Math.min(q.size, q.buf.length - q.head);
        append(q.buf, q.head, first);
        append(q.buf, 0, q.size - first);
    }

    /** Drop the {@code n} oldest bytes ({@code n <= size()}). */
    void dropFront(int n) {
        if (n >= size) {
            head = 0;
            size = 0;
            return;
        }
        head = (head + n) % buf.length;
        size -= n;
    }

    /** A copy of the bytes, oldest first. */
    byte[] toArray() {
        byte[] out = new byte[size];
        int first = Math.min(size, buf.length - head);
        System.arraycopy(buf, head, out, 0, first);
        System.arraycopy(buf, 0, out, first, size - first);
        return out;
    }

    /** The bytes, oldest first, leaving the queue empty. */
    byte[] take() {
        byte[] out = toArray();
        head = 0;
        size = 0;
        if (buf.length > KEEP) {
            buf = new byte[0];
        }
        return out;
    }

    private void ensure(int need) {
        if (need < 0 || need > Integer.MAX_VALUE - 8) {
            throw new OutOfMemoryError("byte queue larger than 2 GiB");
        }
        if (need <= buf.length) {
            return;
        }
        int cap = Math.max(256, buf.length);
        while (cap < need) {
            cap = cap > (Integer.MAX_VALUE - 8) / 2 ? Integer.MAX_VALUE - 8 : cap * 2;
        }
        byte[] grown = toArray();
        buf = java.util.Arrays.copyOf(grown, cap);
        head = 0;
    }
}
