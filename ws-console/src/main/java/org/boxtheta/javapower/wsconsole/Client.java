package org.boxtheta.javapower.wsconsole;

import java.io.ByteArrayOutputStream;

/**
 * One connected client, shared by its console (which queues output), its connection thread
 * (which reads its frames) and its writer thread. Everything here is guarded by the client's
 * monitor, which is also what the writer waits on.
 */
final class Client {
    /**
     * The most pong frames (encoded) a client may have waiting; a client that pings faster than it
     * reads gets no answer to the excess pings (RFC 6455 section 5.5.3 lets an endpoint answer
     * only the most recent one).
     */
    private static final int MAX_PENDING_CONTROL = 4096;

    final long id;
    /** The socket, to shut it down from other threads (null in unit tests without one). */
    private final Wire wire;

    /** Guest output not yet taken by the writer. */
    private final ByteQueue out = new ByteQueue();
    /** Bytes of output dropped from the front of {@link #out} since the writer last took it. */
    private long skipped;
    /**
     * Bytes of {@link #out} that are the scrollback replay, which do not count against the limit
     * (until the writer takes them).
     */
    private long replayAllowance;
    /** Encoded control frames (pongs) not yet taken by the writer. */
    private ByteArrayOutputStream control = new ByteArrayOutputStream();
    /** The payload of a close frame for the writer to send after the output, or null. */
    private byte[] close;
    /** A close was requested: no more output is queued and input is no longer delivered. */
    private boolean closing;
    /** The writer has sent the close frame. */
    private boolean closeSent;
    /** The writer has failed or ended; nothing more will be written. */
    private boolean writerDone;
    /** The reader has ended; the writer stops. */
    private boolean readerDone;

    /**
     * What the writer takes from the queue for one round.
     *
     * @param skipped output dropped before {@code out}, sent as a {@code {"skipped":N}} notice first
     * @param close the payload of a close frame to send last, or null
     */
    record Batch(byte[] control, long skipped, byte[] out, byte[] close) {}

    Client(long id, Wire wire) {
        this.id = id;
        this.wire = wire;
    }

    /** Queue the scrollback replay (on registration, while the queue is still empty). */
    synchronized void queueReplay(ByteQueue scrollback) {
        out.append(scrollback);
        replayAllowance = scrollback.size();
    }

    /**
     * Queue guest output (from {@link WsConsole#write}). When more than {@code limit} bytes (plus
     * a replay not yet taken) would be queued, the oldest are dropped and counted as skipped: a
     * client that falls behind resynchronises instead of being disconnected.
     */
    synchronized void pushOutput(byte[] b, int off, int len, int limit) {
        if (closing) {
            return;
        }
        boolean wasEmpty = out.isEmpty();
        // At most what one array holds, however large the limit and the replay are.
        long cap = Math.min((long) limit + replayAllowance, Integer.MAX_VALUE - 8);
        long excess = (long) out.size() + len - cap;
        if (excess > 0) {
            // As if appended and then cut from the front: first the queue, then the new bytes.
            int fromQueue = (int) Math.min(excess, out.size());
            out.dropFront(fromQueue);
            int fromNew = (int) (excess - fromQueue);
            out.append(b, off + fromNew, len - fromNew);
            skipped += excess;
            // The dropped bytes come out of the replay first.
            replayAllowance = Math.max(0, replayAllowance - excess);
        } else {
            out.append(b, off, len);
        }
        if (wasEmpty) {
            notifyAll();
        }
    }

    /** Queue a pong answering a ping with {@code payload}. */
    synchronized void queuePong(byte[] payload) {
        if (closing || control.size() > MAX_PENDING_CONTROL) {
            return;
        }
        Frame.encode(control, true, Frame.OP_PONG, payload);
        notifyAll();
    }

    /** Whether a close was requested (input is then no longer delivered). */
    synchronized boolean isClosing() {
        return closing;
    }

    /**
     * Start the closing handshake with a close frame carrying {@code payload} (empty: no status
     * code), sent after the output already queued and after any write in progress. Does nothing
     * if a close was already requested. A writer stuck in a write fails after the stall timeout,
     * which ends the connection without the close frame.
     */
    synchronized void requestClose(byte[] payload) {
        if (closing) {
            return;
        }
        closing = true;
        close = payload;
        notifyAll();
    }

    /** For the writer: wait for something to send. Null when the writer should stop. */
    synchronized Batch nextBatch() {
        boolean interrupted = false;
        try {
            while (true) {
                if (readerDone || writerDone) {
                    return null;
                }
                if (!out.isEmpty() || control.size() > 0 || close != null || skipped > 0) {
                    replayAllowance = 0;
                    Batch b = new Batch(control.toByteArray(), skipped, out.take(), close);
                    control = new ByteArrayOutputStream();
                    skipped = 0;
                    close = null;
                    return b;
                }
                try {
                    wait();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * For the writer: a batch is written ({@code ok}) or the write failed. After a failure or a
     * close frame the writer is done. Returns whether it should go on.
     */
    synchronized boolean batchDone(boolean ok, boolean sentClose) {
        if (!ok) {
            writerDone = true;
            closing = true;
            shutDown();
        } else if (sentClose) {
            closeSent = true;
            writerDone = true;
        }
        notifyAll();
        return !writerDone;
    }

    /**
     * For the writer after its close frame: wait up to {@code timeoutNanos} for the reader to end
     * (the client answers with its own close frame and closes), then shut the connection down so
     * that a client that never answers does not keep the reader waiting.
     */
    synchronized void awaitReader(long timeoutNanos) {
        awaitFlag(true, timeoutNanos);
    }

    /**
     * For the reader after it requested a close: wait until the writer has sent the close frame
     * or given up, at most {@code timeoutNanos} (after which the connection is shut down).
     */
    synchronized void awaitWriter(long timeoutNanos) {
        awaitFlag(false, timeoutNanos);
    }

    /** Wait for {@link #readerDone} ({@code reader}) or {@link #writerDone}. Holds the monitor. */
    private void awaitFlag(boolean reader, long timeoutNanos) {
        long end = System.nanoTime() + timeoutNanos;
        boolean interrupted = false;
        try {
            while (!(reader ? readerDone : writerDone)) {
                long left = end - System.nanoTime();
                if (left <= 0) {
                    shutDown();
                    return;
                }
                try {
                    wait(Math.max(1, left / 1_000_000));
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void shutDown() {
        if (wire != null) {
            wire.shutDown();
        }
    }

    /** For the reader: it has ended; the writer stops. */
    synchronized void readerFinished() {
        readerDone = true;
        notifyAll();
    }

    /** Whether the close frame has been sent (for tests). */
    synchronized boolean closeSent() {
        return closeSent;
    }

    /** The output queued now (for tests). */
    synchronized byte[] queued() {
        return out.toArray();
    }

    /** The skipped count not yet taken (for tests). */
    synchronized long skipped() {
        return skipped;
    }
}
