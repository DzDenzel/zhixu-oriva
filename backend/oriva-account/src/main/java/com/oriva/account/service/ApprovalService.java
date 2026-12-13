package com.oriva.account.service;

import com.oriva.account.dto.ApprovalDecisionRequest;
import com.oriva.account.dto.ApprovalDecisionResult;
import com.oriva.account.dto.ApprovalPollView;
import com.oriva.account.dto.AuthResponse;
import com.oriva.account.dto.FallbackSendResult;
import com.oriva.account.dto.FallbackVerifyRequest;
import com.oriva.account.dto.PendingApprovalView;
import com.oriva.account.entity.Device;
import com.oriva.account.entity.DeviceLoginApproval;
import com.oriva.account.entity.User;
import com.oriva.account.mapper.DeviceLoginApprovalMapper;
import com.oriva.account.mapper.DeviceMapper;
import com.oriva.account.mapper.UserMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ClientIpResolver;
import com.oriva.common.CoarseLocationResolver;
import com.oriva.common.ErrorCode;
import com.oriva.common.SseEventPublisher;
import com.oriva.common.auth.UserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 4b 新设备登录审批裁决、兜底、唯一认领（/claim）与 7 天审计清理服务（§2.3–2.5）。
 */
@Service
public class ApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);

    private final DeviceLoginApprovalMapper approvalMapper;
    private final UserMapper userMapper;
    private final DeviceMapper deviceMapper;
    private final AuthService authService;
    private final ApprovalAttemptRecorder attemptRecorder;
    private final VerificationCodeService verificationCodeService;
    private final ClientIpResolver clientIpResolver;
    private final SseEventPublisher sseEventPublisher;
    private final ApprovalCommitTxService commitTxService;

    @Value("${oriva.deployment.enabled:false}")
    private boolean deploymentEnabled;

    public ApprovalService(
            DeviceLoginApprovalMapper approvalMapper,
            UserMapper userMapper,
            DeviceMapper deviceMapper,
            AuthService authService,
            ApprovalAttemptRecorder attemptRecorder,
            VerificationCodeService verificationCodeService,
            ClientIpResolver clientIpResolver,
            SseEventPublisher sseEventPublisher) {
        this(approvalMapper, userMapper, deviceMapper, authService, attemptRecorder, verificationCodeService,
                clientIpResolver, sseEventPublisher,
                new ApprovalCommitTxService(approvalMapper, userMapper, deviceMapper, verificationCodeService, sseEventPublisher));
    }

    @Autowired
    public ApprovalService(
            DeviceLoginApprovalMapper approvalMapper,
            UserMapper userMapper,
            DeviceMapper deviceMapper,
            AuthService authService,
            ApprovalAttemptRecorder attemptRecorder,
            VerificationCodeService verificationCodeService,
            @Autowired(required = false) ClientIpResolver clientIpResolver,
            @Autowired(required = false) SseEventPublisher sseEventPublisher,
            ApprovalCommitTxService commitTxService) {
        this.approvalMapper = approvalMapper;
        this.userMapper = userMapper;
        this.deviceMapper = deviceMapper;
        this.authService = authService;
        this.attemptRecorder = attemptRecorder;
        this.verificationCodeService = verificationCodeService;
        this.clientIpResolver = clientIpResolver;
        this.sseEventPublisher = sseEventPublisher;
        this.commitTxService = commitTxService;
    }

    public List<PendingApprovalView> listPending(Long userId, Long approverDeviceId) {
        if (userId == null || approverDeviceId == null || !deviceMapper.existsOwnedDevice(userId, approverDeviceId)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        LocalDateTime now = LocalDateTime.now();
        List<DeviceLoginApproval> rows = approvalMapper.findPendingByUserId(userId);
        List<PendingApprovalView> result = new ArrayList<>();
        if (rows == null) {
            return result;
        }
        for (DeviceLoginApproval row : rows) {
            long expiresInSec = row.getExpiresAt() == null ? 0L
                    : Math.max(0L, Duration.between(now, row.getExpiresAt()).getSeconds());
            result.add(new PendingApprovalView(
                    row.getRequestId(),
                    row.getDeviceName(),
                    row.getPlatform(),
                    formatIsoOffset(row.getCreatedAt() != null ? row.getCreatedAt() : now),
                    CoarseLocationResolver.maskIpForDisplay(row.getLoginIp()),
                    row.getCoarseLocation(),
                    null,
                    row.getDecisionNonce(),
                    formatIsoOffset(row.getExpiresAt() != null ? row.getExpiresAt() : now),
                    expiresInSec
            ));
        }
        return result;
    }

    /**
     * 受信任设备裁决（非事务外层编排：阶段一零锁比对 -> 失败 REQUIRES_NEW 计次 / 成功阶段二单向锁序落盘，绝不写 devices 或发 JWT）。
     */
    public ApprovalDecisionResult submitDecision(Long userId, Long approverDeviceId, String requestId, ApprovalDecisionRequest req) {
        if (userId == null || approverDeviceId == null || !deviceMapper.existsOwnedDevice(userId, approverDeviceId)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        String clientIp = clientIpResolver != null ? clientIpResolver.resolveCurrentIp() : null;
        enforceGlobalApprovalRateLimit(userId, clientIp);

        // 阶段一：无任何数据库排他行锁只读预检与秘密比对
        DeviceLoginApproval snapshot = approvalMapper.findByRequestId(requestId);
        if (snapshot == null || !userId.equals(snapshot.getUserId())
                || !"PENDING".equals(snapshot.getStatus()) || isExpired(snapshot)) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        Device approverSnapshot = deviceMapper.findById(approverDeviceId);
        if (approverSnapshot == null || !userId.equals(approverSnapshot.getUserId())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (Objects.equals(approverSnapshot.getDeviceUid(), snapshot.getDeviceUid())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "不能使用同一设备自我审批");
        }

        boolean nonceMatched = constantTimeEquals(snapshot.getDecisionNonce(), req.getDecisionNonce());
        boolean codeMatched = "DENY".equals(req.getDecision())
                || (req.getVerificationCode() != null && constantTimeEquals(
                        snapshot.getVerificationCodeHash(),
                        AuthService.hashVerificationCode(requestId, req.getVerificationCode().trim())));
        if (!nonceMatched || !codeMatched) {
            var fail = attemptRecorder.recordDecisionFailure(requestId, approverDeviceId, clientIp);
            if (fail.globalTripped()) {
                throwApprovalRateLimited(fail.cooldownSeconds());
            }
            if (fail.deniedNow()) {
                throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
            }
            throw new BusinessException(ErrorCode.INVALID_PARAM, "安全核对码或审批凭据不正确");
        }

        // 阶段二：通过独立 Spring Bean 开启短事务，严格按全局单向锁序 users FOR UPDATE -> device_login_approvals FOR UPDATE -> devices FOR UPDATE
        String resolvedStatus = "APPROVE".equals(req.getDecision()) ? "APPROVED" : "DENIED";
        ApprovalDecisionResult result = commitTxService.commitDecisionInStrictLockOrder(
                userId, approverDeviceId, requestId, resolvedStatus, "TRUSTED_DEVICE");
        if ("APPROVED".equals(resolvedStatus)) {
            clearCooldownBestEffort(userId, clientIp);
        }
        return result;
    }

    public ApprovalDecisionResult commitDecisionInStrictLockOrder(
            Long userId, Long approverDeviceId, String requestId, String resolvedStatus, String method) {
        return commitTxService.commitDecisionInStrictLockOrder(userId, approverDeviceId, requestId, resolvedStatus, method);
    }

    public ApprovalPollView pollStatus(Long userId, String pendingApr, String requestId) {
        if (userId == null || pendingApr == null || !pendingApr.equals(requestId)) {
            throw new BusinessException(ErrorCode.APPROVAL_REQUIRED);
        }
        DeviceLoginApproval row = approvalMapper.findByRequestId(requestId);
        if (row == null || !userId.equals(row.getUserId())
                || !constantTimeEquals(row.getPendingTokenJti(), UserContext.tokenId())) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        String effectiveStatus = row.getStatus();
        if (("PENDING".equals(effectiveStatus) || "APPROVED".equals(effectiveStatus)) && isExpired(row)) {
            effectiveStatus = "EXPIRED";
        }
        int onlineCount = authService.countOnlineTrustedDevices(userId, LocalDateTime.now());
        return new ApprovalPollView(
                row.getRequestId(),
                effectiveStatus,
                row.getExpiresAt() == null ? null : formatIsoOffset(row.getExpiresAt()),
                onlineCount
        );
    }

    public FallbackSendResult sendFallbackCode(Long userId, String pendingApr, String requestId, String method) {
        if (userId == null || pendingApr == null || !pendingApr.equals(requestId)) {
            throw new BusinessException(ErrorCode.APPROVAL_REQUIRED);
        }
        if (!"ACCOUNT_OTP".equals(method) || deploymentEnabled || !verificationCodeService.isApprovalOtpDeliveryConfigured()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "当前实例未配置验证码投递通道");
        }
        DeviceLoginApproval row = approvalMapper.findByRequestId(requestId);
        if (row == null || !userId.equals(row.getUserId())
                || !constantTimeEquals(row.getPendingTokenJti(), UserContext.tokenId())
                || !"PENDING".equals(row.getStatus()) || isExpired(row)) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        User user = userMapper.findById(userId);
        if (user == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        String boundContact = hasText(user.getEmail()) ? user.getEmail().trim()
                : (hasText(user.getPhone()) ? user.getPhone().trim() : null);
        if (boundContact == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "账号未绑定可用于兜底验证的联系方式");
        }
        verificationCodeService.issueForApproval(userId, requestId, boundContact);
        String masked = AuthService.maskAccount(user.getEmail(), user.getPhone());
        return new FallbackSendResult(masked, 60);
    }

    /**
     * ACCOUNT_OTP 兜底核验（非事务外层编排 -> 阶段一无锁比对 -> 阶段二单表锁 device_login_approvals FOR UPDATE）。
     */
    public ApprovalDecisionResult verifyFallbackCode(Long userId, String pendingApr, String requestId, FallbackVerifyRequest req) {
        if (userId == null || pendingApr == null || !pendingApr.equals(requestId)) {
            throw new BusinessException(ErrorCode.APPROVAL_REQUIRED);
        }
        if (!"ACCOUNT_OTP".equals(req.getMethod()) || deploymentEnabled
                || !verificationCodeService.isApprovalOtpDeliveryConfigured()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "当前实例未配置验证码投递通道");
        }
        String clientIp = clientIpResolver != null ? clientIpResolver.resolveCurrentIp() : null;
        enforceGlobalApprovalRateLimit(userId, clientIp);

        DeviceLoginApproval snapshot = approvalMapper.findByRequestId(requestId);
        if (snapshot == null || !userId.equals(snapshot.getUserId())
                || !constantTimeEquals(snapshot.getPendingTokenJti(), UserContext.tokenId())
                || !"PENDING".equals(snapshot.getStatus()) || isExpired(snapshot)) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        if (!verificationCodeService.matchesForApproval(requestId, req.getCode())) {
            var fail = attemptRecorder.recordFallbackFailure(requestId, clientIp);
            if (fail.globalTripped()) {
                throwApprovalRateLimited(fail.cooldownSeconds());
            }
            if (fail.deniedNow()) {
                throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
            }
            throw new BusinessException(ErrorCode.INVALID_PARAM, "验证码错误或已过期");
        }

        ApprovalDecisionResult result = commitTxService.commitFallbackApprovalInTx(userId, requestId, req.getCode(), clientIp);
        clearCooldownBestEffort(userId, clientIp);
        return result;
    }

    public ApprovalDecisionResult commitFallbackApprovalInTx(Long userId, String requestId, String code, String clientIp) {
        return commitTxService.commitFallbackApprovalInTx(userId, requestId, code, clientIp);
    }

    /**
     * 宿主机容器内环 ADMIN_CONSOLE 放行/拒绝（阶段一无锁核对 -> 失败 REQUIRES_NEW -> 阶段二单表锁 CAS）。
     */
    public ApprovalDecisionResult resolveByAdminConsole(String requestId, String decision, String verificationCode) {
        DeviceLoginApproval snapshot = approvalMapper.findByRequestId(requestId);
        if (snapshot == null || !"PENDING".equals(snapshot.getStatus()) || isExpired(snapshot)) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        enforceGlobalApprovalRateLimit(snapshot.getUserId(), null);
        if (verificationCode == null || !constantTimeEquals(
                snapshot.getVerificationCodeHash(),
                AuthService.hashVerificationCode(requestId, verificationCode))) {
            var fail = attemptRecorder.recordFallbackFailure(requestId, null);
            if (fail.globalTripped()) {
                throwApprovalRateLimited(fail.cooldownSeconds());
            }
            if (fail.deniedNow()) {
                throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
            }
            throw new BusinessException(ErrorCode.INVALID_PARAM, "核对码不匹配");
        }
        String resolvedStatus = "APPROVE".equals(decision) ? "APPROVED" : "DENIED";
        ApprovalDecisionResult result = commitTxService.commitAdminConsoleResolveInTx(requestId, resolvedStatus);
        if ("APPROVED".equals(resolvedStatus)) {
            clearCooldownBestEffort(snapshot.getUserId(), null);
        }
        return result;
    }

    public ApprovalDecisionResult commitAdminConsoleResolveInTx(String requestId, String resolvedStatus) {
        return commitTxService.commitAdminConsoleResolveInTx(requestId, resolvedStatus);
    }

    /**
     * 唯一设备入表与正式 scope="full" JWT 签发闸口（严格单次消费，单向锁序 users -> device_login_approvals -> devices）。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AuthResponse claim(Long userId, String pendingApr, String pendingJti, String requestId) {
        if (userId == null || pendingApr == null || !pendingApr.equals(requestId) || pendingJti == null) {
            throw new BusinessException(ErrorCode.APPROVAL_REQUIRED);
        }
        userMapper.findByIdForUpdate(userId);
        DeviceLoginApproval row = approvalMapper.findByRequestIdForUpdate(requestId);
        if (row == null || !userId.equals(row.getUserId()) || !requestId.equals(row.getRequestId())
                || !constantTimeEquals(row.getPendingTokenJti(), pendingJti)) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        if (!"APPROVED".equals(row.getStatus()) || isExpired(row)) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }

        AuthService.BindDeviceResult bound = authService.bindDeviceForClaim(
                row.getDeviceUid(),
                row.getDeviceName(),
                row.getPlatform(),
                userId,
                row.getDevicePublicKey(),
                row.getLoginIp(),
                row.getCoarseLocation(),
                row.getApproverDeviceId()
        );
        userMapper.claimInitialDevice(userId);
        if (approvalMapper.claimApprovedCas(row.getId(), bound.device().getId()) != 1) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        if ("ADMIN_CONSOLE".equals(row.getApprovalMethod())) {
            deviceMapper.clearPrimary(userId);
            if (deviceMapper.setPrimary(bound.device().getId(), userId) != 1) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备归属状态已变更，请重试");
            }
            bound.device().setIsPrimary(true);
        }
        if (sseEventPublisher != null) {
            final Long deviceId = bound.device().getId();
            runAfterCommit(() -> sseEventPublisher.publishSyncNudge(userId, deviceId, List.of("devices")));
        }
        return authService.buildAuth(bound.device(), bound.transferredGuestUserId());
    }

    @Scheduled(cron = "0 15 3 * * *")
    public void cleanupExpiredApprovals() {
        approvalMapper.cleanupExpiredOlderThan7Days();
    }

    private void clearCooldownBestEffort(Long userId, String clientIp) {
        try {
            attemptRecorder.clearCooldown(userId, clientIp);
        } catch (RuntimeException ex) {
            log.warn("Post-commit approval cooldown clear failed for userId={}: {}", userId, ex.getMessage());
        }
    }

    private void enforceGlobalApprovalRateLimit(Long userId, String clientIp) {
        long waitSec = attemptRecorder.remainingCooldownSeconds(userId, clientIp);
        if (waitSec > 0L) {
            throwApprovalRateLimited(waitSec);
        }
    }

    private static void throwApprovalRateLimited(long waitSec) {
        long effectiveWait = waitSec > 0L ? waitSec : 60L;
        throw new BusinessException(
                ErrorCode.TOO_MANY_REQUESTS,
                ApprovalAttemptRecorder.formatCooldownMessage(effectiveWait));
    }

    private static boolean isExpired(DeviceLoginApproval row) {
        return ApprovalCommitTxService.isExpired(row);
    }

    private static boolean constantTimeEquals(String a, String b) {
        return ApprovalCommitTxService.constantTimeEquals(a, b);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String formatIsoOffset(LocalDateTime dt) {
        return ApprovalCommitTxService.formatIsoOffset(dt);
    }

    private static void runAfterCommit(Runnable task) {
        ApprovalCommitTxService.runAfterCommit(task);
    }
}
