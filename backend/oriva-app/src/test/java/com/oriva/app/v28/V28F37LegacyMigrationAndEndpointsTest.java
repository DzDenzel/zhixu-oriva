package com.oriva.app.v28;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oriva.OrivaApplication;
import com.oriva.account.dto.LoginRequest;
import com.oriva.account.service.AuthService;
import com.oriva.app.setup.SetupService;
import com.oriva.common.ErrorCode;
import com.oriva.common.auth.JwtUtil;
import com.oriva.sync.service.SyncService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ORIVA v2.8.0 Astra Gate #1 & Gate #10 (Real MySQL 8.0 F37 Isolated Schema):
 * <ul>
 *   <li>Legacy pre-v2.8 formal account with {@code 0} bound devices is backfilled to {@code initial_device_claimed = 1}
 *       by Flyway {@code V13} and MUST enter {@code PENDING_APPROVAL} on {@code /api/v1/auth/login}
 *       (contrasted with post-V13 {@link SetupService#initialize} / {@link AuthService#register} single-use {@code 0 -> 1});</li>
 *   <li>Legacy pre-v2.8 {@code status = 0} {@code journal_entries} are backfilled into {@code creation_tombstones},
 *       populated with {@code purged_at = COALESCE(updated_at, created_at)}, and scrubbed ({@code content=''},
 *       {@code mood=NULL}, {@code tags=NULL}); {@code > 30d} tombstones return 0 rows on {@code /api/v1/sync/pull}
 *       and {@code < 30d} tombstones stop returning once aged past 30 days;</li>
 *   <li>Broken {@code V14__intentional_syntax_error.sql} blocks startup and records {@code 14|SQL|0};</li>
 *   <li>HTTP gates on {@code /api/v1/events}, {@code /api/v1/client/release}, {@code /recycle-bin} ({@code STRICT_CSP}),
 *       and zero-SSRF {@code POST /api/v1/deployment/wizard/render}.</li>
 * </ul>
 */
@EnabledIfEnvironmentVariable(named = "F37_ENABLED", matches = "true")
class V28F37LegacyMigrationAndEndpointsTest {

    private static final String PREFIX = "oriva_f37_v28_";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void legacyZeroDeviceFormalAccountAndDeletedJournalsMigrateSafelyToV13() throws Exception {
        try (IsolatedSchema schema = new IsolatedSchema("legacy_v12_to_v13")) {
            // 1) Migrate to V12 and seed pre-v2.8 production state
            String encodedPw;
            try (var v12App = start(schema, "--spring.flyway.target=12")) {
                encodedPw = v12App.getBean(PasswordEncoder.class).encode("legacy-pass-28");
            }
            schema.execute("INSERT INTO users(id, email, password_hash) VALUES "
                    + "(7001, 'legacy-zero-dev@example.invalid', '" + encodedPw + "'),"
                    + "(7002, NULL, NULL)");
            // 7001 has 0 bound devices (e.g. previously unbound all devices); 7002 is an anonymous guest row.
            schema.execute("INSERT INTO journal_entries(id, user_id, client_id, entry_date, mood, tags, content, status, version, created_at, updated_at) VALUES "
                    + "(8101, 7001, 'cid-old-45d', '2026-10-01', '焦虑', '[\"私密\"]', '超过30天敏感正文', 0, 2, "
                    + "CURRENT_TIMESTAMP - INTERVAL 45 DAY, CURRENT_TIMESTAMP - INTERVAL 45 DAY),"
                    + "(8102, 7001, 'cid-recent-5d', '2026-11-30', '平静', '[\"复盘\"]', '未满30天敏感正文', 0, 1, "
                    + "CURRENT_TIMESTAMP - INTERVAL 5 DAY, CURRENT_TIMESTAMP - INTERVAL 5 DAY),"
                    + "(8103, 7001, 'cid-active', '2026-12-01', '开心', '[\"日常\"]', '正常活跃日记', 1, 0, "
                    + "CURRENT_TIMESTAMP - INTERVAL 1 DAY, CURRENT_TIMESTAMP - INTERVAL 1 DAY)");

            // 2) Upgrade to V13 (v2.8)
            try (var app = start(schema, "--oriva.deployment.enabled=true", "--oriva.deployment.setup-token=v28-f37-secret")) {
                assertThat(schema.query("SELECT id, initial_device_claimed FROM users ORDER BY id"))
                        .containsExactly("7001|1", "7002|0");

                // Legacy 0-device formal account MUST NOT bypass 4b approval on /login
                AuthService authService = app.getBean(AuthService.class);
                LoginRequest loginReq = new LoginRequest();
                loginReq.setAccount("legacy-zero-dev@example.invalid");
                loginReq.setPassword("legacy-pass-28");
                loginReq.setDeviceUid("attacker-spoofed-uid");
                loginReq.setDeviceName("Spoofed Device");
                loginReq.setPlatform("web");

                var loginRes = authService.login(loginReq);
                assertThat(loginRes.getApprovalStatus()).isEqualTo("PENDING_APPROVAL");
                assertThat(loginRes.getToken()).isNull();
                assertThat(loginRes.getDeviceId()).isNull();
                assertThat(loginRes.getPendingToken()).isNotBlank();
                assertThat(schema.query("SELECT COUNT(*) FROM devices WHERE user_id=7001")).containsExactly("0");

                // Legacy status=0 journals MUST be scrubbed & tombstoned in creation_tombstones
                assertThat(schema.query("SELECT id, content, mood, tags, purged_at IS NOT NULL FROM journal_entries WHERE user_id=7001 ORDER BY id"))
                        .containsExactly(
                                "8101||<NULL>|<NULL>|1",
                                "8102||<NULL>|<NULL>|1",
                                "8103|正常活跃日记|开心|[\"日常\"]|0"
                        );
                assertThat(schema.query("SELECT entity_type, client_id, target_id FROM creation_tombstones WHERE user_id=7001 ORDER BY target_id"))
                        .containsExactly("JOURNAL|cid-old-45d|8101", "JOURNAL|cid-recent-5d|8102");

                // /sync/pull returns active + <30d tombstone (8102), ZERO >30d tombstone (8101)
                SyncService syncService = app.getBean(SyncService.class);
                var pullBeforeAging = syncService.pull(7001L);
                assertThat(pullBeforeAging.getJournals()).extracting("id").containsExactlyInAnyOrder(8102L, 8103L);

                // Age 8102 past 30 days -> /sync/pull stops returning it immediately
                schema.execute("UPDATE journal_entries SET purged_at = CURRENT_TIMESTAMP(3) - INTERVAL 31 DAY WHERE id = 8102");
                var pullAfterAging = syncService.pull(7001L);
                assertThat(pullAfterAging.getJournals()).extracting("id").containsExactly(8103L);
            }
        }
    }

    @Test
    void postV13SetupOwnerConsumesInitialDeviceQuotaExactlyOnceAndUnbindDoesNotResetIt() throws Exception {
        try (IsolatedSchema schema = new IsolatedSchema("post_v13_owner_quota")) {
            try (var app = start(schema, "--oriva.deployment.enabled=true", "--oriva.deployment.setup-token=v28-setup-tok")) {
                SetupService setup = app.getBean(SetupService.class);
                setup.initialize(new SetupService.SetupRequest(
                        "v28-setup-tok", "V28测试实例", "owner-v28@example.invalid", "owner-pass-28", "https://oriva.example.com"
                ));
                Long ownerId = Long.valueOf(schema.query("SELECT id FROM users WHERE email='owner-v28@example.invalid'").getFirst());
                assertThat(schema.query("SELECT initial_device_claimed FROM users WHERE id=" + ownerId)).containsExactly("0");

                // First login consumes 0 -> 1 directly
                AuthService authService = app.getBean(AuthService.class);
                LoginRequest first = new LoginRequest();
                first.setAccount("owner-v28@example.invalid");
                first.setPassword("owner-pass-28");
                first.setDeviceUid("owner-first-device");
                first.setDeviceName("Owner Phone");
                first.setPlatform("android");
                var firstRes = authService.login(first);
                assertThat(firstRes.getToken()).isNotBlank();
                assertThat(firstRes.getDeviceId()).isNotNull();
                assertThat(schema.query("SELECT initial_device_claimed FROM users WHERE id=" + ownerId)).containsExactly("1");

                // Unbind the only device -> initial_device_claimed MUST remain 1 (irreversible!)
                app.getBean(com.oriva.account.service.DeviceService.class).unbind(ownerId, firstRes.getDeviceId());
                assertThat(schema.query("SELECT COUNT(*) FROM devices WHERE user_id=" + ownerId)).containsExactly("0");
                assertThat(schema.query("SELECT initial_device_claimed FROM users WHERE id=" + ownerId)).containsExactly("1");

                // Re-login after unbinding all devices MUST enter PENDING_APPROVAL (no empty-device bypass!)
                LoginRequest second = new LoginRequest();
                second.setAccount("owner-v28@example.invalid");
                second.setPassword("owner-pass-28");
                second.setDeviceUid("owner-second-device");
                second.setDeviceName("Second Device");
                second.setPlatform("web");
                var secondRes = authService.login(second);
                assertThat(secondRes.getApprovalStatus()).isEqualTo("PENDING_APPROVAL");
                assertThat(secondRes.getToken()).isNull();
            }
        }
    }

    @Test
    void brokenV14FixtureBlocksApplicationStartupWithFailedHistoryEntry() throws Exception {
        try (IsolatedSchema schema = new IsolatedSchema("broken_v14")) {
            assertThatThrownBy(() -> start(schema, "--spring.flyway.locations=classpath:db/migration,classpath:db/f37-broken"))
                    .hasStackTraceContaining("V14__intentional_syntax_error.sql");
            assertThat(schema.query("SELECT version,type,success FROM flyway_schema_history ORDER BY installed_rank"))
                    .endsWith("13|SQL|1", "14|SQL|0");
        }
    }

    @Test
    void queryHeaderHygieneStrictCspRecycleBinRouteAndZeroSsrfWizardRenderHoldEndToEnd() throws Exception {
        try (IsolatedSchema schema = new IsolatedSchema("v28_http_gates")) {
            try (var app = start(schema, "--oriva.deployment.enabled=true", "--oriva.deployment.setup-token=v28-http-secret")) {
                app.getBean(SetupService.class).initialize(new SetupService.SetupRequest(
                        "v28-http-secret", "V28门禁实例", "gate-owner@example.invalid", "gate-pass-28", "https://oriva.example.com"
                ));
                Long ownerId = Long.valueOf(schema.query("SELECT id FROM users WHERE email='gate-owner@example.invalid'").getFirst());
                schema.execute("INSERT INTO devices(id, user_id, device_name, device_name_auto, platform, device_uid, is_primary) "
                        + "VALUES (7701, " + ownerId + ", 'Web', 1, 'web', 'web-gate-01', 1)");
                JwtUtil jwtUtil = app.getBean(JwtUtil.class);
                String fullToken = jwtUtil.generate(ownerId, 7701L);

                MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) app).build();

                // 1) /recycle-bin served with STRICT_CSP preserving connect-src 'self'
                mvc.perform(get("/recycle-bin").accept(MediaType.TEXT_HTML))
                        .andExpect(status().isOk())
                        .andExpect(header().string("Content-Security-Policy", org.hamcrest.Matchers.containsString("connect-src 'self'")));

                // 2) /api/v1/client/release valid vs malformed/duplicate/unknown query & duplicate Authorization
                mvc.perform(get("/api/v1/client/release")
                                .queryParam("platform", "android")
                                .queryParam("clientVersion", "2.8.0")
                                .queryParam("versionCode", "11")
                                .header("Authorization", "Bearer " + fullToken))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.code").value(0))
                        .andExpect(jsonPath("$.data.migrationVersion").value("13"));

                mvc.perform(get("/api/v1/client/release?unknown=1")
                                .header("Authorization", "Bearer " + fullToken))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_PARAM.getCode()));

                mvc.perform(get("/api/v1/client/release?platform=android&platform=web")
                                .header("Authorization", "Bearer " + fullToken))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_PARAM.getCode()));

                // 3) /api/v1/events rejects non-empty query
                mvc.perform(get("/api/v1/events?token=abc")
                                .header("Authorization", "Bearer " + fullToken))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_PARAM.getCode()));

                // 4) /api/v1/deployment/wizard/render makes ZERO outbound network/DNS calls (Gate #10)
                List<URI> outboundAttempts = new CopyOnWriteArrayList<>();
                ProxySelector previousSelector = ProxySelector.getDefault();
                ProxySelector.setDefault(new ProxySelector() {
                    @Override
                    public List<Proxy> select(URI uri) {
                        outboundAttempts.add(uri);
                        throw new AssertionError("wizard/render MUST NOT initiate outbound network connection: " + uri);
                    }

                    @Override
                    public void connectFailed(URI uri, SocketAddress sa, java.io.IOException ioe) {
                        outboundAttempts.add(uri);
                    }
                });
                try {
                    String payload = JSON.writeValueAsString(Map.of(
                            "topology", "PUBLIC_CADDY_HTTPS",
                            "domain", "unresolvable-no-dns-probe.example.com",
                            "port", 8080,
                            "projectName", "oriva",
                            "timezone", "Asia/Shanghai"
                    ));
                    var res = mvc.perform(post("/api/v1/deployment/wizard/render")
                                    .header("Authorization", "Bearer " + fullToken)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(payload))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.code").value(0))
                            .andReturn();
                    JsonNode data = JSON.readTree(res.getResponse().getContentAsString()).path("data");
                    assertThat(data.path("canonicalOrigin").asText()).isEqualTo("https://unresolvable-no-dns-probe.example.com");
                    assertThat(data.path("nginxSseSnippet").asText()).doesNotContain("$request_uri").doesNotContain("$args");
                    assertThat(outboundAttempts).isEmpty();

                    // Malicious vector rejected with 1002
                    String badPayload = JSON.writeValueAsString(Map.of(
                            "topology", "PUBLIC_CADDY_HTTPS",
                            "domain", "evil.example.com\nreverse_proxy 127.0.0.1:22",
                            "port", 3306,
                            "projectName", "../escape",
                            "timezone", "Asia/Shanghai"
                    ));
                    mvc.perform(post("/api/v1/deployment/wizard/render")
                                    .header("Authorization", "Bearer " + fullToken)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(badPayload))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_PARAM.getCode()));
                } finally {
                    ProxySelector.setDefault(previousSelector);
                }
            }
        }
    }

    private static ConfigurableApplicationContext start(IsolatedSchema schema, String... extraArgs) {
        List<String> args = new ArrayList<>(List.of(
                "--server.port=0",
                "--spring.datasource.url=" + schema.jdbcUrl(),
                "--spring.datasource.username=" + env("F37_DB_USER", "root"),
                "--spring.datasource.password=" + env("F37_DB_PASSWORD", "root"),
                "--spring.data.redis.host=" + env("F37_REDIS_HOST", "127.0.0.1"),
                "--spring.data.redis.port=" + env("F37_REDIS_PORT", "6379"),
                "--oriva.jwt.secret=oriva-f37-v28-jwt-secret-key-32bytes",
                "--oriva.jwt.expire-minutes=60"
        ));
        args.addAll(List.of(extraArgs));
        return SpringApplication.run(OrivaApplication.class, args.toArray(String[]::new));
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v;
    }

    private static final class IsolatedSchema implements AutoCloseable {
        final String name;
        private final String host = env("F37_DB_HOST", "127.0.0.1");
        private final String port = env("F37_DB_PORT", "3306");
        private final String user = env("F37_DB_USER", "root");
        private final String pass = env("F37_DB_PASSWORD", "root");

        IsolatedSchema(String tag) throws Exception {
            this.name = PREFIX + tag + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            try (Connection c = DriverManager.getConnection("jdbc:mysql://" + host + ":" + port + "/?useSSL=false&allowPublicKeyRetrieval=true", user, pass);
                 var st = c.createStatement()) {
                st.execute("CREATE DATABASE `" + name + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
            }
        }

        String jdbcUrl() {
            return "jdbc:mysql://" + host + ":" + port + "/" + name
                    + "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai";
        }

        void execute(String sql) throws Exception {
            try (Connection c = DriverManager.getConnection(jdbcUrl(), user, pass);
                 var st = c.createStatement()) {
                st.execute(sql);
            }
        }

        List<String> query(String sql) throws Exception {
            List<String> rows = new ArrayList<>();
            try (Connection c = DriverManager.getConnection(jdbcUrl(), user, pass);
                 var st = c.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                int cols = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 1; i <= cols; i++) {
                        if (i > 1) sb.append('|');
                        String val = rs.getString(i);
                        sb.append(val == null ? "<NULL>" : val);
                    }
                    rows.add(sb.toString());
                }
            }
            return rows;
        }

        @Override
        public void close() throws Exception {
            try (Connection c = DriverManager.getConnection("jdbc:mysql://" + host + ":" + port + "/?useSSL=false&allowPublicKeyRetrieval=true", user, pass);
                 var st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS `" + name + "`");
            }
        }
    }
}
