package com.oriva.account.dto;

public record ApprovalDecisionResult(
        String requestId,
        String status,
        String resolvedAt
) {
}
