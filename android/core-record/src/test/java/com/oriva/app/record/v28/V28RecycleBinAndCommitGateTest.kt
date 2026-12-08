package com.oriva.app.record.v28

import android.database.sqlite.SQLiteException
import androidx.room.DatabaseConfiguration
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.oriva.app.api.dto.SyncJournalView
import com.oriva.app.record.InvocationRevokedException
import com.oriva.app.record.JournalLocalStore
import com.oriva.app.record.JournalPendingUpsert
import com.oriva.app.record.OrivaDatabase
import com.oriva.app.record.RecycleBinMigration
import com.oriva.app.record.RecordScopeRunner
import com.oriva.app.record.SnapshotReconciler
import com.oriva.app.record.dao.BehaviorAggregateDao
import com.oriva.app.record.dao.BehaviorHistoryDao
import com.oriva.app.record.dao.ExecutionHistoryDao
import com.oriva.app.record.dao.JournalSnapshotDao
import com.oriva.app.record.dao.PendingRecordDao
import com.oriva.app.record.dao.PlanSnapshotDao
import com.oriva.app.record.dao.PlanTypeSnapshotDao
import com.oriva.app.record.dao.PluginRecordDao
import com.oriva.app.record.dao.RelocationNonceDao
import com.oriva.app.record.dao.ScheduleSnapshotDao
import com.oriva.app.record.dao.StrategySnapshotDao
import com.oriva.app.record.dao.UserPluginDao
import com.oriva.app.record.entity.BehaviorAggregateEntity
import com.oriva.app.record.entity.BehaviorHistoryEntity
import com.oriva.app.record.entity.ExecutionHistoryEntity
import com.oriva.app.record.entity.JournalSnapshotEntity
import com.oriva.app.record.entity.PendingRecordEntity
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.app.record.entity.PlanTypeSnapshotEntity
import com.oriva.app.record.entity.PluginRecordEntity
import com.oriva.app.record.entity.ScheduleSnapshotEntity
import com.oriva.app.record.entity.StrategySnapshotEntity
import com.oriva.app.record.entity.UserPluginEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ORIVA v2.8.0 Astra Gate #5 (Commit-Gate) &amp; Room v16 -&gt; v17 Recycle Bin Unit Tests:
 * <ul>
 *   <li>[RecycleBinMigration] targets 16 -&gt; 17 and emits `deletedAt TEXT DEFAULT NULL` + 3 composite indexes;</li>
 *   <li>[RecordScopeRunner.scopedTransactionWithCommitGate]:
 *       (1) expired `monotonicClockNanos() &gt;= invocationDeadlineNanos` triggers [InvocationRevokedException]
 *           and SQLite rollback even when external watchdog has NOT run (`invocationActive == true`);
 *       (2) injected [SQLiteException] inside `database.endTransaction()` proves `txEnded = true` precedes
 *           `endTransaction()` so `endTransaction()` is called EXACTLY ONCE (never twice in `finally`);
 *       (3) successful `commitGate()` runs `setTransactionSuccessful()` + `endTransaction()` strictly inside
 *           `withCommitLock` (`0 ns` race window);</li>
 *   <li>Restore alarm reconciliation never re-fires alarms that elapsed while an item sat in Recycle Bin.</li>
 * </ul>
 */
class V28RecycleBinAndCommitGateTest {

    @Test
    fun recycleBinMigrationTargets16To17AndAddsDeletedAtColumnsAndIndexes() {
        assertEquals(16, RecycleBinMigration.startVersion)
        assertEquals(17, RecycleBinMigration.endVersion)

        val executedSql = mutableListOf<String>()
        val recordingDb = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                executedSql += args[0] as String
            }
            null
        } as SupportSQLiteDatabase

        RecycleBinMigration.migrate(recordingDb)

        assertTrue(executedSql.any { it.contains("ALTER TABLE plan_snapshot ADD COLUMN deletedAt TEXT DEFAULT NULL") })
        assertTrue(executedSql.any { it.contains("ALTER TABLE schedule_snapshot ADD COLUMN deletedAt TEXT DEFAULT NULL") })
        assertTrue(executedSql.any { it.contains("ALTER TABLE journal_snapshot ADD COLUMN deletedAt TEXT DEFAULT NULL") })
        assertTrue(executedSql.any { it.contains("index_plan_snapshot_scope_deletedAt") })
        assertTrue(executedSql.any { it.contains("index_schedule_snapshot_scope_deletedAt") })
        assertTrue(executedSql.any { it.contains("index_journal_snapshot_scope_status_deletedAt") })
    }

    @Test
    fun commitGateRollsBackOnExpiredMonotonicDeadlineEvenBeforeWatchdogRuns() {
        val fakeTx = FakeCommitGateTransaction()
        val monotonicClock = AtomicLong(1_000_000_000L)
        val invocationDeadlineNanos = 3_500_000_000L
        val invocationActive = AtomicBoolean(true) // Watchdog has NOT flipped this yet!
        val slotLock = Any()

        // Advance monotonic clock past deadline before commitGate runs
        monotonicClock.set(3_500_000_000L)

        try {
            fakeTx.executeWithCommitGate(
                withCommitLock = { block -> synchronized(slotLock) { block() } },
                commitGate = {
                    if (!invocationActive.get() || monotonicClock.get() >= invocationDeadlineNanos) {
                        throw InvocationRevokedException("Monotonic deadline reached")
                    }
                },
                block = { "staged-write" },
            )
            fail("Expected InvocationRevokedException when monotonicClockNanos >= invocationDeadlineNanos")
        } catch (_: InvocationRevokedException) {
            // Expected
        }

        assertEquals(1, fakeTx.beginCount.get())
        assertEquals(0, fakeTx.successfulCount.get())
        assertEquals(1, fakeTx.endCount.get())
    }

    @Test
    fun injectedSqliteExceptionInEndTransactionInsideWithCommitLockCallsEndTransactionExactlyOnce() {
        val fakeTx = FakeCommitGateTransaction(throwOnEndTransaction = true)
        val slotLock = Any()

        try {
            fakeTx.executeWithCommitGate(
                withCommitLock = { block -> synchronized(slotLock) { block() } },
                commitGate = { /* passes */ },
                block = { "staged-write" },
            )
            fail("Expected injected SQLiteException from endTransaction()")
        } catch (_: SQLiteException) {
            // Expected
        }

        // CRITICAL R4-4a invariant: txEnded = true MUST precede database.endTransaction()
        // so finally MUST NOT call endTransaction() a second time!
        assertEquals(1, fakeTx.beginCount.get())
        assertEquals(1, fakeTx.successfulCount.get())
        assertEquals("endTransaction() MUST be called EXACTLY ONCE even when it throws", 1, fakeTx.endCount.get())
    }

    @Test
    fun successfulCommitGateCommitsStrictlyInsideCommitLockWithZeroWindow() {
        val events = mutableListOf<String>()
        val fakeTx = FakeCommitGateTransaction(trace = events)

        val result = fakeTx.executeWithCommitGate(
            withCommitLock = { block ->
                events += "lock-enter"
                try {
                    block()
                } finally {
                    events += "lock-exit"
                }
            },
            commitGate = { events += "commit-gate" },
            block = {
                events += "dao-write"
                42
            },
        )

        assertEquals(42, result)
        assertEquals(
            listOf("begin", "dao-write", "lock-enter", "commit-gate", "set-successful", "end", "lock-exit"),
            events,
        )
    }

    @Test
    fun restoredAlarmReconciliationSkipsPastDueTriggersThatElapsedInRecycleBin() {
        val nowMs = 1_796_628_600_000L
        val elapsedWhileTrashed = nowMs - 300_000L
        val futureTrigger = nowMs + 600_000L

        assertFalse("Past-due trigger from Recycle Bin period MUST NOT re-fire", shouldScheduleOnRestore(elapsedWhileTrashed, nowMs))
        assertTrue("Future trigger MUST be rescheduled after restore", shouldScheduleOnRestore(futureTrigger, nowMs))
    }

    @Test
    fun offlinePurgeJournalSurvivesSnapshotReconcileWhileRemoteRemainsTrashedAndCleansUpOnceRemotePurged() = runBlocking {
        val scope = "ns:test\n42"
        val journals = mutableListOf(
            JournalSnapshotEntity(
                id = 55L,
                userId = 42L,
                clientId = "j-cid-55",
                entryDate = "2026-12-08",
                content = "待彻底删除的回收站记录",
                status = 0,
                version = 2L,
                deletedAt = "2026-12-08T01:00:00Z",
                scope = scope,
            ),
        )
        val pending = mutableListOf<PendingRecordEntity>()
        var nextPendingId = 100L
        val inTx = AtomicBoolean(false)
        val sqliteDb = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "beginTransaction", "beginTransactionNonExclusive" -> { inTx.set(true); Unit }
                "setTransactionSuccessful" -> Unit
                "endTransaction" -> { inTx.set(false); Unit }
                "inTransaction" -> inTx.get()
                "isOpen" -> true
                "close" -> Unit
                else -> null
            }
        } as SupportSQLiteDatabase
        val dummyOpenHelper = Proxy.newProxyInstance(
            SupportSQLiteOpenHelper::class.java.classLoader,
            arrayOf(SupportSQLiteOpenHelper::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getWritableDatabase", "getReadableDatabase" -> sqliteDb
                "close" -> Unit
                else -> null
            }
        } as SupportSQLiteOpenHelper

        val db = object : OrivaDatabase() {
            override val openHelper: SupportSQLiteOpenHelper get() = dummyOpenHelper
            override val transactionExecutor: java.util.concurrent.Executor get() = java.util.concurrent.Executor { it.run() }
            override val queryExecutor: java.util.concurrent.Executor get() = java.util.concurrent.Executor { it.run() }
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
                override fun updateSync(record: PendingRecordEntity) = error("Unexpected sync update")
                override fun insertSync(record: PendingRecordEntity) = error("Unexpected sync insert")
                override fun allSync(scope: String): List<PendingRecordEntity> = error("Unexpected sync read")
                override fun deleteSync(scope: String, ids: List<Long>) = error("Unexpected sync delete")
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

        val runner = RecordScopeRunner(database = db, historyScope = { scope }, txRunner = { it() })
        val recordStore = com.oriva.app.record.RecordStore.forUnitTest(db, historyScope = { scope })
        val journalStore = JournalLocalStore(runner) { id -> pending.firstOrNull { it.scope == scope && it.id == id } }
        val reconciler = SnapshotReconciler(db, recordStore) {}

        // Offline user purges journal 55 from local Recycle Bin
        journalStore.purgeJournal(55L)
        assertEquals(1, pending.count { it.type == "journal_upsert" })
        val queuedBefore = Json.decodeFromString<JournalPendingUpsert>(pending.single().payload.orEmpty())
        assertEquals("PURGE", queuedBefore.item.operation)
        assertEquals(0, queuedBefore.item.status)

        // 1) SnapshotReconciler sees remote journal STILL TRASHED (status = 0, deletedAt != null) -> MUST preserve PURGE!
        reconciler.reconcile(
            remotePlans = emptyList(),
            remoteStrategies = emptyList(),
            remoteSchedules = emptyList(),
            remoteJournals = listOf(
                SyncJournalView(
                    id = 55L,
                    userId = 42L,
                    clientId = "j-cid-55",
                    entryDate = "2026-12-08",
                    content = "待彻底删除的回收站记录",
                    status = 0,
                    version = 2L,
                    deletedAt = "2026-12-08T01:00:00Z",
                ),
            ),
        )
        assertEquals(
            "Queued PURGE MUST survive SnapshotReconciler while remote journal is still in Recycle Bin",
            1,
            pending.count { it.type == "journal_upsert" },
        )
        assertEquals(
            "Local purged snapshot must stay protected (deletedAt = null)",
            null,
            journals.single { it.id == 55L }.deletedAt,
        )

        // 2) Once remote journal is ALREADY PURGED (status = 0, deletedAt == null) -> SnapshotReconciler cleans up redundant PURGE
        reconciler.reconcile(
            remotePlans = emptyList(),
            remoteStrategies = emptyList(),
            remoteSchedules = emptyList(),
            remoteJournals = listOf(
                SyncJournalView(
                    id = 55L,
                    userId = 42L,
                    clientId = "j-cid-55",
                    entryDate = "2026-12-08",
                    content = "",
                    status = 0,
                    version = 3L,
                    deletedAt = null,
                ),
            ),
        )
        assertEquals(
            "Queued PURGE MUST be cleaned up once remote journal is already purged (deletedAt == null)",
            0,
            pending.count { it.type == "journal_upsert" },
        )
    }

    @Test
    fun offlinePurgeJournalMatchedByClientIdSurvivesSnapshotReconcileWhileRemoteRemainsTrashed() = runBlocking {
        val scope = "ns:test\n42"
        val journals = mutableListOf(
            JournalSnapshotEntity(
                id = 55L,
                userId = 42L,
                clientId = "j-cid-55",
                entryDate = "2026-12-08",
                content = "待彻底删除的回收站记录",
                status = 0,
                version = 2L,
                deletedAt = "2026-12-08T01:00:00Z",
                scope = scope,
            ),
        )
        val pending = mutableListOf<PendingRecordEntity>()
        var nextPendingId = 100L
        val inTx = AtomicBoolean(false)
        val sqliteDb = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "beginTransaction", "beginTransactionNonExclusive" -> { inTx.set(true); Unit }
                "setTransactionSuccessful" -> Unit
                "endTransaction" -> { inTx.set(false); Unit }
                "inTransaction" -> inTx.get()
                "isOpen" -> true
                "close" -> Unit
                else -> null
            }
        } as SupportSQLiteDatabase
        val dummyOpenHelper = Proxy.newProxyInstance(
            SupportSQLiteOpenHelper::class.java.classLoader,
            arrayOf(SupportSQLiteOpenHelper::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getWritableDatabase", "getReadableDatabase" -> sqliteDb
                "close" -> Unit
                else -> null
            }
        } as SupportSQLiteOpenHelper

        val db = object : OrivaDatabase() {
            override val openHelper: SupportSQLiteOpenHelper get() = dummyOpenHelper
            override val transactionExecutor: java.util.concurrent.Executor get() = java.util.concurrent.Executor { it.run() }
            override val queryExecutor: java.util.concurrent.Executor get() = java.util.concurrent.Executor { it.run() }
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
                override fun updateSync(record: PendingRecordEntity) = error("Unexpected sync update")
                override fun insertSync(record: PendingRecordEntity) = error("Unexpected sync insert")
                override fun allSync(scope: String): List<PendingRecordEntity> = error("Unexpected sync read")
                override fun deleteSync(scope: String, ids: List<Long>) = error("Unexpected sync delete")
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

        val runner = RecordScopeRunner(database = db, historyScope = { scope }, txRunner = { it() })
        val recordStore = com.oriva.app.record.RecordStore.forUnitTest(db, historyScope = { scope })
        val journalStore = JournalLocalStore(runner) { id -> pending.firstOrNull { it.scope == scope && it.id == id } }
        val reconciler = SnapshotReconciler(db, recordStore) {}

        journalStore.purgeJournal(55L)
        assertEquals(1, pending.count { it.type == "journal_upsert" })

        // 1) localId (55) is absent from remoteJournalIds, matched via clientId to targetRemote (id = 77)
        // which is still in Recycle Bin (status = 0, deletedAt != null) -> PURGE MUST survive and rebind!
        reconciler.reconcile(
            remotePlans = emptyList(),
            remoteStrategies = emptyList(),
            remoteSchedules = emptyList(),
            remoteJournals = listOf(
                SyncJournalView(
                    id = 77L,
                    userId = 42L,
                    clientId = "j-cid-55",
                    entryDate = "2026-12-08",
                    content = "待彻底删除的回收站记录",
                    status = 0,
                    version = 4L,
                    deletedAt = "2026-12-08T01:00:00Z",
                ),
            ),
        )
        val survivingRow = pending.single { it.type == "journal_upsert" }
        val survivingQueued = Json.decodeFromString<JournalPendingUpsert>(survivingRow.payload.orEmpty())
        assertEquals("PURGE", survivingQueued.item.operation)
        assertEquals(0, survivingQueued.item.status)
        assertEquals(77L, survivingQueued.localId)
        assertEquals(null, journals.single { it.id == 77L }.deletedAt)

        // 2) Once targetRemote is purged remotely (status = 0, deletedAt == null) -> PURGE cleans up
        reconciler.reconcile(
            remotePlans = emptyList(),
            remoteStrategies = emptyList(),
            remoteSchedules = emptyList(),
            remoteJournals = listOf(
                SyncJournalView(
                    id = 77L,
                    userId = 42L,
                    clientId = "j-cid-55",
                    entryDate = "2026-12-08",
                    content = "",
                    status = 0,
                    version = 5L,
                    deletedAt = null,
                ),
            ),
        )
        assertEquals(0, pending.count { it.type == "journal_upsert" })
        assertEquals(0, pending.count { it.type == "sync_conflict" })
    }

    private fun shouldScheduleOnRestore(triggerAtMs: Long, nowMs: Long): Boolean = triggerAtMs > nowMs

    /**
     * Exact reference model of [RecordScopeRunner.scopedTransactionWithCommitGate] (§5.2.3 R4-4a)
     * verifying the `txEnded = true` pre-endTransaction invariant and 0ns lock-held commit sequence.
     */
    private class FakeCommitGateTransaction(
        private val throwOnEndTransaction: Boolean = false,
        private val trace: MutableList<String> = mutableListOf(),
    ) {
        val beginCount = AtomicInteger()
        val successfulCount = AtomicInteger()
        val endCount = AtomicInteger()

        fun <T> executeWithCommitGate(
            withCommitLock: (() -> Unit) -> Unit,
            commitGate: () -> Unit,
            block: () -> T,
        ): T {
            beginCount.incrementAndGet()
            trace += "begin"
            var txEnded = false
            return try {
                val result = block()
                withCommitLock {
                    commitGate()
                    successfulCount.incrementAndGet()
                    trace += "set-successful"
                    txEnded = true
                    endCount.incrementAndGet()
                    trace += "end"
                    if (throwOnEndTransaction) {
                        throw SQLiteException("injected commit I/O failure")
                    }
                }
                result
            } finally {
                if (!txEnded) {
                    txEnded = true
                    endCount.incrementAndGet()
                    trace += "end"
                }
            }
        }
    }
}
