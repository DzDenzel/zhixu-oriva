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
import java.util.HexFormat;

/**
 * 零外层行锁独立 {@code REQUIRES_NEW} 审批失败尝试记录器 + 跨单号 Redis 15 分钟失败熔断预算（§2.3 不变量 4）。
 */
@Service
public class ApprovalAttemptRecorder {

    public static final int DECISION_FAILURE_LIMIT = 3;
    public static final int FALLBACK_FAILURE_LIMIT = 5;
    public static final int GLOBAL_FAILURE_LIMIT = 8;

    private static final String FAIL_USER_PREFIX = "approval:fail:user:";
    private static final String FAIL_IP_PREFIX = "approval:fail:ip:";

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
        if (redis == null || userId == null) {
            return false;
        }
        try {
            String uCount = redis.opsForValue().get(FAIL_USER_PREFIX + userId);
            if (uCount != null && Long.parseLong(uCount) >= GLOBAL_FAILURE_LIMIT) {
                return true;
            }
            if (clientIp != null && !clientIp.isBlank()) {
                String ipCount = redis.opsForValue().get(FAIL_IP_PREFIX + sha256(clientIp));
                if (ipCount != null && Long.parseLong(ipCount) >= GLOBAL_FAILURE_LIMIT) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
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

        boolean globalTripped = incrementGlobalFailBudget(row.getUserId(), clientIp);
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

        return new AttemptFailureResult(deniedNow, globalTripped);
    }

    private boolean incrementGlobalFailBudget(Long userId, String clientIp) {
        if (redis == null || userId == null) {
            return false;
        }
        boolean tripped = false;
        try {
            String uKey = FAIL_USER_PREFIX + userId;
            Long uVal = redis.opsForValue().increment(uKey);
            if (uVal != null && uVal == 1L) {
                redis.expire(uKey, Duration.ofMinutes(15));
            }
            if (uVal != null && uVal >= GLOBAL_FAILURE_LIMIT) {
                tripped = true;
            }
            if (clientIp != null && !clientIp.isBlank()) {
                String ipKey = FAIL_IP_PREFIX + sha256(clientIp);
                Long ipVal = redis.opsForValue().increment(ipKey);
                if (ipVal != null && ipVal == 1L) {
                    redis.expire(ipKey, Duration.ofMinutes(15));
                }
                if (ipVal != null && ipVal >= GLOBAL_FAILURE_LIMIT) {
                    tripped = true;
                }
            }
        } catch (Exception ignored) {
        }
        return tripped;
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

    public record AttemptFailureResult(boolean deniedNow, boolean globalTripped) {
    }
}
