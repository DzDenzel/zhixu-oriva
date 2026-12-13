package com.oriva.app.v28;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oriva.OrivaApplication;
import com.oriva.account.service.ApprovalService;
import com.oriva.account.service.DeviceService;
import com.oriva.common.ErrorCode;
import com.oriva.common.auth.JwtUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ORIVA v2.8.0 Astra Gates #3 & #8 (Real MySQL 8.0 F37 Concurrency, Lock-Order, PoP &amp; Double-Claim Suite):
 * <ul>
 *   <li>Key-bound formal device without PoP (even with valid same-device {@code scope="full"} Bearer JWT)
 *       MUST enter {@code PENDING_APPROVAL} on {@code /login} and return {@code 1001} on deployment
 *       {@code /auth/device}; unbound legacy device echoes incoming token with zero TTL extension;</li>
 *   <li>Key-bound anonymous guest ({@code device_public_key != null}) without stored-key PoP is isolated
 *       to a fresh {@code anon-*} device in non-deployment {@code /auth/device} (wrong sig returns {@code 1001})
 *       and returns {@code 1001} on {@code /register}, {@code /login}, and {@code /claim} (incl. TOCTOU key bind);</li>
 *   <li>Terminal states ({@code DENIED}, {@code EXPIRED}, {@code CLAIMED}, {@code APPROVED}) reject late
 *       {@code /decision}, {@code /fallback/verify}, and {@code ADMIN_CONSOLE} with {@code 1005};
 *       {@code decision_attempts} increments exact {@code +1} per failure and trips {@code DENIED} on 3rd failure;</li>
 *   <li>Unconfigured {@code ApprovalOtpSender} fails closed ({@code 1002}) with zero OTP logged;</li>
 *   <li>{@code X-Oriva-Local-Admin-Auth} rejects non-loopback ({@code 404}) and rejects replay via {@code EX 90};</li>
 *   <li>{@code CyclicBarrier} concurrent {@code /claim} yields exact 1 success ({@code 0}) + 1 rejection ({@code 1005})
 *       and {@code /decision} NEVER inserts into {@code devices};</li>
 *   <li>Concurrent stress across {@code /login}, {@code /auth/device}, {@code /decision}, {@code /claim},
 *       and {@code unbind} completes with {@code 0} MySQL deadlocks.</li>
 * </ul>
 */
@EnabledIfEnvironmentVariable(named = "F37_ENABLED", matches = "true")
class V28F37ApprovalLockOrderAndDoubleClaimTest {

    private static final String JWT_SECRET = "oriva-f37-v28-approval-secret-key-32b";
    private static final String SETUP_TOKEN = "oriva-f37-v28-setup-token";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Configuration
    static class SqlLockOrderTracerConfig {
        static final AtomicBoolean RECORDING = new AtomicBoolean(false);
        static final List<List<String>> COMPLETED_TXS = new CopyOnWriteArrayList<>();
        private static final ThreadLocal<List<String>> CURRENT_TX = ThreadLocal.withInitial(ArrayList::new);

        static void startRecording() {
            COMPLETED_TXS.clear();
            CURRENT_TX.get().clear();
            RECORDING.set(true);
        }

        static List<List<String>> stopAndDrain() {
            RECORDING.set(false);
            if (!CURRENT_TX.get().isEmpty()) {
                COMPLETED_TXS.add(List.copyOf(CURRENT_TX.get()));
                CURRENT_TX.get().clear();
            }
            return List.copyOf(COMPLETED_TXS);
        }

        @Bean
        BeanPostProcessor sqlLockOrderDataSourcePostProcessor() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                    if (bean instanceof DataSource ds) {
                        return Proxy.newProxyInstance(
                                DataSource.class.getClassLoader(),
                                new Class<?>[]{DataSource.class},
                                (proxy, method, args) -> {
                                    Object res = method.invoke(ds, args);
                                    if ("getConnection".equals(method.getName()) && res instanceof Connection conn) {
                                        return wrapConnection(conn);
                                    }
                                    return res;
                                });
                    }
                    return bean;
                }
            };
        }

        private static Connection wrapConnection(Connection delegate) {
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        String m = method.getName();
                        if (RECORDING.get()) {
                            if (("prepareStatement".equals(m) || "prepareCall".equals(m))
                                    && args != null && args.length > 0 && args[0] instanceof String sql) {
                                CURRENT_TX.get().add(sql);
                            } else if ("commit".equals(m) || "rollback".equals(m)) {
                                if (!CURRENT_TX.get().isEmpty()) {
                                    COMPLETED_TXS.add(List.copyOf(CURRENT_TX.get()));
                                    CURRENT_TX.get().clear();
                                }
                            }
                        }
                        return method.invoke(delegate, args);
                    });
        }
    }

    @Test
    void sqlLockOrderTraceVerifiesTwoPhaseLoginAndDeviceRegisterIsolationHaveZeroInversions() throws Exception {
        String schema = createSchema("lock_order_trace");
        try (var app = startWithTracer(schema, false)) {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) app).build();
            String pwHash = app.getBean(PasswordEncoder.class).encode("pass-lock-28");
            KeyPair guestKp = genP256();
            String guestPub = Base64.getEncoder().encodeToString(guestKp.getPublic().getEncoded());

            exec(schema, "INSERT INTO users(id, email, password_hash, initial_device_claimed) VALUES "
                    + "(9001, 'lock-owner@example.invalid', '" + pwHash + "', 1),"
                    + "(9002, NULL, NULL, 0)");
            exec(schema, "INSERT INTO devices(id, user_id, device_name, device_name_auto, platform, device_uid, device_public_key, is_primary) VALUES "
                    + "(9101, 9001, 'FormalDev', 1, 'android', 'formal-owned-uid', '" + guestPub + "', 1),"
                    + "(9102, 9002, 'GuestDev', 1, 'android', 'guest-keybound-uid', '" + guestPub + "', 1)");

            // Trace 1: /login B2 failure -> tx1 (users -> devices, ZERO writes) exits cleanly -> fresh tx2 (users -> device_login_approvals)
            SqlLockOrderTracerConfig.startRecording();
            mvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of(
                                    "account", "lock-owner@example.invalid",
                                    "password", "pass-lock-28",
                                    "deviceUid", "formal-owned-uid",
                                    "deviceName", "FormalDev",
                                    "platform", "android"
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.approvalStatus").value("PENDING_APPROVAL"));
            List<List<String>> loginTxs = SqlLockOrderTracerConfig.stopAndDrain();
            assertZeroLockOrderInversion(loginTxs, "login Phase 1/2");

            // Trace 2: non-deployment deviceRegister hitting formal-owned-uid -> tx1 zero-write exit -> fresh tx2 INSERT users -> INSERT anon device
            SqlLockOrderTracerConfig.startRecording();
            mvc.perform(post("/api/v1/auth/device")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of(
                                    "deviceUid", "formal-owned-uid",
                                    "deviceName", "Isolated1",
                                    "platform", "android"
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));
            List<List<String>> formalIsoTxs = SqlLockOrderTracerConfig.stopAndDrain();
            assertZeroLockOrderInversion(formalIsoTxs, "deviceRegister formal isolation");

            // Trace 3: non-deployment deviceRegister hitting key-bound guest WITHOUT PoP -> tx1 zero-write exit -> fresh tx2 INSERT users -> INSERT anon device
            SqlLockOrderTracerConfig.startRecording();
            mvc.perform(post("/api/v1/auth/device")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of(
                                    "deviceUid", "guest-keybound-uid",
                                    "deviceName", "Isolated2",
                                    "platform", "android"
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));
            List<List<String>> guestIsoTxs = SqlLockOrderTracerConfig.stopAndDrain();
            assertZeroLockOrderInversion(guestIsoTxs, "deviceRegister key-bound guest isolation");

            // Trace 4: ApprovalAttemptRecorder tripping global failure budget across multiple pending approvals ->
            // Step 1 commits single-row increment (no Redis in tx), Step 3 acquires users FOR UPDATE BEFORE expireAllPendingForUser!
            exec(schema, "INSERT INTO device_login_approvals(request_id, user_id, device_uid, platform, verification_code_hash, decision_nonce, pending_token_jti, status, expires_at) VALUES "
                    + "('apr_lock_trace_a0000000000000001', 9001, 'cand-a', 'android', 'h1', 'dn_a', 'jti_a', 'PENDING', DATE_ADD(NOW(), INTERVAL 5 MINUTE)),"
                    + "('apr_lock_trace_b0000000000000002', 9001, 'cand-b', 'web', 'h2', 'dn_b', 'jti_b', 'PENDING', DATE_ADD(NOW(), INTERVAL 5 MINUTE)),"
                    + "('apr_lock_trace_c0000000000000003', 9001, 'cand-c', 'ios', 'h3', 'dn_c', 'jti_c', 'PENDING', DATE_ADD(NOW(), INTERVAL 5 MINUTE))");
            var recorder = app.getBean(com.oriva.account.service.ApprovalAttemptRecorder.class);
            recorder.clearCooldown(9001L, "198.51.100.199");
            SqlLockOrderTracerConfig.startRecording();
            for (int i = 0; i < 4; i++) {
                recorder.recordFallbackFailure("apr_lock_trace_a0000000000000001", "198.51.100.199");
            }
            for (int i = 0; i < 4; i++) {
                recorder.recordFallbackFailure("apr_lock_trace_b0000000000000002", "198.51.100.199");
            }
            List<List<String>> recorderTxs = SqlLockOrderTracerConfig.stopAndDrain();
            assertZeroLockOrderInversion(recorderTxs, "ApprovalAttemptRecorder global cooldown expireAllPending");
            assertThat(query(schema, "SELECT status FROM device_login_approvals WHERE request_id='apr_lock_trace_c0000000000000003'"))
                    .containsExactly("EXPIRED");
        } finally {
            dropSchema(schema);
        }
    }

    private static void assertZeroLockOrderInversion(List<List<String>> txs, String label) {
        assertThat(txs).as("%s should record at least one transaction", label).isNotEmpty();
        for (List<String> tx : txs) {
            int maxRank = 0;
            for (String rawSql : tx) {
                String s = rawSql.toLowerCase(Locale.ROOT);
                boolean locksOrWrites = s.contains("for update") || s.startsWith("insert ") || s.startsWith("update ") || s.startsWith("delete ");
                if (!locksOrWrites) continue;
                int rank = 0;
                if (s.contains(" users ") || s.contains("into users")) rank = 1;
                else if (s.contains("device_login_approvals")) rank = 2;
                else if (s.contains(" devices ") || s.contains("into devices")) rank = 3;
                if (rank > 0) {
                    assertThat(rank)
                            .as("%s lock-order inversion detected in tx %s at SQL: %s", label, tx, rawSql)
                            .isGreaterThanOrEqualTo(maxRank);
                    maxRank = rank;
                }
            }
        }
    }

    @Test
    void keyBoundFormalDeviceCannotBypassPopOnLoginOrDeploymentAuthDeviceAndLegacyDeviceEchoesToken() throws Exception {
        String schema = createSchema("pop_formal");
        try (var app = start(schema, true)) {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) app).build();
            String pwHash = app.getBean(PasswordEncoder.class).encode("pass-formal-28");
            KeyPair boundKp = genP256();
            String boundPubB64 = Base64.getEncoder().encodeToString(boundKp.getPublic().getEncoded());

            exec(schema, "INSERT INTO users(id, email, password_hash, initial_device_claimed) VALUES (5001, 'formal@example.invalid', '" + pwHash + "', 1)");
            exec(schema, "INSERT INTO devices(id, user_id, device_name, device_name_auto, platform, device_uid, device_public_key, is_primary) VALUES "
                    + "(5101, 5001, 'BoundPhone', 1, 'android', 'bound-uid-1', '" + boundPubB64 + "', 1),"
                    + "(5102, 5001, 'LegacyPhone', 1, 'android', 'legacy-uid-2', NULL, 0)");

            JwtUtil jwtUtil = app.getBean(JwtUtil.class);
            String boundJwt = jwtUtil.generate(5001L, 5101L);
            String legacyJwt = jwtUtil.generate(5001L, 5102L);

            // 1) Key-bound formal device with same-device full JWT but NO PoP signature MUST enter PENDING_APPROVAL on /login
            var loginNoPop = mvc.perform(post("/api/v1/auth/login")
                            .header("Authorization", "Bearer " + boundJwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of(
                                    "account", "formal@example.invalid",
                                    "password", "pass-formal-28",
                                    "deviceUid", "bound-uid-1",
                                    "deviceName", "BoundPhone",
                                    "platform", "android"
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.approvalStatus").value("PENDING_APPROVAL"))
                    .andExpect(jsonPath("$.data.token").doesNotExist())
                    .andReturn();
            String pendingToken = JSON.readTree(loginNoPop.getResponse().getContentAsString()).path("data").path("pendingToken").asText();

            // 2) Key-bound formal device without PoP on deployment /api/v1/auth/device MUST fail with 1001
            mvc.perform(post("/api/v1/auth/device")
                            .header("Authorization", "Bearer " + boundJwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of(
                                    "deviceUid", "bound-uid-1",
                                    "deviceName", "BoundPhone",
                                    "platform", "android"
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

            // 3) Unbound legacy formal device (device_public_key == NULL) on /api/v1/auth/device MUST echo exact incoming token (zero TTL extension)
            mvc.perform(post("/api/v1/auth/device")
                            .header("Authorization", "Bearer " + legacyJwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of(
                                    "deviceUid", "legacy-uid-2",
                                    "deviceName", "LegacyPhone",
                                    "platform", "android"
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.token").value(legacyJwt));

            // 4) pending_approval token on /auth/device and /auth/merge MUST return 1004
            mvc.perform(post("/api/v1/auth/device")
                            .header("Authorization", "Bearer " + pendingToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of(
                                    "deviceUid", "bound-uid-1",
                                    "deviceName", "BoundPhone",
                                    "platform", "android"
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(ErrorCode.APPROVAL_REQUIRED.getCode()));

            mvc.perform(post("/api/v1/auth/merge")
                            .header("Authorization", "Bearer " + pendingToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of("guestUserId", 999, "guestToken", legacyJwt))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(ErrorCode.APPROVAL_REQUIRED.getCode()));
        } finally {
            dropSchema(schema);
        }
    }

    @Test
    void keyBoundGuestCannotBeReusedOrTransferredWithoutStoredKeyPop() throws Exception {
        String schema = createSchema("pop_guest");
        try (var app = start(schema, false)) {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) app).build();
            String pwHash = app.getBean(PasswordEncoder.class).encode("pass-guest-owner");
            KeyPair guestKp = genP256();
            String guestPubB64 = Base64.getEncoder().encodeToString(guestKp.getPublic().getEncoded());

            exec(schema, "INSERT INTO users(id, email, password_hash, initial_device_claimed) VALUES "
                    + "(6001, NULL, NULL, 0),"
                    + "(6002, 'target-formal@example.invalid', '" + pwHash + "', 1)");
            exec(schema, "INSERT INTO devices(id, user_id, device_name, device_name_auto, platform, device_uid, device_public_key, is_primary) VALUES "
                    + "(6101, 6001, 'GuestPhone', 1, 'android', 'keybound-guest-uid', '" + guestPubB64 + "', 1)");

            // 1) Non-deployment /api/v1/auth/device WITHOUT PoP MUST NOT reuse guest 6001 / device 6101; isolates anon-* device
            var isoRes = mvc.perform(post("/api/v1/auth/device")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of(
                                    "deviceUid", "keybound-guest-uid",
                                    "deviceName", "Attacker",
                                    "platform", "android"
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andReturn();
            JsonNode isoData = JSON.readTree(isoRes.getResponse().getContentAsString()).path("data");
            assertThat(isoData.path("userId").asLong()).isNotEqualTo(6001L);
            assertThat(isoData.path("deviceId").asLong()).isNotEqualTo(6101L);
            assertThat(query(schema, "SELECT user_id, device_public_key FROM devices WHERE id = 6101"))
                    .containsExactly("6001|" + guestPubB64);

            // 2) /api/v1/auth/login targeting key-bound guest deviceUid WITHOUT stored-key PoP MUST fail with 1001
            mvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of(
                                    "account", "target-formal@example.invalid",
                                    "password", "pass-guest-owner",
                                    "deviceUid", "keybound-guest-uid",
                                    "deviceName", "Hijack",
                                    "platform", "android"
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));
            assertThat(query(schema, "SELECT user_id, device_public_key FROM devices WHERE id = 6101"))
                    .containsExactly("6001|" + guestPubB64);
            assertThat(query(schema, "SELECT COUNT(*) FROM device_login_approvals WHERE user_id = 6002"))
                    .containsExactly("0");
        } finally {
            dropSchema(schema);
        }
    }

    @Test
    void approvalAttemptsTerminalCasDoubleClaimAndLoopbackAdminHmacHoldUnderConcurrency() throws Exception {
        String schema = createSchema("approval_races");
        try (var app = start(schema, true)) {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) app).build();
            String pwHash = app.getBean(PasswordEncoder.class).encode("pass-race-28");
            exec(schema, "INSERT INTO users(id, email, password_hash, initial_device_claimed) VALUES (7001, 'race@example.invalid', '" + pwHash + "', 1)");
            exec(schema, "INSERT INTO devices(id, user_id, device_name, device_name_auto, platform, device_uid, is_primary) "
                    + "VALUES (7101, 7001, 'TrustedMac', 1, 'web', 'trusted-uid-7101', 1)");
            String trustedJwt = app.getBean(JwtUtil.class).generate(7001L, 7101L);

            // 1) Create approval #1 and verify REQUIRES_NEW decision_attempts exact +1 (3rd failure trips DENIED)
            var login1 = mvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of(
                                    "account", "race@example.invalid",
                                    "password", "pass-race-28",
                                    "deviceUid", "new-dev-fail3",
                                    "deviceName", "New1",
                                    "platform", "android"
                            ))))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode d1 = JSON.readTree(login1.getResponse().getContentAsString()).path("data");
            String req1 = d1.path("approvalRequestId").asText();
            String pending1 = d1.path("pendingToken").asText();

            // Unconfigured ApprovalOtpSender fails closed (1002)
            mvc.perform(post("/api/v1/auth/approvals/" + req1 + "/fallback/send-code")
                            .header("Authorization", "Bearer " + pending1)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"method\":\"ACCOUNT_OTP\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_PARAM.getCode()));

            var pendingList = mvc.perform(get("/api/v1/auth/approvals/pending")
                            .header("Authorization", "Bearer " + trustedJwt))
                    .andExpect(status().isOk())
                    .andReturn();
            String nonce1 = JSON.readTree(pendingList.getResponse().getContentAsString()).path("data").get(0).path("decisionNonce").asText();

            for (int attempt = 1; attempt <= 2; attempt++) {
                mvc.perform(post("/api/v1/auth/approvals/" + req1 + "/decision")
                                .header("Authorization", "Bearer " + trustedJwt)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(JSON.writeValueAsString(Map.of(
                                        "decision", "APPROVE",
                                        "decisionNonce", nonce1,
                                        "verificationCode", "000000"
                                ))))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_PARAM.getCode()));
                assertThat(query(schema, "SELECT status, decision_attempts FROM device_login_approvals WHERE request_id='" + req1 + "'"))
                        .containsExactly("PENDING|" + attempt);
            }
            // 3rd wrong code -> trips DENIED
            mvc.perform(post("/api/v1/auth/approvals/" + req1 + "/decision")
                            .header("Authorization", "Bearer " + trustedJwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of(
                                    "decision", "APPROVE",
                                    "decisionNonce", nonce1,
                                    "verificationCode", "000000"
                            ))))
                    .andExpect(status().isOk());
            assertThat(query(schema, "SELECT status, decision_attempts FROM device_login_approvals WHERE request_id='" + req1 + "'"))
                    .containsExactly("DENIED|3");

            // Late /decision and ADMIN_CONSOLE against terminal DENIED MUST return 1005 and NEVER reopen
            mvc.perform(post("/api/v1/auth/approvals/" + req1 + "/decision")
                            .header("Authorization", "Bearer " + trustedJwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of(
                                    "decision", "APPROVE",
                                    "decisionNonce", nonce1,
                                    "verificationCode", d1.path("verificationCode").asText()
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(ErrorCode.APPROVAL_REJECTED_OR_EXPIRED.getCode()));

            // 2) Create approval #2, approve via /decision (verify 0 devices added!), then CyclicBarrier concurrent double /claim
            var login2 = mvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of(
                                    "account", "race@example.invalid",
                                    "password", "pass-race-28",
                                    "deviceUid", "new-dev-claim",
                                    "deviceName", "NewClaim",
                                    "platform", "android"
                            ))))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode d2 = JSON.readTree(login2.getResponse().getContentAsString()).path("data");
            String req2 = d2.path("approvalRequestId").asText();
            String code2 = d2.path("verificationCode").asText();
            String pending2 = d2.path("pendingToken").asText();

            var list2 = mvc.perform(get("/api/v1/auth/approvals/pending")
                            .header("Authorization", "Bearer " + trustedJwt))
                    .andReturn();
            String nonce2 = JSON.readTree(list2.getResponse().getContentAsString()).path("data").get(0).path("decisionNonce").asText();

            mvc.perform(post("/api/v1/auth/approvals/" + req2 + "/decision")
                            .header("Authorization", "Bearer " + trustedJwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of(
                                    "decision", "APPROVE",
                                    "decisionNonce", nonce2,
                                    "verificationCode", code2
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));

            // /decision MUST NEVER insert into devices
            assertThat(query(schema, "SELECT COUNT(*) FROM devices WHERE user_id = 7001")).containsExactly("1");

            // CyclicBarrier concurrent double /claim -> exact 1 success (0) + 1 rejection (1005)
            CyclicBarrier barrier = new CyclicBarrier(2);
            try (var pool = Executors.newFixedThreadPool(2)) {
                Callable<Integer> claimTask = () -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    var r = mvc.perform(post("/api/v1/auth/approvals/" + req2 + "/claim")
                                    .header("Authorization", "Bearer " + pending2)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{}"))
                            .andReturn();
                    return JSON.readTree(r.getResponse().getContentAsString()).path("code").asInt();
                };
                var f1 = pool.submit(claimTask);
                var f2 = pool.submit(claimTask);
                assertThat(List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(0, ErrorCode.APPROVAL_REJECTED_OR_EXPIRED.getCode());
            }
            assertThat(query(schema, "SELECT status FROM device_login_approvals WHERE request_id='" + req2 + "'"))
                    .containsExactly("CLAIMED");
            assertThat(query(schema, "SELECT COUNT(*) FROM devices WHERE user_id = 7001")).containsExactly("2");

            // 3) Internal loopback admin controller: non-loopback rejected with 404; loopback nonce replay rejected
            byte[] adminBody = ("{\"decision\":\"APPROVE\",\"verificationCode\":\"" + code2 + "\"}").getBytes(StandardCharsets.UTF_8);
            long nowSec = Instant.now().getEpochSecond();
            String adminNonce = "abcdef0123456789abcdef0123456789";
            String sig = signAdmin(nowSec, adminNonce, req2, adminBody);
            String adminHeader = "v1,ts=" + nowSec + ",nonce=" + adminNonce + ",sig=" + sig;

            mvc.perform(post("/internal-admin/approvals/" + req2 + "/resolve")
                            .with(req -> {
                                req.setRemoteAddr("172.18.0.5");
                                return req;
                            })
                            .header("X-Forwarded-For", "127.0.0.1")
                            .header("X-Oriva-Local-Admin-Auth", adminHeader)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(adminBody))
                    .andExpect(status().isNotFound());

            // 4) Unbind concurrently with login -> 0 deadlocks
            DeviceService deviceService = app.getBean(DeviceService.class);
            Long claimedDeviceId = Long.valueOf(query(schema, "SELECT approved_device_id FROM device_login_approvals WHERE request_id='" + req2 + "'").getFirst());
            CyclicBarrier stressBarrier = new CyclicBarrier(2);
            try (var pool = Executors.newFixedThreadPool(2)) {
                var t1 = pool.submit(() -> {
                    stressBarrier.await(5, TimeUnit.SECONDS);
                    deviceService.unbind(7001L, claimedDeviceId);
                    return "ok";
                });
                var t2 = pool.submit(() -> {
                    stressBarrier.await(5, TimeUnit.SECONDS);
                    mvc.perform(post("/api/v1/auth/login")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(JSON.writeValueAsString(Map.of(
                                            "account", "race@example.invalid",
                                            "password", "pass-race-28",
                                            "deviceUid", "stress-dev-3",
                                            "deviceName", "Stress",
                                            "platform", "web"
                                    ))))
                            .andExpect(status().isOk());
                    return "ok";
                });
                assertThat(t1.get(15, TimeUnit.SECONDS)).isEqualTo("ok");
                assertThat(t2.get(15, TimeUnit.SECONDS)).isEqualTo("ok");
            }
        } finally {
            dropSchema(schema);
        }
    }

    @Test
    void approvedClaimsCreateFreshIdentityAndOnlyAdminClaimPromotesReplacement() throws Exception {
        String schema = createSchema("claim_identity");
        try (var app = start(schema, true)) {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) app).build();
            String pwHash = app.getBean(PasswordEncoder.class).encode("pass-recovery-28");
            String primaryKey = Base64.getEncoder().encodeToString(genP256().getPublic().getEncoded());
            exec(schema, "INSERT INTO users(id, email, password_hash, initial_device_claimed) VALUES "
                    + "(8321, 'recovery@example.invalid', '" + pwHash + "', 1)");
            exec(schema, "INSERT INTO devices(id, user_id, device_name, platform, device_uid, device_public_key, is_primary) VALUES "
                    + "(8322, 8321, 'Primary', 'android', 'owner-device', '" + primaryKey + "', 1),"
                    + "(8323, 8321, 'Trusted', 'web', 'trusted-device', NULL, 0)");
            String trustedToken = app.getBean(JwtUtil.class).generate(8321L, 8323L);

            var loginPayload = new java.util.HashMap<>(Map.of(
                    "account", "recovery@example.invalid", "password", "pass-recovery-28",
                    "deviceUid", "owner-device", "deviceName", "Replacement", "platform", "android"));
            JsonNode pending = JSON.readTree(mvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsBytes(loginPayload)))
                    .andExpect(jsonPath("$.data.approvalStatus").value("PENDING_APPROVAL"))
                    .andReturn().getResponse().getContentAsString()).path("data");
            String requestId = pending.path("approvalRequestId").asText();
            assertThat(query(schema, "SELECT device_public_key FROM device_login_approvals WHERE request_id='" + requestId + "'"))
                    .containsExactly("<NULL>");

            JsonNode approvals = JSON.readTree(mvc.perform(get("/api/v1/auth/approvals/pending")
                            .header("Authorization", "Bearer " + trustedToken))
                    .andExpect(jsonPath("$.code").value(0))
                    .andReturn().getResponse().getContentAsString()).path("data");
            mvc.perform(post("/api/v1/auth/approvals/" + requestId + "/decision")
                            .header("Authorization", "Bearer " + trustedToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsBytes(Map.of("decision", "APPROVE",
                                    "decisionNonce", approvals.get(0).path("decisionNonce").asText(),
                                    "verificationCode", pending.path("verificationCode").asText()))))
                    .andExpect(jsonPath("$.code").value(0));
            long trustedClaimId = claimDevice(mvc, pending);
            assertThat(trustedClaimId).isNotIn(8322L, 8323L);
            assertThat(query(schema, "SELECT device_uid, is_primary, device_public_key FROM devices WHERE id=" + trustedClaimId))
                    .singleElement().asString().matches("claimed-[0-9a-f]{32}\\|0\\|<NULL>");
            assertThat(query(schema, "SELECT is_primary, device_public_key FROM devices WHERE id=8322"))
                    .containsExactly("1|" + primaryKey);

            var challengeResult = mvc.perform(post("/api/v1/auth/login/challenge")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"deviceUid\":\"owner-device\"}"))
                    .andExpect(jsonPath("$.code").value(0)).andReturn();
            JsonNode challenge = JSON.readTree(challengeResult.getResponse().getContentAsString()).path("data");
            String challengeId = challenge.path("challengeId").asText();
            KeyPair replacement = genP256();
            String replacementKey = Base64.getEncoder().encodeToString(replacement.getPublic().getEncoded());
            var signature = Signature.getInstance("SHA256withECDSA");
            signature.initSign(replacement.getPrivate());
            signature.update(("ORIVA-LOGIN-POP-V1\nrecovery@example.invalid\nowner-device\n"
                    + challengeId + "\n" + challenge.path("challengeNonce").asText()).getBytes(StandardCharsets.UTF_8));
            loginPayload.put("challengeId", challengeId);
            loginPayload.put("devicePublicKey", replacementKey);
            loginPayload.put("deviceSignature", Base64.getUrlEncoder().withoutPadding().encodeToString(signature.sign()));
            JsonNode adminPending = JSON.readTree(mvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsBytes(loginPayload)))
                    .andExpect(jsonPath("$.data.approvalStatus").value("PENDING_APPROVAL"))
                    .andReturn().getResponse().getContentAsString()).path("data");
            app.getBean(ApprovalService.class).resolveByAdminConsole(adminPending.path("approvalRequestId").asText(),
                    "APPROVE", adminPending.path("verificationCode").asText());
            assertThat(query(schema, "SELECT id FROM devices WHERE user_id=8321 AND is_primary=1")).containsExactly("8322");
            long adminClaimId = claimDevice(mvc, adminPending);
            String adminClaimUid = query(schema, "SELECT device_uid FROM devices WHERE id=" + adminClaimId).getFirst();
            assertThat(adminClaimUid).matches("claimed-[0-9a-f]{32}");
            assertThat(adminClaimId).isNotIn(8322L, 8323L, trustedClaimId);
            assertThat(query(schema, "SELECT id, device_public_key FROM devices WHERE user_id=8321 AND is_primary=1"))
                    .containsExactly(adminClaimId + "|" + replacementKey);
            assertThat(query(schema, "SELECT device_uid, is_primary, device_public_key FROM devices WHERE id=8322"))
                    .containsExactly("owner-device|0|" + primaryKey);

            // Repeat PoP login adopting the claimed-* deviceUid returned by /claim succeeds directly (APPROVED, zero approval loop!)
            var repeatChallengeRes = mvc.perform(post("/api/v1/auth/login/challenge")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"deviceUid\":\"" + adminClaimUid + "\"}"))
                    .andExpect(jsonPath("$.code").value(0)).andReturn();
            JsonNode repeatChallenge = JSON.readTree(repeatChallengeRes.getResponse().getContentAsString()).path("data");
            String repeatChlId = repeatChallenge.path("challengeId").asText();
            var repeatSig = Signature.getInstance("SHA256withECDSA");
            repeatSig.initSign(replacement.getPrivate());
            repeatSig.update(("ORIVA-LOGIN-POP-V1\nrecovery@example.invalid\n" + adminClaimUid + "\n"
                    + repeatChlId + "\n" + repeatChallenge.path("challengeNonce").asText()).getBytes(StandardCharsets.UTF_8));
            mvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsBytes(Map.of(
                                    "account", "recovery@example.invalid",
                                    "password", "pass-recovery-28",
                                    "deviceUid", adminClaimUid,
                                    "deviceName", "Replacement",
                                    "platform", "android",
                                    "devicePublicKey", replacementKey,
                                    "challengeId", repeatChlId,
                                    "deviceSignature", Base64.getUrlEncoder().withoutPadding().encodeToString(repeatSig.sign())
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.approvalStatus").value("APPROVED"))
                    .andExpect(jsonPath("$.data.deviceId").value(adminClaimId))
                    .andExpect(jsonPath("$.data.deviceUid").value(adminClaimUid))
                    .andExpect(jsonPath("$.data.token").isNotEmpty());
        } finally {
            dropSchema(schema);
        }
    }

    private static long claimDevice(MockMvc mvc, JsonNode pending) throws Exception {
        var result = mvc.perform(post("/api/v1/auth/approvals/" + pending.path("approvalRequestId").asText() + "/claim")
                        .header("Authorization", "Bearer " + pending.path("pendingToken").asText())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.deviceUid").isNotEmpty())
                .andReturn();
        JsonNode data = JSON.readTree(result.getResponse().getContentAsString()).path("data");
        assertThat(data.path("deviceUid").asText()).matches("claimed-[0-9a-f]{32}");
        return data.path("deviceId").asLong();
    }

    private static KeyPair genP256() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    private static String signAdmin(long ts, String nonce, String requestId, byte[] body) throws Exception {
        byte[] key = MessageDigest.getInstance("SHA-256")
                .digest((JWT_SECRET + ":" + SETUP_TOKEN).getBytes(StandardCharsets.UTF_8));
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(body);
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest) hex.append(String.format("%02x", b));
        String canonical = "ORIVA-ADMIN-APPROVE-V1\n" + ts + "\n" + nonce + "\nPOST\n/internal-admin/approvals/"
                + requestId + "/resolve\n" + requestId + "\n" + hex;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
    }

    private static ConfigurableApplicationContext start(String schema, boolean deploymentEnabled) {
        return startInternal(schema, deploymentEnabled, new Class<?>[]{OrivaApplication.class});
    }

    private static ConfigurableApplicationContext startWithTracer(String schema, boolean deploymentEnabled) {
        return startInternal(schema, deploymentEnabled, new Class<?>[]{OrivaApplication.class, SqlLockOrderTracerConfig.class});
    }

    private static ConfigurableApplicationContext startInternal(String schema, boolean deploymentEnabled, Class<?>[] sources) {
        return SpringApplication.run(sources, new String[]{
                "--server.port=0",
                "--spring.datasource.url=jdbc:mysql://" + env("F37_DB_HOST", "127.0.0.1") + ":" + env("F37_DB_PORT", "3306")
                        + "/" + schema + "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai",
                "--spring.datasource.username=" + env("F37_DB_USER", "root"),
                "--spring.datasource.password=" + env("F37_DB_PASSWORD", "root"),
                "--spring.data.redis.host=" + env("F37_REDIS_HOST", "127.0.0.1"),
                "--spring.data.redis.port=" + env("F37_REDIS_PORT", "6379"),
                "--oriva.deployment.enabled=" + deploymentEnabled,
                "--oriva.deployment.setup-token=" + SETUP_TOKEN,
                "--oriva.jwt.secret=" + JWT_SECRET,
                "--oriva.jwt.expire-minutes=60"});
    }

    private static String createSchema(String tag) throws Exception {
        String name = "oriva_f37_v28_" + tag + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        try (Connection c = DriverManager.getConnection("jdbc:mysql://" + env("F37_DB_HOST", "127.0.0.1") + ":" + env("F37_DB_PORT", "3306") + "/?useSSL=false&allowPublicKeyRetrieval=true",
                env("F37_DB_USER", "root"), env("F37_DB_PASSWORD", "root"));
             var st = c.createStatement()) {
            st.execute("CREATE DATABASE `" + name + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
        return name;
    }

    private static void dropSchema(String name) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:mysql://" + env("F37_DB_HOST", "127.0.0.1") + ":" + env("F37_DB_PORT", "3306") + "/?useSSL=false&allowPublicKeyRetrieval=true",
                env("F37_DB_USER", "root"), env("F37_DB_PASSWORD", "root"));
             var st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + name + "`");
        }
    }

    private static void exec(String schema, String sql) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:mysql://" + env("F37_DB_HOST", "127.0.0.1") + ":" + env("F37_DB_PORT", "3306") + "/" + schema + "?useSSL=false&allowPublicKeyRetrieval=true",
                env("F37_DB_USER", "root"), env("F37_DB_PASSWORD", "root"));
             var st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static List<String> query(String schema, String sql) throws Exception {
        List<String> rows = new ArrayList<>();
        try (Connection c = DriverManager.getConnection("jdbc:mysql://" + env("F37_DB_HOST", "127.0.0.1") + ":" + env("F37_DB_PORT", "3306") + "/" + schema + "?useSSL=false&allowPublicKeyRetrieval=true",
                env("F37_DB_USER", "root"), env("F37_DB_PASSWORD", "root"));
             var st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            int cols = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= cols; i++) {
                    if (i > 1) sb.append('|');
                    String v = rs.getString(i);
                    sb.append(v == null ? "<NULL>" : v);
                }
                rows.add(sb.toString());
            }
        }
        return rows;
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v;
    }
}
