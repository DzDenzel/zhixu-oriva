package com.oriva.account.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 认证响应（游客 / 注册 / 登录 / 4b 待审批统一）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AuthResponse {

    private String token;
    private Long userId;
    private Long deviceId;
    private String deviceUid;

    /** 设备此前绑定的匿名用户 ID（登录/claim 场景，供客户端调用 /auth/merge；可空）。 */
    private Long guestUserId;

    /** {@code "APPROVED"} 或 {@code "PENDING_APPROVAL"}。 */
    @Builder.Default
    private String approvalStatus = "APPROVED";

    private String approvalRequestId;
    private String pendingToken;
    private String verificationCode;
    private String expiresAt;
    private Long expiresInSec;
    private Integer onlineTrustedDeviceCount;
    private Boolean allDevicesOffline;
    private List<String> fallbackMethods;
}
