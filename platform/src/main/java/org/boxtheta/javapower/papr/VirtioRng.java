package org.boxtheta.javapower.papr;

import java.security.SecureRandom;
import java.util.Objects;
import java.util.Random;

/**
 * A virtio entropy device (virtio-rng, device type 4), QEMU's {@code virtio-rng-pci}: the guest
 * posts buffers on its one queue and the device fills them with random bytes. Linux uses it as
 * a {@code hw_random} source ({@code /dev/hwrng}, driver {@code virtio_rng}), FreeBSD as an
 * entropy source ({@code vtrnd}, module {@code virtio_random}).
 *
 * <pre>{@code
 * cfg.addPciDevice(new VirtioPciDevice(new VirtioRng()));
 * }</pre>
 *
 * <p>Requests are filled at once, on the CPU thread that kicks the queue or writes the status,
 * without the rate limiting QEMU's backend can apply. As QEMU's device does, it serves only
 * once the driver has set DRIVER_OK, and works in rounds: it adds up the device-writable bytes
 * of the requests available, does nothing if there are none (a request without writable
 * buffers stays in the ring until a later one has some, and is then completed with 0 bytes),
 * takes at most 64 KiB of random bytes, and hands them out over the requests it pops, so a
 * request gets at most what is left of the round; it tells the driver about the round's
 * completions once, at its end; then another round while requests remain. On a status write
 * it counts the bytes while the write is in place and hands them out once it stands. A request
 * filled while the driver's status keeps the device from its queues (another CPU may write the
 * status meanwhile) is completed, with the same bytes, once the status lets it.
 */
public final class VirtioRng extends VirtioDevice {
    /** The virtio device type. */
    public static final int TYPE = 4;
    /** Size of the request queue, as in QEMU. */
    public static final int QUEUE_SIZE = 8;
    /** Most random bytes one round hands out (QEMU's RNG_MAX_REQUEST_SIZE). */
    static final int MAX_REQUEST = 64 << 10;

    private final Random random;
    private final java.util.concurrent.atomic.AtomicLong served = new java.util.concurrent.atomic.AtomicLong();

    /** An entropy device fed from a {@link SecureRandom}. */
    public VirtioRng() {
        this(new SecureRandom());
    }

    /**
     * An entropy device fed from {@code random} (which must be thread-safe, as {@link Random} and
     * {@link SecureRandom} are), e.g. a seeded {@link Random} for reproducible runs.
     */
    public VirtioRng(Random random) {
        super(TYPE, QUEUE_SIZE);
        this.random = Objects.requireNonNull(random, "random");
    }

    /** Random bytes handed to the guest since the device was created. Any thread. */
    public long bytesServed() {
        return served.get();
    }

    @Override
    protected synchronized void queueNotified(Virtqueue q) {
        finishWaiting();
        int bytes = wanted(q);
        if (bytes > 0) {
            giveOut(q, bytes);
        }
    }

    /** Bytes counted while a status write was in place, to give out once it stands; guarded by this. */
    private int counted;

    /**
     * Requests filled while the driver's status kept the device from its queues, with the
     * bytes meant for them, to complete once it no longer does; guarded by this.
     */
    private final java.util.ArrayDeque<Waiting> waiting = new java.util.ArrayDeque<>();

    private record Waiting(VirtqueueRequest request, byte[] data) {
    }

    @Override
    synchronized void statusWriting() {
        counted = wanted(queue(0));
    }

    @Override
    synchronized void statusWritten() {
        int bytes = counted;
        counted = 0;
        finishWaiting();
        if (bytes > 0) {
            giveOut(queue(0), bytes);
        }
    }

    @Override
    protected synchronized void queuesUsable() {
        finishWaiting();
    }

    @Override
    protected synchronized void reset() {
        waiting.clear();
        counted = 0;
    }

    /**
     * How many random bytes the next round gives out: none before DRIVER_OK; otherwise what the
     * waiting requests can take, counted in 32 bits as QEMU's device does, at most
     * {@link #MAX_REQUEST}.
     */
    private int wanted(Virtqueue q) {
        if ((status() & STATUS_DRIVER_OK) == 0) {
            return 0;
        }
        return (int) Math.min(Integer.toUnsignedLong(q.writableAvailable()), MAX_REQUEST);
    }

    /**
     * Rounds of giving out random bytes, starting with {@code bytes}: draw them in one piece,
     * fill requests in the order they are popped (each with as many as its writable buffers
     * hold, or as are left) until none are left or no request is; announce the round to the
     * driver once; then go on while requests wait. A request the status keeps from being
     * completed just now keeps its bytes until it can be. Under this object's lock.
     */
    private void giveOut(Virtqueue q, int bytes) {
        for (int round = bytes; round > 0; round = q.hasAvailable() ? wanted(q) : 0) {
            if ((status() & STATUS_DRIVER_OK) == 0) {
                return;
            }
            byte[] data = new byte[round];
            random.nextBytes(data);
            int start = q.roundStart();
            int given = 0;
            VirtqueueRequest r;
            while (given < round && (r = q.pop()) != null) {
                int n = (int) Math.min(r.writableLength(), round - given);
                deliver(r, data, given, n, true);
                given += n;
            }
            q.endRound(start);
        }
    }

    /**
     * Write {@code n} bytes of {@code data} from {@code from} into the request and complete it
     * (in a round, or on its own); if the status keeps the device from its queues just now,
     * remember it with its bytes. A stale request is dropped. Under this object's lock.
     */
    private void deliver(VirtqueueRequest r, byte[] data, int from, int n, boolean inRound) {
        VirtqueueRequest.Outcome done;
        if (r.write(0, data, from, n) < 0) {
            done = r.isStale() ? VirtqueueRequest.Outcome.STALE : VirtqueueRequest.Outcome.NOT_NOW;
        } else {
            done = inRound ? r.completeInRound(n) : r.tryComplete(n);
        }
        if (done == VirtqueueRequest.Outcome.COMPLETED) {
            served.addAndGet(n);
        } else if (done == VirtqueueRequest.Outcome.NOT_NOW) {
            waiting.add(new Waiting(r, java.util.Arrays.copyOfRange(data, from, from + n)));
        }
    }

    /** Complete what waits, as far as the status lets the device. Under this object's lock. */
    private void finishWaiting() {
        for (int k = waiting.size(); k > 0; k--) {
            Waiting w = waiting.poll();
            deliver(w.request(), w.data(), 0, w.data().length, false);
        }
    }
}
