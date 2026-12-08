package com.oriva.app.v28;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oriva.app.deploy.DeploymentWizardValidator;
import com.oriva.app.sse.EventStreamController;
import com.oriva.app.sse.SseHub;
import com.oriva.app.sse.SseLeaseManager;
import com.oriva.app.sse.SseSession;
import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import com.oriva.common.auth.DeviceOwnershipVerifier;
import com.oriva.common.auth.JwtUtil;
import com.oriva.common.auth.PendingApprovalVerifier;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression tests for Astra Findings #3 (SseLeaseManager fail-closed on Redis outage),
 * #4 (EventStreamController releasing node slot and lease on setup I/O failure),
 * and #9 (DeploymentWizardValidator trailing-slash rejection).
 */
class V28SseFailClosedAndSlotLeakTest {

    @Test
    @SuppressWarnings("unchecked")
    void sseLeaseManagerFailsClosedWhenRedisThrowsAndNeverUsesFallbackRegistry() {
        StringRedisTemplate brokenRedis = mock(StringRedisTemplate.class);
        when(brokenRedis.execute(any(), anyList(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("Simulated Redis outage on pending"));
        when(brokenRedis.execute(any(), anyList(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("Simulated Redis outage on full"));
        when(brokenRedis.hasKey(anyString()))
                .thenThrow(new RuntimeException("Simulated Redis outage on presence"));

        SseLeaseManager manager = new SseLeaseManager(brokenRedis);
        long now = System.currentTimeMillis();

        SseLeaseManager.LeaseAcquireResult pendingRes =
                manager.acquirePending(42L, "apr_0123456789abcdef0123456789abcdef", "conn-1", now);
        assertThat(pendingRes.allowed()).isFalse();
        assertThat(pendingRes.evictedConnId()).isNull();

        SseLeaseManager.LeaseAcquireResult fullRes =
                manager.acquireFull(42L, 7L, "conn-2", now);
        assertThat(fullRes.allowed()).isFalse();
        assertThat(fullRes.evictedConnId()).isNull();

        assertThat(manager.hasOnlinePresence(42L, 7L, now)).isFalse();
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void acquireFullAndReleaseExecuteSingleAtomicLuaScriptWithZeroSecondStepPresenceWindow() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(), anyList(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of("OK", ""));
        when(redis.execute(any(), anyList(), any(), any(), any()))
                .thenReturn(1L);

        SseLeaseManager manager = new SseLeaseManager(redis);
        long now = System.currentTimeMillis();

        SseLeaseManager.LeaseAcquireResult res = manager.acquireFull(42L, 7L, "conn-atomic", now);
        assertThat(res.allowed()).isTrue();

        ArgumentCaptor<DefaultRedisScript> acquireScriptCaptor = ArgumentCaptor.forClass(DefaultRedisScript.class);
        ArgumentCaptor<List> acquireKeysCaptor = ArgumentCaptor.forClass(List.class);
        verify(redis, times(1)).execute(
                acquireScriptCaptor.capture(),
                acquireKeysCaptor.capture(),
                any(), any(), any(), any(), any(), any()
        );
        // Must NEVER perform a second opsForValue().set() call outside Lua
        verify(redis, never()).opsForValue();
        assertThat(acquireKeysCaptor.getValue()).containsExactly(
                "oriva:sse:conn:user:42",
                "oriva:sse:conn:dev:42:7",
                "oriva:sse:presence:42:7"
        );
        assertThat(acquireScriptCaptor.getValue().getScriptAsString())
                .contains("redis.call('SET', presenceKey, connId, 'EX', ttlSec)");

        // Release must also execute atomically via single Lua script (never separate opsForZSet / delete)
        SseSession session = new SseSession(
                "conn-atomic", 42L, 7L, null, "jti-1", false, now + 60_000L, false, null, null, null, null);
        manager.release(session);

        ArgumentCaptor<DefaultRedisScript> releaseScriptCaptor = ArgumentCaptor.forClass(DefaultRedisScript.class);
        ArgumentCaptor<List> releaseKeysCaptor = ArgumentCaptor.forClass(List.class);
        verify(redis, times(1)).execute(
                releaseScriptCaptor.capture(),
                releaseKeysCaptor.capture(),
                any(), any(), any()
        );
        verify(redis, never()).opsForZSet();
        verify(redis, never()).delete(anyString());
        assertThat(releaseKeysCaptor.getValue()).containsExactly(
                "oriva:sse:conn:user:42",
                "oriva:sse:conn:dev:42:7",
                "oriva:sse:presence:42:7"
        );
        assertThat(releaseScriptCaptor.getValue().getScriptAsString())
                .contains("redis.call('DEL', presenceKey)");
    }

    @Test
    void eventStreamControllerReleasesNodeSlotAndLeaseWhenFlushBufferThrowsIoException() {
        JwtUtil jwtUtil = new JwtUtil("oriva-v28-sse-slot-leak-test-secret-32b", 60L);
        SseLeaseManager leaseManager = new SseLeaseManager(); // explicit Redis-less unit test
        ObjectMapper mapper = new ObjectMapper();
        DeviceOwnershipVerifier ownershipVerifier = (userId, deviceId) -> true;
        PendingApprovalVerifier pendingVerifier = (userId, apr, jti) -> System.currentTimeMillis() + 60_000L;
        SseHub sseHub = new SseHub(mapper, leaseManager, ownershipVerifier, null, null);

        try {
            EventStreamController controller = new EventStreamController(
                    jwtUtil, sseHub, leaseManager, mapper, ownershipVerifier, pendingVerifier, null, null);

            // 1) Full stream setup IOException on flushBuffer()
            String fullJwt = jwtUtil.generate(88L, 99L);
            MockHttpServletRequest fullReq = new MockHttpServletRequest("GET", "/api/v1/events");
            fullReq.addHeader("Authorization", "Bearer " + fullJwt);
            HttpServletResponse failingFlushResp = new HttpServletResponseWrapper(new MockHttpServletResponse()) {
                @Override
                public void flushBuffer() throws IOException {
                    throw new IOException("Simulated client disconnect during flushBuffer");
                }
            };

            assertThatThrownBy(() -> controller.streamEvents(fullReq, failingFlushResp))
                    .isInstanceOf(IOException.class);
            assertThat(sseHub.activeNodeSlotCount()).isZero();
            assertThat(sseHub.activeConnectionCount()).isZero();
            assertThat(leaseManager.hasOnlinePresence(88L, 99L, System.currentTimeMillis())).isFalse();

            // 2) Full stream setup IOException on getOutputStream() (after flushBuffer)
            HttpServletResponse failingStreamResp = new HttpServletResponseWrapper(new MockHttpServletResponse()) {
                @Override
                public ServletOutputStream getOutputStream() throws IOException {
                    throw new IOException("Simulated output stream failure");
                }
            };
            assertThatThrownBy(() -> controller.streamEvents(fullReq, failingStreamResp))
                    .isInstanceOf(IOException.class);
            assertThat(sseHub.activeNodeSlotCount()).isZero();
            assertThat(sseHub.activeConnectionCount()).isZero();
            assertThat(leaseManager.hasOnlinePresence(88L, 99L, System.currentTimeMillis())).isFalse();

            // 3) Pending approval stream setup IOException on flushBuffer() -> also releases node slot & pending lease
            String aprId = "apr_0123456789abcdef0123456789abcdef";
            String pendingJwt = jwtUtil.generatePendingApprovalToken(88L, aprId, "jti-pending-88", Duration.ofMinutes(2));
            MockHttpServletRequest pendingReq = new MockHttpServletRequest("GET", "/api/v1/events");
            pendingReq.addHeader("Authorization", "Bearer " + pendingJwt);

            assertThatThrownBy(() -> controller.streamEvents(pendingReq, failingFlushResp))
                    .isInstanceOf(IOException.class);
            assertThat(sseHub.activeNodeSlotCount()).isZero();
            assertThat(sseHub.activeConnectionCount()).isZero();
            // Confirm all 3 pending slots for user 88 remain available (not leaked)
            long now = System.currentTimeMillis();
            assertThat(leaseManager.acquirePending(88L, "apr_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "c1", now).allowed()).isTrue();
            assertThat(leaseManager.acquirePending(88L, "apr_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "c2", now).allowed()).isTrue();
            assertThat(leaseManager.acquirePending(88L, "apr_cccccccccccccccccccccccccccccccc", "c3", now).allowed()).isTrue();
        } finally {
            sseHub.stop();
        }
    }

    @Test
    void registerSessionRollbackAndSendConnectedFrameFailureNeverLeakOrDoubleReleaseSlots() {
        JwtUtil jwtUtil = new JwtUtil("oriva-v28-sse-slot-leak-test-secret-32b", 60L);
        SseLeaseManager leaseManager = new SseLeaseManager();
        ObjectMapper mapper = new ObjectMapper();
        DeviceOwnershipVerifier ownershipVerifier = (userId, deviceId) -> true;
        PendingApprovalVerifier pendingVerifier = (userId, apr, jti) -> System.currentTimeMillis() + 60_000L;

        // 1) deadlineScheduler.schedule() throws during registerSession -> rolls back maps, lease, and node slot cleanly
        SseHub stoppedHub = new SseHub(mapper, leaseManager, ownershipVerifier, null, null);
        stoppedHub.stop(); // shuts down deadlineScheduler so schedule() throws RejectedExecutionException
        EventStreamController stoppedController = new EventStreamController(
                jwtUtil, stoppedHub, leaseManager, mapper, ownershipVerifier, pendingVerifier, null, null);

        String fullJwt = jwtUtil.generate(101L, 202L);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/events");
        req.addHeader("Authorization", "Bearer " + fullJwt);
        MockHttpServletResponse resp = new MockHttpServletResponse();

        assertThatThrownBy(() -> stoppedController.streamEvents(req, resp))
                .isInstanceOf(RejectedExecutionException.class);
        assertThat(stoppedHub.activeNodeSlotCount()).isZero();
        assertThat(stoppedHub.activeConnectionCount()).isZero();
        assertThat(leaseManager.hasOnlinePresence(101L, 202L, System.currentTimeMillis())).isFalse();

        // 2) sendConnectedFrame throws after registerSession -> cleans up maps and releases node slot AT MOST ONCE
        // Keep one unrelated active session holding 1 node slot so a double-decrement would corrupt count to 0!
        SseHub failingFrameHub = new SseHub(mapper, leaseManager, ownershipVerifier, null, null) {
            @Override
            public boolean sendConnectedFrame(SseSession session, String serverVersion) {
                throw new IllegalStateException("Simulated sendConnectedFrame failure");
            }
        };
        try {
            assertThat(failingFrameHub.tryAcquireNodeSlot()).isTrue();
            SseSession baseline = new SseSession(
                    "baseline-1", 500L, 600L, null, "jti-b", false,
                    System.currentTimeMillis() + 60_000L, false, null, null, new ByteArrayOutputStream(), null);
            failingFrameHub.registerSession(baseline);
            assertThat(failingFrameHub.activeNodeSlotCount()).isEqualTo(1);
            assertThat(failingFrameHub.activeConnectionCount()).isEqualTo(1);

            EventStreamController controller = new EventStreamController(
                    jwtUtil, failingFrameHub, leaseManager, mapper, ownershipVerifier, pendingVerifier, null, null);

            assertThatThrownBy(() -> controller.streamEvents(req, new MockHttpServletResponse()))
                    .isInstanceOf(IllegalStateException.class);

            // Baseline session's slot and map entry MUST remain intact (1, never 0)
            assertThat(failingFrameHub.activeNodeSlotCount()).isEqualTo(1);
            assertThat(failingFrameHub.activeConnectionCount()).isEqualTo(1);

            // Even calling terminateSessionHard on baseline multiple times decrements slot at most once -> exact 0
            failingFrameHub.terminateSessionHard(baseline, "test_cleanup");
            failingFrameHub.terminateSessionHard(baseline, "test_cleanup_duplicate");
            assertThat(failingFrameHub.activeNodeSlotCount()).isZero();
            assertThat(failingFrameHub.activeConnectionCount()).isZero();
        } finally {
            failingFrameHub.stop();
        }
    }

    @Test
    void deploymentWizardValidatorRejectsMavenMirrorTrailingSlashParity() {
        assertThat(DeploymentWizardValidator.parseMavenMirrorUrl("https://mirror.example.com/repo"))
                .isEqualTo("https://mirror.example.com/repo");
        assertThatThrownBy(() -> DeploymentWizardValidator.parseMavenMirrorUrl("https://mirror.example.com/repo/"))
                .isInstanceOf(BusinessException.class)
                .extracting("code")
                .isEqualTo(ErrorCode.INVALID_PARAM.getCode());
    }
}
