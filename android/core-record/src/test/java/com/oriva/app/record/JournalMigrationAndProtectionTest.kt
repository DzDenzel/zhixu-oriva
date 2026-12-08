package com.oriva.app.record

import androidx.room.DatabaseConfiguration
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.oriva.app.api.dto.SyncJournalItem
import com.oriva.app.record.dao.*
import com.oriva.app.record.entity.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class JournalMigrationAndProtectionTest {

    @Test
    fun `journal migration targets version 11 to 12`() {
        assertEquals(11, JournalMigration.startVersion)
        assertEquals(12, JournalMigration.endVersion)
    }

    @Test
    fun `snapshot protection and sync entity key cover journal upsert`() {
        val queued = JournalPendingUpsert(
            localId = -101L,
            baseVersion = null,
            item = SyncJournalItem(
                id = 55L,
                baseVersion = 1L,
                clientId = "j-cid",
                entryDate = "2026-11-26",
                mood = "平静",
                tags = listOf("阅读"),
                content = "测试保护",
                status = 1,
            ),
        )
        val pending = PendingRecordEntity(
            type = "journal_upsert",
            planId = null,
            clientId = "j-cid",
            payload = Json.encodeToString(queued),
        )
        assertEquals("journal:-101", pending.syncEntityKey())
        val protection = SnapshotProtection.from(listOf(pending))
        assertTrue(-101L in protection.journals)
        assertTrue(55L in protection.journals)
    }

    private class FakeJournalHarness(private val scope: String = "ns:test\n42") {
        val journals = mutableListOf<JournalSnapshotEntity>()
        val pending = mutableListOf<PendingRecordEntity>()
        private var nextPendingId = 100L

        private val dummyOpenHelper = Proxy.newProxyInstance(
            SupportSQLiteOpenHelper::class.java.classLoader,
            arrayOf(SupportSQLiteOpenHelper::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "close" -> Unit
                else -> error("Unexpected OpenHelper call: ${method.name}")
            }
        } as SupportSQLiteOpenHelper

        private val db = object : OrivaDatabase() {
            override val openHelper: SupportSQLiteOpenHelper get() = dummyOpenHelper
            override fun createOpenHelper(config: DatabaseConfiguration): SupportSQLiteOpenHelper = dummyOpenHelper
            override fun createInvalidationTracker(): InvalidationTracker = InvalidationTracker(this, "journal_snapshot")
            override fun clearAllTables() = Unit

            override fun journalSnapshotDao() = object : JournalSnapshotDao {
                override suspend fun upsertAll(items: List<JournalSnapshotEntity>) = items.forEach { item ->
                    journals.removeAll { it.scope == item.scope && it.id == item.id }
                    journals += item
                }
                override suspend fun active(scope: String) = journals.filter { it.scope == scope && it.status == 1 }
                override suspend fun deleted(scope: String) = journals.filter { it.scope == scope && it.status == 0 && it.deletedAt != null }
                override suspend fun all(scope: String) = journals.filter { it.scope == scope }
                override suspend fun byId(scope: String, id: Long) = journals.firstOrNull { it.scope == scope && it.id == id }
                override suspend fun delete(scope: String, id: Long) { journals.removeAll { it.scope == scope && it.id == id } }
                override suspend fun replaceId(scope: String, localId: Long, serverId: Long) = Unit
            }

            override fun pendingRecordDao() = object : PendingRecordDao {
                override fun updateSync(record: PendingRecordEntity) = error("Unexpected synchronous update")
                override fun insertSync(record: PendingRecordEntity) = error("Unexpected synchronous insert")
                override fun allSync(scope: String): List<PendingRecordEntity> = error("Unexpected synchronous read")
                override fun deleteSync(scope: String, ids: List<Long>) = error("Unexpected synchronous delete")
                override fun observeConfirmations(scope: String): Flow<List<PendingRecordEntity>> = emptyFlow()
                override suspend fun update(record: PendingRecordEntity) {
                    val idx = pending.indexOfFirst { it.id == record.id }
                    if (idx >= 0) pending[idx] = record
                }
                override suspend fun insert(record: PendingRecordEntity) {
                    val id = if (record.id == 0L) nextPendingId++ else record.id
                    pending += record.copy(id = id)
                }
                override suspend fun countByClientId(scope: String, clientId: String) = pending.count { it.scope == scope && it.clientId == clientId }
                override suspend fun all(scope: String) = pending.filter { it.scope == scope }
                override suspend fun byClientId(scope: String, clientId: String) = pending.firstOrNull { it.scope == scope && it.clientId == clientId }
                override suspend fun byId(scope: String, id: Long) = pending.firstOrNull { it.scope == scope && it.id == id }
                override suspend fun delete(scope: String, ids: List<Long>) { pending.removeAll { it.scope == scope && it.id in ids } }
                override suspend fun deleteByClientId(scope: String, clientId: String) { pending.removeAll { it.scope == scope && it.clientId == clientId } }
                override suspend fun replaceProtectedPlanId(scope: String, oldId: Long, newId: Long) = Unit
                override suspend fun behaviorDetails(scope: String) = emptyList<PendingRecordEntity>()
            }

            override fun planSnapshotDao() = Proxy.newProxyInstance(PlanSnapshotDao::class.java.classLoader, arrayOf(PlanSnapshotDao::class.java)) { _, _, _ -> emptyList<PlanSnapshotEntity>() } as PlanSnapshotDao
            override fun strategySnapshotDao() = Proxy.newProxyInstance(StrategySnapshotDao::class.java.classLoader, arrayOf(StrategySnapshotDao::class.java)) { _, _, _ -> emptyList<StrategySnapshotEntity>() } as StrategySnapshotDao
            override fun scheduleSnapshotDao() = Proxy.newProxyInstance(ScheduleSnapshotDao::class.java.classLoader, arrayOf(ScheduleSnapshotDao::class.java)) { _, _, _ -> emptyList<ScheduleSnapshotEntity>() } as ScheduleSnapshotDao
            override fun behaviorAggregateDao() = Proxy.newProxyInstance(BehaviorAggregateDao::class.java.classLoader, arrayOf(BehaviorAggregateDao::class.java)) { _, _, _ -> emptyList<BehaviorAggregateEntity>() } as BehaviorAggregateDao
            override fun executionHistoryDao() = Proxy.newProxyInstance(ExecutionHistoryDao::class.java.classLoader, arrayOf(ExecutionHistoryDao::class.java)) { _, _, _ -> emptyList<ExecutionHistoryEntity>() } as ExecutionHistoryDao
            override fun planTypeSnapshotDao() = Proxy.newProxyInstance(PlanTypeSnapshotDao::class.java.classLoader, arrayOf(PlanTypeSnapshotDao::class.java)) { _, _, _ -> emptyList<PlanTypeSnapshotEntity>() } as PlanTypeSnapshotDao
            override fun behaviorHistoryDao() = Proxy.newProxyInstance(BehaviorHistoryDao::class.java.classLoader, arrayOf(BehaviorHistoryDao::class.java)) { _, _, _ -> emptyList<BehaviorHistoryEntity>() } as BehaviorHistoryDao
            override fun userPluginDao() = Proxy.newProxyInstance(UserPluginDao::class.java.classLoader, arrayOf(UserPluginDao::class.java)) { _, _, _ -> emptyList<UserPluginEntity>() } as UserPluginDao
            override fun pluginRecordDao() = Proxy.newProxyInstance(PluginRecordDao::class.java.classLoader, arrayOf(PluginRecordDao::class.java)) { _, _, _ -> emptyList<PluginRecordEntity>() } as PluginRecordDao
            override fun relocationNonceDao() = Proxy.newProxyInstance(RelocationNonceDao::class.java.classLoader, arrayOf(RelocationNonceDao::class.java)) { _, _, _ -> emptyList<String>() } as RelocationNonceDao
        }

        private val runner = RecordScopeRunner(
            database = db,
            historyScope = { scope },
            txRunner = { block -> block() },
        )

        val store = JournalLocalStore(runner) { id -> pending.firstOrNull { it.scope == scope && it.id == id } }
    }

    @Test
    fun `acknowledging soft delete with null remoteStatus clears outbox without infinite delete loop`() = runBlocking {
        val scope = "ns:test\n42"
        val harness = FakeJournalHarness(scope)
        harness.journals += JournalSnapshotEntity(
            id = 55L,
            userId = 42L,
            clientId = "j-cid-55",
            entryDate = "2026-12-06",
            content = "已软删日记",
            status = 0,
            version = 1L,
            scope = scope,
        )
        val deleteItem = SyncJournalItem(
            id = 55L,
            baseVersion = 1L,
            clientId = "j-cid-55",
            entryDate = "2026-12-06",
            content = "已软删日记",
            status = 0,
        )
        val sent = PendingRecordEntity(
            id = 1L,
            type = "journal_upsert",
            planId = null,
            clientId = "journal-delete-1",
            payload = Json.encodeToString(JournalPendingUpsert(55L, 1L, deleteItem)),
            scope = scope,
        )
        harness.pending += sent

        harness.store.acknowledgeJournal(sent = sent, serverId = 55L, version = 2L, remoteStatus = null)

        assertTrue(harness.pending.none { it.type == "journal_upsert" })
        val updatedSnapshot = harness.journals.first { it.id == 55L }
        assertEquals(0, updatedSnapshot.status)
        assertEquals(2L, updatedSnapshot.version)
    }

    @Test
    fun `acknowledging in-flight create after local draft delete still enqueues follow-up soft delete`() = runBlocking {
        val scope = "ns:test\n42"
        val harness = FakeJournalHarness(scope)
        // Local draft was deleted while create request was in flight
        harness.journals += JournalSnapshotEntity(
            id = -10L,
            userId = 42L,
            clientId = "j-cid-draft",
            entryDate = "2026-12-06",
            content = "草稿创建后本地删除",
            status = 0,
            version = 0L,
            scope = scope,
        )
        val createItem = SyncJournalItem(
            id = null,
            baseVersion = null,
            clientId = "j-cid-draft",
            entryDate = "2026-12-06",
            content = "草稿创建后本地删除",
            status = 1,
        )
        val sent = PendingRecordEntity(
            id = 2L,
            type = "journal_upsert",
            planId = null,
            clientId = "journal-create-2",
            payload = Json.encodeToString(JournalPendingUpsert(-10L, null, createItem)),
            scope = scope,
        )
        harness.pending += sent

        harness.store.acknowledgeJournal(sent = sent, serverId = 88L, version = 1L, remoteStatus = null)

        val followUpDeletes = harness.pending.filter { it.type == "journal_upsert" }
        assertEquals(1, followUpDeletes.size)
        val followUpPayload = Json.decodeFromString<JournalPendingUpsert>(followUpDeletes.single().payload!!)
        assertEquals(88L, followUpPayload.localId)
        assertEquals(1L, followUpPayload.baseVersion)
        assertEquals(88L, followUpPayload.item.id)
        assertEquals(1L, followUpPayload.item.baseVersion)
        assertEquals(0, followUpPayload.item.status)
    }

    @Test
    fun `acknowledging delete with live remoteStatus 1 enqueues follow-up delete while remoteStatus 0 clears outbox`() = runBlocking {
        val scope = "ns:test\n42"
        val harness = FakeJournalHarness(scope)
        harness.journals += JournalSnapshotEntity(
            id = -12L,
            userId = 42L,
            clientId = "j-cid-lost-create",
            entryDate = "2026-12-06",
            content = "丢失回执草稿已删",
            status = 0,
            version = 0L,
            scope = scope,
        )
        val unackedDelete = SyncJournalItem(
            id = null,
            baseVersion = null,
            clientId = "j-cid-lost-create",
            entryDate = "2026-12-06",
            content = "丢失回执草稿已删",
            status = 0,
        )
        val sent = PendingRecordEntity(
            id = 3L,
            type = "journal_upsert",
            planId = null,
            clientId = "journal-delete-3",
            payload = Json.encodeToString(JournalPendingUpsert(-12L, null, unackedDelete)),
            scope = scope,
        )
        harness.pending += sent

        // Server returns existing live status = 1 for lost-create clientId -> follow-up delete (id=99, status=0) IS required
        harness.store.acknowledgeJournal(sent = sent, serverId = 99L, version = 1L, remoteStatus = 1)

        val followUp = harness.pending.filter { it.type == "journal_upsert" }.single()
        val followUpPayload = Json.decodeFromString<JournalPendingUpsert>(followUp.payload!!)
        assertEquals(99L, followUpPayload.localId)
        assertEquals(1L, followUpPayload.baseVersion)
        assertEquals(99L, followUpPayload.item.id)
        assertEquals(0, followUpPayload.item.status)

        // When that follow-up delete is ACKed with remoteStatus = 0, outbox clears with zero further delete
        harness.store.acknowledgeJournal(sent = followUp, serverId = 99L, version = 2L, remoteStatus = 0)
        assertTrue(harness.pending.none { it.type == "journal_upsert" })
    }

    @Test
    fun `acknowledging id-less tombstone with null remoteStatus enqueues one canonical delete then drains cleanly`() = runBlocking {
        val scope = "ns:test\n42"
        val harness = FakeJournalHarness(scope)
        harness.journals += JournalSnapshotEntity(
            id = -15L,
            userId = 42L,
            clientId = "j-cid-idless-tombstone",
            entryDate = "2026-12-06",
            content = "无ID墓碑确认测试",
            status = 0,
            version = 0L,
            scope = scope,
        )
        val idlessTombstone = SyncJournalItem(
            id = null,
            baseVersion = null,
            clientId = "j-cid-idless-tombstone",
            entryDate = "2026-12-06",
            content = "无ID墓碑确认测试",
            status = 0,
        )
        val sent = PendingRecordEntity(
            id = 4L,
            type = "journal_upsert",
            planId = null,
            clientId = "journal-delete-4",
            payload = Json.encodeToString(JournalPendingUpsert(-15L, null, idlessTombstone)),
            scope = scope,
        )
        harness.pending += sent

        // Status-omitting server returns remoteStatus = null for id-less tombstone -> MUST enqueue canonical delete (id=101, status=0)
        harness.store.acknowledgeJournal(sent = sent, serverId = 101L, version = 1L, remoteStatus = null)

        val canonicalFollowUp = harness.pending.filter { it.type == "journal_upsert" }.single()
        val followUpPayload = Json.decodeFromString<JournalPendingUpsert>(canonicalFollowUp.payload!!)
        assertEquals(101L, followUpPayload.localId)
        assertEquals(1L, followUpPayload.baseVersion)
        assertEquals(101L, followUpPayload.item.id)
        assertEquals(1L, followUpPayload.item.baseVersion)
        assertEquals(0, followUpPayload.item.status)

        // When canonical delete (id=101, status=0) gets remoteStatus = null, outbox drains with no loop
        harness.store.acknowledgeJournal(sent = canonicalFollowUp, serverId = 101L, version = 2L, remoteStatus = null)
        assertTrue(harness.pending.none { it.type == "journal_upsert" })
    }
}
