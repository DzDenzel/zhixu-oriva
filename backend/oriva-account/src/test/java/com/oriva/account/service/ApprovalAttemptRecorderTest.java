package com.oriva.account.service;

import com.oriva.account.dto.ApprovalDecisionRequest;
import com.oriva.account.dto.ApprovalDecisionResult;
import com.oriva.account.dto.FallbackVerifyRequest;
import com.oriva.account.dto.LoginRequest;
import com.oriva.account.entity.Device;
import com.oriva.account.entity.DeviceLoginApproval;
import com.oriva.account.entity.User;
import com.oriva.account.mapper.DeviceLoginApprovalMapper;
import com.oriva.account.mapper.DeviceMapper;
import com.oriva.account.mapper.MergeMapper;
import com.oriva.account.mapper.UserMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ClientIpResolver;
import com.oriva.common.ErrorCode;
import com.oriva.common.SseEventPublisher;
import com.oriva.common.auth.JwtUtil;
import com.oriva.common.auth.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ApprovalAttemptRecorder 与 ApprovalService 阶梯冷却（1m -> 2m -> 5m -> 15m）单元测试。
 */
@ExtendWith(MockitoExtension.class)
class ApprovalAttemptRecorderTest {

    @Mock
    private DeviceLoginApprovalMapper approvalMapper;
    @Mock
    private StringRedisTemplate redis;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private SseEventPublisher sseEventPublisher;

    private Map<String, String> store;
    private Map<String, Long> ttlSeconds;
    private ApprovalAttemptRecorder recorder;

    @BeforeEach
    void setUp() {
        store = new ConcurrentHashMap<>();
        ttlSeconds = new ConcurrentHashMap<>();

        lenient().when(redis.opsForValue()).thenReturn(valueOps);
        lenient().when(valueOps.increment(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            long next = Long.parseLong(store.getOrDefault(key, "0")) + 1L;
            store.put(key, String.valueOf(next));
            return next;
        });
        lenient().when(valueOps.get(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0)));
        lenient().doAnswer(inv -> {
            String key = inv.getArgument(0);
            String val = inv.getArgument(1);
            Duration dur = inv.getArgument(2);
            store.put(key, val);
            ttlSeconds.put(key, dur.toSeconds());
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));
        lenient().when(redis.expire(anyString(), any(Duration.class))).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            Duration dur = inv.getArgument(1);
            if (store.containsKey(key)) {
                ttlSeconds.put(key, dur.toSeconds());
                return Boolean.TRUE;
            }
            return Boolean.FALSE;
        });
        lenient().when(redis.getExpire(anyString(), eq(TimeUnit.SECONDS))).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            return ttlSeconds.getOrDefault(key, -2L);
        });
        lenient().when(redis.delete(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            boolean existed = store.remove(key) != null;
            ttlSeconds.remove(key);
            return existed;
        });
        lenient().when(redis.delete(anyCollection())).thenAnswer(inv -> {
            long removed = 0L;
            for (String key : (Collection<String>) inv.getArgument(0)) {
                if (store.remove(key) != null) removed++;
                ttlSeconds.remove(key);
            }
            return removed;
        });

        recorder = new ApprovalAttemptRecorder(approvalMapper, redis, sseEventPublisher);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void steppedCooldownEscalatesAndClearsBackToFirstStep() {
        Long userId = 101L;
        String reqId = "apr_step_test";
        String clientIp = "203.0.113.55";

        DeviceLoginApproval row = new DeviceLoginApproval();
        row.setId(1L);
        row.setRequestId(reqId);
        row.setUserId(userId);
        row.setStatus("PENDING");
        row.setDecisionAttempts(0);
        row.setFallbackAttempts(0);
        row.setExpiresAt(LocalDateTime.now().plusMinutes(5));

        when(approvalMapper.findByRequestIdForUpdate(reqId)).thenReturn(row);
        when(approvalMapper.incrementDecisionAttemptsCas(1L)).thenReturn(1);

        long[] expectedSteps = {60L, 120L, 300L, 900L, 900L};
        for (long expectedCooldown : expectedSteps) {
            for (int i = 1; i < ApprovalAttemptRecorder.GLOBAL_FAILURE_LIMIT; i++) {
                var res = recorder.recordDecisionFailure(reqId, 202L, clientIp);
                assertThat(res.globalTripped()).isFalse();
                assertThat(res.cooldownSeconds()).isZero();
            }
            var tripped = recorder.recordDecisionFailure(reqId, 202L, clientIp);
            assertThat(tripped.globalTripped()).isTrue();
            assertThat(tripped.cooldownSeconds()).isEqualTo(expectedCooldown);
            assertThat(recorder.isGloballyRateLimited(userId, clientIp)).isTrue();
            assertThat(recorder.remainingCooldownSeconds(userId, clientIp)).isEqualTo(expectedCooldown);

            // Fail counter was deleted so next round starts cleanly after lock expires
            assertThat(store).doesNotContainKey("approval:fail:user:" + userId);

            // Simulate lock expiry
            store.entrySet().removeIf(e -> e.getKey().startsWith("approval:lock:"));
            ttlSeconds.entrySet().removeIf(e -> e.getKey().startsWith("approval:lock:"));
            assertThat(recorder.isGloballyRateLimited(userId, clientIp)).isFalse();
        }

        // Clear cooldown resets tier back to 60s
        recorder.clearCooldown(userId, clientIp);
        for (int i = 1; i < ApprovalAttemptRecorder.GLOBAL_FAILURE_LIMIT; i++) {
            assertThat(recorder.recordDecisionFailure(reqId, 202L, clientIp).globalTripped()).isFalse();
        }
        var resetTrip = recorder.recordDecisionFailure(reqId, 202L, clientIp);
        assertThat(resetTrip.globalTripped()).isTrue();
        assertThat(resetTrip.cooldownSeconds()).isEqualTo(60L);
    }

    @Test
    void formatCooldownMessageAndBackwardCompatibleResultConstructorWork() {
        assertThat(ApprovalAttemptRecorder.formatCooldownMessage(900)).isEqualTo("审批尝试过于频繁，请 15 分钟后重试");
        assertThat(ApprovalAttemptRecorder.formatCooldownMessage(300)).isEqualTo("审批尝试过于频繁，请 5 分钟后重试");
        assertThat(ApprovalAttemptRecorder.formatCooldownMessage(120)).isEqualTo("审批尝试过于频繁，请 2 分钟后重试");
        assertThat(ApprovalAttemptRecorder.formatCooldownMessage(60)).isEqualTo("审批尝试过于频繁，请 1 分钟后重试");
        assertThat(ApprovalAttemptRecorder.formatCooldownMessage(45)).isEqualTo("审批尝试过于频繁，请 45 秒后重试");
        assertThat(ApprovalAttemptRecorder.formatCooldownMessage(0)).isEqualTo("审批尝试过于频繁，请 1 秒后重试");

        var legacyTripped = new ApprovalAttemptRecorder.AttemptFailureResult(true, true);
        assertThat(legacyTripped.cooldownSeconds()).isEqualTo(60L);
        var legacyNormal = new ApprovalAttemptRecorder.AttemptFailureResult(false, false);
        assertThat(legacyNormal.cooldownSeconds()).isZero();
    }

    @Test
    void approvalServiceUsesDynamicCooldownMessageAndSupportsLegacyMockedBooleanRateLimit() {
        DeviceMapper deviceMapper = mock(DeviceMapper.class);
        UserMapper userMapper = mock(UserMapper.class);
        AuthService authService = mock(AuthService.class);
        VerificationCodeService verificationCodeService = mock(VerificationCodeService.class);
        ClientIpResolver clientIpResolver = mock(ClientIpResolver.class);
        ApprovalCommitTxService commitTxService = mock(ApprovalCommitTxService.class);

        Long userId = 88L;
        Long approverDeviceId = 99L;
        String reqId = "apr_service_msg_test";

        when(deviceMapper.existsOwnedDevice(userId, approverDeviceId)).thenReturn(true);
        when(clientIpResolver.resolveCurrentIp()).thenReturn("198.51.100.10");

        // 1) Mocked recorder where only isGloballyRateLimited returns true (remainingCooldownSeconds defaults to 0)
        ApprovalAttemptRecorder legacyMockRecorder = mock(ApprovalAttemptRecorder.class);
        when(legacyMockRecorder.isGloballyRateLimited(userId, "198.51.100.10")).thenReturn(true);
        ApprovalService legacyService = new ApprovalService(
                approvalMapper, userMapper, deviceMapper, authService, legacyMockRecorder,
                verificationCodeService, clientIpResolver, sseEventPublisher, commitTxService);

        ApprovalDecisionRequest req = new ApprovalDecisionRequest();
        req.setDecision("APPROVE");
        req.setDecisionNonce("nonce");
        req.setVerificationCode("000000");

        assertThatThrownBy(() -> legacyService.submitDecision(userId, approverDeviceId, reqId, req))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(ErrorCode.TOO_MANY_REQUESTS.getCode()))
                .hasMessage("审批尝试过于频繁，请 1 分钟后重试");

        // 2) Real recorder with active 5-minute lock (300s) surfaces dynamic 5-minute message
        store.put("approval:lock:user:" + userId, "300");
        ttlSeconds.put("approval:lock:user:" + userId, 300L);

        ApprovalService realService = new ApprovalService(
                approvalMapper, userMapper, deviceMapper, authService, recorder,
                verificationCodeService, clientIpResolver, sseEventPublisher, commitTxService);

        assertThatThrownBy(() -> realService.submitDecision(userId, approverDeviceId, reqId, req))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(ErrorCode.TOO_MANY_REQUESTS.getCode()))
                .hasMessage("审批尝试过于频繁，请 5 分钟后重试");

        // 3) Successful fallback commit clears cooldown
        store.clear();
        ttlSeconds.clear();
        store.put("approval:tier:user:" + userId, "3");
        ttlSeconds.put("approval:tier:user:" + userId, 3600L);

        DeviceLoginApproval snapshot = new DeviceLoginApproval();
        snapshot.setId(5L);
        snapshot.setRequestId(reqId);
        snapshot.setUserId(userId);
        snapshot.setStatus("PENDING");
        snapshot.setPendingTokenJti("jti-ok");
        snapshot.setExpiresAt(LocalDateTime.now().plusMinutes(5));
        when(approvalMapper.findByRequestId(reqId)).thenReturn(snapshot);
        when(verificationCodeService.isApprovalOtpDeliveryConfigured()).thenReturn(true);
        when(verificationCodeService.matchesForApproval(reqId, "123456")).thenReturn(true);
        when(commitTxService.commitFallbackApprovalInTx(userId, reqId, "123456", "198.51.100.10"))
                .thenReturn(new ApprovalDecisionResult(reqId, "APPROVED", "2026-12-09T00:00:00Z"));
        UserContext.set(userId, null, "PENDING_APPROVAL", reqId, "jti-ok");

        FallbackVerifyRequest fb = new FallbackVerifyRequest();
        fb.setMethod("ACCOUNT_OTP");
        fb.setCode("123456");
        assertThat(realService.verifyFallbackCode(userId, reqId, reqId, fb).status()).isEqualTo("APPROVED");
        assertThat(store).doesNotContainKey("approval:tier:user:" + userId);

        // Also check admin console & decision approval path compiles cleanly
        Device approver = new Device();
        approver.setId(approverDeviceId);
        approver.setUserId(userId);
        approver.setDeviceUid("trusted");
        when(deviceMapper.findById(approverDeviceId)).thenReturn(approver);
        snapshot.setDecisionNonce("nonce");
        snapshot.setVerificationCodeHash(AuthService.hashVerificationCode(reqId, "654321"));
        req.setVerificationCode("654321");
        when(commitTxService.commitDecisionInStrictLockOrder(eq(userId), eq(approverDeviceId), eq(reqId), eq("APPROVED"), eq("TRUSTED_DEVICE")))
                .thenReturn(new ApprovalDecisionResult(reqId, "APPROVED", "2026-12-09T00:00:00Z"));
        assertThat(realService.submitDecision(userId, approverDeviceId, reqId, req).status()).isEqualTo("APPROVED");

        // 4) resolveByAdminConsole surfaces active cooldown and clears on APPROVE
        store.put("approval:lock:user:" + userId, "120");
        ttlSeconds.put("approval:lock:user:" + userId, 120L);
        assertThatThrownBy(() -> realService.resolveByAdminConsole(reqId, "APPROVE", "654321"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("审批尝试过于频繁，请 2 分钟后重试");

        store.clear();
        ttlSeconds.clear();
        store.put("approval:tier:user:" + userId, "2");
        ttlSeconds.put("approval:tier:user:" + userId, 3600L);
        when(commitTxService.commitAdminConsoleResolveInTx(reqId, "APPROVED"))
                .thenReturn(new ApprovalDecisionResult(reqId, "APPROVED", "2026-12-09T00:00:00Z"));
        assertThat(realService.resolveByAdminConsole(reqId, "APPROVE", "654321").status()).isEqualTo("APPROVED");
        assertThat(store).doesNotContainKey("approval:tier:user:" + userId);
    }

    @Test
    void authServicePropagatesDynamicApprovalCooldownMessageOnNewDeviceLogin() {
        UserMapper userMapper = mock(UserMapper.class);
        DeviceMapper deviceMapper = mock(DeviceMapper.class);
        MergeMapper mergeMapper = mock(MergeMapper.class);
        VerificationCodeService verificationCodeService = mock(VerificationCodeService.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        DeploymentAuthLimiter limiter = mock(DeploymentAuthLimiter.class);
        JwtUtil jwtUtil = new JwtUtil("planlock-test-secret-key-0123456789", 60);

        AuthService authService = new AuthService(
                userMapper, deviceMapper, mergeMapper, verificationCodeService,
                passwordEncoder, jwtUtil, limiter);
        ReflectionTestUtils.setField(authService, "deploymentEnabled", false);
        ReflectionTestUtils.setField(authService, "approvalAttemptRecorder", recorder);

        Long userId = 77L;
        User user = new User();
        user.setId(userId);
        user.setEmail("owner@example.com");
        user.setPasswordHash("hashed");
        user.setInitialDeviceClaimed(true);

        when(userMapper.findByAccount("owner@example.com")).thenReturn(user);
        when(passwordEncoder.matches("secret", "hashed")).thenReturn(true);
        when(deviceMapper.findByDeviceUid("new-uid")).thenReturn(null);

        store.put("approval:lock:user:" + userId, "300");
        ttlSeconds.put("approval:lock:user:" + userId, 300L);

        LoginRequest loginReq = new LoginRequest();
        loginReq.setAccount("owner@example.com");
        loginReq.setPassword("secret");
        loginReq.setDeviceUid("new-uid");
        loginReq.setPlatform("android");

        assertThatThrownBy(() -> authService.login(loginReq))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(ErrorCode.TOO_MANY_REQUESTS.getCode()))
                .hasMessage("审批尝试过于频繁，请 5 分钟后重试");
    }
}
