package org.boxtheta.javapower.app;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.boxtheta.javapower.Emulator;
import org.boxtheta.javapower.core.CpuState;
import org.boxtheta.javapower.core.Spr;
import org.boxtheta.javapower.cpu.Interpreter;
import org.boxtheta.javapower.firmware.slof.SlofFirmware;
import org.boxtheta.javapower.papr.CharBackend;
import org.boxtheta.javapower.papr.DatagramNetBackend;
import org.boxtheta.javapower.papr.Machine;
import org.boxtheta.javapower.papr.MachineConfig;
import org.boxtheta.javapower.papr.NetBackend;
import org.boxtheta.javapower.papr.PaprLog;
import org.boxtheta.javapower.papr.ScsiDisk;
import org.boxtheta.javapower.papr.StdioCharBackend;
import org.boxtheta.javapower.papr.TeeCharBackend;
import org.boxtheta.javapower.papr.VirtioPciDevice;
import org.boxtheta.javapower.papr.VirtioRng;
import org.boxtheta.javapower.wsconsole.WsConsole;
import org.boxtheta.javapower.wsconsole.WsConsoleOptions;
import org.boxtheta.javapower.wsconsole.WsConsoleServer;

/** Command-line front end: boots a pseries guest with the console on stdin/stdout. */
public final class Main {
    private Main() {}

    /** Seed and time of day used by {@code --deterministic}, so runs repeat exactly. */
    private static final long DETERMINISTIC_SEED = 1;
    private static final Instant DETERMINISTIC_TIME = Instant.parse("2026-01-01T00:00:00Z");

    static final String USAGE = "usage: javapower [--ram MiB] [--smp n] [--firmware slof.bin] [--disk img]"
            + " [--disk4k img] [--cdrom iso|empty] [--removable img|empty]... [--media tcp:[host:]port]"
            + " [--clock-scale f] [--deterministic] [--icount-shift n]"
            + " [--max-insns n] [--log-interrupts] [--status-secs n] [--jit off|blocks|regions] [--no-code-sharing]"
            + " [--persistent] [--load-state file] [--save-state file]"
            + " [--console tcp:[host:]port[,name=NAME] | --console ws[,name=NAME]]..."
            + " [--ws [host:]port[,token=T][,origin=O]...]"
            + " [--net dgram,local=host:port,remote=host:port[,mac=xx:xx:xx:xx:xx:xx] | --net none[,mac=...]]"
            + " [--virtio-rng] [--test-mmio addr]";

    public static void main(String[] args) throws Exception {
        StdioCharBackend stdio = new StdioCharBackend();
        MachineConfig cfg = new MachineConfig().console(stdio).logSink(PaprLog.printTo(System.err));
        // Consoles after the first; closed at exit (the machine closes those it started).
        java.util.List<SocketConsole> sockets = new java.util.ArrayList<>();
        // The media control port of --media, if any; closed at exit.
        java.util.List<MediaControl> media = new java.util.ArrayList<>();
        // The WebSocket console server of --ws, if any; closed last, after the machine has closed
        // its consoles.
        java.util.List<WsConsoleServer> ws = new java.util.ArrayList<>();
        try {
            run(args, cfg, stdio, sockets, media, ws);
        } finally {
            for (SocketConsole c : sockets) {
                c.close();
            }
            for (MediaControl c : media) {
                c.close();
            }
            for (WsConsoleServer w : ws) {
                w.close();
            }
        }
    }

    private static void run(String[] args, MachineConfig cfg, StdioCharBackend stdio,
            java.util.List<SocketConsole> sockets, java.util.List<MediaControl> media,
            java.util.List<WsConsoleServer> ws) throws Exception {
        Interpreter.Clock clock = Interpreter.Clock.WALL;
        long maxInsns = Long.MAX_VALUE;
        int icountShift = 0;
        double clockScale = 1.0;
        int smp = 1;
        boolean logInterrupts = false;
        int statusSecs = 0;
        String jit = "regions";
        boolean shareCode = true;
        Path firmware = null;
        boolean persistent = false;
        Path loadState = null;
        Path saveState = null;
        java.util.List<MachineConfig.Disk> disks = new java.util.ArrayList<>();
        // The drives with removable media, CD-ROMs included, for --media and the guest's eject.
        java.util.List<MachineConfig.Disk> drives = new java.util.ArrayList<>();
        int virtioRngs = 0;
        // The --console consoles in command-line order, which is the order of their unit addresses.
        java.util.List<ConsoleSlot> consoles = new java.util.ArrayList<>();
        // --ws, if given; the server is started only once the whole command line has been read.
        WsSpec wsSpec = null;
        try {
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--ram" -> cfg.ram(Long.parseLong(args[++i]) << 20);
                    case "--smp" -> smp = Integer.parseInt(args[++i]);
                    case "--firmware" -> firmware = Path.of(args[++i]);
                    case "--disk" -> disks.add(cfg.addDisk(Path.of(args[++i])));
                    case "--disk4k" -> disks.add(cfg.addDisk(Path.of(args[++i])).blockSize(4096).physicalBlockSize(4096));
                    case "--persistent" -> persistent = true;
                    case "--load-state" -> loadState = Path.of(args[++i]);
                    case "--save-state" -> saveState = Path.of(args[++i]);
                    case "--cdrom" -> {
                        String iso = args[++i];
                        drives.add(iso.equals("empty") ? cfg.addDisk(ScsiDisk.Type.CDROM, null)
                                : cfg.addCdrom(Path.of(iso)));
                    }
                    case "--removable" -> {
                        String image = args[++i];
                        if (image.equals("empty")) {
                            drives.add(cfg.addRemovableDisk());
                        } else {
                            MachineConfig.Disk d = cfg.addRemovableDisk(Path.of(image));
                            disks.add(d); // --persistent applies
                            drives.add(d);
                        }
                    }
                    case "--media" -> {
                        String spec = args[++i];
                        if (!spec.startsWith("tcp:") || !media.isEmpty()) {
                            throw new IllegalArgumentException("--media takes tcp:[host:]port, once");
                        }
                        try {
                            media.add(new MediaControl(spec.substring(4)));
                        } catch (IOException | RuntimeException e) {
                            throw new IllegalArgumentException("--media " + spec + ": cannot listen: " + e.getMessage(), e);
                        }
                    }
                    case "--clock-scale" -> clockScale = Double.parseDouble(args[++i]);
                    case "--deterministic" -> clock = Interpreter.Clock.DETERMINISTIC;
                    case "--icount-shift" -> icountShift = Integer.parseInt(args[++i]);
                    case "--max-insns" -> maxInsns = Long.parseLong(args[++i]);
                    case "--log-interrupts" -> logInterrupts = true;
                    case "--status-secs" -> statusSecs = Integer.parseInt(args[++i]);
                    case "--jit" -> {
                        jit = args[++i];
                        if (!jit.equals("off") && !jit.equals("blocks") && !jit.equals("regions")) {
                            throw new IllegalArgumentException("--jit takes off, blocks or regions");
                        }
                    }
                    case "--no-code-sharing" -> shareCode = false;
                    case "--console" -> consoles.add(addConsole(cfg, args[++i]));
                    case "--ws" -> {
                        String spec = args[++i];
                        if (wsSpec != null) {
                            throw new IllegalArgumentException("--ws takes [host:]port[,token=T][,origin=O]..., once");
                        }
                        wsSpec = WsSpec.parse(spec);
                    }
                    case "--net" -> addNetwork(cfg, args[++i]);
                    case "--test-mmio" -> {
                        long base = Long.decode(args[++i]);
                        cfg.addMmio("test-mmio", base, TestMmio.SIZE, new TestMmio(base)).compatible("javapower,test-mmio");
                    }
                    case "--virtio-rng" -> virtioRngs++;
                    default -> throw new IllegalArgumentException("unknown option " + args[i]);
                }
            }
            cfg.cpus(smp);
            for (MachineConfig.Disk d : disks) {
                d.persistent(persistent);
            }
            if (clock == Interpreter.Clock.DETERMINISTIC && (smp != 1 || clockScale != 1.0)) {
                throw new IllegalArgumentException("--deterministic needs --smp 1 and no --clock-scale");
            }
            if (wsSpec == null && consoles.stream().anyMatch(c -> c.spec.ws())) {
                throw new IllegalArgumentException("--console ws needs --ws");
            }
            setUpConsoles(cfg, stdio, consoles, wsSpec, sockets, ws);
        } catch (RuntimeException e) {
            System.err.println("javapower: " + e.getMessage());
            System.err.println(USAGE);
            return;
        }
        // The SLOF image bundled with the CLI unless --firmware names another.
        if (firmware != null) {
            cfg.firmware(firmware);
        } else {
            cfg.firmware(SlofFirmware.image());
        }
        Long seed = null;
        if (clock == Interpreter.Clock.DETERMINISTIC) {
            // Pin every source of entropy and time of day, so the same command repeats exactly.
            cfg.random(new Random(DETERMINISTIC_SEED)).clock(Clock.fixed(DETERMINISTIC_TIME, ZoneOffset.UTC));
            seed = DETERMINISTIC_SEED;
        }
        // virtio-rng-pci devices in slots 0, 1, ...; seeded too under --deterministic.
        java.util.List<VirtioRng> rngs = new java.util.ArrayList<>();
        for (int k = 0; k < virtioRngs; k++) {
            VirtioRng rng = seed != null ? new VirtioRng(new Random(seed + 1 + k)) : new VirtioRng();
            cfg.addPciDevice(new VirtioPciDevice(rng));
            rngs.add(rng);
        }

        Emulator emulator;
        try {
            emulator = new Emulator(cfg, clock, clockScale, seed);
        } catch (OutOfMemoryError e) {
            System.err.println("javapower: " + e.getMessage());
            return;
        }
        if (saveState != null && !persistent && !disks.isEmpty()) {
            System.err.println("[javapower] warning: the disks are snapshots whose writes are discarded at exit;"
                    + " use --persistent so they match the saved state");
        }
        CountDownLatch saved = new CountDownLatch(1);
        try (Emulator emu = emulator) {
            // A medium the guest ejects leaves a removable disk drive (a CD stays in its open
            // tray, as before); --media changes media from outside.
            java.util.List<ScsiDisk> scsiDrives = new java.util.ArrayList<>();
            for (MachineConfig.Disk d : drives) {
                ScsiDisk drive = emu.machine().disk(d);
                if (drive.type() == ScsiDisk.Type.REMOVABLE) {
                    MediaControl.ejectForGuest(drive);
                }
                scsiDrives.add(drive);
            }
            for (MediaControl c : media) {
                c.start(scsiDrives);
                System.err.printf("[javapower] media control on %s%n", c.address());
            }
            // Before a load: the timebase and decrementer of a loaded state are converted to
            // the clock and icount shift the CPUs have then.
            for (Interpreter interp : emu.interpreters()) {
                int n = interp.state().index;
                interp.icountShift = icountShift;
                // Compilation tiers (for debugging; results are identical either way).
                interp.compileBlocks = !jit.equals("off");
                interp.compileRegions = jit.equals("regions");
                interp.shareCode = shareCode;
                interp.unimplementedHook = (s, pc, insn, key) -> System.err.printf(
                        "[cpu%d] unimplemented %s insn=%08x pc=%x msr=%x%n", n, key, insn, pc, s.msr);
                if (logInterrupts) {
                    interp.interruptHook = (s, vector, srr0) -> System.err.printf(
                            "[cpu%d] interrupt %x srr0=%x icount=%d%n", n, vector, srr0, s.icount);
                }
            }
            if (loadState != null) {
                long t0 = System.nanoTime();
                try (InputStream in = open(loadState)) {
                    emu.loadState(in);
                } catch (IOException e) {
                    System.err.println("javapower: cannot load " + loadState + ": " + e.getMessage());
                    return;
                }
                System.err.printf("[javapower] loaded %s in %d ms%n", loadState, (System.nanoTime() - t0) / 1_000_000);
            }
            if (saveState != null) {
                // SIGTERM or SIGINT: stop the guest; the main thread saves it, then exits.
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    emu.stop();
                    try {
                        saved.await(10, TimeUnit.MINUTES);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }, "javapower-save-on-exit"));
            }
            Thread status = statusSecs > 0 ? startStatus(emu, statusSecs) : null;
            Machine.ShutdownReason why;
            try {
                why = emu.run(maxInsns);
            } finally {
                if (status != null) {
                    status.interrupt();
                }
            }
            Machine m = emu.machine();
            System.out.flush();
            if (saveState != null) {
                if (why == Machine.ShutdownReason.NONE) {
                    save(emu, saveState);
                } else {
                    System.err.printf("%n[javapower] guest stopped (%s): no state saved%n", why);
                }
            }
            CpuState cpu = emu.cpu();
            long total = 0;
            for (CpuState c : emu.cpus()) {
                total += c.icount;
            }
            System.err.printf("%n[javapower] stopped: reason=%s %s icount=%d (all CPUs %d) pc=%x msr=%x%n",
                    why, m.shutdownMessage() == null ? "" : m.shutdownMessage(), cpu.icount, total, cpu.pc, cpu.msr);
            if (emu.cpuCount() > 1) {
                System.err.printf("[javapower] tlb shootdowns=%d wait=%dms%n", emu.domain().tlbShootdowns(),
                        emu.domain().tlbShootdownWaitNanos() / 1_000_000);
            }
            for (int k = 0; k < rngs.size(); k++) {
                System.err.printf("[javapower] virtio-rng in PCI slot %d: %d bytes served%n", k, rngs.get(k).bytesServed());
            }
            for (Map.Entry<String, Long> e : emu.unimplementedInstructions().entrySet()) {
                System.err.printf("[javapower] unimplemented %s x%d%n", e.getKey(), e.getValue());
            }
            // Hypercalls, RTAS tokens and other platform requests the guest made that we lack.
            for (Map.Entry<String, Long> e : emu.log().unimplementedCounts().entrySet()) {
                System.err.printf("[javapower] unimplemented %s x%d%n", e.getKey(), e.getValue());
            }
            // Workarounds for known guest bugs that took effect (docs/guest-quirks.md).
            for (String q : emu.appliedQuirks()) {
                System.err.printf("[javapower] guest quirk %s%n", q);
            }
        } finally {
            saved.countDown(); // also when the run or the save failed
        }
    }

    /**
     * A network device from a {@code --net} specification: {@code dgram,local=host:port,remote=host:port}
     * (one frame per UDP datagram, as QEMU's {@code -netdev dgram} with inet addresses) or
     * {@code none} (a device whose cable leads nowhere), either followed by {@code ,mac=address}.
     */
    private static void addNetwork(MachineConfig cfg, String spec) {
        String[] parts = spec.split(",");
        String local = null;
        String remote = null;
        String mac = null;
        for (int k = 1; k < parts.length; k++) {
            int eq = parts[k].indexOf('=');
            String key = eq < 0 ? parts[k] : parts[k].substring(0, eq);
            String value = eq < 0 ? "" : parts[k].substring(eq + 1);
            switch (key) {
                case "local" -> local = value;
                case "remote" -> remote = value;
                case "mac" -> mac = value;
                default -> throw new IllegalArgumentException("--net: unknown option " + parts[k]);
            }
        }
        NetBackend backend;
        switch (parts[0]) {
            case "dgram" -> {
                if (local == null || remote == null) {
                    throw new IllegalArgumentException("--net dgram needs local=host:port and remote=host:port");
                }
                try {
                    backend = new DatagramNetBackend(socketAddress(local), socketAddress(remote));
                } catch (IOException e) {
                    throw new IllegalArgumentException("--net: cannot bind " + local + ": " + e.getMessage(), e);
                }
            }
            case "none" -> {
                if (local != null || remote != null) {
                    throw new IllegalArgumentException("--net none takes no addresses");
                }
                backend = new NetBackend() {
                    @Override
                    public void transmit(byte[] frame) {
                    }

                    @Override
                    public void start(FrameSink sink) {
                    }
                };
            }
            default -> throw new IllegalArgumentException("--net takes dgram,... or none, got " + parts[0]);
        }
        MachineConfig.Network n = cfg.addNetwork(backend);
        if (mac != null) {
            n.mac(mac);
        }
    }

    /** {@code host:port} or {@code [ipv6]:port}. */
    private static InetSocketAddress socketAddress(String s) {
        int colon = s.lastIndexOf(':');
        if (colon <= 0) {
            throw new IllegalArgumentException("--net: not host:port: " + s);
        }
        String host = s.substring(0, colon);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        int port = Integer.parseInt(s.substring(colon + 1));
        InetSocketAddress a = new InetSocketAddress(host, port);
        if (a.isUnresolved()) {
            throw new IllegalArgumentException("--net: unknown host " + host);
        }
        return a;
    }

    /**
     * For testing only ({@code --test-mmio addr}): 4 KiB of big-endian scratch registers at
     * {@code addr}, described in the device tree as {@code /test-mmio@addr}, compatible
     * {@code javapower,test-mmio}. The word at offset 0 reads 0x4a504d4d ("JPMM") and ignores
     * stores; the rest reads back what was stored. Every access is printed to stderr, so a guest
     * check can see what reached the device.
     */
    static final class TestMmio implements org.boxtheta.javapower.core.MmioHandler {
        static final int SIZE = 0x1000;
        static final long ID = 0x4a504d4dL;
        private final long base;
        private final byte[] regs = new byte[SIZE];

        TestMmio(long base) {
            this.base = base;
            for (int k = 0; k < 4; k++) {
                regs[k] = (byte) (ID >>> (24 - 8 * k));
            }
        }

        @Override
        public synchronized long read(long offset, int size) {
            long v = 0;
            for (int k = 0; k < size; k++) {
                v = (v << 8) | (regs[(int) offset + k] & 0xff);
            }
            log("load ", offset, size, v);
            return v;
        }

        @Override
        public synchronized void write(long offset, int size, long value) {
            log("store", offset, size, value);
            for (int k = size - 1; k >= 0; k--, value >>>= 8) {
                if (offset + k >= 4) {
                    regs[(int) offset + k] = (byte) value;
                }
            }
        }

        private void log(String what, long offset, int size, long v) {
            System.err.printf("[javapower] test-mmio %s %d bytes at 0x%x: 0x%x (%s)%n", what, size, base + offset, v,
                    Thread.currentThread().getName());
        }
    }

    /** A {@code --console} specification: {@code tcp:[host:]port[,name=NAME]} or {@code ws[,name=NAME]}. */
    record ConsoleSpec(boolean ws, String address, String name) {
        static ConsoleSpec parse(String spec) {
            // Empty parts are kept, so that a stray comma is an unknown option as in rhyp.
            String[] parts = spec.split(",", -1);
            boolean ws = parts[0].equals("ws");
            if (!ws && !parts[0].startsWith("tcp:")) {
                throw new IllegalArgumentException(
                        "--console takes tcp:[host:]port[,name=NAME] or ws[,name=NAME], got " + spec);
            }
            String name = null;
            for (int k = 1; k < parts.length; k++) {
                if (!parts[k].startsWith("name=")) {
                    throw new IllegalArgumentException("--console: unknown option " + parts[k]);
                }
                name = parts[k].substring(5);
            }
            return new ConsoleSpec(ws, ws ? null : parts[0].substring(4), name);
        }
    }

    /**
     * {@code --console tcp:[host:]port[,name=NAME]}: another console, on a TCP port (loopback
     * unless a host is given), optionally named; or {@code --console ws[,name=NAME]}: another
     * console only the WebSocket server of {@code --ws} reaches. The console takes its unit
     * address now; its backend (and the TCP port) and its name come once the whole command line
     * has been read ({@link #setUpConsoles}).
     */
    static ConsoleSlot addConsole(MachineConfig cfg, String spec) {
        ConsoleSlot slot = new ConsoleSlot(ConsoleSpec.parse(spec), spec);
        slot.console = cfg.addConsole(slot);
        slot.unitAddress = slot.console.unitAddress();
        return slot;
    }

    /**
     * Give the consoles their backends once the command line has been read, in command-line
     * order: first the WebSocket server of {@code wsSpec}, if any, with the first console (which
     * stays on standard input and output) as {@code /console/0}; then each {@code --console}, a
     * TCP console listening on its port (and also on the server when there is one) or a console
     * on the server only. The server, the TCP consoles and the lines saying where each is go in
     * that order, so the server's console numbers follow the unit addresses. Each console is
     * named (for the guest) after it is registered with the server, so a name two consoles share
     * is reported by the server, as in rhyp. Returns the first console's backend.
     */
    static CharBackend setUpConsoles(MachineConfig cfg, StdioCharBackend stdio, java.util.List<ConsoleSlot> consoles,
            WsSpec wsSpec, java.util.List<SocketConsole> sockets, java.util.List<WsConsoleServer> ws) {
        WsConsoleServer server = null;
        CharBackend first = stdio;
        if (wsSpec != null) {
            server = startWs(wsSpec);
            ws.add(server);
            first = new TeeCharBackend(stdio, server.addConsole());
            cfg.console(first);
        }
        for (ConsoleSlot c : consoles) {
            String name = c.spec.name();
            String label = name == null ? "" : " (" + name + ")";
            if (c.spec.ws()) {
                WsConsole w = server.addConsole(name);
                c.bind(w);
                c.console.name(name);
                System.err.printf("[javapower] console vty@%x%s on WebSocket %s%n", c.unitAddress, label, w.path());
                continue;
            }
            SocketConsole s;
            try {
                s = new SocketConsole(c.spec.address());
            } catch (IOException | RuntimeException e) {
                throw new IllegalArgumentException("--console " + c.text + ": cannot listen: " + e.getMessage(), e);
            }
            sockets.add(s);
            c.bind(server == null ? s : new TeeCharBackend(s, server.addConsole(name)));
            c.console.name(name);
            System.err.printf("[javapower] console vty@%x%s on %s%n", c.unitAddress, label, s.address());
        }
        return first;
    }

    /** A {@code --ws [host:]port[,token=T][,origin=O]...} specification. */
    record WsSpec(String spec, String host, int port, String token, java.util.List<String> origins) {
        static WsSpec parse(String spec) {
            // Empty parts are kept, so that a stray comma is an unknown option as in rhyp.
            String[] parts = spec.split(",", -1);
            String addr = parts[0];
            int colon = addr.lastIndexOf(':');
            String host = colon < 0 ? "127.0.0.1" : addr.substring(0, colon);
            String portText = colon < 0 ? addr : addr.substring(colon + 1);
            if (host.startsWith("[") && host.endsWith("]") && host.length() >= 2) {
                host = host.substring(1, host.length() - 1);
            }
            int port;
            try {
                port = Integer.parseInt(portText);
            } catch (NumberFormatException e) {
                port = -1;
            }
            if (port < 0 || port > 0xffff) {
                throw new IllegalArgumentException("--ws: not a port: " + portText);
            }
            String token = null;
            java.util.List<String> origins = new java.util.ArrayList<>();
            for (int k = 1; k < parts.length; k++) {
                String p = parts[k];
                if (p.startsWith("token=")) {
                    if (p.length() == 6) {
                        throw new IllegalArgumentException("--ws: the token is empty");
                    }
                    token = p.substring(6);
                } else if (p.startsWith("origin=")) {
                    origins.add(p.substring(7));
                } else {
                    throw new IllegalArgumentException("--ws: unknown option " + p);
                }
            }
            return new WsSpec(spec, host.isEmpty() ? "127.0.0.1" : host, port, token, java.util.List.copyOf(origins));
        }
    }

    /** Start the WebSocket console server of {@code --ws}. */
    static WsConsoleServer startWs(WsSpec w) {
        WsConsoleOptions o = new WsConsoleOptions().token(w.token());
        for (String origin : w.origins()) {
            o.allowOrigin(origin);
        }
        WsConsoleServer server;
        try {
            server = WsConsoleServer.bind(w.host(), w.port(), o);
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("--ws " + w.spec() + ": cannot listen: " + e.getMessage(), e);
        }
        // The bound address, an IP address even when --ws named the host.
        InetSocketAddress addr = server.localAddress();
        System.err.println("[javapower] WebSocket console server on " + addressText(addr));
        String warning = wsWarning(w, addr);
        if (warning != null) {
            System.err.println(warning);
        }
        return server;
    }

    /** The shortest token {@code --ws} takes without a warning when it listens beyond loopback. */
    static final int MIN_TOKEN_LENGTH = 16;

    /**
     * The warning for a server reachable from other hosts without a token or with a short one,
     * or null. The warning does not repeat the token.
     */
    static String wsWarning(WsSpec w, InetSocketAddress bound) {
        if (bound.getAddress().isLoopbackAddress()) {
            return null;
        }
        if (w.token() == null) {
            return "[javapower] warning: --ws " + w.spec() + " has no token and is reachable from other hosts: a"
                    + " console is usually a root shell; requests that name this host by a host name get 403 unless"
                    + " --ws adds origin=http://<host>:" + bound.getPort() + " or a token";
        }
        if (w.token().codePointCount(0, w.token().length()) < MIN_TOKEN_LENGTH) {
            return "[javapower] warning: the --ws token is shorter than " + MIN_TOKEN_LENGTH + " characters and the"
                    + " server is reachable from other hosts, which may try tokens without limit: use at least "
                    + MIN_TOKEN_LENGTH + " random characters (openssl rand -hex 16)";
        }
        return null;
    }

    /**
     * {@code a} as {@code address:port}, with an IPv6 address in brackets and in its shortest form
     * (RFC 5952: lower case, no leading zeros, the longest run of two or more zero groups as
     * {@code ::}).
     */
    static String addressText(InetSocketAddress a) {
        if (!(a.getAddress() instanceof Inet6Address v6)) {
            return a.getAddress().getHostAddress() + ":" + a.getPort();
        }
        byte[] b = v6.getAddress();
        int[] g = new int[8];
        for (int k = 0; k < 8; k++) {
            g[k] = ((b[2 * k] & 0xff) << 8) | (b[2 * k + 1] & 0xff);
        }
        int bestStart = -1;
        int bestLen = 1;
        for (int k = 0; k < 8; ) {
            if (g[k] != 0) {
                k++;
                continue;
            }
            int start = k;
            while (k < 8 && g[k] == 0) {
                k++;
            }
            if (k - start > bestLen) {
                bestStart = start;
                bestLen = k - start;
            }
        }
        StringBuilder sb = new StringBuilder("[");
        for (int k = 0; k < 8; k++) {
            if (k == bestStart) {
                sb.append("::");
                k += bestLen - 1;
                continue;
            }
            if (k > 0 && k != bestStart + bestLen) {
                sb.append(':');
            }
            sb.append(Integer.toHexString(g[k]));
        }
        if (v6.getScopeId() != 0) {
            sb.append('%').append(v6.getScopeId());
        }
        return sb.append("]:").append(a.getPort()).toString();
    }

    /** A state file, gunzipped if its name ends in .gz. */
    private static InputStream open(Path p) throws IOException {
        InputStream in = new BufferedInputStream(Files.newInputStream(p), 1 << 16);
        return p.toString().endsWith(".gz") ? new GZIPInputStream(in, 1 << 16) : in;
    }

    /** Save to a temporary file next to {@code p}, then move it into place; gzip if the name ends in .gz. */
    private static void save(Emulator emu, Path p) throws IOException {
        long t0 = System.nanoTime();
        Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
        try (OutputStream f = new BufferedOutputStream(Files.newOutputStream(tmp), 1 << 16);
                OutputStream out = p.toString().endsWith(".gz") ? new GZIPOutputStream(f, 1 << 16) : f) {
            emu.saveState(out);
        }
        Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        System.err.printf("%n[javapower] saved %s (%d bytes) in %d ms%n", p, Files.size(p),
                (System.nanoTime() - t0) / 1_000_000);
    }

    /**
     * Progress report every {@code secs} seconds: one line per CPU with its instruction count,
     * rate and state (run, idle after H_CEDE, or stopped), plus a total. The snapshot is racy
     * (the CPU threads keep running), which is fine for progress reports.
     */
    private static Thread startStatus(Emulator emu, int secs) {
        long periodMs = secs * 1000L;
        int n = emu.cpuCount();
        return Thread.ofPlatform().daemon().name("status").start(() -> {
            long[] last = new long[n];
            long t0 = System.nanoTime();
            try {
                while (true) {
                    Thread.sleep(periodMs);
                    long elapsed = (System.nanoTime() - t0) / 1_000_000_000L;
                    long sum = 0;
                    long dsum = 0;
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < n; i++) {
                        CpuState c = emu.cpu(i);
                        long ic = c.icount;
                        long d = ic - last[i];
                        last[i] = ic;
                        sum += ic;
                        dsum += d;
                        String state = c.halted ? "stopped" : c.ceded ? "idle" : "run";
                        sb.append(String.format("[status] cpu%d icount=%d (+%d, %.1f MIPS) %s pc=%x msr=%x lr=%x pid=%x%n",
                                i, ic, d, d / (periodMs * 1000.0), state, c.pc, c.msr, c.lr, c.spr[Spr.PIDR]));
                    }
                    if (n > 1) {
                        sb.append(String.format("[status] t=%ds all icount=%d (+%d, %.1f MIPS)%n", elapsed, sum, dsum,
                                dsum / (periodMs * 1000.0)));
                    }
                    System.err.print(sb);
                }
            } catch (InterruptedException e) {
                // exit
            }
        });
    }
}
