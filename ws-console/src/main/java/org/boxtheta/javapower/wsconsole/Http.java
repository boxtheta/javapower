package org.boxtheta.javapower.wsconsole;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The little HTTP/1.1 the server speaks: reading one request head with size and time limits,
 * writing a response, and the helpers around them (query strings, percent-decoding, JSON
 * strings, constant-time comparison, UTF-8 checks).
 */
final class Http {
    private Http() {}

    /** The largest request head (request line and headers) the server reads. */
    static final int MAX_HEAD = 8 * 1024;

    /** The most header lines a request may have. */
    static final int MAX_HEADERS = 64;

    /** How long a response to a plain HTTP request may make no progress while it is written. */
    static final long RESPONSE_TIMEOUT_NANOS = 5_000_000_000L;

    /** Why a request head could not be read. */
    enum ReadError {
        /** The head is longer than {@link #MAX_HEAD} or has too many headers (431). */
        TOO_LARGE,
        /** Not a well-formed HTTP/1.x request head (400). */
        MALFORMED,
        /** The client did not send the whole head in time (408). */
        TIMEOUT,
        /** The connection closed or failed; nothing can be answered. */
        IO
    }

    /** A request head that could not be read. */
    static final class BadRequest extends Exception {
        final ReadError error;

        BadRequest(ReadError error) {
            super(error.name(), null, false, false);
            this.error = error;
        }
    }

    /**
     * A parsed request head.
     *
     * @param path the path, still percent-encoded
     * @param query the query string without the {@code ?}, still percent-encoded
     * @param http11 whether the request line said {@code HTTP/1.1} (or a later 1.x)
     * @param headers header names in lower case and values trimmed, as pairs, in order
     */
    record Request(String method, String path, String query, boolean http11, List<String[]> headers) {
        /**
         * The value of header {@code name} (lower case), or null; repeated headers are joined with
         * {@code ", "} as RFC 9110 section 5.3 allows for list-valued fields.
         */
        String header(String name) {
            StringBuilder all = null;
            for (String[] h : headers) {
                if (h[0].equals(name)) {
                    if (all == null) {
                        all = new StringBuilder(h[1]);
                    } else {
                        all.append(", ").append(h[1]);
                    }
                }
            }
            return all == null ? null : all.toString();
        }

        /** The number of {@code name} header lines. */
        int headerCount(String name) {
            int n = 0;
            for (String[] h : headers) {
                if (h[0].equals(name)) {
                    n++;
                }
            }
            return n;
        }

        /** Whether the comma-separated header {@code name} contains {@code token} (case-insensitive). */
        boolean headerHasToken(String name, String token) {
            String v = header(name);
            if (v == null) {
                return false;
            }
            for (String t : v.split(",", -1)) {
                if (eqIgnoreAsciiCase(trim(t), token)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Whether the comma-separated header {@code name} lists {@code protocol} (case-insensitive),
         * with or without a {@code /version} (RFC 9110 section 7.8, {@code Upgrade}).
         */
        boolean headerHasProtocol(String name, String protocol) {
            String v = header(name);
            if (v == null) {
                return false;
            }
            for (String t : v.split(",", -1)) {
                t = trim(t);
                int slash = t.indexOf('/');
                if (eqIgnoreAsciiCase(slash < 0 ? t : t.substring(0, slash), protocol)) {
                    return true;
                }
            }
            return false;
        }

        /** The percent-decoded value of query parameter {@code name}, the first if repeated; or null. */
        byte[] queryParam(String name) {
            byte[] want = name.getBytes(StandardCharsets.UTF_8);
            for (String kv : query.split("&", -1)) {
                int eq = kv.indexOf('=');
                String k = eq < 0 ? kv : kv.substring(0, eq);
                String v = eq < 0 ? "" : kv.substring(eq + 1);
                byte[] dk = percentDecode(k);
                if (dk != null && Arrays.equals(dk, want)) {
                    byte[] dv = percentDecode(v);
                    if (dv != null) {
                        return dv;
                    }
                }
            }
            return null;
        }
    }

    /** A request head and the bytes that followed it (a client may send frames right behind it). */
    record Head(Request request, byte[] rest) {}

    /** Where a request head is read from: {@link Wire#read} or, in tests, anything with its contract. */
    @FunctionalInterface
    interface Source {
        /**
         * Read into {@code dst} (which has room) before {@code deadline}: the number of bytes
         * read, {@link Wire#TIMEOUT}, or another negative number at the end of the stream.
         */
        int read(ByteBuffer dst, long deadline);
    }

    /** Read a request head from {@code w} before {@code deadline} (a {@link System#nanoTime} value). */
    static Head readRequest(Source w, long deadline) throws BadRequest {
        byte[] buf = new byte[MAX_HEAD + 4];
        int len = 0;
        int end;
        // Where the search for the blank line resumes: each byte is looked at a bounded number
        // of times however the head is split into reads.
        int from = 0;
        while (true) {
            end = findHeadEnd(buf, from, len);
            if (end >= 0) {
                break;
            }
            from = Math.max(0, len - 3);
            if (len >= MAX_HEAD) {
                throw new BadRequest(ReadError.TOO_LARGE);
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new BadRequest(ReadError.TIMEOUT);
            }
            int want = Math.min(1024, MAX_HEAD + 4 - len);
            int n = w.read(ByteBuffer.wrap(buf, len, want), deadline);
            if (n == Wire.TIMEOUT) {
                throw new BadRequest(ReadError.TIMEOUT);
            }
            if (n < 0) {
                throw new BadRequest(ReadError.IO);
            }
            len += n;
        }
        if (end > MAX_HEAD) {
            throw new BadRequest(ReadError.TOO_LARGE);
        }
        return new Head(parseHead(Arrays.copyOf(buf, end)), Arrays.copyOfRange(buf, end, len));
    }

    /**
     * The index just past the blank line ending the head, if {@code buf[0..len)} holds it and it
     * starts at {@code from} or later; else -1.
     */
    private static int findHeadEnd(byte[] buf, int from, int len) {
        for (int i = from; i + 4 <= len; i++) {
            if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n') {
                return i + 4;
            }
        }
        return -1;
    }

    /** Parse a complete head (ending in a blank line). */
    static Request parseHead(byte[] head) throws BadRequest {
        String text = utf8(head);
        if (text == null) {
            throw new BadRequest(ReadError.MALFORMED);
        }
        String[] lines = text.split("\r\n", -1);
        String[] parts = lines[0].split(" ", -1);
        if (parts.length != 3) {
            throw new BadRequest(ReadError.MALFORMED);
        }
        String method = parts[0];
        String target = parts[1];
        String version = parts[2];
        if (method.isEmpty() || !method.chars().allMatch(c -> c >= 'A' && c <= 'Z')) {
            throw new BadRequest(ReadError.MALFORMED);
        }
        boolean http11;
        if (!version.startsWith("HTTP/1.")) {
            throw new BadRequest(ReadError.MALFORMED);
        }
        String minor = version.substring(7);
        if (minor.equals("0")) {
            http11 = false;
        } else if (!minor.isEmpty() && minor.chars().allMatch(c -> c >= '0' && c <= '9')) {
            http11 = true;
        } else {
            throw new BadRequest(ReadError.MALFORMED);
        }
        if (!target.startsWith("/") || target.chars().anyMatch(c -> c <= ' ' || c == 0x7f)) {
            throw new BadRequest(ReadError.MALFORMED);
        }
        int hash = target.indexOf('#');
        if (hash >= 0) {
            target = target.substring(0, hash);
        }
        int q = target.indexOf('?');
        String path = q < 0 ? target : target.substring(0, q);
        String query = q < 0 ? "" : target.substring(q + 1);

        List<String[]> headers = new ArrayList<>();
        for (int k = 1; k < lines.length; k++) {
            String line = lines[k];
            if (line.isEmpty()) {
                continue; // the final blank line
            }
            if (headers.size() == MAX_HEADERS) {
                throw new BadRequest(ReadError.TOO_LARGE);
            }
            // Obsolete line folding is rejected, as RFC 9112 section 5.2 allows.
            if (line.charAt(0) == ' ' || line.charAt(0) == '\t') {
                throw new BadRequest(ReadError.MALFORMED);
            }
            // A field value is visible characters, spaces and tabs (RFC 9110 section 5.5): a
            // bare CR or LF, a NUL or another control character makes the request malformed.
            if (line.chars().anyMatch(c -> (c < 0x20 && c != '\t') || c == 0x7f)) {
                throw new BadRequest(ReadError.MALFORMED);
            }
            int colon = line.indexOf(':');
            if (colon < 0) {
                throw new BadRequest(ReadError.MALFORMED);
            }
            String name = line.substring(0, colon);
            if (name.isEmpty() || !name.chars().allMatch(Http::isTokenChar)) {
                throw new BadRequest(ReadError.MALFORMED);
            }
            headers.add(new String[] {asciiLower(name), trim(line.substring(colon + 1))});
        }
        return new Request(method, path, query, http11, List.copyOf(headers));
    }

    /** RFC 9110 {@code tchar}. */
    private static boolean isTokenChar(int c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
    }

    /**
     * Decode {@code %XX} escapes in the UTF-8 bytes of {@code s}. {@code +} is left as it is (this
     * is a path or a query value, not a form). Null for a malformed escape.
     */
    static byte[] percentDecode(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[b.length];
        int n = 0;
        for (int i = 0; i < b.length; ) {
            if (b[i] == '%') {
                if (i + 3 > b.length) {
                    return null;
                }
                // A byte of 0x80 and above is negative here, which is no digit.
                int hi = Character.digit(b[i + 1], 16);
                int lo = Character.digit(b[i + 2], 16);
                if (hi < 0 || lo < 0) {
                    return null;
                }
                out[n++] = (byte) (hi << 4 | lo);
                i += 3;
            } else {
                out[n++] = b[i++];
            }
        }
        return Arrays.copyOf(out, n);
    }

    /** {@code s} as a JSON string literal, quotes included. */
    static String jsonString(String s) {
        StringBuilder out = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    // Escaping <, > and & keeps the JSON inert if a browser ever sniffs it as HTML.
                    if (c < 0x20 || c == '<' || c == '>' || c == '&' || c == ' ' || c == ' ') {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    /** Compare two secrets in time that depends only on their lengths, not on where they differ. */
    static boolean constantTimeEq(byte[] a, byte[] b) {
        int diff = a.length ^ b.length;
        int n = Math.max(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            diff |= x ^ y;
        }
        return diff == 0;
    }

    /** {@code b} decoded as strict UTF-8, or null if it is not UTF-8. */
    static String utf8(byte[] b) {
        try {
            CharBuffer c = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b));
            return c.toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /**
     * Whether {@code b[off..off+len)} is UTF-8 (RFC 3629: shortest forms only, no surrogates,
     * nothing above U+10FFFF), checked in place without decoding, so that a large message costs
     * no memory to check.
     */
    static boolean isUtf8(byte[] b, int off, int len) {
        int i = off;
        int end = off + len;
        while (i < end) {
            int c = b[i] & 0xff;
            if (c < 0x80) {
                i++;
                continue;
            }
            int n;
            int lo = 0x80;
            int hi = 0xbf;
            if (c >= 0xc2 && c <= 0xdf) {
                n = 1;
            } else if (c >= 0xe0 && c <= 0xef) {
                n = 2;
                if (c == 0xe0) {
                    lo = 0xa0; // shorter forms
                } else if (c == 0xed) {
                    hi = 0x9f; // surrogates
                }
            } else if (c >= 0xf0 && c <= 0xf4) {
                n = 3;
                if (c == 0xf0) {
                    lo = 0x90; // shorter forms
                } else if (c == 0xf4) {
                    hi = 0x8f; // above U+10FFFF
                }
            } else {
                return false;
            }
            if (end - i <= n) {
                return false;
            }
            int c1 = b[i + 1] & 0xff;
            if (c1 < lo || c1 > hi) {
                return false;
            }
            for (int k = 2; k <= n; k++) {
                int ck = b[i + k] & 0xff;
                if (ck < 0x80 || ck > 0xbf) {
                    return false;
                }
            }
            i += n + 1;
        }
        return true;
    }

    /** {@code s} with ASCII letters in lower case and everything else unchanged. */
    static String asciiLower(String s) {
        char[] c = s.toCharArray();
        for (int i = 0; i < c.length; i++) {
            if (c[i] >= 'A' && c[i] <= 'Z') {
                c[i] += 'a' - 'A';
            }
        }
        return new String(c);
    }

    /** Whether {@code a} and {@code b} are equal when ASCII letters are compared without case. */
    static boolean eqIgnoreAsciiCase(String a, String b) {
        return a.length() == b.length() && asciiLower(a).equals(asciiLower(b));
    }

    /**
     * {@code s} without the optional white space HTTP allows around a field value and around the
     * items of a list ({@code OWS}, RFC 9110 section 5.6.3: spaces and tabs). Other white space,
     * such as a no-break space, is part of the value (rhyp's {@code str::trim} removes every
     * Unicode white space character).
     */
    static String trim(String s) {
        int a = 0;
        int b = s.length();
        while (a < b && isOws(s.charAt(a))) {
            a++;
        }
        while (b > a && isOws(s.charAt(b - 1))) {
            b--;
        }
        return s.substring(a, b);
    }

    private static boolean isOws(char c) {
        return c == ' ' || c == '\t';
    }

    /** A response: status, extra headers and a body; always {@code Connection: close}. */
    static final class Response {
        final int status;
        final List<String[]> headers = new ArrayList<>();
        final String contentType;
        final byte[] body;

        Response(int status, String contentType, byte[] body) {
            this.status = status;
            this.contentType = contentType;
            this.body = body;
        }

        /** A plain-text response whose body is {@code text} and a newline. */
        static Response text(int status, String text) {
            return new Response(status, "text/plain; charset=utf-8", (text + "\n").getBytes(StandardCharsets.UTF_8));
        }

        /** Add a header. */
        Response header(String name, String value) {
            headers.add(new String[] {name, value});
            return this;
        }

        /** The response as written, without the body for {@code headOnly} (HEAD). */
        byte[] bytes(boolean headOnly) {
            StringBuilder out = new StringBuilder();
            out.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
                    .append("Content-Type: ").append(contentType).append("\r\n")
                    .append("Content-Length: ").append(body.length).append("\r\n")
                    .append("Connection: close\r\n")
                    .append("Cache-Control: no-store\r\n")
                    .append("X-Content-Type-Options: nosniff\r\n");
            for (String[] h : headers) {
                out.append(h[0]).append(": ").append(h[1]).append("\r\n");
            }
            out.append("\r\n");
            byte[] head = out.toString().getBytes(StandardCharsets.UTF_8);
            if (headOnly) {
                return head;
            }
            byte[] all = Arrays.copyOf(head, head.length + body.length);
            System.arraycopy(body, 0, all, head.length, body.length);
            return all;
        }

        /** Write the response; the caller closes the connection afterwards. */
        boolean writeTo(Wire w, boolean headOnly) {
            return w.write(bytes(headOnly), RESPONSE_TIMEOUT_NANOS);
        }
    }

    /** The reason phrase of the status codes the server uses. */
    static String reason(int status) {
        return switch (status) {
            case 101 -> "Switching Protocols";
            case 200 -> "OK";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 408 -> "Request Timeout";
            case 410 -> "Gone";
            case 426 -> "Upgrade Required";
            case 431 -> "Request Header Fields Too Large";
            case 503 -> "Service Unavailable";
            case 505 -> "HTTP Version Not Supported";
            default -> "Error";
        };
    }
}
