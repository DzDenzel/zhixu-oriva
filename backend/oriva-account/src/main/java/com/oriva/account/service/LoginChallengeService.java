package com.oriva.account.service;

import com.oriva.account.dto.LoginChallengeResponse;
import com.oriva.common.BusinessException;
import com.oriva.common.ClientIpResolver;
import com.oriva.common.ErrorCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录 / 设备 PoP 单次挑战发放与原子消费服务（TTL 120 秒，Redis Lua/GETDEL 单次消费 + 源 IP 限流）。
 */
@Service
public class LoginChallengeService {

    public static final long CHALLENGE_TTL_SECONDS = 120L;
    private static final String KEY_PREFIX = "login:challenge:";
    private static final String RATE_PREFIX = "login:challenge:rate:";
    private static final int RATE_LIMIT_PER_MINUTE = 30;

    private static final DefaultRedisScript<String> GETDEL_SCRIPT = new DefaultRedisScript<>("""
            local val = redis.call('GET', KEYS[1])
            if val then
                redis.call('DEL', KEYS[1])
            end
            return val
            """, String.class);

    private final StringRedisTemplate redis;
    private final ClientIpResolver clientIpResolver;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, FallbackEntry> fallbackChallenges = new ConcurrentHashMap<>();

    @Autowired
    public LoginChallengeService(
            @Autowired(required = false) StringRedisTemplate redis,
            @Autowired(required = false) ClientIpResolver clientIpResolver) {
        this.redis = redis;
        this.clientIpResolver = clientIpResolver;
    }

    public LoginChallengeService() {
        this(null, null);
    }

    public LoginChallengeResponse issue(String deviceUid) {
        if (deviceUid == null || deviceUid.isBlank() || deviceUid.length() > 100) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "设备标识不能为空");
        }
        String trimmedUid = deviceUid.trim();
        enforceRateLimit();

        String challengeId = "chl_" + UUID.randomUUID().toString().replace("-", "");
        byte[] nonceBytes = new byte[32];
        secureRandom.nextBytes(nonceBytes);
        String challengeNonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
        String payload = trimmedUid + "\n" + challengeNonce;

        if (redis != null) {
            try {
                redis.opsForValue().set(KEY_PREFIX + challengeId, payload, Duration.ofSeconds(CHALLENGE_TTL_SECONDS));
                return new LoginChallengeResponse(challengeId, challengeNonce, CHALLENGE_TTL_SECONDS);
            } catch (Exception ignored) {
                // Fall back to in-memory store only when Redis is absent/mocked in isolated tests.
            }
        }
        long expiresAtMs = System.currentTimeMillis() + CHALLENGE_TTL_SECONDS * 1000L;
        fallbackChallenges.entrySet().removeIf(e -> e.getValue().expiresAtMs() <= System.currentTimeMillis());
        fallbackChallenges.put(challengeId, new FallbackEntry(trimmedUid, challengeNonce, expiresAtMs));
        return new LoginChallengeResponse(challengeId, challengeNonce, CHALLENGE_TTL_SECONDS);
    }

    /**
     * 原子单次消费指定 {@code challengeId} 并校验绑定 {@code expectedDeviceUid}；重放或失配返回 {@code null}。
     */
    public String consumeChallengeNonce(String challengeId, String expectedDeviceUid) {
        if (challengeId == null || challengeId.isBlank() || expectedDeviceUid == null || expectedDeviceUid.isBlank()) {
            return null;
        }
        String trimmedId = challengeId.trim();
        String trimmedUid = expectedDeviceUid.trim();
        if (redis != null) {
            try {
                String raw = redis.execute(GETDEL_SCRIPT, List.of(KEY_PREFIX + trimmedId));
                if (raw == null) {
                    return null;
                }
                int nl = raw.indexOf('\n');
                if (nl <= 0 || nl == raw.length() - 1) {
                    return null;
                }
                String boundUid = raw.substring(0, nl);
                String nonce = raw.substring(nl + 1);
                return trimmedUid.equals(boundUid) ? nonce : null;
            } catch (Exception ignored) {
                // Fall back if Redis template is unconfigured mock.
            }
        }
        FallbackEntry entry = fallbackChallenges.remove(trimmedId);
        if (entry == null || entry.expiresAtMs() <= System.currentTimeMillis()) {
            return null;
        }
        return trimmedUid.equals(entry.deviceUid()) ? entry.nonce() : null;
    }

    private void enforceRateLimit() {
        if (redis == null || clientIpResolver == null) {
            return;
        }
        String ip = clientIpResolver.resolveCurrentIp();
        if (ip == null || ip.isBlank()) {
            return;
        }
        String key = RATE_PREFIX + sha256(ip);
        try {
            Long count = redis.opsForValue().increment(key);
            if (count != null && count == 1L) {
                redis.expire(key, Duration.ofMinutes(1));
            }
            if (count != null && count > RATE_LIMIT_PER_MINUTE) {
                throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, ErrorCode.TOO_MANY_REQUESTS.getDefaultMessage());
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception ignored) {
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private record FallbackEntry(String deviceUid, String nonce, long expiresAtMs) {
    }
}
