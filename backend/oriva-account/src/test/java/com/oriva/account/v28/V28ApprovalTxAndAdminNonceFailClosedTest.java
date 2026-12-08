package com.oriva.account.v28;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oriva.account.controller.InternalLoopbackAdminController;
import com.oriva.account.dto.ApprovalDecisionRequest;
import com.oriva.account.dto.ApprovalDecisionResult;
import com.oriva.account.dto.FallbackVerifyRequest;
import com.oriva.account.entity.Device;
import com.oriva.account.entity.DeviceLoginApproval;
import com.oriva.account.mapper.DeviceLoginApprovalMapper;
import com.oriva.account.mapper.DeviceMapper;
import com.oriva.account.mapper.UserMapper;
import com.oriva.account.service.ApprovalAttemptRecorder;
import com.oriva.account.service.ApprovalCommitTxService;
import com.oriva.account.service.ApprovalService;
import com.oriva.account.service.AuthService;
import com.oriva.account.service.VerificationCodeService;
import com.oriva.common.SseEventPublisher;
import com.oriva.common.auth.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression tests for Astra Findings #1 (ApprovalService AOP @Transactional proxy)
 * and #2 (InternalLoopbackAdminController fail-closed Redis nonce replay protection).
 */
class V28ApprovalTxAndAdminNonceFailClosedTest {

    @AfterEach
    void clearUserContext() {
        UserContext.clear();
    }

    @Configuration
    @EnableTransactionManagement
    static class TxTestConfig {
        final List<String> events = new ArrayList<>();
        final DeviceLoginApprovalMapper approvalMapper = mock(DeviceLoginApprovalMapper.class);
        final UserMapper userMapper = mock(UserMapper.class);
        final DeviceMapper deviceMapper = mock(DeviceMapper.class);
        final AuthService authService = mock(AuthService.class);
        final ApprovalAttemptRecorder attemptRecorder = mock(ApprovalAttemptRecorder.class);
        final VerificationCodeService verificationCodeService = mock(VerificationCodeService.class);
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
                    events.add("tx.begin:" + definition.getIsolationLevel());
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
        ApprovalCommitTxService approvalCommitTxService() {
            return new ApprovalCommitTxService(
                    approvalMapper, userMapper, deviceMapper, verificationCodeService, sseEventPublisher);
        }

        @Bean
        ApprovalService approvalService(ApprovalCommitTxService commitTxService) {
            return new ApprovalService(
                    approvalMapper, userMapper, deviceMapper, authService, attemptRecorder,
                    verificationCodeService, null, sseEventPublisher, commitTxService);
        }
    }

    @Test
    void approvalPhase2CommitsExecuteInsideRealSpringTransactionBoundaryAndPublishStrictlyAfterCommit() {
        try (var ctx = new AnnotationConfigApplicationContext(TxTestConfig.class)) {
            TxTestConfig cfg = ctx.getBean(TxTestConfig.class);
            ApprovalService service = ctx.getBean(ApprovalService.class);

            Long userId = 101L;
            Long approverDeviceId = 202L;
            String reqId = "apr_0123456789abcdef0123456789abcdef";
            String pendingJti = "jti_pending_01";
            String code = "482910";

            DeviceLoginApproval row = new DeviceLoginApproval();
            row.setId(55L);
            row.setRequestId(reqId);
            row.setUserId(userId);
            row.setDeviceUid("new-device-uid");
            row.setStatus("PENDING");
            row.setDecisionNonce("nonce-123");
            row.setPendingTokenJti(pendingJti);
            row.setVerificationCodeHash(AuthService.hashVerificationCode(reqId, code));
            row.setExpiresAt(LocalDateTime.now().plusMinutes(5));

            Device approver = new Device();
            approver.setId(approverDeviceId);
            approver.setUserId(userId);
            approver.setDeviceUid("trusted-device-uid");

            when(cfg.deviceMapper.existsOwnedDevice(userId, approverDeviceId)).thenReturn(true);
            when(cfg.deviceMapper.findById(approverDeviceId)).thenReturn(approver);
            when(cfg.attemptRecorder.isGloballyRateLimited(userId, null)).thenReturn(false);
            when(cfg.approvalMapper.findByRequestId(reqId)).thenReturn(row);
            when(cfg.verificationCodeService.isApprovalOtpDeliveryConfigured()).thenReturn(true);
            when(cfg.verificationCodeService.matchesForApproval(reqId, code)).thenReturn(true);

            AtomicBoolean txActiveInUserLock = new AtomicBoolean(false);
            AtomicBoolean txActiveInApprovalLock = new AtomicBoolean(false);
            AtomicBoolean txActiveInDeviceLock = new AtomicBoolean(false);
            AtomicBoolean txActiveInCas = new AtomicBoolean(false);
            AtomicBoolean syncActiveInCas = new AtomicBoolean(false);

            when(cfg.userMapper.findByIdForUpdate(userId)).thenAnswer(inv -> {
                txActiveInUserLock.set(TransactionSynchronizationManager.isActualTransactionActive());
                cfg.events.add("lock.user");
                return null;
            });
            when(cfg.approvalMapper.findByRequestIdForUpdate(reqId)).thenAnswer(inv -> {
                txActiveInApprovalLock.set(TransactionSynchronizationManager.isActualTransactionActive());
                cfg.events.add("lock.approval");
                return row;
            });
            when(cfg.deviceMapper.findByIdForUpdate(approverDeviceId)).thenAnswer(inv -> {
                txActiveInDeviceLock.set(TransactionSynchronizationManager.isActualTransactionActive());
                cfg.events.add("lock.device");
                return approver;
            });
            when(cfg.approvalMapper.resolvePendingCas(eq(55L), anyString(), any(), anyString())).thenAnswer(inv -> {
                txActiveInCas.set(TransactionSynchronizationManager.isActualTransactionActive());
                syncActiveInCas.set(TransactionSynchronizationManager.isSynchronizationActive());
                cfg.events.add("cas.resolve");
                return 1;
            });
            when(cfg.verificationCodeService.verifyAndConsumeForApproval(reqId, code)).thenReturn(true);
            org.mockito.Mockito.doAnswer(inv -> {
                cfg.events.add("sse.publish");
                return null;
            }).when(cfg.sseEventPublisher).publishApprovalResolved(eq(userId), any());

            // 1) submitDecision -> ApprovalCommitTxService.commitDecisionInStrictLockOrder
            cfg.events.clear();
            ApprovalDecisionRequest decisionReq = new ApprovalDecisionRequest();
            decisionReq.setDecision("APPROVE");
            decisionReq.setDecisionNonce("nonce-123");
            decisionReq.setVerificationCode(code);

            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            ApprovalDecisionResult res1 = service.submitDecision(userId, approverDeviceId, reqId, decisionReq);
            assertThat(res1.status()).isEqualTo("APPROVED");
            assertThat(txActiveInUserLock).isTrue();
            assertThat(txActiveInApprovalLock).isTrue();
            assertThat(txActiveInDeviceLock).isTrue();
            assertThat(txActiveInCas).isTrue();
            assertThat(syncActiveInCas).isTrue();
            assertThat(cfg.events).containsExactly(
                    "tx.begin:" + TransactionDefinition.ISOLATION_READ_COMMITTED,
                    "lock.user",
                    "lock.approval",
                    "lock.device",
                    "cas.resolve",
                    "tx.commit",
                    "sse.publish"
            );

            // 2) verifyFallbackCode -> ApprovalCommitTxService.commitFallbackApprovalInTx
            cfg.events.clear();
            txActiveInApprovalLock.set(false);
            txActiveInCas.set(false);
            UserContext.set(userId, null, "PENDING_APPROVAL", reqId, pendingJti);
            FallbackVerifyRequest fbReq = new FallbackVerifyRequest();
            fbReq.setMethod("ACCOUNT_OTP");
            fbReq.setCode(code);

            ApprovalDecisionResult res2 = service.verifyFallbackCode(userId, reqId, reqId, fbReq);
            assertThat(res2.status()).isEqualTo("APPROVED");
            assertThat(txActiveInApprovalLock).isTrue();
            assertThat(txActiveInCas).isTrue();
            assertThat(cfg.events).containsExactly(
                    "tx.begin:" + TransactionDefinition.ISOLATION_READ_COMMITTED,
                    "lock.approval",
                    "cas.resolve",
                    "tx.commit",
                    "sse.publish"
            );

            // 3) resolveByAdminConsole -> ApprovalCommitTxService.commitAdminConsoleResolveInTx
            cfg.events.clear();
            txActiveInApprovalLock.set(false);
            txActiveInCas.set(false);
            ApprovalDecisionResult res3 = service.resolveByAdminConsole(reqId, "APPROVE", code);
            assertThat(res3.status()).isEqualTo("APPROVED");
            assertThat(txActiveInApprovalLock).isTrue();
            assertThat(txActiveInCas).isTrue();
            assertThat(cfg.events).containsExactly(
                    "tx.begin:" + TransactionDefinition.ISOLATION_READ_COMMITTED,
                    "lock.approval",
                    "cas.resolve",
                    "tx.commit",
                    "sse.publish"
            );
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void loopbackAdminControllerFailsClosedWhenRedisThrowsOrReturnsFalseOrIsNullInProductionWiring() throws Exception {
        String jwtSecret = "oriva-v28-jwt-secret-key-32-bytes";
        String setupToken = "oriva-v28-setup-token-secret";
        String requestId = "apr_0123456789abcdef0123456789abcdef";
        String nonce = "fedcba9876543210fedcba9876543210";
        long ts = Instant.now().getEpochSecond();
        byte[] body = "{\"decision\":\"APPROVE\",\"verificationCode\":\"482910\"}".getBytes(StandardCharsets.UTF_8);
        String sig = InternalLoopbackAdminController.computeCanonicalHmac(
                jwtSecret, setupToken, ts, nonce, "POST",
                "/internal-admin/approvals/" + requestId + "/resolve", requestId, body);
        String header = "v1,ts=" + ts + ",nonce=" + nonce + ",sig=" + sig;

        // 1) redis != null throwing RuntimeException MUST fail closed (401) and NEVER fall back to fallbackNonces
        ApprovalService approvalService = mock(ApprovalService.class);
        StringRedisTemplate brokenRedis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(brokenRedis.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any()))
                .thenThrow(new RuntimeException("Simulated Redis outage"));

        InternalLoopbackAdminController controllerWithBrokenRedis =
                new InternalLoopbackAdminController(approvalService, new ObjectMapper(), brokenRedis);
        configureAdminController(controllerWithBrokenRedis, jwtSecret, setupToken);

        ResponseEntity<?> res = controllerWithBrokenRedis.resolve(requestId, buildLoopbackRequest(header, body));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verify(approvalService, never()).resolveByAdminConsole(anyString(), anyString(), anyString());

        // 2) redis != null returning null / false MUST fail closed (401)
        org.mockito.Mockito.doReturn(null, Boolean.FALSE)
                .when(valueOps).setIfAbsent(anyString(), anyString(), any());
        assertThat(controllerWithBrokenRedis.resolve(requestId, buildLoopbackRequest(header, body)).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(controllerWithBrokenRedis.resolve(requestId, buildLoopbackRequest(header, body)).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        verify(approvalService, never()).resolveByAdminConsole(anyString(), anyString(), anyString());

        // 3) Production constructor with redis == null ALSO fails closed (401)
        InternalLoopbackAdminController prodNoRedis =
                new InternalLoopbackAdminController(approvalService, new ObjectMapper(), null);
        configureAdminController(prodNoRedis, jwtSecret, setupToken);
        assertThat(prodNoRedis.resolve(requestId, buildLoopbackRequest(header, body)).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        verify(approvalService, never()).resolveByAdminConsole(anyString(), anyString(), anyString());

        // 4) Explicit unit-test-only fallback constructor accepts once and rejects replay
        when(approvalService.resolveByAdminConsole(requestId, "APPROVE", "482910"))
                .thenReturn(new ApprovalDecisionResult(requestId, "APPROVED", "2026-12-08T00:00:00Z"));
        InternalLoopbackAdminController testModeController =
                InternalLoopbackAdminController.forUnitTestWithInMemoryNonceFallback(approvalService, new ObjectMapper());
        configureAdminController(testModeController, jwtSecret, setupToken);
        assertThat(testModeController.resolve(requestId, buildLoopbackRequest(header, body)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(testModeController.resolve(requestId, buildLoopbackRequest(header, body)).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    private static void configureAdminController(
            InternalLoopbackAdminController controller, String jwtSecret, String setupToken) {
        ReflectionTestUtils.setField(controller, "deploymentEnabled", true);
        ReflectionTestUtils.setField(controller, "jwtSecret", jwtSecret);
        ReflectionTestUtils.setField(controller, "setupToken", setupToken);
    }

    private static MockHttpServletRequest buildLoopbackRequest(String authHeader, byte[] body) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/internal-admin/approvals/test/resolve");
        req.setRemoteAddr("127.0.0.1");
        req.addHeader("X-Oriva-Local-Admin-Auth", authHeader);
        req.setContent(body);
        return req;
    }
}
