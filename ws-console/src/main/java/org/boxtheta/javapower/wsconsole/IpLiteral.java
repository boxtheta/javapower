package org.boxtheta.javapower.wsconsole;

/**
 * Whether a string is an IPv4 or IPv6 address literal, without any name lookup
 * ({@link java.net.InetAddress#getByName} would ask DNS for anything else). It takes the forms
 * Rust's {@code IpAddr::from_str} takes, so that javapower and rhyp trust the same {@code Host}
 * headers: IPv4 as four decimal numbers from 0 to 255 without leading zeros; IPv6 as up to eight
 * groups of one to four hexadecimal digits with at most one {@code ::}, the last two groups
 * optionally written as an IPv4 address; no zone index and no brackets.
 */
final class IpLiteral {
    private final String s;
    private int pos;

    private IpLiteral(String s) {
        this.s = s;
    }

    static boolean isIpAddress(String s) {
        IpLiteral p = new IpLiteral(s);
        if (p.ipv4() && p.pos == s.length()) {
            return true;
        }
        p.pos = 0;
        return p.ipv6() && p.pos == s.length();
    }

    /** Read an IPv4 address at {@link #pos}; on failure {@link #pos} is unchanged. */
    private boolean ipv4() {
        int start = pos;
        for (int i = 0; i < 4; i++) {
            if (i > 0 && !given('.')) {
                pos = start;
                return false;
            }
            int v = number(10, 3, false);
            if (v < 0 || v > 255) {
                pos = start;
                return false;
            }
        }
        return true;
    }

    /** Read an IPv6 address at {@link #pos}. */
    private boolean ipv6() {
        int[] head = groups(8);
        if (head[0] == 8) {
            return true;
        }
        if (head[1] != 0) {
            return false; // an embedded IPv4 address ends the address
        }
        if (!given(':') || !given(':')) {
            return false;
        }
        groups(8 - (head[0] + 1));
        return true;
    }

    /**
     * Read up to {@code limit} groups separated by {@code :}; the number of groups read (an
     * embedded IPv4 address counts as two) and 1 if they ended with an embedded IPv4 address.
     */
    private int[] groups(int limit) {
        for (int i = 0; i < limit; i++) {
            // A trailing embedded IPv4 address needs at least two groups left.
            if (i < limit - 1) {
                int start = pos;
                if ((i == 0 || given(':')) && ipv4()) {
                    return new int[] {i + 2, 1};
                }
                pos = start;
            }
            int start = pos;
            if (!((i == 0 || given(':')) && number(16, 4, true) >= 0)) {
                pos = start;
                return new int[] {i, 0};
            }
        }
        return new int[] {limit, 0};
    }

    private boolean given(char c) {
        if (pos < s.length() && s.charAt(pos) == c) {
            pos++;
            return true;
        }
        return false;
    }

    /**
     * Read a number of at most {@code maxDigits} digits; -1 (with {@link #pos} unchanged) if there
     * is none, it has more digits, or it has a leading zero where {@code zeroPrefix} forbids one.
     */
    private int number(int radix, int maxDigits, boolean zeroPrefix) {
        int start = pos;
        int v = 0;
        int digits = 0;
        boolean leadingZero = pos < s.length() && s.charAt(pos) == '0';
        while (pos < s.length()) {
            char c = s.charAt(pos);
            int d = c < 0x80 ? Character.digit(c, radix) : -1;
            if (d < 0) {
                break;
            }
            if (digits == maxDigits) {
                pos = start;
                return -1;
            }
            v = v * radix + d;
            digits++;
            pos++;
        }
        if (digits == 0 || (!zeroPrefix && leadingZero && digits > 1)) {
            pos = start;
            return -1;
        }
        return v;
    }
}
