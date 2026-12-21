package dev.miuin.app;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;

/**
 * Classifies resolved addresses. Only globally routable unicast addresses are public; loopback,
 * private, link-local, CGNAT, documentation, benchmark, multicast, reserved, unique-local,
 * site-local, and IPv4-embedding IPv6 forms (mapped, NAT64, 6to4, Teredo) that point at such
 * ranges are all rejected.
 */
final class WebAddress {

    private WebAddress() {
    }

    static boolean isPublic(InetAddress address) {
        if (address == null) {
            return false;
        }
        byte[] b = address.getAddress();
        if (address instanceof Inet4Address || b.length == 4) {
            return isPublicV4(b);
        }
        if (address instanceof Inet6Address || b.length == 16) {
            return isPublicV6(b);
        }
        return false;
    }

    static boolean isPublicV4(byte[] b) {
        if (b == null || b.length != 4) {
            return false;
        }
        int a0 = b[0] & 0xFF;
        int a1 = b[1] & 0xFF;
        int a2 = b[2] & 0xFF;
        if (a0 == 0 || a0 == 10 || a0 == 127) {
            return false;
        }
        if (a0 == 100 && a1 >= 64 && a1 <= 127) {
            return false;
        }
        if (a0 == 169 && a1 == 254) {
            return false;
        }
        if (a0 == 172 && a1 >= 16 && a1 <= 31) {
            return false;
        }
        if (a0 == 192 && a1 == 168) {
            return false;
        }
        if (a0 == 192 && a1 == 0 && (a2 == 0 || a2 == 2)) {
            return false;
        }
        if (a0 == 192 && a1 == 88 && a2 == 99) {
            return false;
        }
        if (a0 == 198 && (a1 == 18 || a1 == 19)) {
            return false;
        }
        if (a0 == 198 && a1 == 51 && a2 == 100) {
            return false;
        }
        if (a0 == 203 && a1 == 0 && a2 == 113) {
            return false;
        }
        return a0 < 224;
    }

    static boolean isPublicV6(byte[] b) {
        if (b == null || b.length != 16) {
            return false;
        }
        boolean zeroPrefix80 = true;
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                zeroPrefix80 = false;
                break;
            }
        }
        if (zeroPrefix80) {
            int b10 = b[10] & 0xFF;
            int b11 = b[11] & 0xFF;
            if (b10 == 0xFF && b11 == 0xFF) {
                return isPublicV4(new byte[]{b[12], b[13], b[14], b[15]});
            }
            // ::, ::1, IPv4-compatible and everything else in ::/96 and ::/80.
            return false;
        }
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        if ((b0 & 0xFE) == 0xFC) {
            return false; // fc00::/7 unique local
        }
        if (b0 == 0xFE && (b1 & 0xC0) == 0x80) {
            return false; // fe80::/10 link local
        }
        if (b0 == 0xFE && (b1 & 0xC0) == 0xC0) {
            return false; // fec0::/10 site local (deprecated)
        }
        if (b0 == 0xFF) {
            return false; // multicast
        }
        if (b0 == 0x20 && b1 == 0x01) {
            int b2 = b[2] & 0xFF;
            int b3 = b[3] & 0xFF;
            if (b2 == 0x0D && b3 == 0xB8) {
                return false; // documentation 2001:db8::/32
            }
            if (b2 == 0x00 && b3 == 0x00) {
                return false; // Teredo 2001::/32
            }
            if (b2 == 0x00 && b3 <= 0x1F) {
                return false; // 2001::/23 IETF protocol assignments
            }
        }
        if (b0 == 0x20 && b1 == 0x02) {
            return isPublicV4(new byte[]{b[2], b[3], b[4], b[5]}); // 6to4
        }
        if (b0 == 0x00 && b1 == 0x64 && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B) {
            boolean zero = true;
            for (int i = 4; i < 12; i++) {
                if (b[i] != 0) {
                    zero = false;
                    break;
                }
            }
            if (zero) {
                return isPublicV4(new byte[]{b[12], b[13], b[14], b[15]}); // NAT64
            }
        }
        if (b0 == 0x01 && b1 == 0x00) {
            return false; // discard-only 100::/64
        }
        // Global unicast is 2000::/3 only.
        return (b0 & 0xE0) == 0x20;
    }
}
