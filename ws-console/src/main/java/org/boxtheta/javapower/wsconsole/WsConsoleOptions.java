package org.boxtheta.javapower.wsconsole;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Settings of a {@link WsConsoleServer}. Start from {@code new WsConsoleOptions()} (the
 * defaults) and chain the setters; {@link WsConsoleServer#bind} takes a copy, so later changes do
 * not reach a running server. Each setting has a getter of the same name.
 */
public final class WsConsoleOptions {
    /**
     * The largest {@link #maxMessage}: a message is reassembled in one Java array, so it cannot
     * reach 2 GiB.
     */
    public static final int MAX_MESSAGE_LIMIT = Integer.MAX_VALUE - 64;

    private int scrollback = 64 * 1024;
    private int maxClients = 8;
    private int clientQueueLimit = 256 * 1024;
    private int maxMessage = 1024 * 1024;
    private final List<String> allowedOrigins = new ArrayList<>();
    private String token;
    private boolean servePage = true;
    private Duration requestTimeout = Duration.ofSeconds(3);
    private int maxConnections = 64;
    private Duration stallTimeout = Duration.ofSeconds(10);

    /** The defaults. */
    public WsConsoleOptions() {}

    /** A copy of {@code o}. */
    public WsConsoleOptions(WsConsoleOptions o) {
        scrollback = o.scrollback;
        maxClients = o.maxClients;
        clientQueueLimit = o.clientQueueLimit;
        maxMessage = o.maxMessage;
        allowedOrigins.addAll(o.allowedOrigins);
        token = o.token;
        servePage = o.servePage;
        requestTimeout = o.requestTimeout;
        maxConnections = o.maxConnections;
        stallTimeout = o.stallTimeout;
    }

    private static int nonNegative(int v, String what) {
        if (v < 0) {
            throw new IllegalArgumentException(what + " is negative: " + v);
        }
        return v;
    }

    /**
     * The longest timeout: {@code 2^61} nanoseconds, about 73 years. The server adds timeouts to
     * {@link System#nanoTime} values in nanoseconds, so a longer one would overflow; it is
     * taken as this one.
     */
    public static final Duration MAX_TIMEOUT = Duration.ofNanos(1L << 61);

    /** {@code t}, at least one millisecond and at most {@link #MAX_TIMEOUT}. */
    private static Duration clampTimeout(Duration t, String what) {
        Objects.requireNonNull(t, what);
        Duration min = Duration.ofMillis(1);
        if (t.compareTo(min) < 0) {
            return min;
        }
        return t.compareTo(MAX_TIMEOUT) > 0 ? MAX_TIMEOUT : t;
    }

    /**
     * Bytes of output each console keeps to replay to a client when it connects (default
     * 64 KiB; 0 keeps none).
     */
    public WsConsoleOptions scrollback(int bytes) {
        scrollback = nonNegative(bytes, "scrollback");
        return this;
    }

    public int scrollback() {
        return scrollback;
    }

    /** The most clients one console may have at once (default 8); one more gets 503. */
    public WsConsoleOptions maxClients(int n) {
        maxClients = nonNegative(n, "maxClients");
        return this;
    }

    public int maxClients() {
        return maxClients;
    }

    /**
     * The most output bytes queued for one client (default 256 KiB, at least 1), not counting the
     * scrollback replayed when it connects. A client that falls further behind loses the oldest
     * queued output and gets a {@code {"skipped":N}} notice instead, so that a slow client costs
     * bounded memory, never slows the guest, and catches up with the newest output.
     */
    public WsConsoleOptions clientQueueLimit(int bytes) {
        clientQueueLimit = Math.max(1, nonNegative(bytes, "clientQueueLimit"));
        return this;
    }

    public int clientQueueLimit() {
        return clientQueueLimit;
    }

    /**
     * The largest message a client may send (default 1 MiB, at most {@link #MAX_MESSAGE_LIMIT});
     * a larger one ends the connection with close code 1009.
     */
    public WsConsoleOptions maxMessage(int bytes) {
        maxMessage = Math.min(MAX_MESSAGE_LIMIT, nonNegative(bytes, "maxMessage"));
        return this;
    }

    public int maxMessage() {
        return maxMessage;
    }

    /**
     * Accept requests from browser pages of {@code origin} (e.g. {@code http://example.com:8080},
     * compared case-insensitively; {@code *} allows every origin, which lets any web page the
     * user visits type into the consoles: use it only with a token). May be called several
     * times.
     */
    public WsConsoleOptions allowOrigin(String origin) {
        allowedOrigins.add(Objects.requireNonNull(origin, "origin"));
        return this;
    }

    /** The origins given to {@link #allowOrigin}, in order. */
    public List<String> allowedOrigins() {
        return List.copyOf(allowedOrigins);
    }

    /**
     * Require {@code token} on every request, as {@code Authorization: Bearer <token>} or as the
     * query parameter {@code token=<token>}; null requires none (the default). Use a random token
     * of at least 16 characters (128 bits from a good random source is plenty); an empty token
     * makes {@link WsConsoleServer#bind} fail.
     */
    public WsConsoleOptions token(String token) {
        this.token = token;
        return this;
    }

    /** The token, or null. */
    public String token() {
        return token;
    }

    /** Whether {@code GET /} serves the built-in page (default true); without it, {@code /} is 404. */
    public WsConsoleOptions servePage(boolean on) {
        servePage = on;
        return this;
    }

    public boolean servePage() {
        return servePage;
    }

    /**
     * How long a client has to send its request head (default 3 s, at least 1 ms, at most
     * {@link #MAX_TIMEOUT}); a slower one gets 408.
     */
    public WsConsoleOptions requestTimeout(Duration t) {
        requestTimeout = clampTimeout(t, "requestTimeout");
        return this;
    }

    public Duration requestTimeout() {
        return requestTimeout;
    }

    /**
     * The most connections open at once, WebSockets included (default 64; at least 1). When a new
     * connection would exceed it, the oldest connection that is not a WebSocket (one still
     * sending its request, or being answered) is closed to make room; if every connection is a
     * WebSocket, the new one is closed instead. Keep it above the number of consoles times
     * {@link #maxClients}.
     */
    public WsConsoleOptions maxConnections(int n) {
        maxConnections = Math.max(1, nonNegative(n, "maxConnections"));
        return this;
    }

    public int maxConnections() {
        return maxConnections;
    }

    /**
     * How long a write to a client may make no progress before the client is dropped (default
     * 10 s, at least 1 ms, at most {@link #MAX_TIMEOUT}): a client that accepts no data at all,
     * as opposed to one that is merely slow (which skips output instead).
     */
    public WsConsoleOptions stallTimeout(Duration t) {
        stallTimeout = clampTimeout(t, "stallTimeout");
        return this;
    }

    public Duration stallTimeout() {
        return stallTimeout;
    }

    /** The settings, with the token shown only as set or not. */
    @Override
    public String toString() {
        return "WsConsoleOptions[scrollback=" + scrollback + ", maxClients=" + maxClients + ", clientQueueLimit="
                + clientQueueLimit + ", maxMessage=" + maxMessage + ", allowedOrigins=" + allowedOrigins + ", token="
                + (token == null ? "none" : "<set>") + ", servePage=" + servePage + ", requestTimeout="
                + requestTimeout + ", maxConnections=" + maxConnections + ", stallTimeout=" + stallTimeout + "]";
    }
}
