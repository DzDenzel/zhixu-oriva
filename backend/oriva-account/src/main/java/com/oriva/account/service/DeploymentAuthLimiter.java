package com.oriva.account.service;

import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

/** Deployment-only login and security-answer budget. Redis errors deliberately fail closed. */
@Component
public class DeploymentAuthLimiter {

    public static final int FAILURE_LIMIT = 5;
    static final long FAIL_WINDOW_MS = Duration.ofMinutes(15).toMillis();
    static final long TIER_WINDOW_SEC = Duration.ofHours(1).toSeconds();
    private static final long[] COOLDOWN_STEPS_SECONDS = {60L, 120L, 300L, 900L};

    // Every script operates on one Redis Cluster slot. Legacy unprefixed members are failures.
    private static final String PRUNE_AND_COUNT = """
            local nowMs = tonumber(ARGV[1])
            if not nowMs or nowMs <= 0 then
                local t = redis.call('TIME')
                nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            end
            local windowMs = tonumber(ARGV[2])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', string.format('%.0f', nowMs - windowMs))
            local failures = 0
            local members = redis.call('ZRANGE', KEYS[1], 0, -1)
            for _, member in ipairs(members) do
                if string.sub(member, 1, 2) ~= 'r:' then
                    failures = failures + 1
                end
            end
            """;

    // After a lock expires, allow one verification even when five prior strikes still roll.
    // Additional in-flight attempts remain blocked while that verification is pending.
    private static final String CHECK_CAPACITY = PRUNE_AND_COUNT + """
            local limit = tonumber(ARGV[3])
            local reserved = #members - failures
            local pttl = redis.call('PTTL', KEYS[2])
            local wait = 0
            if pttl >= 0 then
                wait = math.max(1, math.ceil(pttl / 1000))
            elseif reserved + math.min(failures, limit - 1) >= limit then
                local tier = tonumber(redis.call('GET', KEYS[3])) or 0
                local nextTier = math.min(tier + 1, #ARGV - 4)
                wait = tonumber(ARGV[4 + nextTier])
            end
            """;

    // KEYS: [fail, lock, tier]; ARGV: [nowMs, windowMs, limit, tierWindowSec, cooldowns...]
    private static final DefaultRedisScript<Long> READ_ONE = new DefaultRedisScript<>(CHECK_CAPACITY + """
            return -wait
            """, Long.class);

    // The first three keys and all arguments match READ_ONE; KEYS[4] is the reservation sequence.
    private static final DefaultRedisScript<String> RESERVE_ONE = new DefaultRedisScript<>(CHECK_CAPACITY + """
            if wait > 0 then
                return tostring(-wait)
            end
            local seq = redis.call('INCR', KEYS[4])
            local score = string.format('%.0f', nowMs)
            local member = 'r:' .. score .. ':' .. tostring(seq)
            redis.call('ZADD', KEYS[1], score, member)
            redis.call('PEXPIRE', KEYS[1], windowMs)
            redis.call('PEXPIRE', KEYS[4], windowMs)
            return member
            """, String.class);

    // Same arguments as READ_ONE plus the reservation member, appended after the four cooldowns.
    private static final DefaultRedisScript<Long> CONFIRM_FAILURE_ONE = new DefaultRedisScript<>(PRUNE_AND_COUNT + """
            local reservation = ARGV[#ARGV]
            local score = redis.call('ZSCORE', KEYS[1], reservation)
            if not score then
                return 0
            end
            redis.call('ZADD', KEYS[1], score, 'f:' .. string.sub(reservation, 3))
            redis.call('ZREM', KEYS[1], reservation)
            if failures + 1 >= tonumber(ARGV[3]) and redis.call('PTTL', KEYS[2]) < 0 then
                local tier = redis.call('INCR', KEYS[3])
                redis.call('EXPIRE', KEYS[3], tonumber(ARGV[4]))
                local cooldown = tonumber(ARGV[4 + math.min(tier, #ARGV - 5)])
                redis.call('SET', KEYS[2], tostring(cooldown), 'EX', cooldown)
            end
            return 0
            """, Long.class);

    private static final DefaultRedisScript<Long> RELEASE_ONE = new DefaultRedisScript<>("""
            return redis.call('ZREM', KEYS[1], ARGV[1])
            """, Long.class);

    // Clear only confirmed strikes when unlocked. Other requests may still be verifying credentials.
    private static final DefaultRedisScript<Long> CLEAR_ONE = new DefaultRedisScript<>("""
            if ARGV[1] then
                redis.call('ZREM', KEYS[1], ARGV[1])
            end
            if redis.call('PTTL', KEYS[2]) < 0 then
                for _, member in ipairs(redis.call('ZRANGE', KEYS[1], 0, -1)) do
                    if string.sub(member, 1, 2) ~= 'r:' then
                        redis.call('ZREM', KEYS[1], member)
                    end
                end
                redis.call('DEL', KEYS[3])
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
        return List.of(tag + ":fail", tag + ":lock", tag + ":tier");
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

    public record Reservation(String source, String account, String sourceMember, String accountMember) {}

    public void check(String... keys) {
        checkSlots(limiterArgs(), keys);
    }

    private void checkSlots(Object[] args, String... keys) {
        long maxWait = 0L;
        for (String key : keys) {
            if (key != null) {
                maxWait = Math.max(maxWait, -executeScript(READ_ONE, readKeys(key), args));
            }
        }
        if (maxWait > 0L) {
            throw cooldown(maxWait);
        }
    }

    public Reservation reserve(String source, String account) {
        Object[] args = limiterArgs();
        boolean same = Objects.equals(source, account);
        checkSlots(args, source, same ? null : account);
        String sourceMember = reserveOne(source, args);
        try {
            String accountMember = same ? sourceMember : reserveOne(account, args);
            return new Reservation(source, account, sourceMember, accountMember);
        } catch (RuntimeException failure) {
            try {
                releaseOne(source, sourceMember);
            } catch (RuntimeException rollbackFailure) {
                if (rollbackFailure != failure) {
                    failure.addSuppressed(rollbackFailure);
                }
            }
            throw failure;
        }
    }

    private String reserveOne(String principal, Object[] args) {
        String member = executeScript(RESERVE_ONE, slotKeys(principal), args);
        if (member.startsWith("-")) {
            throw cooldown(-Long.parseLong(member));
        }
        return member;
    }

    public void confirmFailure(Reservation reservation) {
        Object[] args = limiterArgs();
        forEachPrincipal(reservation, (principal, member) -> {
            Object[] confirmArgs = Arrays.copyOf(args, args.length + 1);
            confirmArgs[args.length] = member;
            executeScript(CONFIRM_FAILURE_ONE, readKeys(principal), confirmArgs);
        });
    }

    public void releaseReservation(Reservation reservation) {
        forEachPrincipal(reservation, this::releaseOne);
    }

    private void releaseOne(String principal, String member) {
        executeScript(RELEASE_ONE, List.of("{" + principal + "}:fail"), member);
    }

    public void succeeded(Reservation reservation) {
        forEachPrincipal(reservation, (principal, member) ->
                executeScript(CLEAR_ONE, readKeys(principal), member == null ? new Object[0] : new Object[]{member}));
    }

    public void succeeded(String source, String account) {
        succeeded(new Reservation(source, account, null, null));
    }

    private void forEachPrincipal(Reservation reservation, BiConsumer<String, String> update) {
        RuntimeException sourceFailure = null;
        try {
            update.accept(reservation.source(), reservation.sourceMember());
        } catch (RuntimeException failure) {
            sourceFailure = failure;
        }
        try {
            if (!Objects.equals(reservation.source(), reservation.account())) {
                update.accept(reservation.account(), reservation.accountMember());
            }
        } catch (RuntimeException failure) {
            if (sourceFailure == null) {
                throw failure;
            }
            if (sourceFailure != failure) {
                sourceFailure.addSuppressed(failure);
            }
        }
        if (sourceFailure != null) {
            throw sourceFailure;
        }
    }

    private Object[] limiterArgs() {
        return new Object[]{
                Long.toString(clockMillis.getAsLong()),
                Long.toString(FAIL_WINDOW_MS),
                Integer.toString(FAILURE_LIMIT),
                Long.toString(TIER_WINDOW_SEC),
                Long.toString(COOLDOWN_STEPS_SECONDS[0]),
                Long.toString(COOLDOWN_STEPS_SECONDS[1]),
                Long.toString(COOLDOWN_STEPS_SECONDS[2]),
                Long.toString(COOLDOWN_STEPS_SECONDS[3])
        };
    }

    private static BusinessException cooldown(long seconds) {
        return new BusinessException(ErrorCode.INVALID_PARAM, formatLoginCooldownMessage(seconds));
    }

    private <T> T executeScript(RedisScript<T> script, List<String> keys, Object... args) {
        T val = redis.execute(script, keys, args);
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
