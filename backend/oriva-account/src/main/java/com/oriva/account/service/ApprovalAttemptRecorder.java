package com.oriva.account.service;

import com.oriva.account.entity.DeviceLoginApproval;
import com.oriva.account.mapper.DeviceLoginApprovalMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import com.oriva.common.SseEventPublisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 零外层行锁独立 {@code REQUIRES_NEW} 审批失败尝试记录器 + 跨单号 Redis 阶梯冷却（1m -> 2m -> 5m -> 15m）失败熔断预算（§2.3 不变量 4）。
 */
@Service
public class ApprovalAttemptRecorder {

    public static final int DECISION_FAILURE_LIMIT = 3;
    public static final int FALLBACK_FAILURE_LIMIT = 5;
    public static final int GLOBAL_FAILURE_LIMIT = 8;

    private static final long[] COOLDOWN_STEPS_SECONDS = {60L, 120L, 300L, 900L};
    private static final Duration FAIL_WINDOW = Duration.ofMinutes(15);
    private static final Duration TIER_WINDOW = Duration.ofHours(1);

    private static final String FAIL_USER_PREFIX = "approval:fail:user:";
    private static final String FAIL_IP_PREFIX = "approval:fail:ip:";
    private static final String LOCK_USER_PREFIX = "approval:lock:user:";
    private static final String LOCK_IP_PREFIX = "approval:lock:ip:";
    private static final String TIER_USER_PREFIX = "approval:tier:user:";
    private static final String TIER_IP_PREFIX = "approval:tier:ip:";

    private static final RedisScript<Long> CHECK_COOLDOWN_SCRIPT = RedisScript.of("""
            local remaining = 0
            for i = 1, #KEYS, 2 do
                local ttl = redis.call('PTTL', KEYS[i + 1])
                if ttl < 0 and tonumber(redis.call('GET', KEYS[i]) or '0') >= tonumber(ARGV[1]) then
                    ttl = redis.call('PTTL', KEYS[i])
                end
                remaining = math.max(remaining, ttl >= 0 and math.max(1, math.ceil(ttl / 1000)) or 0)
            end
            return remaining
            """, Long.class);

    private static final RedisScript<Long> RECORD_FAIL_SCRIPT = RedisScript.of("""
            local remaining = 0
            for i = 2, #KEYS, 3 do
                local ttl = redis.call('PTTL', KEYS[i])
                if ttl >= 0 then
                    remaining = math.max(remaining, math.max(1, math.ceil(ttl / 1000)))
                end
            end
            if remaining > 0 then
                return remaining
            end
            for i = 1, #KEYS, 3 do
                local count = redis.call('INCR', KEYS[i])
                if count == 1 then
                    redis.call('EXPIRE', KEYS[i], ARGV[2])
                end
                if count >= tonumber(ARGV[1]) then
                    local tier = redis.call('INCR', KEYS[i + 2])
                    redis.call('EXPIRE', KEYS[i + 2], ARGV[3])
                    local cooldown = tonumber(ARGV[3 + math.max(1, math.min(tier, #ARGV - 3))])
                    redis.call('SET', KEYS[i + 1], cooldown, 'EX', cooldown)
                    redis.call('DEL', KEYS[i])
                    remaining = math.max(remaining, cooldown)
                end
            end
            return remaining
            """, Long.class);

    private static final RedisScript<Long> CLEAR_ON_SUCCESS_SCRIPT = RedisScript.of("""
            for i = 1, #KEYS, 3 do
                if redis.call('PTTL', KEYS[i + 1]) < 0 then
                    redis.call('DEL', KEYS[i], KEYS[i + 2])
                end
            end
            return 0
            """, Long.class);

    private final DeviceLoginApprovalMapper approvalMapper;
    private final StringRedisTemplate redis;
    private final SseEventPublisher sseEventPublisher;
    private final LongSupplier nanoTime;
    private final Map<String, LocalCounter> localCounters = new HashMap<>();

    @Value("${oriva.deployment.enabled:false}")
    private boolean deploymentEnabled;

    @Autowired
    public ApprovalAttemptRecorder(
            DeviceLoginApprovalMapper approvalMapper,
            @Autowired(required = false) StringRedisTemplate redis,
            @Autowired(required = false) SseEventPublisher sseEventPublisher) {
        this(approvalMapper, redis, sseEventPublisher, System::nanoTime);
    }

    ApprovalAttemptRecorder(DeviceLoginApprovalMapper approvalMapper, StringRedisTemplate redis,
                            SseEventPublisher sseEventPublisher, LongSupplier nanoTime) {
        this.approvalMapper = approvalMapper;
        this.redis = redis;
        this.sseEventPublisher = sseEventPublisher;
        this.nanoTime = nanoTime;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public AttemptFailureResult recordDecisionFailure(String requestId, Long approverDeviceId, String clientIp) {
        return recordFailure(requestId, approverDeviceId, clientIp, true);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public AttemptFailureResult recordFallbackFailure(String requestId, String clientIp) {
        return recordFailure(requestId, null, clientIp, false);
    }

    public boolean isGloballyRateLimited(Long userId, String clientIp) {
        return remainingCooldownSeconds(userId, clientIp) > 0L;
    }

    public long remainingCooldownSeconds(Long userId, String clientIp) {
        var keys = principalKeys(userId, clientIp, false);
        if (redis != null) {
            return executeLimiterScript(redis, CHECK_COOLDOWN_SCRIPT, keys, Integer.toString(GLOBAL_FAILURE_LIMIT));
        }
        requireLocalMode();
        synchronized (localCounters) {
            return localCooldown(keys, 2, discardExpiredCounters());
        }
    }

    public void clearCooldown(Long userId, String clientIp) {
        var keys = principalKeys(userId, clientIp, true);
        if (redis != null) {
            executeLimiterScript(redis, CLEAR_ON_SUCCESS_SCRIPT, keys);
            return;
        }
        requireLocalMode();
        synchronized (localCounters) {
            discardExpiredCounters();
            for (int i = 0; i < keys.size(); i += 3) {
                if (!localCounters.containsKey(keys.get(i + 1))) {
                    localCounters.remove(keys.get(i));
                    localCounters.remove(keys.get(i + 2));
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
        DeviceLoginApproval row = approvalMapper.findByRequestIdForUpdate(requestId);
        if (row == null || !"PENDING".equals(row.getStatus())
                || (row.getExpiresAt() != null && !row.getExpiresAt().isAfter(LocalDateTime.now()))) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        int updated = decisionPath
                ? approvalMapper.incrementDecisionAttemptsCas(row.getId())
                : approvalMapper.incrementFallbackAttemptsCas(row.getId());
        if (updated != 1) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }

        int nextAttempts = (decisionPath
                ? (row.getDecisionAttempts() == null ? 0 : row.getDecisionAttempts())
                : (row.getFallbackAttempts() == null ? 0 : row.getFallbackAttempts())) + 1;
        int threshold = decisionPath ? DECISION_FAILURE_LIMIT : FALLBACK_FAILURE_LIMIT;
        boolean deniedNow = nextAttempts >= threshold;

        long cooldownSeconds = incrementGlobalFailBudget(row.getUserId(), clientIp);
        boolean globalTripped = cooldownSeconds > 0L;
        if (globalTripped) {
            approvalMapper.expireAllPendingForUser(row.getUserId());
        }

        if (deniedNow && sseEventPublisher != null) {
            final Long userId = row.getUserId();
            final String reqId = row.getRequestId();
            final String resolvedAt = OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            runAfterCommit(() -> sseEventPublisher.publishApprovalResolved(
                    userId,
                    new SseEventPublisher.ApprovalResolvedPayload(reqId, "DENIED", approverDeviceId, resolvedAt)
            ));
        }

        return new AttemptFailureResult(deniedNow, globalTripped, cooldownSeconds);
    }

    private long incrementGlobalFailBudget(Long userId, String clientIp) {
        var keys = principalKeys(userId, clientIp, true);
        if (redis != null) {
            var args = new ArrayList<String>();
            args.add(Integer.toString(GLOBAL_FAILURE_LIMIT));
            args.add(Long.toString(FAIL_WINDOW.toSeconds()));
            args.add(Long.toString(TIER_WINDOW.toSeconds()));
            for (long cooldown : COOLDOWN_STEPS_SECONDS) {
                args.add(Long.toString(cooldown));
            }
            return executeLimiterScript(redis, RECORD_FAIL_SCRIPT, keys, args.toArray());
        }
        requireLocalMode();
        synchronized (localCounters) {
            long now = discardExpiredCounters();
            long remaining = localCooldown(keys, 3, now);
            if (remaining > 0) {
                return remaining;
            }
            for (int i = 0; i < keys.size(); i += 3) {
                String failKey = keys.get(i);
                if (incrementLocalCounter(failKey, now, FAIL_WINDOW, false) >= GLOBAL_FAILURE_LIMIT) {
                    int tier = incrementLocalCounter(keys.get(i + 2), now, TIER_WINDOW, true);
                    long cooldown = COOLDOWN_STEPS_SECONDS[Math.min(tier, COOLDOWN_STEPS_SECONDS.length) - 1];
                    localCounters.put(keys.get(i + 1), new LocalCounter(0, now + Duration.ofSeconds(cooldown).toNanos()));
                    localCounters.remove(failKey);
                    remaining = Math.max(remaining, cooldown);
                }
            }
            return remaining;
        }
    }

    private long discardExpiredCounters() {
        long now = nanoTime.getAsLong();
        localCounters.values().removeIf(counter -> now - counter.expiresAt() >= 0);
        return now;
    }

    private long localCooldown(List<String> keys, int stride, long now) {
        long remaining = 0;
        for (int i = 1; i < keys.size(); i += stride) {
            LocalCounter lock = localCounters.get(keys.get(i));
            if (lock != null) {
                remaining = Math.max(remaining, Math.ceilDiv(lock.expiresAt() - now, 1_000_000_000L));
            }
        }
        return remaining;
    }

    private int incrementLocalCounter(String key, long now, Duration window, boolean refreshExpiry) {
        LocalCounter previous = localCounters.get(key);
        int count = previous == null ? 1 : previous.count() + 1;
        long expiresAt = previous == null || refreshExpiry ? now + window.toNanos() : previous.expiresAt();
        localCounters.put(key, new LocalCounter(count, expiresAt));
        return count;
    }

    private record LocalCounter(int count, long expiresAt) {}

    private static List<String> principalKeys(Long userId, String clientIp, boolean includeTier) {
        var keys = new ArrayList<String>(6);
        if (userId != null) {
            keys.add(FAIL_USER_PREFIX + userId);
            keys.add(LOCK_USER_PREFIX + userId);
            if (includeTier) {
                keys.add(TIER_USER_PREFIX + userId);
            }
        }
        if (clientIp != null && !clientIp.isBlank()) {
            String ipHash = sha256(clientIp);
            keys.add(FAIL_IP_PREFIX + ipHash);
            keys.add(LOCK_IP_PREFIX + ipHash);
            if (includeTier) {
                keys.add(TIER_IP_PREFIX + ipHash);
            }
        }
        return keys;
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

    private static void runAfterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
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

    public record AttemptFailureResult(boolean deniedNow, boolean globalTripped, long cooldownSeconds) {
        public AttemptFailureResult(boolean deniedNow, boolean globalTripped) {
            this(deniedNow, globalTripped, globalTripped ? COOLDOWN_STEPS_SECONDS[0] : 0L);
        }
    }
}
