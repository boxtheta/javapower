package org.boxtheta.javapower.papr;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.boxtheta.javapower.core.PhysicalMemory;
import org.junit.jupiter.api.Test;

/**
 * The virtio PCI transport, driven from the test as a driver would: configuration space and
 * capabilities, reset, feature negotiation, queue setup, notification, the ISR and the
 * interrupt, request parsing (chained, indirect, malformed), event index suppression, requests
 * completed from another thread, and the saved state with requests in flight. Then, through
 * both the modern and the legacy interface, what QEMU does with rings, indirect tables and
 * buffers that are not (wholly) guest RAM and with the other errors that break a device
 * ({@code virtio_error}), how a broken device behaves until it is reset, and its saved state.
 */
// A test that would hang (a device spinning in a loop) fails instead.
@org.junit.jupiter.api.Timeout(value = 60, threadMode = org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD)
class VirtioTest {
    static final long BAR = 0x2100_0000_0000L;
    static final long COMMON = BAR;
    static final long ISR = BAR + 0x1000;
    static final long DEVCFG = BAR + 0x2000;
    static final long NOTIFY = BAR + 0x3000;
    // Ring memory of queue 0 and 1, and data buffers.
    static final long DESC = 0x100000;
    static final long AVAIL = 0x101000;
    static final long USED = 0x102000;
    static final long BUF = 0x200000;

    /** An echo device: two queues; requests on queue 0 get their readable bytes back, plus one. */
    static class Echo extends VirtioDevice {
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        final LinkedBlockingQueue<Virtqueue> kicks = new LinkedBlockingQueue<>();
        volatile boolean autoServe = true;
        int configWord = 0x11223344;
        int extra;

        Echo() {
            this(30, 16, 8);
        }

        Echo(int type, int... sizes) {
            super(type, sizes);
        }

        @Override
        protected long deviceFeatures() {
            return 1L << 3;
        }

        @Override
        protected int configSize() {
            return 8;
        }

        @Override
        protected long readConfig(int offset, int size) {
            calls.add("readConfig " + offset + " " + size);
            long v = (configWord & 0xffffffffL) | ((long) extra << 32);
            return (v >>> (8 * offset)) & (size == 8 ? -1L : (1L << (8 * size)) - 1);
        }

        @Override
        protected void writeConfig(int offset, int size, long value) {
            calls.add("writeConfig " + offset + " " + size + " " + Long.toHexString(value));
            if (offset == 4) {
                extra = (int) value;
            }
        }

        volatile boolean refuse;

        @Override
        protected boolean featuresAccepted(long features) {
            calls.add("features " + Long.toHexString(features));
            return !refuse;
        }

        @Override
        protected void driverReady() {
            calls.add("ready");
        }

        @Override
        protected void queuesUsable() {
            calls.add("queues usable");
        }

        @Override
        protected void reset() {
            calls.add("reset");
        }

        @Override
        protected void queueNotified(Virtqueue q) {
            calls.add("notify " + q.index());
            if (autoServe) {
                serve(q);
            } else {
                kicks.add(q);
            }
        }

        static void serve(Virtqueue q) {
            VirtqueueRequest r;
            while ((r = q.pop()) != null) {
                byte[] b = new byte[(int) r.readableLength()];
                assertEquals(b.length, r.read(0, b, 0, b.length));
                for (int i = 0; i < b.length; i++) {
                    b[i]++;
                }
                int n = r.write(0, b, 0, (int) Math.min(b.length, r.writableLength()));
                assertTrue(r.complete(n));
            }
        }

        @Override
        protected void saveState(DataOutput out) throws IOException {
            out.writeInt(extra);
        }

        @Override
        protected void loadState(DataInput in) throws IOException {
            extra = in.readInt();
        }
    }

    /** A driver for the transport, from the test thread. */
    static final class Driver {
        final Rig r;
        final PhysicalMemory mem;

        Driver(Rig r) {
            this.r = r;
            this.mem = r.mem;
        }

        long rd(long a, int size) {
            Long v = PciTest.load(r, a, size);
            assertTrue(v != null, "nothing mapped at " + Long.toHexString(a));
            return v;
        }

        void wr(long a, int size, long v) {
            PciTest.store(r, a, size, v);
        }

        /** Program BAR 4 at {@link #BAR} and enable memory decoding and bus mastering. */
        void enableBar(int slot) {
            PciTest.put(r, slot, 0x20, 4, (int) BAR);
            PciTest.put(r, slot, 0x24, 4, (int) (BAR >>> 32));
            PciTest.put(r, slot, 4, 2, PciDevice.COMMAND_MEMORY | PciDevice.COMMAND_MASTER);
        }

        long features() {
            wr(COMMON, 4, 0);
            long lo = rd(COMMON + 4, 4);
            wr(COMMON, 4, 1);
            return lo | (rd(COMMON + 4, 4) << 32);
        }

        void setFeatures(long f) {
            wr(COMMON + 8, 4, 0);
            wr(COMMON + 0xc, 4, f & 0xffffffffL);
            wr(COMMON + 8, 4, 1);
            wr(COMMON + 0xc, 4, f >>> 32);
        }

        int status() {
            return (int) rd(COMMON + 0x14, 1);
        }

        void status(int s) {
            wr(COMMON + 0x14, 1, s);
        }

        /** Reset, negotiate {@code f}, set up queue 0 of {@code size}, DRIVER_OK. */
        void init(long f, int size) {
            status(0);
            status(VirtioDevice.STATUS_ACKNOWLEDGE | VirtioDevice.STATUS_DRIVER);
            setFeatures(f);
            status(VirtioDevice.STATUS_ACKNOWLEDGE | VirtioDevice.STATUS_DRIVER | VirtioDevice.STATUS_FEATURES_OK);
            assertTrue((status() & VirtioDevice.STATUS_FEATURES_OK) != 0);
            setupQueue(0, size, DESC, AVAIL, USED);
            status(VirtioDevice.STATUS_ACKNOWLEDGE | VirtioDevice.STATUS_DRIVER | VirtioDevice.STATUS_FEATURES_OK
                    | VirtioDevice.STATUS_DRIVER_OK);
        }

        /**
         * Reset, negotiate {@code f}, set up queue 0 of {@code size} with these rings (zeroing
         * what of them is in RAM), and set DRIVER_OK after enabling it, or before.
         */
        void initAt(long f, int size, long desc, long avail, long used, boolean driverOkFirst) {
            int ok = VirtioDevice.STATUS_ACKNOWLEDGE | VirtioDevice.STATUS_DRIVER | VirtioDevice.STATUS_FEATURES_OK;
            status(0);
            status(VirtioDevice.STATUS_ACKNOWLEDGE | VirtioDevice.STATUS_DRIVER);
            setFeatures(f);
            status(ok);
            if (driverOkFirst) {
                status(ok | VirtioDevice.STATUS_DRIVER_OK);
            }
            for (long[] ring : new long[][] {{desc, 16L * size}, {avail, 6 + 2L * size}, {used, 6 + 8L * size}}) {
                if (mem.contains(ring[0], ring[1])) {
                    mem.fill(ring[0], ring[1], (byte) 0);
                }
            }
            wr(COMMON + 0x16, 2, 0);
            wr(COMMON + 0x18, 2, size);
            wr(COMMON + 0x20, 8, desc);
            wr(COMMON + 0x28, 8, avail);
            wr(COMMON + 0x30, 8, used);
            wr(COMMON + 0x1c, 2, 1);
            if (!driverOkFirst) {
                status(ok | VirtioDevice.STATUS_DRIVER_OK);
            }
        }

        /** Make chain {@code head} available in the available ring at {@code avail}. */
        void offerAt(long avail, int head, int size) {
            int idx = mem.read16le(avail + 2);
            mem.write16le(avail + 4 + 2L * (idx % size), head);
            mem.write16le(avail + 2, idx + 1);
        }

        int generation() {
            return (int) rd(COMMON + 0x15, 1);
        }

        void setupQueue(int q, int size, long desc, long avail, long used) {
            mem.fill(desc, 0x1000, (byte) 0);
            mem.fill(avail, 0x1000, (byte) 0);
            mem.fill(used, 0x1000, (byte) 0);
            wr(COMMON + 0x16, 2, q);
            wr(COMMON + 0x18, 2, size);
            wr(COMMON + 0x20, 4, desc);
            wr(COMMON + 0x24, 4, 0);
            wr(COMMON + 0x28, 4, avail);
            wr(COMMON + 0x2c, 4, 0);
            wr(COMMON + 0x30, 8, used);
            wr(COMMON + 0x1c, 2, 1);
        }

        void desc(long table, int i, long addr, int len, int flags, int next) {
            long d = table + 16L * i;
            mem.write64le(d, addr);
            mem.write32le(d + 8, len);
            mem.write16le(d + 12, flags);
            mem.write16le(d + 14, next);
        }

        /** Make chain {@code head} available on the queue with rings at AVAIL, size {@code size}. */
        void offer(int head, int size) {
            int idx = mem.read16le(AVAIL + 2);
            mem.write16le(AVAIL + 4 + 2L * (idx % size), head);
            mem.write16le(AVAIL + 2, idx + 1);
        }

        void kick(int q) {
            wr(NOTIFY + 4L * q, 2, q);
        }

        int usedIdx() {
            return mem.read16le(USED + 2);
        }

        int[] used(int i, int size) {
            long e = USED + 4 + 8L * (i % size);
            return new int[] {mem.read32le(e), mem.read32le(e + 4)};
        }
    }

    static Rig rig(Echo e) {
        return new Rig(new MachineConfig().ram(256L << 20).addPciDevice(new VirtioPciDevice(e)));
    }

    static long f(int... bits) {
        long v = 0;
        for (int b : bits) {
            v |= 1L << b;
        }
        return v;
    }

    @Test
    void configurationSpaceIsQemus() {
        Echo e = new Echo();
        Rig r = rig(e);
        assertEquals(0x105e1af4, PciTest.cfg(r, 0, 0, 4));
        assertEquals(0x00ff0001, PciTest.cfg(r, 0, 8, 4));
        assertEquals(0x11001af4, PciTest.cfg(r, 0, 0x2c, 4));
        assertEquals(1, PciTest.cfg(r, 0, 0x3d, 1));
        assertEquals(0x84, PciTest.cfg(r, 0, 0x34, 1));
        // The capability chain, as QEMU lays it out: PCI_CFG, notify, device, ISR, common.
        int[][] caps = {
            {0x84, 0x70, 20, 5, 0, 0, 0},
            {0x70, 0x60, 20, 2, 4, 0x3000, 0x1000},
            {0x60, 0x50, 16, 4, 4, 0x2000, 0x1000},
            {0x50, 0x40, 16, 3, 4, 0x1000, 0x1000},
            {0x40, 0x00, 16, 1, 4, 0x0000, 0x1000},
        };
        for (int[] c : caps) {
            int o = c[0];
            assertEquals(0x09 | (c[1] << 8) | (c[2] << 16) | (c[3] << 24), PciTest.cfg(r, 0, o, 4), "cap at " + o);
            assertEquals(c[4], PciTest.cfg(r, 0, o + 4, 1));
            assertEquals(c[5], PciTest.cfg(r, 0, o + 8, 4));
            assertEquals(c[6], PciTest.cfg(r, 0, o + 12, 4));
        }
        assertEquals(4, PciTest.cfg(r, 0, 0x70 + 16, 4));
        // BAR 4: 16 KiB, 64-bit, prefetchable.
        PciTest.put(r, 0, 0x20, 4, -1);
        assertEquals(0xffffc00c, PciTest.cfg(r, 0, 0x20, 4));
        // The node QEMU makes for it.
        Fdt.Node n = Fdt.parse(r.readBytes(r.m.fdtAddress(), Machine.FDT_MAX_SIZE)).find("/pci@800000020000000/legacy-device@0");
        assertArrayEquals(Fdt.cells(0, 0, 0, 0, 0, 0x3000020, 0, 0, 0, 0x4000), n.get("reg"));
        assertEquals("qemu_virtio-type30-pci:0000:00:00.0", n.getString("ibm,loc-code"));
        assertEquals(0x1100, n.getCell("subsystem-id", 0));
        assertEquals("virtio-rng-pci", new VirtioPciDevice(new VirtioRng()).name());
    }

    @Test
    void negotiationQueueAndInterrupt() {
        Echo e = new Echo();
        Rig r = rig(e);
        Driver d = new Driver(r);
        d.enableBar(0);
        assertEquals(f(3, 28, 29, 32), d.features());
        assertEquals(2, d.rd(COMMON + 0x12, 2));
        assertEquals(0xffff, d.rd(COMMON + 0x10, 2));
        // As in QEMU, bits not offered are dropped and VERSION_1 is not insisted on.
        d.status(3);
        d.setFeatures(f(3, 5));
        d.status(11);
        assertEquals(11, d.status());
        assertEquals(f(3), e.negotiatedFeatures());
        d.status(0);
        d.status(3);
        d.setFeatures(f(32, 3));
        d.status(11);
        assertEquals(11, d.status());
        assertEquals(f(32, 3), e.negotiatedFeatures());
        assertTrue(e.calls.contains("features 100000008"), e.calls.toString());
        // A device may refuse.
        e.refuse = true;
        d.status(0);
        d.status(3);
        d.status(11);
        assertEquals(3, d.status());
        e.refuse = false;
        d.status(0);
        d.status(3);
        d.setFeatures(f(32, 3));
        d.status(11);
        // Feature bits are frozen once accepted.
        d.setFeatures(f(32, 3, 29));
        assertEquals(f(32, 3), e.negotiatedFeatures());
        // Queue setup: size must be a power of two up to the maximum.
        d.wr(COMMON + 0x16, 2, 0);
        assertEquals(16, d.rd(COMMON + 0x18, 2));
        d.wr(COMMON + 0x18, 2, 12);
        assertEquals(16, d.rd(COMMON + 0x18, 2));
        d.wr(COMMON + 0x16, 2, 1);
        assertEquals(8, d.rd(COMMON + 0x18, 2));
        assertEquals(1, d.rd(COMMON + 0x1e, 2));
        d.wr(COMMON + 0x16, 2, 2);
        assertEquals(0, d.rd(COMMON + 0x18, 2));
        d.setupQueue(0, 8, DESC, AVAIL, USED);
        assertEquals(8, d.rd(COMMON + 0x18, 2));
        assertEquals(1, d.rd(COMMON + 0x1c, 2));
        assertEquals(DESC, d.rd(COMMON + 0x20, 4));
        assertEquals(USED, d.rd(COMMON + 0x30, 8));
        d.status(15);
        assertTrue(e.calls.contains("ready"));
        // One request: 4 readable bytes, then 8 writable in two buffers.
        r.writeBytes(BUF, (byte) 1, (byte) 2, (byte) 3, (byte) 4);
        d.desc(DESC, 0, BUF, 4, Virtqueue.DESC_F_NEXT, 5);
        d.desc(DESC, 5, BUF + 0x100, 2, Virtqueue.DESC_F_NEXT | Virtqueue.DESC_F_WRITE, 2);
        d.desc(DESC, 2, BUF + 0x200, 6, Virtqueue.DESC_F_WRITE, 0);
        d.offer(0, 8);
        assertArrayEquals(new int[] {0}, r.rtas("ibm,set-xive", 1, DeviceTree.PHB0_LSI_BASE, 0, 5));
        assertEquals(H.SUCCESS, r.hcall(H.CPPR, 0xff));
        assertFalse(r.cpu.extIrq);
        d.kick(0);
        assertEquals(1, d.usedIdx());
        assertArrayEquals(new int[] {0, 4}, d.used(0, 8));
        assertArrayEquals(new byte[] {2, 3}, r.readBytes(BUF + 0x100, 2));
        assertArrayEquals(new byte[] {4, 5, 0}, r.readBytes(BUF + 0x200, 3));
        // The interrupt is pending until the driver reads the ISR, which clears it.
        assertTrue(r.cpu.extIrq);
        assertEquals(1, d.rd(ISR, 1));
        assertEquals(0, d.rd(ISR, 1));
        assertEquals(H.SUCCESS, r.hcall(H.XIRR));
        assertEquals(H.SUCCESS, r.hcall(H.EOI, r.r(4)));
        assertFalse(r.cpu.extIrq);
        // NO_INTERRUPT in the available ring suppresses it.
        r.mem.write16le(AVAIL, Virtqueue.AVAIL_F_NO_INTERRUPT);
        d.desc(DESC, 1, BUF, 4, 0, 0);
        d.offer(1, 8);
        d.kick(0);
        assertEquals(2, d.usedIdx());
        assertEquals(0, d.rd(ISR, 1));
        // Device configuration space, and a configuration change interrupt.
        assertEquals(0x11223344L, d.rd(DEVCFG, 4));
        assertEquals(0x22L, d.rd(DEVCFG + 2, 1));
        d.wr(DEVCFG + 4, 4, 0x55);
        assertEquals(0x55L, d.rd(DEVCFG + 4, 4));
        assertEquals(0L, d.rd(DEVCFG + 8, 4)); // beyond configSize
        int gen = (int) d.rd(COMMON + 0x15, 1);
        e.configChanged();
        assertEquals(gen + 1, d.rd(COMMON + 0x15, 1));
        assertEquals(2, d.rd(ISR, 1));
        // Reset: status 0, queues disabled, the device told.
        d.status(0);
        assertEquals(0, d.status());
        assertTrue(e.calls.contains("reset"));
        d.wr(COMMON + 0x16, 2, 0);
        assertEquals(0, d.rd(COMMON + 0x1c, 2));
        assertEquals(16, d.rd(COMMON + 0x18, 2));
        assertEquals(0L, e.negotiatedFeatures());
    }

    @Test
    void indirectAndMalformedChains() {
        Echo e = new Echo();
        Rig r = rig(e);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.init(f(32, 28), 8);
        // An indirect table of two descriptors.
        long table = BUF + 0x1000;
        r.writeBytes(BUF, (byte) 7, (byte) 8);
        d.desc(table, 0, BUF, 2, Virtqueue.DESC_F_NEXT, 1);
        d.desc(table, 1, BUF + 0x10, 2, Virtqueue.DESC_F_WRITE, 0);
        d.desc(DESC, 3, table, 32, Virtqueue.DESC_F_INDIRECT, 0);
        d.offer(3, 8);
        d.kick(0);
        assertArrayEquals(new int[] {3, 2}, d.used(0, 8));
        assertArrayEquals(new byte[] {8, 9}, r.readBytes(BUF + 0x10, 2));
        // A loop: the device needs a reset, and the driver gets a configuration interrupt.
        d.desc(DESC, 0, BUF, 2, Virtqueue.DESC_F_NEXT, 1);
        d.desc(DESC, 1, BUF, 2, Virtqueue.DESC_F_NEXT, 0);
        d.offer(0, 8);
        d.kick(0);
        assertEquals(1, d.usedIdx());
        assertTrue((d.status() & VirtioDevice.STATUS_DEVICE_NEEDS_RESET) != 0);
        assertEquals(3, d.rd(ISR, 1)); // the indirect request's interrupt, then the configuration one
        assertNull(e.queue(0).pop());
        // Reset recovers; then a buffer outside RAM larger than the bounce buffer breaks it again.
        d.init(f(32), 8);
        assertEquals(0, d.status() & VirtioDevice.STATUS_DEVICE_NEEDS_RESET);
        d.desc(DESC, 0, 0x7fff_0000_0000L, 4097, 0, 0);
        d.offer(0, 8);
        d.kick(0);
        assertTrue((d.status() & VirtioDevice.STATUS_DEVICE_NEEDS_RESET) != 0);
        // As in QEMU, indirect descriptors work without the feature.
        d.init(f(32), 8);
        d.desc(DESC, 3, table, 32, Virtqueue.DESC_F_INDIRECT, 0);
        d.offer(3, 8);
        d.kick(0);
        assertEquals(0, d.status() & VirtioDevice.STATUS_DEVICE_NEEDS_RESET);
        assertEquals(1, d.usedIdx());
        // A readable buffer after a writable one.
        d.init(f(32), 8);
        d.desc(DESC, 0, BUF, 2, Virtqueue.DESC_F_NEXT | Virtqueue.DESC_F_WRITE, 1);
        d.desc(DESC, 1, BUF, 2, 0, 0);
        d.offer(0, 8);
        d.kick(0);
        assertTrue((d.status() & VirtioDevice.STATUS_DEVICE_NEEDS_RESET) != 0);
        // Misaligned rings break the device at enable (QEMU accepts them); the queue reads as
        // enabled. Rings wholly outside RAM are accepted, as in QEMU.
        d.init(f(32), 8);
        d.wr(COMMON + 0x16, 2, 1);
        d.wr(COMMON + 0x20, 8, DESC + 0x2008);
        d.wr(COMMON + 0x1c, 2, 1);
        assertEquals(1, d.rd(COMMON + 0x1c, 2));
        assertTrue((d.status() & VirtioDevice.STATUS_DEVICE_NEEDS_RESET) != 0);
        d.init(f(32), 8);
        d.wr(COMMON + 0x16, 2, 1);
        d.wr(COMMON + 0x20, 8, 0x7fff_0000_0000L);
        d.wr(COMMON + 0x1c, 2, 1);
        assertEquals(1, d.rd(COMMON + 0x1c, 2));
        assertEquals(0, d.status() & VirtioDevice.STATUS_DEVICE_NEEDS_RESET);
    }

    @Test
    void eventIndexSuppressesKicksAndInterrupts() {
        Echo e = new Echo();
        e.autoServe = false;
        Rig r = rig(e);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.init(f(32, 29), 8);
        Virtqueue q = e.queue(0);
        long availEvent = USED + 4 + 8 * 8;
        long usedEvent = AVAIL + 4 + 2 * 8;
        for (int i = 0; i < 3; i++) {
            d.desc(DESC, i, BUF + 16L * i, 4, 0, 0);
            d.offer(i, 8);
        }
        // Popping asks for a kick at the next new request.
        VirtqueueRequest a = q.pop();
        assertEquals(1, r.mem.read16le(availEvent));
        VirtqueueRequest b = q.pop();
        VirtqueueRequest c = q.pop();
        assertNull(q.pop());
        assertEquals(3, r.mem.read16le(availEvent));
        // The driver wants an interrupt only once the used index passes used_event (2 here).
        r.mem.write16le(usedEvent, 2);
        assertTrue(a.complete(0));
        assertEquals(0, d.rd(ISR, 1));
        assertTrue(b.complete(0));
        assertEquals(0, d.rd(ISR, 1));
        assertTrue(c.complete(0));
        assertEquals(1, d.rd(ISR, 1));
        assertFalse(c.complete(0)); // already completed
        // Turning notifications off stops avail_event moving.
        q.setNotifications(false);
        d.desc(DESC, 4, BUF, 4, 0, 0);
        d.offer(4, 8);
        assertTrue(q.hasAvailable());
        assertTrue(q.pop().complete(0));
        assertEquals(3, r.mem.read16le(availEvent));
        q.setNotifications(true);
        assertEquals(4, r.mem.read16le(availEvent));
    }

    @Test
    void noEventIndexUsesTheFlag() {
        Echo e = new Echo();
        Rig r = rig(e);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.init(f(32), 8);
        e.queue(0).setNotifications(false);
        assertEquals(Virtqueue.USED_F_NO_NOTIFY, r.mem.read16le(USED));
        e.queue(0).setNotifications(true);
        assertEquals(0, r.mem.read16le(USED));
    }

    @Test
    void pciConfigurationAccessCapability() {
        Echo e = new Echo();
        Rig r = rig(e);
        new Driver(r).enableBar(0);
        int cap = 0x84;
        // Read num_queues (offset 0x12, 2 bytes) of BAR 4 through the window.
        PciTest.put(r, 0, cap + 4, 1, 4);
        PciTest.put(r, 0, cap + 8, 4, 0x12);
        PciTest.put(r, 0, cap + 12, 4, 2);
        assertEquals(2, PciTest.cfg(r, 0, cap + 16, 4) & 0xffff);
        // Write the status through it.
        PciTest.put(r, 0, cap + 8, 4, 0x14);
        PciTest.put(r, 0, cap + 12, 4, 1);
        PciTest.put(r, 0, cap + 16, 1, 3);
        assertEquals(3, new Driver(r).status());
        // Another BAR or a bad length does nothing.
        PciTest.put(r, 0, cap + 4, 1, 1);
        PciTest.put(r, 0, cap + 16, 1, 0);
        assertEquals(3, new Driver(r).status());
    }

    @Test
    void requestsCompletedFromAnotherThreadAndStaleAfterReset() throws Exception {
        Echo e = new Echo();
        e.autoServe = false;
        Rig r = rig(e);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.init(f(32), 16);
        // The embedder's thread serves kicks while the test thread (a CPU) makes requests.
        AtomicInteger served = new AtomicInteger();
        Thread t = new Thread(() -> {
            try {
                Virtqueue q;
                while ((q = e.kicks.poll(10, TimeUnit.SECONDS)) != null) {
                    VirtqueueRequest req;
                    while ((req = q.pop()) != null) {
                        byte[] b = new byte[1];
                        req.read(0, b, 0, 1);
                        b[0] += 1;
                        req.write(0, b, 0, 1);
                        req.complete(1);
                        served.incrementAndGet();
                    }
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }, "device");
        t.start();
        int n = 2000;
        for (int i = 0; i < n; i++) {
            int head = (i % 8) * 2;
            // Keep at most 8 requests outstanding: request i - 8 used the same buffers.
            while (((i - d.usedIdx()) & 0xffff) >= 8) {
                Thread.onSpinWait();
            }
            if (i >= 8) {
                assertEquals(((i - 8) & 0x7f) + 1, r.mem.read8(BUF + 0x100 + i % 8));
            }
            r.mem.write8(BUF + i % 8, i & 0x7f);
            d.desc(DESC, head, BUF + i % 8, 1, Virtqueue.DESC_F_NEXT, head + 1);
            d.desc(DESC, head + 1, BUF + 0x100 + i % 8, 1, Virtqueue.DESC_F_WRITE, 0);
            d.offer(head, 16);
            d.kick(0);
        }
        long end = System.currentTimeMillis() + 10_000;
        while (d.usedIdx() != (n & 0xffff) && System.currentTimeMillis() < end) {
            Thread.sleep(1);
        }
        assertEquals(n & 0xffff, d.usedIdx());
        assertEquals(n, served.get());
        t.interrupt();
        t.join();
        // A request held across a reset is stale: no copies, no completion.
        d.desc(DESC, 0, BUF, 1, Virtqueue.DESC_F_NEXT, 1);
        d.desc(DESC, 1, BUF + 0x100, 1, Virtqueue.DESC_F_WRITE, 0);
        d.offer(0, 16);
        VirtqueueRequest held = e.queue(0).pop();
        assertTrue(held.isCurrent());
        d.status(0);
        assertFalse(held.isCurrent());
        assertEquals(-1, held.write(0, new byte[1], 0, 1));
        assertEquals(-1, held.read(0, new byte[1], 0, 1));
        assertFalse(held.complete(1));
    }

    @Test
    void savedStateRedeliversRequestsInFlight() throws IOException {
        Echo e = new Echo();
        e.autoServe = false;
        Rig ra = rig(e);
        Driver d = new Driver(ra);
        d.enableBar(0);
        d.init(f(32, 29), 8);
        d.wr(DEVCFG + 4, 4, 0x77);
        for (int i = 0; i < 3; i++) {
            ra.mem.write8(BUF + i, 10 + i);
            d.desc(DESC, 2 * i, BUF + i, 1, Virtqueue.DESC_F_NEXT, 2 * i + 1);
            d.desc(DESC, 2 * i + 1, BUF + 0x100 + i, 1, Virtqueue.DESC_F_WRITE, 0);
            d.offer(2 * i, 8);
        }
        // Pop all three, complete the middle one: the first and last are in flight.
        VirtqueueRequest a = e.queue(0).pop();
        VirtqueueRequest b = e.queue(0).pop();
        VirtqueueRequest c = e.queue(0).pop();
        assertTrue(b.complete(0));
        byte[] state = MachineStateTest.save(ra.m);
        // The saved machine keeps its requests.
        assertTrue(a.isCurrent() && c.isCurrent());

        Echo e2 = new Echo();
        e2.autoServe = false;
        Rig rb = rig(e2);
        MachineStateTest.load(rb.m, state);
        // State loaded: no RAM here (the platform test saves only the machine), so copy the rings.
        rb.mem.write(0, ra.readBytes(0, 0x300000), 0, 0x300000);
        assertEquals(0x77, e2.extra);
        assertEquals(15, new Driver(rb).status());
        // The loaded device hears about them from the pump, and pops them again first.
        rb.m.pump();
        assertEquals(List.of(e2.queue(0)), List.copyOf(e2.kicks));
        VirtqueueRequest a2 = e2.queue(0).pop();
        VirtqueueRequest c2 = e2.queue(0).pop();
        assertEquals(0, a2.head());
        assertEquals(4, c2.head());
        assertNull(e2.queue(0).pop());
        byte[] one = new byte[1];
        a2.read(0, one, 0, 1);
        assertEquals(10, one[0]);
        assertTrue(a2.complete(1));
        assertTrue(c2.complete(1));
        assertEquals(3, rb.mem.read16le(USED + 2));
        // A second pump has nothing more to say.
        e2.kicks.clear();
        rb.m.pump();
        assertTrue(e2.kicks.isEmpty());
        // The hardware check compares the virtio device.
        Rig other = new Rig(new MachineConfig().ram(256L << 20).addPciDevice(new VirtioPciDevice(new VirtioRng())));
        String m = assertThrows(org.boxtheta.javapower.core.StateMismatchException.class,
                () -> MachineStateTest.load(other.m, state)).getMessage();
        assertTrue(m.contains("device id: saved 0x105e, this machine 0x1005"), m);
        assertTrue(m.contains("BAR 0: saved none, this machine I/O 0x20"), m);
        assertTrue(m.contains("device: saved virtio device 30, modern, queues [16, 8]"), m);
    }

    @Test
    void entropyDevice() {
        VirtioRng rng = new VirtioRng(new Random(5));
        Rig r = new Rig(new MachineConfig().ram(256L << 20).addPciDevice(new VirtioPciDevice(rng)));
        Driver d = new Driver(r);
        d.enableBar(0);
        assertEquals(0x10051af4, PciTest.cfg(r, 0, 0, 4)); // transitional by default, as in QEMU
        assertEquals(8, d.rd(COMMON + 0x18, 2));
        assertEquals(f(28, 29, 32), d.features());
        d.init(f(32), 8);
        d.desc(DESC, 0, BUF, 64, Virtqueue.DESC_F_WRITE, 0);
        d.offer(0, 8);
        d.kick(0);
        assertArrayEquals(new int[] {0, 64}, d.used(0, 8));
        byte[] want = new byte[64];
        new Random(5).nextBytes(want);
        assertArrayEquals(want, r.readBytes(BUF, 64));
        assertEquals(64, rng.bytesServed());
    }

    @Test
    void transitionalDeviceLegacyInterface() {
        for (boolean little : new boolean[] {false, true}) {
            VirtioRng rng = new VirtioRng(new Random(9));
            VirtioPciDevice t = new VirtioPciDevice(rng);
            assertTrue(t.isTransitional());
            Rig r = new Rig(new MachineConfig().ram(256L << 20).addPciDevice(t));
            // Identity as QEMU's default virtio-rng-pci: legacy id, revision 0, subsystem = type.
            assertEquals(0x10051af4, PciTest.cfg(r, 0, 0, 4));
            assertEquals(0x00ff0000, PciTest.cfg(r, 0, 8, 4));
            assertEquals(0x00041af4, PciTest.cfg(r, 0, 0x2c, 4));
            PciTest.put(r, 0, 0x10, 4, -1);
            assertEquals(0xffffffe1, PciTest.cfg(r, 0, 0x10, 4)); // 32 I/O ports
            Fdt.Node n = Fdt.parse(r.readBytes(r.m.fdtAddress(), Machine.FDT_MAX_SIZE))
                    .find("/pci@800000020000000/legacy-device@0");
            assertArrayEquals(Fdt.cells(0, 0, 0, 0, 0, 0x1000010, 0, 0, 0, 0x20, 0x3000020, 0, 0, 0, 0x4000),
                    n.get("reg"));
            assertEquals(4, n.getCell("subsystem-id", 0));
            assertEquals(0, n.getCell("revision-id", 0));
            PciTest.put(r, 0, 0x10, 4, 0x1000);
            PciTest.put(r, 0, 4, 2, PciDevice.COMMAND_IO | PciDevice.COMMAND_MASTER);
            long io = Phb.IO_WIN + 0x1000;
            Driver d = new Driver(r);
            // The legacy driver resets the device on a CPU of the byte order under test.
            r.cpu.runner = Thread.currentThread();
            r.cpu.msr = little ? r.cpu.msr | org.boxtheta.javapower.core.Msr.LE
                    : r.cpu.msr & ~org.boxtheta.javapower.core.Msr.LE;
            d.wr(io + VirtioPciDevice.L_STATUS, 1, 0);
            r.cpu.runner = null;
            assertEquals(0x30000000L, d.rd(io + VirtioPciDevice.L_HOST_FEATURES, 4));
            d.wr(io + VirtioPciDevice.L_STATUS, 1, 3);
            d.wr(io + VirtioPciDevice.L_GUEST_FEATURES, 4, 0);
            assertEquals(8L, d.rd(io + VirtioPciDevice.L_QUEUE_NUM, 2));
            r.mem.fill(DESC, 0x3000, (byte) 0);
            d.wr(io + VirtioPciDevice.L_QUEUE_PFN, 4, DESC >>> 12);
            assertEquals(DESC >>> 12, d.rd(io + VirtioPciDevice.L_QUEUE_PFN, 4));
            d.wr(io + VirtioPciDevice.L_STATUS, 1, 7);
            // Legacy layout: avail after the 8 descriptors, used at the next 4 KiB.
            long avail = DESC + 16 * 8;
            long used = DESC + 0x1000;
            if (little) {
                r.mem.write64le(DESC, BUF);
                r.mem.write32le(DESC + 8, 16);
                r.mem.write16le(DESC + 12, Virtqueue.DESC_F_WRITE);
                r.mem.write16le(avail + 2, 1);
            } else {
                r.mem.write64be(DESC, BUF);
                r.mem.write32be(DESC + 8, 16);
                r.mem.write16be(DESC + 12, Virtqueue.DESC_F_WRITE);
                r.mem.write16be(avail + 2, 1);
            }
            d.wr(io + VirtioPciDevice.L_QUEUE_NOTIFY, 2, 0);
            assertEquals(1, little ? r.mem.read16le(used + 2) : r.mem.read16be(used + 2));
            assertEquals(16, little ? r.mem.read32le(used + 8) : r.mem.read32be(used + 8));
            byte[] want = new byte[16];
            new Random(9).nextBytes(want);
            assertArrayEquals(want, r.readBytes(BUF, 16));
            assertEquals(1L, d.rd(io + VirtioPciDevice.L_ISR, 1));
            assertEquals(0L, d.rd(io + VirtioPciDevice.L_ISR, 1));
            // A zero page frame number resets the device.
            d.wr(io + VirtioPciDevice.L_QUEUE_PFN, 4, 0);
            assertEquals(0L, d.rd(io + VirtioPciDevice.L_STATUS, 1));
        }
        // Modern only on request; a type without a legacy interface cannot be transitional.
        assertFalse(new VirtioPciDevice(new VirtioRng(), false).isTransitional());
        assertFalse(new VirtioPciDevice(new Echo()).isTransitional());
        assertThrows(IllegalArgumentException.class, () -> new VirtioPciDevice(new Echo(), true));
    }

    @Test
    void deviceDescriptionChecks() {
        assertThrows(IllegalArgumentException.class, () -> new VirtioDevice(0, 8) {});
        assertThrows(IllegalArgumentException.class, () -> new VirtioDevice(4, 6) {});
        assertThrows(IllegalArgumentException.class, () -> new VirtioDevice(4) {});
        VirtioDevice transportBits = new VirtioDevice(4, 8) {
            @Override
            protected long deviceFeatures() {
                return 1L << 32;
            }
        };
        assertThrows(IllegalArgumentException.class, () -> new VirtioPciDevice(transportBits));
        VirtioRng rng = new VirtioRng();
        new VirtioPciDevice(rng);
        assertThrows(IllegalStateException.class, () -> new VirtioPciDevice(rng));
        assertThrows(IllegalStateException.class, () -> new VirtioRng().queue(0));
    }

    // ---- rings, tables and buffers outside RAM; broken devices ----------------------------------
    //
    // What QEMU 11.1 does here was read in hw/virtio/virtio.c, virtio-pci.c and the memory API,
    // and confirmed by driving qemu-system-ppc64 -M pseries through qtest.

    static final long RAM = 256L << 20;
    static final int NEEDS_RESET = VirtioDevice.STATUS_DEVICE_NEEDS_RESET;
    static final int NEXT = Virtqueue.DESC_F_NEXT;
    static final int WRITE = Virtqueue.DESC_F_WRITE;
    static final int INDIRECT = Virtqueue.DESC_F_INDIRECT;
    /** An address far outside RAM and below the PCI windows. */
    static final long FAR = 0x7fff_0000_0000L;

    static Rig rigWith(VirtioPciDevice... ts) {
        MachineConfig c = new MachineConfig().ram(RAM);
        for (VirtioPciDevice t : ts) {
            c.addPciDevice(t);
        }
        return new Rig(c);
    }

    static int notifies(Echo e) {
        synchronized (e.calls) {
            return (int) e.calls.stream().filter(c -> c.startsWith("notify")).count();
        }
    }

    /** A modern echo device on its own machine, set up with {@code features} and queue 0 of 8. */
    record M(Echo e, VirtioPciDevice t, Rig r, Driver d) {
        static M of(long features, boolean autoServe) {
            Echo e = new Echo();
            e.autoServe = autoServe;
            VirtioPciDevice t = new VirtioPciDevice(e);
            Rig r = rigWith(t);
            Driver d = new Driver(r);
            d.enableBar(0);
            // A little-endian CPU resets the device, so that rings without VERSION_1 (in the
            // legacy byte order) are little-endian too, as the driver helpers write them.
            r.cpu.runner = Thread.currentThread();
            r.cpu.msr |= org.boxtheta.javapower.core.Msr.LE;
            d.init(features, 8);
            r.cpu.runner = null;
            return new M(e, t, r, d);
        }

        Virtqueue q() {
            return e.queue(0);
        }
    }

    /**
     * A legacy driver of the transitional device in {@code slot} (I/O BAR at port 0x1000 + 0x100 *
     * slot), with big-endian rings (the byte order after a machine reset).
     */
    static final class Legacy {
        final PhysicalMemory mem;
        final Driver d;
        final long io;

        Legacy(Rig r, int slot) {
            mem = r.mem;
            d = new Driver(r);
            int port = 0x1000 + 0x100 * slot;
            PciTest.put(r, slot, 0x10, 4, port);
            PciTest.put(r, slot, 4, 2, PciDevice.COMMAND_IO | PciDevice.COMMAND_MASTER);
            io = Phb.IO_WIN + port;
        }

        void status(int v) {
            d.wr(io + VirtioPciDevice.L_STATUS, 1, v);
        }

        int status() {
            return (int) d.rd(io + VirtioPciDevice.L_STATUS, 1);
        }

        void features(long f) {
            d.wr(io + VirtioPciDevice.L_GUEST_FEATURES, 4, f);
        }

        void pfn(long v) {
            d.wr(io + VirtioPciDevice.L_QUEUE_PFN, 4, v);
        }

        long pfn() {
            return d.rd(io + VirtioPciDevice.L_QUEUE_PFN, 4);
        }

        void kick(int q) {
            d.wr(io + VirtioPciDevice.L_QUEUE_NOTIFY, 2, q);
        }

        int isr() {
            return (int) d.rd(io + VirtioPciDevice.L_ISR, 1);
        }

        static long avail(long pa, int size) {
            return pa + 16L * size;
        }

        static long used(long pa, int size) {
            return (avail(pa, size) + 6 + 2L * size + 4095) & ~4095L;
        }

        void desc(long table, int i, long addr, int len, int flags, int next) {
            long a = table + 16L * i;
            mem.write64be(a, addr);
            mem.write32be(a + 8, len);
            mem.write16be(a + 12, flags);
            mem.write16be(a + 14, next);
        }

        void offer(long pa, int size, int head) {
            long av = avail(pa, size);
            int idx = mem.read16be(av + 2);
            mem.write16be(av + 4 + 2L * (idx % size), head);
            mem.write16be(av + 2, idx + 1);
        }

        int usedIdx(long pa, int size) {
            return mem.read16be(used(pa, size) + 2);
        }

        /** Status 3, {@code features}, then the rings of a queue of {@code size} cleared (what is in RAM) and placed at {@code pa}. */
        void start(long pa, int size, long features) {
            status(3);
            features(features);
            long n = used(pa, size) + 6 + 8L * size - pa;
            if (pa < mem.size()) {
                mem.fill(pa, Math.min(n, mem.size() - pa), (byte) 0);
            }
            pfn(pa >>> 12);
        }
    }

    /**
     * Modern interface: a ring that starts in RAM and runs past its end, or runs past 2^64, cannot
     * be mapped and breaks the device when the queue is enabled. The queue still reads as
     * enabled. With VERSION_1 the status shows DEVICE_NEEDS_RESET (until the driver writes the
     * status again) and, after DRIVER_OK, the driver gets a configuration interrupt with both ISR
     * bits; without VERSION_1 nothing shows. Kicks are ignored until a reset.
     */
    @Test
    void modernRingsQemuCannotMapBreakTheDeviceWhenEnabled() {
        long[][] cases = {
            {RAM - 64, AVAIL, USED}, // the 128-byte descriptor table
            {DESC, RAM - 10, USED}, // the 20-byte available ring
            {DESC, AVAIL, RAM - 32}, // the 68-byte used ring
            {-64, AVAIL, USED}, // the descriptor table past the top of the address space
        };
        for (long[] c : cases) {
            for (boolean v1 : new boolean[] {true, false}) {
                for (boolean okFirst : new boolean[] {false, true}) {
                    String what = String.format("rings 0x%x 0x%x 0x%x, %s, DRIVER_OK %s", c[0], c[1], c[2],
                            v1 ? "VERSION_1" : "no VERSION_1", okFirst ? "first" : "last");
                    Echo e = new Echo();
                    VirtioPciDevice t = new VirtioPciDevice(e);
                    Rig r = rigWith(t);
                    Driver d = new Driver(r);
                    d.enableBar(0);
                    int gen = d.generation();
                    d.initAt(v1 ? f(32) : 0, 8, c[0], c[1], c[2], okFirst);
                    assertTrue(t.isBroken(), what);
                    assertEquals(1, d.rd(COMMON + 0x1c, 2), what + ": the queue reads as enabled");
                    assertEquals(c[0], d.rd(COMMON + 0x20, 8), what);
                    boolean shows = v1 && okFirst;
                    // DRIVER_OK written after the error clears DEVICE_NEEDS_RESET, as in QEMU.
                    assertEquals(shows ? 0x4f : 0x0f, d.status(), what);
                    assertEquals(shows ? gen + 1 : gen, d.generation(), what);
                    assertEquals(shows, t.irqLevel(), what);
                    assertEquals(shows ? 3 : 0, d.rd(ISR, 1), what);
                    int n = notifies(e);
                    d.kick(0);
                    assertEquals(n, notifies(e), what + ": the kick is ignored");
                    assertFalse(e.queue(0).isReady(), what);
                    assertNull(e.queue(0).pop(), what);
                    assertFalse(e.queue(0).hasAvailable(), what);
                    // A reset mends it.
                    d.init(f(32), 8);
                    assertFalse(t.isBroken(), what);
                    d.desc(DESC, 0, BUF, 4, 0, 0);
                    d.offer(0, 8);
                    d.kick(0);
                    assertEquals(1, d.usedIdx(), what);
                }
            }
        }
    }

    /**
     * Rings may end exactly at the end of RAM. EVENT_IDX lengthens the available and used rings
     * by their event field, and QEMU maps the rings again at every feature write while EVENT_IDX
     * is in the driver's features, so the field running past the end of RAM breaks the device
     * at the enable, or at the feature write after it.
     */
    @Test
    void eventIndexFieldsLengthenTheRings() {
        long event = f(32, VirtioDevice.F_EVENT_IDX);
        long[][] cases = {{DESC, RAM - 20, USED}, {DESC, AVAIL, RAM - 68}, {RAM - 128, AVAIL, USED}};
        for (int i = 0; i < cases.length; i++) {
            long[] c = cases[i];
            boolean hasEvent = i < 2;
            for (long feats : new long[] {f(32), event}) {
                Echo e = new Echo();
                VirtioPciDevice t = new VirtioPciDevice(e);
                Rig r = rigWith(t);
                Driver d = new Driver(r);
                d.enableBar(0);
                d.initAt(feats, 8, c[0], c[1], c[2], false);
                assertEquals(feats == event && hasEvent, t.isBroken(), i + " " + Long.toHexString(feats));
            }
            Echo e = new Echo();
            VirtioPciDevice t = new VirtioPciDevice(e);
            Rig r = rigWith(t);
            Driver d = new Driver(r);
            d.enableBar(0);
            d.status(3);
            d.wr(COMMON + 0x16, 2, 0);
            d.wr(COMMON + 0x18, 2, 8);
            d.wr(COMMON + 0x20, 8, c[0]);
            d.wr(COMMON + 0x28, 8, c[1]);
            d.wr(COMMON + 0x30, 8, c[2]);
            d.wr(COMMON + 0x1c, 2, 1);
            assertFalse(t.isBroken());
            // The low word (EVENT_IDX) breaks it without VERSION_1; the high word (VERSION_1)
            // maps the rings again, and shows the error.
            d.setFeatures(event);
            assertEquals(hasEvent, t.isBroken(), "" + i);
            assertEquals(hasEvent ? 3 | NEEDS_RESET : 3, d.status(), "" + i);
        }
    }

    /**
     * Legacy interface: rings that QEMU cannot map break the device when the page frame number
     * is written; without VERSION_1 nothing shows, and the page frame number reads back. Moving
     * the rings into RAM, or writing the status, does not mend the device; a status of 0, a page
     * frame number of 0 and a machine reset do. A 1024-entry queue is needed: the rings of
     * smaller ones never cross a page boundary, so each lies wholly in or wholly outside RAM.
     */
    @Test
    void legacyRingsQemuCannotMapBreakTheDeviceWhenProgrammed() {
        Echo e = new Echo(1, 1024, 8);
        VirtioPciDevice t = new VirtioPciDevice(e);
        Rig r = rigWith(t);
        Legacy l = new Legacy(r, 0);
        long pa = 0x100000;
        for (int how = 0; how < 3; how++) {
            // The 16 KiB descriptor table in the last two pages of RAM.
            l.status(3);
            l.features(0);
            l.pfn((RAM >>> 12) - 2);
            assertTrue(t.isBroken());
            assertEquals((RAM >>> 12) - 2, l.pfn());
            assertEquals(3, l.status());
            assertEquals(0, l.isr());
            assertFalse(t.irqLevel());
            l.start(pa, 1024, 0);
            l.desc(pa, 0, BUF, 4, 0, 0);
            l.offer(pa, 1024, 0);
            l.status(7);
            int n = notifies(e);
            l.kick(0);
            assertEquals(n, notifies(e));
            assertEquals(0, l.usedIdx(pa, 1024));
            assertTrue(t.isBroken());
            if (how == 0) {
                l.status(0);
            } else if (how == 1) {
                l.pfn(0);
            } else {
                r.m.reset();
                l = new Legacy(r, 0);
            }
            assertFalse(t.isBroken(), "reset " + how);
            l.start(pa, 1024, 0);
            l.desc(pa, 0, BUF, 4, 0, 0);
            l.offer(pa, 1024, 0);
            l.status(7);
            l.kick(0);
            assertEquals(1, l.usedIdx(pa, 1024), "reset " + how);
            assertEquals(1, l.isr(), "reset " + how);
        }
    }

    /**
     * Modern interface: a ring wholly outside RAM is accepted. Its reads give 0 and its writes
     * are dropped, in all four ring operations and in the EVENT_IDX fields: with the used ring
     * outside RAM requests are served and their completions lost (the driver is still
     * interrupted); with the available ring outside nothing is ever available; a descriptor table
     * outside RAM reads as zero-length buffers, which break the device when popped.
     */
    @Test
    void modernRingsWhollyOutsideRamReadZeroAndDropWrites() {
        long far = RAM + 0x10_0000;
        for (boolean event : new boolean[] {false, true}) {
            long feats = event ? f(32, VirtioDevice.F_EVENT_IDX) : f(32);
            String what = event ? "EVENT_IDX" : "no EVENT_IDX";
            // The used ring outside RAM.
            M m = M.of(feats, false);
            m.d.initAt(feats, 8, DESC, AVAIL, far, false);
            assertFalse(m.t.isBroken(), what);
            m.d.desc(DESC, 0, BUF, 4, NEXT, 1);
            m.d.desc(DESC, 1, BUF + 0x100, 4, WRITE, 0);
            m.d.offer(0, 8);
            assertTrue(m.q().hasAvailable(), what);
            m.q().setNotifications(false);
            m.q().setNotifications(true);
            VirtqueueRequest req = m.q().pop();
            assertTrue(req != null, what);
            assertEquals(4, req.write(0, new byte[] {1, 2, 3, 4}, 0, 4));
            assertTrue(req.complete(4), what);
            assertArrayEquals(new byte[] {1, 2, 3, 4}, m.r.readBytes(BUF + 0x100, 4));
            assertEquals(1, m.d.rd(ISR, 1), what + ": used_event or the flags in RAM ask for the interrupt");
            assertNull(m.q().pop(), what);
            assertFalse(m.q().hasAvailable(), what);
            assertFalse(m.t.isBroken(), what);
            assertEquals(15, m.d.status(), what);
            // The available ring outside RAM: its index reads 0.
            m = M.of(feats, true);
            m.d.initAt(feats, 8, DESC, far, USED, false);
            int n = notifies(m.e);
            m.d.kick(0);
            assertEquals(n + 1, notifies(m.e), what + ": kicks reach the device");
            assertFalse(m.q().hasAvailable(), what);
            assertNull(m.q().pop(), what);
            m.q().setNotifications(false);
            assertEquals(event ? 0 : Virtqueue.USED_F_NO_NOTIFY, m.r.mem.read16le(USED), what);
            m.q().setNotifications(true);
            assertEquals(0, m.r.mem.read16le(USED), what);
            assertFalse(m.t.isBroken(), what);
            // The descriptor table outside RAM: a zero-length buffer when popped.
            m = M.of(feats, false);
            m.d.initAt(feats, 8, far, AVAIL, USED, false);
            assertFalse(m.t.isBroken(), what);
            m.d.offer(0, 8);
            assertTrue(m.q().hasAvailable(), what);
            assertNull(m.q().pop(), what);
            assertTrue(m.t.isBroken(), what);
            assertEquals(15 | NEEDS_RESET, m.d.status(), what);
            // All three outside RAM.
            m = M.of(feats, true);
            m.d.initAt(feats, 8, far, far + 0x1000, far + 0x2000, false);
            n = notifies(m.e);
            m.d.kick(0);
            assertEquals(n + 1, notifies(m.e), what);
            assertFalse(m.q().hasAvailable(), what);
            m.q().setNotifications(false);
            m.q().setNotifications(true);
            assertNull(m.q().pop(), what);
            assertFalse(m.t.isBroken(), what);
            assertEquals(0, m.d.rd(ISR, 1), what);
        }
    }

    /**
     * Legacy interface: rings programmed beyond RAM, even before any status, are accepted and
     * kicks reach the device. A legacy driver may move the rings of a queue in use, and as in
     * QEMU the indices go on: a request popped from rings in RAM and completed after they moved
     * outside RAM is lost, and the driver interrupted (used_event reads 0); moved back, the next
     * request is used at the next index.
     */
    @Test
    void legacyRingsWhollyOutsideRamReadZeroAndDropWrites() {
        for (boolean event : new boolean[] {false, true}) {
            String what = event ? "EVENT_IDX" : "no EVENT_IDX";
            Echo e = new Echo(1, 1024, 8);
            e.autoServe = false;
            VirtioPciDevice t = new VirtioPciDevice(e);
            Rig r = rigWith(t);
            Legacy l = new Legacy(r, 0);
            int size = 1024;
            long pa = 0x100000;
            long beyond = (RAM >>> 12) + 0x100;
            l.pfn(beyond);
            assertFalse(t.isBroken(), what);
            assertEquals(0, l.status(), what);
            l.status(3);
            l.features(event ? f(VirtioDevice.F_EVENT_IDX) : 0);
            l.status(7);
            int n = notifies(e);
            l.kick(0);
            assertEquals(n + 1, notifies(e), what);
            Virtqueue q = e.queue(0);
            assertFalse(q.hasAvailable(), what);
            assertNull(q.pop(), what);
            q.setNotifications(false);
            q.setNotifications(true);
            assertFalse(t.isBroken(), what);
            // Into RAM; pop; out of RAM; complete.
            l.start(pa, size, event ? f(VirtioDevice.F_EVENT_IDX) : 0);
            l.status(7);
            l.desc(pa, 0, BUF + 0x100, 4, WRITE, 0);
            l.offer(pa, size, 0);
            VirtqueueRequest req = q.pop();
            assertTrue(req != null, what);
            long availEvent = Legacy.used(pa, size) + 4 + 8L * size;
            assertEquals(event ? 1 : 0, r.mem.read16be(availEvent), what);
            l.pfn(beyond);
            assertFalse(t.isBroken(), what);
            assertTrue(req.complete(0), what);
            assertEquals(0, l.usedIdx(pa, size), what + ": nothing reached the old rings");
            assertEquals(1, l.isr(), what);
            q.setNotifications(false);
            q.setNotifications(true);
            // The available index now reads 0, one behind the device's.
            assertTrue(q.hasAvailable(), what);
            assertFalse(t.isBroken(), what);
            // Back into RAM: the indices went on.
            l.pfn(pa >>> 12);
            l.desc(pa, 1, BUF + 0x100, 4, WRITE, 0);
            l.offer(pa, size, 1);
            req = q.pop();
            assertEquals(1, req.head(), what);
            assertTrue(req.complete(0), what);
            assertEquals(2, l.usedIdx(pa, size), what);
            assertFalse(t.isBroken(), what);
            // Out again, the available index reads 0, two behind; a pop takes the head there
            // (QEMU's pop does not check the index), a zero-length descriptor of the table
            // outside RAM, which breaks the device.
            l.pfn(beyond);
            assertNull(q.pop(), what);
            assertTrue(t.isBroken(), what);
        }
    }

    /**
     * The entropy device with its descriptor table and available ring in the last page of RAM
     * and its used ring just past it (the legacy layout of an 8-entry queue): the buffer is
     * filled, the completion lost and the driver interrupted; nothing breaks. A kick before
     * DRIVER_OK does nothing, as QEMU's device waits for DRIVER_OK.
     */
    @Test
    void legacyEntropyDeviceWithItsUsedRingPastTheEndOfRam() {
        VirtioRng rng = new VirtioRng(new Random(3));
        VirtioPciDevice t = new VirtioPciDevice(rng);
        Rig r = rigWith(t);
        Legacy l = new Legacy(r, 0);
        long pa = RAM - 0x1000;
        assertEquals(RAM, Legacy.used(pa, 8));
        l.start(pa, 8, 0);
        l.desc(pa, 0, BUF, 16, WRITE, 0);
        l.offer(pa, 8, 0);
        l.kick(0);
        assertArrayEquals(new byte[16], r.readBytes(BUF, 16));
        l.status(7);
        byte[] want = new byte[16];
        new Random(3).nextBytes(want);
        assertArrayEquals(want, r.readBytes(BUF, 16));
        assertEquals(1, l.isr());
        assertFalse(t.isBroken());
        assertEquals(16, rng.bytesServed());
        // Kicked again: the request is not served twice.
        l.kick(0);
        assertEquals(16, rng.bytesServed());
    }

    /**
     * Buffers outside RAM go through QEMU's bounce buffer: they read as zeros and take no
     * writes, and up to 4096 bytes of them, for the whole machine, may be held by requests in
     * flight; a request that needs more breaks its device. A request of more than 1024 pieces
     * (QEMU's VIRTQUEUE_MAX_SIZE) breaks it too.
     */
    @Test
    void buffersOutsideRamUseTheMachinesBounceBuffer() {
        // A readable and a writable buffer outside RAM.
        M m = M.of(f(32), false);
        m.d.desc(DESC, 0, FAR, 16, NEXT, 1);
        m.d.desc(DESC, 1, FAR + 0x1000, 16, WRITE, 0);
        m.d.offer(0, 8);
        VirtqueueRequest a = m.q().pop();
        byte[] b = new byte[16];
        java.util.Arrays.fill(b, (byte) 9);
        assertEquals(16, a.read(0, b, 0, 16));
        assertArrayEquals(new byte[16], b);
        assertEquals(16, a.write(0, b, 0, 16));
        assertTrue(a.complete(16));
        assertArrayEquals(new int[] {0, 16}, m.d.used(0, 8));
        assertFalse(m.t.isBroken());
        // Sizes: 4096 bytes outside RAM fit, 4097 do not, alone, after 16 bytes of RAM, in two
        // buffers.
        long[][][] chains = {
            {{FAR, 4096}}, {{FAR, 4097}},
            {{RAM - 16, 16 + 4096}}, {{RAM - 16, 16 + 4097}},
            {{FAR, 2048}, {FAR + 0x2000, 2048}}, {{FAR, 2048}, {FAR + 0x2000, 2049}},
        };
        for (long[][] chain : chains) {
            long total = 0;
            for (long[] s : chain) {
                total += s[0] == FAR || s[0] == FAR + 0x2000 ? s[1] : s[1] - 16;
            }
            String what = java.util.Arrays.deepToString(chain);
            m = M.of(f(32), false);
            for (int i = 0; i < chain.length; i++) {
                m.d.desc(DESC, i, chain[i][0], (int) chain[i][1], WRITE | (i + 1 < chain.length ? NEXT : 0), i + 1);
            }
            m.d.offer(0, 8);
            VirtqueueRequest req = m.q().pop();
            assertEquals(total > 4096, m.t.isBroken(), what);
            if (req != null) {
                byte[] ones = new byte[(int) req.writableLength()];
                java.util.Arrays.fill(ones, (byte) 1);
                assertEquals(ones.length, req.write(0, ones, 0, ones.length), what);
                assertTrue(req.complete(ones.length), what);
                if (chain[0][0] == RAM - 16) {
                    byte[] in = new byte[16];
                    java.util.Arrays.fill(in, (byte) 1);
                    assertArrayEquals(in, m.r.readBytes(RAM - 16, 16), what + ": the part in RAM is written");
                }
            }
        }
        // Held until the request is completed.
        m = M.of(f(32), false);
        m.d.desc(DESC, 0, FAR, 4096, WRITE, 0);
        m.d.desc(DESC, 1, FAR, 4096, WRITE, 0);
        m.d.offer(0, 8);
        m.d.offer(1, 8);
        a = m.q().pop();
        assertTrue(a.complete(0));
        assertTrue(m.q().pop().complete(0));
        assertFalse(m.t.isBroken());
        m.d.desc(DESC, 2, FAR, 4096, WRITE, 0);
        m.d.desc(DESC, 3, FAR, 1, WRITE, 0);
        m.d.offer(2, 8);
        m.d.offer(3, 8);
        assertTrue(m.q().pop() != null);
        assertNull(m.q().pop());
        assertTrue(m.t.isBroken());
        // Shared by the machine's devices, modern and legacy; given back at a reset.
        Echo e1 = new Echo();
        e1.autoServe = false;
        Echo e2 = new Echo(1, 1024, 8);
        e2.autoServe = false;
        VirtioPciDevice t1 = new VirtioPciDevice(e1);
        VirtioPciDevice t2 = new VirtioPciDevice(e2);
        Rig r = rigWith(t1, t2);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.init(f(32), 8);
        Legacy l = new Legacy(r, 1);
        long pa = 0x110000;
        l.start(pa, 1024, 0);
        l.status(7);
        d.desc(DESC, 0, FAR, 4000, WRITE, 0);
        d.offer(0, 8);
        VirtqueueRequest held = e1.queue(0).pop();
        assertTrue(held != null);
        l.desc(pa, 0, FAR, 97, WRITE, 0);
        l.offer(pa, 1024, 0);
        assertNull(e2.queue(0).pop());
        assertTrue(t2.isBroken());
        assertFalse(t1.isBroken());
        d.status(0);
        assertFalse(held.complete(0));
        l.status(0);
        l.start(pa, 1024, 0);
        l.status(7);
        l.desc(pa, 0, FAR, 4096, WRITE, 0);
        l.offer(pa, 1024, 0);
        assertTrue(e2.queue(0).pop().complete(0));
        assertFalse(t2.isBroken());
        // More than 1024 pieces, in an indirect table.
        for (int pieces : new int[] {1024, 1025}) {
            m = M.of(f(32, VirtioDevice.F_INDIRECT_DESC), false);
            long table = BUF + 0x10000;
            for (int i = 0; i < pieces; i++) {
                m.d.desc(table, i, BUF, 1, i + 1 < pieces ? NEXT : 0, i + 1);
            }
            m.d.desc(DESC, 0, table, 16 * pieces, INDIRECT, 0);
            m.d.offer(0, 8);
            VirtqueueRequest req = m.q().pop();
            assertEquals(pieces > 1024, m.t.isBroken(), pieces + " pieces");
            assertEquals(pieces > 1024, req == null);
        }
    }

    interface Breaker {
        void apply(M m);
    }

    /**
     * Every other way QEMU calls {@code virtio_error}: a malformed request (found when it is
     * popped), a {@code queue_enable} write other than 1, a queue size beyond the maximum, the
     * device's own error. Each breaks the device; with VERSION_1 the status shows
     * DEVICE_NEEDS_RESET and the driver gets a configuration interrupt (DRIVER_OK is set here);
     * without it nothing shows. The device then ignores kicks, and writing the status does not
     * mend it.
     */
    @Test
    void malformedRequestsAndOtherErrorsBreakTheDevice() {
        java.util.Map<String, Breaker> cases = new java.util.LinkedHashMap<>();
        cases.put("descriptor loop", m -> {
            m.d.desc(DESC, 0, BUF, 2, NEXT, 1);
            m.d.desc(DESC, 1, BUF, 2, NEXT, 0);
            m.d.offer(0, 8);
            m.d.kick(0);
        });
        cases.put("next index beyond the table", m -> {
            m.d.desc(DESC, 0, BUF, 2, NEXT, 8);
            m.d.offer(0, 8);
            m.d.kick(0);
        });
        cases.put("head beyond the table", m -> {
            m.d.offer(8, 8);
            m.d.kick(0);
        });
        cases.put("a pop with all 8 entries in flight", m -> {
            m.e.autoServe = false;
            for (int i = 0; i < 8; i++) {
                m.d.desc(DESC, i, BUF, 4, 0, 0);
                m.d.offer(i, 8);
            }
            for (int i = 0; i < 8; i++) {
                assertTrue(m.q().pop() != null);
            }
            m.d.offer(0, 8);
            assertNull(m.q().pop());
            m.e.autoServe = true;
        });
        cases.put("zero-length buffer", m -> {
            m.d.desc(DESC, 0, BUF, 0, WRITE, 0);
            m.d.offer(0, 8);
            m.d.kick(0);
        });
        cases.put("readable buffer after a writable one", m -> {
            m.d.desc(DESC, 0, BUF, 2, WRITE | NEXT, 1);
            m.d.desc(DESC, 1, BUF, 2, 0, 0);
            m.d.offer(0, 8);
            m.d.kick(0);
        });
        for (int len : new int[] {0, 24}) {
            cases.put("indirect table of " + len + " bytes", m -> {
                m.d.desc(DESC, 0, BUF + 0x1000, len, INDIRECT, 0);
                m.d.offer(0, 8);
                m.d.kick(0);
            });
        }
        cases.put("indirect table across the end of RAM", m -> {
            m.d.desc(DESC, 0, RAM - 16, 32, INDIRECT, 0);
            m.d.offer(0, 8);
            m.d.kick(0);
        });
        cases.put("indirect table outside RAM (zero-length buffers)", m -> {
            m.d.desc(DESC, 0, FAR, 32, INDIRECT, 0);
            m.d.offer(0, 8);
            m.d.kick(0);
        });
        cases.put("queue_enable written with 0", m -> m.d.wr(COMMON + 0x1c, 2, 0));
        cases.put("queue size 16 beyond the maximum 8", m -> {
            m.d.wr(COMMON + 0x16, 2, 1);
            m.d.wr(COMMON + 0x18, 2, 16);
        });
        cases.put("the device's own error", m -> m.e.needsReset());
        for (java.util.Map.Entry<String, Breaker> c : cases.entrySet()) {
            for (boolean v1 : new boolean[] {true, false}) {
                String what = c.getKey() + (v1 ? ", VERSION_1" : ", no VERSION_1");
                M m = M.of(v1 ? f(32, VirtioDevice.F_INDIRECT_DESC) : f(VirtioDevice.F_INDIRECT_DESC), true);
                int gen = m.d.generation();
                c.getValue().apply(m);
                assertTrue(m.t.isBroken(), what);
                assertEquals(v1 ? 15 | NEEDS_RESET : 15, m.d.status(), what);
                assertEquals(v1 ? gen + 1 : gen, m.d.generation(), what);
                assertEquals(v1, m.t.irqLevel(), what);
                assertEquals(v1 ? 3 : 0, m.d.rd(ISR, 1), what);
                assertEquals(0, m.d.usedIdx(), what);
                m.d.status(15);
                assertTrue(m.t.isBroken(), what);
                assertEquals(15, m.d.status(), what + ": the driver's status write clears DEVICE_NEEDS_RESET");
                m.d.desc(DESC, 5, BUF, 4, 0, 0);
                m.r.mem.write16le(AVAIL + 2, 0);
                m.d.offer(5, 8);
                int n = notifies(m.e);
                m.d.kick(0);
                assertEquals(n, notifies(m.e), what);
                assertEquals(0, m.d.usedIdx(), what);
                assertFalse(m.t.irqLevel(), what);
                m.d.init(f(32), 8);
                assertFalse(m.t.isBroken(), what);
            }
        }
        // The legacy interface has no VERSION_1: nothing shows.
        for (String name : new String[] {"descriptor loop", "zero-length buffer", "the device's own error"}) {
            Echo e = new Echo(1, 1024, 8);
            VirtioPciDevice t = new VirtioPciDevice(e);
            Rig r = rigWith(t);
            Legacy l = new Legacy(r, 0);
            long pa = 0x100000;
            l.start(pa, 1024, 0);
            l.status(7);
            switch (name) {
                case "descriptor loop" -> {
                    l.desc(pa, 0, BUF, 2, NEXT, 1);
                    l.desc(pa, 1, BUF, 2, NEXT, 0);
                    l.offer(pa, 1024, 0);
                    l.kick(0);
                }
                case "zero-length buffer" -> {
                    l.desc(pa, 0, BUF, 0, WRITE, 0);
                    l.offer(pa, 1024, 0);
                    l.kick(0);
                }
                default -> e.needsReset();
            }
            assertTrue(t.isBroken(), name);
            assertEquals(7, l.status(), name);
            assertEquals(0, l.isr(), name);
            assertFalse(t.irqLevel(), name);
            l.status(3);
            l.status(7);
            assertTrue(t.isBroken(), name);
            l.status(0);
            assertFalse(t.isBroken(), name);
        }
    }

    /**
     * What QEMU accepts: only the head of a chain may refer to an indirect table, whose NEXT and
     * WRITE flags are ignored; an INDIRECT flag in an indirect table, or on a descriptor that
     * another chains to, is ignored and the descriptor is a plain buffer.
     */
    @Test
    void indirectTablesAsQemuReadsThem() {
        long table = BUF + 0x1000;
        M m = M.of(f(32, VirtioDevice.F_INDIRECT_DESC), false);
        m.d.desc(table, 0, BUF, 16, WRITE | NEXT, 1);
        m.d.desc(table, 1, BUF + 0x10, 16, WRITE, 0);
        m.d.desc(DESC, 0, table, 32, INDIRECT | NEXT | WRITE, 7);
        m.d.offer(0, 8);
        VirtqueueRequest r = m.q().pop();
        assertEquals(32, r.writableLength());
        assertEquals(0, r.readableLength());
        // An indirect descriptor in the table.
        m.d.desc(table, 1, table + 0x100, 32, INDIRECT | WRITE, 0);
        m.d.desc(DESC, 1, table, 32, INDIRECT, 0);
        m.d.offer(1, 8);
        assertEquals(48, m.q().pop().writableLength());
        // An indirect descriptor chained to.
        m.d.desc(DESC, 2, BUF, 16, WRITE | NEXT, 3);
        m.d.desc(DESC, 3, table, 16, INDIRECT | WRITE, 0);
        m.d.offer(2, 8);
        assertEquals(32, m.q().pop().writableLength());
        assertFalse(m.t.isBroken());
    }

    /**
     * A broken device: requests popped before it broke can no longer be used and their
     * completion is dropped; configuration changes set the ISR bit without an interrupt; a
     * driver writing DEVICE_NEEDS_RESET itself breaks nothing. A status of 0 and a machine reset
     * mend it.
     */
    @Test
    void aBrokenDeviceStaysBrokenUntilReset() {
        M m = M.of(f(32), false);
        m.d.desc(DESC, 0, BUF, 4, WRITE, 0);
        m.d.offer(0, 8);
        VirtqueueRequest held = m.q().pop();
        m.e.needsReset();
        assertEquals(3, m.d.rd(ISR, 1));
        assertFalse(held.isCurrent());
        assertEquals(-1, held.write(0, new byte[4], 0, 4));
        assertFalse(held.complete(4));
        assertEquals(0, m.d.usedIdx());
        int gen = m.d.generation();
        m.e.configChanged();
        assertEquals(gen + 1, m.d.generation());
        assertFalse(m.t.irqLevel());
        assertEquals(VirtioPciDevice.ISR_CONFIG, m.d.rd(ISR, 1));
        m.q().setNotifications(false);
        assertEquals(Virtqueue.USED_F_NO_NOTIFY, m.r.mem.read16le(USED), "QEMU still writes the hint");
        m.r.m.reset();
        assertFalse(m.t.isBroken());
        // DEVICE_NEEDS_RESET written by the driver.
        m = M.of(f(32), true);
        m.d.status(15 | NEEDS_RESET);
        assertEquals(15 | NEEDS_RESET, m.d.status());
        assertFalse(m.t.isBroken());
        m.d.desc(DESC, 0, BUF, 4, 0, 0);
        m.d.offer(0, 8);
        m.d.kick(0);
        assertEquals(1, m.d.usedIdx());
    }

    /**
     * The entropy device as QEMU's: it serves after DRIVER_OK only, and asks for the writable
     * bytes of the available requests first: requests with none (readable buffers only, a
     * zero-length buffer, a descriptor table or indirect table outside RAM, which read as zeros)
     * are not popped and break nothing, until a later request has writable bytes; buffers are
     * filled whole.
     */
    @Test
    void entropyDeviceServesAsQemus() {
        // Legacy: kicks before DRIVER_OK do nothing.
        VirtioRng rng = new VirtioRng(new Random(4));
        VirtioPciDevice t = new VirtioPciDevice(rng);
        Rig r = rigWith(t);
        Legacy l = new Legacy(r, 0);
        long pa = 0x100000;
        l.pfn(pa >>> 12);
        r.mem.fill(pa, 0x2000, (byte) 0);
        l.desc(pa, 0, BUF, 16, WRITE, 0);
        l.offer(pa, 8, 0);
        l.kick(0);
        l.status(3);
        l.kick(0);
        assertEquals(0, rng.bytesServed());
        l.status(7);
        assertEquals(16, rng.bytesServed());
        assertEquals(1, l.usedIdx(pa, 8));
        // Modern: requests without writable bytes wait.
        rng = new VirtioRng(new Random(5));
        t = new VirtioPciDevice(rng);
        r = rigWith(t);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.init(f(32, VirtioDevice.F_INDIRECT_DESC), 8);
        d.desc(DESC, 0, BUF, 16, 0, 0);
        d.offer(0, 8);
        d.kick(0);
        assertEquals(0, d.usedIdx());
        assertTrue(rng.queue(0).hasAvailable());
        d.desc(DESC, 1, BUF + 0x100, 16, WRITE, 0);
        d.offer(1, 8);
        d.kick(0);
        assertEquals(2, d.usedIdx());
        assertArrayEquals(new int[] {0, 0}, d.used(0, 8));
        assertArrayEquals(new int[] {1, 16}, d.used(1, 8));
        for (Breaker none : new Breaker[] {
            m -> m.d.desc(DESC, 2, BUF, 0, WRITE, 0),
            m -> m.d.desc(DESC, 2, FAR, 64, INDIRECT, 0),
        }) {
            M m = new M(null, t, r, d);
            none.apply(m);
            int before = d.usedIdx();
            d.offer(2, 8);
            d.kick(0);
            assertEquals(before, d.usedIdx());
            assertFalse(t.isBroken());
            d.init(f(32, VirtioDevice.F_INDIRECT_DESC), 8);
        }
        // A descriptor table outside RAM.
        d.initAt(f(32), 8, FAR, AVAIL, USED, false);
        d.offer(0, 8);
        d.kick(0);
        assertFalse(t.isBroken());
        assertEquals(0, d.usedIdx());
        // A round hands out at most 64 KiB, in one piece from the random source.
        long served = rng.bytesServed();
        d.init(f(32), 8);
        d.desc(DESC, 0, BUF, 100000, WRITE, 0);
        d.offer(0, 8);
        d.kick(0);
        assertArrayEquals(new int[] {0, 65536}, d.used(0, 8));
        assertEquals(served + 65536, rng.bytesServed());
        Random same = new Random(5);
        same.nextBytes(new byte[16]);
        byte[] want = new byte[65536];
        same.nextBytes(want);
        assertArrayEquals(want, r.readBytes(BUF, 65536));
        assertArrayEquals(new byte[16], r.readBytes(BUF + 65536, 16));
    }

    /**
     * QEMU's entropy device in rounds of at most 64 KiB (qtest runs on QEMU 11.1 gave these
     * lengths): requests of 100000, 65537, 40000 + 40000, 16 + 100000 + 16, and one request of
     * two buffers of 40000; and a legacy request of 100000.
     */
    @Test
    void entropyRoundsAreQemusSixtyFourKiB() {
        int[][] requests = {{100000}, {65537}, {65536}, {40000, 40000}, {16, 100000, 16}};
        int[][] lengths = {{65536}, {65536}, {65536}, {40000, 25536}, {16, 65520, 16}};
        for (int c = 0; c < requests.length; c++) {
            VirtioRng rng = new VirtioRng(new Random(6));
            VirtioPciDevice t = new VirtioPciDevice(rng);
            Rig r = rigWith(t);
            Driver d = new Driver(r);
            d.enableBar(0);
            d.init(f(32), 8);
            for (int i = 0; i < requests[c].length; i++) {
                d.desc(DESC, i, 0x400000 + 0x40000L * i, requests[c][i], WRITE, 0);
                d.offer(i, 8);
            }
            d.kick(0);
            String what = java.util.Arrays.toString(requests[c]);
            assertEquals(lengths[c].length, d.usedIdx(), what);
            for (int i = 0; i < lengths[c].length; i++) {
                assertArrayEquals(new int[] {i, lengths[c][i]}, d.used(i, 8), what);
            }
        }
        // One request of two buffers.
        VirtioRng rng = new VirtioRng(new Random(6));
        Rig r = rigWith(new VirtioPciDevice(rng));
        Driver d = new Driver(r);
        d.enableBar(0);
        d.init(f(32), 8);
        d.desc(DESC, 0, 0x400000, 40000, WRITE | NEXT, 1);
        d.desc(DESC, 1, 0x440000, 40000, WRITE, 0);
        d.offer(0, 8);
        d.kick(0);
        assertArrayEquals(new int[] {0, 65536}, d.used(0, 8));
        byte[] want = new byte[65536];
        new Random(6).nextBytes(want);
        assertArrayEquals(java.util.Arrays.copyOf(want, 40000), r.readBytes(0x400000, 40000));
        assertArrayEquals(java.util.Arrays.copyOfRange(want, 40000, 65536), r.readBytes(0x440000, 25536));
        // Legacy.
        rng = new VirtioRng(new Random(6));
        r = rigWith(new VirtioPciDevice(rng));
        Legacy l = new Legacy(r, 0);
        long pa = 0x100000;
        l.start(pa, 8, 0);
        l.desc(pa, 0, 0x400000, 100000, WRITE, 0);
        l.offer(pa, 8, 0);
        l.status(7);
        assertEquals(1, l.usedIdx(pa, 8));
        assertEquals(65536, r.mem.read32be(Legacy.used(pa, 8) + 8));
        assertEquals(65536, rng.bytesServed());
    }

    /**
     * QEMU's entropy device processes the queue at every status write, a broken device's too
     * (its walk of the available requests has no broken check): a request offered without a
     * kick is served when the driver writes the status again; on a device broken by a loop the
     * walk meets the loop again (both ISR bits, the generation advances, and the written status
     * stands, without DEVICE_NEEDS_RESET); on one broken by a zero-length buffer the walk finds
     * bytes, the pop finds the device broken, and the round's notification sets ISR bit 0. The
     * available index running ahead by more than the queue size is that walk's error. All as
     * qtest runs on QEMU 11.1 showed.
     */
    @Test
    @org.junit.jupiter.api.Timeout(value = 60, threadMode = org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD)
    void entropyDeviceProcessesAtEveryStatusWrite() {
        VirtioRng rng = new VirtioRng(new Random(2));
        VirtioPciDevice t = new VirtioPciDevice(rng);
        Rig r = rigWith(t);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.init(f(32), 8);
        d.desc(DESC, 0, BUF, 16, WRITE, 0);
        d.offer(0, 8);
        assertEquals(0, d.usedIdx());
        d.status(15);
        assertEquals(1, d.usedIdx());
        assertEquals(1, d.rd(ISR, 1));
        String[] how = {"loop", "zero-length", "ahead"};
        for (String h : how) {
            rng = new VirtioRng(new Random(2));
            t = new VirtioPciDevice(rng);
            r = rigWith(t);
            d = new Driver(r);
            d.enableBar(0);
            d.init(f(32), 8);
            switch (h) {
                case "loop" -> {
                    d.desc(DESC, 0, BUF, 16, WRITE | NEXT, 1);
                    d.desc(DESC, 1, BUF, 16, WRITE | NEXT, 0);
                    d.offer(0, 8);
                }
                case "zero-length" -> {
                    d.desc(DESC, 0, BUF, 0, WRITE, 0);
                    d.desc(DESC, 1, BUF, 16, WRITE, 0);
                    d.offer(0, 8);
                    d.offer(1, 8);
                }
                default -> r.mem.write16le(AVAIL + 2, 9);
            }
            d.kick(0);
            assertTrue(t.isBroken(), h);
            assertEquals(15 | NEEDS_RESET, d.status(), h);
            // The first error raises the interrupt (qtest on QEMU 11.1: INTx 1, ISR 3, gen 1).
            assertTrue(t.irqLevel(), h);
            assertEquals(3, d.rd(ISR, 1), h);
            assertEquals(1, d.generation(), h);
            d.status(15);
            boolean walkFails = !h.equals("zero-length");
            assertEquals(15, d.status(), h);
            // A repeated error does not raise it again (QEMU: INTx 0, ISR 3, generation 2).
            assertFalse(t.irqLevel(), h);
            assertEquals(walkFails ? 3 : 1, d.rd(ISR, 1), h);
            assertEquals(walkFails ? 2 : 1, d.generation(), h);
            d.status(11);
            assertEquals(0, d.rd(ISR, 1), h);
            assertEquals(walkFails ? 2 : 1, d.generation(), h);
            assertEquals(0, d.usedIdx(), h);
            // DRIVER_OK again: the walk runs again (QEMU: ISR 3, generation 3 after a loop).
            d.status(15);
            assertEquals(walkFails ? 3 : 1, d.rd(ISR, 1), h);
            assertEquals(walkFails ? 3 : 1, d.generation(), h);
        }
        // Legacy: the walk's error shows nothing.
        rng = new VirtioRng(new Random(2));
        t = new VirtioPciDevice(rng);
        r = rigWith(t);
        Legacy l = new Legacy(r, 0);
        long pa = 0x100000;
        l.start(pa, 8, 0);
        l.status(7);
        r.mem.write16be(Legacy.avail(pa, 8) + 2, 9);
        l.kick(0);
        assertTrue(t.isBroken());
        assertEquals(7, l.status());
        assertEquals(0, l.isr());
    }

    /**
     * QEMU treats a ring address of 0 as no ring: without an available ring the queue is empty
     * (a kick still reaches the device); without a used ring requests are served but nothing is
     * written to it (qtest runs on QEMU 11.1).
     */
    @Test
    void ringAddressesOfZeroAreNoRing() {
        VirtioRng rng = new VirtioRng(new Random(3));
        VirtioPciDevice t = new VirtioPciDevice(rng);
        Rig r = rigWith(t);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.initAt(f(32), 8, DESC, 0, USED, false);
        d.desc(DESC, 0, BUF, 16, WRITE, 0);
        d.offerAt(0, 0, 8);
        d.kick(0);
        assertEquals(0, rng.bytesServed());
        assertFalse(t.isBroken());
        M m = M.of(f(32), true);
        m.d.initAt(f(32), 8, DESC, 0, USED, false);
        int n = notifies(m.e);
        m.d.kick(0);
        assertEquals(n + 1, notifies(m.e));
        assertFalse(m.q().isReady());
        assertNull(m.q().pop());
        assertFalse(m.q().hasAvailable());
        // No used ring.
        rng = new VirtioRng(new Random(3));
        t = new VirtioPciDevice(rng);
        r = rigWith(t);
        r.mem.fill(0, 0x100, (byte) 0);
        d = new Driver(r);
        d.enableBar(0);
        d.initAt(f(32), 8, DESC, AVAIL, 0, false);
        d.desc(DESC, 0, BUF, 16, WRITE, 0);
        d.offer(0, 8);
        d.kick(0);
        byte[] want = new byte[16];
        new Random(3).nextBytes(want);
        assertArrayEquals(want, r.readBytes(BUF, 16));
        assertArrayEquals(new byte[0x48], r.readBytes(0, 0x48), "no used entry or index at address 0");
        assertEquals(1, d.rd(ISR, 1));
        assertFalse(t.isBroken());
    }

    /**
     * The entropy device keeps a request it filled while another CPU's status write keeps it from
     * its queues, and completes it once the status lets it: one thread kicks one request at a
     * time while another writes 7 (or 0x8f) then 15. None may be lost.
     */
    @Test
    @org.junit.jupiter.api.Timeout(value = 120, threadMode = org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD)
    void entropyRequestsSurviveStatusWritesFromAnotherCpu() throws Exception {
        for (int bad : new int[] {7, 0x8f}) {
            VirtioRng rng = new VirtioRng(new Random(9));
            VirtioPciDevice t = new VirtioPciDevice(rng, false);
            Rig r = rigWith(t);
            Driver d = new Driver(r);
            d.enableBar(0);
            d.init(f(32), 8);
            java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
            Thread other = new Thread(() -> {
                while (!stop.get()) {
                    d.wr(COMMON + 0x14, 1, bad);
                    d.wr(COMMON + 0x14, 1, 15);
                }
            }, "cpu1");
            other.start();
            try {
                for (int it = 0; it < 5000; it++) {
                    int h = it % 8;
                    d.desc(DESC, h, BUF + 0x100 * h, 16, WRITE, 0);
                    d.offer(h, 8);
                    d.kick(0);
                    long deadline = System.nanoTime() + 2_000_000_000L;
                    while (d.usedIdx() != ((it + 1) & 0xffff) && System.nanoTime() < deadline) {
                        d.kick(0);
                    }
                    assertEquals((it + 1) & 0xffff, d.usedIdx(), "status " + bad + ", request " + it + " lost");
                }
            } finally {
                stop.set(true);
                other.join();
            }
            assertFalse(t.isBroken());
        }
    }

    /**
     * The writable count ends the moment its 32-bit total is 0xffffffff, before any later buffer
     * or chain (so nothing after it is checked either), as QEMU's does. qtest runs on QEMU 11.1:
     * 16, 0xffffffef, 16: the first request gets 16 bytes, then the second breaks the device; an
     * indirect chain of 17 buffers in RAM adding up to 0xffffffff, then 16: 65536 and 16 bytes,
     * the stream then at 65552; 16, 0xffffffef, then head 9: 16 bytes, then broken.
     */
    @Test
    void entropyCountEndsAtAllOnes() {
        VirtioRng rng = new VirtioRng(new Random(5));
        VirtioPciDevice t = new VirtioPciDevice(rng);
        Rig r = rigWith(t);
        Driver d = new Driver(r);
        d.enableBar(0);
        for (boolean badHead : new boolean[] {false, true}) {
            d.init(f(32), 8);
            d.desc(DESC, 0, BUF, 16, WRITE, 0);
            d.desc(DESC, 1, BUF + 0x1000, 0xffffffef, WRITE, 0);
            d.desc(DESC, 2, BUF + 0x2000, 16, WRITE, 0);
            d.offer(0, 8);
            d.offer(1, 8);
            d.offer(badHead ? 9 : 2, 8);
            d.kick(0);
            assertEquals(1, d.usedIdx());
            assertArrayEquals(new int[] {0, 16}, d.used(0, 8));
            assertTrue(t.isBroken());
            assertEquals(15 | NEEDS_RESET, d.status());
        }
        // 17 buffers in RAM (all at address 0) adding up to 0xffffffff, then 16 bytes.
        rng = new VirtioRng(new Random(5));
        t = new VirtioPciDevice(rng);
        r = rigWith(t);
        d = new Driver(r);
        d.enableBar(0);
        d.init(f(32, VirtioDevice.F_INDIRECT_DESC), 8);
        long table = 0x300000;
        long piece = 0x0f000000L;
        long sum = 0;
        for (int k = 0; k < 17; k++) {
            long len = k < 16 ? piece : 0xffffffffL - sum;
            d.desc(table, k, 0, (int) Math.min(len, 0x0fffffffL), WRITE | (k < 16 ? NEXT : 0), k + 1);
            sum += Math.min(len, 0x0fffffffL);
        }
        assertEquals(0xffffffffL, sum);
        d.desc(DESC, 0, table, 17 * 16, INDIRECT, 0);
        d.desc(DESC, 1, BUF, 16, WRITE, 0);
        d.offer(0, 8);
        d.offer(1, 8);
        d.kick(0);
        assertFalse(t.isBroken());
        assertArrayEquals(new int[] {0, 65536}, d.used(0, 8));
        assertArrayEquals(new int[] {1, 16}, d.used(1, 8));
        assertEquals(65536 + 16, rng.bytesServed());
    }

    /**
     * Without a used ring a request keeps its place in the queue across a save and a load, as
     * QEMU derives it at load from the indices: eight served, saved, loaded, the ninth breaks
     * the loaded device too.
     */
    @Test
    void placesTakenSurviveASave() throws IOException {
        Rig[] rigs = new Rig[2];
        VirtioPciDevice[] ts = new VirtioPciDevice[2];
        Driver[] ds = new Driver[2];
        for (int i = 0; i < 2; i++) {
            ts[i] = new VirtioPciDevice(new VirtioRng(new Random(3)));
            rigs[i] = rigWith(ts[i]);
            rigs[i].mem.fill(0, 0x100, (byte) 0);
            ds[i] = new Driver(rigs[i]);
            ds[i].enableBar(0);
        }
        Driver d = ds[0];
        d.initAt(f(32), 8, DESC, AVAIL, 0, false);
        for (int i = 0; i < 8; i++) {
            d.desc(DESC, i, BUF, 16, WRITE, 0);
            d.offer(i, 8);
            d.kick(0);
        }
        assertFalse(ts[0].isBroken());
        MachineStateTest.load(rigs[1].m, MachineStateTest.save(rigs[0].m));
        copyRam(rigs[0], rigs[1]);
        for (int i = 0; i < 2; i++) {
            ds[i].desc(DESC, 0, BUF, 16, WRITE, 0);
            ds[i].offer(0, 8);
            ds[i].kick(0);
            assertTrue(ts[i].isBroken(), "machine " + i);
        }
    }

    /**
     * A state saved while the status keeps the device from its queues, with requests in flight:
     * the device is told about them once the status lets it use the queues again.
     */
    @Test
    void requestsSavedWhileTheStatusForbidsAreAnnouncedLater() throws IOException {
        Echo ea = new Echo();
        ea.autoServe = false;
        Echo eb = new Echo();
        eb.autoServe = false;
        Rig ra = rigWith(new VirtioPciDevice(ea));
        Rig rb = rigWith(new VirtioPciDevice(eb));
        Driver da = new Driver(ra);
        da.enableBar(0);
        da.init(f(32), 8);
        da.desc(DESC, 0, BUF, 4, WRITE, 0);
        da.offer(0, 8);
        assertTrue(ea.queue(0).pop() != null);
        da.status(7);
        MachineStateTest.load(rb.m, MachineStateTest.save(ra.m));
        copyRam(ra, rb);
        rb.m.pump();
        assertTrue(eb.kicks.isEmpty());
        Driver db = new Driver(rb);
        db.status(15);
        rb.m.pump();
        assertEquals(List.of(eb.queue(0)), List.copyOf(eb.kicks));
        VirtqueueRequest again = eb.queue(0).pop();
        assertEquals(0, again.head());
        assertTrue(again.complete(4));
    }

    /**
     * The walk of the entropy device at its edges, as qtest runs on QEMU 11.1 showed: eight
     * direct buffers then an indirect head breaks it (no entry left), seven then one does not;
     * chains of 4 and 4 entries are served, of 5 and 4 sharing one are not; indirect tables of 4
     * and 300 buffers count as one entry each, so an indirect table of 4 leaves room for a direct
     * chain of 7; a queue of 4 with the available index 4 ahead is served, 5 ahead breaks it.
     */
    @Test
    void entropyWalkEdges() {
        java.util.Map<String, Breaker> cases = new java.util.LinkedHashMap<>();
        cases.put("eight direct, then an indirect head", m -> {
            for (int k = 0; k < 8; k++) {
                m.d.desc(DESC, k, BUF + 0x100 * k, 16, WRITE | (k < 7 ? NEXT : 0), k + 1);
            }
            m.d.desc(0x300000, 0, BUF + 0x1000, 16, WRITE, 0);
            m.d.desc(DESC, 3, 0x300000, 16, WRITE | NEXT | INDIRECT, 4);
            m.d.offer(0, 8);
            m.d.offer(3, 8);
        });
        cases.put("seven direct, then an indirect head", m -> {
            for (int k = 0; k < 7; k++) {
                m.d.desc(DESC, k, BUF + 0x100 * k, 16, WRITE | (k < 6 ? NEXT : 0), k + 1);
            }
            m.d.desc(0x300000, 0, BUF + 0x1000, 16, WRITE, 0);
            m.d.desc(DESC, 7, 0x300000, 16, INDIRECT, 0);
            m.d.offer(0, 8);
            m.d.offer(7, 8);
        });
        cases.put("chains of 4 and 4", m -> {
            for (int k = 0; k < 8; k++) {
                m.d.desc(DESC, k, BUF + 0x100 * k, 16, WRITE | (k % 4 < 3 ? NEXT : 0), k + 1);
            }
            m.d.offer(0, 8);
            m.d.offer(4, 8);
        });
        cases.put("chains of 5 and 4 sharing one", m -> {
            for (int k = 0; k < 5; k++) {
                m.d.desc(DESC, k, BUF + 0x100 * k, 16, WRITE | (k < 4 ? NEXT : 0), k + 1);
            }
            m.d.desc(DESC, 5, BUF + 0x500, 16, WRITE | NEXT, 6);
            m.d.desc(DESC, 6, BUF + 0x600, 16, WRITE | NEXT, 7);
            m.d.desc(DESC, 7, BUF + 0x700, 16, WRITE | NEXT, 4);
            m.d.offer(0, 8);
            m.d.offer(5, 8);
        });
        cases.put("indirect tables of 4 and 300", m -> {
            for (int h = 0; h < 2; h++) {
                int n = h == 0 ? 4 : 300;
                long tb = 0x300000 + 0x10000L * h;
                for (int k = 0; k < n; k++) {
                    m.d.desc(tb, k, BUF + 0x10L * k, 16, WRITE | (k < n - 1 ? NEXT : 0), k + 1);
                }
                m.d.desc(DESC, h, tb, 16 * n, INDIRECT, 0);
                m.d.offer(h, 8);
            }
        });
        cases.put("an indirect table of 4, then a direct chain of 7", m -> {
            for (int k = 0; k < 4; k++) {
                m.d.desc(0x300000, k, BUF + 0x10L * k, 16, WRITE | (k < 3 ? NEXT : 0), k + 1);
            }
            m.d.desc(DESC, 0, 0x300000, 64, INDIRECT, 0);
            for (int k = 0; k < 7; k++) {
                m.d.desc(DESC, 1 + k, BUF + 0x100L * (k + 1), 16, WRITE | (k < 6 ? NEXT : 0), 2 + k);
            }
            m.d.offer(0, 8);
            m.d.offer(1, 8);
        });
        String[] names = cases.keySet().toArray(new String[0]);
        boolean[] breaks = {true, false, false, true, false, false};
        int[][] lens = {{}, {112, 16}, {64, 64}, {}, {64, 4800}, {64, 112}};
        for (int c = 0; c < names.length; c++) {
            VirtioRng rng = new VirtioRng(new Random(1));
            VirtioPciDevice t = new VirtioPciDevice(rng);
            Rig r = rigWith(t);
            Driver d = new Driver(r);
            d.enableBar(0);
            d.init(f(32, VirtioDevice.F_INDIRECT_DESC), 8);
            cases.get(names[c]).apply(new M(null, t, r, d));
            d.kick(0);
            assertEquals(breaks[c], t.isBroken(), names[c]);
            assertEquals(lens[c].length, d.usedIdx(), names[c]);
            for (int i = 0; i < lens[c].length; i++) {
                assertEquals(lens[c][i], d.used(i, 8)[1], names[c]);
            }
        }
        // A queue of 4: four requests (the index 4 ahead) are served, five ahead breaks it.
        for (int ahead : new int[] {4, 5}) {
            VirtioRng rng = new VirtioRng(new Random(1));
            VirtioPciDevice t = new VirtioPciDevice(rng);
            Rig r = rigWith(t);
            Driver d = new Driver(r);
            d.enableBar(0);
            d.init(f(32), 4);
            for (int i = 0; i < 4; i++) {
                d.desc(DESC, i, BUF + 0x100 * i, 16, WRITE, 0);
                d.offer(i, 4);
            }
            r.mem.write16le(AVAIL + 2, ahead);
            d.kick(0);
            assertEquals(ahead == 5, t.isBroken(), ahead + " ahead");
            assertEquals(ahead == 5 ? 0 : 4, d.usedIdx(), ahead + " ahead");
        }
    }

    /**
     * EVENT_IDX with used_event 0, three requests one by one: the driver is interrupted for the
     * first completion only (qtest on QEMU 11.1: ISR 1, 0, 0).
     */
    @Test
    void entropyEventIndexBehindTheRound() {
        VirtioRng rng = new VirtioRng(new Random(1));
        VirtioPciDevice t = new VirtioPciDevice(rng);
        Rig r = rigWith(t);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.init(f(32, VirtioDevice.F_EVENT_IDX), 8);
        int[] isr = new int[3];
        for (int i = 0; i < 3; i++) {
            d.desc(DESC, i, BUF + 0x100 * i, 16, WRITE, 0);
            d.offer(i, 8);
            d.kick(0);
            isr[i] = (int) d.rd(ISR, 1);
        }
        assertArrayEquals(new int[] {1, 0, 0}, isr);
    }

    /**
     * Before DRIVER_OK the entropy device does not look at the requests at all: a malformed one
     * offered, then a status write without DRIVER_OK, breaks nothing (QEMU's device is not
     * ready without DRIVER_OK). Heads to hand out again after a load are counted.
     */
    @Test
    void entropyCountsNothingBeforeDriverOk() throws IOException {
        VirtioRng rng = new VirtioRng(new Random(1));
        VirtioPciDevice t = new VirtioPciDevice(rng);
        Rig r = rigWith(t);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.status(0);
        d.status(3);
        d.setFeatures(f(32));
        d.status(11);
        d.setupQueue(0, 8, DESC, AVAIL, USED);
        d.desc(DESC, 0, BUF, 16, WRITE | NEXT, 1);
        d.desc(DESC, 1, BUF, 16, WRITE | NEXT, 0);
        d.offer(0, 8);
        d.status(11);
        assertFalse(t.isBroken());
        // A request to hand out again (patched into a saved state: entry 0 of queue 0 in flight).
        d.status(0);
        d.init(f(32), 8);
        d.desc(DESC, 0, BUF, 16, WRITE, 0);
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        t.saveState(new java.io.DataOutputStream(bo));
        byte[] b = bo.toByteArray();
        int q0 = 4 * 3 + 8 * 2 + 4 * 3 + 2 + 4;
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(b);
        assertEquals(8, bb.getInt(q0));
        bb.putShort(q0 + 29, (short) 1); // the device's available index: one request popped
        assertEquals(0, bb.getInt(q0 + 34));
        bb.putInt(q0 + 34, 1);
        byte[] patched = new byte[b.length + 2];
        System.arraycopy(b, 0, patched, 0, q0 + 38);
        System.arraycopy(b, q0 + 38, patched, q0 + 40, b.length - q0 - 38);
        t.loadState(new java.io.DataInputStream(new java.io.ByteArrayInputStream(patched)));
        r.mem.write16le(AVAIL + 2, 1);
        assertEquals(16, Integer.toUnsignedLong(rng.queue(0).writableAvailable()));
        d.kick(0);
        assertArrayEquals(new int[] {0, 16}, d.used(0, 8));
    }

    /**
     * Without a used ring a completion from a device that signals each one interrupts only if
     * the flag in the available ring allows it.
     */
    @Test
    void withoutAUsedRingTheFlagStillDecides() {
        for (boolean suppress : new boolean[] {false, true}) {
            Echo e = new Echo();
            VirtioPciDevice t = new VirtioPciDevice(e);
            Rig r = rigWith(t);
            r.mem.fill(0, 0x100, (byte) 0);
            Driver d = new Driver(r);
            d.enableBar(0);
            d.initAt(f(32), 8, DESC, AVAIL, 0, false);
            r.mem.write16le(AVAIL, suppress ? Virtqueue.AVAIL_F_NO_INTERRUPT : 0);
            d.desc(DESC, 0, BUF, 4, 0, 0);
            d.offer(0, 8);
            d.kick(0);
            assertEquals(suppress ? 0 : 1, d.rd(ISR, 1));
        }
    }

    /**
     * A request a broken device can no longer complete gives back its bounce buffer when the
     * device tries to complete it, so another device can use it.
     */
    @Test
    void completingOnABrokenDeviceGivesTheBounceBufferBack() {
        Echo e1 = new Echo();
        e1.autoServe = false;
        Echo e2 = new Echo(1, 1024, 8);
        e2.autoServe = false;
        VirtioPciDevice t2 = new VirtioPciDevice(e2);
        Rig r = rigWith(new VirtioPciDevice(e1), t2);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.init(f(32), 8);
        Legacy l = new Legacy(r, 1);
        long pa = 0x110000;
        l.start(pa, 1024, 0);
        l.status(7);
        d.desc(DESC, 0, FAR, 4096, WRITE, 0);
        d.offer(0, 8);
        VirtqueueRequest held = e1.queue(0).pop();
        e1.needsReset();
        assertFalse(held.complete(0));
        l.desc(pa, 0, FAR, 4096, WRITE, 0);
        l.offer(pa, 1024, 0);
        assertTrue(e2.queue(0).pop() != null);
        assertFalse(t2.isBroken());
    }

    /**
     * A looping chain in a huge indirect table breaks the device (as under QEMU) without memory
     * or time growing with the table's size: a table of 240 MiB (15 million entries), two
     * entries pointing at each other.
     */
    @Test
    @org.junit.jupiter.api.Timeout(value = 60, threadMode = org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD)
    void aHugeLoopingIndirectTableBreaksTheDevice() {
        VirtioRng rng = new VirtioRng(new Random(1));
        VirtioPciDevice t = new VirtioPciDevice(rng);
        Rig r = rigWith(t);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.init(f(32, VirtioDevice.F_INDIRECT_DESC), 8);
        long table = 0x01000000L;
        d.desc(table, 0, BUF, 16, WRITE | NEXT, 1);
        d.desc(table, 1, BUF, 16, WRITE | NEXT, 0);
        d.desc(DESC, 0, table, 0x0f000000, INDIRECT, 0);
        d.offer(0, 8);
        d.kick(0);
        assertTrue(t.isBroken());
        assertEquals(15 | NEEDS_RESET, d.status());
        assertEquals(0, d.usedIdx());
    }

    /**
     * A buffer that runs past the top of the address space continues in RAM at address 0, as
     * QEMU's bounce buffer reads and writes it. The bounce buffer covers the first 4096 bytes
     * from its start; what follows the wrap beyond them is RAM, mapped directly. qtest runs on
     * QEMU 11.1: at 2^64-0x800, lengths 0x1001, 0x1800 and 0x3000 complete in full; at
     * 2^64-0x1800 with 0x2000 bytes the part outside RAM alone exceeds the bounce buffer.
     */
    @Test
    void buffersWrapAtTheTopOfTheAddressSpace() {
        M m = M.of(f(32), false);
        m.r.mem.fill(0, 0x1000, (byte) 0x55);
        m.d.desc(DESC, 0, -0x800L, 0x1000, WRITE, 0);
        m.d.offer(0, 8);
        VirtqueueRequest req = m.q().pop();
        byte[] ones = new byte[0x1000];
        java.util.Arrays.fill(ones, (byte) 1);
        assertEquals(0x1000, req.write(0, ones, 0, 0x1000));
        assertTrue(req.complete(0x1000));
        assertArrayEquals(java.util.Arrays.copyOf(ones, 0x800), m.r.readBytes(0, 0x800));
        assertEquals(0x55, m.r.mem.read8(0x800));
        // Read: zeros up to the top, then RAM.
        m.d.desc(DESC, 1, -0x10L, 0x20, 0, 0);
        m.d.offer(1, 8);
        req = m.q().pop();
        byte[] b = new byte[0x20];
        assertEquals(0x20, req.read(0, b, 0, 0x20));
        byte[] expect = new byte[0x20];
        java.util.Arrays.fill(expect, 0x10, 0x20, (byte) 1);
        assertArrayEquals(expect, b);
        assertTrue(req.complete(0));
        // Ending exactly at the top: nothing reaches RAM.
        m.d.desc(DESC, 2, -0x10L, 0x10, WRITE, 0);
        m.d.offer(2, 8);
        req = m.q().pop();
        byte[] twos = new byte[0x10];
        java.util.Arrays.fill(twos, (byte) 2);
        req.write(0, twos, 0, 0x10);
        assertTrue(req.complete(0x10));
        assertEquals(1, m.r.mem.read8(0));
        // Longer than the bounce buffer: its first 4096 bytes are bounced, the rest is RAM.
        m.d.desc(DESC, 3, -0x800L, 0x3000, WRITE, 0);
        m.d.offer(3, 8);
        req = m.q().pop();
        byte[] threes = new byte[0x3000];
        java.util.Arrays.fill(threes, (byte) 3);
        assertEquals(0x3000, req.write(0, threes, 0, 0x3000));
        assertTrue(req.complete(0x3000));
        assertArrayEquals(java.util.Arrays.copyOf(threes, 0x2800), m.r.readBytes(0, 0x2800));
        assertFalse(m.t.isBroken());
        // 0x1800 bytes outside RAM before the wrap: too many.
        m.d.desc(DESC, 4, -0x1800L, 0x2000, WRITE, 0);
        m.d.offer(4, 8);
        assertNull(m.q().pop());
        assertTrue(m.t.isBroken());
    }

    /**
     * A request the device holds while the driver's status briefly keeps it from its queues
     * (15, then 7, then 15) is completed afterwards, even if the device looked at it in between:
     * only a reset makes a request stale.
     */
    @Test
    void aRequestHeldWhileTheStatusChangesStillCompletes() {
        for (int look = 0; look < 4; look++) {
            M m = M.of(f(32), false);
            m.d.desc(DESC, 0, BUF, 4, WRITE, 0);
            m.d.offer(0, 8);
            VirtqueueRequest held = m.q().pop();
            m.d.status(7);
            switch (look) {
                case 1 -> assertFalse(held.isCurrent());
                case 2 -> assertFalse(held.complete(4));
                case 3 -> {
                    assertEquals(VirtqueueRequest.Outcome.NOT_NOW, held.tryComplete(4));
                    assertFalse(held.isStale());
                    assertEquals(-1, held.write(0, new byte[4], 0, 4));
                }
                default -> {
                }
            }
            assertEquals(0, m.d.usedIdx(), "case " + look);
            int ready = (int) m.e.calls.stream().filter("queues usable"::equals).count();
            m.d.status(15);
            assertEquals(ready + 1, m.e.calls.stream().filter("queues usable"::equals).count(),
                    "the device hears that it may complete");
            assertTrue(held.isCurrent(), "case " + look);
            assertEquals(VirtqueueRequest.Outcome.COMPLETED, held.tryComplete(4), "case " + look);
            assertEquals(1, m.d.usedIdx());
            assertTrue(held.isStale());
            assertEquals(VirtqueueRequest.Outcome.STALE, held.tryComplete(4));
        }
        // Stale for good after a reset; dropped by a broken device.
        M m = M.of(f(32), false);
        m.d.desc(DESC, 0, BUF, 4, WRITE, 0);
        m.d.offer(0, 8);
        VirtqueueRequest held = m.q().pop();
        m.d.status(0);
        assertTrue(held.isStale());
        assertEquals(VirtqueueRequest.Outcome.STALE, held.tryComplete(4));
        m = M.of(f(32), false);
        m.d.desc(DESC, 0, BUF, 4, WRITE, 0);
        m.d.offer(0, 8);
        held = m.q().pop();
        m.e.needsReset();
        assertEquals(VirtqueueRequest.Outcome.STALE, held.tryComplete(4));
    }

    /**
     * The entropy device counts the bytes waiting while the status write is in place, and gives
     * them out once it stands, as QEMU's device gives them out after the write (its backend
     * answers later). A pop error then leaves DEVICE_NEEDS_RESET visible; an error in the count
     * does not. qtest runs on QEMU 11.1, requests offered before DRIVER_OK, then status 15:
     * zero-length then 16 bytes, a readable buffer after a writable one, 8192 bytes outside RAM:
     * 0x4f, ISR 3, generation 1; a loop: 0x0f, ISR 3, generation 1.
     */
    @Test
    void entropyErrorsAfterAStatusWriteStayVisible() {
        String[] how = {"zero-length", "order", "outside", "loop"};
        for (String h : how) {
            VirtioRng rng = new VirtioRng(new Random(2));
            VirtioPciDevice t = new VirtioPciDevice(rng);
            Rig r = rigWith(t);
            Driver d = new Driver(r);
            d.enableBar(0);
            d.status(0);
            d.status(3);
            d.setFeatures(f(32));
            d.status(11);
            d.setupQueue(0, 8, DESC, AVAIL, USED);
            switch (h) {
                case "zero-length" -> {
                    d.desc(DESC, 0, BUF, 0, WRITE, 0);
                    d.desc(DESC, 1, BUF, 16, WRITE, 0);
                    d.offer(0, 8);
                    d.offer(1, 8);
                }
                case "order" -> {
                    d.desc(DESC, 0, BUF, 16, WRITE | NEXT, 1);
                    d.desc(DESC, 1, BUF + 0x100, 16, 0, 0);
                    d.offer(0, 8);
                }
                case "outside" -> {
                    d.desc(DESC, 0, FAR, 8192, WRITE, 0);
                    d.offer(0, 8);
                }
                default -> {
                    d.desc(DESC, 0, BUF, 16, WRITE | NEXT, 1);
                    d.desc(DESC, 1, BUF, 16, WRITE | NEXT, 0);
                    d.offer(0, 8);
                }
            }
            d.status(15);
            assertTrue(t.isBroken(), h);
            assertEquals(h.equals("loop") ? 0x0f : 0x4f, d.status(), h);
            assertEquals(3, d.rd(ISR, 1), h);
            assertEquals(1, d.generation(), h);
            assertEquals(0, d.usedIdx(), h);
        }
    }

    /**
     * Without a used ring nothing records a completion, so a request never gives its place in
     * the queue back: on a queue of 8, eight requests are served one by one and the ninth pop
     * breaks the device (a qtest run on QEMU 11.1: eight served with ISR 1, then status 0x4f).
     */
    @Test
    void withoutAUsedRingTheQueueFillsUp() {
        VirtioRng rng = new VirtioRng(new Random(3));
        VirtioPciDevice t = new VirtioPciDevice(rng);
        Rig r = rigWith(t);
        r.mem.fill(0, 0x100, (byte) 0);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.initAt(f(32), 8, DESC, AVAIL, 0, false);
        for (int i = 0; i < 10; i++) {
            r.mem.fill(BUF, 16, (byte) 0);
            d.desc(DESC, i % 8, BUF, 16, WRITE, 0);
            d.offer(i % 8, 8);
            d.kick(0);
            boolean served = !java.util.Arrays.equals(new byte[16], r.readBytes(BUF, 16));
            assertEquals(i < 8, served, "request " + i);
            assertEquals(i < 8 ? 1 : i == 8 ? 3 : 0, d.rd(ISR, 1), "request " + i);
        }
        assertTrue(t.isBroken());
        assertEquals(15 | NEEDS_RESET, d.status());
    }

    /**
     * The entropy device announces a round once, after its completions, as QEMU's does. qtest
     * runs on QEMU 11.1: legacy, 16 bytes, a zero-length buffer and 16 bytes in one round: one
     * request used, ISR 1, the interrupt line low (the device broke before the announcement);
     * modern without VERSION_1, 16 bytes and a zero-length buffer: one used, line high.
     */
    @Test
    void entropyRoundsAreAnnouncedOnce() {
        VirtioRng rng = new VirtioRng(new Random(4));
        VirtioPciDevice t = new VirtioPciDevice(rng);
        Rig r = rigWith(t);
        Legacy l = new Legacy(r, 0);
        long pa = 0x100000;
        l.start(pa, 8, 0);
        l.status(7);
        l.desc(pa, 0, BUF, 16, WRITE, 0);
        l.desc(pa, 1, BUF + 0x100, 0, WRITE, 0);
        l.desc(pa, 2, BUF + 0x200, 16, WRITE, 0);
        l.offer(pa, 8, 0);
        l.offer(pa, 8, 1);
        l.offer(pa, 8, 2);
        l.kick(0);
        assertEquals(1, l.usedIdx(pa, 8));
        assertTrue(t.isBroken());
        assertFalse(t.irqLevel());
        assertEquals(1, l.isr());
        rng = new VirtioRng(new Random(4));
        t = new VirtioPciDevice(rng);
        r = rigWith(t);
        Driver d = new Driver(r);
        d.enableBar(0);
        r.cpu.runner = Thread.currentThread();
        r.cpu.msr |= org.boxtheta.javapower.core.Msr.LE;
        d.init(0, 8);
        r.cpu.runner = null;
        d.desc(DESC, 0, BUF, 16, WRITE, 0);
        d.desc(DESC, 1, BUF + 0x100, 0, WRITE, 0);
        d.offer(0, 8);
        d.offer(1, 8);
        d.kick(0);
        assertEquals(1, d.usedIdx());
        assertFalse(t.isBroken());
        assertTrue(t.irqLevel());
        assertEquals(1, d.rd(ISR, 1));
    }

    /**
     * The entropy device counts writable bytes in 32 bits, which wrap around, as QEMU's does.
     * qtest runs on QEMU 11.1: two buffers of 0x80000000 count as 0 and nothing happens; a
     * request of 16 then one of 0xfffffff8 count as 8: the first gets 8 bytes, then the next
     * round draws 65536 for the second, which breaks the device (its buffer leaves RAM), and
     * the next bytes come from position 8 + 65536 of the stream.
     */
    @Test
    void entropyCountsWrapAt32Bits() {
        VirtioRng rng = new VirtioRng(new Random(5));
        VirtioPciDevice t = new VirtioPciDevice(rng);
        Rig r = rigWith(t);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.init(f(32), 8);
        d.desc(DESC, 0, BUF, 0x80000000, WRITE | NEXT, 1);
        d.desc(DESC, 1, BUF, 0x80000000, WRITE, 0);
        d.offer(0, 8);
        d.kick(0);
        assertFalse(t.isBroken());
        assertEquals(0, d.usedIdx());
        assertEquals(0, rng.bytesServed());
        d.init(f(32), 8);
        d.desc(DESC, 0, BUF, 16, WRITE, 0);
        d.desc(DESC, 1, BUF + 0x1000, 0xfffffff8, WRITE, 0);
        d.offer(0, 8);
        d.offer(1, 8);
        d.kick(0);
        assertArrayEquals(new int[] {0, 8}, d.used(0, 8));
        assertTrue(t.isBroken());
        d.init(f(32), 8);
        d.desc(DESC, 7, BUF + 0x2000, 64, WRITE, 0);
        d.offer(7, 8);
        d.kick(0);
        Random same = new Random(5);
        same.nextBytes(new byte[8]);
        same.nextBytes(new byte[65536]);
        byte[] want = new byte[64];
        same.nextBytes(want);
        assertArrayEquals(want, r.readBytes(BUF + 0x2000, 64));
    }

    /**
     * {@link VirtioDevice#needsReset} keeps its contract from before QEMU's rules: while the
     * status is 0 it is ignored, so a late report cannot break a freshly reset device; errors the
     * transport detects break it at status 0 as well.
     */
    @Test
    void theDevicesOwnErrorIsIgnoredAtStatusZero() {
        M m = M.of(f(32), true);
        m.d.status(0);
        m.e.needsReset();
        assertFalse(m.t.isBroken());
        m.d.init(f(32), 8);
        m.d.desc(DESC, 0, BUF, 4, 0, 0);
        m.d.offer(0, 8);
        m.d.kick(0);
        assertEquals(1, m.d.usedIdx());
        // The transport's own: rings that cannot be mapped, programmed at status 0.
        Echo e = new Echo(1, 1024, 8);
        VirtioPciDevice t = new VirtioPciDevice(e);
        Rig r = rigWith(t);
        Legacy l = new Legacy(r, 0);
        l.pfn((RAM >>> 12) - 2);
        assertEquals(0, l.status());
        assertTrue(t.isBroken());
    }

    /**
     * The bounce buffer is given back whenever a popped request is dropped without completion:
     * when the device finds it stale ({@link VirtqueueRequest#isCurrent}, a failed copy), not
     * only at a reset. And after a load the requests to pop again take back what they held
     * before any device can make a new request (at the first CPU entry or pump).
     */
    @Test
    void droppedRequestsGiveBackTheBounceBuffer() throws IOException {
        Echo e1 = new Echo();
        e1.autoServe = false;
        Echo e2 = new Echo(1, 1024, 8);
        e2.autoServe = false;
        VirtioPciDevice t1 = new VirtioPciDevice(e1);
        VirtioPciDevice t2 = new VirtioPciDevice(e2);
        Rig r = rigWith(t1, t2);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.init(f(32), 8);
        Legacy l = new Legacy(r, 1);
        long pa = 0x110000;
        l.start(pa, 1024, 0);
        l.status(7);
        d.desc(DESC, 0, FAR, 4096, WRITE, 0);
        d.offer(0, 8);
        VirtqueueRequest held = e1.queue(0).pop();
        e1.needsReset();
        assertFalse(held.isCurrent());
        l.desc(pa, 0, FAR, 4096, WRITE, 0);
        l.offer(pa, 1024, 0);
        VirtqueueRequest other = e2.queue(0).pop();
        assertTrue(other != null, "the broken device's request gave its bounce buffer back");
        assertFalse(t2.isBroken());
        // A failed copy drops it as well.
        l.status(0);
        l.start(pa, 1024, 0);
        l.status(7);
        l.desc(pa, 0, FAR, 4096, WRITE, 0);
        l.offer(pa, 1024, 0);
        other = e2.queue(0).pop();
        e2.needsReset();
        assertEquals(-1, other.write(0, new byte[1], 0, 1));
        d.init(f(32), 8);
        d.desc(DESC, 0, FAR, 4096, WRITE, 0);
        d.offer(0, 8);
        assertTrue(e1.queue(0).pop() != null);
        // After a load: device 1's request in flight (4000 bytes outside RAM) comes first.
        Echo f1 = new Echo();
        f1.autoServe = false;
        Echo f2 = new Echo(1, 1024, 8);
        f2.autoServe = false;
        Rig ra = rigWith(new VirtioPciDevice(f1), new VirtioPciDevice(f2));
        Driver da = new Driver(ra);
        da.enableBar(0);
        da.init(f(32), 8);
        Legacy la = new Legacy(ra, 1);
        la.start(pa, 1024, 0);
        la.status(7);
        da.desc(DESC, 0, FAR, 4000, WRITE, 0);
        da.offer(0, 8);
        assertTrue(f1.queue(0).pop() != null);
        la.desc(pa, 0, FAR, 97, WRITE, 0);
        la.offer(pa, 1024, 0);
        byte[] state = MachineStateTest.save(ra.m);
        Echo g1 = new Echo();
        g1.autoServe = false;
        Echo g2 = new Echo(1, 1024, 8);
        g2.autoServe = false;
        VirtioPciDevice u2 = new VirtioPciDevice(g2);
        Rig rb = rigWith(new VirtioPciDevice(g1), u2);
        MachineStateTest.load(rb.m, state);
        copyRam(ra, rb);
        rb.m.cpuExecEnter(rb.cpu);
        assertNull(g2.queue(0).pop(), "the 97 bytes do not fit beside the 4000 held before the save");
        assertTrue(u2.isBroken());
        VirtqueueRequest again = g1.queue(0).pop();
        assertEquals(0, again.head());
        assertTrue(again.complete(0));
    }

    // ---- saved states ----------------------------------------------------------------------------

    /** The payload of the {@code "PCI "} record of a saved machine. */
    static byte[] pciRecord(byte[] state) throws IOException {
        java.io.DataInputStream in = new java.io.DataInputStream(new java.io.ByteArrayInputStream(state));
        in.skipBytes(12);
        while (true) {
            byte[] t = new byte[4];
            in.readFully(t);
            byte[] p = new byte[in.readInt()];
            in.readFully(p);
            in.readInt();
            String tag = new String(t, java.nio.charset.StandardCharsets.US_ASCII);
            if (tag.equals("PCI ")) {
                return p;
            }
            assertTrue(!tag.equals("END."), "no PCI record");
        }
    }

    /** Copy the RAM the tests use (the low 4 MiB and the top 256 KiB) from one machine to another. */
    static void copyRam(Rig from, Rig to) {
        to.mem.write(0, from.readBytes(0, 0x400000), 0, 0x400000);
        to.mem.write(RAM - 0x40000, from.readBytes(RAM - 0x40000, 0x40000), 0, 0x40000);
    }

    /** What a continuation leaves to compare between a machine and its loaded copy. */
    static String snapshot(Rig r, VirtioPciDevice t, long... addrs) {
        StringBuilder b = new StringBuilder();
        b.append("broken ").append(t.isBroken()).append(", irq ").append(t.irqLevel());
        for (long a : addrs) {
            b.append(String.format(", 0x%x: %s", a, java.util.HexFormat.of().formatHex(r.readBytes(a, 32))));
        }
        return b.toString();
    }

    interface Continuation {
        String run(Rig r, VirtioPciDevice t);
    }

    /**
     * Save {@code ra}, load the state into {@code rb} (a machine built the same way), and run
     * {@code then} on both: the loaded machine must go on exactly as the saved one. Returns the
     * {@code "PCI "} record.
     */
    static byte[] saveLoadAndCompare(Rig ra, VirtioPciDevice ta, Rig rb, VirtioPciDevice tb, Continuation then)
            throws IOException {
        byte[] state = MachineStateTest.save(ra.m);
        MachineStateTest.load(rb.m, state);
        copyRam(ra, rb);
        assertEquals(ta.isBroken(), tb.isBroken());
        assertEquals(then.run(ra, ta), then.run(rb, tb));
        return pciRecord(state);
    }

    static boolean endsWithBrokenSection(byte[] record, int value) {
        byte[] tail = {'B', 'R', 'K', 'N', 0, 0, 0, 1, (byte) value};
        return record.length > tail.length
                && java.util.Arrays.equals(record, record.length - tail.length, record.length, tail, 0, tail.length);
    }

    /**
     * Each state of the broken flag saves and loads, and the loaded machine goes on as the saved
     * one: a broken legacy device (the section holds the flag), a broken VERSION_1 device that
     * shows DEVICE_NEEDS_RESET (no section: the bit stands for the flag), one whose driver
     * cleared the bit (section, 1), a healthy one whose driver set it (section, 0), and enabled
     * queues with rings outside RAM, at status 0 and 3 (no section).
     */
    @Test
    void brokenDevicesAndRingsOutsideRamSaveAndLoad() throws IOException {
        long pa = 0x100000;
        // Broken legacy device.
        Echo ea = new Echo(1, 1024, 8);
        Echo eb = new Echo(1, 1024, 8);
        VirtioPciDevice ta = new VirtioPciDevice(ea);
        VirtioPciDevice tb = new VirtioPciDevice(eb);
        Rig ra = rigWith(ta);
        Rig rb = rigWith(tb);
        Legacy la = new Legacy(ra, 0);
        la.start(pa, 1024, 0);
        la.status(7);
        la.pfn((RAM >>> 12) - 2);
        assertTrue(ta.isBroken());
        Continuation legacyThen = (r, t) -> {
            Legacy l = new Legacy(r, 0);
            l.pfn(pa >>> 12);
            l.desc(pa, 0, BUF, 4, 0, 0);
            l.offer(pa, 1024, 0);
            l.kick(0);
            String before = snapshot(r, t, Legacy.used(pa, 1024)) + ", status " + l.status();
            l.status(0);
            l.start(pa, 1024, 0);
            l.desc(pa, 0, BUF, 4, 0, 0);
            l.offer(pa, 1024, 0);
            l.status(7);
            l.kick(0);
            return before + "; " + snapshot(r, t, Legacy.used(pa, 1024));
        };
        assertTrue(endsWithBrokenSection(saveLoadAndCompare(ra, ta, rb, tb, legacyThen), 1));
        // VERSION_1 devices.
        for (int variant = 0; variant < 3; variant++) {
            M a = M.of(f(32), true);
            M b = M.of(f(32), true);
            if (variant < 2) {
                a.e.needsReset();
                if (variant == 1) {
                    a.d.status(15);
                }
            } else {
                a.d.status(15 | NEEDS_RESET);
            }
            Continuation modernThen = (r, t) -> {
                Driver d = new Driver(r);
                d.desc(DESC, 0, BUF, 4, 0, 0);
                d.offer(0, 8);
                d.kick(0);
                return snapshot(r, t, USED) + ", status " + d.status() + ", isr " + d.rd(ISR, 1);
            };
            byte[] rec = saveLoadAndCompare(a.r, a.t, b.r, b.t, modernThen);
            assertEquals(variant == 1, endsWithBrokenSection(rec, 1), "variant " + variant);
            assertEquals(variant == 2, endsWithBrokenSection(rec, 0), "variant " + variant);
        }
        // An enabled queue with its used ring outside RAM: not broken, no section.
        M a = M.of(f(32), true);
        M b = M.of(f(32), true);
        a.d.initAt(f(32), 8, DESC, AVAIL, RAM + 0x1000, false);
        Continuation farThen = (r, t) -> {
            Driver d = new Driver(r);
            d.desc(DESC, 0, BUF, 4, NEXT, 1);
            d.desc(DESC, 1, BUF + 0x100, 4, WRITE, 0);
            r.writeBytes(BUF, (byte) 5, (byte) 6, (byte) 7, (byte) 8);
            d.offer(0, 8);
            d.kick(0);
            return snapshot(r, t, BUF + 0x100, AVAIL) + ", isr " + d.rd(ISR, 1);
        };
        byte[] rec = saveLoadAndCompare(a.r, a.t, b.r, b.t, farThen);
        assertFalse(endsWithBrokenSection(rec, 0) || endsWithBrokenSection(rec, 1));
        // The entropy device's rings moved beyond RAM after a working setup, at status 0 and 3.
        for (int st : new int[] {0, 3}) {
            VirtioPciDevice rta = new VirtioPciDevice(new VirtioRng(new Random(8)));
            VirtioPciDevice rtb = new VirtioPciDevice(new VirtioRng(new Random(8)));
            Rig rra = rigWith(rta);
            Rig rrb = rigWith(rtb);
            Legacy l = new Legacy(rra, 0);
            if (st != 0) {
                l.status(st);
            }
            clearRings(rra, pa);
            l.pfn(pa >>> 12);
            l.pfn(RAM >>> 12);
            assertFalse(rta.isBroken());
            Continuation rngThen = (r, t) -> {
                Legacy ll = new Legacy(r, 0);
                ll.pfn(pa >>> 12);
                ll.desc(pa, 0, BUF, 16, WRITE, 0);
                ll.offer(pa, 8, 0);
                ll.status(7);
                return snapshot(r, t, BUF, Legacy.used(pa, 8)) + ", isr " + ll.isr();
            };
            rec = saveLoadAndCompare(rra, rta, rrb, rtb, rngThen);
            assertFalse(endsWithBrokenSection(rec, 0) || endsWithBrokenSection(rec, 1));
        }
    }

    static void clearRings(Rig r, long pa) {
        r.mem.fill(pa, 0x2000, (byte) 0);
    }

    /** The optional sections are checked: unknown, malformed or repeated ones fail the load. */
    @Test
    void savedSectionsAreChecked() throws IOException {
        VirtioPciDevice t = new VirtioPciDevice(new Echo());
        rigWith(t);
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        t.saveState(new java.io.DataOutputStream(bo));
        byte[] base = bo.toByteArray();
        byte[] one = {'B', 'R', 'K', 'N', 0, 0, 0, 1, 1};
        VirtioPciDevice u = new VirtioPciDevice(new Echo());
        rigWith(u);
        u.loadState(new java.io.DataInputStream(new java.io.ByteArrayInputStream(concat(base, one))));
        assertTrue(u.isBroken());
        u.loadState(new java.io.DataInputStream(new java.io.ByteArrayInputStream(base)));
        assertFalse(u.isBroken());
        byte[][] bad = {
            {'X', 'X', 'X', 'X', 0, 0, 0, 0},
            {'B', 'R', 'K', 'N', 0, 0, 0, 2, 1, 0},
            {'B', 'R', 'K', 'N', 0, 0, 0, 1, 2},
            concat(one, one),
        };
        for (byte[] tail : bad) {
            assertThrows(org.boxtheta.javapower.core.StateFormatException.class, () -> u.loadState(
                    new java.io.DataInputStream(new java.io.ByteArrayInputStream(concat(base, tail)))),
                    java.util.HexFormat.of().formatHex(tail));
        }
        assertThrows(java.io.EOFException.class, () -> u.loadState(new java.io.DataInputStream(
                new java.io.ByteArrayInputStream(concat(base, new byte[] {'B', 'R', 'K'})))));
    }

    /**
     * Values a corrupt state file could hold that no register write produces are refused at
     * load: a queue select that is negative or above 0xffff (it indexes the queues), a status
     * above 0xff, a generation above 0xff, ISR bits other than the two. Feature selects are
     * unsigned, as in QEMU, so any value a guest writes is harmless.
     */
    @Test
    void corruptRegisterValuesAreRefusedAtLoad() throws IOException {
        VirtioPciDevice t = new VirtioPciDevice(new Echo());
        Rig r = rigWith(t);
        Driver d = new Driver(r);
        d.enableBar(0);
        d.wr(COMMON, 4, 0xffffffffL);
        assertEquals(0, d.rd(COMMON + 4, 4));
        d.wr(COMMON + 8, 4, 0x80000000L);
        d.wr(COMMON + 0xc, 4, 0x1234);
        assertEquals(0, d.rd(COMMON + 0xc, 4));
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        t.saveState(new java.io.DataOutputStream(bo));
        byte[] base = bo.toByteArray();
        // Offsets of the status, the queue select, the generation and the ISR.
        int[][] bad = {{0, 0x100}, {28, -1}, {28, 0x10000}, {32, 0x100}, {36, 4}};
        for (int[] b : bad) {
            byte[] c = base.clone();
            java.nio.ByteBuffer.wrap(c).putInt(b[0], b[1]);
            VirtioPciDevice u = new VirtioPciDevice(new Echo());
            rigWith(u);
            assertThrows(org.boxtheta.javapower.core.StateFormatException.class,
                    () -> u.loadState(new java.io.DataInputStream(new java.io.ByteArrayInputStream(c))),
                    b[0] + " " + b[1]);
        }
        VirtioPciDevice u = new VirtioPciDevice(new Echo());
        rigWith(u);
        u.loadState(new java.io.DataInputStream(new java.io.ByteArrayInputStream(base)));
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] c = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, c, a.length, b.length);
        return c;
    }

    // "PCI " records written by the code before the broken flag existed, for machines built and
    // driven as statesWithoutBrokenDevicesAreUnchanged does.
    static final String BEFORE_MODERN_IN_FLIGHT =
            "0000000100000000f41a5e10060010000100ff0000000000000000000000000000000000000000000c00000000210000" +
            "00000000f41a001100000000840000000000000000010000090010010400000000000000001000000940100304000000" +
            "001000000010000009501004040000000020000000100000096014020400000000300000001000000400000009701405" +
            "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
            "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
            "00000000000000000000000000000000000000000000000001000000860000000f000000000000000100000001200000" +
            "000000000120000000000000000000000000000001000100000002000000080000000000100000000000000010100000" +
            "000000001020000100030001010000000200000004000000080000000000000000000000000000000000000000000000" +
            "00000000000001000000000000000400000000";
    static final String BEFORE_MODERN_LOOP =
            "0000000100000000f41a5e10060010000100ff0000000000000000000000000000000000000000000c00000000210000" +
            "00000000f41a001100000000840000000000000000010000090010010400000000000000001000000940100304000000" +
            "001000000010000009501004040000000020000000100000096014020400000000300000001000000400000009701405" +
            "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
            "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
            "00000000000000000000000000000000000000000000000001000000820000004f000000000000000100000001000000" +
            "000000000100000000000000000000000000000002000100000002000000080000000000100000000000000010100000" +
            "000000001020000100010000010000000000000008000000000000000000000000000000000000000000000000000000" +
            "000001000000000000000400000000";
    static final String BEFORE_RNG_FRESH =
            "0000000100000000f41a0510000010000000ff0000000000010000000000000000000000000000000c00000000000000" +
            "00000000f41a040000000000840000000000000000010000090010010400000000000000001000000940100304000000" +
            "001000000010000009501004040000000020000000100000096014020400000000300000001000000400000009701405" +
            "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
            "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
            "000000000000000000000000000000000000000000000000000000005800000000000000000000000000000000000000" +
            "000000000000000000000000000000000000000000000100000001000000080000000000000000000000000000000000" +
            "000000000000000000000000010000000000000000";
    static final String BEFORE_LEGACY_RNG =
            "0000000100000000f41a0510050010000000ff0000000000011000000000000000000000000000000c00000000000000" +
            "00000000f41a040000000000840000000000000000010000090010010400000000000000001000000940100304000000" +
            "001000000010000009501004040000000020000000100000096014020400000000300000001000000400000009701405" +
            "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
            "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
            "000000000000000000000000000000000000000000000000010000005800000007000000000000000000000000000000" +
            "000000000000000000000000000000000000000001010100000001000000080000000000100000000000000010008000" +
            "000000001010000100010001010000000000000000";
    static final String BEFORE_RNG_NO_NOTIFY =
            "0000000100000000f41a0510060010000000ff0000000000010000000000000000000000000000000c00000000210000" +
            "00000000f41a040000000000840000000000000000010000090010010400000000000000001000000940100304000000" +
            "001000000010000009501004040000000020000000100000096014020400000000300000001000000400000009701405" +
            "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
            "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
            "00000000000000000000000000000000000000000000000001000000580000000f000000000000000100000001000000" +
            "000000000100000000000000000000000000000001000100000001000000080000000000100000000000000010100000" +
            "000000001020000100010001000000000000000000";

    /**
     * Machines without a broken device write the state they wrote before the broken flag
     * existed, byte for byte. A broken VERSION_1 device writes no section either: only its ISR
     * (both bits now, as QEMU's virtio_error sets) and its configuration generation (which
     * QEMU advances) differ.
     */
    @Test
    void statesWithoutBrokenDevicesAreUnchanged() throws IOException {
        java.util.HexFormat hex = java.util.HexFormat.of();
        // A modern device with requests in flight and event indices.
        {
            Echo e = new Echo();
            e.autoServe = false;
            Rig r = rig(e);
            Driver d = new Driver(r);
            d.enableBar(0);
            d.init(f(32, 29), 8);
            for (int i = 0; i < 3; i++) {
                d.desc(DESC, 2 * i, BUF + i, 1, Virtqueue.DESC_F_NEXT, 2 * i + 1);
                d.desc(DESC, 2 * i + 1, BUF + 0x100 + i, 1, Virtqueue.DESC_F_WRITE, 0);
                d.offer(2 * i, 8);
            }
            e.queue(0).pop();
            VirtqueueRequest b = e.queue(0).pop();
            e.queue(0).pop();
            b.complete(0);
            assertEquals(BEFORE_MODERN_IN_FLIGHT, hex.formatHex(pciRecord(MachineStateTest.save(r.m))));
        }
        // A fresh entropy device.
        {
            Rig r = new Rig(new MachineConfig().ram(RAM).addPciDevice(new VirtioPciDevice(new VirtioRng(new Random(1)))));
            assertEquals(BEFORE_RNG_FRESH, hex.formatHex(pciRecord(MachineStateTest.save(r.m))));
        }
        // A legacy entropy device that served a request.
        {
            Rig r = new Rig(new MachineConfig().ram(RAM).addPciDevice(new VirtioPciDevice(new VirtioRng(new Random(9)))));
            PciTest.put(r, 0, 0x10, 4, 0x1000);
            PciTest.put(r, 0, 4, 2, PciDevice.COMMAND_IO | PciDevice.COMMAND_MASTER);
            long io = Phb.IO_WIN + 0x1000;
            Driver d = new Driver(r);
            d.wr(io + VirtioPciDevice.L_STATUS, 1, 3);
            d.wr(io + VirtioPciDevice.L_GUEST_FEATURES, 4, 0);
            r.mem.fill(DESC, 0x3000, (byte) 0);
            d.wr(io + VirtioPciDevice.L_QUEUE_PFN, 4, DESC >>> 12);
            d.wr(io + VirtioPciDevice.L_STATUS, 1, 7);
            r.mem.write64be(DESC, BUF);
            r.mem.write32be(DESC + 8, 16);
            r.mem.write16be(DESC + 12, Virtqueue.DESC_F_WRITE);
            r.mem.write16be(DESC + 128 + 2, 1);
            d.wr(io + VirtioPciDevice.L_QUEUE_NOTIFY, 2, 0);
            assertEquals(BEFORE_LEGACY_RNG, hex.formatHex(pciRecord(MachineStateTest.save(r.m))));
        }
        // A modern entropy device that served a request, notifications off.
        {
            VirtioRng rng = new VirtioRng(new Random(5));
            Rig r = new Rig(new MachineConfig().ram(RAM).addPciDevice(new VirtioPciDevice(rng)));
            Driver d = new Driver(r);
            d.enableBar(0);
            d.init(f(32), 8);
            d.desc(DESC, 0, BUF, 64, Virtqueue.DESC_F_WRITE, 0);
            d.offer(0, 8);
            d.kick(0);
            rng.queue(0).setNotifications(false);
            assertEquals(BEFORE_RNG_NO_NOTIFY, hex.formatHex(pciRecord(MachineStateTest.save(r.m))));
        }
        // A VERSION_1 device broken by a descriptor loop.
        {
            Echo e = new Echo();
            VirtioPciDevice t = new VirtioPciDevice(e);
            Rig r = rigWith(t);
            Driver d = new Driver(r);
            d.enableBar(0);
            d.init(f(32), 8);
            d.desc(DESC, 0, BUF, 2, Virtqueue.DESC_F_NEXT, 1);
            d.desc(DESC, 1, BUF, 2, Virtqueue.DESC_F_NEXT, 0);
            d.offer(0, 8);
            d.kick(0);
            byte[] rec = pciRecord(MachineStateTest.save(r.m));
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            t.saveState(new java.io.DataOutputStream(bo));
            int blob = rec.length - bo.size();
            byte[] want = hex.parseHex(BEFORE_MODERN_LOOP);
            // Status, two selects, two feature words, queue select, then the generation and the ISR.
            int genAt = blob + 4 + 4 + 4 + 8 + 8 + 4;
            assertEquals(0, want[genAt + 3]);
            assertEquals(VirtioPciDevice.ISR_CONFIG, want[genAt + 7]);
            want[genAt + 3] = 1;
            want[genAt + 7] = VirtioPciDevice.ISR_QUEUE | VirtioPciDevice.ISR_CONFIG;
            assertEquals(hex.formatHex(want), hex.formatHex(rec));
        }
    }
}
