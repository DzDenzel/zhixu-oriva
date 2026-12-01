package com.planlock.common.auth;

import com.planlock.common.BusinessException;
import com.planlock.common.ErrorCode;
import io.jsonwebtoken.Claims;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 认证拦截器：校验 Bearer token，写入 {@link UserContext}，并在存在设备声明时回调活跃记录器。
 */
@Slf4j
@Component
public class AuthInterceptor implements HandlerInterceptor {

    private final JwtUtil jwtUtil;
    private final DeviceActivityRecorder deviceActivityRecorder;

    public AuthInterceptor(JwtUtil jwtUtil) {
        this(jwtUtil, null);
    }

    @Autowired
    public AuthInterceptor(JwtUtil jwtUtil,
                           @Autowired(required = false) DeviceActivityRecorder deviceActivityRecorder) {
        this.jwtUtil = jwtUtil;
        this.deviceActivityRecorder = deviceActivityRecorder;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        Long uid;
        Long did;
        try {
            Claims claims = jwtUtil.parse(auth.substring(7));
            uid = claims.get("uid", Long.class);
            did = claims.get("did", Long.class);
            if (uid == null) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED);
            }
            UserContext.set(uid, did);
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
