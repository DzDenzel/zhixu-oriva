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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 4b 新设备登录审批裁决、兜底、唯一认领（/claim）与 7 天审计清理服务（§2.3–2.5）。
 */
@Service
public class ApprovalService {

    private final DeviceLoginApprovalMapper approvalMapper;
    private final UserMapper userMapper;
    private final DeviceMapper deviceMapper;
    private final AuthService authService;
    private final ApprovalAttemptRecorder attemptRecorder;
    private final VerificationCodeService verificationCodeService;
    private final ClientIpResolver clientIpResolver;
    private final SseEventPublisher sseEventPublisher;

    @Value("${oriva.deployment.enabled:false}")
    private boolean deploymentEnabled;

    @Autowired
    public ApprovalService(
            DeviceLoginApprovalMapper approvalMapper,
            UserMapper userMapper,
            DeviceMapper deviceMapper,
            AuthService authService,
            ApprovalAttemptRecorder attemptRecorder,
            VerificationCodeService verificationCodeService,
            @Autowired(required = false) ClientIpResolver clientIpResolver,
            @Autowired(required = false) SseEventPublisher sseEventPublisher) {
        this.approvalMapper = approvalMapper;
        this.userMapper = userMapper;
        this.deviceMapper = deviceMapper;
        this.authService = authService;
        this.attemptRecorder = attemptRecorder;
        this.verificationCodeService = verificationCodeService;
        this.clientIpResolver = clientIpResolver;
        this.sseEventPublisher = sseEventPublisher;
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
        if (attemptRecorder.isGloballyRateLimited(userId, clientIp)) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS);
        }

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
                throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "验证失败次数过多，请 15 分钟后再试");
            }
            if (fail.deniedNow()) {
                throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
            }
            throw new BusinessException(ErrorCode.INVALID_PARAM, "安全核对码或审批凭据不正确");
        }

        // 阶段二：短事务严格按全局单向锁序 users FOR UPDATE -> device_login_approvals FOR UPDATE -> devices FOR UPDATE
        String resolvedStatus = "APPROVE".equals(req.getDecision()) ? "APPROVED" : "DENIED";
        return commitDecisionInStrictLockOrder(userId, approverDeviceId, requestId, resolvedStatus, "TRUSTED_DEVICE");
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
        if (attemptRecorder.isGloballyRateLimited(userId, clientIp)) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS);
        }

        DeviceLoginApproval snapshot = approvalMapper.findByRequestId(requestId);
        if (snapshot == null || !userId.equals(snapshot.getUserId())
                || !constantTimeEquals(snapshot.getPendingTokenJti(), UserContext.tokenId())
                || !"PENDING".equals(snapshot.getStatus()) || isExpired(snapshot)) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        if (!verificationCodeService.matchesForApproval(requestId, req.getCode())) {
            var fail = attemptRecorder.recordFallbackFailure(requestId, clientIp);
            if (fail.globalTripped()) {
                throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "验证失败次数过多，请 15 分钟后再试");
            }
            if (fail.deniedNow()) {
                throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
            }
            throw new BusinessException(ErrorCode.INVALID_PARAM, "验证码错误或已过期");
        }

        return commitFallbackApprovalInTx(userId, requestId, req.getCode(), clientIp);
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

    /**
     * 宿主机容器内环 ADMIN_CONSOLE 放行/拒绝（阶段一无锁核对 -> 失败 REQUIRES_NEW -> 阶段二单表锁 CAS）。
     */
    public ApprovalDecisionResult resolveByAdminConsole(String requestId, String decision, String verificationCode) {
        DeviceLoginApproval snapshot = approvalMapper.findByRequestId(requestId);
        if (snapshot == null || !"PENDING".equals(snapshot.getStatus()) || isExpired(snapshot)) {
            throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
        }
        if (attemptRecorder.isGloballyRateLimited(snapshot.getUserId(), null)) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS);
        }
        if (verificationCode == null || !constantTimeEquals(
                snapshot.getVerificationCodeHash(),
                AuthService.hashVerificationCode(requestId, verificationCode))) {
            var fail = attemptRecorder.recordFallbackFailure(requestId, null);
            if (fail.globalTripped()) {
                throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS);
            }
            if (fail.deniedNow()) {
                throw new BusinessException(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED);
            }
            throw new BusinessException(ErrorCode.INVALID_PARAM, "核对码不匹配");
        }
        String resolvedStatus = "APPROVE".equals(decision) ? "APPROVED" : "DENIED";
        return commitAdminConsoleResolveInTx(requestId, resolvedStatus);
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

    private static boolean isExpired(DeviceLoginApproval row) {
        return row.getExpiresAt() != null && !row.getExpiresAt().isAfter(LocalDateTime.now());
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String formatIsoOffset(LocalDateTime dt) {
        return dt.atZone(ZoneId.systemDefault()).toOffsetDateTime().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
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
}
