package com.oriva.account.entity;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * device_login_approvals 表实体（新设备登录 4b 二次确认与 7 天审计）。
 */
@Data
public class DeviceLoginApproval {

    private Long id;
    private String requestId;
    private Long userId;
    private String deviceUid;
    private String devicePublicKey;
    private String deviceName;
    private String platform;
    private String loginIp;
    private String coarseLocation;
    private String verificationCodeHash;
    private String decisionNonce;
    private String pendingTokenJti;
    private Long guestUserId;
    private String status;
    private Integer decisionAttempts;
    private Integer fallbackAttempts;
    private Long approverDeviceId;
    private String approvalMethod;
    private Long approvedDeviceId;
    private LocalDateTime expiresAt;
    private LocalDateTime resolvedAt;
    private LocalDateTime claimedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
