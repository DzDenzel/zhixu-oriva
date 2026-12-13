package com.oriva.account.service;

import com.oriva.account.mapper.DeviceLoginApprovalMapper;
import com.oriva.account.mapper.UserMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import com.oriva.common.SseEventPublisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 零外层行锁独立 {@code REQUIRES_NEW} 审批失败尝试记录器 + 单槽 Hash-Tag 15 分钟滚动 ZSET 阶梯冷却（1m -> 2m -> 5m -> 15m）失败熔断预算（§2.3 不变量 4）。
 */
@Service
public class ApprovalAttemptRecorder {

    public static final int DECISION_FAILURE_LIMIT = 3;
    public static final int FALLBACK_FAILURE_LIMIT = 5;
    public static final int GLOBAL_FAILURE_LIMIT = 8;

    private static final long[] COOLDOWN_STEPS_SECONDS = {60L, 120L, 300L, 900L};
    private static final Duration FAIL_WINDOW = Duration.ofMinutes(15);
    private static final Duration TIER_WINDOW = Duration.ofHours(1);
    private static final long SYNTHETIC_EPOCH_BASE_MS = 1_700_000_000_000L;

    // Single-principal hash-tagged KEYS: [approval:{tag}:fail, approval:{tag}:lock]
    private static final RedisScript<Long> CHECK_COOLDOWN_ONE = RedisScript.of("""
            local pttl = redis.call('PTTL', KEYS[2])
            if pttl >= 0 then
                return math.max(1, math.ceil(pttl / 1000))
            end
            return 0
            """, Long.class);

    // Single-principal hash-tagged KEYS: [approval:{tag}:fail, approval:{tag}:lock, approval:{tag}:tier, approval:{tag}:seq]
    // ARGV: [overrideNowMs, limit, failWindowMs, tierWindowSec, 60, 120, 300, 900]
    private static final RedisScript<Long> RECORD_FAIL_ONE = RedisScript.of("""
            local pttl = redis.call('PTTL', KEYS[2])
            if pttl >= 0 then
                return math.max(1, math.ceil(pttl / 1000))
            end
            local nowMs = tonumber(ARGV[1])
            if not nowMs or nowMs <= 0 then
                local t = redis.call('TIME')
                nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            end
            local limit = tonumber(ARGV[2])
            local windowMs = tonumber(ARGV[3])
            local tierWindowSec = tonumber(ARGV[4])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', string.format('%.0f', nowMs - windowMs))
            local seq = redis.call('INCR', KEYS[4])
            redis.call('PEXPIRE', KEYS[4], windowMs)
            local score = string.format('%.0f', nowMs)
            redis.call('ZADD', KEYS[1], score, score .. ':' .. tostring(seq))
            redis.call('PEXPIRE', KEYS[1], windowMs)
            local count = redis.call('ZCARD', KEYS[1])
            if count >= limit then
                local tier = redis.call('INCR', KEYS[3])
                redis.call('EXPIRE', KEYS[3], tierWindowSec)
                local idx = math.max(1, math.min(tier, #ARGV - 4))
                local cooldown = tonumber(ARGV[4 + idx])
                redis.call('SET', KEYS[2], tostring(cooldown), 'EX', cooldown)
                return cooldown
            end
            return 0
            """, Long.class);

    // Single-principal hash-tagged KEYS: [approval:{tag}:fail, approval:{tag}:lock, approval:{tag}:tier, approval:{tag}:seq]
    private static final RedisScript<Long> CLEAR_ON_SUCCESS_ONE = RedisScript.of("""
            if redis.call('PTTL', KEYS[2]) < 0 then
                redis.call('DEL', KEYS[1], KEYS[3], KEYS[4])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final ApprovalAttemptTxService attemptTxService;
    private final LongSupplier nanoTime;
    private final boolean customClock;

    private final Object localMonitor = new Object();
    private final Map<String, Deque<Long>> localFails = new HashMap<>();
    private final Map<String, Long> localLocks = new HashMap<>();
    private final Map<String, LocalTier> localTiers = new HashMap<>();

    @Value("${oriva.deployment.enabled:false}")
    private boolean deploymentEnabled;

    public ApprovalAttemptRecorder(
            DeviceLoginApprovalMapper approvalMapper,
            StringRedisTemplate redis,
            SseEventPublisher sseEventPublisher) {
        this(approvalMapper, redis, sseEventPublisher, System::nanoTime, false, null, null);
    }

    @Autowired
    public ApprovalAttemptRecorder(
            DeviceLoginApprovalMapper approvalMapper,
            @Autowired(required = false) StringRedisTemplate redis,
            @Autowired(required = false) SseEventPublisher sseEventPublisher,
            @Autowired(required = false) UserMapper userMapper,
            @Autowired(required = false) ApprovalAttemptTxService attemptTxService) {
        this(approvalMapper, redis, sseEventPublisher, System::nanoTime, false, userMapper, attemptTxService);
    }

    ApprovalAttemptRecorder(
            DeviceLoginApprovalMapper approvalMapper,
            StringRedisTemplate redis,
            SseEventPublisher sseEventPublisher,
            LongSupplier nanoTime) {
        this(approvalMapper, redis, sseEventPublisher, nanoTime, true, null, null);
    }

    ApprovalAttemptRecorder(
            DeviceLoginApprovalMapper approvalMapper,
            StringRedisTemplate redis,
            SseEventPublisher sseEventPublisher,
            LongSupplier nanoTime,
            UserMapper userMapper,
            ApprovalAttemptTxService attemptTxService) {
        this(approvalMapper, redis, sseEventPublisher, nanoTime, true, userMapper, attemptTxService);
    }

    private ApprovalAttemptRecorder(
            DeviceLoginApprovalMapper approvalMapper,
            StringRedisTemplate redis,
            SseEventPublisher sseEventPublisher,
            LongSupplier nanoTime,
            boolean customClock,
            UserMapper userMapper,
            ApprovalAttemptTxService attemptTxService) {
        this.redis = redis;
        this.nanoTime = nanoTime != null ? nanoTime : System::nanoTime;
        this.customClock = customClock && nanoTime != null;
        this.attemptTxService = attemptTxService != null
                ? attemptTxService
                : new ApprovalAttemptTxService(approvalMapper, userMapper, sseEventPublisher);
    }

    public AttemptFailureResult recordDecisionFailure(String requestId, Long approverDeviceId, String clientIp) {
        return recordFailure(requestId, approverDeviceId, clientIp, true);
    }

    public AttemptFailureResult recordFallbackFailure(String requestId, String clientIp) {
        return recordFailure(requestId, null, clientIp, false);
    }

    public boolean isGloballyRateLimited(Long userId, String clientIp) {
        return remainingCooldownSeconds(userId, clientIp) > 0L;
    }

    public long remainingCooldownSeconds(Long userId, String clientIp) {
        List<String> tags = principalTags(userId, clientIp);
        if (tags.isEmpty()) {
            return 0L;
        }
        if (redis != null) {
            long remaining = 0L;
            long userCooldown = 0L;
            RuntimeException deferredError = null;
            for (String tag : tags) {
                try {
                    long ttlSec = executeLimiterScript(redis, CHECK_COOLDOWN_ONE, readKeys(tag));
                    remaining = Math.max(remaining, ttlSec);
                    if (tag.startsWith("user:")) {
                        userCooldown = ttlSec;
                    }
                } catch (RuntimeException ex) {
                    if (deferredError == null) {
                        deferredError = ex;
                    }
                }
            }
            if (userId != null && (userCooldown > 0L || (remaining > 0L && deferredError != null))) {
                attemptTxService.expireAllPendingForUserInCanonicalOrder(userId);
            }
            if (deferredError != null) {
                if (remaining > 0L) {
                    throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, formatCooldownMessage(remaining));
                }
                throw deferredError;
            }
            return remaining;
        }
        requireLocalMode();
        synchronized (localMonitor) {
            long now = pruneLocalState();
            return localCooldownForTags(tags, now);
        }
    }

    public void clearCooldown(Long userId, String clientIp) {
        List<String> tags = principalTags(userId, clientIp);
        if (tags.isEmpty()) {
            return;
        }
        if (redis != null) {
            for (String tag : tags) {
                executeLimiterScript(redis, CLEAR_ON_SUCCESS_ONE, slotKeys(tag));
            }
            return;
        }
        requireLocalMode();
        synchronized (localMonitor) {
            pruneLocalState();
            for (String tag : tags) {
                if (!localLocks.containsKey(tag)) {
                    localFails.remove(tag);
                    localTiers.remove(tag);
                }
            }
        }
    }

    public static String formatCooldownMessage(long waitSec) {
        if (waitSec >= 60L) {
            return "审批尝试过于频繁，请 " + ((waitSec + 59L) / 60L) + " 分钟后重试";
        }
        return "审批尝试过于频繁，请 " + Math.max(1L, waitSec) + " 秒后重试";
    }

    private AttemptFailureResult recordFailure(String requestId, Long approverDeviceId, String clientIp, boolean decisionPath) {
        // Step 1: Commit durable SQL attempt increment in its own isolated REQUIRES_NEW transaction (ZERO Redis calls inside!).
        ApprovalAttemptTxService.SqlAttemptOutcome sqlOutcome =
                attemptTxService.recordSqlAttemptInNewTx(requestId, approverDeviceId, decisionPath);

        // The SQL attempt is committed before accessing Redis. Keep any observed cooldown
        // even if a later principal's Redis operation fails.
        FailureBudget budget = incrementGlobalFailBudget(sqlOutcome.userId(), clientIp);
        boolean globalTripped = budget.cooldownSeconds() > 0L;
        if (globalTripped) {
            attemptTxService.expireAllPendingForUserInCanonicalOrder(sqlOutcome.userId());
        }
        if (budget.deferredError() != null) {
            throw budget.deferredError();
        }
        return new AttemptFailureResult(sqlOutcome.deniedNow(), globalTripped, budget.cooldownSeconds());
    }

    private record FailureBudget(long cooldownSeconds, RuntimeException deferredError) {}

    private FailureBudget incrementGlobalFailBudget(Long userId, String clientIp) {
        List<String> tags = principalTags(userId, clientIp);
        if (tags.isEmpty()) {
            return new FailureBudget(0L, null);
        }
        if (redis != null) {
            long maxCooldown = 0L;
            RuntimeException deferredError = null;
            try {
                for (String tag : tags) {
                    maxCooldown = Math.max(maxCooldown,
                            executeLimiterScript(redis, CHECK_COOLDOWN_ONE, readKeys(tag)));
                }
                if (maxCooldown == 0L) {
                    Object[] args = buildRecordFailArgs();
                    for (String tag : tags) {
                        maxCooldown = Math.max(maxCooldown,
                                executeLimiterScript(redis, RECORD_FAIL_ONE, slotKeys(tag), args));
                    }
                }
            } catch (RuntimeException failure) {
                deferredError = failure;
            }
            return new FailureBudget(maxCooldown, deferredError);
        }
        requireLocalMode();
        synchronized (localMonitor) {
            long now = pruneLocalState();
            long remaining = localCooldownForTags(tags, now);
            if (remaining > 0L) {
                return new FailureBudget(remaining, null);
            }
            long failWindowNanos = FAIL_WINDOW.toNanos();
            long tierWindowNanos = TIER_WINDOW.toNanos();
            for (String tag : tags) {
                Deque<Long> window = localFails.computeIfAbsent(tag, k -> new ArrayDeque<>());
                while (!window.isEmpty() && now - window.peekFirst() >= failWindowNanos) {
                    window.pollFirst();
                }
                window.addLast(now);
                if (window.size() >= GLOBAL_FAILURE_LIMIT) {
                    LocalTier prev = localTiers.get(tag);
                    int nextTier = (prev == null ? 0 : prev.tier()) + 1;
                    localTiers.put(tag, new LocalTier(nextTier, now + tierWindowNanos));
                    long cooldown = COOLDOWN_STEPS_SECONDS[Math.min(nextTier, COOLDOWN_STEPS_SECONDS.length) - 1];
                    localLocks.put(tag, now + Duration.ofSeconds(cooldown).toNanos());
                    remaining = Math.max(remaining, cooldown);
                }
            }
            return new FailureBudget(remaining, null);
        }
    }

    private Object[] buildRecordFailArgs() {
        String overrideNowMs = customClock
                ? Long.toString(SYNTHETIC_EPOCH_BASE_MS + (nanoTime.getAsLong() / 1_000_000L))
                : "0";
        var args = new ArrayList<String>(4 + COOLDOWN_STEPS_SECONDS.length);
        args.add(overrideNowMs);
        args.add(Integer.toString(GLOBAL_FAILURE_LIMIT));
        args.add(Long.toString(FAIL_WINDOW.toMillis()));
        args.add(Long.toString(TIER_WINDOW.toSeconds()));
        for (long cooldown : COOLDOWN_STEPS_SECONDS) {
            args.add(Long.toString(cooldown));
        }
        return args.toArray();
    }

    private long pruneLocalState() {
        long now = nanoTime.getAsLong();
        long failWindowNanos = FAIL_WINDOW.toNanos();
        localLocks.entrySet().removeIf(entry -> now - entry.getValue() >= 0L);
        localTiers.entrySet().removeIf(entry -> now - entry.getValue().expiresAt() >= 0L);
        var it = localFails.entrySet().iterator();
        while (it.hasNext()) {
            Deque<Long> q = it.next().getValue();
            while (!q.isEmpty() && now - q.peekFirst() >= failWindowNanos) {
                q.pollFirst();
            }
            if (q.isEmpty()) {
                it.remove();
            }
        }
        return now;
    }

    private long localCooldownForTags(List<String> tags, long now) {
        long remaining = 0L;
        for (String tag : tags) {
            Long expiresAt = localLocks.get(tag);
            if (expiresAt != null && expiresAt - now > 0L) {
                remaining = Math.max(remaining, Math.max(1L, Math.ceilDiv(expiresAt - now, 1_000_000_000L)));
            }
        }
        return remaining;
    }

    private record LocalTier(int tier, long expiresAt) {}

    static List<String> principalTags(Long userId, String clientIp) {
        var tags = new ArrayList<String>(2);
        if (userId != null) {
            tags.add("user:" + userId);
        }
        if (clientIp != null && !clientIp.isBlank()) {
            tags.add("ip:" + sha256(clientIp));
        }
        return tags;
    }

    static List<String> readKeys(String principalTag) {
        String prefix = "approval:{" + principalTag + "}";
        return List.of(prefix + ":fail", prefix + ":lock");
    }

    static List<String> slotKeys(String principalTag) {
        String prefix = "approval:{" + principalTag + "}";
        return List.of(prefix + ":fail", prefix + ":lock", prefix + ":tier", prefix + ":seq");
    }

    private void requireLocalMode() {
        if (deploymentEnabled) {
            throw limiterUnavailable();
        }
    }

    static long executeLimiterScript(StringRedisTemplate redis, RedisScript<Long> script, List<String> keys, Object... args) {
        Long result;
        try {
            result = redis.execute(script, keys, args);
        } catch (RuntimeException e) {
            throw limiterUnavailable();
        }
        if (result == null) {
            throw limiterUnavailable();
        }
        return result;
    }

    static BusinessException limiterUnavailable() {
        return new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "审批限流服务暂不可用，请稍后再试");
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public record AttemptFailureResult(boolean deniedNow, boolean globalTripped, long cooldownSeconds) {
        public AttemptFailureResult(boolean deniedNow, boolean globalTripped) {
            this(deniedNow, globalTripped, globalTripped ? COOLDOWN_STEPS_SECONDS[0] : 0L);
        }
    }
}
