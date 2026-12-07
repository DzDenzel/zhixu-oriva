package com.oriva.common;

import com.oriva.common.web.ApiPathMatcher;
import com.oriva.common.web.JsonBodyLimitFilter;
import com.oriva.common.web.JsonCollectionTooLargeException;
import com.oriva.common.web.JsonPayloadTooLargeException;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Map;
import java.util.Set;

/**
 * 全局异常处理：所有异常统一转换为显式 {@code application/json} {@link ApiResponse}，
 * 避免 {@code Accept: text/html} 触发二次内容协商失败回落为 HTML 错误页，且严禁将用户正文/请求载荷写入日志。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Void>> handleBusiness(BusinessException e) {
        log.debug("business error: code={}, path={}", e.getCode(), currentPath());
        return jsonResponse(HttpStatus.OK, e.getCode(), e.getMessage());
    }

    private static final String SAFE_VALIDATION_FALLBACK = "请求参数格式不正确，请核对后重试";

    private static final Map<String, String> TRUSTED_MESSAGE_REWRITES = Map.of(
            "clientId 不能为空", "请求标识不能为空",
            "clientId 长度须为 1 至 64", "请求标识长度须为 1 至 64"
    );

    private static final Set<String> TRUSTED_STATIC_MESSAGES = Set.of(
            "账号不能为空",
            "新备用密码不能为空",
            "备用密码不能为空",
            "设备标识不能为空",
            "平台不能为空",
            "平台取值仅支持 android/ios/windows",
            "平台取值仅支持 android/ios/windows/web",
            "验证码不能为空",
            "场景不能为空",
            "场景取值仅支持 register/login/reset_backup_password",
            "计划名不能为空",
            "计划类型不能为空",
            "开始时间不能为空",
            "结束时间不能为空",
            "提醒提前量不能为负",
            "计划 ID 不能为空",
            "计划日期不能为空",
            "执行状态不能为空",
            "解锁时间不能为空",
            "违规时间不能为空",
            "记录日期不能为空",
            "心情长度超出限制",
            "标签列表项数超出限制",
            "单个标签长度超出限制",
            "正文不能为空",
            "正文长度超出限制",
            "日程标题不能为空",
            "开始日期不能为空",
            "结束日期不能为空",
            "是否全天不能为空",
            "单次同步日常记录不能超过 500 条",
            "审批决定不能为空",
            "兜底方式不能为空",
            "验证码格式错误",
            "设备公钥不能为空",
            "挑战标识不能为空",
            "设备签名不能为空",
            "部署拓扑不能为空"
    );

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(MethodArgumentNotValidException e) {
        FieldError fieldError = e.getBindingResult().getFieldError();
        String message = sanitizeValidationMessage(fieldError);
        log.debug("validation error: field={}, path={}", fieldError == null ? "unknown" : fieldError.getField(), currentPath());
        return jsonResponse(HttpStatus.OK, ErrorCode.INVALID_PARAM.getCode(), message);
    }

    static String sanitizeValidationMessage(FieldError fieldError) {
        if (fieldError == null) {
            return SAFE_VALIDATION_FALLBACK;
        }
        String raw = fieldError.getDefaultMessage();
        if (raw == null || raw.isBlank()) {
            return SAFE_VALIDATION_FALLBACK;
        }
        String trimmed = raw.trim();
        String field = fieldError.getField();
        if (field != null && !field.isBlank()) {
            if (trimmed.equals(field)) {
                return SAFE_VALIDATION_FALLBACK;
            }
            if (trimmed.startsWith(field + " ") && !TRUSTED_MESSAGE_REWRITES.containsKey(trimmed)) {
                trimmed = trimmed.substring(field.length()).trim();
            }
        }
        String rewritten = TRUSTED_MESSAGE_REWRITES.get(trimmed);
        if (rewritten != null) {
            return rewritten;
        }
        if (TRUSTED_STATIC_MESSAGES.contains(trimmed)) {
            return trimmed;
        }
        return SAFE_VALIDATION_FALLBACK;
    }

    @ExceptionHandler({
            HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class,
            JsonPayloadTooLargeException.class,
            JsonCollectionTooLargeException.class
    })
    public ResponseEntity<ApiResponse<Void>> handleBadPayload(Exception e) {
        String category = JsonBodyLimitFilter.hasPayloadLimitCause(e) ? "payload_limit" : "bad_payload";
        log.warn("malformed request: category={}, exception={}, path={}", category, e.getClass().getSimpleName(), currentPath());
        return jsonResponse(HttpStatus.OK, ErrorCode.INVALID_PARAM.getCode(), ErrorCode.INVALID_PARAM.getDefaultMessage());
    }

    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    public ResponseEntity<?> handleNotFound(Exception e, HttpServletRequest request) {
        boolean apiPath = isApiUri(request);
        log.debug("resource not found: apiPath={}, exception={}, path={}", apiPath, e.getClass().getSimpleName(), currentPath());
        if (apiPath) {
            return jsonResponse(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND.getCode(), ErrorCode.NOT_FOUND.getDefaultMessage());
        }
        // REQ-041 R2a：非 /api/** 缺页与缺失静态资源返回约定普通 HTTP 404（不包装为 ApiResponse 1003 JSON 信封）
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<ApiResponse<Void>> handleNotAcceptable(HttpMediaTypeNotAcceptableException e) {
        log.debug("media type not acceptable: path={}", currentPath());
        return jsonResponse(HttpStatus.NOT_ACCEPTABLE, ErrorCode.INVALID_PARAM.getCode(), "不支持请求的媒体类型");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodNotSupported(HttpRequestMethodNotSupportedException e) {
        log.debug("method not supported: method={}, path={}", e.getMethod(), currentPath());
        HttpHeaders headers = new HttpHeaders();
        Set<HttpMethod> supported = e.getSupportedHttpMethods();
        if (supported != null && !supported.isEmpty()) {
            headers.setAllow(supported);
        }
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .headers(headers)
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .body(ApiResponse.error(ErrorCode.INVALID_PARAM.getCode(), "不支持该请求方法"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleOther(Exception e) {
        String causeClass = e.getCause() == null ? "none" : e.getCause().getClass().getName();
        log.error("unexpected error: category={}, exception={}, cause={}, path={}",
                classify(e), e.getClass().getName(), causeClass, currentPath());
        return jsonResponse(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCode.INTERNAL_ERROR.getCode(), ErrorCode.INTERNAL_ERROR.getDefaultMessage());
    }

    private static boolean isApiUri(HttpServletRequest request) {
        return ApiPathMatcher.isApiRequest(request);
    }

    private static ResponseEntity<ApiResponse<Void>> jsonResponse(HttpStatus status, int code, String message) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .body(ApiResponse.error(code, message));
    }

    private static String classify(Exception e) {
        String name = e.getClass().getName();
        if (e instanceof java.sql.SQLException || name.startsWith("org.springframework.dao.") || name.startsWith("org.apache.ibatis.")) {
            return "persistence";
        }
        return "unexpected";
    }

    private static String currentPath() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            HttpServletRequest req = attrs.getRequest();
            return req.getMethod() + " " + req.getRequestURI();
        }
        return "unknown";
    }
}
