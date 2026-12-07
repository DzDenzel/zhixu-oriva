package com.oriva.account.service;

/**
 * 新设备登录兜底验证码投递 SPI（Fail-Closed，生产环境严禁注册任何打印日志的默认实现）。
 */
public interface ApprovalOtpSender {

    boolean isDeliveryConfigured();

    void sendApprovalCode(String boundContact, String requestId, String code);
}
