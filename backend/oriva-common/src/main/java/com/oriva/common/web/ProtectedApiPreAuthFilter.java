package com.oriva.common.web;

import com.oriva.common.ErrorCode;
import com.oriva.common.auth.JwtUtil;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Objects;

/**
 * 受保护 {@code /api/**} 前置门禁过滤器（v2.8 加固）：
 * <ol>
 *   <li>严禁多条 {@code Authorization} 头（立即返回 HTTP 400 + 1002）；</li>
 *   <li>先于 {@link WebConfig#PUBLIC_API_PATTERNS} 公开豁免判定拦截 {@code pending_approval}（或含 {@code apr} 声明）令牌，
 *       仅放行 5 个精确白名单端点，其余一切 {@code /api/**} 立即返回 HTTP 200 JSON 1004；</li>
 *   <li>非公开 {@code /api/**} 路由强制要求有效 {@code scope="full"}（或 v2.7 兼容无 scope/apr 且 {@code did != null}）JWT，
 *       否则返回 HTTP 200 JSON 1001。</li>
 * </ol>
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class ProtectedApiPreAuthFilter extends OncePerRequestFilter {

    private static final String SAFE_UNAUTHORIZED_JSON = "{\"code\":"
            + ErrorCode.UNAUTHORIZED.getCode()
            + ",\"message\":\""
            + ErrorCode.UNAUTHORIZED.getDefaultMessage()
            + "\"}";

    private static final String SAFE_APPROVAL_REQUIRED_JSON = "{\"code\":"
            + ErrorCode.APPROVAL_REQUIRED.getCode()
            + ",\"message\":\""
            + ErrorCode.APPROVAL_REQUIRED.getDefaultMessage()
            + "\"}";

    private static final String SAFE_DUPLICATE_AUTH_JSON = "{\"code\":"
            + ErrorCode.INVALID_PARAM.getCode()
            + ",\"message\":\"重复或非法的 Authorization 请求头\"}";

    private static final String SAFE_EVENTS_QUERY_FORBIDDEN_JSON = "{\"code\":"
            + ErrorCode.INVALID_PARAM.getCode()
            + ",\"message\":\"事件流端点禁止携带任何 URL 查询参数\"}";

    private static final String APPROVALS_PREFIX = "/api/v1/auth/approvals/";

    private final JwtUtil jwtUtil;

    @Autowired
    public ProtectedApiPreAuthFilter(JwtUtil jwtUtil) {
        this.jwtUtil = Objects.requireNonNull(jwtUtil, "jwtUtil must not be null");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (ApiPathMatcher.isApiRequest(request)) {
            if (hasMultipleAuthorizationHeaders(request)) {
                writeJson(response, HttpServletResponse.SC_BAD_REQUEST, SAFE_DUPLICATE_AUTH_JSON);
                return;
            }
            String cleanPath = ApiPathMatcher.resolvePathWithinApplication(request);
            if ("/api/v1/events".equals(cleanPath) && hasAnyQueryString(request)) {
                writeJson(response, HttpServletResponse.SC_BAD_REQUEST, SAFE_EVENTS_QUERY_FORBIDDEN_JSON);
                return;
            }
            Claims claims = parseBearerClaims(request);
            if (claims != null && JwtUtil.isPendingApproval(claims)) {
                if (!JwtUtil.isValidPendingApprovalClaims(claims)
                        || ApiPathMatcher.hasSuspiciousPublicPathToken(cleanPath)
                        || !isAllowedPendingApprovalRoute(request.getMethod(), cleanPath, claims.get("apr", String.class))) {
                    log.warn("blocked pending_approval token on disallowed api route: method={}, uri={}",
                            request.getMethod(), request.getRequestURI());
                    writeJson(response, HttpServletResponse.SC_OK, SAFE_APPROVAL_REQUIRED_JSON);
                    return;
                }
                filterChain.doFilter(request, response);
                return;
            }
            if (ApiPathMatcher.isProtectedApiRequest(request) && !JwtUtil.isValidFullClaims(claims)) {
                log.warn("rejected unauthenticated api request before dispatch: method={}, uri={}",
                        request.getMethod(), request.getRequestURI());
                writeJson(response, HttpServletResponse.SC_OK, SAFE_UNAUTHORIZED_JSON);
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    boolean isProtectedApiRoute(String path) {
        return ApiPathMatcher.isProtectedApiPath(path);
    }

    public static boolean hasMultipleAuthorizationHeaders(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        var headers = request.getHeaders("Authorization");
        return headers != null && Collections.list(headers).size() > 1;
    }

    public static boolean hasAnyQueryString(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        String rawQuery = request.getQueryString();
        String rawUri = request.getRequestURI();
        return rawQuery != null || (rawUri != null && rawUri.indexOf('?') >= 0);
    }

    public static boolean isAllowedPendingApprovalRoute(String method, String cleanPath, String apr) {
        if (method == null || cleanPath == null || apr == null || apr.isBlank() || apr.indexOf('/') >= 0) {
            return false;
        }
        if ("GET".equalsIgnoreCase(method) && "/api/v1/events".equals(cleanPath)) {
            return true;
        }
        if (!cleanPath.startsWith(APPROVALS_PREFIX)) {
            return false;
        }
        String rest = cleanPath.substring(APPROVALS_PREFIX.length());
        if ("GET".equalsIgnoreCase(method)) {
            return rest.equals(apr);
        }
        if ("POST".equalsIgnoreCase(method)) {
            return rest.equals(apr + "/claim")
                    || rest.equals(apr + "/fallback/send-code")
                    || rest.equals(apr + "/fallback/verify");
        }
        return false;
    }

    private Claims parseBearerClaims(HttpServletRequest request) {
        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            return null;
        }
        try {
            return jwtUtil.parse(auth.substring(7));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void writeJson(HttpServletResponse response, int status, String json) throws IOException {
        response.setStatus(status);
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(json);
    }
}
