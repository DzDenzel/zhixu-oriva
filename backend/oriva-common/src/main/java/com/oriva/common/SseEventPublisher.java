package com.oriva.common;

import java.util.List;

/**
 * 实时 SSE 事件发布 SPI（由 {@code oriva-app} 实现，业务模块可选消费）。
 */
public interface SseEventPublisher {

    void publishSyncNudge(Long userId, Long sourceDeviceId, List<String> domains);

    void publishApprovalRequested(Long userId, ApprovalRequestedPayload payload);

    void publishApprovalResolved(Long userId, ApprovalResolvedPayload payload);

    void publishDeviceRevoked(Long userId, Long revokedDeviceId, String reason);

    void publishReleaseUpdated(String serverVersion, String recommendedClientVersion);

    record ApprovalRequestedPayload(
            String requestId,
            String newDeviceName,
            String platform,
            String loginAt,
            String ip,
            String coarseLocation,
            String verificationCode,
            String decisionNonce,
            String expiresAt,
            long expiresInSec
    ) {
    }

    record ApprovalResolvedPayload(
            String requestId,
            String status,
            Long resolvedByDeviceId,
            String resolvedAt
    ) {
    }
}
