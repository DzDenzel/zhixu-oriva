package com.oriva.common.auth;

import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import com.oriva.common.web.ProtectedApiPreAuthFilter;
import io.jsonwebtoken.Claims;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 认证拦截器：校验 Bearer token、强制 {@code pending_approval} 与 {@code @RequireActiveDevice} 二次兜底、
 * 写入 {@link UserContext}，并在存在 {@code full} 设备声明时回调活跃记录器。
 */
@Slf4j
@Component
public class AuthInterceptor implements HandlerInterceptor {

    private final JwtUtil jwtUtil;
    private final DeviceActivityRecorder deviceActivityRecorder;
    private final DeviceOwnershipVerifier deviceOwnershipVerifier;

    public AuthInterceptor(JwtUtil jwtUtil) {
        this(jwtUtil, null, null);
    }

    public AuthInterceptor(JwtUtil jwtUtil, DeviceActivityRecorder deviceActivityRecorder) {
        this(jwtUtil, deviceActivityRecorder, null);
    }

    @Autowired
    public AuthInterceptor(JwtUtil jwtUtil,
                           @Autowired(required = false) DeviceActivityRecorder deviceActivityRecorder,
                           @Autowired(required = false) DeviceOwnershipVerifier deviceOwnershipVerifier) {
        this.jwtUtil = jwtUtil;
        this.deviceActivityRecorder = deviceActivityRecorder;
        this.deviceOwnershipVerifier = deviceOwnershipVerifier;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (ProtectedApiPreAuthFilter.hasMultipleAuthorizationHeaders(request)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "重复或非法的 Authorization 请求头");
        }
        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        Long uid;
        Long did;
        boolean pendingToken;
        try {
            Claims claims = jwtUtil.parse(auth.substring(7));
            uid = claims.get("uid", Long.class);
            did = claims.get("did", Long.class);
            if (uid == null) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED);
            }
            pendingToken = JwtUtil.isPendingApproval(claims);
            if (pendingToken) {
                boolean allowed = handler instanceof HandlerMethod hm && hm.hasMethodAnnotation(AllowPendingApproval.class);
                if (!allowed || !JwtUtil.isValidPendingApprovalClaims(claims)) {
                    throw new BusinessException(ErrorCode.APPROVAL_REQUIRED);
                }
                UserContext.set(uid, null, JwtUtil.SCOPE_PENDING_APPROVAL,
                        claims.get("apr", String.class), claims.getId());
                return true;
            }
            String scope = claims.get("scope", String.class);
            if (scope != null && !JwtUtil.SCOPE_FULL.equals(scope)) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED);
            }
            if (did == null && handler instanceof HandlerMethod && deviceOwnershipVerifier != null) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED);
            }
            if (handler instanceof HandlerMethod hm
                    && (hm.hasMethodAnnotation(RequireActiveDevice.class)
                    || hm.getBeanType().isAnnotationPresent(RequireActiveDevice.class))
                    && deviceOwnershipVerifier != null) {
                if (did == null || !deviceOwnershipVerifier.existsOwnedDevice(uid, did)) {
                    throw new BusinessException(ErrorCode.UNAUTHORIZED);
                }
            }
            UserContext.set(uid, did, JwtUtil.SCOPE_FULL, null, claims.getId());
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (did != null && deviceActivityRecorder != null) {
            try {
                deviceActivityRecorder.recordActivity(uid, did);
            } catch (RuntimeException ex) {
                log.warn("Failed to record device activity: uid={}, did={}, exception={}",
                        uid, did, ex.getClass().getSimpleName());
            }
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        UserContext.clear();
    }
}
