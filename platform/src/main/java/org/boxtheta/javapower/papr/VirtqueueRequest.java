package org.boxtheta.javapower.papr;

import java.util.List;
import java.util.Objects;

/**
 * One request popped from a {@link Virtqueue}: a chain of guest buffers, first those the device
 * reads (the driver's data), then those it writes (its reply). The device reads and writes them
 * as two byte streams through {@link #read} and {@link #write}, then hands the request back with
 * {@link #complete}, which puts it on the used ring and interrupts the driver unless it asked
 * not to be.
 *
 * <p>A buffer may lie partly or wholly outside guest RAM (QEMU maps that part through its
 * bounce buffer): the device reads zeros there, and what it writes there is dropped, though
 * {@link #read} and {@link #write} count those bytes as copied. A buffer that runs past the top
 * of the address space continues at address 0, as in QEMU.
 *
 * <p>Thread-safe, usable from any thread. A request belongs to the device until completed; once
 * the device is reset (by the driver or the machine) it is stale, and its methods do nothing
 * and say so, so a late completion never touches memory the guest has reused. Once the device
 * is broken (see {@link Virtqueue}) the same holds, and completing the request drops it.
 *
 * <p><b>Requests that must wait.</b> While the driver's status keeps the device from its queues
 * (FEATURES_OK cleared, FAILED set), a request is not stale but cannot be read, written or
 * completed: those calls fail as for a stale one. {@link #tryComplete} tells the two apart in
 * one call. A device that wants to keep such a request records it as waiting and completes it
 * when {@link VirtioDevice#queuesUsable} is called. So that the call cannot come between a
 * refusal and the recording, the device does both under a lock of its own that its
 * {@code queuesUsable} also takes (device hooks run without the transport's lock, so this is
 * allowed). A device that drops a request without completing it leaves the driver waiting for
 * it until the device is reset.
 */
public final class VirtqueueRequest {
    private final Virtqueue queue;
    private final int head;
    private final int generation;
    /** {address, length, writable, bytes in guest RAM from the start} per buffer, in chain order. */
    private final List<long[]> segs;
    private final long readable;
    private final long writable;

    VirtqueueRequest(Virtqueue queue, int head, int generation, List<long[]> segs) {
        this.queue = queue;
        this.head = head;
        this.generation = generation;
        this.segs = segs;
        long r = 0;
        long w = 0;
        for (long[] s : segs) {
            if (s[2] != 0) {
                w += s[1];
            } else {
                r += s[1];
            }
        }
        this.readable = r;
        this.writable = w;
    }

    /** The queue the request came from. */
    public Virtqueue queue() {
        return queue;
    }

    /** The index of the chain's first descriptor, as the driver identifies the request. */
    public int head() {
        return head;
    }

    /** Total bytes in the device-readable buffers. */
    public long readableLength() {
        return readable;
    }

    /** Total bytes in the device-writable buffers. */
    public long writableLength() {
        return writable;
    }

    /** What {@link #tryComplete} did. */
    public enum Outcome {
        /** The request was completed. */
        COMPLETED,
        /**
         * The driver's status keeps the device from its queues just now: the request is still the
         * device's, to complete later (see {@link VirtioDevice#queuesUsable}).
         */
        NOT_NOW,
        /**
         * The request can never be completed: the device was reset, or broke, or the request was
         * completed already. Nothing more is to be done with it.
         */
        STALE
    }

    /**
     * Whether the request can be read, written and completed now. A reset makes a request stale
     * for good; while the driver's status keeps the device from its queues, a request is not
     * current but may be again (see {@link #isStale} and the class comment). A broken device's
     * request can only be dropped, and is dropped here, giving back the bounce buffer it held:
     * a device may simply discard it.
     */
    public boolean isCurrent() {
        synchronized (queue.lock()) {
            return queue.current(generation, head);
        }
    }

    /**
     * Copy up to {@code len} bytes of the device-readable buffers, from byte {@code offset} of
     * their concatenation, into {@code dst}. Returns the number of bytes copied (less than
     * {@code len} at the end of the buffers), or -1 if the request is stale.
     */
    public int read(long offset, byte[] dst, int off, int len) {
        Objects.checkFromIndexSize(off, len, dst.length);
        return copy(false, offset, dst, off, len);
    }

    /**
     * Copy up to {@code len} bytes from {@code src} into the device-writable buffers at byte
     * {@code offset} of their concatenation. Returns the number of bytes copied (less than
     * {@code len} at the end of the buffers), or -1 if the request is stale.
     */
    public int write(long offset, byte[] src, int off, int len) {
        Objects.checkFromIndexSize(off, len, src.length);
        return copy(true, offset, src, off, len);
    }

    private int copy(boolean toGuest, long offset, byte[] b, int off, int len) {
        if (offset < 0) {
            throw new IllegalArgumentException("offset " + offset);
        }
        synchronized (queue.lock()) {
            if (!queue.current(generation, head)) {
                return -1;
            }
            int done = 0;
            long pos = 0;
            for (long[] s : segs) {
                if ((s[2] != 0) != toGuest) {
                    continue;
                }
                long segEnd = pos + s[1];
                if (offset + done < segEnd && done < len) {
                    long in = offset + done - pos;
                    int n = (int) Math.min(len - done, s[1] - in);
                    copyPiece(toGuest, s[0] + in, b, off + done, n);
                    done += n;
                }
                pos = segEnd;
            }
            return done;
        }
    }

    /**
     * Copy {@code n} bytes at guest address {@code a}: what is in guest RAM is copied, outside it
     * reads give 0 and writes are dropped. Addresses wrap at 2^64, as QEMU's bounce buffer reads
     * and writes them: a buffer that runs past the top of the address space continues in RAM at
     * address 0. Under the lock.
     */
    private void copyPiece(boolean toGuest, long a, byte[] b, int off, int n) {
        long ram = queue.memory().size();
        int done = 0;
        while (done < n) {
            long at = a + done;
            int k;
            if (Long.compareUnsigned(at, ram) < 0) {
                k = (int) Math.min(n - done, ram - at);
                if (toGuest) {
                    queue.memory().write(at, b, off + done, k);
                } else {
                    queue.memory().read(at, b, off + done, k);
                }
            } else {
                // Up to the top of the address space, where the address wraps to 0.
                long toTop = -at;
                k = toTop != 0 && Long.compareUnsigned(toTop, n - done) < 0 ? (int) toTop : n - done;
                if (!toGuest) {
                    java.util.Arrays.fill(b, off + done, off + done + k, (byte) 0);
                }
            }
            done += k;
        }
    }

    /**
     * Whether the request can never be used again: the device was reset or broke, or the request
     * was completed. False for a request that is current, or that waits for the driver's status
     * to let the device use its queues again.
     */
    public boolean isStale() {
        synchronized (queue.lock()) {
            return queue.stale(generation, head);
        }
    }

    /**
     * {@link #complete}, saying in one step what happened: {@link Outcome#COMPLETED},
     * {@link Outcome#NOT_NOW} (complete it again later, see the class comment) or
     * {@link Outcome#STALE}.
     *
     * @throws IllegalArgumentException if {@code written} is negative or more than the writable
     *     buffers hold
     */
    public Outcome tryComplete(int written) {
        if (written < 0 || written > writable) {
            throw new IllegalArgumentException("written " + written + " of " + writable + " writable bytes");
        }
        synchronized (queue.lock()) {
            if (queue.complete(generation, head, written, true)) {
                return Outcome.COMPLETED;
            }
            return queue.stale(generation, head) ? Outcome.STALE : Outcome.NOT_NOW;
        }
    }

    /**
     * Hand the request back to the driver, saying it wrote {@code written} bytes into the
     * device-writable buffers, and interrupt the driver unless it suppressed interrupts. Returns
     * false, doing nothing, if the request is stale or was already completed, if the status
     * keeps the device from its queues just now (the request stays the device's; see
     * {@link #tryComplete} to tell this case apart), or if the device has broken since the
     * request was popped (the request is then dropped).
     *
     * @throws IllegalArgumentException if {@code written} is negative or more than the writable
     *     buffers hold
     */
    public boolean complete(int written) {
        if (written < 0 || written > writable) {
            throw new IllegalArgumentException("written " + written + " of " + writable + " writable bytes");
        }
        synchronized (queue.lock()) {
            return queue.complete(generation, head, written, true);
        }
    }

    /**
     * {@link #complete} without interrupting the driver: the entropy device completes a round of
     * requests and then announces them together ({@link Virtqueue#endRound}).
     */
    Outcome completeInRound(int written) {
        if (written < 0 || written > writable) {
            throw new IllegalArgumentException("written " + written + " of " + writable + " writable bytes");
        }
        synchronized (queue.lock()) {
            if (queue.complete(generation, head, written, false)) {
                return Outcome.COMPLETED;
            }
            return queue.stale(generation, head) ? Outcome.STALE : Outcome.NOT_NOW;
        }
    }

    @Override
    public String toString() {
        return String.format("request %d on %s (%d readable, %d writable bytes)", head, queue, readable, writable);
    }
}
