package org.boxtheta.javapower.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.boxtheta.javapower.papr.BufferCharBackend;
import org.boxtheta.javapower.papr.CharBackend;
import org.boxtheta.javapower.papr.MachineConfig;
import org.boxtheta.javapower.papr.StdioCharBackend;
import org.boxtheta.javapower.papr.TeeCharBackend;
import org.boxtheta.javapower.wsconsole.WsConsole;
import org.boxtheta.javapower.wsconsole.WsConsoleServer;
import org.junit.jupiter.api.Test;

/**
 * The {@code --console} and {@code --ws} options: rhyp-cli's argument tests for them
 * ({@code consoles}, {@code websocket_server}, {@code usage_names_every_option}), and runs of the
 * CLI that check its messages and the console numbering.
 */
class WsOptionsTest {
    private static String err(Runnable r) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, r::run);
        return e.getMessage();
    }

    @Test
    void consoles() {
        assertEquals(new Main.ConsoleSpec(false, "host:5", "a.b"), Main.ConsoleSpec.parse("tcp:host:5,name=a.b"));
        assertEquals(new Main.ConsoleSpec(true, null, null), Main.ConsoleSpec.parse("ws"));
        assertEquals(new Main.ConsoleSpec(true, null, "x"), Main.ConsoleSpec.parse("ws,name=x"));
        assertEquals("--console takes tcp:[host:]port[,name=NAME] or ws[,name=NAME], got udp:1",
                err(() -> Main.ConsoleSpec.parse("udp:1")));
        assertEquals("--console: unknown option label=x", err(() -> Main.ConsoleSpec.parse("tcp:1,label=x")));
        // A stray comma is an empty option, as rhyp's split keeps it.
        assertEquals("--console: unknown option ", err(() -> Main.ConsoleSpec.parse("ws,")));
        assertEquals("--console: unknown option ", err(() -> Main.ConsoleSpec.parse("tcp:0,")));
        assertEquals("--console: unknown option ", err(() -> Main.ConsoleSpec.parse("ws,,name=x")));
        assertEquals("--console takes tcp:[host:]port[,name=NAME] or ws[,name=NAME], got ",
                err(() -> Main.ConsoleSpec.parse("")));
        assertEquals(new Main.ConsoleSpec(true, null, ""), Main.ConsoleSpec.parse("ws,name="));
    }

    @Test
    void websocketServer() {
        Main.WsSpec w = Main.WsSpec.parse("8023");
        assertEquals("127.0.0.1", w.host());
        assertEquals(8023, w.port());
        assertNull(w.token());
        w = Main.WsSpec.parse("0.0.0.0:0,token=s3cret,origin=http://a,origin=http://b");
        assertEquals("0.0.0.0", w.host());
        assertEquals(0, w.port());
        assertEquals("s3cret", w.token());
        assertEquals(List.of("http://a", "http://b"), w.origins());
        w = Main.WsSpec.parse("[::1]:9");
        assertEquals("::1", w.host());
        assertEquals(9, w.port());
        assertEquals("127.0.0.1", Main.WsSpec.parse(":7").host());
        assertEquals("--ws: not a port: x", err(() -> Main.WsSpec.parse("x")));
        assertEquals("--ws: not a port: 70000", err(() -> Main.WsSpec.parse("70000")));
        assertEquals("--ws: unknown option tls=1", err(() -> Main.WsSpec.parse("1,tls=1")));
        assertEquals("--ws: the token is empty", err(() -> Main.WsSpec.parse("1,token=")));
        assertEquals("--ws: unknown option ", err(() -> Main.WsSpec.parse("1,")));
    }

    @Test
    void usageNamesEveryOption() {
        for (String o : new String[] {"--ram", "--smp", "--firmware", "--disk ", "--disk4k", "--cdrom", "--removable",
            "--media", "--clock-scale", "--deterministic", "--icount-shift", "--max-insns", "--log-interrupts",
            "--status-secs", "--jit", "--no-code-sharing", "--persistent", "--load-state", "--save-state",
            "--console tcp:", "--console ws", "--ws ", "--net", "--virtio-rng", "--test-mmio"}) {
            assertTrue(Main.USAGE.contains(o), o);
        }
    }

    @Test
    void warningBeyondLoopbackWithoutToken() throws Exception {
        Main.WsSpec open = Main.WsSpec.parse("0.0.0.0:8023");
        InetSocketAddress any = new InetSocketAddress(InetAddress.getByName("0.0.0.0"), 8023);
        assertEquals("[javapower] warning: --ws 0.0.0.0:8023 has no token and is reachable from other hosts: a console"
                + " is usually a root shell; requests that name this host by a host name get 403 unless --ws adds"
                + " origin=http://<host>:8023 or a token", Main.wsWarning(open, any));
        assertNull(Main.wsWarning(Main.WsSpec.parse("0.0.0.0:8023,token=0123456789abcdef"), any));
        assertNull(Main.wsWarning(Main.WsSpec.parse("8023"),
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 8023)));
    }

    /** Not in rhyp: a token shorter than 16 characters beyond loopback is warned about, without showing it. */
    @Test
    void warningBeyondLoopbackWithAShortToken() throws Exception {
        InetSocketAddress any = new InetSocketAddress(InetAddress.getByName("::"), 8023);
        String w = Main.wsWarning(Main.WsSpec.parse("[::]:8023,token=0123456789abcde"), any);
        assertEquals("[javapower] warning: the --ws token is shorter than 16 characters and the server is reachable"
                + " from other hosts, which may try tokens without limit: use at least 16 random characters"
                + " (openssl rand -hex 16)", w);
        assertNull(Main.wsWarning(Main.WsSpec.parse("[::]:8023,token=0123456789abcdef"), any));
        // Characters, not UTF-16 units: 15 characters outside the BMP are still short.
        assertTrue(Main.wsWarning(Main.WsSpec.parse("[::]:8023,token=" + "\uD83D\uDE00".repeat(15)), any) != null);
        // Loopback: no warning, however short.
        assertNull(Main.wsWarning(Main.WsSpec.parse("8023,token=a"),
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 8023)));
    }

    @Test
    void addressesAreWrittenAsRustWritesThem() throws Exception {
        assertEquals("127.0.0.1:8023", Main.addressText(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 8023)));
        assertEquals("[::1]:9", Main.addressText(new InetSocketAddress(InetAddress.getByName("::1"), 9)));
        assertEquals("[::]:9", Main.addressText(new InetSocketAddress(InetAddress.getByName("::"), 9)));
        assertEquals("[2001:db8::1:0:0:1]:1",
                Main.addressText(new InetSocketAddress(InetAddress.getByName("2001:db8:0:0:1:0:0:1"), 1)));
        assertEquals("[2001:db8:0:1:1:1:1:1]:1",
                Main.addressText(new InetSocketAddress(InetAddress.getByName("2001:db8:0:1:1:1:1:1"), 1)));
        assertEquals("[fe80::]:1", Main.addressText(new InetSocketAddress(InetAddress.getByName("fe80::"), 1)));
    }

    /** Run the CLI with {@code args} and an empty standard input; what it wrote to stderr. */
    private static String runMain(String... args) throws Exception {
        PrintStream oldErr = System.err;
        InputStream oldIn = System.in;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (PrintStream p = new PrintStream(buf, true, StandardCharsets.UTF_8)) {
            System.setErr(p);
            System.setIn(new ByteArrayInputStream(new byte[0]));
            Main.main(args);
        } finally {
            System.setErr(oldErr);
            System.setIn(oldIn);
        }
        return buf.toString(StandardCharsets.UTF_8);
    }

    private static long wsThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("javapower-ws-") && t.isAlive()).count();
    }

    /**
     * Errors in the command line are reported before anything listens, as rhyp does: the server
     * is bound only once the whole command line has parsed cleanly.
     */
    @Test
    void commandLineErrors() throws Exception {
        String out = runMain("--console", "ws");
        assertTrue(out.startsWith("javapower: --console ws needs --ws\n" + Main.USAGE), out);
        out = runMain("--ws", "0", "--ws", "0");
        assertTrue(out.startsWith("javapower: --ws takes [host:]port[,token=T][,origin=O]..., once\n"), out);
        out = runMain("--ws", "0", "--bogus");
        assertTrue(out.startsWith("javapower: unknown option --bogus\n"), out);
        out = runMain("--ws", "0", "--console", "tcp:0", "--smp", "x");
        assertTrue(out.startsWith("javapower: For input string: \"x\"\n"), out);
        out = runMain("--console", "ws,", "--ws", "0");
        assertTrue(out.startsWith("javapower: --console: unknown option \n"), out);
        out = runMain("--ws", "1,token=");
        assertTrue(out.startsWith("javapower: --ws: the token is empty\n"), out);
        out = runMain("--console", "udp:1");
        assertTrue(out.startsWith("javapower: --console takes tcp:[host:]port[,name=NAME] or ws[,name=NAME], got udp:1"),
                out);
        assertFalse(out.contains("WebSocket console server"), out);
        assertTrue(waitFor(() -> wsThreads() == 0), wsThreads() + " threads");
        // An error while the consoles are set up comes after the server (as in rhyp), which is
        // closed again.
        out = runMain("--ws", "0", "--console", "tcp:0,name=a", "--console", "ws,name=a");
        Matcher m = Pattern.compile("\\A\\[javapower\\] WebSocket console server on 127\\.0\\.0\\.1:\\d+\\n"
                + "\\[javapower\\] console vty@71000003 \\(a\\) on 127\\.0\\.0\\.1:\\d+\\n"
                + "javapower: a console is already named \"a\"\\n").matcher(out);
        assertTrue(m.find(), out);
        assertTrue(waitFor(() -> wsThreads() == 0), wsThreads() + " threads");
    }

    /**
     * The consoles are on the server in unit address order, the first console included, whether
     * {@code --ws} comes before or after them; the machine runs one instruction and everything is
     * closed when the CLI returns.
     */
    @Test
    void consolesAreNumberedInUnitAddressOrder() throws Exception {
        String out = runMain("--ram", "64", "--max-insns", "1", "--console", "ws,name=early", "--console", "tcp:0",
                "--ws", "0", "--console", "ws", "--net", "none", "--console", "ws,name=late");
        // The server first, then the consoles in command-line order, as rhyp prints them.
        Matcher m = Pattern.compile("\\A\\[javapower\\] WebSocket console server on 127\\.0\\.0\\.1:\\d+\\n"
                + "\\[javapower\\] console vty@71000003 \\(early\\) on WebSocket /console/1\\n"
                + "\\[javapower\\] console vty@71000004 on 127\\.0\\.0\\.1:\\d+\\n"
                + "\\[javapower\\] console vty@71000005 on WebSocket /console/3\\n"
                + "\\[javapower\\] console vty@71000007 \\(late\\) on WebSocket /console/4\\n").matcher(out);
        assertTrue(m.find(), out);
        assertFalse(out.contains("javapower: "), out);
        assertTrue(out.contains("[javapower] stopped: "), out);
        assertTrue(waitFor(() -> wsThreads() == 0), wsThreads() + " threads");
    }

    /**
     * The server's console N is the machine's console with the N-th unit address: the first
     * console (on standard input and output too) is console 0, and each --console is the one its
     * position gives, with its name, whether it is on the server only or on a TCP port as well.
     */
    @Test
    void serverConsolesAreTheMachinesConsolesInUnitAddressOrder() throws Exception {
        MachineConfig cfg = new MachineConfig();
        StdioCharBackend stdio = new StdioCharBackend();
        java.util.List<ConsoleSlot> slots = new java.util.ArrayList<>();
        for (String spec : new String[] {"ws,name=early", "tcp:0", "ws", "tcp:0,name=t", "ws,name=late"}) {
            slots.add(Main.addConsole(cfg, spec));
        }
        cfg.addConsole(new BufferCharBackend()); // a console the CLI does not know of comes after
        java.util.List<SocketConsole> sockets = new java.util.ArrayList<>();
        java.util.List<WsConsoleServer> ws = new java.util.ArrayList<>();
        try {
            CharBackend first = Main.setUpConsoles(cfg, stdio, slots, Main.WsSpec.parse("0"), sockets, ws);
            WsConsoleServer server = ws.get(0);
            java.util.List<WsConsole> on = server.consoles();
            assertEquals(1 + slots.size(), on.size());
            TeeCharBackend tee = assertInstanceOf(TeeCharBackend.class, first);
            assertEquals(java.util.List.of(stdio, on.get(0)), tee.backends());
            assertNull(on.get(0).name());
            int lastUnit = 0x71000001;
            for (int i = 0; i < slots.size(); i++) {
                ConsoleSlot slot = slots.get(i);
                WsConsole c = on.get(i + 1);
                assertTrue(slot.unitAddress > lastUnit, "unit addresses ascend");
                lastUnit = slot.unitAddress;
                assertEquals(slot.spec.name(), c.name());
                if (slot.spec.ws()) {
                    assertSame(c, slot.backend());
                } else {
                    TeeCharBackend t = assertInstanceOf(TeeCharBackend.class, slot.backend());
                    assertEquals(2, t.backends().size());
                    assertInstanceOf(SocketConsole.class, t.backends().get(0));
                    assertSame(c, t.backends().get(1));
                }
            }
            assertEquals(2, sockets.size());
        } finally {
            for (SocketConsole s : sockets) {
                s.close();
            }
            for (WsConsoleServer s : ws) {
                s.close();
            }
        }
    }

    /**
     * Binding a wildcard: the address printed is what listens (0.0.0.0, IPv4 only), and a long
     * enough token gives no warning. The server is started as the CLI starts it, without a
     * machine, with a token of 128 random bits new on every run, and closed as soon as its line
     * is checked; the token is never printed.
     */
    @Test
    void wildcardBindPrintsWhatListens() throws Exception {
        byte[] r = new byte[16];
        new java.security.SecureRandom().nextBytes(r);
        String token = java.util.HexFormat.of().formatHex(r);
        PrintStream oldErr = System.err;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        WsConsoleServer server = null;
        try (PrintStream p = new PrintStream(buf, true, StandardCharsets.UTF_8)) {
            System.setErr(p);
            server = Main.startWs(Main.WsSpec.parse("0.0.0.0:0,token=" + token));
        } finally {
            System.setErr(oldErr);
            if (server != null) {
                server.close();
            }
        }
        String out = buf.toString(StandardCharsets.UTF_8);
        assertFalse(out.contains(token), "the token was printed");
        assertEquals("[javapower] WebSocket console server on 0.0.0.0:" + server.localAddress().getPort() + "\n", out);
        assertTrue(server.localAddress().getAddress() instanceof java.net.Inet4Address);
    }

    private static boolean waitFor(java.util.function.BooleanSupplier f) throws InterruptedException {
        long end = System.nanoTime() + 10_000_000_000L;
        while (!f.getAsBoolean()) {
            if (System.nanoTime() - end >= 0) {
                return false;
            }
            Thread.sleep(5);
        }
        return true;
    }
}
