package com.oriva.account.service;

import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.LongSupplier;

/** Deployment-only login and security-answer budget. Redis errors deliberately fail closed. */
@Component
public class DeploymentAuthLimiter {

    public static final int FAILURE_LIMIT = 5;
    static final long FAIL_WINDOW_MS = Duration.ofMinutes(15).toMillis();
    static final long TIER_WINDOW_SEC = Duration.ofHours(1).toSeconds();
    private static final long[] COOLDOWN_STEPS_SECONDS = {60L, 120L, 300L, 900L};

    // Single-principal hash-tagged KEYS: [{principal}:fail, {principal}:lock]
    // ARGV: [overrideNowMs, windowMs]
    private static final DefaultRedisScript<Long> READ_ONE = new DefaultRedisScript<>("""
            local pttl = redis.call('PTTL', KEYS[2])
            if pttl >= 0 then
                return -math.max(1, math.ceil(pttl / 1000))
            end
            local nowMs = tonumber(ARGV[1])
            if not nowMs or nowMs <= 0 then
                local t = redis.call('TIME')
                nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            end
            local windowMs = tonumber(ARGV[2])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', string.format('%.0f', nowMs - windowMs))
            return redis.call('ZCARD', KEYS[1])
            """, Long.class);

    // Reserve before BCrypt on a single principal hash-tag slot so Redis Cluster never hits CROSSSLOT.
    // Rolling 15-minute ZSET is preserved across locks (never DELeted on lock) so post-cooldown failures
    // within the rolling 15-minute window immediately escalate strike tiers (1m -> 2m -> 5m -> 15m).
    // KEYS: [{principal}:fail, {principal}:lock, {principal}:tier, {principal}:seq]
    // ARGV: [overrideNowMs, windowMs, tierWindowSec, 60, 120, 300, 900]
    private static final DefaultRedisScript<Long> RESERVE_ONE = new DefaultRedisScript<>("""
            local pttl = redis.call('PTTL', KEYS[2])
            if pttl >= 0 then
                return -math.max(1, math.ceil(pttl / 1000))
            end
            local nowMs = tonumber(ARGV[1])
            if not nowMs or nowMs <= 0 then
                local t = redis.call('TIME')
                nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            end
            local windowMs = tonumber(ARGV[2])
            local tierWindowSec = tonumber(ARGV[3])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', string.format('%.0f', nowMs - windowMs))
            local seq = redis.call('INCR', KEYS[4])
            redis.call('PEXPIRE', KEYS[4], windowMs)
            local score = string.format('%.0f', nowMs)
            redis.call('ZADD', KEYS[1], score, score .. ':' .. tostring(seq))
            redis.call('PEXPIRE', KEYS[1], windowMs)
            local count = redis.call('ZCARD', KEYS[1])
            if count >= 5 then
                local tier = redis.call('INCR', KEYS[3])
                redis.call('EXPIRE', KEYS[3], tierWindowSec)
                local idx = math.max(1, math.min(tier, #ARGV - 3))
                local cooldown = tonumber(ARGV[3 + idx])
                redis.call('SET', KEYS[2], tostring(cooldown), 'EX', cooldown)
            end
            return 0
            """, Long.class);

    // Concurrent-safe success reset: NEVER deletes KEYS[2] (:lock), and only clears rolling failure
    // history + strike tier when no active lock is held on that principal.
    // KEYS: [{principal}:fail, {principal}:lock, {principal}:tier, {principal}:seq]
    private static final DefaultRedisScript<Long> CLEAR_ONE = new DefaultRedisScript<>("""
            if redis.call('PTTL', KEYS[2]) < 0 then
                redis.call('DEL', KEYS[1], KEYS[3], KEYS[4])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final LongSupplier clockMillis;

    @Value("${oriva.deployment.trusted-proxies:}")
    private String trustedProxies = "";

    @Autowired
    public DeploymentAuthLimiter(StringRedisTemplate redis) {
        this(redis, () -> 0L);
    }

    DeploymentAuthLimiter(StringRedisTemplate redis, LongSupplier clockMillis) {
        this.redis = redis;
        this.clockMillis = clockMillis != null ? clockMillis : () -> 0L;
    }

    static List<String> readKeys(String principal) {
        String tag = "{" + principal + "}";
        return List.of(tag + ":fail", tag + ":lock");
    }

    static List<String> slotKeys(String principal) {
        String tag = "{" + principal + "}";
        return List.of(tag + ":fail", tag + ":lock", tag + ":tier", tag + ":seq");
    }

    public String sourceKey() {
        var attributes = RequestContextHolder.getRequestAttributes();
        String address = attributes instanceof ServletRequestAttributes servlet
                ? servlet.getRequest().getRemoteAddr() : "unknown";
        if (!trustedProxies.isBlank() && attributes instanceof ServletRequestAttributes servlet) {
            address = clientAddress(address, servlet.getRequest().getHeader("X-Forwarded-For"));
        }
        return "deployment:auth:source:" + digest(address);
    }

    private String clientAddress(String remote, String forwarded) {
        String direct = literalAddress(remote);
        if (direct == null) return remote;
        if (!trusted(direct) || forwarded == null || forwarded.isBlank() || forwarded.length() > 4096) return direct;
        String[] hops = forwarded.split(",", -1);
        if (hops.length > 32) return direct;
        // Validate the whole chain without resolving attacker-controlled host names.
        for (int i = 0; i < hops.length; i++) {
            hops[i] = literalAddress(hops[i].strip());
            if (hops[i] == null) return direct;
        }
        // The closest untrusted hop is the client. Ignore anything it supplied to its left.
        String current = direct;
        for (int i = hops.length - 1; i >= 0 && trusted(current); i--) current = hops[i];
        return current;
    }

    private boolean trusted(String address) {
        for (String configured : trustedProxies.split(",")) {
            configured = configured.strip();
            if (configured.isEmpty()) continue;
            String literal = literalAddress(configured);
            if (literal != null) {
                if (literal.equals(address)) return true;
            } else if (configured.matches("[a-zA-Z0-9][a-zA-Z0-9.-]*")) {
                // Only administrator-supplied service names (e.g. caddy) may use DNS.
                try {
                    for (InetAddress resolved : InetAddress.getAllByName(configured)) {
                        if (resolved.getHostAddress().equals(address)) return true;
                    }
                } catch (UnknownHostException unavailableProxy) { /* Do not trust an unresolved peer. */ }
            }
        }
        return false;
    }

    private static String literalAddress(String value) {
        if (value == null || value.isEmpty()) return null;
        if (value.contains(":")) {
            if (!value.matches("[0-9a-fA-F:.]+")) return null;
        } else {
            if (!value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return null;
            for (String part : value.split("\\.")) if (Integer.parseInt(part) > 255) return null;
        }
        try { return InetAddress.getByName(value).getHostAddress(); }
        catch (UnknownHostException invalid) { return null; }
    }

    public String accountKey(Long userId, String account) {
        // SQL collation aliases (case, accents, spaces) must share one budget for an existing user.
        return "deployment:auth:account:" + (userId != null ? "id:" + userId
                : "unknown:" + digest(account == null ? "" : account.strip().toLowerCase(Locale.ROOT)));
    }

    public void check(String... keys) {
        if (keys == null || keys.length == 0) {
            return;
        }
        String nowArg = Long.toString(clockMillis.getAsLong());
        String windowArg = Long.toString(FAIL_WINDOW_MS);
        long maxWait = 0L;
        for (String key : keys) {
            if (key == null) continue;
            long val = executeScript(READ_ONE, readKeys(key), nowArg, windowArg);
            if (val < 0) {
                maxWait = Math.max(maxWait, -val);
            }
        }
        if (maxWait > 0L) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, formatLoginCooldownMessage(maxWait));
        }
    }

    public void reserve(String source, String account) {
        String nowArg = Long.toString(clockMillis.getAsLong());
        String windowArg = Long.toString(FAIL_WINDOW_MS);
        long maxWait = 0L;
        long srcState = executeScript(READ_ONE, readKeys(source), nowArg, windowArg);
        if (srcState < 0) {
            maxWait = Math.max(maxWait, -srcState);
        }
        if (!Objects.equals(source, account)) {
            long accState = executeScript(READ_ONE, readKeys(account), nowArg, windowArg);
            if (accState < 0) {
                maxWait = Math.max(maxWait, -accState);
            }
        }
        if (maxWait > 0L) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, formatLoginCooldownMessage(maxWait));
        }

        Object[] reserveArgs = {
                nowArg,
                windowArg,
                Long.toString(TIER_WINDOW_SEC),
                Long.toString(COOLDOWN_STEPS_SECONDS[0]),
                Long.toString(COOLDOWN_STEPS_SECONDS[1]),
                Long.toString(COOLDOWN_STEPS_SECONDS[2]),
                Long.toString(COOLDOWN_STEPS_SECONDS[3])
        };
        long srcRes = executeScript(RESERVE_ONE, slotKeys(source), reserveArgs);
        if (srcRes < 0) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, formatLoginCooldownMessage(-srcRes));
        }
        if (!Objects.equals(source, account)) {
            long accRes = executeScript(RESERVE_ONE, slotKeys(account), reserveArgs);
            if (accRes < 0) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, formatLoginCooldownMessage(-accRes));
            }
        }
    }

    public void succeeded(String source, String account) {
        executeScript(CLEAR_ONE, slotKeys(source));
        if (!Objects.equals(source, account)) {
            executeScript(CLEAR_ONE, slotKeys(account));
        }
    }

    private long executeScript(DefaultRedisScript<Long> script, List<String> keys, Object... args) {
        Long val = redis.execute(script, keys, args);
        if (val == null) {
            throw new IllegalStateException("Authentication limit state unavailable");
        }
        return val;
    }

    public static String formatLoginCooldownMessage(long waitSec) {
        if (waitSec >= 60L) {
            return "登录尝试过多，请 " + ((waitSec + 59L) / 60L) + " 分钟后重试";
        }
        return "登录尝试过多，请 " + Math.max(1L, waitSec) + " 秒后重试";
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
