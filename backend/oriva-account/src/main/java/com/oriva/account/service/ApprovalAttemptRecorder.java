package com.oriva.account.service;

import com.oriva.account.entity.DeviceLoginApproval;
import com.oriva.account.mapper.DeviceLoginApprovalMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import com.oriva.common.SseEventPublisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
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
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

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

    private final DeviceLoginApprovalMapper approvalMapper;
    private final StringRedisTemplate redis;
    private final SseEventPublisher sseEventPublisher;

    @Autowired
    public ApprovalAttemptRecorder(
            DeviceLoginApprovalMapper approvalMapper,
            @Autowired(required = false) StringRedisTemplate redis,
            @Autowired(required = false) SseEventPublisher sseEventPublisher) {
        this.approvalMapper = approvalMapper;
        this.redis = redis;
        this.sseEventPublisher = sseEventPublisher;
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
        if (redis == null || userId == null) {
            return 0L;
        }
        long maxWait = 0L;
        try {
            maxWait = Math.max(maxWait, checkPrincipalCooldown(FAIL_USER_PREFIX + userId, LOCK_USER_PREFIX + userId));
            if (clientIp != null && !clientIp.isBlank()) {
                String ipHash = sha256(clientIp);
                maxWait = Math.max(maxWait, checkPrincipalCooldown(FAIL_IP_PREFIX + ipHash, LOCK_IP_PREFIX + ipHash));
            }
        } catch (Exception ignored) {
        }
        return maxWait;
    }

    public void clearCooldown(Long userId, String clientIp) {
        if (redis == null) {
            return;
        }
        try {
            List<String> keys = new ArrayList<>(6);
            if (userId != null) {
                keys.add(FAIL_USER_PREFIX + userId);
                keys.add(LOCK_USER_PREFIX + userId);
                keys.add(TIER_USER_PREFIX + userId);
            }
            if (clientIp != null && !clientIp.isBlank()) {
                String ipHash = sha256(clientIp);
                keys.add(FAIL_IP_PREFIX + ipHash);
                keys.add(LOCK_IP_PREFIX + ipHash);
                keys.add(TIER_IP_PREFIX + ipHash);
            }
            if (!keys.isEmpty()) {
                redis.delete(keys);
            }
        } catch (Exception ignored) {
        }
    }

    public static String formatCooldownMessage(long waitSec) {
        if (waitSec >= 60L) {
            return "审批尝试过于频繁，请 " + ((waitSec + 59L) / 60L) + " 分钟后重试";
        }
        return "审批尝试过于频繁，请 " + Math.max(1L, waitSec) + " 秒后重试";
    }

    private long checkPrincipalCooldown(String failKey, String lockKey) {
        Long lockTtl = redis.getExpire(lockKey, TimeUnit.SECONDS);
        if (lockTtl != null && lockTtl > 0L) {
            return lockTtl;
        }
        String count = redis.opsForValue().get(failKey);
        if (count != null && Long.parseLong(count) >= GLOBAL_FAILURE_LIMIT) {
            Long failTtl = redis.getExpire(failKey, TimeUnit.SECONDS);
            return (failTtl != null && failTtl > 0L) ? failTtl : COOLDOWN_STEPS_SECONDS[0];
        }
        return 0L;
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
        if (redis == null || userId == null) {
            return 0L;
        }
        long maxCooldown = 0L;
        try {
            maxCooldown = Math.max(maxCooldown, recordPrincipalFailure(
                    FAIL_USER_PREFIX + userId, LOCK_USER_PREFIX + userId, TIER_USER_PREFIX + userId));
            if (clientIp != null && !clientIp.isBlank()) {
                String ipHash = sha256(clientIp);
                maxCooldown = Math.max(maxCooldown, recordPrincipalFailure(
                        FAIL_IP_PREFIX + ipHash, LOCK_IP_PREFIX + ipHash, TIER_IP_PREFIX + ipHash));
            }
        } catch (Exception ignored) {
        }
        return maxCooldown;
    }

    private long recordPrincipalFailure(String failKey, String lockKey, String tierKey) {
        Long val = redis.opsForValue().increment(failKey);
        if (val != null && val == 1L) {
            redis.expire(failKey, FAIL_WINDOW);
        }
        if (val != null && val >= GLOBAL_FAILURE_LIMIT) {
            Long tier = redis.opsForValue().increment(tierKey);
            if (tier != null) {
                redis.expire(tierKey, TIER_WINDOW);
            }
            long effectiveTier = (tier != null && tier > 0L) ? tier : 1L;
            int idx = (int) Math.min(effectiveTier, COOLDOWN_STEPS_SECONDS.length) - 1;
            long cooldownSec = COOLDOWN_STEPS_SECONDS[idx];
            redis.opsForValue().set(lockKey, String.valueOf(cooldownSec), Duration.ofSeconds(cooldownSec));
            redis.delete(failKey);
            return cooldownSec;
        }
        return 0L;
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
