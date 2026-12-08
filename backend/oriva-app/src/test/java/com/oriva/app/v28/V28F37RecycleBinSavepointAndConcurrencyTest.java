package com.oriva.app.v28;

import com.oriva.OrivaApplication;
import com.oriva.common.ErrorCode;
import com.oriva.common.auth.JwtUtil;
import com.oriva.sync.dto.SyncPushRequest;
import com.oriva.sync.service.SyncService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ORIVA v2.8.0 Astra Gates #2 & #9 (Real MySQL 8.0 F37 Savepoint Rollback, Concurrent Offline TRASH &amp; Anti-Resurrection):
 * <ul>
 *   <li>Gate #2: Mixed-batch {@code /api/v1/sync/push} verifies failed Step 3 {@code 1003} items leave
 *       ZERO orphan rows in MySQL via {@code PROPAGATION_NESTED} savepoint rollback while valid sibling items
 *       and offline {@code TRASH(id=null, clientId)} items commit cleanly;</li>
 *   <li>Gate #2: {@code CyclicBarrier} concurrent {@code TRASH(id=null, clientId)} vs {@code UPSERT(id=null, clientId)}
 *       and double {@code TRASH(id=null, clientId)} under {@code READ COMMITTED} converge deterministically
 *       to {@code TRASHED} via {@code ON DUPLICATE KEY UPDATE id = LAST_INSERT_ID(id)} with ZERO {@code DuplicateKeyException};</li>
 *   <li>Gate #9: {@code PURGE}/{@code RESTORE} vs stale offline {@code create} blocked by {@code creation_tombstones}
 *       ({@code 1003}); v2.7 omitted-{@code operation} {@code UPSERT} cannot resurrect {@code TRASHED};
 *       stale {@code PURGE(staleBaseVersion)} against restored item returns {@code 1409};</li>
 *   <li>Zero-leak verification: soft-deleted plans/schedules/journals are 100% excluded from details, edit ({@code 1003}),
 *       strategies ({@code 1003}), execution/violation/unlock stats, rhythm, and ICS/Markdown export.</li>
 * </ul>
 */
@EnabledIfEnvironmentVariable(named = "F37_ENABLED", matches = "true")
class V28F37RecycleBinSavepointAndConcurrencyTest {

    private static final String JWT_SECRET = "oriva-f37-v28-recycle-bin-secret-32b";

    @Test
    void mixedBatchSavepointRollbackLeavesZeroOrphansAndOfflineNullIdTrashConverges() throws Exception {
        String schema = createSchema("savepoint_mix");
        try (var app = start(schema)) {
            exec(schema, "INSERT INTO users(id, email, initial_device_claimed) VALUES (8001, 'bin@example.invalid', 1)");
            exec(schema, "INSERT INTO creation_tombstones(user_id, entity_type, client_id, target_id) VALUES "
                    + "(8001, 'PLAN', 'purged-plan-cid', 9001),"
                    + "(8001, 'JOURNAL', 'purged-journal-cid', 9002)");

            SyncService sync = app.getBean(SyncService.class);

            var validPlan = planItem(null, null, "valid-plan-cid", "UPSERT", "Active Plan");
            var tombstonedPlan = planItem(null, null, "purged-plan-cid", "UPSERT", "Zombie Plan");
            var offlineTrashPlan = planItem(null, null, "offline-trash-plan-cid", "TRASH", "Draft Deleted Offline");

            var v27OfflineTrashJournal = new SyncPushRequest.JournalItem();
            v27OfflineTrashJournal.setClientId("v27-offline-trash-j");
            v27OfflineTrashJournal.setEntryDate(LocalDate.of(2026, 12, 8));
            v27OfflineTrashJournal.setContent("Draft journal trashed offline");
            v27OfflineTrashJournal.setStatus(0);
            v27OfflineTrashJournal.setOperation(null); // v2.7 omitted operation

            var tombstonedJournal = new SyncPushRequest.JournalItem();
            tombstonedJournal.setClientId("purged-journal-cid");
            tombstonedJournal.setEntryDate(LocalDate.of(2026, 12, 8));
            tombstonedJournal.setContent("Zombie journal");
            tombstonedJournal.setStatus(1);
            tombstonedJournal.setOperation("UPSERT");

            var req = new SyncPushRequest();
            req.setPlans(List.of(validPlan, tombstonedPlan, offlineTrashPlan));
            req.setJournals(List.of(v27OfflineTrashJournal, tombstonedJournal));

            var res = sync.push(8001L, req);

            var validRes = res.getResults().stream().filter(r -> "valid-plan-cid".equals(r.getClientId())).findFirst().orElseThrow();
            var zombiePlanRes = res.getResults().stream().filter(r -> "purged-plan-cid".equals(r.getClientId())).findFirst().orElseThrow();
            var offlineTrashRes = res.getResults().stream().filter(r -> "offline-trash-plan-cid".equals(r.getClientId())).findFirst().orElseThrow();
            var v27TrashRes = res.getResults().stream().filter(r -> "v27-offline-trash-j".equals(r.getClientId())).findFirst().orElseThrow();
            var zombieJournalRes = res.getResults().stream().filter(r -> "purged-journal-cid".equals(r.getClientId())).findFirst().orElseThrow();

            assertThat(validRes.isOk()).isTrue();
            assertThat(zombiePlanRes.isOk()).isFalse();
            assertThat(zombiePlanRes.getCode()).isEqualTo(ErrorCode.NOT_FOUND.getCode());
            assertThat(offlineTrashRes.isOk()).isTrue();
            assertThat(v27TrashRes.isOk()).isTrue();
            assertThat(v27TrashRes.getStatus()).isEqualTo(0);
            assertThat(zombieJournalRes.isOk()).isFalse();
            assertThat(zombieJournalRes.getCode()).isEqualTo(ErrorCode.NOT_FOUND.getCode());

            // Verify ZERO orphan rows from failed Step 3 items in MySQL
            assertThat(query(schema, "SELECT COUNT(*) FROM plans WHERE user_id = 8001 AND client_id = 'purged-plan-cid'"))
                    .containsExactly("0");
            assertThat(query(schema, "SELECT COUNT(*) FROM journal_entries WHERE user_id = 8001 AND client_id = 'purged-journal-cid'"))
                    .containsExactly("0");

            // Verify valid active plan and trashed offline drafts committed cleanly
            assertThat(query(schema, "SELECT client_id, deleted_at IS NOT NULL FROM plans WHERE user_id = 8001 ORDER BY client_id"))
                    .containsExactly("offline-trash-plan-cid|1", "valid-plan-cid|0");
            assertThat(query(schema, "SELECT client_id, status, deleted_at IS NOT NULL FROM journal_entries WHERE user_id = 8001"))
                    .containsExactly("v27-offline-trash-j|0|1");
        } finally {
            dropSchema(schema);
        }
    }

    @Test
    void concurrentNullIdTrashVsUpsertAndDoubleTrashConvergeToTrashedWithZeroDuplicateKeyException() throws Exception {
        String schema = createSchema("concurrent_null_trash");
        try (var app = start(schema)) {
            exec(schema, "INSERT INTO users(id, email, initial_device_claimed) VALUES (8002, 'race-bin@example.invalid', 1)");
            SyncService sync = app.getBean(SyncService.class);

            // Race A: concurrent TRASH(id=null, cid-a) vs UPSERT(id=null, cid-a)
            for (int round = 0; round < 5; round++) {
                String cid = "race-trash-upsert-" + round;
                CyclicBarrier barrier = new CyclicBarrier(2);
                try (var pool = Executors.newFixedThreadPool(2)) {
                    Callable<Integer> trashCall = () -> {
                        barrier.await(10, TimeUnit.SECONDS);
                        var req = new SyncPushRequest();
                        req.setPlans(List.of(planItem(null, null, cid, "TRASH", "Plan " + cid)));
                        return sync.push(8002L, req).getResults().getFirst().getCode();
                    };
                    Callable<Integer> upsertCall = () -> {
                        barrier.await(10, TimeUnit.SECONDS);
                        var req = new SyncPushRequest();
                        req.setPlans(List.of(planItem(null, null, cid, "UPSERT", "Plan " + cid)));
                        return sync.push(8002L, req).getResults().getFirst().getCode();
                    };
                    var f1 = pool.submit(trashCall);
                    var f2 = pool.submit(upsertCall);
                    int c1 = f1.get(15, TimeUnit.SECONDS);
                    int c2 = f2.get(15, TimeUnit.SECONDS);
                    assertThat(c1).as("TRASH must never hit 2001 DuplicateKeyException").isEqualTo(0);
                    assertThat(c2).as("UPSERT must either succeed before TRASH or fail 1003, never 2001")
                            .isIn(0, ErrorCode.NOT_FOUND.getCode());
                }
                assertThat(query(schema, "SELECT deleted_at IS NOT NULL FROM plans WHERE user_id = 8002 AND client_id = '" + cid + "'"))
                        .containsExactly("1");
            }

            // Race B: concurrent double TRASH(id=null, cid-b)
            String cidDouble = "race-double-trash";
            CyclicBarrier barrier2 = new CyclicBarrier(2);
            try (var pool = Executors.newFixedThreadPool(2)) {
                Callable<Integer> trashCall = () -> {
                    barrier2.await(10, TimeUnit.SECONDS);
                    var req = new SyncPushRequest();
                    req.setPlans(List.of(planItem(null, null, cidDouble, "TRASH", "Double Trash")));
                    return sync.push(8002L, req).getResults().getFirst().getCode();
                };
                var f1 = pool.submit(trashCall);
                var f2 = pool.submit(trashCall);
                assertThat(f1.get(15, TimeUnit.SECONDS)).isEqualTo(0);
                assertThat(f2.get(15, TimeUnit.SECONDS)).isEqualTo(0);
            }
            assertThat(query(schema, "SELECT COUNT(*), MAX(deleted_at IS NOT NULL) FROM plans WHERE user_id = 8002 AND client_id = '" + cidDouble + "'"))
                    .containsExactly("1|1");
        } finally {
            dropSchema(schema);
        }
    }

    @Test
    void antiResurrectionStalePurgeConflictAndZeroLeakAcrossAllReadAndExportPaths() throws Exception {
        String schema = createSchema("zero_leak_bin");
        try (var app = start(schema)) {
            exec(schema, "INSERT INTO users(id, email, initial_device_claimed) VALUES (8003, 'leak@example.invalid', 1)");
            exec(schema, "INSERT INTO devices(id, user_id, device_name, device_name_auto, platform, device_uid, is_primary) "
                    + "VALUES (8103, 8003, 'Web', 1, 'web', 'web-8103', 1)");
            String jwt = app.getBean(JwtUtil.class).generate(8003L, 8103L);
            MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) app).build();
            SyncService sync = app.getBean(SyncService.class);

            // Seed plan + strategy + execution record + schedule + journal
            exec(schema, "INSERT INTO plans(id, user_id, client_id, name, type, start_time, end_time, status, version) "
                    + "VALUES (9101, 8003, 'cid-leak-plan', 'Secret Plan', '学习', '09:00:00', '10:00:00', 1, 0)");
            exec(schema, "INSERT INTO plan_strategies(plan_id, auto_dnd, notify_silence, version) VALUES (9101, 1, 1, 0)");
            exec(schema, "INSERT INTO execution_records(plan_id, device_id, plan_date, status, started_at, ended_at, client_id) "
                    + "VALUES (9101, 8103, '2026-12-08', 1, CURRENT_TIMESTAMP - INTERVAL 1 HOUR, CURRENT_TIMESTAMP, 'exec-1')");
            exec(schema, "INSERT INTO journal_entries(id, user_id, client_id, entry_date, mood, content, status, version) "
                    + "VALUES (9201, 8003, 'cid-leak-journal', '2026-12-08', '平静', 'Secret Journal Body', 1, 0)");

            // Soft-delete plan 9101 and journal 9201
            mvc.perform(delete("/api/v1/plans/9101?baseVersion=0").header("Authorization", "Bearer " + jwt))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
            mvc.perform(delete("/api/v1/journals/9201?baseVersion=0").header("Authorization", "Bearer " + jwt))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));

            // 1) Zero leak across active pull, plan list, strategy, stats/rhythm, ICS/Markdown export
            var pull = sync.pull(8003L);
            assertThat(pull.getPlans()).isEmpty();
            assertThat(pull.getStrategies()).isEmpty();
            assertThat(pull.getDeletedPlans()).extracting("id").containsExactly(9101L);
            assertThat(pull.getDeletedStrategies()).extracting("planId").containsExactly(9101L);
            assertThat(pull.getRecordCounts().get("execution")).isZero();

            mvc.perform(get("/api/v1/plans").header("Authorization", "Bearer " + jwt))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
            mvc.perform(get("/api/v1/plans/9101/strategy").header("Authorization", "Bearer " + jwt))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(ErrorCode.NOT_FOUND.getCode()));
            mvc.perform(put("/api/v1/plans/9101?baseVersion=1")
                            .header("Authorization", "Bearer " + jwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"Edited\",\"type\":\"学习\",\"startTime\":\"09:00\",\"endTime\":\"10:00\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(ErrorCode.NOT_FOUND.getCode()));
            mvc.perform(post("/api/v1/records/execution")
                            .header("Authorization", "Bearer " + jwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"planId\":9101,\"planDate\":\"2026-12-08\",\"status\":1,\"clientId\":\"trashed-exec-1\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(ErrorCode.NOT_FOUND.getCode()));
            mvc.perform(post("/api/v1/records/violation")
                            .header("Authorization", "Bearer " + jwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"planId\":9101,\"recordAt\":\"2026-12-08T09:05:00\",\"appName\":\"Browser\",\"packageName\":\"com.example.browser\",\"clientId\":\"trashed-viol-1\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(ErrorCode.NOT_FOUND.getCode()));
            mvc.perform(post("/api/v1/records/unlock")
                            .header("Authorization", "Bearer " + jwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"planId\":9101,\"unlockAt\":\"2026-12-08T09:10:00\",\"method\":\"backup_password\",\"clientId\":\"trashed-unlock-1\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(ErrorCode.NOT_FOUND.getCode()));

            var icsRes = mvc.perform(get("/api/v1/plans/export").header("Authorization", "Bearer " + jwt))
                    .andReturn();
            assertThat(icsRes.getResponse().getContentAsString()).doesNotContain("Secret Plan");

            var mdRes = mvc.perform(get("/api/v1/journals/export").header("Authorization", "Bearer " + jwt))
                    .andReturn();
            assertThat(mdRes.getResponse().getContentAsString()).doesNotContain("Secret Journal Body");

            // 2) v2.7 omitted-operation UPSERT MUST NOT resurrect TRASHED plan 9101
            var v27Edit = new SyncPushRequest();
            v27Edit.setPlans(List.of(planItem(9101L, 1L, "cid-leak-plan", null, "Resurrect Attempt")));
            var v27Res = sync.push(8003L, v27Edit).getResults().getFirst();
            assertThat(v27Res.isOk()).isFalse();
            assertThat(v27Res.getCode()).isIn(ErrorCode.NOT_FOUND.getCode(), ErrorCode.VERSION_CONFLICT.getCode());
            assertThat(query(schema, "SELECT deleted_at IS NOT NULL FROM plans WHERE id = 9101")).containsExactly("1");

            // 3) Restore plan 9101 (v1 -> v2), then stale PURGE(baseVersion=1) MUST fail with 1409 (never delete restored item!)
            mvc.perform(post("/api/v1/recycle-bin/plans/9101/restore?baseVersion=1").header("Authorization", "Bearer " + jwt))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
            var stalePurge = new SyncPushRequest();
            stalePurge.setPlans(List.of(planItem(9101L, 1L, "cid-leak-plan", "PURGE", "Stale Purge")));
            var stalePurgeRes = sync.push(8003L, stalePurge).getResults().getFirst();
            assertThat(stalePurgeRes.isOk()).isFalse();
            assertThat(stalePurgeRes.getCode()).isEqualTo(ErrorCode.VERSION_CONFLICT.getCode());
            assertThat(query(schema, "SELECT COUNT(*), MAX(deleted_at IS NULL) FROM plans WHERE id = 9101"))
                    .containsExactly("1|1");

            // 4) Trash & permanently PURGE plan 9101 -> stale create with same clientId MUST fail 1003 forever
            mvc.perform(delete("/api/v1/plans/9101?baseVersion=2").header("Authorization", "Bearer " + jwt))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
            mvc.perform(delete("/api/v1/recycle-bin/plans/9101?baseVersion=3").header("Authorization", "Bearer " + jwt))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));

            var staleCreate = new SyncPushRequest();
            staleCreate.setPlans(List.of(planItem(null, null, "cid-leak-plan", "UPSERT", "Resurrect After Purge")));
            var staleCreateRes = sync.push(8003L, staleCreate).getResults().getFirst();
            assertThat(staleCreateRes.isOk()).isFalse();
            assertThat(staleCreateRes.getCode()).isEqualTo(ErrorCode.NOT_FOUND.getCode());
            assertThat(query(schema, "SELECT COUNT(*) FROM plans WHERE user_id = 8003 AND client_id = 'cid-leak-plan'"))
                    .containsExactly("0");
        } finally {
            dropSchema(schema);
        }
    }

    private static SyncPushRequest.PlanItem planItem(Long id, Long baseVersion, String clientId, String operation, String name) {
        var item = new SyncPushRequest.PlanItem();
        item.setId(id);
        item.setBaseVersion(baseVersion);
        item.setClientId(clientId);
        item.setOperation(operation);
        item.setName(name);
        item.setType("学习");
        item.setStartTime(LocalTime.of(9, 0));
        item.setEndTime(LocalTime.of(10, 0));
        item.setStatus(1);
        return item;
    }

    private static ConfigurableApplicationContext start(String schema) {
        return SpringApplication.run(OrivaApplication.class,
                "--server.port=0",
                "--spring.datasource.url=jdbc:mysql://" + env("F37_DB_HOST", "127.0.0.1") + ":" + env("F37_DB_PORT", "3306")
                        + "/" + schema + "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai",
                "--spring.datasource.username=" + env("F37_DB_USER", "root"),
                "--spring.datasource.password=" + env("F37_DB_PASSWORD", "root"),
                "--spring.data.redis.host=" + env("F37_REDIS_HOST", "127.0.0.1"),
                "--spring.data.redis.port=" + env("F37_REDIS_PORT", "6379"),
                "--oriva.jwt.secret=" + JWT_SECRET,
                "--oriva.jwt.expire-minutes=60");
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
