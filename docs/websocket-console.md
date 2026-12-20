# WebSocket console

javapower can serve the machine's serial consoles (the `vty` devices) over WebSocket, to a browser
or any other WebSocket client. The server is the `ws-console` module, published as
`org.boxtheta.javapower:javapower-ws-console` (package `org.boxtheta.javapower.wsconsole`), which
an embedder adds only if it wants a network listener; the CLI uses it for its `--ws` option. rhyp,
the Rust port, has the same server: the paths, messages, status and close codes, limits and
defaults are the same, so one client, the built-in page and this document serve both. The Java
server is stricter than rhyp's with malformed or hostile input, which no well-formed client sends;
[Differences from rhyp](#differences-from-rhyp) lists where.

The server is plain JDK networking (`java.nio`) and threads, with no TLS and no other library: an
accept thread (`javapower-ws-accept`), and for each connection a thread that reads the request and
then the client's frames (`javapower-ws-<id>`) and, for a WebSocket, a writer thread
(`javapower-ws-<id>-out`), all daemon threads. It runs wherever the JDK does. An embedder that never
constructs the server gets no socket and no thread.

A console is usually a root shell, so whoever can open a WebSocket on the server owns the guest.
Read [Security](#security) before listening anywhere but on the loopback address.

## From the command line

```
app --ws [host:]port[,token=T][,origin=O]... [--console ws[,name=NAME]]...
```

- `--ws` starts the server: `host` defaults to 127.0.0.1, an IPv6 address goes in brackets
  (`--ws [::1]:8023`), port 0 picks a free port. The CLI prints the address it listens on, an IP
  address even when `--ws` named a host (`[javapower] WebSocket console server on 127.0.0.1:8023`).
  `token=T` requires the token `T` on every request (an empty token is a command-line error);
  `origin=O` allows web pages of the origin `O` (repeatable). `--ws` may be given once.
- Nothing listens until the whole command line has been read without error: then the server
  starts and its line is printed, followed by one line per `--console`, in command-line order
  (`[javapower] console vty@71000003 (rpc) on WebSocket /console/1` for a `--console ws`, the
  TCP address for a `--console tcp:`). A malformed option, such as an empty one after a stray
  comma (`--console ws,`), is a command-line error, with rhyp's messages.
- Every console of the machine is on the server: the first console, which stays on standard input
  and output too, is `/console/0`; each `--console tcp:...` and `--console ws` console follows in
  the order given, which is the order of their unit addresses, so the second console is
  `/console/1`. This holds wherever `--ws` stands on the command line. A console with
  `,name=NAME` is also `/console/NAME`. A `--console ws` console is reachable only through the
  server; a `--console tcp:` one stays on its TCP port as well.
- `--console ws` without `--ws` is a command-line error.
- Listening on an address that is not a loopback address without a token, or with a token
  shorter than 16 characters, prints a warning on stderr.
- `--ws 0.0.0.0:port` listens on IPv4 only; `--ws [::]:port` on IPv6 and, as IPv4-mapped
  addresses, on IPv4 as well. The printed address is the wildcard that listens (`0.0.0.0:8023`,
  `[::]:8023`). See [Listening on other addresses](#listening-on-other-addresses).

Open `http://127.0.0.1:8023/` (with `?token=T` when there is a token) in a browser for the
built-in page: a button per console and a plain terminal view of the selected one, which
reconnects by itself and marks what it missed.

## From a program

Add the artifact next to `javapower-emulator`:

```xml
<dependency>
  <groupId>org.boxtheta.javapower</groupId>
  <artifactId>javapower-ws-console</artifactId>
  <version>...</version>
</dependency>
```

```java
import org.boxtheta.javapower.papr.StdioCharBackend;
import org.boxtheta.javapower.papr.TeeCharBackend;
import org.boxtheta.javapower.wsconsole.WsConsoleOptions;
import org.boxtheta.javapower.wsconsole.WsConsoleServer;

try (WsConsoleServer server = WsConsoleServer.bind("127.0.0.1", 8023,
        new WsConsoleOptions().token("9f86d081884c7d65a3c1"))) {
    // The first console on standard input and output and on /console/0.
    cfg.console(new TeeCharBackend(new StdioCharBackend(), server.addConsole()));
    // A second console, only on the server: /console/1 and /console/oc2.rpc.0.
    cfg.addConsole(server.addConsole("oc2.rpc.0")).name("oc2.rpc.0");
    try (Emulator emu = new Emulator(cfg)) {
        emu.run();
    }
}
```

- `WsConsoleServer.bind(host, port, options)` (or `bind(InetSocketAddress, options)`) listens and
  starts the accept thread; `localAddress()` says where. It throws `IOException` if the socket
  cannot be bound and `IllegalArgumentException` for an empty token. The options are copied, so
  changing them afterwards does not reach the server. A host name is looked up and its addresses
  are tried in the order the lookup gives them until one can be bound. The socket is of the
  address's family: an IPv4 address, `0.0.0.0` included, listens on IPv4 only, and the IPv6
  wildcard `::` on IPv6 and IPv4 (the JDK makes IPv6 sockets dual-stack).
- `close()` returns, to any caller that is not one of the server's connection threads (that is,
  not inside an input sink on one), only once all of the server's threads have ended, also when
  an earlier `close()` was made from a sink and so could not wait for its own thread.
- `isClosed()` is true once `close()` has been called, and also if the listening socket failed in
  a way the accept thread cannot recover from (the connections then stay open until `close()`,
  which must still be called). An error while one connection is taken, such as an
  `OutOfMemoryError`, ends only that connection.
- `addConsole()` and `addConsole(name)` register a console and return a `WsConsole`, the
  `CharBackend` to give the machine (`MachineConfig.console` or `addConsole`). Its index is the
  number of consoles registered before it. Consoles may be registered at any time and are never
  removed, and a closed console cannot be started again: a second machine needs consoles of its
  own (registered on the same server, at the next indices, or on a new server). A name must be non-empty and unique on the server (`IllegalArgumentException`
  otherwise). The server's name for a console and the machine's (`MachineConfig.Console.name`, the
  guest-visible `label`) are separate; give both, as above. Nothing in the server is particular
  to the pseries machine: anything that drives a `CharBackend` can use a `WsConsole`.
- `TeeCharBackend` (in `javapower-platform`) puts one console on several backends, so the first
  console can stay on the terminal as well. It is useful without the server too. If one member's
  `start` throws, the members started before it are closed and the rest are never started or
  closed. The machine's check that each console has a backend of its own sees only the tee, not
  its members: do not give a member to another console as well.
- The machine starts and closes the `WsConsole` like any backend. Closing the machine closes its
  consoles: their clients are disconnected (close code 1001, reason `console closed`) and new
  ones get 410; a closed console stays listed and keeps its scrollback. `server.close()` (the
  server is `AutoCloseable`; close it after the machine) stops listening, closes every WebSocket
  with 1001 (`server closing`), ends the other connections and waits for the server's threads, at
  most a few seconds for clients that do not answer. The consoles stay usable as backends after
  that.
- Guest output never waits for a client: `write` appends to the scrollback and to each client's
  queue and returns. Input arrives on the connection threads; input that arrives before the
  machine's `start` of the console has returned is kept, up to 4096 bytes
  (`WsConsole.PENDING_INPUT_LIMIT`), and delivered first, by `start` on the machine's thread.
- Once a console's `close` has returned, its input sink is never called again, and no call to it
  is in progress on another thread, except calls that are themselves inside a `close` of some
  console or of the server. A sink may close any consoles and the server (from a connection
  thread, or from `start` delivering the pending input); closing a whole machine from a sink,
  which closes all its consoles, works: no such close waits for the sink call it is made from,
  nor for another sink call that is waiting in a close. A sink must not otherwise wait for a
  thread that is closing a console or the server, which may be waiting for that sink call to
  end.

## Protocol

### HTTP

HTTP/1.1 on the server's port. Every response other than a WebSocket upgrade closes the
connection.

| Request | Response |
|---|---|
| `GET /consoles` | `200`, JSON: `[{"index":0,"name":null,"path":"/console/0","clients":1,"closed":false}, ...]` |
| `GET /console/<index>` or `/console/<name>`, WebSocket upgrade | `101`, then the WebSocket |
| `GET /` | `200`, the built-in page (`404` when `servePage(false)`) |
| anything else | `404` for an unknown path, `405` for another method (`HEAD` works where `GET` does) |

- `<name>` is percent-decoded. A target of only digits is an index first, and a name if no
  console has that index. An unknown console is `404`, before any upgrade.
- Every HTTP/1.1 request needs exactly one `Host` header (`400` otherwise), and a `Host` must be
  well formed: a host, optionally followed by `:` and a port of digits, the host being an IPv6
  address in brackets, or a name or IPv4 address (letters, digits, `-._~!$&'()*+,;=` and `%XX`).
  An IPv6 address may carry a zone after `%` (`[fe80::1%25eth0]`, or `[::1%1]` as some clients
  send it): letters, digits, `-._~` and `%XX`; it counts as an IP address for the host rule
  below, as the address without the zone does. Anything else, such as
  `127.0.0.1:evil.example`, is `400`. Only spaces and tabs around a header value are ignored.
- `Authorization`, `Origin`, `Sec-Fetch-Site` and `Sec-Fetch-Mode` may appear once each; a second
  line of one of them is `400`.
- A header line with a control character other than tab (a bare CR or LF, NUL, DEL) is `400`.
- Upgrade errors: not a WebSocket request (`Upgrade` does not list `websocket`, with or without a
  `/version`, or `Connection` does not list `upgrade`) or a `Sec-WebSocket-Version` other than 13:
  `426`, with `Sec-WebSocket-Version: 13`. A missing or malformed `Sec-WebSocket-Key`, or
  HTTP/1.0: `400`. The console was closed by the machine: `410`. The console has
  `maxClients` clients: `503`. No subprotocol and no extension is negotiated.
- Access: a missing or wrong token is `401` (with `WWW-Authenticate: Bearer`); a `Host`, `Origin`
  or cross-site request the rules below refuse is `403`.
- Limits: the request head must arrive within `requestTimeout` (default 3 s; `408` otherwise) and
  fit in 8 KiB and 64 header lines (`431`); malformed requests get `400`.
- Query parameters on the upgrade: `replay=0` (or `replay=false`) skips the scrollback replay;
  `token=<token>` carries the token. Values are percent-decoded, and `+` is not a space.

### WebSocket frames (RFC 6455)

Server to client:

- Guest output as **binary** frames, always the raw console bytes (not necessarily UTF-8, and a
  multi-byte character may be split between frames). Whatever output is queued when the writer
  thread gets to it goes out as one frame.
- On connect, the console's scrollback (the last `scrollback` bytes of output, default 64 KiB) is
  sent first, unless `replay=0`. It does not count against the queue limit.
- **Text** frames are JSON notices. The only one is `{"skipped":N}`: the client fell more than
  `clientQueueLimit` bytes (default 256 KiB) behind and lost the N oldest bytes of its queued
  output; the next binary frame continues with the output that followed them. What a client
  receives is always a contiguous suffix of the output with marked gaps; a slow client never
  slows the guest down. Clients should ignore notices they do not know.
- Pings from the client are answered with pongs carrying the same payload.

Client to server:

- **Binary** messages are input bytes for the guest; **text** messages are accepted as their UTF-8
  bytes. Input from every client of a console goes to the guest, in the order the server's
  threads deliver it.
- Fragmented messages are reassembled and delivered whole. Pings get pongs; pongs are ignored.
- Client frames must be masked, and their lengths in the shortest encoding (a 16-bit length is
  at least 126, a 64-bit one at least 65536), as RFC 6455 requires.

### Close codes

| Code | When |
|---|---|
| the client's own | The client closed: its code is echoed (or no code if it sent none) |
| 1001 | The server is closing (`server closing`) or the console was closed by the machine (`console closed`) |
| 1002 | Protocol error: an unmasked frame, a length not in its shortest encoding (`bad length`), reserved bits or opcodes, a fragmented or over-long control frame, a continuation frame outside a message, a new message inside a fragmented one, an invalid close code |
| 1007 | A text message or close reason that is not UTF-8 |
| 1009 | A message over `maxMessage` (default 1 MiB), detected from the frame headers before the data is read (the length a continuation frame declares is compared with what the limit leaves, so no declared length gets past it) |
| 1006 (seen by the client) | The client accepted no data at all for `stallTimeout` (default 10 s) while output was waiting: it is dropped without a close frame, since the server is stuck in the middle of a frame to it |

After sending its close frame the server waits up to 2 seconds for the client's, then closes the
TCP connection.

## Limits and defaults

| Setting (`WsConsoleOptions`) | Default | Meaning |
|---|---|---|
| `scrollback(bytes)` | 64 KiB | Output each console keeps to replay to a new client; 0 keeps none |
| `maxClients(n)` | 8 | Clients per console; one more gets `503` |
| `clientQueueLimit(bytes)` | 256 KiB | Output queued per client before the oldest is skipped (`{"skipped":N}`) |
| `maxMessage(bytes)` | 1 MiB | Largest message a client may send; a larger one ends the connection with 1009. At most `MAX_MESSAGE_LIMIT` (2 GiB less 64 bytes), since a message is reassembled in one Java array |
| `requestTimeout(t)` | 3 s | Time to send the request head; a slower client gets `408`. At most `MAX_TIMEOUT` (2^61 ns, about 73 years) |
| `maxConnections(n)` | 64 | Connections open at once, WebSockets included; at the limit a new connection closes the oldest one that is not a WebSocket, or is itself closed if all are WebSockets. Keep it above consoles times `maxClients` |
| `stallTimeout(t)` | 10 s | How long a write to a client may make no progress before the client is dropped. At most `MAX_TIMEOUT` |
| `allowOrigin(origin)` | none | Browser origins allowed besides the server's own (repeatable; `*` allows every origin) |
| `token(token)` | none | Token every request must carry |
| `servePage(on)` | true | Whether `GET /` serves the built-in page |

Sizes are `int`s and negative ones are refused (`IllegalArgumentException`); a queue limit or
connection limit below 1 counts as 1, a timeout below a millisecond as one millisecond and one
above `WsConsoleOptions.MAX_TIMEOUT` as that (the server adds timeouts to clock readings in
nanoseconds). No value makes a connection fail. Each
setting has a getter of the same name.

A message being assembled grows as its data arrives (not by the length a frame declares), by
doubling, never beyond `maxMessage`, and is handed to the console's sink in the array it was
assembled in; a text message is checked for UTF-8 in place. Reading a message costs time linear
in its size, however the client splits it, and allocates about twice its size in all (measured:
2,117,320 bytes to read a text message of 1 MiB less a byte, and none to check it). The most a connection's reader holds at once is during the
last doubling, the old array and the new one: at most 1.5 times `maxMessage`, plus a 16 KiB read
buffer (no read asks for more than 16 KiB).

Fixed: a request head of at most 8 KiB and 64 header lines; 4096 bytes of input buffered before
the machine starts a console; 2 seconds of waiting for the client's close frame; and, when the
server listens on an address that is not a loopback address, TCP keepalive on every connection
(first probe after 60 s idle, then every 10 s, 6 probes, where the JDK can set these on the host:
Linux, macOS and Windows), so a client that vanishes without closing does not hold its console
slot.

## Security

The defences, in order:

1. **The bind address.** A loopback address (the default of the CLI, 127.0.0.1) keeps other hosts
   out. Other users of the same host can still connect, hence the token.
2. **The token** (`token=` on the command line, `WsConsoleOptions.token`). When set, every
   request must carry it, or gets `401`. An `Authorization: Bearer <token>` header decides when
   present (a wrong one fails even with the right `?token=`, and so does `Bearer` with no token
   after it); otherwise the `token` query parameter. It is compared in constant time. The server
   does not limit how fast tokens may be tried: use at least 16 random characters, for example
   `openssl rand -hex 16` (the CLI warns about a shorter one beyond loopback). Traffic is not encrypted, so a token only protects against those who
   cannot watch the connection. The built-in page takes the token from its own URL
   (`/?token=...`), uses it for its requests, and removes it from the address bar.
3. **Defences against web pages**, which a browser lets reach 127.0.0.1:
   - Without a token, every request must name the server by a host DNS rebinding cannot point
     elsewhere: `Host` must be an IP address, `localhost`, or the host and port of an allowed
     origin, or the request gets `403`. (A page on a name the attacker controls, rebound to
     127.0.0.1, is "same origin" with the server, and a browser sends its same-origin GETs
     without `Origin`.) Names under `.localhost` do not count, since not every resolver keeps
     them local. So a native client that reaches the server by a host name needs that name
     allowed (`origin=http://name:port`) or a token. The server never looks a `Host` up: it
     recognises IP address literals itself.
   - A request with `Origin` is refused (`403`) unless the origin is allowed (`origin=`,
     `allowOrigin`) or is the server's own: `http://` or `https://` followed by the `Host`
     header, which is the built-in page. `*` allows every origin, so any page the user visits
     could type into the consoles: use it only with a token.
   - A request without `Origin` but marked `Sec-Fetch-Site: cross-site` by the browser is refused
     unless it is a navigation (`Sec-Fetch-Mode: navigate`).
   - The page is served with a Content-Security-Policy that allows only its own inline script and
     style and connections back to the server, with `X-Frame-Options: DENY` and
     `Referrer-Policy: no-referrer`; it may not be framed.
4. **Resource limits** against clients that connect without authenticating: the request head's
   size and time, `maxConnections` with eviction of the oldest connection that is not a
   WebSocket, `maxClients` per console, bounded output queues, and TCP keepalive beyond
   loopback.

### Listening on other addresses

`--ws 0.0.0.0:8023` (or a specific interface address) makes the consoles reachable from other
hosts: `0.0.0.0` on every IPv4 address of the host, and only there. `--ws [::]:8023` listens on
every IPv6 address and, as IPv4-mapped addresses, on every IPv4 address too. rhyp's `[::]`
does the same where the system's default for IPv6 sockets is dual-stack (Linux with the default
`net.ipv6.bindv6only=0`, macOS): Rust's listener leaves `IPV6_V6ONLY` alone. Where the default
is IPv6 only (Linux with `bindv6only=1`, Windows), rhyp's `[::]` listens on IPv6 only, while the
JDK opens its IPv6 sockets dual-stack everywhere and offers no option to change it. Keep in mind:

- **Use a token.** Without one, any host that can reach the port and names the server by its IP
  address in `Host` (as `http://192.0.2.10:8023/` does) is let in: the Host rule stops DNS
  rebinding, not other hosts. The CLI warns when it listens beyond loopback without a token.
- Clients that reach the server by a host name, such as `http://vmhost.example:8023/`, send that
  name in `Host`. Without a token they get `403` unless `origin=http://vmhost.example:8023` is
  given; with a token, the built-in page works under any name, since its requests are
  same-origin.
- There is **no TLS**: the token and every keystroke cross the network in clear text. For
  anything but loopback, keep the server on 127.0.0.1 and reach it through an SSH tunnel:

  ```
  ssh -N -L 8023:127.0.0.1:8023 vmhost       # then open http://127.0.0.1:8023/ locally
  ```

  or put it behind a reverse proxy that terminates TLS and forwards WebSocket upgrades (the
  server then sees the proxy's connections; allow the public origin, e.g.
  `origin=https://consoles.example.com`, and keep a token).

## Client examples

A browser page on an allowed origin (or the browser console on the built-in page):

```js
const token = "9f86d081884c7d65a3c1";
const ws = new WebSocket("ws://127.0.0.1:8023/console/0?token=" + encodeURIComponent(token));
ws.binaryType = "arraybuffer";
const decoder = new TextDecoder("utf-8");
ws.onmessage = (e) => {
  if (typeof e.data === "string") {               // a notice
    const n = JSON.parse(e.data);
    if (typeof n.skipped === "number") console.log(`[${n.skipped} bytes skipped]`);
    return;
  }
  console.log(decoder.decode(new Uint8Array(e.data), { stream: true }));   // guest output
};
ws.onopen = () => ws.send(new TextEncoder().encode("uname -a\r"));       // input
ws.onclose = (e) => console.log("closed", e.code, e.reason);
```

A browser cannot set the `Authorization` header on a WebSocket, so it passes the token as the
query parameter. A page served from another origin also needs that origin allowed.

From a shell, with a generic WebSocket client; this example uses
[websocat](https://github.com/vi/websocat), but any client that speaks RFC 6455 will do:

```
websocat --binary -H 'Authorization: Bearer 9f86d081884c7d65a3c1' ws://127.0.0.1:8023/console/0
curl -H 'Authorization: Bearer 9f86d081884c7d65a3c1' http://127.0.0.1:8023/consoles
```

Such clients usually send no `Origin`, and these name the server by an IP address, so they pass
the host check without a token too when the server has none. Terminal input in line mode sends a
line at a time with `\n`; most guest consoles expect `\r` for Enter, as the built-in page sends.

From Java, the JDK's own client (`java.net.http.WebSocket`) works too:

```java
WebSocket ws = HttpClient.newHttpClient().newWebSocketBuilder()
        .header("Authorization", "Bearer 9f86d081884c7d65a3c1")
        .buildAsync(URI.create("ws://127.0.0.1:8023/console/0"), new WebSocket.Listener() {
            @Override public CompletionStage<?> onBinary(WebSocket w, ByteBuffer data, boolean last) {
                // guest output
                w.request(1);
                return null;
            }
        }).join();
ws.sendBinary(ByteBuffer.wrap("uname -a\r".getBytes(StandardCharsets.US_ASCII)), true);
```

## Differences from rhyp

The Java server answers every well-formed client as rhyp's does. With malformed or hostile input
it is stricter, so that the same changes can be made in rhyp (paths below are in the rhyp
repository, under `crates/rhyp/src/ws_console/` unless they say otherwise):

| Java | rhyp, the laxer behaviour |
|---|---|
| A frame length not in its shortest encoding is a protocol error (1002, `bad length`), on data and control frames | `frame.rs` `parse_header` (lines 60-79) takes any 16- or 64-bit length |
| A header line with a control character other than tab (bare CR or LF, NUL, DEL, others below 0x20) is `400` | `http.rs` `parse_head` (lines 170-186) splits on CRLF only and keeps the rest of the line |
| `Host` must be `host` or `host:digits` (IPv6 in brackets, optionally with a zone; names of `reg-name` characters), else `400`; the trusted-host check requires the same | `connection.rs` `handle` (lines 273-278) checks only the number of `Host` lines; `host_is_literal` (lines 486-500) ignores what follows the last `:` (or the `]`, after a `:`), so `127.0.0.1:evil.example` and `[::1]:1:2` are trusted |
| `Authorization`, `Origin`, `Sec-Fetch-Site`, `Sec-Fetch-Mode` may appear once (`400` otherwise) | `http.rs` `Request::header` (lines 32-45) joins repeated lines with `, `, and `connection.rs` `check_access` (lines 459-466) then compares the joined value, so two `Sec-Fetch-Site: cross-site` lines are not `cross-site` |
| `Authorization: Bearer` with no token fails (`401`) whatever the query says | `connection.rs` `check_access` (lines 419-425): `split_once(' ')` finds no space in the trimmed value `Bearer`, so the query's token decides |
| A close made from a sink parks every sink call its thread is making, on every console: two sinks that close their console at once, one that closes the console while another closes the server, and two sinks on different consoles that each close both (closing a machine from a sink) do not wait for each other | `console.rs` `close` (lines 289-303) waits for every delivery on other threads, including those waiting in a `close` themselves, and `server.rs` `close` (lines 335-369) joins every other connection thread |
| `start` delivers the pending input without the console's lock held, so its sink may close the server while other connections deliver input | `console.rs` `start` (lines 275-287) calls the sink with the input lock held; a connection thread delivering meanwhile blocks on it, and `server.rs` `close` joins that thread |
| A message is assembled as its data arrives, so a frame header declaring up to `maxMessage` costs memory only as data comes | `connection.rs` `reader_loop` (lines 504-562) buffers the whole frame before handing it on (bounded by `max_message`, so not a weakness) |
| A close from outside after a close made from a sink waits for the connection thread the first could not wait for | `server.rs` `close` (lines 335-369) takes the connection list and skips its own thread; the next `close` finds the list empty |
| Timeouts are clamped to `MAX_TIMEOUT`, so no value overflows a deadline | `server.rs` `request_timeout`, `stall_timeout` (lines 136-157) clamp only from below, and `connection.rs` line 140 (`Instant::now() + request_timeout`) panics on overflow |
| Only spaces and tabs are trimmed around header values and list items; other white space is part of the value (a `Host` behind a no-break space is `400`) | `http.rs` `parse_head` line 185 and `Request::header_has_token`/`header_has_protocol` (lines 48-66) use `str::trim`, which removes all Unicode white space |
| The CLI warns about a token shorter than 16 characters beyond loopback | `crates/rhyp-cli/src/app.rs` (lines 246-253) warns only about a missing token |
| `TeeCharBackend.start` that fails midway closes the members it started, and the others are never started or closed | `crates/rhyp/src/backend/tee.rs` `start` and `close` (lines 59-69) |

Where Java is laxer, on purpose: an IPv6 address with a zone in `Host` (`[::1%1]`, as Python's
`websockets` and the JDK's client send for a URI with a zone) counts as an IP address for the
host rule, so it is let in without a token; rhyp's `host_is_literal` (`connection.rs` lines
486-500) parses the bracketed part with `IpAddr::from_str`, which takes no zone, and answers
`403` without a token (with one, rhyp does not look at `Host` and lets it in, as Java does).

A client that ends the stream without a close frame gets none of the output and pongs still
queued for it, in both servers (`console.rs` `next_batch`, line 436, stops once the reader is
done).

Other differences, which no client sees: the duplicate-name message quotes the name as Rust's
`{:?}` does, but Rust's test for printable characters outside ASCII is approximated; a name
that resolves to several addresses is tried in the JDK's order (IPv4 first by default), not
`getaddrinfo`'s; and the IPv6 wildcard is dual-stack even where the system's default makes
rhyp's IPv6-only (see [Listening on other addresses](#listening-on-other-addresses)).
