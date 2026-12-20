package org.boxtheta.javapower.wsconsole;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The handshake value, the host and CSP rules and the keepalive setting: rhyp's
 * {@code connection.rs} and {@code server.rs} unit tests, with its {@code base64.rs} tests
 * adapted to the key check that replaces its decoder.
 */
class AccessTest {
    /** The example of RFC 6455 section 1.3. */
    @Test
    void handshakeAcceptValue() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", Connection.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="));
    }

    @Test
    void literalHosts() {
        for (String ok : new String[] {"127.0.0.1:8080", "127.0.0.1", "[::1]:80", "[::1]", "10.1.2.3:1",
            "localhost:8080", "LOCALHOST", "localhost.:9"}) {
            assertTrue(Access.hostIsLiteral(ok), ok);
        }
        for (String bad : new String[] {"evil.com:8080", "localhost.evil.com", "[::1", "[::1]x", "",
            "127.0.0.1.nip.io:80", "vm.localhost:9", "127.0.0.1:evil.example", "1.2.3.4:80@evil.example",
            "[::1]:1:2", "localhost:x", "[1.2.3.4]", "::1"}) {
            assertFalse(Access.hostIsLiteral(bad), bad);
        }
        assertTrue(Access.hostIsLiteral("127.0.0.1:"), "an empty port is a port");
        List<String> allowed = List.of("http://VM.example:8023", "*");
        assertTrue(Access.hostIsTrusted(allowed, "vm.example:8023"));
        assertFalse(Access.hostIsTrusted(allowed, "vm.example:8024"));
        assertFalse(Access.hostIsTrusted(allowed, "evil.example:8023"));
        assertTrue(Access.hostIsTrusted(List.of(), "127.0.0.1:1"));
    }

    /** Host is empty, or host[:digits] with the host a bracketed IPv6 address or a reg-name. */
    @Test
    void hostSyntax() {
        for (String ok : new String[] {"", "a", "vm.example:8023", "127.0.0.1:", "[::1]", "[fe80::1]:0", "x%41y",
            "a-b_c~d!$&'()*+,;=", "localhost.:9"}) {
            assertTrue(Access.hostIsWellFormed(ok), ok);
        }
        for (String bad : new String[] {":80", "a:b:c", "a b", "a\tb", "[::1", "[::1]x", "[::1]:x", "[1.2.3.4]",
            "[vFF.x]", "%4", "%zz", "%\u0661\u0662", "a/b", "a?b", "a#b", "a@b", "\u00e9", "a:8 0"}) {
            assertFalse(Access.hostIsWellFormed(bad), bad);
        }
    }

    /** The address forms Rust's {@code IpAddr::from_str} takes, and some it does not. */
    @Test
    void ipLiteralsAsRustParsesThem() {
        for (String ok : new String[] {"0.0.0.0", "255.255.255.255", "::", "::1", "1::", "1::2", "fe80::1:2",
            "1:2:3:4:5:6:7:8", "1:2:3:4:5:6:7::", "::2:3:4:5:6:7:8", "::ffff:1.2.3.4", "1:2:3:4:5:6:1.2.3.4",
            "ABCD:ef01::", "0000:0000::0001"}) {
            assertTrue(IpLiteral.isIpAddress(ok), ok);
        }
        for (String bad : new String[] {"", "1.2.3", "1.2.3.4.5", "256.1.1.1", "01.1.1.1", "1.2.3.04", "1..2.3",
            ":::", "1:2:3:4:5:6:7:8:9", "1:2:3:4:5:6:7:8::", "1::2::3", "12345::", "::1.2.3.4:5", "1.2.3.4::",
            "::ffff:1.2.3", "fe80::1%eth0", "[::1]", "g::", " 1.2.3.4", "١.1.1.1"}) {
            assertFalse(IpLiteral.isIpAddress(bad), bad);
        }
    }

    /** Console names in messages are quoted as Rust's {@code {:?}} quotes them. */
    @Test
    void namesAreQuotedAsRustDebugQuotesThem() {
        assertEquals("\"oc2.rpc.0\"", WsConsoleServer.debugString("oc2.rpc.0"));
        assertEquals("\"a\\\"b\\\\c\\n\\t\\r\\0'\"", WsConsoleServer.debugString("a\"b\\c\n\t\r\u0000'"));
        assertEquals("\"\\u{1b}\\u{7f}é<\"", WsConsoleServer.debugString("\u001b\u007fé<"));
        assertEquals("\"\\u{301}\\u{200b}\"", WsConsoleServer.debugString("\u0301\u200b"));
    }

    @Test
    void pageCspTakesOnlyPlainHosts() {
        assertTrue(Access.pageCsp("127.0.0.1:80").contains("connect-src 'self' ws://127.0.0.1:80 wss://127.0.0.1:80;"));
        assertTrue(Access.pageCsp("[::1]:80").contains("ws://[::1]:80"));
        assertTrue(Access.pageCsp("x; script-src *").contains("connect-src 'self';"));
        assertTrue(Access.pageCsp("").contains("connect-src 'self';"));
    }

    /**
     * The key must be 16 bytes of padded base64. RFC 4648 section 10's vectors (rhyp tests its
     * own decoder with them) are what the JDK's codec and the re-encoding check go by.
     */
    @Test
    void webSocketKeyIsStrictBase64() {
        String[][] vectors = {{"", ""}, {"f", "Zg=="}, {"fo", "Zm8="}, {"foo", "Zm9v"}, {"foob", "Zm9vYg=="},
            {"fooba", "Zm9vYmE="}, {"foobar", "Zm9vYmFy"}};
        for (String[] v : vectors) {
            assertEquals(v[1], Base64.getEncoder().encodeToString(v[0].getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        }
        assertTrue(Connection.isWebSocketKey("dGhlIHNhbXBsZSBub25jZQ=="));
        assertTrue(Connection.isWebSocketKey("AAAAAAAAAAAAAAAAAAAAAA=="));
        for (String bad : new String[] {"short", "dGhlIHNhbXBsZSBub25jZQ", "dGhlIHNhbXBsZSBub25jZQ=",
            "AAAAAAAAAAAAAAAAAAAAAAAA", "dGhlIHNhbXBsZSBub25jZR==", "dGhlIHNhbXBsZSBub25jZQ==\n",
            "dGhlIHNhbXBsZSBub2!jZQ==", "dGhlIHNhbXBs=ZSBub25jZQ=", "", "Zg==Zg=="}) {
            assertFalse(Connection.isWebSocketKey(bad), bad);
        }
    }

    @Test
    void keepaliveIsSet() throws Exception {
        try (ServerSocketChannel l = ServerSocketChannel.open()) {
            l.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            try (SocketChannel s = SocketChannel.open(l.getLocalAddress()); SocketChannel a = l.accept()) {
                assertTrue(s.isConnected());
                WsConsoleServer.setKeepalive(a);
                assertTrue(a.getOption(StandardSocketOptions.SO_KEEPALIVE));
                if (a.supportedOptions().contains(jdk.net.ExtendedSocketOptions.TCP_KEEPIDLE)) {
                    assertEquals(60, a.getOption(jdk.net.ExtendedSocketOptions.TCP_KEEPIDLE));
                    assertEquals(10, a.getOption(jdk.net.ExtendedSocketOptions.TCP_KEEPINTERVAL));
                    assertEquals(6, a.getOption(jdk.net.ExtendedSocketOptions.TCP_KEEPCOUNT));
                }
            }
        }
    }
}
