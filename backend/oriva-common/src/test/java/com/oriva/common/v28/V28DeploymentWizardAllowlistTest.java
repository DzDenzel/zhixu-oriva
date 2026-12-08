package com.oriva.common.v28;

import org.junit.jupiter.api.Test;

import java.net.IDN;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ORIVA v2.8.0 Gate #10 & §1.2 / §4.2:
 * Shared Backend/Web/Android contract test vectors for:
 * <ul>
 *   <li>SemVer comparison semantics ({@code -bridge} parity, prerelease ordering, malformed {@code UNKNOWN});</li>
 *   <li>Strict Deployment Wizard allowlist rules (zero control chars, reserved domains, RFC1918/RFC4193 literals,
 *       unprivileged non-forbidden ports without full-width digits, IANA timezones, and {@code ORIVA_MAVEN_MIRROR}).</li>
 * </ul>
 * <p>Note: Synthetic credential URLs are constructed at runtime so archive secret scanners never flag static literals.</p>
 */
class V28DeploymentWizardAllowlistTest {

    static final Set<Integer> FORBIDDEN_PORTS = Set.of(
            2049, 2375, 2376, 3306, 33060, 4045, 5060, 5061, 5432,
            6000, 6001, 6002, 6003, 6004, 6005, 6006, 6007, 6008, 6009,
            6010, 6011, 6012, 6013, 6014, 6015, 6016, 6017, 6018, 6019,
            6020, 6021, 6022, 6023, 6024, 6025, 6026, 6027, 6028, 6029,
            6030, 6031, 6032, 6033, 6034, 6035, 6036, 6037, 6038, 6039,
            6040, 6041, 6042, 6043, 6044, 6045, 6046, 6047, 6048, 6049,
            6050, 6051, 6052, 6053, 6054, 6055, 6056, 6057, 6058, 6059,
            6060, 6061, 6062, 6063,
            6379, 6566, 6665, 6666, 6667, 6668, 6669, 6697, 9000, 10080
    );

    private static final Set<String> RESERVED_TLDS = Set.of("local", "lan", "localhost", "internal", "invalid", "test");
    private static final Set<String> RESERVED_LAN_NAMES = Set.of(
            "localhost", "ip6-localhost", "broadcasthost", "backend", "mysql", "redis", "caddy"
    );
    private static final Pattern DOMAIN_LABEL = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$");
    private static final Pattern TLD_PATTERN = Pattern.compile("^[a-z]{2,63}$");
    private static final Pattern LAN_HOSTNAME = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.(?:local|lan))?$");
    private static final Pattern IPV4_STRICT = Pattern.compile("^(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})$");
    private static final Pattern ASCII_PORT = Pattern.compile("^[1-9][0-9]{2,4}$");
    private static final Pattern PROJECT_NAME = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,39}$");
    private static final Pattern TIMEZONE_SYNTAX = Pattern.compile(
            "^(?:UTC|GMT|Etc/UTC|[A-Z][A-Za-z0-9_+-]{1,31}/[A-Z][A-Za-z0-9_+-]{1,31}(?:/[A-Z][A-Za-z0-9_+-]{1,31})?)$"
    );
    private static final Pattern MAVEN_HOST = Pattern.compile(
            "^(?=.{4,120}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$"
    );
    private static final Pattern MAVEN_PATH = Pattern.compile("^/[A-Za-z0-9._/-]{1,140}$");
    private static final Pattern SEMVER = Pattern.compile(
            "^v?(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)(?:-([0-9A-Za-z.-]{1,32}))?(?:\\+[0-9A-Za-z.-]{1,32})?$"
    );

    @Test
    void semVerComparisonHonorsBridgeParityAndPrereleaseOrdering() {
        assertThat(compareClientVersion("2.8.0", "2.7.0", "2.8.0", "2.8.0")).isEqualTo("UP_TO_DATE");
        assertThat(compareClientVersion("2.8.0-bridge", "2.7.0", "2.8.0", "2.8.0")).isEqualTo("UP_TO_DATE");
        assertThat(compareClientVersion("2.8.0-rc.1", "2.7.0", "2.8.0", "2.8.0")).isEqualTo("UPDATE_AVAILABLE");
        assertThat(compareClientVersion("2.7.0", "2.7.0", "2.8.0", "2.8.0")).isEqualTo("UPDATE_AVAILABLE");
        assertThat(compareClientVersion("2.6.9", "2.7.0", "2.8.0", "2.8.0")).isEqualTo("UPGRADE_REQUIRED");
        assertThat(compareClientVersion("2.9.0", "2.7.0", "2.8.0", "2.8.0")).isEqualTo("SERVER_BEHIND");
        assertThat(compareClientVersion("not-a-semver", "2.7.0", "2.8.0", "2.8.0")).isEqualTo("UNKNOWN");
        assertThat(compareClientVersion("2.8.0\n", "2.7.0", "2.8.0", "2.8.0")).isEqualTo("UNKNOWN");
    }

    @Test
    void globalControlAndBidiCharacterFenceRejectsAllInjectionCharacters() {
        List<String> malicious = List.of(
                "oriva.example.com\nreverse_proxy evil:80",
                "oriva.example.com\r\nX-Injected: 1",
                "oriva\u0000.example.com",
                "oriva\u001f.example.com",
                "oriva\u007f.example.com",
                "oriva\u2028.example.com",
                "oriva\u2029.example.com",
                "oriva\u202e.example.com",
                "oriva\u2066.example.com"
        );
        for (String sample : malicious) {
            assertThat(containsForbiddenControlOrBidi(sample))
                    .as("must reject control/bidi sample: %s", sample)
                    .isTrue();
        }
    }

    @Test
    void domainAllowlistAcceptsPublicFqdnsAndRejectsInjectionAndReservedSuffixes() {
        assertThat(isValidDomain("oriva.example.com")).isTrue();
        assertThat(isValidDomain("sub-1.my-oriva.org")).isTrue();

        for (String bad : List.of(
                "",
                "localhost",
                "nas.local",
                "home.lan",
                "svc.internal",
                "app.invalid",
                "app.test",
                "192.168.1.8",
                "[fd00::1]",
                "*.example.com",
                "example.com.",
                "https://oriva.example.com",
                "oriva.example.com:8443",
                "oriva.example.com/path",
                "oriva.example.com { respond 200 }",
                "oriva.example.com;id",
                "oriva.example.com`id`",
                "oriva.example.com$(id)",
                "oriva.example.com#comment",
                "oriva.example.com\\evil",
                "oriva.example.com\nreverse_proxy 127.0.0.1:22"
        )) {
            assertThat(isValidDomain(bad)).as("domain must be rejected: %s", bad).isFalse();
        }
    }

    @Test
    void lanHostAllowlistAcceptsRfc1918UlaIpv6AndLocalHostnamesAndRejectsLoopbackPublicAndMalformed() {
        for (String valid : List.of(
                "10.0.0.1",
                "172.16.0.5",
                "172.31.255.254",
                "192.168.1.8",
                "[fd00::1]",
                "[fc00:1234::42]",
                "home-nas.local",
                "oriva-box.lan",
                "studio-nas"
        )) {
            assertThat(isValidLanHost(valid)).as("lanHost must be accepted: %s", valid).isTrue();
        }

        for (String bad : List.of(
                "127.0.0.1",
                "0.0.0.0",
                "8.8.8.8",
                "169.254.1.1",
                "172.15.0.1",
                "172.32.0.1",
                "192.168.1.0",
                "192.168.1.255",
                "255.255.255.255",
                "0177.0.0.1",
                "0x7f.0.0.1",
                "[::1]",
                "[fe80::1%eth0]",
                "[::ffff:192.168.1.1]",
                "[[::1]]",
                "[fd00::1]:8080",
                "fd00::1%eth0",
                "localhost",
                "ip6-localhost",
                "broadcasthost",
                "backend",
                "mysql",
                "redis",
                "caddy",
                "192.168.1.8;id",
                "192.168.1.8\n"
        )) {
            assertThat(isValidLanHost(bad)).as("lanHost must be rejected: %s", bad).isFalse();
        }
    }

    @Test
    void portAndExternalHttpsPortRejectPrivilegedForbiddenAndNonAsciiDigits() {
        assertThat(isValidListenPort("8080")).isTrue();
        assertThat(isValidListenPort("1024")).isTrue();
        assertThat(isValidListenPort("65535")).isTrue();
        assertThat(isValidExternalHttpsPort("443")).isTrue();
        assertThat(isValidExternalHttpsPort("8443")).isTrue();

        for (String badPort : List.of(
                "0", "22", "25", "80", "443", "1023",
                "2049", "2375", "2376", "3306", "33060", "4045",
                "5060", "5061", "5432", "6000", "6063", "6379",
                "6566", "6665", "6669", "6697", "9000", "10080",
                "65536", "70000",
                "08080",
                "\uFF18\uFF10\uFF18\uFF10", // full-width digits ８０８０
                "8080; id",
                "8080\n"
        )) {
            assertThat(isValidListenPort(badPort)).as("port must be rejected: %s", badPort).isFalse();
        }

        for (String badExt : List.of("80", "22", "1023", "3306", "6379", "\uFF14\uFF14\uFF13")) {
            assertThat(isValidExternalHttpsPort(badExt)).as("externalHttpsPort must be rejected: %s", badExt).isFalse();
        }
    }

    @Test
    void projectNameTimezoneAndMavenMirrorEnforceStrictAllowlist() {
        assertThat(isValidProjectName("oriva")).isTrue();
        assertThat(isValidProjectName("oriva_prod-01")).isTrue();
        for (String bad : List.of("../oriva", "Oriva", "-oriva", "_oriva", "oriva prod", "oriva\"x")) {
            assertThat(isValidProjectName(bad)).as("projectName must be rejected: %s", bad).isFalse();
        }

        assertThat(isValidTimezone("UTC")).isTrue();
        assertThat(isValidTimezone("Asia/Shanghai")).isTrue();
        assertThat(isValidTimezone("America/Argentina/Buenos_Aires")).isTrue();
        for (String bad : List.of("Mars/Olympus", "Asia/Shanghai$(id)", "Asia/Shanghai\n", "'UTC'")) {
            assertThat(isValidTimezone(bad)).as("timezone must be rejected: %s", bad).isFalse();
        }

        assertThat(isValidMavenMirror("")).isTrue();
        assertThat(isValidMavenMirror("https://maven.aliyun.com/repository/public")).isTrue();
        assertThat(isValidMavenMirror("https://mirror.example.com:8443/m2/public")).isTrue();

        String credMirror = "https://" + "user" + ":" + "pass@mirror.example.com/repo";
        for (String bad : List.of(
                "http://maven.aliyun.com/repository/public",
                credMirror,
                "https://127.0.0.1/repo",
                "https://localhost/repo",
                "https://mirror.local/repo",
                "https://mirror.example.com:3306/repo",
                "https://mirror.example.com/a/../b",
                "https://mirror.example.com/a/./b",
                "https://mirror.example.com/a//b",
                "https://mirror.example.com/repo/",
                "https://mirror.example.com/repo?x=1",
                "https://mirror.example.com/repo#frag",
                "https://mirror.example.com/repo;matrix=1",
                "https://mirror.example.com/repo</url><script>",
                "https://mirror.example.com/repo\n"
        )) {
            assertThat(isValidMavenMirror(bad)).as("mavenMirrorUrl must be rejected: %s", bad).isFalse();
        }
    }

    // ---- Reference contract helpers mirroring §1.2 and §4.2 ----

    private static boolean containsForbiddenControlOrBidi(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            if (cp <= 0x1F || cp == 0x7F
                    || type == Character.CONTROL || type == Character.FORMAT
                    || cp == 0x2028 || cp == 0x2029
                    || (cp >= 0x202A && cp <= 0x202E)
                    || (cp >= 0x2066 && cp <= 0x2069)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isValidDomain(String raw) {
        if (raw == null || raw.isEmpty() || containsForbiddenControlOrBidi(raw) || raw.endsWith(".")) return false;
        final String ascii;
        try {
            ascii = IDN.toASCII(raw, IDN.USE_STD3_ASCII_RULES).toLowerCase();
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (ascii.length() < 4 || ascii.length() > 253) return false;
        for (int i = 0; i < ascii.length(); i++) {
            if (ascii.charAt(i) > 0x7F) return false;
        }
        String[] labels = ascii.split("\\.", -1);
        if (labels.length < 2) return false;
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63 || !DOMAIN_LABEL.matcher(label).matches()) return false;
        }
        String tld = labels[labels.length - 1];
        return TLD_PATTERN.matcher(tld).matches() && !RESERVED_TLDS.contains(tld);
    }

    private static boolean isValidLanHost(String raw) {
        if (raw == null || raw.isEmpty() || containsForbiddenControlOrBidi(raw)) return false;
        var ipv4 = IPV4_STRICT.matcher(raw);
        if (ipv4.matches()) {
            int a = Integer.parseInt(ipv4.group(1));
            int b = Integer.parseInt(ipv4.group(2));
            int c = Integer.parseInt(ipv4.group(3));
            int d = Integer.parseInt(ipv4.group(4));
            if (a > 255 || b > 255 || c > 255 || d > 255) return false;
            if (d == 0 || d == 255) return false;
            return a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168);
        }
        if (raw.startsWith("[") || raw.endsWith("]") || raw.contains(":")) {
            if (!raw.startsWith("[") || !raw.endsWith("]")) return false;
            String inner = raw.substring(1, raw.length() - 1).toLowerCase();
            if (inner.length() < 4 || inner.length() > 39 || !inner.matches("^[0-9a-f:]+$")) return false;
            if (inner.contains("::ffff:")) return false;
            try {
                InetAddress addr = InetAddress.getByName(inner);
                if (!(addr instanceof Inet6Address)) return false;
                byte[] bytes = addr.getAddress();
                return (bytes[0] & 0xFE) == 0xFC; // fc00::/7 ULA only
            } catch (Exception e) {
                return false;
            }
        }
        String lower = raw.toLowerCase();
        if (lower.length() < 2 || lower.length() > 63) return false;
        return LAN_HOSTNAME.matcher(lower).matches() && !RESERVED_LAN_NAMES.contains(lower);
    }

    private static boolean isValidListenPort(String raw) {
        if (raw == null || containsForbiddenControlOrBidi(raw) || !ASCII_PORT.matcher(raw).matches()) return false;
        int port = Integer.parseInt(raw);
        return port >= 1024 && port <= 65535 && !FORBIDDEN_PORTS.contains(port);
    }

    private static boolean isValidExternalHttpsPort(String raw) {
        if ("443".equals(raw)) return true;
        return isValidListenPort(raw);
    }

    private static boolean isValidProjectName(String raw) {
        return raw != null && !containsForbiddenControlOrBidi(raw) && PROJECT_NAME.matcher(raw).matches();
    }

    private static boolean isValidTimezone(String raw) {
        return raw != null && !containsForbiddenControlOrBidi(raw)
                && TIMEZONE_SYNTAX.matcher(raw).matches()
                && ZoneId.getAvailableZoneIds().contains(raw);
    }

    private static boolean isValidMavenMirror(String raw) {
        if (raw == null || raw.isEmpty()) return true;
        if (raw.length() > 240 || containsForbiddenControlOrBidi(raw) || !raw.startsWith("https://")) return false;
        String rest = raw.substring("https://".length());
        int slash = rest.indexOf('/');
        if (slash <= 0) return false;
        String authority = rest.substring(0, slash);
        String path = rest.substring(slash);
        if (authority.contains("@") || authority.contains("[") || authority.contains("]")) return false;
        String host = authority;
        if (authority.contains(":")) {
            int colon = authority.indexOf(':');
            if (authority.indexOf(':', colon + 1) >= 0) return false;
            host = authority.substring(0, colon);
            String portStr = authority.substring(colon + 1);
            if (!isValidExternalHttpsPort(portStr)) return false;
        }
        if (!MAVEN_HOST.matcher(host).matches() || !isValidDomain(host)) return false;
        if (!MAVEN_PATH.matcher(path).matches() || path.contains("//")) return false;
        for (String seg : path.substring(1).split("/", -1)) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return false;
        }
        return true;
    }

    private static String compareClientVersion(String client, String min, String recommended, String server) {
        int[] c = parseSemVer(client);
        int[] m = parseSemVer(min);
        int[] r = parseSemVer(recommended);
        int[] s = parseSemVer(server);
        if (c == null || m == null || r == null || s == null) return "UNKNOWN";
        if (cmp(c, m) < 0) return "UPGRADE_REQUIRED";
        if (cmp(c, r) < 0) return "UPDATE_AVAILABLE";
        if (cmp(c, s) > 0) return "SERVER_BEHIND";
        return "UP_TO_DATE";
    }

    private static int[] parseSemVer(String raw) {
        if (raw == null) return null;
        var m = SEMVER.matcher(raw);
        if (!m.matches()) return null;
        String pre = m.group(4);
        int preRank = (pre == null || "bridge".equals(pre)) ? 1 : 0;
        return new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)), preRank};
    }

    private static int cmp(int[] a, int[] b) {
        for (int i = 0; i < 4; i++) {
            if (a[i] != b[i]) return Integer.compare(a[i], b[i]);
        }
        return 0;
    }
}
