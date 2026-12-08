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
import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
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
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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
    void eventStreamControllerReleasesNodeSlotAndLeaseWhenFlushBufferThrowsIoException() throws InterruptedException {
        JwtUtil jwtUtil = new JwtUtil("oriva-v28-sse-slot-leak-test-secret-32b", 60L);
        CountDownLatch pendingReleaseDone = new CountDownLatch(1);
        SseLeaseManager leaseManager = new SseLeaseManager() {
            @Override
            public void release(SseSession session) {
                super.release(session);
                if (session != null && session.isPendingApproval()) {
                    pendingReleaseDone.countDown();
                }
            }
        }; // explicit Redis-less unit test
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
            awaitCondition(() -> !leaseManager.hasOnlinePresence(88L, 99L, System.currentTimeMillis()));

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
            awaitCondition(() -> !leaseManager.hasOnlinePresence(88L, 99L, System.currentTimeMillis()));

            // 3) Pending approval stream setup IOException on flushBuffer() -> also releases node slot & pending lease
            String aprId = "apr_0123456789abcdef0123456789abcdef";
            String pendingJwt = jwtUtil.generatePendingApprovalToken(88L, aprId, "jti-pending-88", Duration.ofMinutes(2));
            MockHttpServletRequest pendingReq = new MockHttpServletRequest("GET", "/api/v1/events");
            pendingReq.addHeader("Authorization", "Bearer " + pendingJwt);

            assertThatThrownBy(() -> controller.streamEvents(pendingReq, failingFlushResp))
                    .isInstanceOf(IOException.class);
            assertThat(sseHub.activeNodeSlotCount()).isZero();
            assertThat(sseHub.activeConnectionCount()).isZero();
            assertThat(pendingReleaseDone.await(2, TimeUnit.SECONDS)).isTrue();
            // Confirm all 3 pending slots for user 88 remain available (not leaked) once async cleanup completes
            long now = System.currentTimeMillis();
            assertThat(leaseManager.acquirePending(88L, "apr_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "c1", now).allowed()).isTrue();
            assertThat(leaseManager.acquirePending(88L, "apr_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "c2", now).allowed()).isTrue();
            assertThat(leaseManager.acquirePending(88L, "apr_cccccccccccccccccccccccccccccccc", "c3", now).allowed()).isTrue();
        } finally {
            sseHub.stop();
        }
    }

    @Test
    void registerSessionRollbackAndSendConnectedFrameFailureNeverLeakOrDoubleReleaseSlots() throws InterruptedException {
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
        awaitCondition(() -> !leaseManager.hasOnlinePresence(101L, 202L, System.currentTimeMillis()));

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
    void failedSetupReleasesNodeSlotAndCompletesAsyncContextImmediatelyDespiteBlockedLeaseRelease() throws Exception {
        JwtUtil jwtUtil = new JwtUtil("oriva-v28-sse-slot-leak-test-secret-32b", 60L);
        SseLeaseManager leaseManager = new SseLeaseManager();
        ObjectMapper mapper = new ObjectMapper();
        DeviceOwnershipVerifier ownershipVerifier = (userId, deviceId) -> true;
        PendingApprovalVerifier pendingVerifier = (userId, apr, jti) -> System.currentTimeMillis() + 60_000L;

        CountDownLatch releaseEntered = new CountDownLatch(1);
        CountDownLatch allowReleaseFinish = new CountDownLatch(1);
        leaseManager.setCleanupDelayHookForTest(uid -> {
            releaseEntered.countDown();
            try {
                allowReleaseFinish.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });

        SseHub sseHub = new SseHub(mapper, leaseManager, ownershipVerifier, null, null);
        try {
            EventStreamController controller = new EventStreamController(
                    jwtUtil, sseHub, leaseManager, mapper, ownershipVerifier, pendingVerifier, null, null);

            // Case 1: createdSession == null (startAsync succeeds, then getOutputStream throws)
            String fullJwt = jwtUtil.generate(188L, 199L);
            MockHttpServletRequest req1 = new MockHttpServletRequest("GET", "/api/v1/events");
            req1.setAsyncSupported(true);
            req1.addHeader("Authorization", "Bearer " + fullJwt);
            HttpServletResponse resp1 = new HttpServletResponseWrapper(new MockHttpServletResponse()) {
                @Override
                public ServletOutputStream getOutputStream() throws IOException {
                    throw new IOException("Simulated getOutputStream failure after startAsync");
                }
            };

            long t0 = System.nanoTime();
            assertThatThrownBy(() -> controller.streamEvents(req1, resp1))
                    .isInstanceOf(IOException.class);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            assertThat(elapsedMs).isLessThan(1_000L);
            assertThat(sseHub.activeNodeSlotCount()).isZero();
            AsyncContext ctx1 = req1.getAsyncContext();
            assertThat(ctx1).isNotNull();
            assertThat(req1.isAsyncStarted()).isFalse();
            assertThat(releaseEntered.await(2, TimeUnit.SECONDS)).isTrue();
            // Lease is still held while release() blocks, yet slot & asyncContext already completed!
            assertThat(leaseManager.hasOnlinePresence(188L, 199L, System.currentTimeMillis())).isTrue();

            allowReleaseFinish.countDown();
            awaitCondition(() -> !leaseManager.hasOnlinePresence(188L, 199L, System.currentTimeMillis()));

            // Case 2: createdSession != null (registerSession throws after startAsync + addListener)
            CountDownLatch releaseEntered2 = new CountDownLatch(1);
            CountDownLatch allowReleaseFinish2 = new CountDownLatch(1);
            leaseManager.setCleanupDelayHookForTest(uid -> {
                releaseEntered2.countDown();
                try {
                    allowReleaseFinish2.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });

            SseHub failingRegisterHub = new SseHub(mapper, leaseManager, ownershipVerifier, null, null) {
                @Override
                public void registerSession(SseSession session) {
                    throw new IllegalStateException("Simulated registerSession failure");
                }
            };
            try {
                EventStreamController controller2 = new EventStreamController(
                        jwtUtil, failingRegisterHub, leaseManager, mapper, ownershipVerifier, pendingVerifier, null, null);
                MockHttpServletRequest req2 = new MockHttpServletRequest("GET", "/api/v1/events");
                req2.setAsyncSupported(true);
                req2.addHeader("Authorization", "Bearer " + fullJwt);

                assertThatThrownBy(() -> controller2.streamEvents(req2, new MockHttpServletResponse()))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(failingRegisterHub.activeNodeSlotCount()).isZero();
                assertThat(failingRegisterHub.activeConnectionCount()).isZero();
                assertThat(req2.isAsyncStarted()).isFalse();
                assertThat(releaseEntered2.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(leaseManager.hasOnlinePresence(188L, 199L, System.currentTimeMillis())).isTrue();

                allowReleaseFinish2.countDown();
                awaitCondition(() -> !leaseManager.hasOnlinePresence(188L, 199L, System.currentTimeMillis()));
            } finally {
                failingRegisterHub.stop();
            }
        } finally {
            leaseManager.setCleanupDelayHookForTest(null);
            sseHub.stop();
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void refreshExecutesAtomicLuaScriptAndNeverRecreatesReleasedLeases() {
        // 1) Redis path: refresh executes single Lua script checking ZSCORE, never opsForZSet/opsForValue
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(DefaultRedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(1L);

        SseLeaseManager redisManager = new SseLeaseManager(redis);
        long now = System.currentTimeMillis();
        SseSession fullSession = new SseSession(
                "conn-full", 42L, 7L, null, "jti-1", false, now + 60_000L, false, null, null, null, null);
        SseSession pendingSession = new SseSession(
                "conn-pend", 42L, null, "apr_0123456789abcdef0123456789abcdef", "jti-2", true,
                now + 60_000L, false, null, null, null, null);

        redisManager.refresh(fullSession, now);
        redisManager.refresh(pendingSession, now);

        ArgumentCaptor<DefaultRedisScript> scriptCaptor = ArgumentCaptor.forClass(DefaultRedisScript.class);
        ArgumentCaptor<List> keysCaptor = ArgumentCaptor.forClass(List.class);
        verify(redis, times(2)).execute(scriptCaptor.capture(), keysCaptor.capture(), any(), any(), any(), any());
        verify(redis, never()).opsForZSet();
        verify(redis, never()).opsForValue();
        verify(redis, never()).expire(anyString(), any());

        assertThat(scriptCaptor.getAllValues().get(0).getScriptAsString()).contains("ZSCORE");
        assertThat(scriptCaptor.getAllValues().get(1).getScriptAsString()).contains("ZSCORE");
        assertThat(keysCaptor.getAllValues().get(0)).containsExactly(
                "oriva:sse:conn:user:42",
                "oriva:sse:conn:dev:42:7",
                "oriva:sse:presence:42:7"
        );
        assertThat(keysCaptor.getAllValues().get(1)).containsExactly(
                "oriva:sse:conn:apr:42",
                "oriva:sse:conn:user:42"
        );

        // 2) Fallback AtomicLeaseRegistry path: refresh after release must NOT recreate leases
        SseLeaseManager localManager = new SseLeaseManager();
        assertThat(localManager.acquireFull(42L, 7L, "conn-full", now).allowed()).isTrue();
        assertThat(localManager.acquirePending(42L, "apr_0123456789abcdef0123456789abcdef", "conn-pend", now).allowed())
                .isTrue();

        localManager.release(fullSession);
        localManager.release(pendingSession);

        localManager.refresh(fullSession, now + 10_000L);
        localManager.refresh(pendingSession, now + 10_000L);

        assertThat(localManager.hasOnlinePresence(42L, 7L, now + 10_000L)).isFalse();
        // Verify pending quota was NOT recreated either (all 3 APR slots still free)
        assertThat(localManager.acquirePending(42L, "apr_11111111111111111111111111111111", "p1", now + 10_000L).allowed()).isTrue();
        assertThat(localManager.acquirePending(42L, "apr_22222222222222222222222222222222", "p2", now + 10_000L).allowed()).isTrue();
        assertThat(localManager.acquirePending(42L, "apr_33333333333333333333333333333333", "p3", now + 10_000L).allowed()).isTrue();
    }

    @Test
    void heartbeatOnlyRefreshesLeaseAfterSuccessfulFlushAndNeverOnFailedWrite() throws Exception {
        AtomicInteger refreshCount = new AtomicInteger(0);
        SseLeaseManager trackingLeaseManager = new SseLeaseManager() {
            @Override
            public void refresh(SseSession session, long nowMs) {
                refreshCount.incrementAndGet();
                super.refresh(session, nowMs);
            }
        };
        SseHub sseHub = new SseHub(new ObjectMapper(), trackingLeaseManager, (u, d) -> true, null, null);
        Method sendHeartbeatsMethod = SseHub.class.getDeclaredMethod("sendHeartbeats");
        sendHeartbeatsMethod.setAccessible(true);

        try {
            long now = System.currentTimeMillis();

            // 1) Blocking flush: refresh MUST NOT be called until write+flush succeed
            CountDownLatch flushEntered = new CountDownLatch(1);
            CountDownLatch allowFlushComplete = new CountDownLatch(1);
            AtomicBoolean flushed = new AtomicBoolean(false);
            OutputStream gatedOut = new ServletOutputStream() {
                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setWriteListener(WriteListener writeListener) {
                }

                @Override
                public void write(int b) {
                }

                @Override
                public void flush() throws IOException {
                    flushEntered.countDown();
                    try {
                        allowFlushComplete.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted", e);
                    }
                    flushed.set(true);
                }
            };

            assertThat(trackingLeaseManager.acquireFull(301L, 11L, "hb-ok", now).allowed()).isTrue();
            SseSession okSession = new SseSession(
                    "hb-ok", 301L, 11L, null, "jti-ok", false, now + 60_000L, false, null, null, gatedOut, null);
            sseHub.registerSession(okSession);

            sendHeartbeatsMethod.invoke(sseHub);
            assertThat(flushEntered.await(2, TimeUnit.SECONDS)).isTrue();
            // While flush is still blocked, refresh MUST NOT have been invoked yet
            assertThat(flushed.get()).isFalse();
            assertThat(refreshCount.get()).isZero();

            allowFlushComplete.countDown();
            awaitCondition(() -> refreshCount.get() == 1);
            assertThat(flushed.get()).isTrue();

            sseHub.terminateSessionHard(okSession, "done");

            // 2) Failing write/flush: refresh MUST NEVER be called
            OutputStream failingOut = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    throw new IOException("Simulated write failure");
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    throw new IOException("Simulated write failure");
                }
            };
            assertThat(trackingLeaseManager.acquireFull(302L, 12L, "hb-fail", now).allowed()).isTrue();
            SseSession failingSession = new SseSession(
                    "hb-fail", 302L, 12L, null, "jti-fail", false, now + 60_000L, false, null, null, failingOut, null);
            sseHub.registerSession(failingSession);

            int beforeFail = refreshCount.get();
            sendHeartbeatsMethod.invoke(sseHub);
            awaitCondition(failingSession::isClosed);
            Thread.sleep(50L);
            assertThat(refreshCount.get()).isEqualTo(beforeFail);
        } finally {
            sseHub.stop();
        }
    }

    @Test
    void concurrentRegisterSessionAndDetachFromMemoryNeverOrphansActiveUserSession() throws Exception {
        SseLeaseManager leaseManager = new SseLeaseManager();
        SseHub sseHub = new SseHub(new ObjectMapper(), leaseManager, (u, d) -> true, null, null);
        long userId = 777L;

        try (var exec = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 400; i++) {
                long oldDeviceId = 1000L + i * 2L;
                long liveDeviceId = oldDeviceId + 1L;
                long exp = System.currentTimeMillis() + 60_000L;

                SseSession oldSession = new SseSession(
                        "old-" + i, userId, oldDeviceId, null, "jti-old-" + i, false,
                        exp, false, null, null, new ByteArrayOutputStream(), null);
                SseSession liveSession = new SseSession(
                        "live-" + i, userId, liveDeviceId, null, "jti-live-" + i, false,
                        exp, false, null, null, new ByteArrayOutputStream(), null);

                sseHub.registerSession(oldSession);

                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<?> f1 = exec.submit(() -> {
                    barrier.await(2, TimeUnit.SECONDS);
                    sseHub.detachFromMemory(oldSession);
                    return null;
                });
                Future<?> f2 = exec.submit(() -> {
                    barrier.await(2, TimeUnit.SECONDS);
                    sseHub.registerSession(liveSession);
                    return null;
                });
                f1.get(5, TimeUnit.SECONDS);
                f2.get(5, TimeUnit.SECONDS);

                // If liveSession was orphaned from sessionsByUser, publishDeviceRevoked would miss it!
                sseHub.publishDeviceRevoked(userId, liveDeviceId, "UNBOUND_BY_USER");
                assertThat(liveSession.isClosed())
                        .as("Iteration %d: liveSession must never be orphaned from sessionsByUser", i)
                        .isTrue();
                assertThat(sseHub.activeConnectionCount()).isZero();
            }
        } finally {
            sseHub.stop();
        }
    }

    @Test
    void rejectedExecutorFallbackReleasesLeaseAsynchronouslyWithoutBlockingRequestThread() throws Exception {
        JwtUtil jwtUtil = new JwtUtil("oriva-v28-sse-slot-leak-test-secret-32b", 60L);
        SseLeaseManager leaseManager = new SseLeaseManager();
        ObjectMapper mapper = new ObjectMapper();
        DeviceOwnershipVerifier ownershipVerifier = (userId, deviceId) -> true;
        PendingApprovalVerifier pendingVerifier = (userId, apr, jti) -> System.currentTimeMillis() + 60_000L;

        CountDownLatch releaseEntered = new CountDownLatch(1);
        AtomicInteger releaseCount = new AtomicInteger(0);
        leaseManager.setCleanupDelayHookForTest(uid -> {
            releaseEntered.countDown();
            try {
                Thread.sleep(2_100L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            releaseCount.incrementAndGet();
        });

        SseHub stoppedHub = new SseHub(mapper, leaseManager, ownershipVerifier, null, null);
        stoppedHub.stop(); // shuts down deadlineScheduler and redisLeaseCleanupExecutor
        try {
            EventStreamController stoppedController = new EventStreamController(
                    jwtUtil, stoppedHub, leaseManager, mapper, ownershipVerifier, pendingVerifier, null, null);

            String fullJwt = jwtUtil.generate(201L, 302L);
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/events");
            req.addHeader("Authorization", "Bearer " + fullJwt);
            MockHttpServletResponse resp = new MockHttpServletResponse();

            long t0 = System.nanoTime();
            assertThatThrownBy(() -> stoppedController.streamEvents(req, resp))
                    .isInstanceOf(RejectedExecutionException.class);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            assertThat(elapsedMs).isLessThan(1_000L);
            assertThat(stoppedHub.activeNodeSlotCount()).isZero();
            assertThat(stoppedHub.activeConnectionCount()).isZero();
            assertThat(releaseEntered.await(2, TimeUnit.SECONDS)).isTrue();
            // Still blocked on fallback daemon thread while request thread already returned
            assertThat(leaseManager.hasOnlinePresence(201L, 302L, System.currentTimeMillis())).isTrue();

            awaitCondition(() -> !leaseManager.hasOnlinePresence(201L, 302L, System.currentTimeMillis()), 5_000L);
            assertThat(releaseCount.get()).isEqualTo(1);
            // Quota slot was also released cleanly
            assertThat(leaseManager.acquireFull(201L, 302L, "reacquire-after-fallback", System.currentTimeMillis())
                    .allowed()).isTrue();
        } finally {
            leaseManager.setCleanupDelayHookForTest(null);
        }
    }

    @Test
    void stopDrainsAcceptedAndQueuedLeaseReleasesBeforeReturning() {
        SseLeaseManager leaseManager = new SseLeaseManager();
        AtomicInteger releasedCount = new AtomicInteger(0);
        leaseManager.setCleanupDelayHookForTest(uid -> {
            try {
                Thread.sleep(100L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            releasedCount.incrementAndGet();
        });

        SseHub sseHub = new SseHub(new ObjectMapper(), leaseManager, (u, d) -> true, null, null);
        try {
            long userId = 401L;
            long now = System.currentTimeMillis();
            // Fill MAX_TOTAL_PER_USER (16) across 6 devices (up to 3 per device) so 4 cleanup threads
            // must process both in-flight and queued release jobs during stop().
            for (int i = 0; i < SseLeaseManager.MAX_TOTAL_PER_USER; i++) {
                long deviceId = 500L + (i / SseLeaseManager.MAX_FULL_PER_DEVICE);
                String connId = "drain-conn-" + i;
                assertThat(sseHub.tryAcquireNodeSlot()).isTrue();
                assertThat(leaseManager.acquireFull(userId, deviceId, connId, now).allowed()).isTrue();
                SseSession session = new SseSession(
                        connId, userId, deviceId, null, "jti-drain-" + i, false,
                        now + 60_000L, false, null, null, new ByteArrayOutputStream(), null);
                sseHub.registerSession(session);
            }
            assertThat(leaseManager.acquireFull(userId, 999L, "quota-full-check", now).allowed()).isFalse();

            sseHub.stop();

            // Immediately upon stop() returning, all 16 releases must be complete with zero presence and zero quota used
            assertThat(releasedCount.get()).isEqualTo(SseLeaseManager.MAX_TOTAL_PER_USER);
            assertThat(sseHub.activeNodeSlotCount()).isZero();
            assertThat(sseHub.activeConnectionCount()).isZero();
            long afterStop = System.currentTimeMillis();
            for (int d = 0; d < 6; d++) {
                assertThat(leaseManager.hasOnlinePresence(userId, 500L + d, afterStop)).isFalse();
            }
            for (int i = 0; i < SseLeaseManager.MAX_TOTAL_PER_USER; i++) {
                long deviceId = 600L + (i / SseLeaseManager.MAX_FULL_PER_DEVICE);
                assertThat(leaseManager.acquireFull(userId, deviceId, "post-stop-" + i, afterStop).allowed())
                        .isTrue();
            }
        } finally {
            leaseManager.setCleanupDelayHookForTest(null);
            sseHub.stop();
        }
    }

    @Test
    void resetCleanupDispatchedAllowsRetryWhenFallbackCapIsReached() {
        SseLeaseManager leaseManager = new SseLeaseManager();
        SseHub stoppedHub = new SseHub(new ObjectMapper(), leaseManager, (u, d) -> true, null, null);
        stoppedHub.stop();

        CountDownLatch blockFallbacks = new CountDownLatch(1);
        CountDownLatch allFallbacksEntered = new CountDownLatch(64);
        leaseManager.setCleanupDelayHookForTest(uid -> {
            allFallbacksEntered.countDown();
            try {
                blockFallbacks.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });

        try {
            long now = System.currentTimeMillis();
            for (int i = 0; i < 64; i++) {
                SseSession s = new SseSession(
                        "cap-" + i, 700L + i, 1L, null, "jti-" + i, false,
                        now + 60_000L, false, null, null, null, null);
                stoppedHub.dispatchLeaseReleaseAsync(s);
            }
            assertThat(allFallbacksEntered.await(2, TimeUnit.SECONDS)).isTrue();

            // 65th rejected cleanup hits the 64-thread cap -> must reset cleanupDispatched so future retry is not lost
            SseSession overflowSession = new SseSession(
                    "cap-overflow", 888L, 1L, null, "jti-overflow", false,
                    now + 60_000L, false, null, null, null, null);
            assertThat(leaseManager.acquireFull(888L, 1L, "cap-overflow", now).allowed()).isTrue();
            stoppedHub.dispatchLeaseReleaseAsync(overflowSession);
            assertThat(overflowSession.markCleanupDispatched()).isTrue();
            overflowSession.resetCleanupDispatched();

            blockFallbacks.countDown();
            // After fallback threads finish and release cap slots, dispatching again succeeds
            awaitCondition(() -> {
                stoppedHub.dispatchLeaseReleaseAsync(overflowSession);
                return !leaseManager.hasOnlinePresence(888L, 1L, System.currentTimeMillis());
            });
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(ex);
        } finally {
            blockFallbacks.countDown();
            leaseManager.setCleanupDelayHookForTest(null);
        }
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition) throws InterruptedException {
        awaitCondition(condition, 2_000L);
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        assertThat(condition.getAsBoolean()).isTrue();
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
