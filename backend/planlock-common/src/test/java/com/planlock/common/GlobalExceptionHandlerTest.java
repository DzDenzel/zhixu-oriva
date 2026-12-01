package com.planlock.common;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.http.MappingMatch;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.web.MockHttpServletMapping;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.servlet.NoHandlerFoundException;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {

    @Test
    void exceptionHandlersNeverLogPrivatePayloadText() {
        Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            GlobalExceptionHandler handler = new GlobalExceptionHandler();
            String secret = "SECRET_DIARY_BODY_TOKEN_987654";
            handler.handleBadPayload(new HttpMessageNotReadableException("JSON parse error: " + secret));
            handler.handleOther(new RuntimeException("DB error with value: " + secret));

            assertThat(appender.list).isNotEmpty();
            for (ILoggingEvent event : appender.list) {
                assertThat(event.getFormattedMessage()).doesNotContain(secret);
                assertThat(event.getThrowableProxy()).isNull();
            }
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void notFoundHandlerClassifiesPrefixMappedMountRootAsPlain404AndPrefixedApiAsJson1003() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();

        // 1) Prefix-mapped /api/* hitting mount root (pathInfo == null, MappingMatch.PATH) -> plain empty HTTP 404
        MockHttpServletRequest mountRoot = new MockHttpServletRequest("GET", "/ctx/api");
        mountRoot.setContextPath("/ctx");
        mountRoot.setServletPath("/api");
        mountRoot.setPathInfo(null);
        mountRoot.setHttpServletMapping(new MockHttpServletMapping("", "/api/*", "dispatcher", MappingMatch.PATH));
        ResponseEntity<?> mountRootRes = handler.handleNotFound(
                new NoHandlerFoundException("GET", "/ctx/api", HttpHeaders.EMPTY), mountRoot);
        assertThat(mountRootRes.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(mountRootRes.getBody()).isNull();
        assertThat(mountRootRes.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(mountRootRes.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");

        // 2) Prefix-mapped /api/* hitting mount root with malformed % -> fallback strips /api, still plain empty HTTP 404
        MockHttpServletRequest malformedMountRoot = new MockHttpServletRequest("GET", "/ctx/api;bad=%ZZ");
        malformedMountRoot.setContextPath("/ctx");
        malformedMountRoot.setServletPath("/api");
        malformedMountRoot.setPathInfo(null);
        malformedMountRoot.setHttpServletMapping(new MockHttpServletMapping("", "/api/*", "dispatcher", MappingMatch.PATH));
        ResponseEntity<?> malformedMountRootRes = handler.handleNotFound(
                new NoHandlerFoundException("GET", "/ctx/api;bad=%ZZ", HttpHeaders.EMPTY), malformedMountRoot);
        assertThat(malformedMountRootRes.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(malformedMountRootRes.getBody()).isNull();
        assertThat(malformedMountRootRes.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(malformedMountRootRes.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");

        // 3) Prefix-mapped /portal/* targeting /api/v1/missing -> 404 JSON ApiResponse(1003)
        MockHttpServletRequest prefixedApi = new MockHttpServletRequest("GET", "/ctx/portal/api/v1/missing");
        prefixedApi.setContextPath("/ctx");
        prefixedApi.setServletPath("/portal");
        prefixedApi.setPathInfo("/api/v1/missing");
        prefixedApi.setHttpServletMapping(new MockHttpServletMapping("api/v1/missing", "/portal/*", "dispatcher", MappingMatch.PATH));
        ResponseEntity<?> prefixedApiRes = handler.handleNotFound(
                new NoHandlerFoundException("GET", "/ctx/portal/api/v1/missing", HttpHeaders.EMPTY), prefixedApi);
        assertThat(prefixedApiRes.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(prefixedApiRes.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(prefixedApiRes.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(prefixedApiRes.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(prefixedApiRes.getBody()).isInstanceOf(ApiResponse.class);
        assertThat(((ApiResponse<?>) prefixedApiRes.getBody()).getCode()).isEqualTo(ErrorCode.NOT_FOUND.getCode());

        // 4) Prefix-mapped /portal/* targeting malformed /api/%ZZ -> fallback still classifies as API -> 404 JSON 1003
        MockHttpServletRequest malformedPrefixedApi = new MockHttpServletRequest("GET", "/ctx/portal/api/%ZZ");
        malformedPrefixedApi.setContextPath("/ctx");
        malformedPrefixedApi.setServletPath("/portal");
        malformedPrefixedApi.setPathInfo("/api/%ZZ");
        malformedPrefixedApi.setHttpServletMapping(new MockHttpServletMapping("api/%ZZ", "/portal/*", "dispatcher", MappingMatch.PATH));
        ResponseEntity<?> malformedPrefixedApiRes = handler.handleNotFound(
                new NoHandlerFoundException("GET", "/ctx/portal/api/%ZZ", HttpHeaders.EMPTY), malformedPrefixedApi);
        assertThat(malformedPrefixedApiRes.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(malformedPrefixedApiRes.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(malformedPrefixedApiRes.getBody()).isInstanceOf(ApiResponse.class);
        assertThat(((ApiResponse<?>) malformedPrefixedApiRes.getBody()).getCode()).isEqualTo(ErrorCode.NOT_FOUND.getCode());
    }

    @Test
    void validationHandlerStripsRawJavaFieldNamesAndSanitizesDefaultMessages() throws Exception {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        Method target = DummyEndpoint.class.getDeclaredMethod("accept", DummyBody.class);
        var param = new org.springframework.core.MethodParameter(target, 0);

        // 1. Chinese defaultMessage never prefixed with raw Java field name (startTime)
        var binding1 = new BeanPropertyBindingResult(new DummyBody(), "dummyBody");
        binding1.addError(new FieldError("dummyBody", "startTime", "开始时间不能为空"));
        var res1 = handler.handleValidation(new MethodArgumentNotValidException(param, binding1));
        assertThat(res1.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res1.getBody()).isNotNull();
        assertThat(res1.getBody().getCode()).isEqualTo(ErrorCode.INVALID_PARAM.getCode());
        assertThat(res1.getBody().getMessage()).isEqualTo("开始时间不能为空").doesNotContain("startTime");

        // 2. Non-CJK raw validator message falls back to safe generic message
        var binding2 = new BeanPropertyBindingResult(new DummyBody(), "dummyBody");
        binding2.addError(new FieldError("dummyBody", "remindAdvanceMin", "must be greater than or equal to 0"));
        var res2 = handler.handleValidation(new MethodArgumentNotValidException(param, binding2));
        assertThat(res2.getBody()).isNotNull();
        assertThat(res2.getBody().getMessage()).isEqualTo("请求参数格式不正确，请核对后重试")
                .doesNotContain("remindAdvanceMin", "must be");

        // 3. Static reviewed rewrite maps clientId prefix without leaking Java/API identifier
        var binding3 = new BeanPropertyBindingResult(new DummyBody(), "dummyBody");
        binding3.addError(new FieldError("dummyBody", "clientId", "clientId 不能为空"));
        var res3 = handler.handleValidation(new MethodArgumentNotValidException(param, binding3));
        assertThat(res3.getBody()).isNotNull();
        assertThat(res3.getBody().getMessage()).isEqualTo("请求标识不能为空").doesNotContain("clientId");

        // 4. Mixed Han + internal class/exception/path strings are blocked (no bare CJK heuristic)
        var binding4 = new BeanPropertyBindingResult(new DummyBody(), "dummyBody");
        binding4.addError(new FieldError("dummyBody", "title", "内部类 com.planlock.SecretException /var/log 不能为空"));
        var res4 = handler.handleValidation(new MethodArgumentNotValidException(param, binding4));
        assertThat(res4.getBody()).isNotNull();
        assertThat(res4.getBody().getMessage()).isEqualTo("请求参数格式不正确，请核对后重试")
                .doesNotContain("com.planlock", "SecretException", "/var/log");

        // 5. Empty binding errors fall back cleanly
        var binding5 = new BeanPropertyBindingResult(new DummyBody(), "dummyBody");
        var res5 = handler.handleValidation(new MethodArgumentNotValidException(param, binding5));
        assertThat(res5.getBody()).isNotNull();
        assertThat(res5.getBody().getMessage()).isEqualTo("请求参数格式不正确，请核对后重试");
    }

    private static final class DummyBody {
    }

    private static final class DummyEndpoint {
        @SuppressWarnings("unused")
        void accept(DummyBody body) {
        }
    }
}
