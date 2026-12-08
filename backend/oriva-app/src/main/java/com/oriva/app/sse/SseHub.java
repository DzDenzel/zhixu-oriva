package com.oriva.app.sse;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oriva.common.SseEventPublisher;
import com.oriva.common.auth.DeviceOwnershipVerifier;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 鉴权 SSE 实时事件中心（内存会话注册表、Redis Pub/Sub 跨节点总线、零轮询精确截止、25s 心跳与异步非阻塞 Redis 释放）。
 */
@Component
public class SseHub implements SseEventPublisher, MessageListener {

    private static final Logger log = LoggerFactory.getLogger(SseHub.class);

    public static final String REDIS_CHANNEL_PREFIX = "oriva:sse:user:";
    public static final String REDIS_GLOBAL_RELEASE_CHANNEL = "oriva:sse:global:release";
    public static final long HEARTBEAT_INTERVAL_MS = 25_000L;
    private static final int MAX_SHUTDOWN_FALLBACK_CLEANUPS = 64;

    private final String nodeId = "node-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private final ObjectMapper objectMapper;
    private final SseLeaseManager leaseManager;
    private final DeviceOwnershipVerifier deviceOwnershipVerifier;
    private final StringRedisTemplate redis;
    private final RedisConnectionFactory redisConnectionFactory;

    @Value("${oriva.sse.max-node-connections:2048}")
    private int maxNodeConnections = 2048;

    private final AtomicInteger activeNodeConnections = new AtomicInteger(0);
    private final AtomicInteger shutdownFallbackCleanupCount = new AtomicInteger(0);
    private final ConcurrentHashMap<String, SseSession> sessionsByConnId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Set<SseSession>> sessionsByUser = new ConcurrentHashMap<>();

    private final ScheduledThreadPoolExecutor deadlineScheduler;
    private final ScheduledExecutorService abortScheduler;
    private final ExecutorService writerExecutor;
    private final ExecutorService redisLeaseCleanupExecutor;
    private volatile RedisMessageListenerContainer pubSubContainer;

    @Autowired
    public SseHub(
            ObjectMapper objectMapper,
            SseLeaseManager leaseManager,
            @Autowired(required = false) DeviceOwnershipVerifier deviceOwnershipVerifier,
            @Autowired(required = false) StringRedisTemplate redis,
            @Autowired(required = false) RedisConnectionFactory redisConnectionFactory) {
        this.objectMapper = objectMapper;
        this.leaseManager = leaseManager;
        this.deviceOwnershipVerifier = deviceOwnershipVerifier;
        this.redis = redis;
        this.redisConnectionFactory = redisConnectionFactory;

        this.deadlineScheduler = new ScheduledThreadPoolExecutor(2, r -> {
            Thread t = new Thread(r, "oriva-sse-deadline");
            t.setDaemon(true);
            return t;
        });
        this.deadlineScheduler.setRemoveOnCancelPolicy(true);

        this.abortScheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "oriva-sse-abort");
            t.setDaemon(true);
            return t;
        });
        this.writerExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "oriva-sse-writer");
            t.setDaemon(true);
            return t;
        });
        this.redisLeaseCleanupExecutor = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "oriva-sse-redis-cleanup");
            t.setDaemon(true);
            return t;
        });
    }

    @PostConstruct
    public void start() {
        deadlineScheduler.scheduleAtFixedRate(
                this::sendHeartbeats,
                HEARTBEAT_INTERVAL_MS,
                HEARTBEAT_INTERVAL_MS,
                TimeUnit.MILLISECONDS
        );
        if (redisConnectionFactory != null) {
            try {
                RedisMessageListenerContainer container = new RedisMessageListenerContainer();
                container.setConnectionFactory(redisConnectionFactory);
                container.addMessageListener(this, new PatternTopic(REDIS_CHANNEL_PREFIX + "*"));
                container.addMessageListener(this, new PatternTopic(REDIS_GLOBAL_RELEASE_CHANNEL));
                container.afterPropertiesSet();
                container.start();
                this.pubSubContainer = container;
            } catch (Exception ex) {
                log.warn("SSE Redis Pub/Sub listener not started, falling back to local hub only: {}", ex.getMessage());
            }
        }
    }

    @PreDestroy
    public void stop() {
        for (SseSession session : List.copyOf(sessionsByConnId.values())) {
            terminateSessionHard(session, "shutdown");
        }
        if (pubSubContainer != null) {
            try {
                pubSubContainer.stop();
                pubSubContainer.destroy();
            } catch (Exception ignored) {
            }
        }
        deadlineScheduler.shutdownNow();
        abortScheduler.shutdownNow();
        writerExecutor.shutdownNow();
        redisLeaseCleanupExecutor.shutdown();
        try {
            if (!redisLeaseCleanupExecutor.awaitTermination(3, TimeUnit.SECONDS)) {
                redisLeaseCleanupExecutor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            redisLeaseCleanupExecutor.shutdownNow();
        }
    }

    public String getNodeId() {
        return nodeId;
    }

    public boolean tryAcquireNodeSlot() {
        while (true) {
            int current = activeNodeConnections.get();
            if (current >= maxNodeConnections) {
                return false;
            }
            if (activeNodeConnections.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    public void releaseNodeSlot() {
        activeNodeConnections.updateAndGet(c -> Math.max(0, c - 1));
    }

    public void releaseNodeSlotOnce(SseSession session) {
        if (session == null || session.markNodeSlotReleased()) {
            releaseNodeSlot();
        }
    }

    public int activeNodeSlotCount() {
        return activeNodeConnections.get();
    }

    public void registerSession(SseSession session) {
        sessionsByConnId.put(session.getConnId(), session);
        sessionsByUser.compute(session.getUserId(), (k, set) -> {
            Set<SseSession> target = (set != null) ? set : ConcurrentHashMap.newKeySet();
            target.add(session);
            return target;
        });
        try {
            long delayMs = Math.max(0L, session.getHardExpiresAtMs() - System.currentTimeMillis());
            String reason = session.isTtlLimitedByRotation() ? "ttl_rotate" : "token_expired";
            ScheduledFuture<?> future = deadlineScheduler.schedule(
                    () -> terminateSessionHard(session, reason),
                    delayMs,
                    TimeUnit.MILLISECONDS
            );
            session.setDeadlineFuture(future);
            if (session.isClosed()) {
                future.cancel(false);
                detachFromMemory(session);
            }
        } catch (Throwable ex) {
            detachFromMemory(session);
            throw ex;
        }
    }

    public void detachFromMemory(SseSession session) {
        sessionsByConnId.remove(session.getConnId());
        sessionsByUser.computeIfPresent(session.getUserId(), (k, set) -> {
            set.remove(session);
            return set.isEmpty() ? null : set;
        });
    }

    public void dispatchLeaseReleaseAsync(SseSession session) {
        if (session == null || !session.markCleanupDispatched()) {
            return;
        }
        Runnable cleanupTask = () -> {
            try {
                leaseManager.release(session);
            } catch (Throwable ignored) {
            }
        };
        try {
            redisLeaseCleanupExecutor.execute(cleanupTask);
        } catch (RejectedExecutionException ex) {
            if (!dispatchShutdownFallbackCleanup(cleanupTask)) {
                session.resetCleanupDispatched();
            }
        } catch (Throwable ex) {
            session.resetCleanupDispatched();
        }
    }

    private boolean dispatchShutdownFallbackCleanup(Runnable cleanupTask) {
        while (true) {
            int active = shutdownFallbackCleanupCount.get();
            if (active >= MAX_SHUTDOWN_FALLBACK_CLEANUPS) {
                log.warn("SSE shutdown fallback lease cleanup cap ({}) reached; skipping async release",
                        MAX_SHUTDOWN_FALLBACK_CLEANUPS);
                return false;
            }
            if (shutdownFallbackCleanupCount.compareAndSet(active, active + 1)) {
                break;
            }
        }
        try {
            Thread t = new Thread(() -> {
                try {
                    cleanupTask.run();
                } finally {
                    shutdownFallbackCleanupCount.decrementAndGet();
                }
            }, "oriva-sse-redis-cleanup-fallback");
            t.setDaemon(true);
            t.start();
            return true;
        } catch (Throwable ex) {
            shutdownFallbackCleanupCount.decrementAndGet();
            log.warn("SSE shutdown fallback lease cleanup thread start failed: {}", ex.toString());
            return false;
        }
    }

    public int activeConnectionCount() {
        return sessionsByConnId.size();
    }

    public void terminateSessionHard(SseSession session, String reason) {
        if (session == null) {
            return;
        }
        String terminalFrame = buildTerminalFrame(reason, session.getDeviceId());
        terminateSessionWithTerminalFrame(session, reason, terminalFrame);
    }

    public void terminateSessionWithTerminalFrame(SseSession session, String reason, String terminalFrame) {
        if (session == null) {
            return;
        }
        session.executeHardShutdownStep1And2(
                reason,
                terminalFrame,
                writerExecutor,
                abortScheduler,
                () -> {
                    detachFromMemory(session);
                    releaseNodeSlotOnce(session);
                    dispatchLeaseReleaseAsync(session);
                }
        );
    }

    public void dispatchEvict(long userId, String evictedConnId) {
        if (evictedConnId == null || evictedConnId.isBlank()) {
            return;
        }
        SseSession local = sessionsByConnId.get(evictedConnId);
        if (local != null) {
            terminateSessionHard(local, "replaced");
            return;
        }
        publishToRedis(REDIS_CHANNEL_PREFIX + userId, Map.of(
                "originNodeId", nodeId,
                "kind", "sse.evict",
                "userId", userId,
                "evictedConnId", evictedConnId
        ));
    }

    @Override
    public void publishSyncNudge(Long userId, Long sourceDeviceId, List<String> domains) {
        if (userId == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("domains", domains == null ? List.of() : domains);
        payload.put("sourceDeviceId", sourceDeviceId);
        payload.put("revisionHint", System.currentTimeMillis());

        deliverUserEventLocally(userId, "sync.nudge", null, payload);
        publishToRedis(REDIS_CHANNEL_PREFIX + userId, Map.of(
                "originNodeId", nodeId,
                "kind", "event",
                "eventType", "sync.nudge",
                "userId", userId,
                "payload", payload
        ));
    }

    @Override
    public void publishApprovalRequested(Long userId, ApprovalRequestedPayload req) {
        if (userId == null || req == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", req.requestId());
        payload.put("newDeviceName", req.newDeviceName());
        payload.put("platform", req.platform());
        payload.put("loginAt", req.loginAt());
        payload.put("ip", req.ip());
        payload.put("coarseLocation", req.coarseLocation());
        payload.put("verificationCode", req.verificationCode());
        payload.put("decisionNonce", req.decisionNonce());
        payload.put("expiresAt", req.expiresAt());
        payload.put("expiresInSec", req.expiresInSec());

        deliverUserEventLocally(userId, "device.approval.requested", null, payload);
        publishToRedis(REDIS_CHANNEL_PREFIX + userId, Map.of(
                "originNodeId", nodeId,
                "kind", "event",
                "eventType", "device.approval.requested",
                "userId", userId,
                "payload", payload
        ));
    }

    @Override
    public void publishApprovalResolved(Long userId, ApprovalResolvedPayload res) {
        if (userId == null || res == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", res.requestId());
        payload.put("status", res.status());
        payload.put("resolvedByDeviceId", res.resolvedByDeviceId());
        payload.put("resolvedAt", res.resolvedAt());

        deliverUserEventLocally(userId, "device.approval.resolved", null, payload);
        publishToRedis(REDIS_CHANNEL_PREFIX + userId, Map.of(
                "originNodeId", nodeId,
                "kind", "event",
                "eventType", "device.approval.resolved",
                "userId", userId,
                "payload", payload
        ));
    }

    @Override
    public void publishDeviceRevoked(Long userId, Long revokedDeviceId, String reason) {
        if (userId == null || revokedDeviceId == null) {
            return;
        }
        String effectiveReason = (reason == null || reason.isBlank()) ? "UNBOUND_BY_USER" : reason;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revokedDeviceId", revokedDeviceId);
        payload.put("reason", effectiveReason);

        deliverDeviceRevokedLocally(userId, revokedDeviceId, payload);
        publishToRedis(REDIS_CHANNEL_PREFIX + userId, Map.of(
                "originNodeId", nodeId,
                "kind", "device.revoked",
                "userId", userId,
                "revokedDeviceId", revokedDeviceId,
                "payload", payload
        ));
    }

    @Override
    public void publishReleaseUpdated(String serverVersion, String recommendedClientVersion) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("serverVersion", serverVersion);
        payload.put("recommendedClientVersion", recommendedClientVersion);

        for (SseSession session : List.copyOf(sessionsByConnId.values())) {
            if (!session.isPendingApproval()) {
                sendEventToSession(session, "release.updated", payload);
            }
        }
        publishToRedis(REDIS_GLOBAL_RELEASE_CHANNEL, Map.of(
                "originNodeId", nodeId,
                "kind", "release.updated",
                "payload", payload
        ));
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        if (message == null || message.getBody() == null) {
            return;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> envelope = objectMapper.readValue(message.getBody(), Map.class);
            String origin = stringVal(envelope.get("originNodeId"));
            if (nodeId.equals(origin)) {
                return;
            }
            String kind = stringVal(envelope.get("kind"));
            if ("release.updated".equals(kind)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = (Map<String, Object>) envelope.get("payload");
                for (SseSession session : List.copyOf(sessionsByConnId.values())) {
                    if (!session.isPendingApproval() && payload != null) {
                        sendEventToSession(session, "release.updated", payload);
                    }
                }
                return;
            }
            Long userId = toLong(envelope.get("userId"));
            if (userId == null) {
                return;
            }
            if ("sse.evict".equals(kind)) {
                String evictedConnId = stringVal(envelope.get("evictedConnId"));
                SseSession target = evictedConnId == null ? null : sessionsByConnId.get(evictedConnId);
                if (target != null) {
                    terminateSessionHard(target, "replaced");
                }
            } else if ("device.revoked".equals(kind)) {
                Long revokedDeviceId = toLong(envelope.get("revokedDeviceId"));
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = (Map<String, Object>) envelope.get("payload");
                if (revokedDeviceId != null && payload != null) {
                    deliverDeviceRevokedLocally(userId, revokedDeviceId, payload);
                }
            } else if ("event".equals(kind)) {
                String eventType = stringVal(envelope.get("eventType"));
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = (Map<String, Object>) envelope.get("payload");
                if (eventType != null && payload != null) {
                    deliverUserEventLocally(userId, eventType, null, payload);
                }
            }
        } catch (Exception ex) {
            log.debug("Ignored malformed SSE Redis pubsub message: {}", ex.getMessage());
        }
    }

    public boolean sendConnectedFrame(SseSession session, String serverVersion) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("heartbeatSec", 25);
        payload.put("sessionStatus", session.isPendingApproval() ? "PENDING_APPROVAL" : "ACTIVE");
        payload.put("serverVersion", serverVersion);
        String frame = "retry: 3000\n" + formatEventFrame("connected", session.getUserId(), session.getDeviceId(), payload);
        return session.enqueueFrame(frame, writerExecutor, abortScheduler, this);
    }

    private void deliverUserEventLocally(long userId, String eventType, Long onlyDeviceId, Map<String, Object> payload) {
        Set<SseSession> sessions = sessionsByUser.get(userId);
        if (sessions == null || sessions.isEmpty()) {
            return;
        }
        String requestId = "device.approval.resolved".equals(eventType) ? stringVal(payload.get("requestId")) : null;
        for (SseSession session : List.copyOf(sessions)) {
            if (session.isClosed()) {
                continue;
            }
            if (session.isPendingApproval()) {
                // Pending streams strictly receive ONLY device.approval.resolved matching their exact apr
                if ("device.approval.resolved".equals(eventType)
                        && requestId != null
                        && requestId.equals(session.getApr())) {
                    String frame = formatEventFrame(eventType, session.getUserId(), session.getDeviceId(), payload);
                    terminateSessionWithTerminalFrame(session, "approval_resolved", frame);
                }
                continue;
            }
            if (onlyDeviceId != null && !onlyDeviceId.equals(session.getDeviceId())) {
                continue;
            }
            // Real-time DB recheck before sensitive events on full streams
            if (("device.approval.requested".equals(eventType) || "sync.nudge".equals(eventType))
                    && deviceOwnershipVerifier != null) {
                Long did = session.getDeviceId();
                if (did == null || !deviceOwnershipVerifier.existsOwnedDevice(userId, did)) {
                    terminateSessionHard(session, "device_revoked");
                    continue;
                }
            }
            sendEventToSession(session, eventType, payload);
        }
    }

    private void deliverDeviceRevokedLocally(long userId, long revokedDeviceId, Map<String, Object> payload) {
        Set<SseSession> sessions = sessionsByUser.get(userId);
        if (sessions == null || sessions.isEmpty()) {
            return;
        }
        for (SseSession session : List.copyOf(sessions)) {
            if (session.isClosed()) {
                continue;
            }
            if (!session.isPendingApproval() && Long.valueOf(revokedDeviceId).equals(session.getDeviceId())) {
                terminateSessionHard(session, "device_revoked");
            } else if (!session.isPendingApproval()) {
                sendEventToSession(session, "device.revoked", payload);
            }
        }
    }

    private void sendEventToSession(SseSession session, String eventType, Map<String, Object> payload) {
        String frame = formatEventFrame(eventType, session.getUserId(), session.getDeviceId(), payload);
        session.enqueueFrame(frame, writerExecutor, abortScheduler, this);
    }

    private void sendHeartbeats() {
        long nowMs = System.currentTimeMillis();
        String frame = ": heartbeat " + nowMs + "\n\n";
        for (SseSession session : List.copyOf(sessionsByConnId.values())) {
            if (session.isClosed()) {
                continue;
            }
            if (nowMs >= session.getHardExpiresAtMs()) {
                terminateSessionHard(session, session.isTtlLimitedByRotation() ? "ttl_rotate" : "token_expired");
                continue;
            }
            session.enqueueFrame(frame, writerExecutor, abortScheduler, this, () -> {
                if (!session.isClosed()) {
                    leaseManager.refresh(session, System.currentTimeMillis());
                }
            });
        }
    }

    private String formatEventFrame(String eventType, long userId, Long targetDeviceId, Map<String, Object> payload) {
        String eventId = "evt_" + UUID.randomUUID().toString().replace("-", "");
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("eventId", eventId);
        envelope.put("type", eventType);
        envelope.put("occurredAt", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        envelope.put("userId", userId);
        envelope.put("targetDeviceId", targetDeviceId);
        envelope.put("payload", payload);
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            json = "{\"eventId\":\"" + eventId + "\",\"type\":\"" + eventType + "\"}";
        }
        return "id: " + eventId + "\nevent: " + eventType + "\ndata: " + json + "\n\n";
    }

    private static String buildTerminalFrame(String reason, Long deviceId) {
        if ("ttl_rotate".equals(reason) || "token_expired".equals(reason)) {
            return "event: reconnect\ndata: {\"reason\":\"" + reason + "\"}\n\n";
        }
        if ("device_revoked".equals(reason) && deviceId != null) {
            return "event: device.revoked\ndata: {\"revokedDeviceId\":" + deviceId + ",\"reason\":\"UNBOUND_BY_USER\"}\n\n";
        }
        if ("replaced".equals(reason)) {
            return ": replaced\n\n";
        }
        return null;
    }

    private void publishToRedis(String channel, Map<String, Object> message) {
        if (redis == null) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(message);
            redis.convertAndSend(channel, json);
        } catch (Exception ex) {
            log.debug("SSE Redis publish skipped: {}", ex.getMessage());
        }
    }

    private static String stringVal(Object value) {
        return value instanceof String s ? s : null;
    }

    private static Long toLong(Object value) {
        return value instanceof Number n ? n.longValue() : null;
    }
}
