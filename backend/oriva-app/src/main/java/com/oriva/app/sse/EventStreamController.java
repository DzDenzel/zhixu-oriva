package com.oriva.app.sse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oriva.common.ApiResponse;
import com.oriva.common.DeploymentMetadataProvider;
import com.oriva.common.ErrorCode;
import com.oriva.common.ServerVersionResolver;
import com.oriva.common.auth.AllowPendingApproval;
import com.oriva.common.auth.DeviceOwnershipVerifier;
import com.oriva.common.auth.JwtUtil;
import com.oriva.common.auth.PendingApprovalVerifier;
import com.oriva.common.web.ProtectedApiPreAuthFilter;
import io.jsonwebtoken.Claims;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 鉴权 SSE 实时事件流端点 {@code GET /api/v1/events}（§1.3）。
 */
@RestController
public class EventStreamController {

    private static final long MAX_SESSION_TTL_MS = 30L * 60_000L;

    private final JwtUtil jwtUtil;
    private final SseHub sseHub;
    private final SseLeaseManager leaseManager;
    private final ObjectMapper objectMapper;
    private final DeviceOwnershipVerifier deviceOwnershipVerifier;
    private final PendingApprovalVerifier pendingApprovalVerifier;
    private final DeploymentMetadataProvider metadataProvider;
    private final BuildProperties buildProperties;

    @Value("${oriva.version:}")
    private String explicitVersion;

    @Autowired
    public EventStreamController(
            JwtUtil jwtUtil,
            SseHub sseHub,
            SseLeaseManager leaseManager,
            ObjectMapper objectMapper,
            @Autowired(required = false) DeviceOwnershipVerifier deviceOwnershipVerifier,
            @Autowired(required = false) PendingApprovalVerifier pendingApprovalVerifier,
            @Autowired(required = false) DeploymentMetadataProvider metadataProvider,
            @Autowired(required = false) BuildProperties buildProperties) {
        this.jwtUtil = jwtUtil;
        this.sseHub = sseHub;
        this.leaseManager = leaseManager;
        this.objectMapper = objectMapper;
        this.deviceOwnershipVerifier = deviceOwnershipVerifier;
        this.pendingApprovalVerifier = pendingApprovalVerifier;
        this.metadataProvider = metadataProvider;
        this.buildProperties = buildProperties;
    }

    @AllowPendingApproval
    @GetMapping(value = "/api/v1/events", produces = {MediaType.TEXT_EVENT_STREAM_VALUE, MediaType.APPLICATION_JSON_VALUE})
    public void streamEvents(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (ProtectedApiPreAuthFilter.hasMultipleAuthorizationHeaders(request)) {
            writeJsonError(response, HttpServletResponse.SC_BAD_REQUEST, ErrorCode.INVALID_PARAM.getCode(),
                    "重复或非法的 Authorization 请求头");
            return;
        }
        String rawQuery = request.getQueryString();
        String rawUri = request.getRequestURI();
        if (rawQuery != null || (rawUri != null && rawUri.indexOf('?') >= 0)) {
            writeJsonError(response, HttpServletResponse.SC_BAD_REQUEST, ErrorCode.INVALID_PARAM.getCode(),
                    "事件流端点禁止携带任何 URL 查询参数");
            return;
        }

        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            writeJsonError(response, HttpServletResponse.SC_OK, ErrorCode.UNAUTHORIZED.getCode(),
                    ErrorCode.UNAUTHORIZED.getDefaultMessage());
            return;
        }
        Claims claims;
        try {
            claims = jwtUtil.parse(auth.substring(7));
        } catch (Exception ignored) {
            writeJsonError(response, HttpServletResponse.SC_OK, ErrorCode.UNAUTHORIZED.getCode(),
                    ErrorCode.UNAUTHORIZED.getDefaultMessage());
            return;
        }

        long nowMs = System.currentTimeMillis();
        long jwtExpiresAtMs = claims.getExpiration() != null ? claims.getExpiration().getTime() : (nowMs + MAX_SESSION_TTL_MS);
        long rotationExpiresAtMs = nowMs + MAX_SESSION_TTL_MS;

        boolean pendingApproval = JwtUtil.isPendingApproval(claims);
        Long userId = claims.get("uid", Long.class);
        Long deviceId = claims.get("did", Long.class);
        String apr = claims.get("apr", String.class);
        String jti = claims.getId();

        long hardExpiresAtMs;
        boolean ttlLimitedByRotation;

        if (pendingApproval) {
            if (!JwtUtil.isValidPendingApprovalClaims(claims) || pendingApprovalVerifier == null) {
                writeJsonError(response, HttpServletResponse.SC_OK, ErrorCode.APPROVAL_REJECTED_OR_EXPIRED.getCode(),
                        ErrorCode.APPROVAL_REJECTED_OR_EXPIRED.getDefaultMessage());
                return;
            }
            Long approvalExpiresAtMs = pendingApprovalVerifier.findPendingApprovalExpiresAtMs(userId, apr, jti);
            if (approvalExpiresAtMs == null || approvalExpiresAtMs <= nowMs) {
                writeJsonError(response, HttpServletResponse.SC_OK, ErrorCode.APPROVAL_REJECTED_OR_EXPIRED.getCode(),
                        ErrorCode.APPROVAL_REJECTED_OR_EXPIRED.getDefaultMessage());
                return;
            }
            long cap = Math.min(jwtExpiresAtMs, approvalExpiresAtMs);
            ttlLimitedByRotation = rotationExpiresAtMs < cap;
            hardExpiresAtMs = Math.min(cap, rotationExpiresAtMs);
        } else {
            if (!JwtUtil.isValidFullClaims(claims)) {
                writeJsonError(response, HttpServletResponse.SC_OK, ErrorCode.UNAUTHORIZED.getCode(),
                        ErrorCode.UNAUTHORIZED.getDefaultMessage());
                return;
            }
            if (deviceOwnershipVerifier != null && !deviceOwnershipVerifier.existsOwnedDevice(userId, deviceId)) {
                writeJsonError(response, HttpServletResponse.SC_OK, ErrorCode.UNAUTHORIZED.getCode(),
                        ErrorCode.UNAUTHORIZED.getDefaultMessage());
                return;
            }
            ttlLimitedByRotation = rotationExpiresAtMs < jwtExpiresAtMs;
            hardExpiresAtMs = Math.min(jwtExpiresAtMs, rotationExpiresAtMs);
        }

        if (hardExpiresAtMs <= nowMs) {
            writeJsonError(response, HttpServletResponse.SC_OK,
                    pendingApproval ? ErrorCode.APPROVAL_REJECTED_OR_EXPIRED.getCode() : ErrorCode.UNAUTHORIZED.getCode(),
                    pendingApproval ? ErrorCode.APPROVAL_REJECTED_OR_EXPIRED.getDefaultMessage()
                            : ErrorCode.UNAUTHORIZED.getDefaultMessage());
            return;
        }

        if (!sseHub.tryAcquireNodeSlot()) {
            writeJsonError(response, HttpServletResponse.SC_OK, ErrorCode.TOO_MANY_REQUESTS.getCode(),
                    ErrorCode.TOO_MANY_REQUESTS.getDefaultMessage());
            return;
        }

        String connId = sseHub.getNodeId() + ":" + UUID.randomUUID().toString().replace("-", "");
        boolean leaseAcquired = false;
        boolean sessionRegistered = false;
        AsyncContext asyncContext = null;
        SseSession createdSession = null;
        SseSession registeredSession = null;
        try {
            SseLeaseManager.LeaseAcquireResult lease = pendingApproval
                    ? leaseManager.acquirePending(userId, apr, connId, nowMs)
                    : leaseManager.acquireFull(userId, deviceId, connId, nowMs);
            if (!lease.allowed()) {
                writeJsonError(response, HttpServletResponse.SC_OK, ErrorCode.TOO_MANY_REQUESTS.getCode(),
                        ErrorCode.TOO_MANY_REQUESTS.getDefaultMessage());
                return;
            }
            leaseAcquired = true;
            if (lease.evictedConnId() != null) {
                sseHub.dispatchEvict(userId, lease.evictedConnId());
            }

            response.setStatus(HttpServletResponse.SC_OK);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setContentType("text/event-stream;charset=UTF-8");
            response.setHeader("Cache-Control", "no-store, no-transform");
            response.setHeader("X-Accel-Buffering", "no");
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.flushBuffer();

            asyncContext = request.isAsyncSupported() ? request.startAsync(request, response) : null;
            if (asyncContext != null) {
                asyncContext.setTimeout(0L);
            }
            OutputStream out = response.getOutputStream();

            SseSession session = new SseSession(
                    connId,
                    userId,
                    pendingApproval ? null : deviceId,
                    apr,
                    jti,
                    pendingApproval,
                    hardExpiresAtMs,
                    ttlLimitedByRotation,
                    asyncContext,
                    response,
                    out,
                    null
            );
            createdSession = session;

            if (asyncContext != null) {
                asyncContext.addListener(new AsyncListener() {
                    @Override
                    public void onComplete(AsyncEvent event) {
                        sseHub.terminateSessionHard(session, "async_complete");
                    }

                    @Override
                    public void onTimeout(AsyncEvent event) {
                        sseHub.terminateSessionHard(session, "async_timeout");
                    }

                    @Override
                    public void onError(AsyncEvent event) {
                        sseHub.terminateSessionHard(session, "async_error");
                    }

                    @Override
                    public void onStartAsync(AsyncEvent event) {
                    }
                });
            }

            sseHub.registerSession(session);
            registeredSession = session;
            sessionRegistered = true;
            if (!sseHub.sendConnectedFrame(session, resolveServerVersion())) {
                sseHub.terminateSessionHard(session, "connected_frame_failed");
            }
        } catch (Throwable ex) {
            if (registeredSession != null) {
                sseHub.terminateSessionHard(registeredSession, "setup_error");
            }
            throw ex;
        } finally {
            if (!sessionRegistered) {
                if (createdSession != null) {
                    sseHub.detachFromMemory(createdSession);
                }
                if (leaseAcquired && (createdSession == null || createdSession.markCleanupDispatched())) {
                    try {
                        SseSession cleanupTarget = createdSession != null ? createdSession : new SseSession(
                                connId,
                                userId,
                                pendingApproval ? null : deviceId,
                                apr,
                                jti,
                                pendingApproval,
                                hardExpiresAtMs,
                                ttlLimitedByRotation,
                                null,
                                response,
                                null,
                                null
                        );
                        leaseManager.release(cleanupTarget);
                    } catch (Throwable ignored) {
                    }
                }
                sseHub.releaseNodeSlotOnce(createdSession);
                if (asyncContext != null) {
                    try {
                        asyncContext.complete();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private String resolveServerVersion() {
        if (explicitVersion != null && !explicitVersion.isBlank()) {
            return explicitVersion.trim();
        }
        if (metadataProvider != null) {
            var metadata = metadataProvider.getMetadata();
            if (metadata != null && metadata.version() != null && !metadata.version().isBlank()) {
                return metadata.version().trim();
            }
        }
        return ServerVersionResolver.resolve(explicitVersion, buildProperties, EventStreamController.class);
    }

    private void writeJsonError(HttpServletResponse response, int status, int code, String message) throws IOException {
        response.setStatus(status);
        response.setHeader("Cache-Control", CacheControl.noStore().getHeaderValue());
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(objectMapper.writeValueAsString(ApiResponse.error(code, message)));
    }
}
