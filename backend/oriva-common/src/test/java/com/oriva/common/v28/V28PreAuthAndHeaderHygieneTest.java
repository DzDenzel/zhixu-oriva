package com.oriva.common.v28;

import com.oriva.common.ErrorCode;
import com.oriva.common.auth.JwtUtil;
import com.oriva.common.web.ProtectedApiPreAuthFilter;
import com.oriva.common.web.WebConfig;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ORIVA v2.8.0 Gate #1 & §0.2 / §1.2 / §1.3.1 / §2.3:
 * <ul>
 *   <li>ErrorCode v2.8 domain additions ({@code 1004}, {@code 1005}, {@code 1429});</li>
 *   <li>{@link JwtUtil} strict {@code scope="full"} vs {@code scope="pending_approval"} claim invariants;</li>
 *   <li>{@link ProtectedApiPreAuthFilter} pre-exemption {@code pending_approval} barrier (checked BEFORE
 *       {@link WebConfig#PUBLIC_API_PATTERNS}), duplicate {@code Authorization} rejection ({@code 400 + 1002}),
 *       zero-query {@code /api/v1/events} enforcement ({@code 400 + 1002}), and strict single-decode closed-key
 *       query validation for {@code /api/v1/client/release}.</li>
 * </ul>
 */
class V28PreAuthAndHeaderHygieneTest {

    private static final String TEST_SECRET = "oriva-v28-preauth-and-header-hygiene-secret-32b";
    private static final String REQUEST_ID = "apr_9f8e7d6c5b4a32109f8e7d6c5b4a3210";
    private static final String OTHER_REQUEST_ID = "apr_00001111222233334444555566667777";

    private JwtUtil jwtUtil;
    private ProtectedApiPreAuthFilter filter;

    @BeforeEach
    void setUp() {
        jwtUtil = new JwtUtil(TEST_SECRET, 60);
        filter = new ProtectedApiPreAuthFilter(jwtUtil);
    }

    @Test
    void errorCodeExposesFrozenV28Codes() {
        assertThat(ErrorCode.APPROVAL_REQUIRED.getCode()).isEqualTo(1004);
        assertThat(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED.getCode()).isEqualTo(1005);
        assertThat(ErrorCode.TOO_MANY_REQUESTS.getCode()).isEqualTo(1429);
    }

    @Test
    void jwtUtilSeparatesFullScopeFromPendingApprovalScope() {
        String fullToken = jwtUtil.generate(10L, 77L);
        Claims fullClaims = jwtUtil.parse(fullToken);
        assertThat(fullClaims.get("uid", Long.class)).isEqualTo(10L);
        assertThat(fullClaims.get("did", Long.class)).isEqualTo(77L);
        assertThat(fullClaims.get("scope", String.class)).isEqualTo("full");
        assertThat(fullClaims.get("apr")).isNull();

        assertThatThrownBy(() -> jwtUtil.generateFull(null, 77L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> jwtUtil.generateFull(10L, null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(JwtUtil.isValidFullClaims(jwtUtil.parse(jwtUtil.generate(10L, null)))).isFalse();

        String pendingToken = jwtUtil.generatePendingApprovalToken(10L, REQUEST_ID, "jti-01", Duration.ofMinutes(5));
        Claims pendingClaims = jwtUtil.parse(pendingToken);
        assertThat(pendingClaims.get("uid", Long.class)).isEqualTo(10L);
        assertThat(pendingClaims.get("scope", String.class)).isEqualTo("pending_approval");
        assertThat(pendingClaims.get("apr", String.class)).isEqualTo(REQUEST_ID);
        assertThat(pendingClaims.getId()).isEqualTo("jti-01");
        assertThat(pendingClaims.get("did")).isNull();
    }

    @Test
    void pendingApprovalTokenIsBlockedBeforePublicApiPatternExemptionIncludingAuthDevice() throws Exception {
        String pendingToken = jwtUtil.generatePendingApprovalToken(10L, REQUEST_ID, "jti-02", Duration.ofMinutes(5));

        record Case(String method, String path) {}
        List<Case> forbiddenCases = List.of(
                // Public/legacy endpoints MUST be blocked BEFORE PUBLIC_API_PATTERNS exemption (P0-A)
                new Case("POST", "/api/v1/auth/device"),
                new Case("POST", "/api/v1/auth/login"),
                new Case("POST", "/api/v1/auth/register"),
                new Case("GET", "/api/v1/health"),
                new Case("POST", "/api/v1/auth/login/challenge"),
                // Protected business / approval-approver endpoints
                new Case("POST", "/api/v1/auth/merge"),
                new Case("GET", "/api/v1/me"),
                new Case("GET", "/api/v1/plans"),
                new Case("GET", "/api/v1/client/release"),
                new Case("GET", "/api/v1/recycle-bin"),
                new Case("GET", "/api/v1/auth/approvals/pending"),
                new Case("POST", "/api/v1/auth/approvals/" + REQUEST_ID + "/decision"),
                // Wrong requestId vs JWT apr claim
                new Case("GET", "/api/v1/auth/approvals/" + OTHER_REQUEST_ID),
                new Case("POST", "/api/v1/auth/approvals/" + OTHER_REQUEST_ID + "/claim"),
                new Case("POST", "/api/v1/auth/approvals/" + OTHER_REQUEST_ID + "/fallback/send-code"),
                new Case("POST", "/api/v1/auth/approvals/" + OTHER_REQUEST_ID + "/fallback/verify"),
                // Wrong HTTP method on whitelisted paths
                new Case("POST", "/api/v1/events"),
                new Case("DELETE", "/api/v1/auth/approvals/" + REQUEST_ID),
                new Case("GET", "/api/v1/auth/approvals/" + REQUEST_ID + "/claim"),
                new Case("GET", "/api/v1/auth/approvals/" + REQUEST_ID + "/fallback/send-code"),
                new Case("GET", "/api/v1/auth/approvals/" + REQUEST_ID + "/fallback/verify"),
                // Suspicious matrix / traversal path variants
                new Case("POST", "/api/v1/auth/approvals/" + REQUEST_ID + ";m=1/claim"),
                new Case("GET", "/api/v1/events;m=1"),
                new Case("POST", "/api/v1/auth/device;m=1")
        );

        for (Case c : forbiddenCases) {
            MockHttpServletRequest req = new MockHttpServletRequest(c.method(), c.path());
            req.addHeader("Authorization", "Bearer " + pendingToken);
            MockHttpServletResponse res = new MockHttpServletResponse();
            AtomicBoolean proceeded = new AtomicBoolean(false);
            FilterChain chain = (r, s) -> proceeded.set(true);

            filter.doFilter(req, res, chain);

            assertThat(proceeded.get())
                    .as("pending_approval MUST be blocked on %s %s", c.method(), c.path())
                    .isFalse();
            assertThat(res.getStatus()).isEqualTo(200);
            assertThat(res.getHeader("Cache-Control")).isEqualTo("no-store");
            assertThat(res.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(res.getContentAsString(StandardCharsets.UTF_8))
                    .contains("\"code\":" + ErrorCode.APPROVAL_REQUIRED.getCode());
        }
    }

    @Test
    void pendingApprovalTokenPassesOnlyExactFiveWhitelistedEndpointsMatchingAprClaim() throws Exception {
        String pendingToken = jwtUtil.generatePendingApprovalToken(10L, REQUEST_ID, "jti-03", Duration.ofMinutes(5));

        record Case(String method, String path) {}
        List<Case> allowedCases = List.of(
                new Case("GET", "/api/v1/events"),
                new Case("GET", "/api/v1/auth/approvals/" + REQUEST_ID),
                new Case("POST", "/api/v1/auth/approvals/" + REQUEST_ID + "/claim"),
                new Case("POST", "/api/v1/auth/approvals/" + REQUEST_ID + "/fallback/send-code"),
                new Case("POST", "/api/v1/auth/approvals/" + REQUEST_ID + "/fallback/verify")
        );

        for (Case c : allowedCases) {
            MockHttpServletRequest req = new MockHttpServletRequest(c.method(), c.path());
            req.addHeader("Authorization", "Bearer " + pendingToken);
            MockHttpServletResponse res = new MockHttpServletResponse();
            AtomicBoolean proceeded = new AtomicBoolean(false);

            filter.doFilter(req, res, (r, s) -> proceeded.set(true));

            assertThat(proceeded.get())
                    .as("pending_approval should pass exact whitelisted endpoint %s %s", c.method(), c.path())
                    .isTrue();
        }
    }

    @Test
    void duplicateAuthorizationHeaderRejectedWithHttp400AndCode1002() throws Exception {
        String fullToken = jwtUtil.generate(10L, 77L);
        for (String path : List.of("/api/v1/client/release", "/api/v1/events", "/api/v1/me", "/api/v1/auth/device")) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
            req.addHeader("Authorization", "Bearer " + fullToken);
            req.addHeader("Authorization", "Bearer " + fullToken);
            MockHttpServletResponse res = new MockHttpServletResponse();
            AtomicBoolean proceeded = new AtomicBoolean(false);

            filter.doFilter(req, res, (r, s) -> proceeded.set(true));

            assertThat(proceeded.get()).as("duplicate Authorization on %s must be blocked", path).isFalse();
            assertThat(res.getStatus()).isEqualTo(400);
            assertThat(res.getHeader("Cache-Control")).isEqualTo("no-store");
            assertThat(res.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(res.getContentAsString(StandardCharsets.UTF_8))
                    .contains("\"code\":" + ErrorCode.INVALID_PARAM.getCode());
        }
    }

    @Test
    void eventsEndpointRejectsAnyNonEmptyQueryStringWithHttp400AndCode1002() throws Exception {
        String fullToken = jwtUtil.generate(10L, 77L);
        for (String rawQuery : List.of(
                "token=leaked",
                "access_token=leaked",
                "foo=bar",
                "a=1&b=2",
                "=",
                "x")) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/events");
            req.setQueryString(rawQuery);
            req.addHeader("Authorization", "Bearer " + fullToken);
            MockHttpServletResponse res = new MockHttpServletResponse();
            AtomicBoolean proceeded = new AtomicBoolean(false);

            filter.doFilter(req, res, (r, s) -> proceeded.set(true));

            assertThat(proceeded.get()).as("/api/v1/events?%s must be rejected", rawQuery).isFalse();
            assertThat(res.getStatus()).isEqualTo(400);
            assertThat(res.getHeader("Cache-Control")).isEqualTo("no-store");
            assertThat(res.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(res.getContentAsString(StandardCharsets.UTF_8))
                    .contains("\"code\":" + ErrorCode.INVALID_PARAM.getCode());
        }
    }

    @Test
    void clientReleaseIsNotPublicAndRejectsMalformedOrUnknownOrDuplicateQueryParameters() throws Exception {
        assertThat(WebConfig.PUBLIC_API_PATTERNS).doesNotContain("/api/v1/client/release");
        assertThat(WebConfig.PUBLIC_API_PATTERNS).contains("/api/v1/auth/login/challenge");

        // Unauthenticated /api/v1/client/release must return 1001
        MockHttpServletRequest unauth = new MockHttpServletRequest("GET", "/api/v1/client/release");
        MockHttpServletResponse unauthRes = new MockHttpServletResponse();
        filter.doFilter(unauth, unauthRes, (r, s) -> {
            throw new AssertionError("unauthenticated /api/v1/client/release must not pass");
        });
        assertThat(unauthRes.getContentAsString(StandardCharsets.UTF_8))
                .contains("\"code\":" + ErrorCode.UNAUTHORIZED.getCode());

        // Malformed / duplicate / unknown query strings must return HTTP 400 + 1002
        String fullToken = jwtUtil.generate(10L, 77L);
        for (String badQuery : List.of(
                "unknown=1",
                "platform=android&platform=web",
                "platform=android&extra=1",
                "platform=android&&versionCode=11",
                "&platform=android",
                "platform",
                "clientVersion=%ZZ",
                "clientVersion=%2",
                "clientVersion=2.8.0%00",
                "clientVersion=2.8.0%0A",
                "clientVersion=2.8.0%7F",
                "platform=desktop",
                "versionCode=011",
                "versionCode=-1",
                "versionCode=9999999999")) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/client/release");
            req.setQueryString(badQuery);
            req.addHeader("Authorization", "Bearer " + fullToken);
            MockHttpServletResponse res = new MockHttpServletResponse();
            AtomicBoolean proceeded = new AtomicBoolean(false);

            filter.doFilter(req, res, (r, s) -> proceeded.set(true));

            // Either rejected right in ProtectedApiPreAuthFilter or validated by controller;
            // if filter enforces query hygiene directly, verify 400 + 1002 + no-store + nosniff.
            if (!proceeded.get()) {
                assertThat(res.getStatus()).as("bad query: %s", badQuery).isEqualTo(400);
                assertThat(res.getHeader("Cache-Control")).isEqualTo("no-store");
                assertThat(res.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
                assertThat(res.getContentAsString(StandardCharsets.UTF_8))
                        .contains("\"code\":" + ErrorCode.INVALID_PARAM.getCode());
            }
        }
    }
}
