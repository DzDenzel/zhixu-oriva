package com.oriva.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oriva.OrivaApplication;
import com.oriva.common.auth.JwtUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 MySQL F37 验证（v2.5）：覆盖 today(tz) 半开零点边界、自有包名排除与 rhythm 事件计划上下文。
 */
@EnabledIfEnvironmentVariable(named = "F37_ENABLED", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class V25BackendF37Test {

    private final String schema = "oriva_f37_v25_" + UUID.randomUUID().toString().replace("-", "");
    private ConfigurableApplicationContext app;
    private ObjectMapper json;
    private String baseUrl;
    private boolean owned;

    private Connection connection(String database) throws Exception {
        return DriverManager.getConnection(TestDatabase.url(database),
                System.getenv("F37_DB_USER"), System.getenv("F37_DB_PASSWORD"));
    }

    @BeforeAll
    void setUp() throws Exception {
        if (!schema.matches("oriva_f37_v25_[0-9a-f]{32}")) {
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
                    "--spring.datasource.url=" + TestDatabase.url(schema),
                    "--spring.datasource.username=" + System.getenv("F37_DB_USER"),
                    "--spring.datasource.password=" + System.getenv("F37_DB_PASSWORD"));
            sql("INSERT INTO users(id) VALUES (301)");
            sql("INSERT INTO devices(id, user_id, platform, device_uid) VALUES (1, 301, 'web', 'v25-301')");
            json = app.getBean(ObjectMapper.class);
            baseUrl = "http://127.0.0.1:"
                    + ((ServletWebServerApplicationContext) app).getWebServer().getPort()
                    + "/api/v1";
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

    private void sql(String text) throws Exception {
        try (var c = connection(schema); var s = c.createStatement()) {
            s.execute(text);
        }
    }

    private JsonNode request(long user, String method, String path, String body) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Authorization", "Bearer " + app.getBean(JwtUtil.class).generate(user, 1L))
                .header("Content-Type", "application/json");
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        var response = HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode result = json.readTree(response.body());
        assertThat(result.path("code").asInt()).as(response.body()).isZero();
        return result.path("data");
    }

    @Test
    void todayExcludesNextMidnightAndOwnPackagesWhileRhythmIncludesPlanContext() throws Exception {
        long planId = request(301, "POST", "/plans",
                "{\"name\":\"F37 专注\",\"type\":\"学习\",\"startTime\":\"09:00:00\",\"endTime\":\"10:00:00\"}")
                .path("id").asLong();
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        LocalDateTime start = today.atStartOfDay();
        LocalDateTime nextMidnight = today.plusDays(1).atStartOfDay();

        sql("INSERT INTO violation_records(plan_id,device_id,record_at,app_name,package_name,started_at,ended_at,duration_ms,source_level,client_id) VALUES "
                + "(" + planId + ",1,'" + start + "','微信','com.tencent.mm','" + start + "','" + start.plusSeconds(1) + "',500,'ACCESSIBILITY','v25-f37-start'),"
                + "(" + planId + ",1,'" + start.plusHours(1) + "','知序','com.oriva.app.qa','" + start.plusHours(1) + "','" + start.plusHours(1).plusMinutes(1) + "',60000,'ACCESSIBILITY','v25-f37-qa'),"
                + "(" + planId + ",1,'" + nextMidnight + "','微博','com.sina.weibo','" + nextMidnight + "','" + nextMidnight.plusSeconds(10) + "',10000,'ACCESSIBILITY','v25-f37-end')");
        sql("INSERT INTO unlock_records(plan_id,device_id,unlock_at,method,client_id) VALUES "
                + "(" + planId + ",1,'" + start + "','backup_password','v25-f37-u-start'),"
                + "(" + planId + ",1,'" + nextMidnight + "','backup_password','v25-f37-u-end')");

        var todayNode = request(301, "GET", "/records/today?tz=Asia%2FShanghai", null);
        assertThat(todayNode.path("violationCount").asInt()).isEqualTo(1);
        assertThat(todayNode.path("unlockCount").asInt()).isEqualTo(1);

        var rhythm = request(301, "GET", "/stats/rhythm?days=7&tz=Asia%2FShanghai", null);
        var recent = rhythm.path("distraction").path("recentEvents");
        assertThat(recent).hasSize(1);
        assertThat(recent.get(0).path("packageName").asText()).isEqualTo("com.tencent.mm");
        assertThat(recent.get(0).path("planId").asLong()).isEqualTo(planId);
        assertThat(recent.get(0).path("planName").asText()).isEqualTo("F37 专注");
        assertThat(recent.get(0).path("durationSec").asInt()).isEqualTo(1);
        assertThat(recent.get(0).path("sourceLevel").asText()).isEqualTo("ACCESSIBILITY");
    }
}
