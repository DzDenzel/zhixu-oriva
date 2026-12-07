package com.oriva.common.web;

import com.oriva.common.auth.AuthInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

/**
 * Web 配置：注册认证拦截器；仅放行游客注册 / 验证码下发 / 注册 / 登录 / 备用密码找回 等公开端点。
 */
@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    public static final String PLUGIN_CACHE_SYNC_PATH = "/api/v1/plugins/cache/sync";

    /**
     * 全应用唯一公开路由白名单，由认证拦截器与前置请求体过滤器共享。
     * 仅放行真实存在的公开端点，绝不使用宽泛的 {@code /api/v1/plugins/**} 通配，
     * 防止匿名请求探测未知子路径时绕过统一 1001 门禁（REQ-041 R1）。
     */
    public static final List<String> PUBLIC_API_PATTERNS = List.of(
            "/api/v1/auth/device",
            "/api/v1/health",
            "/api/v1/setup",
            "/api/v1/auth/code/send",
            "/api/v1/auth/register",
            "/api/v1/auth/login",
            "/api/v1/auth/login/challenge",
            "/api/v1/me/backup-password/reset",
            "/api/v1/plugins/catalog/official",
            "/api/v1/plugins/catalog/third-party",
            "/api/v1/plugins/artifacts/official/*",
            "/api/v1/plugins/artifacts/third-party/*"
    );

    private final AuthInterceptor authInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authInterceptor)
                .addPathPatterns(PLUGIN_CACHE_SYNC_PATH, "/api/**")
                .excludePathPatterns(PUBLIC_API_PATTERNS);
    }
}
