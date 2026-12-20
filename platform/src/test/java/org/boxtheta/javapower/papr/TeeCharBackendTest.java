package org.boxtheta.javapower.papr;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TeeCharBackendTest {
    /** A backend that counts its starts and closes and may fail them. */
    private static final class Closes implements CharBackend {
        final AtomicInteger starts = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();
        final RuntimeException failure;
        final RuntimeException startFailure;

        Closes(RuntimeException failure) {
            this(failure, null);
        }

        Closes(RuntimeException failure, RuntimeException startFailure) {
            this.failure = failure;
            this.startFailure = startFailure;
        }

        @Override
        public void write(byte[] b, int off, int len) {
        }

        @Override
        public void start(InputSink sink) {
            starts.incrementAndGet();
            if (startFailure != null) {
                throw startFailure;
            }
        }

        @Override
        public void close() {
            closes.incrementAndGet();
            if (failure != null) {
                throw failure;
            }
        }
    }

    @Test
    void outputToAllInputFromAnyCloseAll() {
        BufferCharBackend a = new BufferCharBackend();
        BufferCharBackend b = new BufferCharBackend();
        Closes c = new Closes(null);
        TeeCharBackend tee = new TeeCharBackend(a, b, c);
        assertEquals(3, tee.backends().size());
        tee.write("xhellox".getBytes(StandardCharsets.ISO_8859_1), 1, 5);
        assertEquals("hello", a.output());
        assertEquals("hello", b.output());

        ByteArrayOutputStream got = new ByteArrayOutputStream();
        tee.start((d, off, len) -> {
            synchronized (got) {
                got.write(d, off, len);
            }
        });
        a.type("x");
        b.type("y");
        a.type("z");
        assertArrayEquals("xyz".getBytes(StandardCharsets.ISO_8859_1), got.toByteArray());

        tee.close();
        assertEquals(1, c.closes.get());
    }

    @Test
    void aFailingCloseStillClosesTheOthers() {
        RuntimeException first = new IllegalStateException("first");
        RuntimeException second = new IllegalStateException("second");
        Closes a = new Closes(first);
        Closes b = new Closes(null);
        Closes c = new Closes(second);
        TeeCharBackend tee = new TeeCharBackend(java.util.List.of(a, b, c));
        RuntimeException e = assertThrows(IllegalStateException.class, tee::close);
        assertSame(first, e);
        assertSame(second, e.getSuppressed()[0]);
        assertEquals(1, a.closes.get());
        assertEquals(1, b.closes.get());
        assertEquals(1, c.closes.get());
    }

    /**
     * A start that fails midway closes the members it started, leaves the ones after the failing
     * one unstarted and unclosed, and a later close closes only the started ones again (closing
     * is idempotent).
     */
    @Test
    void aFailingStartClosesOnlyWhatItStarted() {
        RuntimeException boom = new IllegalStateException("boom");
        RuntimeException closing = new IllegalStateException("closing a");
        Closes a = new Closes(closing);
        Closes b = new Closes(null, boom);
        Closes c = new Closes(null);
        TeeCharBackend tee = new TeeCharBackend(a, b, c);
        RuntimeException e = assertThrows(IllegalStateException.class, () -> tee.start((d, off, len) -> {}));
        assertSame(boom, e);
        assertSame(closing, e.getSuppressed()[0]);
        assertEquals(1, a.starts.get());
        assertEquals(1, a.closes.get());
        assertEquals(1, b.starts.get());
        assertEquals(0, b.closes.get());
        assertEquals(0, c.starts.get());
        assertEquals(0, c.closes.get());
        // As the machine closes a backend whose start it called.
        assertSame(closing, assertThrows(IllegalStateException.class, tee::close));
        assertEquals(2, a.closes.get());
        assertEquals(0, b.closes.get());
        assertEquals(0, c.closes.get());
        // start is once.
        tee.start((d, off, len) -> {});
        assertEquals(0, c.starts.get());
    }
}
