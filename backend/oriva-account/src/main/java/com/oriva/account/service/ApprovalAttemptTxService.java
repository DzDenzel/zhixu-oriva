package com.oriva.account.service;

import com.oriva.account.entity.DeviceLoginApproval;
import com.oriva.account.mapper.DeviceLoginApprovalMapper;
import com.oriva.account.mapper.UserMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import com.oriva.common.SseEventPublisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 审批失败计次与跨单号熔断过期短事务组件（独立 Spring Bean，确保 {@code REQUIRES_NEW} 经由 AOP 代理严格生效，
 * 且将 SQL 尝试计次事务、无事务 Redis 全局预算与单向锁序 {@code users -> device_login_approvals} 全量过期彻底解耦）。
 */
@Service
public class ApprovalAttemptTxService {

    private final DeviceLoginApprovalMapper approvalMapper;
    private final UserMapper userMapper;
    private final SseEventPublisher sseEventPublisher;

    @Autowired
    public ApprovalAttemptTxService(
            DeviceLoginApprovalMapper approvalMapper,
            @Autowired(required = false) UserMapper userMapper,
            @Autowired(required = false) SseEventPublisher sseEventPublisher) {
        this.approvalMapper = approvalMapper;
        this.userMapper = userMapper;
        this.sseEventPublisher = sseEventPublisher;
    }

    /**
     * 阶段 1：仅锁定当前单条 {@code request_id} 并原子递增尝试次数，零 Redis I/O、零跨行批量更新，立即提交。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public SqlAttemptOutcome recordSqlAttemptInNewTx(String requestId, Long approverDeviceId, boolean decisionPath) {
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
        int threshold = decisionPath
                ? ApprovalAttemptRecorder.DECISION_FAILURE_LIMIT
                : ApprovalAttemptRecorder.FALLBACK_FAILURE_LIMIT;
        boolean deniedNow = nextAttempts >= threshold;

        if (deniedNow && sseEventPublisher != null) {
            final Long userId = row.getUserId();
            final String reqId = row.getRequestId();
            final String resolvedAt = OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            ApprovalCommitTxService.runAfterCommit(() -> sseEventPublisher.publishApprovalResolved(
                    userId,
                    new SseEventPublisher.ApprovalResolvedPayload(reqId, "DENIED", approverDeviceId, resolvedAt)
            ));
        }

        return new SqlAttemptOutcome(row.getUserId(), deniedNow);
    }

    /**
     * 阶段 3（仅当全局熔断触发时执行）：开启全新独立短事务，严格遵循全局单向锁序
     * {@code users FOR UPDATE -> device_login_approvals}，彻底消除多单并发失败触发全量过期时的 AB-BA 死锁。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void expireAllPendingForUserInCanonicalOrder(Long userId) {
        if (userId == null) {
            return;
        }
        if (userMapper != null) {
            userMapper.findByIdForUpdate(userId);
        }
        approvalMapper.expireAllPendingForUser(userId);
    }

    public record SqlAttemptOutcome(Long userId, boolean deniedNow) {}
}
