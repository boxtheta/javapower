package org.boxtheta.javapower.papr;

import java.lang.invoke.VarHandle;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.boxtheta.javapower.core.PhysicalMemory;

/**
 * One split virtqueue of a {@link VirtioDevice} (virtio 1.1, 2.6): the device
 * {@linkplain #pop pops} the requests the driver made available and
 * {@linkplain VirtqueueRequest#complete completes} them. The rings lie in guest RAM at the
 * real addresses the driver gave; like QEMU's virtio devices by default, the transport does not
 * offer VIRTIO_F_ACCESS_PLATFORM, so the addresses in the rings and descriptors are guest real
 * addresses, not translated by the host bridge's IOMMU.
 *
 * <p>Addresses that are not guest RAM behave as they do under QEMU, whose virtio DMA goes to the
 * machine's address space:
 * <ul>
 * <li>A ring that starts in RAM and runs past its end, or runs past the top of the address space,
 *     breaks the device when the driver programs it (see {@link VirtioPciDevice}). A ring wholly
 *     outside RAM is accepted: reading it gives 0, writing it does nothing. A ring address of 0
 *     means no ring: without a descriptor table or an available ring the queue is empty;
 *     without a used ring completions are not recorded, and do not free their place in the
 *     queue.</li>
 * <li>A buffer is taken in pieces from its start. A piece that starts in RAM runs directly up to
 *     the end of the buffer or of RAM; a piece that starts elsewhere borrows as much of the
 *     machine's bounce buffer (4096 bytes shared by all its virtio devices) as the rest of the
 *     buffer needs, and holds it until the request is completed. If no bounce buffer is left
 *     for a piece, the request is malformed. Through the bounce buffer the device reads zeros
 *     and its writes vanish, except where the piece runs past 2^64 and wraps around into RAM at
 *     address 0, which it reads and writes. A request maps into at most 1024 pieces.</li>
 * </ul>
 * A malformed request breaks the device: it has no usable queue until it is reset.
 *
 * <p>Thread-safe: every method may be called from any thread. All state is guarded by the
 * transport's lock, which each call holds only briefly (it reads or writes guest memory under
 * it, never calls the device).
 */
public final class Virtqueue {
    static final int DESC_F_NEXT = 1;
    static final int DESC_F_WRITE = 2;
    static final int DESC_F_INDIRECT = 4;
    static final int AVAIL_F_NO_INTERRUPT = 1;
    static final int USED_F_NO_NOTIFY = 1;
    /** Most pieces one request's buffers are mapped in (as QEMU allows). */
    static final int MAX_SEGMENTS = 1024;
    /**
     * Bytes of buffers outside guest RAM that the machine's requests in flight may hold at once
     * (the size of QEMU's bounce buffer for the machine's address space, which every virtio
     * device of the machine shares).
     */
    static final long BOUNCE_LIMIT = 4096;

    private final VirtioPciDevice transport;
    private final Object lock;
    private PhysicalMemory mem;
    /** Bytes of the machine's bounce buffer in use; shared by the machine's virtio queues. */
    private AtomicLong bounce;
    private final int index;
    private final int maxSize;

    // Driver-programmed setup (common configuration), guarded by lock.
    int size;
    long desc;
    long driver;
    long device;
    boolean enabled;

    // Ring state.
    private int lastAvail;
    private int usedIdx;
    private boolean notifications = true;
    /** Incremented at every reset: requests popped before it are stale. */
    int generation;
    /**
     * Requests popped and not completed, by head in the order first popped; for each head, the
     * bounce buffer bytes of each request popped from it (a driver may offer a head again before
     * it was used).
     */
    private final Map<Integer, ArrayDeque<Long>> inFlight = new LinkedHashMap<>();
    /**
     * Places the requests popped take in the queue: one per request popped, given back when it
     * is completed into a used ring. A pop with every place taken breaks the device.
     */
    private int places;
    /** Heads to hand out again before new ones (requests in flight when the state was saved). */
    private final ArrayDeque<Integer> redeliver = new ArrayDeque<>();
    /**
     * Bounce buffer bytes taken for the heads to hand out again, so that after a load no other
     * device takes what the saved machine's requests held (see {@link #reserveRedelivered}).
     */
    private long reserved;

    Virtqueue(VirtioPciDevice transport, Object lock, int index, int maxSize) {
        this.transport = transport;
        this.lock = lock;
        this.index = index;
        this.maxSize = maxSize;
        this.size = maxSize;
    }

    /** Whether the rings are big-endian (legacy byte order of a big-endian guest). Under the lock. */
    private boolean big() {
        return transport.ringsBigEndian();
    }

    // Ring accesses. A ring wholly outside guest RAM reads 0 and takes no writes; a ring partly
    // outside RAM broke the device when it was programmed, so no access to it is made. Under the
    // lock.

    private int r16(long a) {
        if (!mem.contains(a, 2)) {
            return 0;
        }
        return big() ? mem.read16be(a) : mem.read16le(a);
    }

    private int r32(long a) {
        if (!mem.contains(a, 4)) {
            return 0;
        }
        return big() ? mem.read32be(a) : mem.read32le(a);
    }

    private long r64(long a) {
        if (!mem.contains(a, 8)) {
            return 0;
        }
        return big() ? mem.read64be(a) : mem.read64le(a);
    }

    private void w16(long a, int v) {
        if (!mem.contains(a, 2)) {
            return;
        }
        if (big()) {
            mem.write16be(a, v);
        } else {
            mem.write16le(a, v);
        }
    }

    private void w32(long a, int v) {
        if (!mem.contains(a, 4)) {
            return;
        }
        if (big()) {
            mem.write32be(a, v);
        } else {
            mem.write32le(a, v);
        }
    }

    /** The queue's number within its device. */
    public int index() {
        return index;
    }

    /** The largest size the device allows. */
    public int maxSize() {
        return maxSize;
    }

    /** The number of descriptors the driver chose (valid while {@link #isReady}). */
    public int size() {
        synchronized (lock) {
            return size;
        }
    }

    /**
     * Whether the driver has enabled the queue and the device can use it: it has a descriptor
     * table and an available ring, and the device is not broken.
     */
    public boolean isReady() {
        synchronized (lock) {
            return ready();
        }
    }

    /**
     * Ask the driver to kick ({@link VirtioDevice#queueNotified}) when it makes requests
     * available ({@code true}, the default), or not to bother while the device polls the queue
     * anyway. A hint: the driver may kick regardless, and must be listened to again before the
     * device stops polling. With {@code true}, check for requests with {@link #pop} afterwards,
     * as some may have arrived while kicks were off. The hint is written into the rings of a
     * broken device too, if they could be mapped (QEMU does).
     */
    public void setNotifications(boolean enabled) {
        synchronized (lock) {
            notifications = enabled;
            boolean writable = this.enabled && desc != 0 && transport.statusAllowsQueues()
                    && (!transport.isBroken() || ringsMappable(transport.guestEventIdx()));
            if (writable) {
                writeNotifyHint();
            }
        }
    }

    private boolean ready() {
        return enabled && desc != 0 && driver != 0 && transport.usable();
    }

    /** Whether a kick reaches the device: a descriptor table is enough. Under the lock. */
    boolean kickable() {
        return enabled && desc != 0 && transport.usable();
    }

    private boolean eventIdx() {
        return (transport.negotiatedFeatures() & (1L << VirtioDevice.F_EVENT_IDX)) != 0;
    }

    private void writeNotifyHint() {
        if (eventIdx()) {
            if (notifications) {
                w16(device + 4 + 8L * size, lastAvail);
            }
        } else {
            int f = r16(device);
            w16(device, notifications ? f & ~USED_F_NO_NOTIFY : f | USED_F_NO_NOTIFY);
        }
    }

    /**
     * The next request the driver made available, or null if there is none (or the queue is not
     * ready). A malformed request (see {@link #buffers}), or a pop while every
     * place of the queue is taken by requests in flight, breaks the device instead, which tells
     * a virtio 1 driver that it needs a reset, and null is returned. How far the available index
     * runs ahead is not checked here (see {@link #writableAvailable}).
     */
    public VirtqueueRequest pop() {
        synchronized (lock) {
            if (!ready()) {
                return null;
            }
            int head;
            boolean redelivered = !redeliver.isEmpty();
            if (redelivered) {
                if (places >= size) {
                    broken("every place of the queue is in flight");
                    return null;
                }
                head = redeliver.poll();
            } else {
                int avail = availIdx();
                if (avail == lastAvail && eventIdx() && notifications) {
                    // Ask for a kick at the next request, then look again: one may have arrived.
                    w16(device + 4 + 8L * size, lastAvail);
                    VarHandle.fullFence();
                    avail = availIdx();
                }
                if (avail == lastAvail) {
                    return null;
                }
                if (places >= size) {
                    broken("every place of the queue is in flight");
                    return null;
                }
                head = r16(driver + 4 + 2L * (lastAvail % size));
                lastAvail = (lastAvail + 1) & 0xffff;
                if (eventIdx() && notifications) {
                    w16(device + 4 + 8L * size, lastAvail);
                }
            }
            return take(head, redelivered);
        }
    }

    /** Whether requests saved in flight wait to be popped again. Under the lock. */
    boolean hasRedelivery() {
        return !redeliver.isEmpty();
    }

    /** Whether the driver has made requests available that {@link #pop} has not returned. */
    public boolean hasAvailable() {
        synchronized (lock) {
            return ready() && (!redeliver.isEmpty() || availIdx() != lastAvail);
        }
    }

    private int availIdx() {
        int v = r16(driver + 2);
        VarHandle.acquireFence();
        return v;
    }

    private void broken(String why) {
        transport.brokenQueue(this, why);
    }

    // ---- chains ---------------------------------------------------------------------------------

    /**
     * Follows one chain a descriptor at a time, remembering only where it is, so that neither the
     * time nor the memory a walk takes depends on what the chain claims beyond the descriptors
     * actually visited. Call {@link #start}, then {@link #step} while it returns true (each call
     * makes {@link #addr}, {@link #len} and {@link #flags} the next descriptor's); when it
     * returns false, {@link #fault} is null at the chain's end or says why the chain is
     * malformed. The rules:
     * <ul>
     * <li>The head must be an entry of the queue's table.</li>
     * <li>If the head is marked INDIRECT, the chain is the one starting at entry 0 of the table it
     *     points to (whatever the head's NEXT and WRITE flags say, and whether or not the driver
     *     negotiated indirect descriptors, which is only logged). That table's length must be a
     *     non-zero multiple of 16 and the table must be mappable as a ring is. An INDIRECT flag
     *     anywhere else is ignored: the descriptor is a plain buffer.</li>
     * <li>Each NEXT index must be an entry of the table the chain is in; a bad one is reported
     *     when the walk tries to go on, after the descriptor that holds it was handed out.</li>
     * <li>A chain in the queue's own table may use at most {@code allowance} of its entries, an
     *     indirect chain at most as many as its table has; one more means the chain loops. An
     *     indirect head needs {@code allowance} to be at least one.</li>
     * </ul>
     * One per queue, used under the lock.
     */
    private final class Cursor {
        String fault;
        long addr;
        long len;
        int flags;
        /** Entries of the queue's own table the chain used so far (an indirect chain uses one). */
        int ownEntries;
        private long table;
        private int entries;
        private int budget;
        private int seen;
        private long at;
        private boolean viaTable;
        private boolean ended;
        private String pending;
        /** The rings' byte order, taken once per chain. */
        private boolean bigEndian;

        void start(int head, int allowance) {
            bigEndian = big();
            fault = null;
            pending = null;
            seen = 0;
            ownEntries = 0;
            ended = false;
            viaTable = false;
            if (head >= size) {
                stop("descriptor head " + head + " outside a queue of " + size);
                return;
            }
            table = desc;
            entries = size;
            budget = allowance;
            at = table + 16L * head;
            if ((r16(at + 12) & DESC_F_INDIRECT) == 0) {
                return;
            }
            long bytes = r32(at + 8) & 0xffffffffL;
            if (bytes == 0 || (bytes & 15) != 0) {
                stop("indirect table of " + bytes + " bytes");
                return;
            }
            if (allowance < 1) {
                stop("descriptor chain loops");
                return;
            }
            if ((transport.negotiatedFeatures() & (1L << VirtioDevice.F_INDIRECT_DESC)) == 0) {
                transport.logOnce("virtio-indirect", "the driver uses indirect descriptors without negotiating them");
            }
            long where = r64(at);
            if (!mappable(where, bytes)) {
                stop(String.format("indirect table of 0x%x bytes at 0x%x runs past the end of guest RAM", bytes,
                        where));
                return;
            }
            viaTable = true;
            table = where;
            entries = (int) (bytes >>> 4);
            budget = entries;
            at = table;
        }

        private void stop(String why) {
            fault = why;
            ended = true;
        }

        boolean step() {
            if (ended) {
                return false;
            }
            if (pending != null) {
                stop(pending);
                return false;
            }
            if (seen == budget) {
                stop("descriptor chain loops");
                return false;
            }
            seen++;
            ownEntries = viaTable ? 1 : seen;
            int next;
            // One descriptor: in RAM it is read as a whole; outside RAM it reads as zeros.
            if (mem.contains(at, 16)) {
                if (bigEndian) {
                    addr = mem.read64be(at);
                    len = mem.read32be(at + 8) & 0xffffffffL;
                    flags = mem.read16be(at + 12);
                    next = mem.read16be(at + 14);
                } else {
                    addr = mem.read64le(at);
                    len = mem.read32le(at + 8) & 0xffffffffL;
                    flags = mem.read16le(at + 12);
                    next = mem.read16le(at + 14);
                }
            } else {
                addr = 0;
                len = 0;
                flags = 0;
                next = 0;
            }
            if ((flags & DESC_F_NEXT) == 0) {
                ended = true;
            } else {
                if (next >= entries) {
                    pending = "descriptor index " + next + " outside its table";
                } else {
                    at = table + 16L * next;
                }
            }
            return true;
        }
    }

    private final Cursor cursor = new Cursor();

    /** Why the last {@link #buffers} call refused the chain, and the bounce bytes it would borrow. */
    private String refused;
    private long borrowing;

    /**
     * The buffers of the chain at {@code head} as a request sees them ({address, length,
     * writable} each), or null with {@link #refused} saying why the request is malformed:
     * the chain must follow the rules of {@link Cursor}, device-readable buffers must all come
     * before device-writable ones, none may be empty, and the pieces (see the class comment)
     * must number at most {@link #MAX_SEGMENTS} and fit in the {@code free} bytes of bounce
     * buffer, of which {@link #borrowing} tells how many they need. Stops at the first problem,
     * so it keeps at most {@link #MAX_SEGMENTS} buffers. Changes nothing but those two fields.
     * Under the lock.
     */
    private List<long[]> buffers(int head, long free) {
        long ram = mem.size();
        List<long[]> segs = new ArrayList<>(2);
        long left = free;
        int pieces = 0;
        boolean writing = false;
        cursor.start(head, size);
        while (cursor.step()) {
            boolean w = (cursor.flags & DESC_F_WRITE) != 0;
            if (writing && !w) {
                refused = "a device-readable buffer follows a device-writable one";
                return null;
            }
            writing = w;
            long n = cursor.len;
            if (n == 0) {
                refused = "a zero-length buffer";
                return null;
            }
            for (long pos = 0; pos < n; ) {
                long at = cursor.addr + pos;
                long piece;
                if (Long.compareUnsigned(at, ram) < 0) {
                    piece = Math.min(n - pos, ram - at);
                } else {
                    piece = Math.min(n - pos, left);
                    if (piece == 0) {
                        refused = String.format("buffers outside guest RAM exceed the bounce buffer (0x%x bytes"
                                + " at 0x%x)", n, cursor.addr);
                        return null;
                    }
                    left -= piece;
                }
                if (++pieces > MAX_SEGMENTS) {
                    refused = "a request of more than " + MAX_SEGMENTS + " pieces";
                    return null;
                }
                pos += piece;
            }
            segs.add(new long[] {cursor.addr, n, w ? 1 : 0});
        }
        if (cursor.fault != null) {
            refused = cursor.fault;
            return null;
        }
        borrowing = free - left;
        return segs;
    }

    /**
     * Turn the chain at {@code head} into a request in flight, or break the device and return
     * null. Its bounce buffer is borrowed from the machine; a head handed out again after a load
     * uses what was reserved for it first. Under the lock.
     */
    private VirtqueueRequest take(int head, boolean redelivered) {
        long mine = redelivered ? reserved : 0;
        List<long[]> segs = buffers(head, BOUNCE_LIMIT - bounce.get() + mine);
        if (segs == null) {
            broken(refused);
            return null;
        }
        long need = borrowing;
        long own = Math.min(mine, need);
        if (!borrow(need - own)) {
            broken("another device took the bounce buffer");
            return null;
        }
        reserved -= own;
        if (redeliver.isEmpty()) {
            giveBack(reserved);
            reserved = 0;
        }
        inFlight.computeIfAbsent(head, h -> new ArrayDeque<>()).add(need);
        places++;
        return new VirtqueueRequest(this, head, generation, segs);
    }

    /**
     * The total length of the device-writable buffers of the requests available and not popped
     * (those handed out again after a load first), for the entropy device, which asks for that
     * many bytes before it pops anything. 0 without an available ring.
     *
     * <p>The total is kept in 32 bits and wraps around, and the moment it equals 0xffffffff
     * (all ones) the count is over: it answers 0xffffffff without looking at any later buffer,
     * at the rest of that chain or at later chains, so nothing there is checked either.
     * Otherwise counting refuses, by breaking the device and answering 0, what a pop would
     * refuse in following a chain (see {@link Cursor}) and two things more: the available index
     * more than the queue size ahead of the device's, and the chains in the queue's own table
     * together using more entries than it has (an indirect chain uses one). Buffers are not
     * checked. A broken device's requests are counted too, if its rings could be mapped.
     */
    int writableAvailable() {
        synchronized (lock) {
            boolean countable = enabled && desc != 0 && driver != 0 && transport.statusAllowsQueues()
                    && (!transport.isBroken() || ringsMappable(transport.guestEventIdx()));
            if (!countable) {
                return 0;
            }
            int waiting = (availIdx() - lastAvail) & 0xffff;
            if (waiting > size) {
                broken("the available index is " + waiting + " ahead in a queue of " + size);
                return 0;
            }
            int unused = size;
            int total = 0;
            java.util.Iterator<Integer> again = redeliver.iterator();
            for (int k = 0; again.hasNext() || k < waiting; ) {
                int head = again.hasNext() ? again.next() : r16(driver + 4 + 2L * ((lastAvail + k++) % size));
                cursor.start(head, unused);
                while (cursor.step()) {
                    if ((cursor.flags & DESC_F_WRITE) != 0) {
                        total += (int) cursor.len;
                    }
                    if (total == -1) {
                        return total;
                    }
                }
                if (cursor.fault != null) {
                    broken(cursor.fault);
                    return 0;
                }
                unused -= cursor.ownEntries;
            }
            return total;
        }
    }

    private boolean borrow(long n) {
        while (n > 0) {
            long used = bounce.get();
            if (used + n > BOUNCE_LIMIT) {
                return false;
            }
            if (bounce.compareAndSet(used, used + n)) {
                return true;
            }
        }
        return true;
    }

    private void giveBack(long n) {
        if (n != 0) {
            bounce.addAndGet(-n);
        }
    }

    /**
     * Forget every request in flight and every head to hand out again, giving back the bounce
     * buffer they hold. Under the lock.
     */
    private void dropInFlight() {
        inFlight.values().forEach(held -> held.forEach(this::giveBack));
        inFlight.clear();
        places = 0;
        redeliver.clear();
        giveBack(reserved);
        reserved = 0;
    }

    /**
     * Forget one request popped from {@code head}, giving back its bounce buffer, and its place
     * in the queue if {@code freePlace}. Under the lock.
     */
    private void forget(int head, boolean freePlace) {
        ArrayDeque<Long> held = inFlight.get(head);
        giveBack(held.poll());
        if (held.isEmpty()) {
            inFlight.remove(head);
        }
        if (freePlace) {
            places--;
        }
    }

    /**
     * After a load, once guest RAM is loaded: borrow the bounce buffer the heads to hand out
     * again need, before any other device can take it (the saved machine's requests held it).
     * Any thread; takes the lock.
     */
    void reserveRedelivered() {
        synchronized (lock) {
            if (redeliver.isEmpty() || reserved != 0 || mem == null) {
                return;
            }
            long want = 0;
            for (int h : redeliver) {
                if (buffers(h, BOUNCE_LIMIT) != null) {
                    want += borrowing;
                }
            }
            want = Math.min(want, BOUNCE_LIMIT);
            if (borrow(want)) {
                reserved = want;
            }
        }
    }

    // ---- request side (called by VirtqueueRequest) ------------------------------------------------

    Object lock() {
        return lock;
    }

    PhysicalMemory memory() {
        return mem;
    }

    /** The guest RAM of the machine the device was added to, and its bounce buffer. Under the lock. */
    void setMemory(PhysicalMemory m, AtomicLong machineBounce) {
        mem = m;
        bounce = machineBounce;
    }

    /**
     * Whether a request popped in {@code gen} may be used now. Only a reset makes a request
     * stale for good; while the status keeps the device from its queues a request waits. A
     * request of a broken device can only be dropped (completing it does nothing), so it is
     * dropped here, giving back its bounce buffer. Under the lock.
     */
    boolean current(int gen, int head) {
        if (gen != generation || !inFlight.containsKey(head)) {
            return false;
        }
        if (ready()) {
            return true;
        }
        if (transport.isBroken()) {
            forget(head, true);
        }
        return false;
    }

    /**
     * Whether a request popped in {@code gen} can never be used again: a reset came, it was
     * completed, or its device broke (it is then dropped, see {@link #current}). Under the lock.
     */
    boolean stale(int gen, int head) {
        current(gen, head);
        return gen != generation || !inFlight.containsKey(head);
    }

    /**
     * Complete request {@code head} of {@code gen} with {@code written} bytes: false if it is
     * stale, was completed, or cannot be used now (see {@link #current}); a broken device's
     * request is dropped, its bounce buffer given back and nothing written. With
     * {@code signal}, the driver is interrupted if it asks to be (as on {@code main}, decided per
     * completion); without, the caller announces a round of completions with {@link #endRound}.
     * Under the lock.
     */
    boolean complete(int gen, int head, int written, boolean signal) {
        if (gen != generation || !inFlight.containsKey(head)) {
            return false;
        }
        if (!ready()) {
            if (transport.isBroken()) {
                forget(head, true);
            }
            return false;
        }
        if (device == 0) {
            // No used ring: nothing is recorded, and the place in the queue stays taken.
            forget(head, false);
            if (signal && ringFlagsAllowInterrupt()) {
                transport.interrupt(VirtioPciDevice.ISR_QUEUE);
            }
            return true;
        }
        forget(head, true);
        if (pushUsed(head, written) && signal) {
            transport.interrupt(VirtioPciDevice.ISR_QUEUE);
        }
        return true;
    }

    /** Put {@code head} on the used ring with {@code written} bytes; true if the driver wants an interrupt. */
    private boolean pushUsed(int head, int written) {
        long e = device + 4 + 8L * (usedIdx % size);
        w32(e, head);
        w32(e + 4, written);
        int old = usedIdx;
        usedIdx = (usedIdx + 1) & 0xffff;
        VarHandle.releaseFence();
        w16(device + 2, usedIdx);
        VarHandle.fullFence();
        return eventPassed(old, usedIdx);
    }

    /**
     * Whether the driver asked to be interrupted when the used index went from {@code from} to
     * {@code to}: with EVENT_IDX, when its used_event lies in that range; without, unless the
     * flag in the available ring says not to. Under the lock.
     */
    private boolean eventPassed(int from, int to) {
        if (!eventIdx()) {
            return ringFlagsAllowInterrupt();
        }
        int event = ringsMappable(transport.guestEventIdx()) ? r16(driver + 4 + 2L * size) : 0;
        int span = (to - from) & 0xffff;
        int behind = (to - 1 - event) & 0xffff;
        return behind < span;
    }

    /** Whether the available ring's flag lets the device interrupt (rings not mappable read 0). */
    private boolean ringFlagsAllowInterrupt() {
        if (eventIdx()) {
            return false;
        }
        int flags = ringsMappable(transport.guestEventIdx()) ? r16(driver) : 0;
        return (flags & AVAIL_F_NO_INTERRUPT) == 0;
    }

    /** The used index, where a round of completions starts (see {@link #endRound}). Any thread. */
    int roundStart() {
        synchronized (lock) {
            return usedIdx;
        }
    }

    /**
     * End a round of completions made without signals ({@link #complete} with
     * {@code signal} false) that started at used index {@code start}: one interrupt, if the
     * driver asks for one over the whole round. Without EVENT_IDX the flag in the available
     * ring decides, even for a round that completed nothing; with it, the used index must have
     * passed used_event during the round. A broken device sets the ISR bit but raises no
     * interrupt. Any thread; takes the lock.
     */
    void endRound(int start) {
        synchronized (lock) {
            if (enabled && desc != 0 && eventPassed(start, usedIdx)) {
                transport.interrupt(VirtioPciDevice.ISR_QUEUE);
            }
        }
    }

    // ---- transport side -------------------------------------------------------------------------

    /** The driver enabled the queue: start from the beginning of fresh rings. Under the lock. */
    void enable() {
        enabled = true;
        lastAvail = 0;
        usedIdx = 0;
        dropInFlight();
    }

    /**
     * A legacy driver placed the rings at {@code pa}: the queue has its largest size, the
     * available ring follows the descriptor table, and the used ring starts at the next 4 KiB
     * boundary (the legacy layout). Under the lock.
     */
    void setLegacy(long pa) {
        size = maxSize;
        desc = pa;
        driver = pa + 16L * size;
        device = (driver + 6 + 2L * size + 4095) & ~4095L;
    }

    /** Device reset: the queue is disabled and back to its defaults. Under the lock. */
    void reset() {
        generation++;
        enabled = false;
        size = maxSize;
        desc = driver = device = 0;
        lastAvail = 0;
        usedIdx = 0;
        notifications = true;
        dropInFlight();
    }

    /**
     * Whether the rings are aligned as virtio requires (descriptor table 16 bytes, available
     * ring 2, used ring 4). QEMU does not check; the transport refuses misaligned rings.
     */
    boolean aligned() {
        return desc % 16 == 0 && driver % 2 == 0 && device % 4 == 0;
    }

    /**
     * Whether each ring, with the used_event and avail_event fields if {@code eventIdx}, is
     * mappable (see {@link #mappable}). Without a descriptor table there is nothing to map.
     */
    boolean ringsMappable(boolean eventIdx) {
        if (desc == 0) {
            return true;
        }
        long e = eventIdx ? 2 : 0;
        return mappable(desc, 16L * size) && mappable(device, 4 + 8L * size + e)
                && mappable(driver, 4 + 2L * size + e);
    }

    /**
     * Whether {@code [a, a + n)}, {@code n > 0}, can be accessed as one range: it lies wholly in
     * guest RAM, or it starts outside RAM (where reads give 0) and ends at or below 2^64.
     */
    private boolean mappable(long a, long n) {
        long ram = mem.size();
        if (Long.compareUnsigned(a, ram) < 0) {
            return n <= ram - a;
        }
        return Long.compareUnsigned(n, -a) <= 0;
    }

    void saveState(java.io.DataOutput out) throws java.io.IOException {
        out.writeInt(size);
        out.writeLong(desc);
        out.writeLong(driver);
        out.writeLong(device);
        out.writeBoolean(enabled);
        out.writeShort(lastAvail);
        out.writeShort(usedIdx);
        out.writeBoolean(notifications);
        // Requests in flight are handed out again after a load, before new ones.
        List<Integer> heads = new ArrayList<>(redeliver);
        for (Map.Entry<Integer, ArrayDeque<Long>> e : inFlight.entrySet()) {
            for (int k = 0; k < e.getValue().size(); k++) {
                heads.add(e.getKey());
            }
        }
        out.writeInt(heads.size());
        for (int h : heads) {
            out.writeShort(h);
        }
    }

    void loadState(java.io.DataInput in) throws java.io.IOException {
        int s = in.readInt();
        long d = in.readLong();
        long dr = in.readLong();
        long dv = in.readLong();
        boolean en = in.readBoolean();
        int la = in.readUnsignedShort();
        int ui = in.readUnsignedShort();
        boolean notif = in.readBoolean();
        int n = in.readInt();
        if (s < 1 || s > maxSize || Integer.bitCount(s) != 1 || n < 0 || n > s) {
            throw new org.boxtheta.javapower.core.StateFormatException("virtqueue " + index + ": bad saved size " + s
                    + " or " + n + " requests");
        }
        ArrayDeque<Integer> again = new ArrayDeque<>();
        for (int k = 0; k < n; k++) {
            int h = in.readUnsignedShort();
            if (h >= s) {
                throw new org.boxtheta.javapower.core.StateFormatException("virtqueue " + index + ": saved request "
                        + h);
            }
            again.add(h);
        }
        generation++;
        size = s;
        desc = d;
        driver = dr;
        device = dv;
        enabled = en;
        lastAvail = la;
        usedIdx = ui;
        notifications = notif;
        dropInFlight();
        redeliver.addAll(again);
        // The places taken: every request popped and not used, less those handed out again
        // (they take theirs when popped). Without a used ring completions are not used, so they
        // keep their places across a save as they would without one. Not saved, derived.
        int unused = ((lastAvail - usedIdx) & 0xffff) - redeliver.size();
        places = Math.max(0, Math.min(size, unused));
    }

    @Override
    public String toString() {
        return "virtqueue " + index;
    }
}
