package com.oriva.common.auth;

/**
 * 待审批短期令牌实时数据库校验 SPI（由 {@code oriva-account} 实现，{@code oriva-app} SSE 入口消费）。
 */
public interface PendingApprovalVerifier {

    /**
     * 校验 {@code (userId, requestId, jti)} 对应审批单处于未过期 {@code PENDING} 状态；
     * 有效时返回其服务端过期时间（Epoch 毫秒），否则返回 {@code null}。
     */
    Long findPendingApprovalExpiresAtMs(Long userId, String requestId, String pendingTokenJti);
}
