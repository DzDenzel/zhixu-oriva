package com.oriva.account.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oriva.account.dto.ApprovalDecisionResult;
import com.oriva.account.service.ApprovalService;
import com.oriva.common.ApiResponse;
import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 宿主机容器内环特权放行端点 {@code POST /internal-admin/approvals/{requestId}/resolve}（§2.4 通道 B）。
 */
@RestController
public class InternalLoopbackAdminController {

    private static final int MAX_BODY_BYTES = 1024;
    private static final long MAX_CLOCK_SKEW_SEC = 30L;
    private static final long NONCE_TTL_SECONDS = 90L;
    private static final String NONCE_KEY_PREFIX = "admin:approve:nonce:";
    private static final Pattern REQUEST_ID_PATTERN = Pattern.compile("^apr_[0-9a-f]{32}$");
    private static final Pattern CODE_PATTERN = Pattern.compile("^[0-9]{6}$");
    private static final Pattern AUTH_HEADER_PATTERN = Pattern.compile(
            "^v1,ts=([0-9]{1,12}),nonce=([0-9a-f]{32}),sig=([A-Za-z0-9_-]{43})$"
    );

    private final ApprovalService approvalService;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redis;
    private final boolean allowInMemoryNonceFallbackForTest;
    private final Map<String, Long> fallbackNonces = new ConcurrentHashMap<>();

    @Value("${oriva.deployment.enabled:false}")
    private boolean deploymentEnabled;

    @Value("${oriva.jwt.secret:}")
    private String jwtSecret;

    @Value("${oriva.deployment.setup-token:}")
    private String setupToken;

    private volatile java.time.Clock clock = java.time.Clock.systemUTC();

    @Autowired
    public InternalLoopbackAdminController(
            ApprovalService approvalService,
            ObjectMapper objectMapper,
            @Autowired(required = false) StringRedisTemplate redis) {
        this(approvalService, objectMapper, redis, false);
    }

    private InternalLoopbackAdminController(
            ApprovalService approvalService,
            ObjectMapper objectMapper,
            StringRedisTemplate redis,
            boolean allowInMemoryNonceFallbackForTest) {
        this.approvalService = approvalService;
        this.objectMapper = objectMapper;
        this.redis = redis;
        this.allowInMemoryNonceFallbackForTest = allowInMemoryNonceFallbackForTest;
    }

    public static InternalLoopbackAdminController forUnitTestWithInMemoryNonceFallback(
            ApprovalService approvalService,
            ObjectMapper objectMapper) {
        return new InternalLoopbackAdminController(approvalService, objectMapper, null, true);
    }

    public void setClockForTest(java.time.Clock clock) {
        this.clock = clock;
    }

    @PostMapping("/internal-admin/approvals/{requestId}/resolve")
    public ResponseEntity<?> resolve(@PathVariable String requestId, HttpServletRequest request) {
        if (!isLoopbackTcpPeer(request)) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .cacheControl(CacheControl.noStore())
                    .header("X-Content-Type-Options", "nosniff")
                    .build();
        }
        if (!deploymentEnabled || jwtSecret == null || jwtSecret.isBlank()
                || setupToken == null || setupToken.isBlank()) {
            return jsonError(HttpStatus.FORBIDDEN, ErrorCode.INVALID_PARAM.getCode(), "控制台特权放行未启用");
        }
        if (request.getQueryString() != null || !REQUEST_ID_PATTERN.matcher(requestId).matches()) {
            return jsonError(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_PARAM.getCode(), "非法的请求路径或参数");
        }
        String authHeader = request.getHeader("X-Oriva-Local-Admin-Auth");
        if (authHeader == null) {
            return jsonError(HttpStatus.UNAUTHORIZED, ErrorCode.UNAUTHORIZED.getCode(), "缺少本地管理员鉴权头");
        }
        Matcher headerMatcher = AUTH_HEADER_PATTERN.matcher(authHeader.trim());
        if (!headerMatcher.matches()) {
            return jsonError(HttpStatus.UNAUTHORIZED, ErrorCode.UNAUTHORIZED.getCode(), "非法的本地管理员鉴权头");
        }
        long ts;
        try {
            ts = Long.parseLong(headerMatcher.group(1));
        } catch (NumberFormatException e) {
            return jsonError(HttpStatus.UNAUTHORIZED, ErrorCode.UNAUTHORIZED.getCode(), "非法的时间戳");
        }
        String nonce = headerMatcher.group(2);
        String providedSig = headerMatcher.group(3);

        long nowEpochSec = Instant.now(clock).getEpochSecond();
        if (Math.abs(nowEpochSec - ts) > MAX_CLOCK_SKEW_SEC) {
            return jsonError(HttpStatus.UNAUTHORIZED, ErrorCode.UNAUTHORIZED.getCode(), "请求时间戳超出允许窗口");
        }

        byte[] rawBodyBytes;
        try {
            rawBodyBytes = readBoundedBody(request.getInputStream());
        } catch (Exception e) {
            return jsonError(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_PARAM.getCode(), "请求体超出上限或不可读");
        }

        String canonicalPath = "/internal-admin/approvals/" + requestId + "/resolve";
        String expectedSig = computeCanonicalHmac(
                jwtSecret, setupToken, ts, nonce, "POST", canonicalPath, requestId, rawBodyBytes);
        if (!MessageDigest.isEqual(
                expectedSig.getBytes(StandardCharsets.UTF_8),
                providedSig.getBytes(StandardCharsets.UTF_8))) {
            return jsonError(HttpStatus.UNAUTHORIZED, ErrorCode.UNAUTHORIZED.getCode(), "管理员签名验证失败");
        }

        if (!consumeNonceOnce(nonce, nowEpochSec)) {
            return jsonError(HttpStatus.UNAUTHORIZED, ErrorCode.UNAUTHORIZED.getCode(), "重放请求已拒绝");
        }

        String decision;
        String verificationCode;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> body = objectMapper.readValue(rawBodyBytes, Map.class);
            decision = body.get("decision") instanceof String s ? s : null;
            verificationCode = body.get("verificationCode") instanceof String s ? s : null;
        } catch (Exception e) {
            return jsonError(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_PARAM.getCode(), "请求体 JSON 格式无效");
        }
        if ((!"APPROVE".equals(decision) && !"DENY".equals(decision))
                || verificationCode == null || !CODE_PATTERN.matcher(verificationCode).matches()) {
            return jsonError(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_PARAM.getCode(), "审批参数格式错误");
        }

        try {
            ApprovalDecisionResult result = approvalService.resolveByAdminConsole(requestId, decision, verificationCode);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Content-Type-Options", "nosniff")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(ApiResponse.ok(result));
        } catch (BusinessException ex) {
            return jsonError(HttpStatus.OK, ex.getCode(), ex.getMessage());
        }
    }

    private boolean consumeNonceOnce(String nonce, long nowEpochSec) {
        if (redis != null) {
            try {
                Boolean ok = redis.opsForValue().setIfAbsent(
                        NONCE_KEY_PREFIX + nonce,
                        "1",
                        Duration.ofSeconds(NONCE_TTL_SECONDS)
                );
                return Boolean.TRUE.equals(ok);
            } catch (Exception ignored) {
                return false;
            }
        }
        if (!allowInMemoryNonceFallbackForTest) {
            return false;
        }
        fallbackNonces.entrySet().removeIf(e -> e.getValue() <= nowEpochSec);
        return fallbackNonces.putIfAbsent(nonce, nowEpochSec + NONCE_TTL_SECONDS) == null;
    }

    private static boolean isLoopbackTcpPeer(HttpServletRequest request) {
        if (request == null || request.getRemoteAddr() == null || request.getRemoteAddr().isBlank()) {
            return false;
        }
        try {
            InetAddress addr = InetAddress.getByName(request.getRemoteAddr().strip());
            return addr.isLoopbackAddress();
        } catch (Exception ignored) {
            return false;
        }
    }

    private static byte[] readBoundedBody(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[256];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > MAX_BODY_BYTES) {
                throw new IllegalArgumentException("Body too large");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    public static String computeCanonicalHmac(
            String jwtSecret,
            String setupToken,
            long ts,
            String nonce,
            String method,
            String requestUriPath,
            String requestId,
            byte[] rawBodyBytes) {
        try {
            byte[] keyMaterial = MessageDigest.getInstance("SHA-256")
                    .digest((jwtSecret + ":" + setupToken).getBytes(StandardCharsets.UTF_8));
            String bodyHashHex = HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(rawBodyBytes));
            String canonical = "ORIVA-ADMIN-APPROVE-V1\n"
                    + ts + "\n"
                    + nonce + "\n"
                    + method + "\n"
                    + requestUriPath + "\n"
                    + requestId + "\n"
                    + bodyHashHex;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keyMaterial, "HmacSHA256"));
            byte[] rawSig = mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(rawSig);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute admin HMAC", e);
        }
    }

    private static ResponseEntity<ApiResponse<Void>> jsonError(HttpStatus status, int code, String message) {
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(code, message));
    }
}
