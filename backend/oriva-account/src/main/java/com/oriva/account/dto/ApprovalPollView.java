package com.oriva.account.dto;

public record ApprovalPollView(
        String requestId,
        String status,
        String expiresAt,
        int onlineTrustedDeviceCount
) {
}
