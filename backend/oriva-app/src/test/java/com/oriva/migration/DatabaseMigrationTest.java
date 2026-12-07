package com.oriva.migration;

import com.oriva.OrivaApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;

/** F37: opt in explicitly; only UUID schemas created by this test may be mutated. */
@EnabledIfEnvironmentVariable(named = "F37_ENABLED", matches = "true")
class DatabaseMigrationTest {
    private static final String PREFIX = "oriva_f37_";
    private static final Path EVIDENCE = Path.of(System.getenv().getOrDefault("F37_EVIDENCE_DIR", "target/f37-evidence"));

    @Test
    void customTypesRoundTripWithoutLeakingAcrossAccountsAndDeletionCannotResurrect() throws Exception {
        try (Schema schema = new Schema("plan_types")) {
            try (var app = start(schema)) {
                schema.execute("INSERT INTO users(id,email) VALUES(8001,'types-one@example.invalid'),(8002,'types-two@example.invalid')");
                var service = app.getBean(com.oriva.sync.service.SyncService.class);
                String key = "custom:12345678-1234-1234-1234-123456789abc";
                var type = new com.oriva.sync.dto.SyncPushRequest.PlanTypeItem();
                type.setTypeKey(key); type.setName("写作"); type.setColor("rose"); type.setMutationId("create-type");
                var request = new com.oriva.sync.dto.SyncPushRequest(); request.setPlanTypes(List.of(type));
                assertThat(service.push(8001L,request).getResults().getFirst().isOk()).isTrue();
                assertThat(service.push(8001L,request).getResults().getFirst().getVersion()).isZero();
                assertThat(service.pull(8002L).getPlanTypes()).isEmpty();
                assertThat(service.pull(8001L).getPlanTypes().getFirst().getName()).isEqualTo("写作");
                schema.execute("INSERT INTO plans(user_id,name,type,start_time,end_time) VALUES(8001,'custom-plan','"+key+"','09:00','10:00'),(8001,'legacy-plan','sleep','11:00','12:00')");
                type.setName("绘画"); type.setMutationId("rename-type");
                assertThat(service.push(8001L,request).getResults().getFirst().getVersion()).isEqualTo(1L);
                assertThat(schema.query("SELECT name,type FROM plans WHERE user_id=8001 ORDER BY id")).containsExactly("custom-plan|"+key,"legacy-plan|sleep");
                type.setName("摄影"); type.setMutationId("second-owner");
                service.push(8002L,request);
                assertThat(service.pull(8002L).getPlanTypes().getFirst().getName()).isEqualTo("摄影");
                type.setName("绘画"); type.setDeleted(true); type.setMutationId("delete-type");
                assertThat(service.push(8001L,request).getResults().getFirst().isOk()).isTrue();
                assertThat(schema.query("SELECT type,version FROM plans WHERE user_id=8001 ORDER BY id")).containsExactly("其他|1","sleep|0");
                type.setDeleted(false); type.setName("离线改名"); type.setMutationId("stale-rename");
                service.push(8001L,request);
                var deleted = service.pull(8001L).getPlanTypes().getFirst();
                assertThat(deleted.getDeleted()).isTrue(); assertThat(deleted.getName()).isEqualTo("绘画");
                var plan = new com.oriva.sync.dto.SyncPushRequest.PlanItem();
                plan.setName("offline-plan"); plan.setType(key); plan.setStartTime(java.time.LocalTime.of(9,0)); plan.setEndTime(java.time.LocalTime.of(10,0)); plan.setClientId("offline-create");
                var planRequest = new com.oriva.sync.dto.SyncPushRequest(); planRequest.setPlans(List.of(plan));
                assertThat(service.push(8001L,planRequest).getResults().getFirst().isOk()).isTrue();
                assertThat(schema.query("SELECT type FROM plans WHERE user_id=8001 AND name='offline-plan'")).containsExactly("其他");
                var ordinary = new com.oriva.plan.dto.PlanUpsertRequest();
                ordinary.setName("ordinary-create"); ordinary.setType(key); ordinary.setStartTime(java.time.LocalTime.of(9,0)); ordinary.setEndTime(java.time.LocalTime.of(10,0));
                assertThat(app.getBean(com.oriva.plan.service.PlanService.class).create(8001L,ordinary).getType()).isEqualTo("其他");
                schema.execute("INSERT INTO plans(user_id,name,type,start_time,end_time) VALUES(8002,'guest-plan','"+key+"','09:00','10:00')");
                var merge = app.getBean(com.oriva.account.mapper.MergeMapper.class);
                merge.transferPlans(8002L,8001L); merge.transferPlanTypes(8002L,8001L); merge.clearGuestPlanTypes(8002L); merge.reassignDeletedPlanTypes(8001L);
                assertThat(service.pull(8002L).getPlanTypes()).isEmpty();
                assertThat(schema.query("SELECT type FROM plans WHERE name='guest-plan'")).containsExactly("其他");
                for (String color : List.of("hobby", "other")) {
                    var extra = new com.oriva.sync.dto.SyncPushRequest.PlanTypeItem();
                    extra.setTypeKey("custom:" + color + "-qa"); extra.setName(color.equals("hobby") ? "橙色" : "灰色");
                    extra.setColor(color); extra.setMutationId("new-color-" + color);
                    var colorRequest = new com.oriva.sync.dto.SyncPushRequest(); colorRequest.setPlanTypes(List.of(extra));
                    assertThat(service.push(8001L, colorRequest).getResults().getFirst().isOk()).isTrue();
                    assertThat(schema.query("SELECT color FROM plan_types WHERE user_id=8001 AND type_key='custom:" + color + "-qa'"))
                            .containsExactly(color);
                }
                evidence("type-colors-roundtrip.txt", String.join("\n", schema.query("SELECT type_key,color FROM plan_types WHERE user_id=8001 AND type_key LIKE 'custom:%-qa' ORDER BY type_key")) + "\n");
                evidence("plan-types-roundtrip.txt","Real MySQL isolated schema: 43-character stable key, idempotent creation, rename, per-owner catalog, deletion reassignment, legacy sleep retained, stale rename/create tombstone protection, ordinary REST create, guest merge all passed.\n");
            }
        }
    }

    @Test
    void concurrentDeploymentInitializationCreatesExactlyOneOwnerAndKeepsIdentityAfterRestart() throws Exception {
        try (Schema schema = new Schema("setup_concurrent")) {
            String identity;
            try (var app = start(schema,"--oriva.deployment.enabled=true","--oriva.deployment.setup-token=f37-setup-secret")) {
                var service=app.getBean(com.oriva.app.setup.SetupService.class);
                identity=schema.query("SELECT instance_id FROM deployment_instance").getFirst();
                var request=new com.oriva.app.setup.SetupService.SetupRequest("f37-setup-secret","测试知序","owner@example.invalid","f37-owner-password","http://192.168.1.8:8080");
                var barrier=new java.util.concurrent.CyclicBarrier(2);
                try(var executor=java.util.concurrent.Executors.newFixedThreadPool(2)) {
                    java.util.concurrent.Callable<Integer> initialize=()->{ barrier.await(10,java.util.concurrent.TimeUnit.SECONDS); try { service.initialize(request); return 200; } catch(org.springframework.web.server.ResponseStatusException failure) { return failure.getStatusCode().value(); } };
                    var first=executor.submit(initialize); var second=executor.submit(initialize);
                    assertThat(List.of(first.get(30,java.util.concurrent.TimeUnit.SECONDS),second.get(30,java.util.concurrent.TimeUnit.SECONDS))).containsExactlyInAnyOrder(200,409);
                }
                assertThat(schema.query("SELECT COUNT(*) FROM users")).containsExactly("1");
                assertThat(schema.query("SELECT COUNT(*) FROM devices")).containsExactly("0");
                assertThat(schema.query("SELECT initialized,owner_user_id IS NOT NULL FROM deployment_instance")).containsExactly("1|1");
                assertThat(schema.query("SELECT password_hash FROM users").getFirst()).startsWith("$2").doesNotContain("f37-owner-password");
            }
            try(var app=start(schema,"--oriva.deployment.enabled=true","--oriva.deployment.setup-token=changed-secret")) {
                assertThat(schema.query("SELECT instance_id FROM deployment_instance")).containsExactly(identity);
                assertThatThrownBy(()->app.getBean(com.oriva.app.setup.SetupService.class).requirePage()).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            }
            evidence("setup-concurrent.txt","Two concurrent requests: exactly one 200 and one 409; one owner; zero devices; stable identity after restart.\n");
        }
    }

    @Test
    void failedDeploymentStateWriteRollsBackOwnerAndAllowsRetry() throws Exception {
        try(Schema schema=new Schema("setup_rollback")) {
            try(var app=start(schema,"--oriva.deployment.enabled=true","--oriva.deployment.setup-token=f37-setup-secret")) {
                var service=app.getBean(com.oriva.app.setup.SetupService.class);
                var request=new com.oriva.app.setup.SetupService.SetupRequest("f37-setup-secret","测试知序","owner@example.invalid","f37-owner-password","https://example.org");
                schema.execute("CREATE TRIGGER reject_setup_update BEFORE UPDATE ON deployment_instance FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'injected state update failure'");
                assertThatThrownBy(()->service.initialize(request)).isInstanceOf(org.springframework.dao.DataAccessException.class);
                assertThat(schema.query("SELECT COUNT(*) FROM users")).containsExactly("0");
                assertThat(schema.query("SELECT initialized,owner_user_id FROM deployment_instance")).containsExactly("0|<NULL>");
                schema.execute("DROP TRIGGER reject_setup_update");
                service.initialize(request);
                assertThat(schema.query("SELECT COUNT(*) FROM users")).containsExactly("1");
                assertThat(schema.query("SELECT initialized FROM deployment_instance")).containsExactly("1");
            }
            evidence("setup-rollback.txt","Injected SQL state write failure: owner insert rolled back, state uninitialized; retry succeeds.\n");
        }
    }

    @Test
    void emptySchemaStartsWithAllBusinessTablesAndMigrationVersions() throws Exception {
        try (Schema schema = new Schema("empty")) {
            try (var app = start(schema)) {
                assertThat(app.isActive()).isTrue();
                assertBusinessStructure(schema);
                assertThat(history(schema)).containsExactly("1|SQL|1", "2|SQL|1", "3|SQL|1", "4|SQL|1", "5|SQL|1", "6|SQL|1", "7|SQL|1", "8|SQL|1", "9|SQL|1", "10|SQL|1", "11|SQL|1", "12|SQL|1", "13|SQL|1");
                snapshot(schema, "empty");
            }
        }
    }

    @Test
    void existingV2SchemaUpgradesWithoutLosingDataAndRestartIsIdempotent() throws Exception {
        try (Schema schema = new Schema("existing")) {
            // Independent current-state fixture, never executes CREATE DATABASE or USE from schema.sql.
            String reference = new ClassPathResource("db/schema.sql").getContentAsString(StandardCharsets.UTF_8);
            String tablesOnly = reference.substring(reference.indexOf("CREATE TABLE IF NOT EXISTS users"));
            try (var c = schema.connection()) {
                ScriptUtils.executeSqlScript(c, new org.springframework.core.io.ByteArrayResource(tablesOnly.getBytes(StandardCharsets.UTF_8)));
            }
            schema.execute("INSERT INTO users(id,email) VALUES (9001,'f37-sentinel@example.invalid')");
            schema.execute("INSERT INTO plans(id,user_id,name,type,start_time,end_time) VALUES (9001,9001,'f37-old-plan','学习','09:00:00','10:00:00')");
            snapshot(schema, "existing-before");
            List<String> after;
            List<String> dataBefore = rowCounts(schema);
            try (var app = start(schema, "--spring.flyway.baseline-on-migrate=true", "--spring.flyway.baseline-version=2")) {
                assertThat(app.isActive()).isTrue();
                assertBusinessStructure(schema);
                assertThat(history(schema)).containsExactly("2|BASELINE|1", "3|SQL|1", "4|SQL|1", "5|SQL|1", "6|SQL|1", "7|SQL|1", "8|SQL|1", "9|SQL|1", "10|SQL|1", "11|SQL|1", "12|SQL|1", "13|SQL|1");
                after = snapshot(schema, "existing");
                assertCreationIdentityStructure(schema);
                assertThat(schema.query("SELECT name,ended_occurrence_date,status_log FROM plans WHERE id=9001"))
                        .containsExactly("f37-old-plan|<NULL>|<NULL>");
                assertThat(rowCounts(schema)).isEqualTo(dataBefore);
            }
            try (var app = start(schema)) {
                assertThat(app.isActive()).isTrue();
                assertThat(history(schema)).containsExactly("2|BASELINE|1", "3|SQL|1", "4|SQL|1", "5|SQL|1", "6|SQL|1", "7|SQL|1", "8|SQL|1", "9|SQL|1", "10|SQL|1", "11|SQL|1", "12|SQL|1", "13|SQL|1");
                assertThat(snapshot(schema, "restart")).isEqualTo(after);
                assertThat(rowCounts(schema)).isEqualTo(dataBefore);
                assertThat(schema.query("SELECT email FROM users WHERE id=9001")).containsExactly("f37-sentinel@example.invalid");
            }
            try (Schema fresh = new Schema("compare")) {
                try (var app = start(fresh)) {
                    assertBusinessStructure(fresh);
                    assertThat(snapshot(fresh, "comparison-empty")).isEqualTo(after);
                    evidence("structure-diff.txt", "fresh V13 == upgraded existing V2 == restart; difference: []\n");
                }
            }
        }
    }

    @Test
    void v10UpgradeCompactsTombstonesWithoutChangingTheirVersionOrAge() throws Exception {
        try (Schema schema = new Schema("plugin_tombstones")) {
            try (var app = start(schema, "--spring.flyway.target=10")) {
                assertThat(app.isActive()).isTrue();
                schema.execute("INSERT INTO users(id,email) VALUES (733,'v10-plugins@example.invalid')");
                schema.execute("INSERT INTO plugin_records(user_id,plugin_id,record_key,payload_json,deleted,version_num,updated_at) "
                        + "VALUES (733,'notes','removed','[1,2,3]',TRUE,12,'2026-10-30 01:02:03'), "
                        + "(733,'notes','active','[4,5,6]',FALSE,8,'2026-10-30 01:02:03')");
                schema.execute("INSERT INTO user_plugins(user_id,plugin_id,version,source_id,config_json,enabled,deleted,version_num,updated_at) "
                        + "VALUES (733,'notes','1.0','official','{\"x\":true}',FALSE,TRUE,7,'2026-10-30 01:02:03')");
            }
            try (var app = start(schema)) {
                assertThat(app.isActive()).isTrue();
                assertThat(history(schema)).endsWith("10|SQL|1", "11|SQL|1", "12|SQL|1", "13|SQL|1");
                assertThat(schema.query("SELECT record_key,payload_json,version_num,updated_at FROM plugin_records ORDER BY id"))
                        .containsExactly("removed|{}|12|2026-10-30 01:02:03", "active|[4,5,6]|8|2026-10-30 01:02:03");
                assertThat(schema.query("SELECT config_json,version_num,updated_at FROM user_plugins"))
                        .containsExactly("<NULL>|7|2026-10-30 01:02:03");
            }
        }
    }

    @Test
    void brokenMigrationStopsApplicationStartupWithFailedHistoryEntry() throws Exception {
        try (Schema schema = new Schema("broken")) {
            assertThatThrownBy(() -> start(schema, "--spring.flyway.locations=classpath:db/migration,classpath:db/f37-broken"))
                    .hasStackTraceContaining("V14__intentional_syntax_error.sql")
                    .hasStackTraceContaining("SQL State");
            assertThat(history(schema)).containsExactly("1|SQL|1", "2|SQL|1", "3|SQL|1", "4|SQL|1", "5|SQL|1", "6|SQL|1", "7|SQL|1", "8|SQL|1", "9|SQL|1", "10|SQL|1", "11|SQL|1", "12|SQL|1", "13|SQL|1", "14|SQL|0");
            assertBusinessStructure(schema);
            snapshot(schema, "broken");
        }
    }

    @Test
    void baselineOverrideOnCompletelyEmptySchemaStillExecutesAllVersions() throws Exception {
        try (Schema schema = new Schema("override_empty")) {
            try (var app = start(schema, "--spring.flyway.baseline-on-migrate=true", "--spring.flyway.baseline-version=2")) {
                assertThat(app.isActive()).isTrue();
                assertBusinessStructure(schema);
                assertThat(history(schema)).containsExactly("1|SQL|1", "2|SQL|1", "3|SQL|1", "4|SQL|1", "5|SQL|1", "6|SQL|1", "7|SQL|1", "8|SQL|1", "9|SQL|1", "10|SQL|1", "11|SQL|1", "12|SQL|1", "13|SQL|1");
                evidence("baseline-empty.txt", "Completely empty schema: V1 through V13 executed despite baseline override.\n");
            }
        }
    }

    @Test
    void baselineOverrideOnNonemptyIncompleteSchemaFailsV3Migration() throws Exception {
        try (Schema schema = new Schema("override_nonempty")) {
            schema.execute("CREATE TABLE unrelated_marker(id INT PRIMARY KEY)");
            assertThatThrownBy(() -> start(schema, "--spring.flyway.baseline-on-migrate=true", "--spring.flyway.baseline-version=2"))
                    .hasStackTraceContaining("V3__creation_idempotency.sql");
            assertThat(schema.query("SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + schema.name + "' AND TABLE_NAME='violation_records'")).isEmpty();
            evidence("baseline-nonempty.txt", "Nonempty incomplete schema: baseline 2; V3 refuses missing business tables at startup.\n");
        }
    }


    @Test
    void defaultConfigurationRefusesUnbaselinedNonemptySchema() throws Exception {
        try (Schema schema = new Schema("safe_default")) {
            schema.execute("CREATE TABLE unrelated_marker(id INT PRIMARY KEY)");
            assertThatThrownBy(() -> start(schema)).hasStackTraceContaining("non-empty schema");
        }
    }

    @Test
    void ownershipEvidenceFailureDropsTheCreatedSchema(@TempDir Path directory) throws Exception {
        Path blocked = Files.writeString(directory.resolve("blocked"), "regular file");
        String name = PREFIX + "evidence_failure_" + UUID.randomUUID().toString().replace("-", "");
        AtomicBoolean created = new AtomicBoolean();
        try {
            assertThatThrownBy(() -> new Schema("evidence_failure", name, (filename, text) -> {
                created.set(true); // Writer entry proves CREATE succeeded.
                Files.createDirectories(blocked);
                Files.writeString(blocked.resolve(filename), text, StandardCharsets.UTF_8);
            })).isInstanceOf(IOException.class);
            assertThat(schemaExists(name)).as("failed construction must release its database").isFalse();
        } finally {
            // The RED run leaks this exact schema; this test owns its name and cleans it safely.
            if (created.get()) dropTestSchemaIfPresent(name);
        }
    }

    @Test
    void cleanupFailureIsSuppressedOnTheOriginalEvidenceFailure() throws Exception {
        String name = PREFIX + "cleanup_failure_" + UUID.randomUUID().toString().replace("-", "");
        IOException original = new IOException("injected ownership evidence failure");
        AtomicBoolean created = new AtomicBoolean();
        try {
            Throwable failure = catchThrowable(() -> new Schema("cleanup_failure", name, (filename, text) -> {
                created.set(true);
                // Remove only our newly created schema, forcing the cleanup connection to fail.
                dropTestSchemaIfPresent(name);
                throw original;
            }));
            assertThat(failure).isSameAs(original);
            assertThat(failure.getSuppressed()).hasSize(1);
            assertThat(failure.getSuppressed()[0]).isInstanceOf(java.sql.SQLException.class);
            assertThat(schemaExists(name)).isFalse();
        } finally {
            if (created.get()) dropTestSchemaIfPresent(name);
        }
    }

    @Test
    void assertionFailureDuringOwnershipStillDropsTheCreatedSchema() throws Exception {
        String name = PREFIX + "assert_failure_" + UUID.randomUUID().toString().replace("-", "");
        AssertionError original = new AssertionError("injected ownership assertion failure");
        AtomicBoolean created = new AtomicBoolean();
        try {
            Throwable failure = catchThrowable(() -> new Schema("assert_failure", name, (filename, text) -> {
                created.set(true);
                if (filename.endsWith("-ownership.txt")) throw original;
            }));
            assertThat(failure).isSameAs(original);
            assertThat(schemaExists(name)).isFalse();
        } finally {
            if (created.get()) dropTestSchemaIfPresent(name);
        }
    }

    @Test
    void cleanupAssertionFailureDoesNotReplaceTheOriginalEvidenceFailure() throws Exception {
        String name = PREFIX + "cleanup_assert_" + UUID.randomUUID().toString().replace("-", "");
        IOException original = new IOException("injected ownership evidence failure");
        AssertionError cleanup = new AssertionError("injected cleanup evidence assertion failure");
        AtomicBoolean created = new AtomicBoolean();
        try {
            Throwable failure = catchThrowable(() -> new Schema("cleanup_assert", name, (filename, text) -> {
                created.set(true);
                if (filename.endsWith("-ownership.txt")) throw original;
                throw cleanup;
            }));
            assertThat(failure).isSameAs(original);
            assertThat(failure.getSuppressed()).containsExactly(cleanup);
            assertThat(schemaExists(name)).isFalse();
        } finally {
            if (created.get()) dropTestSchemaIfPresent(name);
        }
    }

    @Test
    void sameExceptionInstanceDuringCleanupDoesNotMaskTheOriginalFailure() throws Exception {
        String name = PREFIX + "same_failure_" + UUID.randomUUID().toString().replace("-", "");
        IOException original = new IOException("same failure instance");
        AtomicBoolean created = new AtomicBoolean();
        try {
            Throwable failure = catchThrowable(() -> new Schema("same_failure", name, (filename, text) -> {
                created.set(true);
                throw original;
            }));
            assertThat(failure).isSameAs(original);
            assertThat(failure.getSuppressed()).isEmpty();
            assertThat(schemaExists(name)).isFalse();
        } finally {
            if (created.get()) dropTestSchemaIfPresent(name);
        }
    }

    @Test
    void failedCreateDoesNotDropAnExistingSchema() throws Exception {
        try (Schema owner = new Schema("existing_owner")) {
            owner.execute("CREATE TABLE ownership_sentinel (id INT PRIMARY KEY)");
            owner.execute("INSERT INTO ownership_sentinel VALUES (37)");
            assertThatThrownBy(() -> new Schema("existing_owner", owner.name, DatabaseMigrationTest::evidence))
                    .isInstanceOf(java.sql.SQLException.class)
                    .satisfies(failure -> assertThat(failure.getSuppressed()).isEmpty());
            assertThat(owner.query("SELECT id FROM ownership_sentinel")).containsExactly("37");
        }
    }

    @Test
    void unsafeSchemaNamesAreRejectedBeforeCreateOrCleanup() {
        for (String name : List.of("oriva", "oriva_f37_unknown", "oriva_f37_x_" + "a".repeat(32) + "`")) {
            assertThatThrownBy(() -> new Schema("unsafe", name, (filename, text) -> {
                throw new AssertionError("unowned schema must never reach evidence writing");
            })).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unsafe F37 schema name");
        }
    }

    private static boolean schemaExists(String name) throws Exception {
        try (var admin = adminConnection(); var statement = admin.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?")) {
            statement.setString(1, name);
            try (var result = statement.executeQuery()) {
                result.next();
                return result.getInt(1) != 0;
            }
        }
    }

    private static void dropTestSchemaIfPresent(String name) throws Exception {
        if (!name.matches("oriva_f37_[a-z_]+_[0-9a-f]{32}")) {
            throw new IllegalArgumentException("Unsafe F37 schema name");
        }
        try (var admin = adminConnection(); var statement = admin.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS `" + name + "`");
        }
    }

    private static Connection adminConnection() throws Exception {
        return DriverManager.getConnection(TestDatabase.url(""),
                required("F37_DB_USER"), required("F37_DB_PASSWORD"));
    }

    private static ConfigurableApplicationContext start(Schema schema, String... overrides) {
        List<String> args = new ArrayList<>(List.of("--spring.profiles.active=f37", "--server.port=0",
                "--spring.datasource.url=" + schema.url(),
                "--spring.datasource.username=" + required("F37_DB_USER"),
                "--spring.datasource.password=" + required("F37_DB_PASSWORD")));
        args.addAll(List.of(overrides));
        return new SpringApplication(OrivaApplication.class).run(args.toArray(String[]::new));
    }

    private static void assertBusinessStructure(Schema schema) throws Exception {
        assertThat(schema.query("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + schema.name + "' AND TABLE_NAME <> 'flyway_schema_history' ORDER BY TABLE_NAME"))
                .containsExactly("creation_tombstones", "deployment_instance", "device_login_approvals", "devices", "execution_records", "journal_entries", "plan_strategies", "plan_types", "plans", "plugin_records", "schedules", "unlock_records", "user_plugins", "users", "violation_records");
        assertThat(schema.query("SELECT COLUMN_NAME,DATA_TYPE,IS_NULLABLE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='{0}' AND TABLE_NAME='journal_entries' ORDER BY ORDINAL_POSITION".replace("{0}", schema.name)))
                .containsExactly(
                        "id|bigint|NO", "user_id|bigint|NO", "client_id|varchar|YES", "entry_date|date|NO",
                        "mood|varchar|YES", "tags|json|YES", "content|text|NO", "status|tinyint|NO",
                        "deleted_at|datetime|YES", "purged_at|datetime|YES",
                        "version|bigint|NO", "created_at|datetime|NO", "updated_at|datetime|NO");
        assertThat(schema.query("SELECT COLUMN_NAME,DATA_TYPE,IS_NULLABLE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='{0}' AND TABLE_NAME='users' AND COLUMN_NAME='initial_device_claimed'".replace("{0}", schema.name)))
                .containsExactly("initial_device_claimed|tinyint|NO");
        assertThat(schema.query("SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + schema.name + "' AND TABLE_NAME='devices' AND COLUMN_NAME IN ('device_public_key','last_login_at','last_login_ip','last_login_location','approved_at','approved_by_device_id') ORDER BY COLUMN_NAME"))
                .containsExactly("approved_at", "approved_by_device_id", "device_public_key", "last_login_at", "last_login_ip", "last_login_location");
        assertThat(schema.query("SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + schema.name + "' AND TABLE_NAME='plans' AND COLUMN_NAME='deleted_at'"))
                .containsExactly("deleted_at");
        assertThat(schema.query("SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + schema.name + "' AND TABLE_NAME='schedules' AND COLUMN_NAME='deleted_at'"))
                .containsExactly("deleted_at");
        assertThat(schema.query("SELECT id, initialized, owner_user_id FROM deployment_instance")).containsExactly("1|0|<NULL>");
        assertThat(schema.query("SELECT COLUMN_NAME,DATA_TYPE,IS_NULLABLE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='{0}' AND TABLE_NAME='plans' AND COLUMN_NAME IN ('ended_occurrence_date','status_log') ORDER BY COLUMN_NAME".replace("{0}", schema.name)))
                .containsExactly("ended_occurrence_date|date|YES", "status_log|json|YES");
        assertThat(schema.query("SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + schema.name + "' AND TABLE_NAME='deployment_instance' ORDER BY ORDINAL_POSITION"))
                .containsExactly("id","instance_id","initialized","instance_label","owner_user_id","initialized_at","relocation_public_key","relocation_private_key");
        assertThat(schema.query("SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + schema.name + "' AND TABLE_NAME='violation_records' AND COLUMN_NAME IN ('started_at','ended_at','duration_ms','source_level') ORDER BY COLUMN_NAME"))
                .containsExactly("duration_ms", "ended_at", "source_level", "started_at");
        assertThat(schema.query("SELECT COLUMN_TYPE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + schema.name + "' AND TABLE_NAME='devices' AND COLUMN_NAME='device_name'"))
                .containsExactly("varchar(80)");
        assertThat(schema.query("SELECT COLUMN_TYPE,IS_NULLABLE,COLUMN_DEFAULT FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + schema.name + "' AND TABLE_NAME='devices' AND COLUMN_NAME='device_name_auto'"))
                .containsExactly("tinyint(1)|NO|1");
        assertThat(schema.query("SELECT DATA_TYPE,IS_NULLABLE,EXTRA FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + schema.name + "' AND TABLE_NAME='devices' AND COLUMN_NAME='primary_user_id'"))
                .containsExactly("bigint|YES|STORED GENERATED");
        assertThat(schema.query("SELECT NON_UNIQUE,GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + schema.name + "' AND TABLE_NAME='devices' AND INDEX_NAME='uk_devices_primary_user' GROUP BY INDEX_NAME,NON_UNIQUE"))
                .containsExactly("0|primary_user_id");
        assertThat(schema.query("SELECT INDEX_NAME,NON_UNIQUE,GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) "
                + "FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + schema.name + "' "
                + "AND INDEX_NAME IN ('uk_plugin_records_uid_pid_key','uk_user_plugins_uid_pid') "
                + "GROUP BY INDEX_NAME,NON_UNIQUE ORDER BY INDEX_NAME"))
                .containsExactly("uk_plugin_records_uid_pid_key|0|user_id,plugin_id,record_key",
                        "uk_user_plugins_uid_pid|0|user_id,plugin_id");
    }

    private static void assertCreationIdentityStructure(Schema schema) throws Exception {
        assertThat(schema.query("SELECT TABLE_NAME,IS_NULLABLE,COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + schema.name + "' AND COLUMN_NAME='client_id' AND TABLE_NAME IN ('journal_entries','plans','schedules') ORDER BY TABLE_NAME"))
                .containsExactly("journal_entries|YES|utf8mb4_0900_bin", "plans|YES|utf8mb4_0900_bin", "schedules|YES|utf8mb4_0900_bin");
        assertThat(schema.query("SELECT TABLE_NAME,NON_UNIQUE,GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + schema.name + "' AND INDEX_NAME IN ('uk_journal_user_client','uk_plans_user_client','uk_schedules_user_client') GROUP BY TABLE_NAME,INDEX_NAME,NON_UNIQUE ORDER BY TABLE_NAME"))
                .containsExactly("journal_entries|0|user_id,client_id", "plans|0|user_id,client_id", "schedules|0|user_id,client_id");
    }

    private static List<String> history(Schema schema) throws Exception {
        List<String> rows = schema.query("SELECT version,type,success FROM flyway_schema_history ORDER BY installed_rank");
        assertThat(rows).isNotEmpty();
        evidence(schema.kind + "-history.txt", String.join("\n", rows) + "\n");
        return rows;
    }

    private static List<String> rowCounts(Schema schema) throws Exception {
        List<String> counts = new ArrayList<>();
        for (String table : List.of("devices", "execution_records", "plan_strategies", "plans", "schedules", "unlock_records", "users", "violation_records")) {
            counts.add(table + "|" + schema.query("SELECT COUNT(*) FROM " + table).getFirst());
        }
        evidence(schema.kind + "-row-counts.txt", String.join("\n", counts) + "\n");
        return counts;
    }

    private static List<String> snapshot(Schema schema, String label) throws Exception {
        String scope = " WHERE TABLE_SCHEMA='" + schema.name + "' AND TABLE_NAME <> 'flyway_schema_history'";
        List<String> rows = new ArrayList<>();
        rows.addAll(schema.query("SELECT 'COLUMN',TABLE_NAME,ORDINAL_POSITION,COLUMN_NAME,COLUMN_TYPE,IS_NULLABLE,COLUMN_DEFAULT,EXTRA,CHARACTER_SET_NAME,COLLATION_NAME FROM information_schema.COLUMNS" + scope + " ORDER BY TABLE_NAME,ORDINAL_POSITION"));
        rows.addAll(schema.query("SELECT 'INDEX',TABLE_NAME,INDEX_NAME,NON_UNIQUE,SEQ_IN_INDEX,COLUMN_NAME,COLLATION,SUB_PART,INDEX_TYPE,IS_VISIBLE FROM information_schema.STATISTICS" + scope + " ORDER BY TABLE_NAME,INDEX_NAME,SEQ_IN_INDEX"));
        rows.addAll(schema.query("SELECT 'TABLE',TABLE_NAME,ENGINE,TABLE_COLLATION FROM information_schema.TABLES" + scope + " ORDER BY TABLE_NAME"));
        rows.addAll(schema.query("SELECT 'KEY',TABLE_NAME,CONSTRAINT_NAME,COLUMN_NAME,ORDINAL_POSITION,REFERENCED_TABLE_NAME,REFERENCED_COLUMN_NAME FROM information_schema.KEY_COLUMN_USAGE" + scope + " ORDER BY TABLE_NAME,CONSTRAINT_NAME,ORDINAL_POSITION"));
        rows.addAll(schema.query("SELECT 'FK',TABLE_NAME,CONSTRAINT_NAME,UPDATE_RULE,DELETE_RULE FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE CONSTRAINT_SCHEMA='" + schema.name + "' ORDER BY TABLE_NAME,CONSTRAINT_NAME"));
        evidence(label + "-snapshot.txt", String.join("\n", rows) + "\n");
        evidence(label + "-comments.txt", String.join("\n", schema.query("SELECT TABLE_NAME,COLUMN_NAME,COLUMN_COMMENT FROM information_schema.COLUMNS" + scope + " ORDER BY TABLE_NAME,ORDINAL_POSITION")) + "\n");
        evidence(label + "-table-comments.txt", String.join("\n", schema.query("SELECT TABLE_NAME,TABLE_COMMENT FROM information_schema.TABLES" + scope + " ORDER BY TABLE_NAME")) + "\n");
        System.out.println("F37 SNAPSHOT " + label + "\n" + String.join("\n", rows));
        return rows;
    }

    private static void evidence(String filename, String text) throws Exception {
        Files.createDirectories(EVIDENCE);
        Files.writeString(EVIDENCE.resolve(filename), text, StandardCharsets.UTF_8);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Required F37 environment variable missing: " + name);
        return value;
    }

    @FunctionalInterface
    private interface EvidenceWriter {
        void write(String filename, String text) throws Exception;
    }

    private static final class Schema implements AutoCloseable {
        final String kind;
        final String name;
        private boolean created;
        private final EvidenceWriter evidenceWriter;

        Schema(String kind) throws Exception {
            this(kind, PREFIX + kind + "_" + UUID.randomUUID().toString().replace("-", ""), DatabaseMigrationTest::evidence);
        }

        Schema(String kind, String name, EvidenceWriter evidenceWriter) throws Exception {
            this.kind = kind;
            this.name = name;
            if (!name.matches("oriva_f37_[a-z_]+_[0-9a-f]{32}")) {
                throw new IllegalArgumentException("Unsafe F37 schema name");
            }
            this.evidenceWriter = evidenceWriter;
            try (Connection admin = DriverManager.getConnection(TestDatabase.url(""), required("F37_DB_USER"), required("F37_DB_PASSWORD")); var statement = admin.createStatement()) {
                statement.execute("CREATE DATABASE `" + name + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
                created = true;
                evidenceWriter.write(name + "-ownership.txt", "Created by DatabaseMigrationTest; exact cleanup target: " + name + "\n");
            } catch (Exception | Error failure) {
                // A failed constructor is never registered by the caller's try-with-resources.
                // Clean up only after this constructor successfully created the exact schema.
                if (created) {
                    try {
                        close();
                    } catch (Exception | Error cleanupFailure) {
                        if (cleanupFailure != failure) failure.addSuppressed(cleanupFailure);
                    }
                }
                throw failure;
            }
        }

        String url() { return TestDatabase.url(name); }
        Connection connection() throws Exception { return DriverManager.getConnection(url(), required("F37_DB_USER"), required("F37_DB_PASSWORD")); }
        void execute(String sql) throws Exception { try (var c = connection(); var s = c.createStatement()) { s.execute(sql); } }
        List<String> query(String sql) throws Exception {
            try (var c = connection(); var s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
                List<String> rows = new ArrayList<>();
                while (r.next()) {
                    List<String> values = new ArrayList<>();
                    for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) values.add(r.getString(i) == null ? "<NULL>" : r.getString(i));
                    rows.add(String.join("|", values));
                }
                return rows;
            }
        }
        @Override public void close() throws Exception {
            if (!created || !name.matches("oriva_f37_[a-z_]+_[0-9a-f]{32}")) throw new IllegalStateException("Refusing cleanup of unowned schema");
            execute("DROP DATABASE `" + name + "`");
            evidenceWriter.write(name + "-cleanup.txt", "Dropped only the exact schema created by this test: " + name + "\n");
        }
    }
}
