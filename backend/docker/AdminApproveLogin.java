import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * 宿主机容器内环特权审批放行工具（纯 JDK 21 标准库；密钥仅由容器环境变量读取，绝不出现在命令行或后台日志中）。
 */
public final class AdminApproveLogin {

    private static final Pattern REQUEST_ID_PATTERN = Pattern.compile("^apr_[0-9a-f]{32}$");
    private static final Pattern CODE_PATTERN = Pattern.compile("^[0-9]{6}$");

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || args.length > 3) {
            System.err.println("Usage: AdminApproveLogin <requestId> <6-digit-code> [APPROVE|DENY]");
            System.exit(2);
        }
        String requestId = args[0].trim();
        String code = args[1].trim();
        String action = args.length == 3 ? args[2].trim().toUpperCase() : "APPROVE";
        if (!REQUEST_ID_PATTERN.matcher(requestId).matches()) {
            System.err.println("Invalid requestId format.");
            System.exit(2);
        }
        if (!CODE_PATTERN.matcher(code).matches()) {
            System.err.println("Invalid 6-digit verification code.");
            System.exit(2);
        }
        if (!"APPROVE".equals(action) && !"DENY".equals(action)) {
            System.err.println("Action must be APPROVE or DENY.");
            System.exit(2);
        }

        String jwtSecret = firstNonBlank(System.getenv("ORIVA_JWT_SECRET"), System.getenv("PLANLOCK_JWT_SECRET"));
        String setupToken = firstNonBlank(System.getenv("ORIVA_SETUP_TOKEN"), System.getenv("PLANLOCK_SETUP_TOKEN"));
        if (jwtSecret == null || setupToken == null) {
            System.err.println("ORIVA_JWT_SECRET and ORIVA_SETUP_TOKEN must be set inside container.");
            System.exit(1);
        }

        String path = "/internal-admin/approvals/" + requestId + "/resolve";
        byte[] rawBody = ("{\"decision\":\"" + action + "\",\"verificationCode\":\"" + code + "\"}")
                .getBytes(StandardCharsets.UTF_8);

        long ts = Instant.now().getEpochSecond();
        byte[] nonceBytes = new byte[16];
        new SecureRandom().nextBytes(nonceBytes);
        String nonce = HexFormat.of().formatHex(nonceBytes);

        byte[] hmacKey = MessageDigest.getInstance("SHA-256")
                .digest((jwtSecret + ":" + setupToken).getBytes(StandardCharsets.UTF_8));
        String bodySha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawBody));
        String canonical = "ORIVA-ADMIN-APPROVE-V1\n"
                + ts + "\n"
                + nonce + "\n"
                + "POST\n"
                + path + "\n"
                + requestId + "\n"
                + bodySha256;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        String authHeader = "v1,ts=" + ts + ",nonce=" + nonce + ",sig=" + sig;

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:8080" + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("X-Oriva-Local-Admin-Auth", authHeader)
                .POST(HttpRequest.BodyPublishers.ofByteArray(rawBody))
                .build();

        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        System.out.println(resp.body());
        if (resp.statusCode() != 200 || !resp.body().contains("\"code\":0")) {
            System.exit(1);
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a;
        if (b != null && !b.isBlank()) return b;
        return null;
    }
}
