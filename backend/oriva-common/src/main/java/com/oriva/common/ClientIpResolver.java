package com.oriva.common;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * 可信反代链客户端真实 IP 解析器（严格从右向左跳点解析，直连忽略伪造 X-Forwarded-For）。
 */
@Component
public class ClientIpResolver {

    @Value("${oriva.deployment.trusted-proxies:}")
    private String trustedProxies = "";

    public ClientIpResolver() {
    }

    public ClientIpResolver(String trustedProxies) {
        this.trustedProxies = trustedProxies == null ? "" : trustedProxies;
    }

    public String resolveCurrentIp() {
        var attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servlet) {
            return resolve(servlet.getRequest());
        }
        return null;
    }

    public String resolve(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String remote = request.getRemoteAddr();
        if (remote == null || remote.isBlank()) {
            return null;
        }
        if (trustedProxies == null || trustedProxies.isBlank()) {
            String direct = literalAddress(remote);
            return direct != null ? direct : remote;
        }
        return clientAddress(remote, request.getHeader("X-Forwarded-For"));
    }

    public String clientAddress(String remote, String forwarded) {
        String direct = literalAddress(remote);
        if (direct == null) {
            return remote;
        }
        if (!trusted(direct) || forwarded == null || forwarded.isBlank() || forwarded.length() > 4096) {
            return direct;
        }
        String[] hops = forwarded.split(",", -1);
        if (hops.length > 32) {
            return direct;
        }
        for (int i = 0; i < hops.length; i++) {
            hops[i] = literalAddress(hops[i].strip());
            if (hops[i] == null) {
                return direct;
            }
        }
        String current = direct;
        for (int i = hops.length - 1; i >= 0 && trusted(current); i--) {
            current = hops[i];
        }
        return current;
    }

    private boolean trusted(String address) {
        for (String configured : trustedProxies.split(",")) {
            configured = configured.strip();
            if (configured.isEmpty()) {
                continue;
            }
            String literal = literalAddress(configured);
            if (literal != null) {
                if (literal.equals(address)) {
                    return true;
                }
            } else if (configured.matches("[a-zA-Z0-9][a-zA-Z0-9.-]*")) {
                try {
                    for (InetAddress resolved : InetAddress.getAllByName(configured)) {
                        if (resolved.getHostAddress().equals(address)) {
                            return true;
                        }
                    }
                } catch (UnknownHostException ignored) {
                    // Do not trust an unresolved peer.
                }
            }
        }
        return false;
    }

    public static String literalAddress(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        if (value.contains(":")) {
            if (!value.matches("[0-9a-fA-F:.]+")) {
                return null;
            }
        } else {
            if (!value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) {
                return null;
            }
            for (String part : value.split("\\.")) {
                if (Integer.parseInt(part) > 255) {
                    return null;
                }
            }
        }
        try {
            return InetAddress.getByName(value).getHostAddress();
        } catch (UnknownHostException invalid) {
            return null;
        }
    }
}
