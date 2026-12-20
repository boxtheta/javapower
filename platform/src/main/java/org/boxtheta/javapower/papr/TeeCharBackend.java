package org.boxtheta.javapower.papr;

import java.util.List;

/**
 * A console backend that is several backends at once: guest output goes to each of them in turn,
 * every one of them gets the machine's input sink (so input from any reaches the guest,
 * interleaved in the order they deliver it), and closing it closes them all.
 *
 * <p>The CLI uses it to keep the first console on standard input and output and expose it on the
 * WebSocket server ({@code javapower-ws-console}) as well. Keeping a copy of the output in
 * memory:
 *
 * <pre>{@code
 * BufferCharBackend copy = new BufferCharBackend();
 * cfg.console(new TeeCharBackend(new StdioCharBackend(), copy));
 * }</pre>
 *
 * <p>A backend's {@code write} blocks the guest for as long as it takes, so a tee is as slow as
 * its slowest member (the WebSocket console never blocks).
 *
 * <p>Each console needs backends of its own, members included: the machine checks that no two
 * consoles share a backend, but it sees only the tee, so it cannot tell when a member of a tee
 * is also given to another console, or to another tee.
 */
public final class TeeCharBackend implements CharBackend {
    private final List<CharBackend> backends;
    /** Whether {@link #start} has been called (later calls do nothing). Guarded by this. */
    private boolean startCalled;
    /** How many backends {@link #start} has started, in order. Guarded by this. */
    private int started;
    /** Whether a backend's {@code start} threw. Guarded by this. */
    private boolean startFailed;

    /** A tee over {@code backends}, in the order output is written to them. */
    public TeeCharBackend(CharBackend... backends) {
        this(List.of(backends));
    }

    /** A tee over {@code backends}, in the order output is written to them. */
    public TeeCharBackend(List<? extends CharBackend> backends) {
        this.backends = List.copyOf(backends);
    }

    /** The backends, in order. */
    public List<CharBackend> backends() {
        return backends;
    }

    @Override
    public void write(byte[] b, int off, int len) {
        for (CharBackend be : backends) {
            be.write(b, off, len);
        }
    }

    /**
     * Start every backend, in order. If one throws, the ones started before it are closed (their
     * exceptions suppressed) and the exception is thrown; the ones after it are never started,
     * and from then on {@link #close} closes only the started ones, so a backend the tee never
     * started is left to its owner, as the machine leaves backends it never started.
     */
    @Override
    public void start(InputSink sink) {
        synchronized (this) {
            if (startCalled) {
                return;
            }
            startCalled = true;
        }
        for (CharBackend be : backends) {
            try {
                be.start(sink);
            } catch (RuntimeException | Error e) {
                synchronized (this) {
                    // The one that failed counts as not started.
                    startFailed = true;
                }
                RuntimeException closing = closeFirst(started());
                if (closing != null) {
                    e.addSuppressed(closing);
                }
                throw e;
            }
            synchronized (this) {
                started++;
            }
        }
    }

    private synchronized int started() {
        return started;
    }

    /**
     * Close the backends: all of them, or after a {@link #start} that failed, those it started.
     * If one throws, the others are still closed, and the first exception is thrown afterwards
     * with the later ones suppressed.
     */
    @Override
    public void close() {
        int n;
        synchronized (this) {
            n = startFailed ? started : backends.size();
        }
        RuntimeException failure = closeFirst(n);
        if (failure != null) {
            throw failure;
        }
    }

    /** Close the first {@code n} backends; the first exception, with the later ones suppressed. */
    private RuntimeException closeFirst(int n) {
        RuntimeException failure = null;
        for (CharBackend be : backends.subList(0, n)) {
            try {
                be.close();
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        return failure;
    }

    @Override
    public String toString() {
        return "TeeCharBackend" + backends;
    }
}
