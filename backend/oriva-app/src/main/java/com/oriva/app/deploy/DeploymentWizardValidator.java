package com.oriva.app.deploy;

import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;

import java.net.IDN;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 部署与域名迁移向导严苛正向白名单校验器（与 Android / Web 三端同构，零 DNS / 网络 / 文件 I/O）。
 */
public final class DeploymentWizardValidator {

    public static final Set<String> TOPOLOGIES = Set.of("LAN_HTTP", "PUBLIC_CADDY_HTTPS", "EXTERNAL_REVERSE_PROXY");
    private static final Set<String> RESERVED_TLDS = Set.of("local", "lan", "localhost", "internal", "invalid", "test");
    private static final Set<String> BANNED_LAN_HOSTNAMES = Set.of(
            "localhost", "ip6-localhost", "broadcasthost", "backend", "mysql", "redis", "caddy"
    );
    private static final Pattern DOMAIN_LABEL_PATTERN = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$");
    private static final Pattern DOMAIN_TLD_PATTERN = Pattern.compile("^[a-z]{2,63}$");
    private static final Pattern LAN_HOSTNAME_PATTERN = Pattern.compile(
            "^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.(?:local|lan))?$"
    );
    private static final Pattern PROJECT_NAME_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,39}$");
    private static final Pattern TIMEZONE_PATTERN = Pattern.compile(
            "^(?:UTC|GMT|Etc/UTC|[A-Z][A-Za-z0-9_+-]{1,31}/[A-Z][A-Za-z0-9_+-]{1,31}(?:/[A-Z][A-Za-z0-9_+-]{1,31})?)$"
    );
    private static final Pattern MIRROR_HOST_PATTERN = Pattern.compile(
            "^(?=.{4,120}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$"
    );
    private static final Pattern MIRROR_PATH_PATTERN = Pattern.compile("^/[A-Za-z0-9._/-]{1,140}$");

    private DeploymentWizardValidator() {
    }

    public record ValidatedWizardInput(
            String topology,
            String domain,
            String lanHost,
            String lanUrlHost,
            int port,
            int externalHttpsPort,
            String projectName,
            String timezone,
            String mavenMirrorUrl
    ) {
    }

    public static ValidatedWizardInput validate(
            String topology,
            String domain,
            String lanHost,
            Integer port,
            Integer externalHttpsPort,
            String projectName,
            String timezone,
            String mavenMirrorUrl) {

        requireNoControlOrBidiChars(topology);
        requireNoControlOrBidiChars(domain);
        requireNoControlOrBidiChars(lanHost);
        requireNoControlOrBidiChars(projectName);
        requireNoControlOrBidiChars(timezone);
        requireNoControlOrBidiChars(mavenMirrorUrl);

        if (topology == null || !TOPOLOGIES.contains(topology)) {
            throw invalid("不支持的部署拓扑");
        }

        String normalizedDomain = null;
        String normalizedLanHost = null;
        String lanUrlHost = null;

        if ("LAN_HTTP".equals(topology)) {
            if (domain != null && !domain.trim().isEmpty()) {
                throw invalid("局域网模式不允许填写公网域名");
            }
            LanHostResult parsedLan = parseLanHost(lanHost);
            normalizedLanHost = parsedLan.rawHost();
            lanUrlHost = parsedLan.urlHost();
        } else {
            if (lanHost != null && !lanHost.trim().isEmpty()) {
                throw invalid("公网/反代模式不允许填写局域网主机");
            }
            normalizedDomain = parsePublicDomain(domain);
        }

        int resolvedPort = port == null ? 8080 : port;
        if (!isSafeNonPrivilegedPort(resolvedPort)) {
            throw invalid("监听端口不在安全非特权端口范围内");
        }

        int resolvedExternalPort = externalHttpsPort == null ? 443 : externalHttpsPort;
        if ("EXTERNAL_REVERSE_PROXY".equals(topology)) {
            if (resolvedExternalPort != 443 && !isSafeNonPrivilegedPort(resolvedExternalPort)) {
                throw invalid("外部 HTTPS 端口不合法");
            }
        } else {
            resolvedExternalPort = 443;
        }

        String resolvedProject = (projectName == null || projectName.trim().isEmpty())
                ? "oriva"
                : projectName.trim();
        if (!PROJECT_NAME_PATTERN.matcher(resolvedProject).matches()) {
            throw invalid("项目名称格式不合法");
        }

        String resolvedTz = (timezone == null || timezone.trim().isEmpty())
                ? "Asia/Shanghai"
                : timezone.trim();
        if (!TIMEZONE_PATTERN.matcher(resolvedTz).matches() || !ZoneId.getAvailableZoneIds().contains(resolvedTz)) {
            throw invalid("时区标识无效");
        }

        String resolvedMirror = parseMavenMirrorUrl(mavenMirrorUrl);

        return new ValidatedWizardInput(
                topology,
                normalizedDomain,
                normalizedLanHost,
                lanUrlHost,
                resolvedPort,
                resolvedExternalPort,
                resolvedProject,
                resolvedTz,
                resolvedMirror
        );
    }

    public static void requireNoControlOrBidiChars(String raw) {
        if (raw == null) {
            return;
        }
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            int type = Character.getType(cp);
            if (cp <= 0x1F || cp == 0x7F
                    || type == Character.CONTROL
                    || type == Character.FORMAT
                    || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR
                    || (cp >= 0x202A && cp <= 0x202E)
                    || (cp >= 0x2066 && cp <= 0x2069)) {
                throw invalid("输入包含非法控制字符");
            }
            i += Character.charCount(cp);
        }
    }

    public static String parsePublicDomain(String raw) {
        if (raw == null) {
            throw invalid("公网域名不能为空");
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.endsWith(".") || trimmed.startsWith(".") || trimmed.contains("..")) {
            throw invalid("公网域名格式无效");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isWhitespace(c) || c == '/' || c == ':' || c == '?' || c == '#' || c == '@' || c == '*') {
                throw invalid("公网域名格式无效");
            }
        }
        String ascii;
        try {
            ascii = IDN.toASCII(trimmed, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            throw invalid("公网域名包含非法字符");
        }
        if (ascii.length() < 4 || ascii.length() > 253 || ascii.endsWith(".")) {
            throw invalid("公网域名长度或结构无效");
        }
        String[] labels = ascii.split("\\.", -1);
        if (labels.length < 2) {
            throw invalid("公网域名至少包含两级标签");
        }
        for (String label : labels) {
            if (!DOMAIN_LABEL_PATTERN.matcher(label).matches()) {
                throw invalid("域名标签格式无效");
            }
            if (label.length() >= 4 && label.charAt(2) == '-' && label.charAt(3) == '-' && !label.startsWith("xn--")) {
                throw invalid("域名标签含非法连字符");
            }
        }
        String tld = labels[labels.length - 1];
        if (!DOMAIN_TLD_PATTERN.matcher(tld).matches() || RESERVED_TLDS.contains(tld)) {
            throw invalid("不允许使用保留顶级域名");
        }
        return ascii;
    }

    private static LanHostResult parseLanHost(String raw) {
        if (raw == null) {
            throw invalid("局域网主机地址不能为空");
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            throw invalid("局域网主机地址不能为空");
        }
        // Check IPv6 literal (with or without single outer brackets)
        if (trimmed.startsWith("[") || trimmed.contains(":")) {
            String inner = trimmed;
            if (trimmed.startsWith("[")) {
                if (!trimmed.endsWith("]") || trimmed.indexOf('[', 1) >= 0 || trimmed.indexOf(']') != trimmed.length() - 1) {
                    throw invalid("IPv6 地址方括号格式无效");
                }
                inner = trimmed.substring(1, trimmed.length() - 1);
            }
            if (inner.length() < 4 || inner.length() > 39 || !inner.matches("^[0-9a-f:]+$")) {
                throw invalid("IPv6 字面量格式无效");
            }
            byte[] ipv6 = parseIpv6Literal128(inner);
            if (ipv6 == null || (ipv6[0] & 0xFE) != 0xFC) {
                throw invalid("仅允许 RFC4193 私有 ULA IPv6 地址 (fc00::/7)");
            }
            String canonical = formatIpv6Rfc5952(ipv6);
            return new LanHostResult(canonical, "[" + canonical + "]");
        }

        // Check canonical RFC1918 IPv4 without leading zeros
        String[] octets = trimmed.split("\\.", -1);
        if (octets.length == 4 && isAllAsciiDigitsOrDots(octets)) {
            int[] nums = new int[4];
            for (int i = 0; i < 4; i++) {
                String seg = octets[i];
                if (!seg.matches("^(?:0|[1-9][0-9]{0,2})$")) {
                    throw invalid("IPv4 地址不允许前导零");
                }
                int v = Integer.parseInt(seg);
                if (v < 0 || v > 255) {
                    throw invalid("IPv4 地址段越界");
                }
                nums[i] = v;
            }
            boolean isRfc1918 = nums[0] == 10
                    || (nums[0] == 172 && nums[1] >= 16 && nums[1] <= 31)
                    || (nums[0] == 192 && nums[1] == 168);
            if (!isRfc1918 || nums[3] == 0 || nums[3] == 255) {
                throw invalid("仅允许 RFC1918 私网主机 IPv4 地址");
            }
            String canonical = nums[0] + "." + nums[1] + "." + nums[2] + "." + nums[3];
            return new LanHostResult(canonical, canonical);
        }

        // Check local hostname
        if (trimmed.length() < 2 || trimmed.length() > 63
                || !LAN_HOSTNAME_PATTERN.matcher(trimmed).matches()
                || BANNED_LAN_HOSTNAMES.contains(trimmed)) {
            throw invalid("局域网主机名无效");
        }
        return new LanHostResult(trimmed, trimmed);
    }

    private static boolean isAllAsciiDigitsOrDots(String[] parts) {
        for (String p : parts) {
            if (p.isEmpty()) return false;
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (c < '0' || c > '9') return false;
            }
        }
        return true;
    }

    private static byte[] parseIpv6Literal128(String s) {
        if (s.contains(":::")) {
            return null;
        }
        int dbl = s.indexOf("::");
        if (dbl >= 0 && s.indexOf("::", dbl + 2) >= 0) {
            return null;
        }
        int[] hextets = new int[8];
        if (dbl >= 0) {
            String left = s.substring(0, dbl);
            String right = s.substring(dbl + 2);
            String[] leftParts = left.isEmpty() ? new String[0] : left.split(":", -1);
            String[] rightParts = right.isEmpty() ? new String[0] : right.split(":", -1);
            if (leftParts.length + rightParts.length >= 8) {
                return null;
            }
            for (int i = 0; i < leftParts.length; i++) {
                int v = parseHextet(leftParts[i]);
                if (v < 0) return null;
                hextets[i] = v;
            }
            int rightStart = 8 - rightParts.length;
            for (int i = 0; i < rightParts.length; i++) {
                int v = parseHextet(rightParts[i]);
                if (v < 0) return null;
                hextets[rightStart + i] = v;
            }
        } else {
            String[] parts = s.split(":", -1);
            if (parts.length != 8) {
                return null;
            }
            for (int i = 0; i < 8; i++) {
                int v = parseHextet(parts[i]);
                if (v < 0) return null;
                hextets[i] = v;
            }
        }
        byte[] bytes = new byte[16];
        for (int i = 0; i < 8; i++) {
            bytes[2 * i] = (byte) (hextets[i] >>> 8);
            bytes[2 * i + 1] = (byte) (hextets[i] & 0xFF);
        }
        return bytes;
    }

    private static int parseHextet(String part) {
        if (part.isEmpty() || part.length() > 4) {
            return -1;
        }
        try {
            return Integer.parseInt(part, 16);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String formatIpv6Rfc5952(byte[] addr) {
        int[] hextets = new int[8];
        for (int i = 0; i < 8; i++) {
            hextets[i] = ((addr[2 * i] & 0xFF) << 8) | (addr[2 * i + 1] & 0xFF);
        }
        int bestStart = -1, bestLen = 0;
        int curStart = -1, curLen = 0;
        for (int i = 0; i < 8; i++) {
            if (hextets[i] == 0) {
                if (curStart < 0) {
                    curStart = i;
                    curLen = 1;
                } else {
                    curLen++;
                }
                if (curLen > bestLen) {
                    bestStart = curStart;
                    bestLen = curLen;
                }
            } else {
                curStart = -1;
                curLen = 0;
            }
        }
        if (bestLen < 2) {
            bestStart = -1;
            bestLen = 0;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == bestStart) {
                sb.append("::");
                i += bestLen - 1;
                continue;
            }
            if (i > 0 && !(bestStart >= 0 && i == bestStart + bestLen)) {
                sb.append(':');
            }
            sb.append(Integer.toHexString(hextets[i]));
        }
        return sb.toString();
    }

    public static boolean isSafeNonPrivilegedPort(int port) {
        if (port < 1024 || port > 65535) {
            return false;
        }
        if ((port >= 6000 && port <= 6063) || (port >= 6665 && port <= 6669)) {
            return false;
        }
        return switch (port) {
            case 2049, 2375, 2376, 3306, 33060, 4045, 5060, 5061, 5432, 6379, 6566, 6697, 9000, 10080 -> false;
            default -> true;
        };
    }

    public static String parseMavenMirrorUrl(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 240 || !trimmed.startsWith("https://")) {
            throw invalid("Maven 镜像地址必须使用 https://");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == '?' || c == '#' || c == ';' || c == '@'
                    || c == '<' || c == '>' || c == '&' || c == '"' || c == '\'' || c == '$' || c == '`' || c == '\\') {
                throw invalid("Maven 镜像地址包含非法字符");
            }
        }
        String rest = trimmed.substring("https://".length());
        int slash = rest.indexOf('/');
        if (slash <= 0) {
            throw invalid("Maven 镜像地址必须包含明确路径");
        }
        String authority = rest.substring(0, slash);
        String path = rest.substring(slash);
        if (authority.contains("[") || authority.contains("]")) {
            throw invalid("Maven 镜像地址不支持方括号主机");
        }
        String host = authority;
        int colon = authority.indexOf(':');
        if (colon >= 0) {
            if (authority.indexOf(':', colon + 1) >= 0) {
                throw invalid("Maven 镜像端口格式无效");
            }
            host = authority.substring(0, colon);
            String portStr = authority.substring(colon + 1);
            if (!portStr.matches("^(?:443|[1-9][0-9]{3,4})$")) {
                throw invalid("Maven 镜像端口不合法");
            }
            int port = Integer.parseInt(portStr);
            if (port != 443 && !isSafeNonPrivilegedPort(port)) {
                throw invalid("Maven 镜像端口不在安全范围内");
            }
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if (!MIRROR_HOST_PATTERN.matcher(lowerHost).matches()) {
            throw invalid("Maven 镜像主机必须是合法公网域名");
        }
        String[] labels = lowerHost.split("\\.", -1);
        String tld = labels[labels.length - 1];
        if (RESERVED_TLDS.contains(tld)) {
            throw invalid("Maven 镜像不允许使用保留域名后缀");
        }
        if (!MIRROR_PATH_PATTERN.matcher(path).matches() || path.contains("//")) {
            throw invalid("Maven 镜像路径不合法");
        }
        List<String> segments = new ArrayList<>(Arrays.asList(path.substring(1).split("/", -1)));
        if (segments.isEmpty()) {
            throw invalid("Maven 镜像路径不能为空");
        }
        for (int i = 0; i < segments.size(); i++) {
            String seg = segments.get(i);
            if (".".equals(seg) || "..".equals(seg) || (seg.isEmpty() && i < segments.size() - 1)) {
                throw invalid("Maven 镜像路径禁止包含相对段");
            }
        }
        return "https://" + lowerHost + (colon >= 0 ? ":" + authority.substring(colon + 1) : "") + path;
    }

    private static BusinessException invalid(String msg) {
        return new BusinessException(ErrorCode.INVALID_PARAM, msg);
    }

    private record LanHostResult(String rawHost, String urlHost) {
    }
}
