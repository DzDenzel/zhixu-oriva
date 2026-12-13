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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ApprovalAttemptRecorder 与 ApprovalService 15 分钟滚动滑窗阶梯冷却（1m -> 2m -> 5m -> 15m）、
 * 单槽 Hash-Tag、SQL/Redis 事务解耦、单向锁序过期与提交后最佳努力清冷却单元测试。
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
    void rolling15MinuteWindowEscalatesImmediatePostCooldownFailureWithoutDeletingWindowAndResetsOnClear() {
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

        // 1. Sliding window boundary: 7 failures at t=0, jump 15m -> those 7 age out so 7 more stay below 8
        for (int i = 1; i < ApprovalAttemptRecorder.GLOBAL_FAILURE_LIMIT; i++) {
            assertThat(recorder.recordDecisionFailure(reqId, 202L, "198.51.100.1").globalTripped()).isFalse();
        }
        nanoTime.addAndGet(Duration.ofMinutes(15).toNanos());
        for (int i = 1; i < ApprovalAttemptRecorder.GLOBAL_FAILURE_LIMIT; i++) {
            assertThat(recorder.recordDecisionFailure(reqId, 202L, "198.51.100.1").globalTripped()).isFalse();
        }
        recorder.clearCooldown(userId, "198.51.100.1");

        // 2. Round 1: 8 failures in rolling 15-min window trip tier 1 (60s) WITHOUT deleting rolling window!
        for (int i = 1; i < ApprovalAttemptRecorder.GLOBAL_FAILURE_LIMIT; i++) {
            var res = recorder.recordDecisionFailure(reqId, 202L, clientIp);
            assertThat(res.globalTripped()).isFalse();
            assertThat(res.cooldownSeconds()).isZero();
        }
        var trip1 = recorder.recordDecisionFailure(reqId, 202L, clientIp);
        assertThat(trip1.globalTripped()).isTrue();
        assertThat(trip1.cooldownSeconds()).isEqualTo(60L);
        assertThat(recorder.isGloballyRateLimited(userId, clientIp)).isTrue();
        assertThat(recorder.remainingCooldownSeconds(userId, clientIp)).isEqualTo(60L);

        // Active lock cannot be cleared while PTTL >= 0 (including sub-second <1s remaining)
        nanoTime.addAndGet(Duration.ofMillis(59_500).toNanos());
        recorder.clearCooldown(userId, clientIp);
        assertThat(recorder.remainingCooldownSeconds(userId, clientIp)).isEqualTo(1L);

        // Expire 60s lock (t = +60s, still inside 15-min rolling window):
        // The VERY NEXT single failure sees ZCARD == 9 >= 8 and immediately escalates to 120s -> 300s -> 900s!
        nanoTime.addAndGet(Duration.ofMillis(500).toNanos());
        assertThat(recorder.isGloballyRateLimited(userId, clientIp)).isFalse();

        long[] immediateEscalations = {120L, 300L, 900L};
        for (long expectedCooldown : immediateEscalations) {
            var escalated = recorder.recordDecisionFailure(reqId, 202L, clientIp);
            assertThat(escalated.globalTripped()).isTrue();
            assertThat(escalated.cooldownSeconds()).isEqualTo(expectedCooldown);
            assertThat(recorder.remainingCooldownSeconds(userId, clientIp)).isEqualTo(expectedCooldown);
            nanoTime.addAndGet(Duration.ofSeconds(expectedCooldown).toNanos());
            assertThat(recorder.isGloballyRateLimited(userId, clientIp)).isFalse();
        }

        // After 60 + 120 + 300 + 900 = 1380s (> 15m, < 1h): old failures aged out of 15-min rolling window,
        // while 1-hour strike tier (tier 4) remains active so 8 fresh failures clamp at tier 5 -> 900s!
        for (int i = 1; i < ApprovalAttemptRecorder.GLOBAL_FAILURE_LIMIT; i++) {
            assertThat(recorder.recordDecisionFailure(reqId, 202L, clientIp).globalTripped()).isFalse();
        }
        var clampedTrip = recorder.recordDecisionFailure(reqId, 202L, clientIp);
        assertThat(clampedTrip.globalTripped()).isTrue();
        assertThat(clampedTrip.cooldownSeconds()).isEqualTo(900L);
        nanoTime.addAndGet(Duration.ofSeconds(900).toNanos());

        // Clear cooldown once unlocked resets both rolling window and tier back to 60s
        recorder.clearCooldown(userId, clientIp);
        for (int i = 1; i < ApprovalAttemptRecorder.GLOBAL_FAILURE_LIMIT; i++) {
            assertThat(recorder.recordDecisionFailure(reqId, 202L, clientIp).globalTripped()).isFalse();
        }
        var resetTrip = recorder.recordDecisionFailure(reqId, 202L, clientIp);
        assertThat(resetTrip.globalTripped()).isTrue();
        assertThat(resetTrip.cooldownSeconds()).isEqualTo(60L);
    }

    @Test
    void redisExecutionsUseSinglePrincipalHashTaggedKeysWithZeroCrossSlot() {
        var redisRecorder = new ApprovalAttemptRecorder(approvalMapper, redis, null, nanoTime::get);
        stubPendingApproval(505L, "apr_slot_check");
        List<List<String>> capturedKeyLists = new ArrayList<>();

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(), any(Object[].class)))
                .thenAnswer(inv -> {
                    List<String> keys = inv.getArgument(1);
                    capturedKeyLists.add(List.copyOf(keys));
                    assertSingleHashTag(keys);
                    return 0L;
                });

        assertThat(redisRecorder.remainingCooldownSeconds(505L, "203.0.113.9")).isZero();
        assertThat(redisRecorder.recordFallbackFailure("apr_slot_check", "203.0.113.9").globalTripped()).isFalse();
        redisRecorder.clearCooldown(505L, "203.0.113.9");

        assertThat(capturedKeyLists).isNotEmpty();
        for (List<String> keys : capturedKeyLists) {
            assertSingleHashTag(keys);
        }
    }

    @Configuration
    @EnableTransactionManagement
    static class SqlRedisSeparationTxConfig {
        final List<String> events = new ArrayList<>();
        final DeviceLoginApprovalMapper approvalMapper = mock(DeviceLoginApprovalMapper.class);
        final UserMapper userMapper = mock(UserMapper.class);
        final StringRedisTemplate redis = mock(StringRedisTemplate.class);
        final SseEventPublisher sseEventPublisher = mock(SseEventPublisher.class);

        @Bean
        PlatformTransactionManager transactionManager() {
            return new AbstractPlatformTransactionManager() {
                @Override
                protected Object doGetTransaction() {
                    return new Object();
                }

                @Override
                protected void doBegin(Object transaction, TransactionDefinition definition) {
                    events.add("tx.begin:" + definition.getPropagationBehavior());
                }

                @Override
                protected void doCommit(DefaultTransactionStatus status) {
                    events.add("tx.commit");
                }

                @Override
                protected void doRollback(DefaultTransactionStatus status) {
                    events.add("tx.rollback");
                }
            };
        }

        @Bean
        ApprovalAttemptTxService approvalAttemptTxService() {
            return new ApprovalAttemptTxService(approvalMapper, userMapper, sseEventPublisher);
        }

        @Bean
        ApprovalAttemptRecorder approvalAttemptRecorder(ApprovalAttemptTxService txService) {
            return new ApprovalAttemptRecorder(approvalMapper, redis, sseEventPublisher, userMapper, txService);
        }
    }

    @Test
    void redisFailureDoesNotRollbackSqlAttemptCommitAndGlobalExpiryLocksUserBeforeApprovals() {
        try (var ctx = new AnnotationConfigApplicationContext(SqlRedisSeparationTxConfig.class)) {
            var cfg = ctx.getBean(SqlRedisSeparationTxConfig.class);
            var txRecorder = ctx.getBean(ApprovalAttemptRecorder.class);

            Long userId = 808L;
            String reqId = "apr_tx_sep_01";
            DeviceLoginApproval row = new DeviceLoginApproval();
            row.setId(18L);
            row.setUserId(userId);
            row.setRequestId(reqId);
            row.setStatus("PENDING");
            row.setDecisionAttempts(2); // 3rd failure trips DENIED + afterCommit SSE
            row.setExpiresAt(LocalDateTime.now().plusMinutes(5));

            when(cfg.approvalMapper.findByRequestIdForUpdate(reqId)).thenAnswer(inv -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                cfg.events.add("sql.lock_approval");
                return row;
            });
            when(cfg.approvalMapper.incrementDecisionAttemptsCas(18L)).thenAnswer(inv -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                cfg.events.add("sql.incr_attempts");
                return 1;
            });
            org.mockito.Mockito.doAnswer(inv -> {
                cfg.events.add("sse.denied");
                return null;
            }).when(cfg.sseEventPublisher).publishApprovalResolved(eq(userId), any());

            // 1. Redis throws during global budget check/update -> SQL attempt + SSE DENIED MUST already be committed (ZERO tx.rollback!),
            //    and no DB transaction may be active when Redis executes!
            AtomicBoolean txActiveDuringRedis = new AtomicBoolean(true);
            when(cfg.redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(), any(Object[].class)))
                    .thenAnswer(inv -> {
                        txActiveDuringRedis.set(TransactionSynchronizationManager.isActualTransactionActive());
                        cfg.events.add("redis.fail");
                        throw new RedisConnectionFailureException("Simulated Redis outage");
                    });

            assertRateLimited(() -> txRecorder.recordDecisionFailure(reqId, 909L, "198.51.100.77"));
            assertThat(txActiveDuringRedis.get()).isFalse();
            assertThat(cfg.events).containsExactly(
                    "tx.begin:" + TransactionDefinition.PROPAGATION_REQUIRES_NEW,
                    "sql.lock_approval",
                    "sql.incr_attempts",
                    "tx.commit",
                    "sse.denied",
                    "redis.fail"
            );

            // 2. When global cooldown trips (cooldown > 0), Step 3 opens a separate REQUIRES_NEW transaction
            //    that acquires userMapper.findByIdForUpdate(userId) BEFORE approvalMapper.expireAllPendingForUser(userId)!
            cfg.events.clear();
            row.setDecisionAttempts(0);
            when(cfg.redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(), any(Object[].class)))
                    .thenAnswer(inv -> {
                        RedisScript<Long> script = inv.getArgument(0);
                        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                        if (script.getScriptAsString().contains("ZADD")) {
                            cfg.events.add("redis.tripped");
                            return 60L;
                        }
                        return 0L;
                    });
            when(cfg.userMapper.findByIdForUpdate(userId)).thenAnswer(inv -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                cfg.events.add("sql.lock_user");
                return null;
            });
            when(cfg.approvalMapper.expireAllPendingForUser(userId)).thenAnswer(inv -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                cfg.events.add("sql.expire_all_pending");
                return 2;
            });

            var tripped = txRecorder.recordDecisionFailure(reqId, 909L, null);
            assertThat(tripped.globalTripped()).isTrue();
            assertThat(tripped.cooldownSeconds()).isEqualTo(60L);
            assertThat(cfg.events).containsExactly(
                    "tx.begin:" + TransactionDefinition.PROPAGATION_REQUIRES_NEW,
                    "sql.lock_approval",
                    "sql.incr_attempts",
                    "tx.commit",
                    "redis.tripped",
                    "tx.begin:" + TransactionDefinition.PROPAGATION_REQUIRES_NEW,
                    "sql.lock_user",
                    "sql.expire_all_pending",
                    "tx.commit"
            );
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void expiresPendingApprovalsBeforePropagatingPartialRedisFailure(boolean trippedDuringCheck) {
        long userId = 808L;
        String requestId = "apr_partial_redis";
        var attemptTx = mock(ApprovalAttemptTxService.class);
        when(attemptTx.recordSqlAttemptInNewTx(requestId, null, false))
                .thenReturn(new ApprovalAttemptTxService.SqlAttemptOutcome(userId, false));
        var partialRecorder = new ApprovalAttemptRecorder(approvalMapper, redis, sseEventPublisher,
                nanoTime::get, null, attemptTx);
        List<String> events = new ArrayList<>();
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(), any(Object[].class)))
                .thenAnswer(inv -> {
                    RedisScript<Long> script = inv.getArgument(0);
                    List<String> keys = inv.getArgument(1);
                    boolean isCheck = !script.getScriptAsString().contains("ZADD");
                    if (isCheck && !trippedDuringCheck) return 0L;
                    if (keys.getFirst().contains("{user:")) {
                        events.add("user.tripped");
                        return 60L;
                    }
                    events.add("ip.failed");
                    if (trippedDuringCheck) return null;
                    throw new RedisConnectionFailureException("Simulated IP write failure");
                });
        org.mockito.Mockito.doAnswer(inv -> {
            events.add("sql.expired");
            return null;
        }).when(attemptTx).expireAllPendingForUserInCanonicalOrder(userId);

        assertRateLimited(() -> partialRecorder.recordFallbackFailure(requestId, "198.51.100.77"));
        assertThat(events).containsExactly("user.tripped", "ip.failed", "sql.expired");
    }

    @Test
    void postCommitClearCooldownFailureNeverTurnsCommittedApprovedDecisionInto1429() {
        DeviceMapper deviceMapper = mock(DeviceMapper.class);
        UserMapper userMapper = mock(UserMapper.class);
        AuthService authService = mock(AuthService.class);
        VerificationCodeService verificationCodeService = mock(VerificationCodeService.class);
        ClientIpResolver clientIpResolver = mock(ClientIpResolver.class);
        ApprovalCommitTxService commitTxService = mock(ApprovalCommitTxService.class);
        ApprovalAttemptRecorder mockRecorder = mock(ApprovalAttemptRecorder.class);

        Long userId = 66L;
        Long approverDeviceId = 77L;
        String reqId = "apr_post_commit_ok";
        String code = "123456";

        when(deviceMapper.existsOwnedDevice(userId, approverDeviceId)).thenReturn(true);
        when(clientIpResolver.resolveCurrentIp()).thenReturn("198.51.100.88");
        when(mockRecorder.remainingCooldownSeconds(any(), any())).thenReturn(0L);
        doThrow(ApprovalAttemptRecorder.limiterUnavailable())
                .when(mockRecorder).clearCooldown(any(), any());

        DeviceLoginApproval snapshot = new DeviceLoginApproval();
        snapshot.setId(9L);
        snapshot.setRequestId(reqId);
        snapshot.setUserId(userId);
        snapshot.setDeviceUid("candidate-uid");
        snapshot.setStatus("PENDING");
        snapshot.setDecisionNonce("nonce-ok");
        snapshot.setPendingTokenJti("jti-post");
        snapshot.setVerificationCodeHash(AuthService.hashVerificationCode(reqId, code));
        snapshot.setExpiresAt(LocalDateTime.now().plusMinutes(5));
        when(approvalMapper.findByRequestId(reqId)).thenReturn(snapshot);

        Device approver = new Device();
        approver.setId(approverDeviceId);
        approver.setUserId(userId);
        approver.setDeviceUid("trusted-uid");
        when(deviceMapper.findById(approverDeviceId)).thenReturn(approver);

        ApprovalService service = new ApprovalService(
                approvalMapper, userMapper, deviceMapper, authService, mockRecorder,
                verificationCodeService, clientIpResolver, sseEventPublisher, commitTxService);

        // 1. submitDecision APPROVE
        when(commitTxService.commitDecisionInStrictLockOrder(userId, approverDeviceId, reqId, "APPROVED", "TRUSTED_DEVICE"))
                .thenReturn(new ApprovalDecisionResult(reqId, "APPROVED", "2026-12-13T00:00:00Z"));
        ApprovalDecisionRequest decReq = new ApprovalDecisionRequest();
        decReq.setDecision("APPROVE");
        decReq.setDecisionNonce("nonce-ok");
        decReq.setVerificationCode(code);
        assertThat(service.submitDecision(userId, approverDeviceId, reqId, decReq).status()).isEqualTo("APPROVED");

        // 2. verifyFallbackCode APPROVE
        when(verificationCodeService.isApprovalOtpDeliveryConfigured()).thenReturn(true);
        when(verificationCodeService.matchesForApproval(reqId, code)).thenReturn(true);
        when(commitTxService.commitFallbackApprovalInTx(userId, reqId, code, "198.51.100.88"))
                .thenReturn(new ApprovalDecisionResult(reqId, "APPROVED", "2026-12-13T00:00:00Z"));
        UserContext.set(userId, null, "PENDING_APPROVAL", reqId, "jti-post");
        FallbackVerifyRequest fbReq = new FallbackVerifyRequest();
        fbReq.setMethod("ACCOUNT_OTP");
        fbReq.setCode(code);
        assertThat(service.verifyFallbackCode(userId, reqId, reqId, fbReq).status()).isEqualTo("APPROVED");

        // 3. resolveByAdminConsole APPROVE
        when(commitTxService.commitAdminConsoleResolveInTx(reqId, "APPROVED"))
                .thenReturn(new ApprovalDecisionResult(reqId, "APPROVED", "2026-12-13T00:00:00Z"));
        assertThat(service.resolveByAdminConsole(reqId, "APPROVE", code).status()).isEqualTo("APPROVED");
        verify(mockRecorder).clearCooldown(userId, null);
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

        // 8 failures trip 60s -> after 60s, 1 rolling failure trips 120s -> after 120s, 1 rolling failure trips 300s
        assertThat(tripInitialCooldown(recorder, userId, reqId, null)).isEqualTo(60L);
        nanoTime.addAndGet(Duration.ofSeconds(60).toNanos());
        assertThat(recorder.recordFallbackFailure(reqId, null).cooldownSeconds()).isEqualTo(120L);
        nanoTime.addAndGet(Duration.ofSeconds(120).toNanos());
        assertThat(recorder.recordFallbackFailure(reqId, null).cooldownSeconds()).isEqualTo(300L);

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
        assertThat(tripInitialCooldown(recorder, userId, reqId, null)).isEqualTo(60L);
        nanoTime.addAndGet(Duration.ofSeconds(60).toNanos());

        // A trusted-device approval also resets the rolling window and expired tier.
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

        assertThat(tripInitialCooldown(recorder, userId, reqId, null)).isEqualTo(60L);
        assertThatThrownBy(() -> realService.resolveByAdminConsole(reqId, "APPROVE", "654321"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("审批尝试过于频繁，请 1 分钟后重试");

        nanoTime.addAndGet(Duration.ofSeconds(60).toNanos());
        when(commitTxService.commitAdminConsoleResolveInTx(reqId, "APPROVED"))
                .thenReturn(new ApprovalDecisionResult(reqId, "APPROVED", "2026-12-09T00:00:00Z"));
        assertThat(realService.resolveByAdminConsole(reqId, "APPROVE", "654321").status()).isEqualTo("APPROVED");
        assertThat(tripInitialCooldown(recorder, userId, reqId, null)).isEqualTo(60L);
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

        assertThat(tripInitialCooldown(recorder, userId, "prior-attempts", null)).isEqualTo(60L);
        nanoTime.addAndGet(Duration.ofSeconds(60).toNanos());
        assertThat(recorder.recordFallbackFailure("prior-attempts", null).cooldownSeconds()).isEqualTo(120L);
        nanoTime.addAndGet(Duration.ofSeconds(120).toNanos());
        assertThat(recorder.recordFallbackFailure("prior-attempts", null).cooldownSeconds()).isEqualTo(300L);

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

    @ParameterizedTest
    @EnumSource(value = IpCooldownRead.class, names = {"NULL_RESULT", "CONNECTION_FAILURE"})
    void preflightExpiresPendingApprovalsAndPreservesUserCooldownWhenIpReadFails(IpCooldownRead ipRead) {
        Long userId = 307L;
        String clientIp = "198.51.100.81";
        ApprovalAttemptTxService attemptTx = mock(ApprovalAttemptTxService.class);
        var redisRecorder = stubRedisPreflight(userId, clientIp, ipRead, attemptTx);

        assertPreflightCooldown(() -> redisRecorder.remainingCooldownSeconds(userId, clientIp), attemptTx, userId);
    }

    @Test
    void preflightChecksIpAfterUserReadFailsAndExpiresPendingApprovalsForObservedCooldown() {
        Long userId = 308L;
        String clientIp = "198.51.100.82";
        ApprovalAttemptTxService attemptTx = mock(ApprovalAttemptTxService.class);
        var tags = ApprovalAttemptRecorder.principalTags(userId, clientIp);
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(),
                eq(ApprovalAttemptRecorder.readKeys(tags.getFirst())), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("Simulated user cooldown read failure"));
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(),
                eq(ApprovalAttemptRecorder.readKeys(tags.getLast())), any(Object[].class))).thenReturn(60L);
        var redisRecorder = new ApprovalAttemptRecorder(approvalMapper, redis, sseEventPublisher, null, attemptTx);

        assertPreflightCooldown(() -> redisRecorder.remainingCooldownSeconds(userId, clientIp), attemptTx, userId);
    }

    @ParameterizedTest
    @EnumSource(value = IpCooldownRead.class, names = {"NULL_RESULT", "CONNECTION_FAILURE"})
    void approvalServicePropagatesObservedCooldownWhenIpReadFails(IpCooldownRead ipRead) {
        Long userId = 309L;
        Long approverDeviceId = 41L;
        String clientIp = "198.51.100.83";
        ApprovalAttemptTxService attemptTx = mock(ApprovalAttemptTxService.class);
        var redisRecorder = stubRedisPreflight(userId, clientIp, ipRead, attemptTx);
        DeviceMapper deviceMapper = mock(DeviceMapper.class);
        ClientIpResolver clientIpResolver = mock(ClientIpResolver.class);
        ApprovalCommitTxService commitTxService = mock(ApprovalCommitTxService.class);
        when(deviceMapper.existsOwnedDevice(userId, approverDeviceId)).thenReturn(true);
        when(clientIpResolver.resolveCurrentIp()).thenReturn(clientIp);
        var service = new ApprovalService(approvalMapper, mock(UserMapper.class), deviceMapper,
                mock(AuthService.class), redisRecorder, mock(VerificationCodeService.class),
                clientIpResolver, sseEventPublisher, commitTxService);

        assertPreflightCooldown(() -> service.submitDecision(userId, approverDeviceId, "apr_preflight",
                new ApprovalDecisionRequest()), attemptTx, userId);
    }

    @ParameterizedTest
    @EnumSource(IpCooldownRead.class)
    void authServicePropagatesObservedCooldownWhenReservationReleaseFails(IpCooldownRead ipRead) {
        Long userId = 310L;
        String clientIp = "198.51.100.84";
        String account = "owner@example.com";
        ApprovalAttemptTxService attemptTx = mock(ApprovalAttemptTxService.class);
        var redisRecorder = stubRedisPreflight(userId, clientIp, ipRead, attemptTx);
        var user = new User();
        user.setId(userId);
        user.setPasswordHash("hashed");
        user.setInitialDeviceClaimed(true);
        UserMapper userMapper = mock(UserMapper.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        ClientIpResolver clientIpResolver = mock(ClientIpResolver.class);
        DeploymentAuthLimiter limiter = mock(DeploymentAuthLimiter.class);
        var reservation = new DeploymentAuthLimiter.Reservation("source", "account", "source-entry", "account-entry");
        var releaseFailure = ApprovalAttemptRecorder.limiterUnavailable();
        when(userMapper.findByAccount(account)).thenReturn(user);
        when(passwordEncoder.matches("secret", "hashed")).thenReturn(true);
        when(clientIpResolver.resolveCurrentIp()).thenReturn(clientIp);
        when(limiter.sourceKey()).thenReturn(reservation.source());
        when(limiter.accountKey(userId, account)).thenReturn(reservation.account());
        when(limiter.reserve(reservation.source(), reservation.account())).thenReturn(reservation);
        doThrow(releaseFailure).when(limiter).releaseReservation(reservation);

        var service = new AuthService(userMapper, mock(DeviceMapper.class), mock(MergeMapper.class),
                mock(VerificationCodeService.class), passwordEncoder, mock(JwtUtil.class), limiter);
        ReflectionTestUtils.setField(service, "deploymentEnabled", true);
        ReflectionTestUtils.setField(service, "approvalAttemptRecorder", redisRecorder);
        ReflectionTestUtils.setField(service, "clientIpResolver", clientIpResolver);
        var request = new LoginRequest();
        request.setAccount(account);
        request.setPassword("secret");
        request.setDeviceUid("new-uid");
        request.setPlatform("android");

        BusinessException error = assertPreflightCooldown(() -> service.login(request), attemptTx, userId);
        assertThat(error.getSuppressed()).containsExactly(releaseFailure);
    }

    private enum IpCooldownRead { AVAILABLE, NULL_RESULT, CONNECTION_FAILURE }

    private ApprovalAttemptRecorder stubRedisPreflight(Long userId, String clientIp, IpCooldownRead ipRead,
                                                       ApprovalAttemptTxService attemptTx) {
        var tags = ApprovalAttemptRecorder.principalTags(userId, clientIp);
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(),
                eq(ApprovalAttemptRecorder.readKeys(tags.getFirst())), any(Object[].class))).thenReturn(60L);
        var ipCheck = when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(),
                eq(ApprovalAttemptRecorder.readKeys(tags.getLast())), any(Object[].class)));
        switch (ipRead) {
            case AVAILABLE -> ipCheck.thenReturn(0L);
            case NULL_RESULT -> ipCheck.thenReturn(null);
            case CONNECTION_FAILURE -> ipCheck.thenThrow(new RedisConnectionFailureException("Simulated IP cooldown read failure"));
        }
        return new ApprovalAttemptRecorder(approvalMapper, redis, sseEventPublisher, null, attemptTx);
    }

    private static BusinessException assertPreflightCooldown(Runnable action, ApprovalAttemptTxService attemptTx,
                                                              Long userId) {
        BusinessException error = assertThrows(BusinessException.class, action::run);
        verify(attemptTx).expireAllPendingForUserInCanonicalOrder(userId);
        assertThat(error.getCode()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS.getCode());
        assertThat(error).hasMessage(ApprovalAttemptRecorder.formatCooldownMessage(60L));
        return error;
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

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("unavailable"));
        assertRateLimited(() -> redisRecorder.remainingCooldownSeconds(302L, null));
        assertRateLimited(() -> redisRecorder.recordFallbackFailure("broken-redis", null));
        assertRateLimited(() -> redisRecorder.clearCooldown(302L, null));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "F37_ENABLED", matches = "true")
    void redisLuaSerializesConcurrentFailuresPreservesRollingZsetAndEscalatesImmediatePostCooldownFailures() throws Exception {
        String host = System.getenv().getOrDefault("F37_REDIS_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("F37_REDIS_PORT", "6379"));
        var config = new RedisStandaloneConfiguration(host, port);
        config.setPassword(System.getenv().getOrDefault("F37_REDIS_PASSWORD", ""));
        var factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        var template = new StringRedisTemplate(factory);
        var redisNano = new AtomicLong();
        var redisRecorder = new ApprovalAttemptRecorder(approvalMapper, template, null, redisNano::get);
        long userId = 992816L;
        String ip = "198.51.100.217";
        String ipHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(ip.getBytes(StandardCharsets.UTF_8)));
        String userTag = "user:" + userId;
        String ipTag = "ip:" + ipHash;
        var allKeys = new ArrayList<String>();
        allKeys.addAll(ApprovalAttemptRecorder.slotKeys(userTag));
        allKeys.addAll(ApprovalAttemptRecorder.slotKeys(ipTag));
        var lockKeys = List.of("approval:{" + userTag + "}:lock", "approval:{" + ipTag + "}:lock");
        var tierKeys = List.of("approval:{" + userTag + "}:tier", "approval:{" + ipTag + "}:tier");
        var failKeys = List.of("approval:{" + userTag + "}:fail", "approval:{" + ipTag + "}:fail");
        try {
            template.delete(allKeys);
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
            // Rolling 15-min ZSET MUST NOT be deleted when lock trips!
            assertThat(template.opsForZSet().zCard(failKeys.get(0))).isGreaterThanOrEqualTo(8L);
            assertThat(template.opsForZSet().zCard(failKeys.get(1))).isGreaterThanOrEqualTo(8L);

            // Active lock cannot be cleared by overlapping clearCooldown()
            redisRecorder.clearCooldown(userId, ip);
            assertThat(redisRecorder.remainingCooldownSeconds(userId, null)).isBetween(1L, 60L);
            assertThat(redisRecorder.remainingCooldownSeconds(userId + 1, ip)).isBetween(1L, 60L);
            assertThat(template.opsForValue().multiGet(tierKeys)).containsExactly("1", "1");

            // Sub-second PTTL (<1000ms) still blocks cleanly
            template.expire(lockKeys.get(0), 400L, TimeUnit.MILLISECONDS);
            assertThat(redisRecorder.remainingCooldownSeconds(userId, null)).isEqualTo(1L);

            // Simulate 60s lock expiry inside rolling 15-min window: ONE single failure immediately escalates 120s -> 300s -> 900s!
            template.delete(lockKeys);
            redisNano.addAndGet(Duration.ofSeconds(61).toNanos());
            assertThat(redisRecorder.remainingCooldownSeconds(userId, ip)).isZero();
            assertThat(redisRecorder.recordFallbackFailure("concurrent-redis", ip).cooldownSeconds()).isEqualTo(120L);
            assertThat(template.opsForValue().multiGet(tierKeys)).containsExactly("2", "2");

            template.delete(lockKeys);
            redisNano.addAndGet(Duration.ofSeconds(121).toNanos());
            assertThat(redisRecorder.recordFallbackFailure("concurrent-redis", ip).cooldownSeconds()).isEqualTo(300L);
            assertThat(template.opsForValue().multiGet(tierKeys)).containsExactly("3", "3");

            template.delete(lockKeys);
            redisNano.addAndGet(Duration.ofSeconds(301).toNanos());
            assertThat(redisRecorder.recordFallbackFailure("concurrent-redis", ip).cooldownSeconds()).isEqualTo(900L);
            assertThat(template.opsForValue().multiGet(tierKeys)).containsExactly("4", "4");

            // Clear once unlocked resets ZSET + tier back to 60s
            template.delete(lockKeys);
            redisRecorder.clearCooldown(userId, ip);
            assertThat(template.countExistingKeys(failKeys)).isZero();
            assertThat(template.countExistingKeys(tierKeys)).isZero();
        } finally {
            try {
                template.delete(allKeys);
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
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(), eq("600")))
                .thenThrow(new RedisConnectionFailureException("unavailable"));
        assertRateLimited(create);
    }

    private long tripInitialCooldown(ApprovalAttemptRecorder limiter, long userId, String requestId, String ip) {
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

    private static void assertSingleHashTag(List<String> keys) {
        assertThat(keys).isNotEmpty();
        String first = keys.getFirst();
        int open = first.indexOf('{');
        int close = open >= 0 ? first.indexOf('}', open + 1) : -1;
        assertThat(open).isGreaterThanOrEqualTo(0);
        assertThat(close).isGreaterThan(open + 1);
        String tag = first.substring(open + 1, close);
        for (String key : keys) {
            int kOpen = key.indexOf('{');
            int kClose = kOpen >= 0 ? key.indexOf('}', kOpen + 1) : -1;
            assertThat(kOpen).isGreaterThanOrEqualTo(0);
            assertThat(kClose).isGreaterThan(kOpen + 1);
            assertThat(key.substring(kOpen + 1, kClose)).isEqualTo(tag);
        }
    }
}
