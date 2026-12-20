package org.boxtheta.javapower.app;

import org.boxtheta.javapower.papr.CharBackend;
import org.boxtheta.javapower.papr.MachineConfig;

/**
 * The backend of a {@code --console} console, chosen after the whole command line is read. The
 * console takes its place among the VIO devices where its option stands, but its backend (a TCP
 * port, the WebSocket server of a {@code --ws} that may come later, or both) is set up only once
 * the command line has parsed cleanly; so the machine gets this slot, and {@link #bind} gives it
 * the real backend before the machine is built.
 */
final class ConsoleSlot implements CharBackend {
    /** What {@code --console} said. */
    final Main.ConsoleSpec spec;
    /** The {@code --console} argument as given, for messages. */
    final String text;
    /** The machine's console, to name it once the backend is set up. */
    MachineConfig.Console console;
    /** The unit address the machine gave it. */
    int unitAddress;
    private volatile CharBackend target;

    ConsoleSlot(Main.ConsoleSpec spec, String text) {
        this.spec = spec;
        this.text = text;
    }

    /** Set the real backend (once, before the machine starts the console). */
    void bind(CharBackend backend) {
        target = backend;
    }

    /** The real backend, or null before {@link #bind}. */
    CharBackend backend() {
        return target;
    }

    @Override
    public void write(byte[] b, int off, int len) {
        target.write(b, off, len);
    }

    @Override
    public void start(InputSink sink) {
        target.start(sink);
    }

    @Override
    public void close() {
        CharBackend t = target;
        if (t != null) {
            t.close();
        }
    }
}
