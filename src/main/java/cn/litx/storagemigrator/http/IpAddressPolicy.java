package cn.litx.storagemigrator.http;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;

/**
 * Outbound address policy: rejects loopback, private, link-local (including
 * cloud metadata), unspecified, multicast, broadcast and IPv4-mapped IPv6
 * addresses. The site's own origin may opt in to loopback/private addresses.
 */
public final class IpAddressPolicy {

    private IpAddressPolicy() {
    }

    /**
     * Returns true when the address must be rejected.
     *
     * @param address               resolved address
     * @param allowPrivateOrLoopback whether loopback/private addresses are
     *                              permitted (site's own origin exception)
     */
    public static boolean isForbidden(InetAddress address, boolean allowPrivateOrLoopback) {
        if (address == null) {
            return true;
        }
        var bytes = address.getAddress();
        if (address.isAnyLocalAddress() || address.isMulticastAddress()
            || address.isLinkLocalAddress()) {
            return true;
        }
        if (address instanceof Inet4Address
            && (isIpv4LinkLocal(bytes) || isBroadcast(bytes))) {
            return true;
        }
        var loopback = address.isLoopbackAddress();
        if (address instanceof Inet6Address && !loopback
            && (isIpv4Mapped(bytes) || isIpv4Compatible(bytes))) {
            return true;
        }
        if (allowPrivateOrLoopback) {
            return false;
        }
        return loopback
            || address.isSiteLocalAddress()
            || (address instanceof Inet6Address && isUniqueLocal(bytes))
            || (address instanceof Inet4Address && (isCarrierGradeNat(bytes) || isThisNetwork(bytes)));
    }

    private static boolean isIpv4LinkLocal(byte[] bytes) {
        return bytes.length == 4 && (bytes[0] & 0xff) == 169 && (bytes[1] & 0xff) == 254;
    }

    private static boolean isBroadcast(byte[] bytes) {
        if (bytes.length != 4) {
            return false;
        }
        for (byte value : bytes) {
            if ((value & 0xff) != 0xff) {
                return false;
            }
        }
        return true;
    }

    private static boolean isIpv4Mapped(byte[] bytes) {
        if (bytes.length != 16) {
            return false;
        }
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return (bytes[10] & 0xff) == 0xff && (bytes[11] & 0xff) == 0xff;
    }

    private static boolean isIpv4Compatible(byte[] bytes) {
        if (bytes.length != 16) {
            return false;
        }
        for (int i = 0; i < 12; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean isUniqueLocal(byte[] bytes) {
        if (bytes.length != 16) {
            return false;
        }
        return (bytes[0] & 0xfe) == 0xfc;
    }

    private static boolean isCarrierGradeNat(byte[] bytes) {
        if (bytes.length != 4) {
            return false;
        }
        int first = bytes[0] & 0xff;
        int second = bytes[1] & 0xff;
        return first == 100 && (second & 0xc0) == 64;
    }

    private static boolean isThisNetwork(byte[] bytes) {
        return bytes.length == 4 && bytes[0] == 0;
    }
}
