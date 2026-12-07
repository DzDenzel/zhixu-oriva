package com.oriva.common.auth;

/**
 * 请求级用户上下文（ThreadLocal）。由 {@link AuthInterceptor} 写入，请求结束后清理。
 */
public final class UserContext {

    private static final ThreadLocal<Principal> HOLDER = new ThreadLocal<>();

    private UserContext() {
    }

    public record Principal(Long userId, Long deviceId, String scope, String approvalRequestId, String tokenId) {
        public Principal(Long userId, Long deviceId) {
            this(userId, deviceId, JwtUtil.SCOPE_FULL, null, null);
        }
    }

    public static void set(Long userId, Long deviceId) {
        HOLDER.set(new Principal(userId, deviceId));
    }

    public static void set(Long userId, Long deviceId, String scope, String approvalRequestId, String tokenId) {
        HOLDER.set(new Principal(userId, deviceId, scope, approvalRequestId, tokenId));
    }

    public static Principal get() {
        return HOLDER.get();
    }

    public static Long userId() {
        Principal p = HOLDER.get();
        return p == null ? null : p.userId();
    }

    public static Long deviceId() {
        Principal p = HOLDER.get();
        return p == null ? null : p.deviceId();
    }

    public static String scope() {
        Principal p = HOLDER.get();
        return p == null ? null : p.scope();
    }

    public static String approvalRequestId() {
        Principal p = HOLDER.get();
        return p == null ? null : p.approvalRequestId();
    }

    public static String tokenId() {
        Principal p = HOLDER.get();
        return p == null ? null : p.tokenId();
    }

    public static void clear() {
        HOLDER.remove();
    }
}
