package com.planlock.app.plugin;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.protocol.BasicHttpContext;
import org.apache.hc.core5.util.Timeout;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

final class PublicPluginDownloads {
    private PublicPluginDownloads() {}

    static URI publicHttpsUrl(String value) {
        URI uri = URI.create(value);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getHost().indexOf('.') < 0
                || uri.getHost().endsWith(".") || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || uri.getRawQuery() != null || (uri.getPort() != -1 && uri.getPort() != 443)
                || !uri.equals(uri.normalize()) || uri.getRawPath().indexOf('%') >= 0
                || uri.getRawPath().contains("//")) {
            throw new IllegalArgumentException("Expected a canonical public HTTPS URL");
        }
        return uri;
    }

    static void fetch(URI uri, OutputStream output, long maxBytes) throws IOException {
        String host = uri.getHost();
        InetAddress[] addresses = InetAddress.getAllByName(host);
        if (addresses.length == 0 || !Arrays.stream(addresses).allMatch(PublicPluginDownloads::isPublicAddress)) {
            throw new SecurityException("Plugin source does not resolve exclusively to public addresses");
        }
        // The connection uses exactly the addresses we checked while TLS still verifies the original host.
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofSeconds(5)).setSocketTimeout(Timeout.ofSeconds(5)).build())
                .setDnsResolver(new DnsResolver() {
                    @Override
                    public InetAddress[] resolve(String requestedHost) throws UnknownHostException {
                        if (!host.equalsIgnoreCase(requestedHost)) {
                            throw new UnknownHostException(requestedHost);
                        }
                        return addresses.clone();
                    }

                    @Override
                    public String resolveCanonicalHostname(String requestedHost) {
                        return requestedHost;
                    }
                }).build();
        try (var client = HttpClients.custom().setConnectionManager(connections)
                .disableRedirectHandling().disableAutomaticRetries().disableContentCompression()
                .disableCookieManagement().build()) {
            var request = new HttpGet(uri);
            try (var response = client.executeOpen(null, request, new BasicHttpContext())) {
                try {
                    var entity = response.getEntity();
                    if (response.getCode() != 200 || entity == null || entity.getContentLength() > maxBytes) {
                        throw new IOException("Plugin download refused");
                    }
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    var input = entity.getContent();
                    byte[] buffer = new byte[8192];
                    long size = 0;
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        size += read;
                        if (size > maxBytes || System.nanoTime() - deadline >= 0) {
                            throw new IOException("Plugin download budget exceeded");
                        }
                        output.write(buffer, 0, read);
                    }
                    if (size == 0 || (entity.getContentLength() >= 0 && size != entity.getContentLength())) {
                        throw new IOException("Plugin download incomplete");
                    }
                    input.close();
                } catch (IOException | RuntimeException error) {
                    // Closing an unconsumed HTTP entity may drain it. Abort the connection first.
                    request.cancel();
                    throw error;
                }
            }
        }
    }

    static boolean isPublicAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] bytes = address.getAddress();
        int a = bytes[0] & 0xff;
        int b = bytes[1] & 0xff;
        int c = bytes[2] & 0xff;
        if (bytes.length == 4) {
            return a > 0 && a < 224
                    && !(a == 100 && b >= 64 && b <= 127)
                    && !(a == 192 && b == 0 && (c == 0 || c == 2))
                    && !(a == 192 && b == 88 && c == 99)
                    && !(a == 198 && (b == 18 || b == 19 || (b == 51 && c == 100)))
                    && !(a == 203 && b == 0 && c == 113);
        }
        return (a & 0xe0) == 0x20 && !(a == 0x20 && b == 2)
                && !(a == 0x20 && b == 1 && (c < 2 || (c == 0x0d && (bytes[3] & 0xff) == 0xb8)))
                && !(a == 0x3f && b == 0xff && (c & 0xf0) == 0);
    }
}
