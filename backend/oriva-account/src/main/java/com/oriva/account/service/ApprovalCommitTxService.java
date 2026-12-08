package com.oriva.account.service;

import com.oriva.account.dto.ApprovalDecisionResult;
import com.oriva.account.entity.Device;
import com.oriva.account.entity.DeviceLoginApproval;
import com.oriva.account.mapper.DeviceLoginApprovalMapper;
import com.oriva.account.mapper.DeviceMapper;
import com.oriva.account.mapper.UserMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import com.oriva.common.SseEventPublisher;
import com.oriva.common.auth.UserContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

/**
 * 新设备登录审批阶段二事务提交服务（独立 Spring Bean，确保 {@code @Transactional} 经由 AOP 代理生效）。
 */
@Service
public class ApprovalCommitTxService {

    private final DeviceLoginApprovalMapper approvalMapper;
    private final UserMapper userMapper;
    private final DeviceMapper deviceMapper;
    private final VerificationCodeService verificationCodeService;
    private final SseEventPublisher sseEventPublisher;

    @Autowired
    public ApprovalCommitTxService(
            DeviceLoginApprovalMapper approvalMapper,
            UserMapper userMapper,
            DeviceMapper deviceMapper,
            VerificationCodeService verificationCodeService,
            @Autowired(required = false) SseEventPublisher sseEventPublisher) {
        this.approvalMapper = approvalMapper;
        this.userMapper = userMapper;
        this.deviceMapper = deviceMapper;
        this.verificationCodeService = verificationCodeService;
        this.sseEventPublisher = sseEventPublisher;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApprovalDecisionResult commitDecisionInStrictLockOrder(
            Long userId, Long approverDeviceId, String requestId, String resolvedStatus, String method) {
        userMapper.findByIdForUpdate(userId);
        DeviceLoginApproval locked = approvalMapper.findByRequestIdForUpdate(requestId);
        if (locked == null || !userId.equals(locked.getUserId())
                || !"PENDING".equals(locked.getStatus()) || isExpired(locked)) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        Device approverDevice = deviceMapper.findByIdForUpdate(approverDeviceId);
        if (approverDevice == null || !userId.equals(approverDevice.getUserId())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (Objects.equals(approverDevice.getDeviceUid(), locked.getDeviceUid())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "不能使用同一设备自我审批");
        }
        if (approvalMapper.resolvePendingCas(locked.getId(), resolvedStatus, approverDeviceId, method) != 1) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        LocalDateTime resolvedAt = LocalDateTime.now();
        String resolvedAtIso = formatIsoOffset(resolvedAt);
        if (sseEventPublisher != null) {
            final var payload = new SseEventPublisher.ApprovalResolvedPayload(
                    requestId, resolvedStatus, approverDeviceId, resolvedAtIso);
            runAfterCommit(() -> sseEventPublisher.publishApprovalResolved(userId, payload));
        }
        return new ApprovalDecisionResult(requestId, resolvedStatus, resolvedAtIso);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApprovalDecisionResult commitFallbackApprovalInTx(Long userId, String requestId, String code, String clientIp) {
        DeviceLoginApproval locked = approvalMapper.findByRequestIdForUpdate(requestId);
        if (locked == null || !userId.equals(locked.getUserId())
                || !constantTimeEquals(locked.getPendingTokenJti(), UserContext.tokenId())
                || !"PENDING".equals(locked.getStatus()) || isExpired(locked)) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        if (!verificationCodeService.verifyAndConsumeForApproval(requestId, code)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "验证码错误或已过期");
        }
        if (approvalMapper.resolvePendingCas(locked.getId(), "APPROVED", null, "ACCOUNT_OTP") != 1) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        String resolvedAtIso = formatIsoOffset(LocalDateTime.now());
        if (sseEventPublisher != null) {
            final var payload = new SseEventPublisher.ApprovalResolvedPayload(
                    requestId, "APPROVED", null, resolvedAtIso);
            runAfterCommit(() -> sseEventPublisher.publishApprovalResolved(userId, payload));
        }
        return new ApprovalDecisionResult(requestId, "APPROVED", resolvedAtIso);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApprovalDecisionResult commitAdminConsoleResolveInTx(String requestId, String resolvedStatus) {
        DeviceLoginApproval locked = approvalMapper.findByRequestIdForUpdate(requestId);
        if (locked == null || !"PENDING".equals(locked.getStatus()) || isExpired(locked)) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        if (approvalMapper.resolvePendingCas(locked.getId(), resolvedStatus, null, "ADMIN_CONSOLE") != 1) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        String resolvedAtIso = formatIsoOffset(LocalDateTime.now());
        if (sseEventPublisher != null) {
            final Long uid = locked.getUserId();
            final var payload = new SseEventPublisher.ApprovalResolvedPayload(
                    requestId, resolvedStatus, null, resolvedAtIso);
            runAfterCommit(() -> sseEventPublisher.publishApprovalResolved(uid, payload));
        }
        return new ApprovalDecisionResult(requestId, resolvedStatus, resolvedAtIso);
    }

    static boolean isExpired(DeviceLoginApproval row) {
        return row.getExpiresAt() != null && !row.getExpiresAt().isAfter(LocalDateTime.now());
    }

    static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    static String formatIsoOffset(LocalDateTime dt) {
        return dt.atZone(ZoneId.systemDefault()).toOffsetDateTime().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    static void runAfterCommit(Runnable task) {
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
}
