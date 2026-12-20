package org.boxtheta.javapower.wsconsole;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProtocolFamily;
import java.net.SocketOption;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.net.UnknownHostException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A WebSocket server for the serial consoles of a machine; see the
 * {@linkplain org.boxtheta.javapower.wsconsole package documentation}.
 *
 * <p>It owns its threads and sockets: {@link #close} stops them, and an embedder must call it
 * (the server's daemon threads do not keep the JVM alive, but they and the listening socket last
 * until {@code close}). The consoles it created stay usable as backends after that; their clients
 * are gone and their output goes only to their scrollback.
 */
public final class WsConsoleServer implements AutoCloseable {
    /** How long {@link #close} lets connections end by themselves before it shuts them down. */
    private static final long CLOSE_GRACE_NANOS = 5_000_000_000L;

    /**
     * How long the accept thread waits for an evicted connection to end when as many of them as
     * the connection limit are still winding down, before it closes the new connection instead.
     */
    private static final long WIND_DOWN_WAIT_NANOS = 2_000_000_000L;

    /** The listen backlog: connections the kernel accepts while the accept thread is busy. */
    private static final int BACKLOG = 128;

    /** The server whose connection this thread serves, so that {@link #close} from a sink knows. */
    private static final ThreadLocal<WsConsoleServer> SERVING = new ThreadLocal<>();

    /** How long the accept thread pauses after an error, so that a lasting one does not spin. */
    private static final long BACK_OFF_MILLIS = 50;

    private final WsConsoleOptions options;
    /** The listening socket, non-blocking, registered with {@link #acceptSel}. */
    private final ServerSocketChannel listener;
    /** What the accept thread waits on: a new connection, or {@link #close}'s wakeup. */
    private final Selector acceptSel;
    private final InetSocketAddress address;
    private final boolean loopback;
    private final List<WsConsole> consoles = new CopyOnWriteArrayList<>();
    private volatile boolean closed;
    /** Serialises {@link #close}. */
    private final ReentrantLock closeLock = new ReentrantLock();
    /**
     * Connections whose thread a close made from their own sink could not wait for; the next
     * close from outside a connection waits for them. Guarded by {@link #closeLock}.
     */
    private final List<Conn> unjoined = new ArrayList<>();
    private final Thread acceptThread;

    /**
     * The open connections, in the order they were accepted; guarded by this list, which is
     * notified when a connection leaves it (the accept thread waits for evicted connections to
     * end, see {@link #accepted}).
     */
    private final List<Conn> conns = new ArrayList<>();
    private long nextId;

    private record Conn(long id, Connection.Ctl ctl) {}

    /**
     * For tests: called by the accept thread with each new connection just before its thread
     * starts (it is already in the registry and has its selectors), so a test can make taking
     * it fail as a failed thread start would. Null outside tests.
     */
    static volatile java.util.function.Consumer<SocketChannel> acceptHook;

    /** How many times any accept thread has waited on its selector, for tests that check it does not spin. */
    static final java.util.concurrent.atomic.LongAdder ACCEPT_WAITS = new java.util.concurrent.atomic.LongAdder();

    private WsConsoleServer(WsConsoleOptions options, ServerSocketChannel listener, Selector acceptSel)
            throws IOException {
        this.options = options;
        this.listener = listener;
        this.acceptSel = acceptSel;
        this.address = (InetSocketAddress) listener.getLocalAddress();
        this.loopback = address.getAddress().isLoopbackAddress();
        this.acceptThread = Thread.ofPlatform().daemon().name("javapower-ws-accept").unstarted(this::acceptLoop);
    }

    /**
     * Listen on {@code address} and start the accept thread ({@code javapower-ws-accept}). Port 0
     * picks a free port; {@link #localAddress} tells which. The address decides who can connect:
     * use a loopback address unless the consoles are meant to be reachable from other hosts.
     *
     * <p>The socket is of the address's family: an IPv4 address, the wildcard {@code 0.0.0.0}
     * included, listens on IPv4 only. An IPv6 address listens on IPv6; the IPv6 wildcard
     * {@code ::} also accepts IPv4 connections (as IPv4-mapped addresses) wherever the host has
     * IPv4, since the JDK opens IPv6 sockets dual-stack whatever the system's default.
     *
     * @throws IOException if the socket cannot be bound, the address is unresolved, or it is an
     *     IPv6 address and the runtime has no IPv6
     * @throws IllegalArgumentException for an empty {@linkplain WsConsoleOptions#token token}
     */
    public static WsConsoleServer bind(InetSocketAddress address, WsConsoleOptions options) throws IOException {
        Objects.requireNonNull(address, "address");
        WsConsoleOptions o = new WsConsoleOptions(Objects.requireNonNull(options, "options"));
        if (o.token() != null && o.token().isEmpty()) {
            throw new IllegalArgumentException("the access token is empty");
        }
        if (address.isUnresolved()) {
            throw new UnknownHostException(address.getHostString());
        }
        // ServerSocketChannel.open() without a family makes a dual-stack IPv6 socket wherever
        // the host has IPv6, and binding 0.0.0.0 to it listens on every IPv6 address as well.
        ProtocolFamily family = address.getAddress() instanceof Inet4Address
                ? StandardProtocolFamily.INET : StandardProtocolFamily.INET6;
        ServerSocketChannel ssc;
        try {
            ssc = ServerSocketChannel.open(family);
        } catch (UnsupportedOperationException e) {
            throw new IOException("cannot listen on " + address + ": no IPv6 in this runtime", e);
        }
        Selector sel = null;
        WsConsoleServer s;
        try {
            ssc.bind(address, BACKLOG);
            ssc.configureBlocking(false);
            sel = Selector.open();
            ssc.register(sel, SelectionKey.OP_ACCEPT);
            s = new WsConsoleServer(o, ssc, sel);
            s.acceptThread.start();
        } catch (IOException | RuntimeException | Error e) {
            ssc.close();
            if (sel != null) {
                sel.close();
            }
            throw e;
        }
        return s;
    }

    /**
     * Listen on {@code host} (a name or an address literal) and {@code port}; see
     * {@link #bind(InetSocketAddress, WsConsoleOptions)}. A name is looked up, and its addresses
     * are tried in the order the lookup gives them until one can be bound; the error of the last
     * is thrown if none can.
     */
    public static WsConsoleServer bind(String host, int port, WsConsoleOptions options) throws IOException {
        Objects.requireNonNull(host, "host");
        if (port < 0 || port > 0xffff) {
            throw new IllegalArgumentException("port out of range: " + port);
        }
        IOException last = null;
        for (InetAddress a : InetAddress.getAllByName(host)) {
            try {
                return bind(new InetSocketAddress(a, port), options);
            } catch (IOException e) {
                last = e;
            }
        }
        throw last;
    }

    /** The address the server listens on. */
    public InetSocketAddress localAddress() {
        return address;
    }

    WsConsoleOptions options() {
        return options;
    }

    /** An unnamed console; see {@link #addConsole(String)}. */
    public WsConsole addConsole() {
        return addConsole(null);
    }

    /**
     * Register a console and return its backend, to hand to the machine. Its index is the number
     * of consoles registered before it; its WebSocket paths are {@code /console/<index>} and, with
     * a name, {@code /console/<name>} (percent-encoded as needed).
     *
     * <p>Consoles may be registered at any time, before or after clients connect to others, and
     * also after {@link #close} (the console then works as a backend but is never reachable).
     * They are never removed.
     *
     * @param name the console's name, or null for none
     * @throws IllegalArgumentException for an empty name, or a name another console has
     */
    public synchronized WsConsole addConsole(String name) {
        if (name != null) {
            if (name.isEmpty()) {
                throw new IllegalArgumentException("console name is empty");
            }
            for (WsConsole c : consoles) {
                if (name.equals(c.name())) {
                    throw new IllegalArgumentException("a console is already named " + debugString(name));
                }
            }
        }
        WsConsole c = new WsConsole(consoles.size(), name, options.scrollback(), options.maxClients(),
                options.clientQueueLimit());
        consoles.add(c);
        return c;
    }

    /**
     * {@code s} quoted and escaped as Rust's {@code {:?}} writes a string, so that the message
     * for a duplicate name is rhyp's: a backslash before {@code "} and itself, {@code 0},
     * {@code t}, {@code r} and {@code n} for NUL, tab, CR and LF, and a backslash, {@code u} and
     * the code point in hexadecimal between braces for other control characters, combining
     * marks and characters that are unassigned, private use, surrogates or format characters
     * (Rust's own test for "printable" differs in rare cases outside ASCII).
     */
    static String debugString(String s) {
        StringBuilder out = new StringBuilder(s.length() + 2).append('"');
        s.codePoints().forEach(c -> {
            switch (c) {
                case 0 -> out.append("\\0");
                case '\t' -> out.append("\\t");
                case '\r' -> out.append("\\r");
                case '\n' -> out.append("\\n");
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                default -> {
                    int type = Character.getType(c);
                    boolean escape = switch (type) {
                        case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE,
                                Character.UNASSIGNED, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
                                Character.NON_SPACING_MARK, Character.ENCLOSING_MARK -> true;
                        default -> false;
                    };
                    if (escape) {
                        out.append("\\u{").append(Integer.toHexString(c)).append('}');
                    } else {
                        out.appendCodePoint(c);
                    }
                }
            }
        });
        return out.append('"').toString();
    }

    /** The consoles, in order of registration (index order). */
    public List<WsConsole> consoles() {
        return List.copyOf(consoles);
    }

    /** The number of connections open now, WebSockets and plain HTTP requests together. */
    public int connectionCount() {
        synchronized (conns) {
            return conns.size();
        }
    }

    /**
     * Whether the server has stopped listening: {@link #close} has been called, or the listening
     * socket failed in a way the accept thread cannot recover from (the connections open then
     * stay until {@code close}, which must still be called).
     */
    public boolean isClosed() {
        return closed;
    }

    @Override
    public String toString() {
        return "WsConsoleServer[" + address + ", consoles=" + consoles.size() + (closed ? ", closed]" : "]");
    }

    /**
     * Stop listening, close every WebSocket with close code 1001 ("going away"), end every other
     * connection, and wait for all the server's threads to end. A client that does not answer the
     * close frame is cut off after a few seconds, so this returns in bounded time. Idempotent:
     * every call from outside the server's connection threads returns only once all of the
     * server's threads have ended. It may be called from an input sink (on a connection thread):
     * that thread is not waited for (a later close from outside waits for it),
     * and a {@link WsConsole#close} waiting for that sink call meanwhile does not wait for it
     * either (see {@link WsConsole}).
     */
    @Override
    public void close() {
        // A sink that closes the server does not hold up a WsConsole.close waiting for its
        // delivery to end, which would wait for this close in turn.
        Runnable unpark = WsConsole.parkDeliveries();
        try {
            closeServer();
        } finally {
            unpark.run();
        }
    }

    private void closeServer() {
        boolean fromConnection = SERVING.get() == this;
        // A connection thread that finds another close in progress leaves it to that one, which
        // would otherwise wait for this thread while this thread waits for the lock.
        if (fromConnection) {
            if (!closeLock.tryLock()) {
                return;
            }
        } else {
            closeLock.lock();
        }
        boolean interrupted = false;
        try {
            closed = true;
            acceptSel.wakeup();
            try {
                listener.close();
            } catch (IOException e) {
                // the accept thread ends anyway
            }
            // The accept thread may be waiting for a connection to end rather than in accept.
            synchronized (conns) {
                conns.notifyAll();
            }
            interrupted |= join(acceptThread, 0);
            closeQuietly(acceptSel);
            List<Conn> all;
            synchronized (conns) {
                all = new ArrayList<>(conns);
                conns.clear();
            }
            for (Conn c : all) {
                c.ctl().serverClosing();
            }
            // Called from an input sink, the caller is a connection thread: it gets its close
            // frame like the others but cannot wait for itself; the next close from outside
            // waits for it. A close from outside also waits for those an earlier close left.
            Thread me = Thread.currentThread();
            for (Conn c : all) {
                if (c.ctl().thread == me) {
                    unjoined.add(c);
                }
            }
            all.removeIf(c -> c.ctl().thread == me);
            if (!fromConnection) {
                all.addAll(unjoined);
                unjoined.clear();
            }
            // Clients normally answer at once; the closing handshake has its own timeouts, but a
            // writer can be stuck in a write for longer, so cut off whatever is left after a while.
            long end = System.nanoTime() + CLOSE_GRACE_NANOS;
            for (Conn c : all) {
                long left = end - System.nanoTime();
                if (left > 0) {
                    interrupted |= join(c.ctl().thread, Math.max(1, left / 1_000_000));
                }
            }
            for (Conn c : all) {
                if (c.ctl().thread.isAlive()) {
                    c.ctl().shutDown();
                }
            }
            for (Conn c : all) {
                interrupted |= join(c.ctl().thread, 0);
            }
        } finally {
            closeLock.unlock();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Join {@code t} (0: without a time limit) whatever interrupts come; whether one came. */
    private static boolean join(Thread t, long millis) {
        boolean interrupted = false;
        long end = System.nanoTime() + millis * 1_000_000;
        while (true) {
            try {
                if (millis == 0) {
                    t.join();
                } else {
                    long left = end - System.nanoTime();
                    if (left > 0) {
                        t.join(Math.max(1, left / 1_000_000));
                    }
                }
                return interrupted;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
    }

    /**
     * Accept connections until the server closes, each on a thread {@code javapower-ws-<id>} (the
     * request, then the WebSocket reader). A throwable while one connection is taken (an
     * {@link OutOfMemoryError}, say) closes that connection and the thread goes on after a
     * pause; the listener is non-blocking, so an interrupt does not close it either. Only a
     * listener or selector that no longer works ends the thread before {@link #close}, and then
     * the server counts as closed.
     */
    private void acceptLoop() {
        try {
            while (!closed) {
                try {
                    acceptReady();
                } catch (Throwable t) {
                    if (closed || !listener.isOpen() || !acceptSel.isOpen()) {
                        return;
                    }
                    pause();
                }
            }
        } finally {
            if (!closed) {
                // Not listening any more: say so, and release the listener.
                closed = true;
                closeQuietly(listener);
            }
            closeQuietly(acceptSel);
        }
    }

    /** Wait for connections, then take every one that is waiting. */
    private void acceptReady() throws IOException {
        // The selector returns at once while the interrupt flag is set; nothing interrupts this
        // thread on purpose, so the flag is dropped.
        Thread.interrupted();
        ACCEPT_WAITS.increment();
        acceptSel.select();
        acceptSel.selectedKeys().clear();
        while (!closed) {
            SocketChannel s;
            try {
                s = listener.accept();
            } catch (IOException e) {
                if (closed || !listener.isOpen()) {
                    return;
                }
                // Out of descriptors, or a connection reset before it was accepted: pause a
                // little so a persistent error does not spin.
                pause();
                return;
            }
            if (s == null) {
                return;
            }
            boolean taken = false;
            try {
                taken = accepted(s);
            } finally {
                if (!taken) {
                    closeQuietly(s);
                }
            }
        }
    }

    /** Pause the accept thread for {@link #BACK_OFF_MILLIS}, whatever interrupts come. */
    private static void pause() {
        long end = System.nanoTime() + BACK_OFF_MILLIS * 1_000_000;
        long left;
        while ((left = end - System.nanoTime()) > 0) {
            try {
                Thread.sleep(Math.max(1, left / 1_000_000));
            } catch (InterruptedException e) {
                // nothing interrupts the accept thread on purpose
            }
        }
    }

    /** Take a new connection; false if it is to be closed instead. */
    private boolean accepted(SocketChannel s) {
        synchronized (conns) {
            int max = options.maxConnections();
            // Evicted connections end quickly, but their threads are bounded too: while as many of
            // them as the limit are still winding down, the accept thread waits for one to end
            // before it takes another connection (those to come wait in the listen queue). A new
            // connection is closed only if none ends in time. This comes before the eviction
            // below, so that no connection is evicted for one that is then not taken.
            long deadline = System.nanoTime() + WIND_DOWN_WAIT_NANOS;
            while (conns.size() >= 2L * max) {
                long left = deadline - System.nanoTime();
                if (left <= 0 || closed) {
                    return false;
                }
                try {
                    conns.wait(Math.max(1, left / 1_000_000));
                } catch (InterruptedException e) {
                    return false;
                }
            }
            // Whether room must be made, and for whom: decided first, so that a new connection that
            // cannot be taken closes before it opens anything.
            Conn oldest = null;
            long live = conns.stream().filter(c -> !c.ctl().isEvicted()).count();
            if (live >= max) {
                // Make room by closing the oldest connection that is not a WebSocket: idle or slow
                // clients cannot lock others out, they only push each other out.
                for (Conn c : conns) {
                    if (!c.ctl().isUpgraded() && !c.ctl().isEvicted()) {
                        oldest = c;
                        break;
                    }
                }
                if (oldest == null) {
                    return false;
                }
            }
            // The options are a nicety: a socket that refuses them is served without them.
            try {
                s.setOption(StandardSocketOptions.TCP_NODELAY, true);
            } catch (IOException | RuntimeException e) {
                // served without
            }
            if (!loopback) {
                try {
                    setKeepalive(s);
                } catch (IOException | RuntimeException e) {
                    // served without
                }
            }
            Wire w;
            try {
                w = Wire.open(s);
            } catch (IOException | RuntimeException e) {
                return false;
            }
            Conn conn = null;
            try {
                Connection.Ctl ctl = new Connection.Ctl(w);
                long id = nextId++;
                ctl.thread = Thread.ofPlatform().daemon().name("javapower-ws-" + id)
                        .unstarted(() -> Connection.serve(this, ctl, id));
                // In the list before its thread starts (the list's lock is held throughout, so
                // the thread, which removes it when it ends, always finds it there).
                conn = new Conn(id, ctl);
                conns.add(conn);
                java.util.function.Consumer<SocketChannel> hook = acceptHook;
                if (hook != null) {
                    hook.accept(s);
                }
                ctl.thread.start();
                // The new connection is taken: now the oldest makes room for it.
                if (oldest != null) {
                    oldest.ctl().evict();
                }
                return true;
            } catch (Throwable t) {
                // No thread for it (or no memory to set it up): it is closed, and leaves no trace.
                if (conn != null) {
                    conns.remove(conn);
                }
                w.close();
                throw t;
            }
        }
    }

    /** A connection's thread has begun: a close from its input sink knows the thread is the server's. */
    void connectionStarted() {
        SERVING.set(this);
    }

    /** A connection's thread is ending: it leaves the registry. */
    void connectionEnded(long id) {
        synchronized (conns) {
            conns.removeIf(c -> c.id() == id);
            conns.notifyAll();
        }
    }

    /**
     * Turn on TCP keepalive (first probe after 60 s idle, then every 10 s, 6 probes), so that a
     * client on another host that vanishes without closing (a sleeping laptop, a dropped network)
     * does not hold its connection, and its console slot, forever. The timing options are set
     * where the platform has them and the runtime has the {@code jdk.net} module; elsewhere the
     * system's keepalive timing applies.
     */
    static void setKeepalive(SocketChannel s) throws IOException {
        s.setOption(StandardSocketOptions.SO_KEEPALIVE, true);
        try {
            KeepaliveTiming.set(s);
        } catch (LinkageError e) {
            // no jdk.net in this runtime
        }
    }

    /** The {@code jdk.net} options, in a class of their own so that a runtime without them can skip them. */
    private static final class KeepaliveTiming {
        static void set(SocketChannel s) throws IOException {
            setIfSupported(s, jdk.net.ExtendedSocketOptions.TCP_KEEPIDLE, 60);
            setIfSupported(s, jdk.net.ExtendedSocketOptions.TCP_KEEPINTERVAL, 10);
            setIfSupported(s, jdk.net.ExtendedSocketOptions.TCP_KEEPCOUNT, 6);
        }

        private static void setIfSupported(SocketChannel s, SocketOption<Integer> o, int v) throws IOException {
            if (s.supportedOptions().contains(o)) {
                s.setOption(o, v);
            }
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        try {
            c.close();
        } catch (IOException e) {
            // nothing more to release
        }
    }
}
