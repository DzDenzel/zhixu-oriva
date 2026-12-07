package com.oriva.account.dto;

public record PendingApprovalView(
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
