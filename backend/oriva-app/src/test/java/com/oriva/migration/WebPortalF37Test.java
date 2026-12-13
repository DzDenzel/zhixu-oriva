package com.oriva.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.oriva.OrivaApplication;
import com.oriva.account.mapper.DeviceMapper;
import com.oriva.common.auth.JwtUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 MySQL + Flyway + MyBatis + Tomcat F37 端到端验证（关闭 REQ-041 包 A B-DEF-01/02/03 & A1/A2）。
 */
@EnabledIfEnvironmentVariable(named = "F37_ENABLED", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WebPortalF37Test {

    private final String schema = "oriva_f37_web_" + UUID.randomUUID().toString().replace("-", "");
    private ConfigurableApplicationContext app;
    private ObjectMapper json;
    private boolean owned;

    private Connection connection(String database) throws Exception {
        return DriverManager.getConnection(TestDatabase.url(database),
                System.getenv("F37_DB_USER"), System.getenv("F37_DB_PASSWORD"));
    }

    @BeforeAll
    void setUp() throws Exception {
        if (!schema.matches("oriva_f37_web_[0-9a-f]{32}")) {
            throw new IllegalStateException("Unsafe schema");
        }
        try (var c = connection(""); var s = c.createStatement()) {
            s.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
            owned = true;
        }
        try {
            app = new SpringApplication(OrivaApplication.class).run(
                    "--spring.profiles.active=f37",
                    "--server.port=0",
                    "--oriva.deployment.enabled=false",
                    "--spring.datasource.url=" + TestDatabase.url(schema),
                    "--spring.datasource.username=" + System.getenv("F37_DB_USER"),
                    "--spring.datasource.password=" + System.getenv("F37_DB_PASSWORD"));
            json = app.getBean(ObjectMapper.class);
            PasswordEncoder encoder = app.getBean(PasswordEncoder.class);
            String hash = encoder.encode("f37-pass-123");
            try (var c = connection(schema);
                 var ps = c.prepareStatement("INSERT INTO users(id, email, password_hash) VALUES (?, ?, ?)")) {
                ps.setLong(1, 701L);
                ps.setString(2, "owner@f37.example");
                ps.setString(3, hash);
                ps.executeUpdate();

                ps.setLong(1, 702L);
                ps.setString(2, "member@f37.example");
                ps.setString(3, hash);
                ps.executeUpdate();
            }
            try (var c = connection(schema); var s = c.createStatement()) {
                s.execute("UPDATE deployment_instance SET initialized = TRUE, instance_label = 'F37实库实例', owner_user_id = 701 WHERE id = 1");
            }
        } catch (Exception | Error failure) {
            cleanup();
            throw failure;
        }
    }

    @AfterAll
    void cleanup() throws Exception {
        if (app != null) {
            app.close();
            app = null;
        }
        if (owned) {
            try (var c = connection(""); var s = c.createStatement()) {
                s.execute("DROP DATABASE " + schema);
            }
            owned = false;
        }
    }

    @Test
    void realMyBatisLoginToMeAndAcceptMatrixWorkEndToEnd() throws Exception {
        int port = ((ServletWebServerApplicationContext) app).getWebServer().getPort();
        String base = "http://127.0.0.1:" + port;
        HttpClient http = HttpClient.newHttpClient();

        // 1. Real POST /api/v1/auth/login with platform="web"
        String loginPayload = json.writeValueAsString(Map.of(
                "account", "owner@f37.example",
                "password", "f37-pass-123",
                "deviceUid", "web-f37-" + UUID.randomUUID(),
                "deviceName", "F37 Web Client",
                "platform", "web"
        ));
        HttpResponse<String> loginRes = http.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/auth/login"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(loginPayload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(loginRes.statusCode()).isEqualTo(200);
        var loginNode = json.readTree(loginRes.body());
        assertThat(loginNode.path("code").asInt()).isEqualTo(0);
        String token = loginNode.path("data").path("token").asText();
        long deviceId = loginNode.path("data").path("deviceId").asLong();

        // 2. Real GET /api/v1/me through real MyBatis UserMapper & DeviceMapper & JdbcTemplate DeploymentMetadataService
        HttpResponse<String> meRes = http.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/me"))
                        .header("Authorization", "Bearer " + token)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(meRes.statusCode()).isEqualTo(200);
        var meNode = json.readTree(meRes.body());
        assertThat(meNode.path("code").asInt()).isEqualTo(0);
        assertThat(meNode.path("data").path("userId").asLong()).isEqualTo(701L);
        assertThat(meNode.path("data").path("deviceId").asLong()).isEqualTo(deviceId);
        assertThat(meNode.path("data").path("devicePlatform").asText()).isEqualTo("web");
        assertThat(meNode.path("data").path("accountMasked").asText()).isEqualTo("ow***r@f37.example");
        assertThat(meNode.path("data").path("instanceLabel").asText()).isEqualTo("F37实库实例");

        // 3. Unknown /api/** across Accept: text/html and Accept: application/json
        for (String accept : List.of("text/html", "application/json", "*/*")) {
            HttpResponse<String> anon = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/v1/not-exists"))
                            .header("Accept", accept).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(anon.statusCode()).isEqualTo(200);
            assertThat(json.readTree(anon.body()).path("code").asInt()).isEqualTo(1001);

            HttpResponse<String> authed = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/v1/not-exists"))
                            .header("Authorization", "Bearer " + token)
                            .header("Accept", accept).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(authed.statusCode()).isEqualTo(404);
            assertThat(json.readTree(authed.body()).path("code").asInt()).isEqualTo(1003);
        }

        // 4. Deleting the real device row revokes access to the profile.
        app.getBean(DeviceMapper.class).deleteOwned(deviceId, 701L);
        HttpResponse<String> afterUnbind = http.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/me"))
                        .header("Authorization", "Bearer " + token)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(afterUnbind.statusCode()).isEqualTo(200);
        var unbindNode = json.readTree(afterUnbind.body());
        assertThat(unbindNode.path("code").asInt()).isEqualTo(1001);
        assertThat(unbindNode.path("data").isNull()).isTrue();
    }

    @Test
    void pluginsSyncAcrossDevicesWithTenantIsolationIdempotencyAndAtomicQuota() throws Exception {
        String owner = createUserToken(721L);
        String secondDevice = createDeviceToken(721L, 72102L);
        String member = createUserToken(722L);
        HttpClient http = HttpClient.newHttpClient();
        var create = json.createObjectNode();
        create.putArray("userPlugins").addObject()
                .put("pluginId", "notes").put("pluginVersion", "1.0.0").put("sourceId", "official")
                .put("enabled", true).putNull("configJson");
        create.putArray("pluginRecords").addObject()
                .put("pluginId", "notes").put("recordKey", "Today").put("payloadJson", "{\"done\":false}")
                .put("clientId", "device-a:create").put("userId", 722);
        for (int attempt = 0; attempt < 2; attempt++) {
            var results = sendSync(http, owner, create).path("results");
            assertThat(results.get(0).path("key").asText()).isEqualTo("userPlugin:notes");
            assertThat(results.get(1).path("key").asText()).isEqualTo("pluginRecord:notes:Today");
            assertThat(results.get(0).path("version").asInt(-1)).isEqualTo(1);
            assertThat(results.get(1).path("version").asInt(-1)).isZero();
        }
        var ownerSnapshot = sendSync(http, secondDevice, null);
        var installed = ownerSnapshot.path("userPlugins").get(0);
        assertThat(installed.properties().stream().map(Map.Entry::getKey)).containsExactlyInAnyOrder(
                "pluginId", "pluginVersion", "sourceId", "enabled", "configJson", "syncVersion", "deleted", "createdAt", "updatedAt");
        assertThat(installed.path("configJson").isNull()).isTrue();
        assertThat(installed.path("syncVersion").asInt(-1)).isEqualTo(1);
        var disable = json.createObjectNode();
        disable.putArray("userPlugins").addObject()
                .put("pluginId", "notes").put("pluginVersion", "1.0.0").put("sourceId", "official")
                .put("enabled", false).put("baseVersion", 1);
        assertThat(sendSync(http, secondDevice, disable).path("results").get(0).path("version").asInt(-1)).isEqualTo(2);
        var disabled = sendSync(http, owner, null).path("userPlugins").get(0);
        assertThat(disabled.path("enabled").asBoolean()).isFalse();
        assertThat(disabled.path("syncVersion").asInt()).isEqualTo(2);
        var record = ownerSnapshot.path("pluginRecords").get(0);
        assertThat(record.properties().stream().map(Map.Entry::getKey)).containsExactlyInAnyOrder(
                "pluginId", "recordKey", "payloadJson", "version", "deleted", "clientId", "createdAt", "updatedAt");
        assertThat(record.path("payloadJson").asText()).isEqualTo("{\"done\":false}");
        assertThat(sendSync(http, member, null).path("pluginRecords")).isEmpty();

        var update = mutation("Today", "true", 0L, false, "device-b:update");
        var updated = sendSync(http, secondDevice, update).path("results").get(0);
        assertThat(updated.path("version").asInt(-1)).isEqualTo(1);
        assertThat(sendSync(http, secondDevice, update).path("results").get(0).path("version").asInt(-1)).isEqualTo(1);
        assertThat(sendSync(http, owner, mutation("Today", "false", 0L, false, "device-a:stale"))
                .path("results").get(0).path("code").asInt()).isEqualTo(1409);
        assertThat(sendSync(http, member, mutation("Today", "false", 1L, false, "member:attempt"))
                .path("results").get(0).path("code").asInt()).isEqualTo(1409);

        String maxBytes = "\"" + "书".repeat(5460) + "aa\"";
        assertThat(sendSync(http, owner, mutation("今日:限 额", maxBytes, null, false, "limit"))
                .path("results").get(0).path("code").asInt(-1)).isZero();
        for (String invalid : List.of(maxBytes + " ", "{} []", "")) {
            assertThat(sendSync(http, owner, mutation("oversize", invalid, null, false, "invalid"))
                    .path("results").get(0).path("code").asInt()).isEqualTo(1002);
        }
        for (var limit : Map.of("userPlugins", 100, "pluginRecords", 500).entrySet()) {
            var batch = json.createObjectNode();
            var items = batch.putArray(limit.getKey());
            for (int i = 0; i <= limit.getValue(); i++) {
                items.addNull();
            }
            var response = http.send(syncRequest(owner, batch), HttpResponse.BodyHandlers.ofString());
            assertThat(json.readTree(response.body()).path("code").asInt()).isEqualTo(1002);
        }

        try (var connection = connection(schema); var statement = connection.prepareStatement(
                "INSERT INTO plugin_records(user_id,plugin_id,record_key,payload_json) VALUES (721,'notes',?,'null')")) {
            for (int i = 0; i < 197; i++) {
                statement.setString(1, "fill-" + i);
                statement.addBatch();
            }
            statement.executeBatch();
        }
        var first = http.sendAsync(syncRequest(owner, mutation("quota-a", "true", null, false, "quota-a")),
                HttpResponse.BodyHandlers.ofString());
        var second = http.sendAsync(syncRequest(secondDevice, mutation("quota-b", "true", null, false, "quota-b")),
                HttpResponse.BodyHandlers.ofString());
        assertThat(List.of(first, second).stream().map(future -> {
            try {
                return json.readTree(future.get(20, TimeUnit.SECONDS).body()).path("data").path("results").get(0).path("code").asInt(-1);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        })).containsExactlyInAnyOrder(0, 1002);
        assertThat(sendSync(http, owner, mutation("Today", "null", 1L, true, "tombstone"))
                .path("results").get(0).path("version").asInt(-1)).isEqualTo(2);
        assertThat(sendSync(http, owner, mutation("replacement", "true", null, false, "replacement"))
                .path("results").get(0).path("code").asInt(-1)).isZero();
        var snapshot = sendSync(http, secondDevice, null).path("pluginRecords");
        assertThat(snapshot.size()).isEqualTo(201);
        assertThat(snapshot.get(0).path("deleted").asBoolean()).isTrue();
    }

    @Test
    void concurrentWritersCannotExceedEitherAccountRowLimitAndPullCapsLegacyRows() throws Exception {
        long userId = 711L;
        String token = createUserToken(userId);
        HttpClient http = HttpClient.newHttpClient();
        seedPluginRecords(userId, 1999, i -> "bucket-" + i / 200, "{}", false);
        for (int i = 0; i < 49; i++) {
            sql("INSERT INTO user_plugins(user_id,plugin_id,version,source_id,enabled) "
                    + "VALUES (711,'installed-" + i + "','1.0','official',TRUE)");
        }
        assertConcurrentQuota(http, token, recordMutation("bucket-a", "record-a", "true", null, false, "last-a"),
                recordMutation("bucket-b", "record-b", "false", null, false, "last-b"));
        assertConcurrentQuota(http, token, userPluginMutation("install-a", null, null, false),
                userPluginMutation("install-b", null, null, false));
        var atLimit = sendSync(http, token, null);
        assertThat(atLimit.path("userPlugins").size()).isEqualTo(50);
        assertThat(atLimit.path("pluginRecords").size()).isEqualTo(2000);

        // A pre-quota deployment could already have extra live rows. The pull remains stable and bounded.
        sql("INSERT INTO plugin_records(user_id,plugin_id,record_key,payload_json) VALUES (711,'legacy-overflow','extra','{}')");
        sql("INSERT INTO user_plugins(user_id,plugin_id,version,source_id,enabled) VALUES (711,'legacy-overflow','1.0','official',TRUE)");
        var bounded = sendSync(http, token, null);
        assertThat(bounded.path("userPlugins")).isEqualTo(atLimit.path("userPlugins"));
        assertThat(bounded.path("pluginRecords")).isEqualTo(atLimit.path("pluginRecords"));
    }

    @Test
    void onlyExistingRowsBecomeCompactReplayableTombstones() throws Exception {
        long userId = 712L;
        String token = createUserToken(userId);
        String offlineDevice = createDeviceToken(userId, 71202L);
        HttpClient http = HttpClient.newHttpClient();
        String large = "\"" + "a".repeat(16_382) + "\"";
        var nonexistent = recordMutation("notes", "never-created", large, null, true, "ghost-delete");
        assertThat(pluginResult(http, token, nonexistent).path("code").asInt(-1)).isZero();
        assertThat(pluginResult(http, token, nonexistent).path("code").asInt(-1)).isZero();
        assertThat(pluginResult(http, token, userPluginMutation("never-installed", large, null, true)).path("code").asInt(-1)).isZero();
        assertThat(sendSync(http, token, null).path("pluginRecords")).isEmpty();
        assertThat(sendSync(http, token, null).path("userPlugins")).isEmpty();

        assertThat(pluginResult(http, token, mutation("old", large, null, false, "create")).path("version").asInt(-1)).isZero();
        var before = sendSync(http, offlineDevice, null).path("pluginRecords").get(0);
        assertThat(before.path("payloadJson").asText()).isEqualTo(large);
        var delete = mutation("old", large, 0L, true, "delete");
        assertThat(pluginResult(http, token, delete).path("version").asInt(-1)).isEqualTo(1);
        assertThat(pluginResult(http, token, delete).path("version").asInt(-1)).isEqualTo(1);
        var after = sendSync(http, offlineDevice, null).path("pluginRecords").get(0);
        assertThat(after.path("recordKey").asText()).isEqualTo("old");
        assertThat(after.path("deleted").asBoolean()).isTrue();
        assertThat(after.path("payloadJson").asText()).isEqualTo("{}");
        assertThat(after.path("version").asInt(-1)).isEqualTo(1);
        assertThat(pluginResult(http, offlineDevice, mutation("old", "true", 0L, false, "stale"))
                .path("code").asInt()).isEqualTo(1409);
    }

    @Test
    void purgesOnlyExpiredTombstonesAndEnforcesRetainedRowsPerPlugin() throws Exception {
        long userId = 713L;
        String token = createUserToken(userId);
        String otherToken = createUserToken(715L);
        HttpClient http = HttpClient.newHttpClient();
        seedPluginRecords(userId, 398, i -> "notes", "{}", true);
        sql("UPDATE plugin_records SET updated_at=CURRENT_TIMESTAMP - INTERVAL 29 DAY WHERE user_id=713");
        sql("INSERT INTO plugin_records(user_id,plugin_id,record_key,payload_json,deleted,updated_at) VALUES "
                + "(713,'notes','expired','{}',TRUE,CURRENT_TIMESTAMP - INTERVAL 31 DAY), "
                + "(713,'notes','old-but-active','true',FALSE,CURRENT_TIMESTAMP - INTERVAL 31 DAY), "
                + "(715,'notes','other-user-expired','{}',TRUE,CURRENT_TIMESTAMP - INTERVAL 31 DAY)");
        sql("INSERT INTO user_plugins(user_id,plugin_id,version,source_id,enabled,deleted,updated_at) VALUES "
                + "(713,'expired-install','1.0','official',FALSE,TRUE,CURRENT_TIMESTAMP - INTERVAL 31 DAY), "
                + "(713,'young-install','1.0','official',FALSE,TRUE,CURRENT_TIMESTAMP - INTERVAL 29 DAY)");
        try (var connection = connection(schema); var statement = connection.prepareStatement(
                "INSERT INTO user_plugins(user_id,plugin_id,version,source_id,enabled,deleted) VALUES (713,?,'1.0','official',FALSE,TRUE)")) {
            for (int i = 0; i < 48; i++) {
                statement.setString(1, "retained-install-" + i);
                statement.addBatch();
            }
            statement.executeBatch();
        }
        assertThat(pluginResult(http, token, userPluginMutation("new-install", null, null, false)).path("code").asInt(-1)).isZero();
        assertThat(pluginResult(http, token, userPluginMutation("full-install", null, null, false)).path("code").asInt(-1)).isEqualTo(1002);
        assertThat(pluginResult(http, token, mutation("new", "true", null, false, "new")).path("code").asInt(-1)).isZero();
        var reject = pluginResult(http, token, mutation("full", "true", null, false, "full"));
        assertThat(reject.path("code").asInt()).isEqualTo(1002);
        assertThat(reject.path("message").asText()).contains("400");
        var snapshot = sendSync(http, token, null);
        assertThat(snapshot.path("pluginRecords").size()).isEqualTo(400);
        assertThat(snapshot.path("pluginRecords"))
                .extracting(row -> row.path("recordKey").asText()).contains("old-but-active", "row-0", "new").doesNotContain("expired", "full");
        assertThat(snapshot.path("userPlugins")).hasSize(50)
                .extracting(row -> row.path("pluginId").asText()).contains("young-install", "new-install")
                .doesNotContain("expired-install", "full-install");
        assertThat(sendSync(http, otherToken, null).path("pluginRecords"))
                .extracting(row -> row.path("recordKey").asText()).containsExactly("other-user-expired");
    }

    @Test
    void recordAndConfigGrowthShareOneByteBudgetAndSoftDeletionReleasesBytes() throws Exception {
        long userId = 714L;
        String token = createUserToken(userId);
        HttpClient http = HttpClient.newHttpClient();
        String large = "\"" + "a".repeat(16_382) + "\"";
        seedPluginRecords(userId, 255, i -> "bucket-" + i / 128, large, false);
        var mixed = userPluginMutation("config", large, null, false);
        mixed.set("pluginRecords", mutation("over-byte-limit", "1", null, false, "extra").path("pluginRecords"));
        var mixedResult = sendSync(http, token, mixed).path("results");
        assertThat(mixedResult.get(0).path("code").asInt(-1)).isZero();
        var rejectRecord = mixedResult.get(1);
        assertThat(rejectRecord.path("code").asInt()).isEqualTo(1002);
        assertThat(rejectRecord.path("message").asText()).contains("4 MiB");
        assertThat(pluginResult(http, token, userPluginMutation("over-config-limit", "1", null, false))
                .path("code").asInt()).isEqualTo(1002);
        assertThat(pluginResult(http, token, userPluginMutation("config", large, 1L, true)).path("code").asInt(-1)).isZero();
        assertThat(pluginResult(http, token, mutation("fits-after-delete", "1", null, false, "fits"))
                .path("code").asInt(-1)).isZero();
        var installation = sendSync(http, token, null).path("userPlugins").get(0);
        assertThat(installation.path("configJson").isNull()).isTrue();
        assertThat(installation.path("deleted").asBoolean()).isTrue();
    }

    private void assertConcurrentQuota(HttpClient http, String token, JsonNode left, JsonNode right) throws Exception {
        var first = http.sendAsync(syncRequest(token, left), HttpResponse.BodyHandlers.ofString());
        var second = http.sendAsync(syncRequest(token, right), HttpResponse.BodyHandlers.ofString());
        var firstResult = json.readTree(first.get(20, TimeUnit.SECONDS).body()).path("data").path("results");
        var secondResult = json.readTree(second.get(20, TimeUnit.SECONDS).body()).path("data").path("results");
        assertThat(List.of(firstResult.path(0).path("code").asInt(-1), secondResult.path(0).path("code").asInt(-1)))
                .containsExactlyInAnyOrder(0, 1002);
    }

    private String createUserToken(long userId) throws Exception {
        sql("INSERT INTO users(id,email) VALUES (" + userId + ",'quota-" + userId + "@f37.example')");
        return createDeviceToken(userId, userId * 100L + 1L);
    }

    private String createDeviceToken(long userId, long deviceId) throws Exception {
        sql("INSERT INTO devices(id,user_id,platform,device_uid) VALUES ("
                + deviceId + "," + userId + ",'web','web-fixture-" + deviceId + "')");
        return app.getBean(JwtUtil.class).generate(userId, deviceId);
    }

    private void sql(String sql) throws Exception {
        try (var connection = connection(schema); var statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private void seedPluginRecords(long userId, int rows, IntFunction<String> pluginId,
                                   String payload, boolean deleted) throws Exception {
        try (var connection = connection(schema); var statement = connection.prepareStatement(
                "INSERT INTO plugin_records(user_id,plugin_id,record_key,payload_json,deleted) VALUES (?,?,?,?,?)")) {
            for (int i = 0; i < rows; i++) {
                statement.setLong(1, userId);
                statement.setString(2, pluginId.apply(i));
                statement.setString(3, "row-" + i);
                statement.setString(4, payload);
                statement.setBoolean(5, deleted);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private JsonNode pluginResult(HttpClient http, String token, JsonNode mutation) throws Exception {
        return sendSync(http, token, mutation).path("results").get(0);
    }

    private ObjectNode userPluginMutation(String pluginId, String config, Long baseVersion, boolean deleted) {
        var body = json.createObjectNode();
        var row = body.putArray("userPlugins").addObject().put("pluginId", pluginId)
                .put("pluginVersion", "1.0").put("sourceId", "official").put("enabled", !deleted)
                .put("configJson", config).put("deleted", deleted);
        if (baseVersion != null) {
            row.put("baseVersion", baseVersion);
        }
        return body;
    }

    private JsonNode mutation(String key, String payload, Long baseVersion, boolean deleted, String clientId) {
        return recordMutation("notes", key, payload, baseVersion, deleted, clientId);
    }

    private JsonNode recordMutation(String pluginId, String key, String payload, Long baseVersion, boolean deleted, String clientId) {
        var body = json.createObjectNode();
        var row = body.putArray("pluginRecords").addObject().put("pluginId", pluginId).put("recordKey", key)
                .put("payloadJson", payload).put("deleted", deleted).put("clientId", clientId);
        if (baseVersion != null) {
            row.put("baseVersion", baseVersion);
        }
        return body;
    }

    private JsonNode sendSync(HttpClient http, String token, JsonNode payload) throws Exception {
        var response = http.send(syncRequest(token, payload), HttpResponse.BodyHandlers.ofString());
        JsonNode envelope = json.readTree(response.body());
        assertThat(envelope.path("code").asInt(-1)).as(response.body()).isZero();
        return envelope.path("data");
    }

    private HttpRequest syncRequest(String token, JsonNode payload) throws Exception {
        int port = ((ServletWebServerApplicationContext) app).getWebServer().getPort();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/api/v1/sync/" + (payload == null ? "pull" : "push")))
                .header("Authorization", "Bearer " + token);
        return (payload == null ? request.GET() : request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload)))).build();
    }
}
