/**
 * WebSocket access to the serial consoles (the {@code vty} devices) of a machine, in the
 * {@code javapower-ws-console} artifact, which an embedder adds only if it wants a network
 * listener; the CLI uses it for its {@code --ws} option.
 *
 * <p>A {@link org.boxtheta.javapower.wsconsole.WsConsoleServer} listens on one TCP port. Each
 * console registered with {@link org.boxtheta.javapower.wsconsole.WsConsoleServer#addConsole} is a
 * {@link org.boxtheta.javapower.wsconsole.WsConsole}, a
 * {@link org.boxtheta.javapower.papr.CharBackend} the machine is given like any other console
 * backend; clients reach it as a WebSocket at {@code /console/<index>} or
 * {@code /console/<name>}. Any number of clients (up to a limit) may share a console: all of
 * them see the output, and input from any of them goes to the guest.
 * {@link org.boxtheta.javapower.papr.TeeCharBackend} puts one console on several backends, e.g.
 * standard input and output and the WebSocket server. Nothing here depends on the pseries machine:
 * any {@code CharBackend} consumer can use the consoles.
 *
 * <p>The server is plain JDK networking and threads, with no TLS and no other library: an accept
 * thread ({@code javapower-ws-accept}), and for each connection a thread that reads the request
 * and then the client's frames ({@code javapower-ws-<id>}) and, for a WebSocket, a writer thread
 * ({@code javapower-ws-<id>-out}), all daemon threads. Guest output never waits for a client:
 * see {@link org.boxtheta.javapower.wsconsole.WsConsole}. An embedder that never constructs the
 * server gets no socket and no thread.
 *
 * <h2>Example</h2>
 *
 * <pre>{@code
 * WsConsoleServer server = WsConsoleServer.bind("127.0.0.1", 8023,
 *         new WsConsoleOptions().token("9f86d081884c7d65"));
 * WsConsole serial0 = server.addConsole();            // /console/0
 * WsConsole rpc = server.addConsole("oc2.rpc.0");     // /console/1 and /console/oc2.rpc.0
 * cfg.console(serial0);
 * cfg.addConsole(rpc).name("oc2.rpc.0");
 * try (Emulator emu = new Emulator(cfg)) {
 *     // Clients connect to ws://127.0.0.1:8023/console/0?token=9f86d081884c7d65
 *     // or open http://127.0.0.1:8023/?token=9f86d081884c7d65 in a browser.
 *     emu.run();
 * } finally {
 *     server.close();      // after the machine, which closes the consoles
 * }
 * }</pre>
 *
 * <h2>Protocol</h2>
 *
 * <p>HTTP/1.1 on the server's port; every response other than a WebSocket upgrade closes the
 * connection.
 *
 * <ul>
 *   <li>{@code GET /consoles}: 200, JSON:
 *       {@code [{"index":0,"name":null,"path":"/console/0","clients":1,"closed":false}, ...]}.
 *   <li>{@code GET /console/<index>} or {@code /console/<name>} with a WebSocket upgrade: 101,
 *       then the WebSocket.
 *   <li>{@code GET /}: 200, the built-in page (404 when
 *       {@link org.boxtheta.javapower.wsconsole.WsConsoleOptions#servePage} is off).
 *   <li>Anything else: 404 for an unknown path, 405 for another method ({@code HEAD} works where
 *       {@code GET} does).
 * </ul>
 *
 * <ul>
 *   <li>{@code <name>} is percent-decoded. A target of only digits is an index first, and a name
 *       if no console has that index. An unknown console is 404, before any upgrade.
 *   <li>Every HTTP/1.1 request needs exactly one {@code Host} header (400 otherwise), of the form
 *       {@code host} or {@code host:port} with a port of digits (an IPv6 address in brackets;
 *       400 otherwise). {@code Authorization}, {@code Origin}, {@code Sec-Fetch-Site} and
 *       {@code Sec-Fetch-Mode} may appear once each, and a header line may not hold a control
 *       character other than tab (400 otherwise).
 *   <li>Upgrade errors: not a WebSocket request ({@code Upgrade} does not list
 *       {@code websocket}, with or without a {@code /version}, or {@code Connection} does not
 *       list {@code upgrade}) or {@code Sec-WebSocket-Version} other than 13: 426 (with
 *       {@code Sec-WebSocket-Version: 13}); a missing or malformed {@code Sec-WebSocket-Key}, or
 *       HTTP/1.0: 400; console closed by the machine: 410; console at
 *       {@link org.boxtheta.javapower.wsconsole.WsConsoleOptions#maxClients}: 503. No subprotocol
 *       and no extension is negotiated.
 *   <li>Request limits: the request head must arrive within
 *       {@link org.boxtheta.javapower.wsconsole.WsConsoleOptions#requestTimeout} (default 3 s;
 *       408) and fit in 8 KiB and 64 header lines (431); malformed requests get 400. At most
 *       {@link org.boxtheta.javapower.wsconsole.WsConsoleOptions#maxConnections} connections
 *       (default 64, WebSockets included) are open at once: a new one closes the oldest
 *       connection that is not a WebSocket, or is itself closed if all are WebSockets. A response
 *       is followed by closing the connection at once, unless the client sent more than its
 *       request (then the server drains that for up to a second, so the client is not reset
 *       before it reads the response).
 *   <li>Query parameters: {@code replay=0} (or {@code replay=false}) on the upgrade skips the
 *       scrollback replay; {@code token=<token>} carries the token (below). Values are
 *       percent-decoded; {@code +} is not a space.
 * </ul>
 *
 * <p>WebSocket (RFC 6455):
 *
 * <ul>
 *   <li>Server to client: guest output as binary frames, always raw console bytes; whatever
 *       output is queued when the writer gets to it goes out as one frame. On connect, the
 *       console's scrollback (the last
 *       {@link org.boxtheta.javapower.wsconsole.WsConsoleOptions#scrollback} bytes of output) is
 *       sent first, unless {@code replay=0}; it does not count against the queue limit. Text
 *       frames are JSON notices; the only one is {@code {"skipped":N}}: a client that fell more
 *       than {@link org.boxtheta.javapower.wsconsole.WsConsoleOptions#clientQueueLimit} bytes
 *       behind lost the N oldest bytes of its queued output, and the next binary frame continues
 *       with the output that followed them. Clients should ignore notices they do not know. Pongs
 *       answer pings with the same payload.
 *   <li>Client to server: binary messages are input bytes; text messages are accepted as their
 *       UTF-8 bytes. Fragmented messages are reassembled and delivered whole. Pings get pongs,
 *       pongs are ignored. Frames must be masked, with lengths in their shortest encoding.
 *   <li>Close codes sent by the server: the client's own code echoed (or no code if it sent none)
 *       when the client closes; 1001 when the server or the console closes ({@code server closing},
 *       {@code console closed}); 1002 for a protocol error (an unmasked frame, a length not in
 *       its shortest encoding, reserved bits or
 *       opcodes, a fragmented or over-long control frame, a continuation frame outside a
 *       message, a new message inside a fragmented one, an invalid close code); 1007 for a text
 *       message or close reason that is not UTF-8; 1009 for a message over
 *       {@link org.boxtheta.javapower.wsconsole.WsConsoleOptions#maxMessage} (checked against
 *       frame headers, before the data is read). A client that accepts no data at all for
 *       {@link org.boxtheta.javapower.wsconsole.WsConsoleOptions#stallTimeout} (default 10 s)
 *       while output is waiting is dropped without a close frame (the server is stuck in the
 *       middle of a frame to it; the client sees 1006). After its close frame the server waits up
 *       to 2 seconds for the client's, then closes the TCP connection.
 * </ul>
 *
 * <h2>Security</h2>
 *
 * <p>A console is usually a root shell, so whoever can open a WebSocket on the server owns the
 * guest. The defences are, in order:
 *
 * <ul>
 *   <li><b>The bind address</b>, chosen by the caller: a loopback address keeps other hosts out
 *       (the CLI defaults to 127.0.0.1). An IPv4 address, {@code 0.0.0.0} included, listens on
 *       IPv4 only. Other local users can still connect, hence:
 *   <li><b>An optional token</b>
 *       ({@link org.boxtheta.javapower.wsconsole.WsConsoleOptions#token}; {@code bind} refuses an
 *       empty one; use at least 16 random characters): when set, every request must carry it, or
 *       gets 401. An {@code Authorization: Bearer <token>} header decides when present (a wrong
 *       one fails even with the right {@code ?token=}, and so does one with no token after
 *       {@code Bearer}); otherwise the {@code token} query
 *       parameter. It is compared in constant time. Traffic is not encrypted, so a token only
 *       protects against those who cannot watch the connection. The built-in page takes the token
 *       from its own URL ({@code /?token=...}) and then removes it from the address bar.
 *   <li><b>Defences against web pages</b>, which a browser lets reach {@code 127.0.0.1}: without
 *       a token, every request must name the server by a host DNS rebinding cannot point
 *       elsewhere ({@code Host} must be an IP address, {@code localhost}, or the host and port of
 *       an allowed origin, or the request gets 403; names under {@code .localhost} do not count);
 *       a request with {@code Origin} is refused (403) unless the origin is allowed
 *       ({@link org.boxtheta.javapower.wsconsole.WsConsoleOptions#allowOrigin}) or is the
 *       server's own ({@code http://} or {@code https://} followed by {@code Host}: the built-in
 *       page); a request without {@code Origin} but marked {@code Sec-Fetch-Site: cross-site} by
 *       the browser is refused unless it is a navigation; the page is served with a
 *       Content-Security-Policy that allows only its own inline script and style and connections
 *       back to the server, and may not be framed.
 *   <li><b>Resource limits</b> against clients that connect without authenticating: request head
 *       size and time, {@link org.boxtheta.javapower.wsconsole.WsConsoleOptions#maxConnections}
 *       with eviction of the oldest connection that is not a WebSocket, per-console client
 *       limits, bounded output queues, and TCP keepalive (first probe after 60 s idle, then every
 *       10 s, 6 probes) on connections when the server listens on an address that is not a
 *       loopback address.
 * </ul>
 *
 * <p>{@code docs/websocket-console.md} in the source repository describes all of this at more
 * length, with the command line and client examples.
 */
package org.boxtheta.javapower.wsconsole;
