package org.boxtheta.javapower.wsconsole;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.boxtheta.javapower.wsconsole.Http.Request;
import org.boxtheta.javapower.wsconsole.Http.Response;

/**
 * The access rules of the server: token, {@code Host}, {@code Origin} and fetch metadata (see
 * the package documentation), and the Content-Security-Policy of the built-in page.
 */
final class Access {
    private Access() {}

    /**
     * The headers the rules read that a request may have only once (besides {@code Host}, which
     * must appear exactly once): a request with two lines of one of them is a bad request.
     */
    static final List<String> SINGLE_HEADERS = List.of("authorization", "origin", "sec-fetch-site", "sec-fetch-mode");

    /** The token, host and origin checks: null if the request may go on, else the refusal. */
    static Response check(WsConsoleOptions opts, Request req) {
        String token = opts.token();
        if (token != null) {
            // An Authorization: Bearer header is the credential when present (a wrong one fails
            // even if the query has the right token, and so does one with no token at all);
            // otherwise the token query parameter.
            byte[] presented = null;
            String auth = req.header("authorization");
            if (auth != null) {
                int sp = auth.indexOf(' ');
                if (Http.eqIgnoreAsciiCase(sp < 0 ? auth : auth.substring(0, sp), "bearer")) {
                    presented = Http.trim(sp < 0 ? "" : auth.substring(sp + 1)).getBytes(StandardCharsets.UTF_8);
                }
            }
            if (presented == null) {
                presented = req.queryParam("token");
            }
            if (presented == null || !Http.constantTimeEq(presented, token.getBytes(StandardCharsets.UTF_8))) {
                return Response.text(401, "a valid token is required").header("WWW-Authenticate", "Bearer");
            }
        }
        String host = req.header("host");
        if (host == null) {
            host = "";
        }
        List<String> origins = opts.allowedOrigins();
        // Without a token, every request must name a host DNS rebinding cannot point at the
        // server: browsers send a rebound page's same-origin requests without Origin.
        if (token == null && !hostIsTrusted(origins, host)) {
            return Response.text(403,
                    "host not allowed: use an IP address or localhost, allow this origin, or use a token");
        }
        String origin = req.header("origin");
        if (origin != null) {
            String lo = Http.asciiLower(origin);
            String authority = stripScheme(lo);
            boolean sameOrigin = authority != null && authority.equals(Http.asciiLower(host));
            boolean allowed = false;
            for (String a : origins) {
                if (a.equals("*") || Http.eqIgnoreAsciiCase(a, origin)) {
                    allowed = true;
                    break;
                }
            }
            if (!allowed && !sameOrigin) {
                return Response.text(403, "origin not allowed");
            }
            return null;
        }
        // A browser request from another site without Origin (a cross-site GET by fetch or an
        // embedded resource): only navigations to the server's pages are fine.
        String site = req.header("sec-fetch-site");
        String mode = req.header("sec-fetch-mode");
        boolean crossSite = site != null && Http.eqIgnoreAsciiCase(site, "cross-site");
        boolean navigation = mode != null && Http.eqIgnoreAsciiCase(mode, "navigate");
        if (crossSite && !navigation) {
            return Response.text(403, "cross-site request");
        }
        return null;
    }

    /** What follows {@code http://} or {@code https://} in {@code origin}, or null. */
    private static String stripScheme(String origin) {
        if (origin.startsWith("http://")) {
            return origin.substring(7);
        }
        if (origin.startsWith("https://")) {
            return origin.substring(8);
        }
        return null;
    }

    /**
     * Whether a {@code Host} header can be trusted without a token: an IP address,
     * {@code localhost}, or the host (and port) of an allowed origin.
     */
    static boolean hostIsTrusted(List<String> allowedOrigins, String host) {
        if (hostIsLiteral(host)) {
            return true;
        }
        for (String o : allowedOrigins) {
            String authority = stripScheme(Http.asciiLower(o));
            if (authority != null && Http.eqIgnoreAsciiCase(authority, host)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a {@code Host} header is well formed (RFC 9110 section 7.2, RFC 3986 section
     * 3.2.2): empty (allowed for a request whose target has no authority), or a host optionally
     * followed by {@code :} and a port of digits only. The host is an IPv6 address in brackets,
     * optionally with a zone ({@link #bracketedAddress}), or a registered name or IPv4 address
     * ({@code reg-name} characters and {@code %XX} escapes; no {@code :}).
     */
    static boolean hostIsWellFormed(String host) {
        if (host.isEmpty()) {
            return true;
        }
        if (host.startsWith("[")) {
            int close = host.indexOf(']');
            if (close < 0) {
                return false;
            }
            if (bracketedAddress(host.substring(1, close)) == null) {
                return false;
            }
            String rest = host.substring(close + 1);
            return rest.isEmpty() || (rest.startsWith(":") && isDigits(rest.substring(1)));
        }
        int colon = host.lastIndexOf(':');
        String name = colon < 0 ? host : host.substring(0, colon);
        if (colon >= 0 && !isDigits(host.substring(colon + 1))) {
            return false;
        }
        if (name.isEmpty()) {
            return false;
        }
        return isEscaped(name, "-._~!$&'()*+,;=");
    }

    /**
     * Whether {@code s} is non-empty and made of ASCII letters, digits, the characters of
     * {@code others} and {@code %XX} escapes.
     */
    private static boolean isEscaped(String s, String others) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') {
                if (i + 2 >= s.length() || !isHexDigit(s.charAt(i + 1)) || !isHexDigit(s.charAt(i + 2))) {
                    return false;
                }
                i += 2;
            } else if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || others.indexOf(c) >= 0)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isHexDigit(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    /**
     * The IPv6 address inside the brackets of a {@code Host}, without its zone, or null if
     * {@code inside} is not one. A zone follows the address after a {@code %} (RFC 6874 writes
     * it {@code %25zone}; clients also send a bare {@code %zone}, as Python's
     * {@code websockets} does for {@code ws://[::1%1]:8023/}, and the JDK's client sends
     * {@code [::1%251]} for {@code ws://[::1%251]:8023/}): one or more unreserved characters or
     * {@code %XX} escapes.
     */
    static String bracketedAddress(String inside) {
        int pct = inside.indexOf('%');
        String ip = pct < 0 ? inside : inside.substring(0, pct);
        if (ip.indexOf(':') < 0 || !IpLiteral.isIpAddress(ip)) {
            return null;
        }
        if (pct >= 0 && !isEscaped(inside.substring(pct + 1), "-._~")) {
            return null;
        }
        return ip;
    }

    private static boolean isDigits(String s) {
        return s.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    /**
     * Whether a {@code Host} header names an IP address or {@code localhost}, which DNS rebinding
     * cannot point at the server: a well-formed host ({@link #hostIsWellFormed}) whose host part
     * is one of those. Names under {@code .localhost} do not count: browsers resolve them to the
     * loopback address themselves, but not all of them do, and other resolvers ask DNS.
     */
    static boolean hostIsLiteral(String host) {
        if (!hostIsWellFormed(host)) {
            return false;
        }
        String h;
        if (host.startsWith("[")) {
            // An IPv6 address with a zone is as much an IP address as without it.
            h = bracketedAddress(host.substring(1, host.indexOf(']')));
        } else {
            int colon = host.lastIndexOf(':');
            h = colon < 0 ? host : host.substring(0, colon);
        }
        if (IpLiteral.isIpAddress(h)) {
            return true;
        }
        h = Http.asciiLower(h);
        return h.equals("localhost") || h.equals("localhost.");
    }

    /**
     * The Content-Security-Policy of the built-in page: nothing but its own inline script and
     * style, and connections back to the server it came from.
     */
    static String pageCsp(String host) {
        StringBuilder connect = new StringBuilder("'self'");
        // 'self' covers ws: and wss: in CSP Level 3; older browsers need the URLs. The host goes
        // in only if it is plainly a host[:port], so it cannot inject directives.
        if (!host.isEmpty() && host.chars().allMatch(c -> (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || ".-:[]".indexOf(c) >= 0)) {
            connect.append(" ws://").append(host).append(" wss://").append(host);
        }
        return "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src " + connect
                + "; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";
    }
}
