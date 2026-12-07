package com.oriva.common;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;

/**
 * 零外部网络调用的粗略位置分类与 IP 掩码器（§2.5 设备审计）。
 */
public final class CoarseLocationResolver {

    private CoarseLocationResolver() {
    }

    public static String resolveLocation(String ip) {
        if (ip == null || ip.isBlank()) {
            return null;
        }
        try {
            InetAddress addr = InetAddress.getByName(ip.strip());
            if (addr.isLoopbackAddress()) {
                return "本机回环";
            }
            if (addr.isSiteLocalAddress() || addr.isLinkLocalAddress() || isRfc4193Ula(addr) || isCgnat(addr)) {
                return "局域网";
            }
            return "公网连接";
        } catch (Exception ignored) {
            return null;
        }
    }

    public static String maskIpForDisplay(String ip) {
        if (ip == null || ip.isBlank()) {
            return null;
        }
        try {
            InetAddress addr = InetAddress.getByName(ip.strip());
            if (addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress()
                    || isRfc4193Ula(addr) || isCgnat(addr)) {
                return addr.getHostAddress();
            }
            if (addr instanceof Inet4Address ipv4) {
                byte[] b = ipv4.getAddress();
                return (b[0] & 0xFF) + "." + (b[1] & 0xFF) + "." + (b[2] & 0xFF) + ".*";
            }
            if (addr instanceof Inet6Address ipv6) {
                byte[] b = ipv6.getAddress();
                return String.format("%02x%02x:%02x%02x:%02x%02x:*",
                        b[0] & 0xFF, b[1] & 0xFF, b[2] & 0xFF, b[3] & 0xFF, b[4] & 0xFF, b[5] & 0xFF);
            }
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static String formatApprovalLocation(String ip) {
        String loc = resolveLocation(ip);
        String masked = maskIpForDisplay(ip);
        if (loc == null) {
            return masked;
        }
        if (masked == null) {
            return loc;
        }
        if ("公网连接".equals(loc)) {
            return ip != null && ip.contains(":") ? "公网 IPv6 (" + masked + ")" : "公网 IPv4 (" + masked + ")";
        }
        return loc + " (" + masked + ")";
    }

    private static boolean isRfc4193Ula(InetAddress addr) {
        if (addr instanceof Inet6Address ipv6) {
            byte[] b = ipv6.getAddress();
            return (b[0] & 0xFE) == 0xFC;
        }
        return false;
    }

    private static boolean isCgnat(InetAddress addr) {
        if (addr instanceof Inet4Address ipv4) {
            byte[] b = ipv4.getAddress();
            return (b[0] & 0xFF) == 100 && (b[1] & 0xC0) == 64;
        }
        return false;
    }
}
