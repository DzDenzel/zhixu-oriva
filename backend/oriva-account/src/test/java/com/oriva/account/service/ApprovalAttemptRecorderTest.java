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
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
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
    private SseEventPublisher sseEventPublisher;

    private final AtomicLong nanoTime = new AtomicLong();
    private ApprovalAttemptRecorder recorder;

    @BeforeEach
    void setUp() {
        recorder = new ApprovalAttemptRecorder(approvalMapper, null, sseEventPublisher, nanoTime::get);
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

            recorder.clearCooldown(userId, clientIp);
            assertThat(recorder.remainingCooldownSeconds(userId, clientIp)).isEqualTo(expectedCooldown);
            nanoTime.addAndGet(Duration.ofSeconds(expectedCooldown).toNanos());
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
    void approvalServiceUsesDynamicCooldownMessageAndClearsExpiredTierAfterSuccess() {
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

        ApprovalDecisionRequest req = new ApprovalDecisionRequest();
        req.setDecision("APPROVE");
        req.setDecisionNonce("nonce");
        req.setVerificationCode("000000");

        assertThat(tripCooldown(recorder, userId, reqId, null)).isEqualTo(60L);
        nanoTime.addAndGet(Duration.ofSeconds(60).toNanos());
        assertThat(tripCooldown(recorder, userId, reqId, null)).isEqualTo(120L);
        nanoTime.addAndGet(Duration.ofSeconds(120).toNanos());
        assertThat(tripCooldown(recorder, userId, reqId, null)).isEqualTo(300L);

        ApprovalService realService = new ApprovalService(
                approvalMapper, userMapper, deviceMapper, authService, recorder,
                verificationCodeService, clientIpResolver, sseEventPublisher, commitTxService);

        assertThatThrownBy(() -> realService.submitDecision(userId, approverDeviceId, reqId, req))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(ErrorCode.TOO_MANY_REQUESTS.getCode()))
                .hasMessage("审批尝试过于频繁，请 5 分钟后重试");

        nanoTime.addAndGet(Duration.ofSeconds(300).toNanos());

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
        assertThat(tripCooldown(recorder, userId, reqId, null)).isEqualTo(60L);
        nanoTime.addAndGet(Duration.ofSeconds(60).toNanos());

        // A trusted-device approval also resets the expired tier.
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

        assertThat(tripCooldown(recorder, userId, reqId, null)).isEqualTo(60L);
        assertThatThrownBy(() -> realService.resolveByAdminConsole(reqId, "APPROVE", "654321"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("审批尝试过于频繁，请 1 分钟后重试");

        nanoTime.addAndGet(Duration.ofSeconds(60).toNanos());
        when(commitTxService.commitAdminConsoleResolveInTx(reqId, "APPROVED"))
                .thenReturn(new ApprovalDecisionResult(reqId, "APPROVED", "2026-12-09T00:00:00Z"));
        assertThat(realService.resolveByAdminConsole(reqId, "APPROVE", "654321").status()).isEqualTo("APPROVED");
        assertThat(tripCooldown(recorder, userId, reqId, null)).isEqualTo(60L);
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

        assertThat(tripCooldown(recorder, userId, "prior-attempts", null)).isEqualTo(60L);
        nanoTime.addAndGet(Duration.ofSeconds(60).toNanos());
        assertThat(tripCooldown(recorder, userId, "prior-attempts", null)).isEqualTo(120L);
        nanoTime.addAndGet(Duration.ofSeconds(120).toNanos());
        assertThat(tripCooldown(recorder, userId, "prior-attempts", null)).isEqualTo(300L);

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
    @Test
    void missingRedisInDeploymentFailsClosed() {
        ReflectionTestUtils.setField(recorder, "deploymentEnabled", true);
        stubPendingApproval(301L, "missing-redis");
        assertRateLimited(() -> recorder.recordFallbackFailure("missing-redis", null));
        assertRateLimited(() -> recorder.remainingCooldownSeconds(301L, null));
        assertRateLimited(() -> recorder.clearCooldown(301L, null));
    }

    @Test
    void redisErrorsAndNullResultsFailClosed() {
        var redisRecorder = new ApprovalAttemptRecorder(approvalMapper, redis, null);
        stubPendingApproval(302L, "broken-redis");

        assertRateLimited(() -> redisRecorder.remainingCooldownSeconds(302L, null));
        assertRateLimited(() -> redisRecorder.recordFallbackFailure("broken-redis", null));
        assertRateLimited(() -> redisRecorder.clearCooldown(302L, null));

        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("unavailable"));
        assertRateLimited(() -> redisRecorder.remainingCooldownSeconds(302L, null));
        assertRateLimited(() -> redisRecorder.recordFallbackFailure("broken-redis", null));
        assertRateLimited(() -> redisRecorder.clearCooldown(302L, null));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "F37_ENABLED", matches = "true")
    void redisLuaSerializesConcurrentFailuresAndPreservesActiveLocks() throws Exception {
        String host = System.getenv().getOrDefault("F37_REDIS_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("F37_REDIS_PORT", "6379"));
        var config = new RedisStandaloneConfiguration(host, port);
        config.setPassword(System.getenv().getOrDefault("F37_REDIS_PASSWORD", ""));
        var factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        var template = new StringRedisTemplate(factory);
        var redisRecorder = new ApprovalAttemptRecorder(approvalMapper, template, null);
        long userId = 992816L;
        String ip = "198.51.100.217";
        String ipHash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(ip.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var lockKeys = List.of("approval:lock:user:" + userId, "approval:lock:ip:" + ipHash);
        var tierKeys = List.of("approval:tier:user:" + userId, "approval:tier:ip:" + ipHash);
        var failKeys = List.of("approval:fail:user:" + userId, "approval:fail:ip:" + ipHash);
        var keys = new ArrayList<String>();
        keys.addAll(lockKeys);
        keys.addAll(tierKeys);
        keys.addAll(failKeys);
        try {
            template.delete(keys);
            stubPendingApproval(userId, "concurrent-redis");
            int burstSize = 24;
            var barrier = new CyclicBarrier(burstSize);
            try (var pool = Executors.newFixedThreadPool(burstSize)) {
                var attempts = new ArrayList<java.util.concurrent.Future<Long>>();
                for (int i = 0; i < burstSize; i++) {
                    attempts.add(pool.submit(() -> {
                        barrier.await(10, TimeUnit.SECONDS);
                        return redisRecorder.recordFallbackFailure("concurrent-redis", ip).cooldownSeconds();
                    }));
                }
                for (var attempt : attempts) {
                    assertThat(attempt.get(10, TimeUnit.SECONDS)).isBetween(0L, 60L);
                }
            }
            assertThat(template.opsForValue().multiGet(tierKeys)).containsExactly("1", "1");
            assertThat(template.countExistingKeys(failKeys)).isZero();
            redisRecorder.clearCooldown(userId, ip);
            assertThat(redisRecorder.remainingCooldownSeconds(userId, null)).isBetween(1L, 60L);
            assertThat(redisRecorder.remainingCooldownSeconds(userId + 1, ip)).isBetween(1L, 60L);
            assertThat(template.opsForValue().multiGet(tierKeys)).containsExactly("1", "1");

            template.delete(lockKeys);
            for (int i = 1; i < ApprovalAttemptRecorder.GLOBAL_FAILURE_LIMIT; i++) {
                assertThat(redisRecorder.recordFallbackFailure("concurrent-redis", ip).cooldownSeconds()).isZero();
            }
            assertThat(redisRecorder.recordFallbackFailure("concurrent-redis", ip).cooldownSeconds()).isEqualTo(120L);
            assertThat(template.opsForValue().multiGet(tierKeys)).containsExactly("2", "2");
        } finally {
            try {
                template.delete(keys);
            } finally {
                factory.destroy();
            }
        }
    }

    @Test
    void approvalCreationUsesLocalBudgetAndFailsClosedWhenRedisIsUnavailable() {
        var authService = new AuthService(mock(UserMapper.class), mock(DeviceMapper.class), mock(MergeMapper.class),
                mock(VerificationCodeService.class), mock(PasswordEncoder.class), mock(JwtUtil.class),
                mock(DeploymentAuthLimiter.class));
        Runnable create = () -> ReflectionTestUtils.invokeMethod(authService, "enforceApprovalCreationRateLimit", 303L);
        for (int i = 0; i < 5; i++) {
            create.run();
        }
        assertRateLimited(create);

        ReflectionTestUtils.setField(authService, "deploymentEnabled", true);
        assertRateLimited(create);
        ReflectionTestUtils.setField(authService, "redis", redis);
        assertRateLimited(create);
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList(), eq("600")))
                .thenThrow(new RedisConnectionFailureException("unavailable"));
        assertRateLimited(create);
    }

    private long tripCooldown(ApprovalAttemptRecorder limiter, long userId, String requestId, String ip) {
        stubPendingApproval(userId, requestId);
        for (int i = 1; i < ApprovalAttemptRecorder.GLOBAL_FAILURE_LIMIT; i++) {
            assertThat(limiter.recordFallbackFailure(requestId, ip).cooldownSeconds()).isZero();
        }
        return limiter.recordFallbackFailure(requestId, ip).cooldownSeconds();
    }

    private void stubPendingApproval(long userId, String requestId) {
        var row = new DeviceLoginApproval();
        row.setId(userId);
        row.setUserId(userId);
        row.setRequestId(requestId);
        row.setStatus("PENDING");
        when(approvalMapper.findByRequestIdForUpdate(requestId)).thenReturn(row);
        when(approvalMapper.incrementFallbackAttemptsCas(userId)).thenReturn(1);
    }

    private static void assertRateLimited(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getCode()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS.getCode()));
    }
}
