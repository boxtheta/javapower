package org.boxtheta.javapower.wsconsole;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.boxtheta.javapower.papr.CharBackend;

/**
 * One serial port exposed by a {@link WsConsoleServer}: a {@link CharBackend} for the machine,
 * and the WebSocket path {@code /console/<index>} (and {@code /console/<name>} if it has a name)
 * for clients.
 *
 * <p>Create it with {@link WsConsoleServer#addConsole} and hand it to the machine
 * ({@code MachineConfig.console} or {@code MachineConfig.addConsole}), which calls
 * {@link #start} once and {@link #close} when it is closed.
 *
 * <ul>
 *   <li>{@link #write} (guest output, on a CPU thread) never blocks on a socket and never fails:
 *       it appends the bytes to the scrollback and to the output queue of each connected client,
 *       and wakes the clients' writer threads. A client that falls behind by more than
 *       {@link WsConsoleOptions#clientQueueLimit} bytes loses the oldest of its queued output and
 *       is told how much with a {@code {"skipped":N}} notice; what it receives stays a
 *       contiguous suffix of the output with marked gaps. A client that accepts no data at all
 *       for {@link WsConsoleOptions#stallTimeout} is dropped.
 *   <li>Input from every client goes to the guest, in the order the connection threads deliver
 *       it, on those threads. Input that arrives before {@code start} has returned is buffered
 *       up to {@link #PENDING_INPUT_LIMIT} bytes and delivered first, by {@code start} on the
 *       caller's thread; beyond that it is dropped. Input after {@code close} is dropped.
 *   <li>Once {@code close} has returned, the sink is never called again, and no call to it is in
 *       progress on another thread, except calls that are themselves inside a {@code close} of
 *       some console or of a {@link WsConsoleServer}. A sink may close any consoles and the
 *       server (closing a whole machine from a sink closes all its consoles): no such close
 *       waits for the sink call it was made from, nor for another sink call that is waiting in
 *       a close. A sink must not otherwise wait for a thread that is closing a console or the
 *       server.
 *   <li>{@code close} disconnects the console's clients with close code 1001 and refuses new
 *       ones with 410 Gone; the console stays listed (indices do not change) and keeps its
 *       scrollback. Output written after {@code close} still goes to the scrollback.
 * </ul>
 */
public final class WsConsole implements CharBackend {
    /**
     * Input that arrives before the machine has started the console is kept, up to this many
     * bytes, and delivered when it starts; the rest is dropped.
     */
    public static final int PENDING_INPUT_LIMIT = 4096;

    /** Close codes the server sends (RFC 6455 section 7.4.1): the server or console is going away. */
    static final int GOING_AWAY = 1001;
    /** Protocol error. */
    static final int PROTOCOL_ERROR = 1002;
    /** A text message that is not UTF-8, or a close reason that is not. */
    static final int INVALID_DATA = 1007;
    /** A message larger than the limit. */
    static final int TOO_BIG = 1009;

    /**
     * The consoles whose sink this thread is calling right now, so that {@link #close} called
     * from inside a sink does not wait for itself.
     */
    private static final ThreadLocal<List<WsConsole>> DELIVERING = ThreadLocal.withInitial(ArrayList::new);

    /** Why a client could not be added to a console. */
    enum Refusal {
        /** The console was closed (410). */
        CLOSED,
        /** The console has its maximum number of clients (503). */
        FULL
    }

    private final int index;
    private final String name;
    private final int scrollbackLimit;
    private final int maxClients;
    private final int queueLimit;

    /**
     * Output side, guarded by its own monitor: the scrollback and the clients, under one lock so
     * that a new client gets the scrollback and then every later byte, exactly once.
     */
    private final Object state = new Object();
    private final ByteQueue scrollback = new ByteQueue();
    private final List<Client> clients = new ArrayList<>();
    private boolean stateClosed;
    /** Clients ever registered, for tests. Guarded by {@link #state}. */
    private long registrations;

    /** The number of clients, kept outside {@link #state} so that {@code /consoles} never takes the lock output takes. */
    private final AtomicInteger clientCount = new AtomicInteger();
    private volatile boolean closed;

    /** Input side, guarded by its own monitor, which is also what {@link #close} waits on. */
    private final Object input = new Object();
    private InputSink sink;
    private byte[] pending = new byte[0];
    private boolean started;
    private boolean inputClosed;
    /** Calls to the sink in progress. */
    private int delivering;
    /**
     * Of {@link #delivering}, the calls whose thread is inside a {@code close} of any console or
     * of a server, which {@code close} does not wait for.
     */
    private int parked;

    WsConsole(int index, String name, int scrollbackLimit, int maxClients, int queueLimit) {
        this.index = index;
        this.name = name;
        this.scrollbackLimit = scrollbackLimit;
        this.maxClients = maxClients;
        this.queueLimit = queueLimit;
    }

    /** The console's index: its position in the order of registration, from 0. */
    public int index() {
        return index;
    }

    /** The console's name, or null if it was registered without one. */
    public String name() {
        return name;
    }

    /** The WebSocket path of the console, {@code /console/<index>}. */
    public String path() {
        return "/console/" + index;
    }

    /** The number of clients connected now. */
    public int clientCount() {
        return clientCount.get();
    }

    /** The scrollback: the last output, up to {@link WsConsoleOptions#scrollback} bytes. */
    public byte[] scrollback() {
        synchronized (state) {
            return scrollback.toArray();
        }
    }

    /** Whether the machine has closed the console. */
    public boolean isClosed() {
        return closed;
    }

    @Override
    public String toString() {
        return "WsConsole[index=" + index + ", name=" + name + ", clients=" + clientCount() + "]";
    }

    /**
     * Add a connected client. With {@code replay}, its queue starts with the whole scrollback,
     * which does not count against the queue limit. Null when it was added, else why not.
     */
    Refusal register(Client client, boolean replay) {
        synchronized (state) {
            if (stateClosed) {
                return Refusal.CLOSED;
            }
            if (clients.size() >= maxClients) {
                return Refusal.FULL;
            }
            if (replay && !scrollback.isEmpty()) {
                client.queueReplay(scrollback);
            }
            clients.add(client);
            clientCount.set(clients.size());
            registrations++;
            return null;
        }
    }

    /** How many clients have ever been registered (for tests). */
    long registrations() {
        synchronized (state) {
            return registrations;
        }
    }

    /** Remove the client {@code id} (when its connection has ended). */
    void unregister(long id) {
        synchronized (state) {
            clients.removeIf(c -> c.id == id);
            clientCount.set(clients.size());
        }
    }

    /** Input from a client. */
    void deliver(byte[] b) {
        deliver(b, b.length);
    }

    /** Input from a client: {@code b[0..len)}. */
    void deliver(byte[] b, int len) {
        if (len == 0) {
            return;
        }
        InputSink s;
        synchronized (input) {
            if (inputClosed) {
                return;
            }
            s = sink;
            if (s == null) {
                int n = Math.min(PENDING_INPUT_LIMIT - pending.length, len);
                if (n > 0) {
                    byte[] p = java.util.Arrays.copyOf(pending, pending.length + n);
                    System.arraycopy(b, 0, p, pending.length, n);
                    pending = p;
                }
                return;
            }
            delivering++;
        }
        callSink(s, b, len);
    }

    /** Call the sink with {@code b[0..len)}, with {@link #delivering} counted up by the caller under the lock. */
    private void callSink(InputSink s, byte[] b, int len) {
        List<WsConsole> mine = DELIVERING.get();
        mine.add(this);
        try {
            s.receive(b, 0, len);
        } finally {
            mine.remove(mine.size() - 1);
            synchronized (input) {
                delivering--;
                input.notifyAll();
            }
        }
    }

    /**
     * For a close made from inside a sink ({@link #close} of any console, or
     * {@link WsConsoleServer#close}): mark the sink calls this thread is making, on every console,
     * as parked, so that no other console's {@code close} waits for them while this thread waits
     * in its close (perhaps for that other close's thread). A parked call is inside a close, so a
     * close that returns while it is still in progress keeps its promise: no sink call is in
     * progress that is not inside a close, and none starts. Returns what undoes it.
     */
    static Runnable parkDeliveries() {
        List<WsConsole> mine = DELIVERING.get();
        if (mine.isEmpty()) {
            return () -> {};
        }
        List<WsConsole> held = List.copyOf(mine);
        for (WsConsole c : held) {
            synchronized (c.input) {
                c.parked++;
                c.input.notifyAll();
            }
        }
        return () -> {
            for (WsConsole c : held) {
                synchronized (c.input) {
                    c.parked--;
                }
            }
        };
    }

    @Override
    public void write(byte[] b, int off, int len) {
        if (len == 0) {
            return;
        }
        synchronized (state) {
            if (scrollbackLimit > 0) {
                int keep = Math.min(len, scrollbackLimit);
                int excess = scrollback.size() + keep - scrollbackLimit;
                if (excess > 0) {
                    scrollback.dropFront(excess);
                }
                scrollback.append(b, off + len - keep, keep);
            }
            for (Client c : clients) {
                c.pushOutput(b, off, len, queueLimit);
            }
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>The input that arrived before is delivered first, on this thread, without the console's
     * lock held (so that the sink may close the console or the server); input arriving meanwhile
     * joins the pending input, and the sink is handed to the connection threads only once
     * nothing is pending, so nothing overtakes what came before it.
     */
    @Override
    public void start(InputSink s) {
        synchronized (input) {
            if (started || inputClosed) {
                return;
            }
            started = true;
        }
        while (true) {
            byte[] p;
            synchronized (input) {
                // A sink that closed the console while it took the pending input stays unset.
                if (inputClosed) {
                    return;
                }
                p = pending;
                pending = new byte[0];
                if (p.length == 0) {
                    sink = s;
                    return;
                }
                delivering++;
            }
            callSink(s, p, p.length);
        }
    }

    @Override
    public void close() {
        // Called from a sink (of this console or any other), the sink calls this thread is
        // making are parked while it waits: they are the caller itself, or calls another close
        // must not wait for, since this close may wait for that one's thread in turn (two sinks
        // that close their consoles, or each close both, as closing a whole machine from a sink
        // does).
        Runnable unpark = parkDeliveries();
        try {
            synchronized (input) {
                inputClosed = true;
                sink = null;
                pending = new byte[0];
                // Wait for the sink calls in progress that are not parked.
                boolean interrupted = false;
                while (delivering > parked) {
                    try {
                        input.wait();
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        } finally {
            unpark.run();
        }
        List<Client> cs;
        synchronized (state) {
            if (stateClosed) {
                return;
            }
            stateClosed = true;
            closed = true;
            cs = List.copyOf(clients);
        }
        for (Client c : cs) {
            c.requestClose(Frame.closePayload(GOING_AWAY, "console closed"));
        }
    }
}
