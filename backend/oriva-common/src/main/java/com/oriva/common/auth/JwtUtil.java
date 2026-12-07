package com.oriva.common.auth;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.Objects;

/**
 * JWT 签发与解析（支持正式 {@code scope="full"} 令牌与受限 {@code scope="pending_approval"} 令牌）。
 */
@Component
public class JwtUtil {

    public static final String SCOPE_FULL = "full";
    public static final String SCOPE_PENDING_APPROVAL = "pending_approval";
    private static final Duration DEFAULT_PENDING_TTL = Duration.ofMinutes(5);

    private final SecretKey key;
    private final long expireMinutes;

    public JwtUtil(@Value("${oriva.jwt.secret}") String secret,
                   @Value("${oriva.jwt.expire-minutes}") long expireMinutes) {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            throw new IllegalStateException(
                    "oriva.jwt.secret 长度须 >= 32 字节（HMAC-SHA256 要求），当前 " + bytes.length + " 字节");
        }
        this.key = Keys.hmacShaKeyFor(bytes);
        this.expireMinutes = expireMinutes;
    }

    public String generate(Long userId, Long deviceId) {
        Objects.requireNonNull(userId, "userId must not be null");
        Date now = new Date();
        var builder = Jwts.builder()
                .subject(String.valueOf(userId))
                .claim("uid", userId)
                .claim("did", deviceId)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + expireMinutes * 60_000L));
        if (deviceId != null) {
            builder.claim("scope", SCOPE_FULL);
        }
        return builder.signWith(key).compact();
    }

    /**
     * 严格要求非空 {@code userId} 与 {@code deviceId} 的正式 {@code scope="full"} 令牌签发入口。
     */
    public String generateFull(Long userId, Long deviceId) {
        if (userId == null || deviceId == null) {
            throw new IllegalArgumentException("full token requires non-null userId and deviceId");
        }
        return generate(userId, deviceId);
    }

    /**
     * 全系统唯一签发 {@code scope="pending_approval"} 短期受限令牌的入口（强制不含 {@code did}）。
     */
    public String generatePendingApprovalToken(Long userId, String requestId, String jti, Duration ttl) {
        if (userId == null || requestId == null || requestId.isBlank() || jti == null || jti.isBlank()) {
            throw new IllegalArgumentException("pending_approval token requires uid, apr and jti");
        }
        Duration effectiveTtl = (ttl == null || ttl.isNegative() || ttl.isZero()) ? DEFAULT_PENDING_TTL : ttl;
        Date now = new Date();
        return Jwts.builder()
                .subject(String.valueOf(userId))
                .claim("uid", userId)
                .claim("scope", SCOPE_PENDING_APPROVAL)
                .claim("apr", requestId)
                .id(jti)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + effectiveTtl.toMillis()))
                .signWith(key)
                .compact();
    }

    public Claims parse(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    public Long getUserId(String token) {
        return parse(token).get("uid", Long.class);
    }

    public Long getDeviceId(String token) {
        return parse(token).get("did", Long.class);
    }

    public static boolean isPendingApproval(Claims claims) {
        if (claims == null) {
            return false;
        }
        String scope = claims.get("scope", String.class);
        String apr = claims.get("apr", String.class);
        return SCOPE_PENDING_APPROVAL.equals(scope) || apr != null;
    }

    public static boolean isValidPendingApprovalClaims(Claims claims) {
        if (claims == null) {
            return false;
        }
        Long uid = claims.get("uid", Long.class);
        Long did = claims.get("did", Long.class);
        String scope = claims.get("scope", String.class);
        String apr = claims.get("apr", String.class);
        String jti = claims.getId();
        return uid != null
                && did == null
                && SCOPE_PENDING_APPROVAL.equals(scope)
                && apr != null && !apr.isBlank()
                && jti != null && !jti.isBlank();
    }

    public static boolean isValidFullClaims(Claims claims) {
        if (claims == null) {
            return false;
        }
        Long uid = claims.get("uid", Long.class);
        Long did = claims.get("did", Long.class);
        String scope = claims.get("scope", String.class);
        String apr = claims.get("apr", String.class);
        return uid != null
                && did != null
                && apr == null
                && (scope == null || SCOPE_FULL.equals(scope));
    }
}
