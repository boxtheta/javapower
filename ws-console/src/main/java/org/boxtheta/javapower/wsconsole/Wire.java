package org.boxtheta.javapower.wsconsole;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;

/**
 * The socket of one connection, with the timeouts the server needs. The channel is
 * non-blocking and registered with two selectors, one for reading and one for writing, so that
 * the connection thread can read while the writer thread writes, each waiting with a timeout of
 * its own. A selector is only ever used by one thread at a time: the read selector by the
 * connection thread, the write selector by the connection thread before the writer thread
 * exists and by the writer thread afterwards.
 *
 * <p>{@link #shutDown} ends the connection from any thread: every read then returns
 * {@link #EOF} and every write fails, including those waiting at the time. Interrupting a
 * thread that reads or writes does not end the connection (the channel is non-blocking, so no
 * interrupt closes it): the wait goes on, and the interrupt flag is set again when the call
 * returns.
 */
final class Wire {
    /** {@link #read}: the end of the stream, a failed read, or {@link #shutDown}. */
    static final int EOF = -1;
    /** {@link #read}: the deadline passed with nothing read. */
    static final int TIMEOUT = -2;
    /** {@link #read}'s deadline for "wait as long as it takes". */
    static final long NO_DEADLINE = Long.MAX_VALUE;

    /**
     * How many times any connection has waited on a selector, for tests that check a connection
     * does not spin.
     */
    static final java.util.concurrent.atomic.LongAdder WAITS = new java.util.concurrent.atomic.LongAdder();

    /** The most bytes one channel read or write moves (NIO copies through a direct buffer of that size). */
    private static final int MAX_IO = 64 * 1024;

    private final SocketChannel ch;
    private final Selector readSel;
    private final Selector writeSel;
    private volatile boolean shut;

    private Wire(SocketChannel ch, Selector readSel, Selector writeSel) {
        this.ch = ch;
        this.readSel = readSel;
        this.writeSel = writeSel;
    }

    /** Make {@code ch} non-blocking and register it. On failure nothing is left open but {@code ch}. */
    static Wire open(SocketChannel ch) throws IOException {
        ch.configureBlocking(false);
        Selector r = Selector.open();
        Selector w;
        try {
            w = Selector.open();
        } catch (IOException e) {
            r.close();
            throw e;
        }
        try {
            ch.register(r, SelectionKey.OP_READ);
            ch.register(w, SelectionKey.OP_WRITE);
        } catch (IOException | RuntimeException e) {
            r.close();
            w.close();
            throw e;
        }
        return new Wire(ch, r, w);
    }

    SocketChannel channel() {
        return ch;
    }

    /**
     * Read into {@code dst} (which must have room) before {@code deadline} (a
     * {@link System#nanoTime} value, or {@link #NO_DEADLINE}): the number of bytes read, or
     * {@link #EOF} or {@link #TIMEOUT}.
     */
    int read(ByteBuffer dst, long deadline) {
        if (!dst.hasRemaining()) {
            // A read with no room returns 0 at once and would make this loop spin.
            throw new IllegalArgumentException("no room to read into");
        }
        int lim = dst.limit();
        if (dst.remaining() > MAX_IO) {
            dst.limit(dst.position() + MAX_IO);
        }
        boolean interrupted = false;
        try {
            while (true) {
                if (shut) {
                    return EOF;
                }
                int n;
                try {
                    n = ch.read(dst);
                } catch (IOException | RuntimeException e) {
                    return EOF;
                }
                if (n != 0) {
                    return n < 0 ? EOF : n;
                }
                long wait = 0;
                if (deadline != NO_DEADLINE) {
                    long left = deadline - System.nanoTime();
                    if (left <= 0) {
                        return TIMEOUT;
                    }
                    wait = millis(left);
                }
                interrupted |= Thread.interrupted();
                if (!await(readSel, wait)) {
                    return EOF;
                }
            }
        } finally {
            dst.limit(lim);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Read what has already arrived without waiting: whether the client has sent anything (or
     * the state cannot be told), consuming at most one byte.
     */
    boolean hasUnread() {
        if (shut) {
            return false;
        }
        try {
            return ch.read(ByteBuffer.allocate(1)) > 0;
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    /**
     * Write all of {@code b[off..off+len)}; false if the write fails or makes no progress at all
     * for {@code stallNanos}.
     */
    boolean write(byte[] b, int off, int len, long stallNanos) {
        ByteBuffer src = ByteBuffer.wrap(b, off, len);
        long deadline = System.nanoTime() + stallNanos;
        boolean interrupted = false;
        try {
            while (src.hasRemaining()) {
                if (shut) {
                    return false;
                }
                int end = src.limit();
                int n;
                try {
                    src.limit(src.position() + Math.min(src.remaining(), MAX_IO));
                    n = ch.write(src);
                } catch (IOException | RuntimeException e) {
                    return false;
                } finally {
                    src.limit(end);
                }
                long now = System.nanoTime();
                if (n > 0) {
                    deadline = now + stallNanos;
                    continue;
                }
                long left = deadline - now;
                interrupted |= Thread.interrupted();
                if (left <= 0 || !await(writeSel, millis(left))) {
                    return false;
                }
            }
            return true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    boolean write(byte[] b, long stallNanos) {
        return write(b, 0, b.length, stallNanos);
    }

    /**
     * Wait on {@code sel} for up to {@code ms} milliseconds (0: no limit); false if it failed.
     * The caller clears the thread's interrupt flag first and sets it again when it is done: a
     * selector returns at once while the flag is set, so waiting with it set would spin.
     */
    private boolean await(Selector sel, long ms) {
        WAITS.increment();
        try {
            sel.select(ms);
            sel.selectedKeys().clear();
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Nanoseconds rounded up to whole milliseconds, at least 1. */
    private static long millis(long nanos) {
        return Math.max(1, (nanos + 999_999) / 1_000_000);
    }

    /** Send FIN: no more data from the server; reading goes on. */
    void shutdownOutput() {
        try {
            ch.shutdownOutput();
        } catch (IOException | RuntimeException e) {
            // already shut down or closed
        }
    }

    /** End the connection now, from any thread; see the class comment. Idempotent. */
    void shutDown() {
        shut = true;
        try {
            ch.shutdownInput();
        } catch (IOException | RuntimeException e) {
            // already shut down or closed
        }
        shutdownOutput();
        readSel.wakeup();
        writeSel.wakeup();
    }

    /** Release the selectors and the socket (the connection thread, at the very end). */
    void close() {
        shut = true;
        for (AutoCloseable c : new AutoCloseable[] {readSel, writeSel, ch}) {
            try {
                c.close();
            } catch (Exception e) {
                // nothing more to release
            }
        }
    }
}
