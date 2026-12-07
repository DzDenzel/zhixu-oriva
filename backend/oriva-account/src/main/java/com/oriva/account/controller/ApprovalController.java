package com.oriva.account.controller;

import com.oriva.account.dto.ApprovalDecisionRequest;
import com.oriva.account.dto.ApprovalDecisionResult;
import com.oriva.account.dto.ApprovalPollView;
import com.oriva.account.dto.AuthResponse;
import com.oriva.account.dto.FallbackSendCodeRequest;
import com.oriva.account.dto.FallbackSendResult;
import com.oriva.account.dto.FallbackVerifyRequest;
import com.oriva.account.dto.PendingApprovalView;
import com.oriva.account.service.ApprovalService;
import com.oriva.common.ApiResponse;
import com.oriva.common.auth.AllowPendingApproval;
import com.oriva.common.auth.RequireActiveDevice;
import com.oriva.common.auth.UserContext;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 4b 新设备登录二次确认接口（§2.5）。
 */
@RestController
@RequestMapping("/api/v1/auth/approvals")
@RequiredArgsConstructor
public class ApprovalController {

    private final ApprovalService approvalService;

    @RequireActiveDevice
    @GetMapping("/pending")
    public ApiResponse<List<PendingApprovalView>> listPending() {
        return ApiResponse.ok(approvalService.listPending(UserContext.userId(), UserContext.deviceId()));
    }

    @RequireActiveDevice
    @PostMapping("/{requestId}/decision")
    public ApiResponse<ApprovalDecisionResult> decide(
            @PathVariable String requestId,
            @Valid @RequestBody ApprovalDecisionRequest req) {
        return ApiResponse.ok(approvalService.submitDecision(
                UserContext.userId(), UserContext.deviceId(), requestId, req));
    }

    @AllowPendingApproval
    @GetMapping("/{requestId}")
    public ApiResponse<ApprovalPollView> poll(@PathVariable String requestId) {
        return ApiResponse.ok(approvalService.pollStatus(
                UserContext.userId(), UserContext.approvalRequestId(), requestId));
    }

    @AllowPendingApproval
    @PostMapping("/{requestId}/fallback/send-code")
    public ApiResponse<FallbackSendResult> sendFallbackCode(
            @PathVariable String requestId,
            @Valid @RequestBody FallbackSendCodeRequest req) {
        return ApiResponse.ok(approvalService.sendFallbackCode(
                UserContext.userId(), UserContext.approvalRequestId(), requestId, req.getMethod()));
    }

    @AllowPendingApproval
    @PostMapping("/{requestId}/fallback/verify")
    public ApiResponse<ApprovalDecisionResult> verifyFallbackCode(
            @PathVariable String requestId,
            @Valid @RequestBody FallbackVerifyRequest req) {
        return ApiResponse.ok(approvalService.verifyFallbackCode(
                UserContext.userId(), UserContext.approvalRequestId(), requestId, req));
    }

    @AllowPendingApproval
    @PostMapping("/{requestId}/claim")
    public ApiResponse<AuthResponse> claim(@PathVariable String requestId) {
        return ApiResponse.ok(approvalService.claim(
                UserContext.userId(), UserContext.approvalRequestId(), UserContext.tokenId(), requestId));
    }
}
