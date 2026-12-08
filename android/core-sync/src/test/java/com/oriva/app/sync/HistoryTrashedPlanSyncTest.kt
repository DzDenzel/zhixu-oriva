package com.oriva.app.sync

import androidx.room.DatabaseConfiguration
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.oriva.app.api.OrivaApi
import com.oriva.app.api.dto.ApiResponse
import com.oriva.app.api.dto.ExecutionRecordRequest
import com.oriva.app.api.dto.UnlockRecordRequest
import com.oriva.app.api.dto.ViolationRecordRequest
import com.oriva.app.record.OrivaDatabase
import com.oriva.app.record.RecordStore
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * Verifies Android SyncClient cleanly drains pending execution/violation/unlock uploads
 * when the backend rejects a trashed/purged plan with 1003 NOT_FOUND instead of wedging the outbox.
 */
class HistoryTrashedPlanSyncTest {

    @Test
    fun pushPendingRecordsDrainsTrashedPlanHistoryWhenServerReturns1003NotFound() = runBlocking {
        val scope = "ns:test\n42"
        val pending = mutableListOf(
            PendingRecordEntity(
                id = 1L,
                type = "execution",
                planId = 77L,
                planDate = "2026-12-08",
                status = 1,
                clientId = "exec-77",
                scope = scope,
            ),
            PendingRecordEntity(
                id = 2L,
                type = "violation",
                planId = 77L,
                recordAt = "2026-12-08T09:05:00",
                appName = "Browser",
                packageName = "com.example.browser",
                clientId = "viol-77",
                scope = scope,
            ),
            PendingRecordEntity(
                id = 3L,
                type = "unlock",
                planId = 77L,
                unlockAt = "2026-12-08T09:10:00",
                method = "backup_password",
                clientId = "unlock-77",
                scope = scope,
            ),
        )
        val inTx = java.util.concurrent.atomic.AtomicBoolean(false)
        val sqliteDb = Proxy.newProxyInstance(
            androidx.sqlite.db.SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(androidx.sqlite.db.SupportSQLiteDatabase::class.java),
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
        } as androidx.sqlite.db.SupportSQLiteDatabase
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
            override fun createInvalidationTracker(): InvalidationTracker = InvalidationTracker(this, "pending_record")
            override fun clearAllTables() = Unit

            override fun pendingRecordDao() = object : PendingRecordDao {
                override fun updateSync(record: PendingRecordEntity) = Unit
                override fun insertSync(record: PendingRecordEntity) = Unit
                override fun allSync(scope: String) = pending.filter { it.scope == scope }
                override fun deleteSync(scope: String, ids: List<Long>) { pending.removeAll { it.scope == scope && it.id in ids } }
                override fun observeConfirmations(scope: String): Flow<List<PendingRecordEntity>> = emptyFlow()
                override suspend fun update(record: PendingRecordEntity) = Unit
                override suspend fun insert(record: PendingRecordEntity) { pending += record }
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
            override fun journalSnapshotDao() = Proxy.newProxyInstance(JournalSnapshotDao::class.java.classLoader, arrayOf(JournalSnapshotDao::class.java)) { _, _, _ -> emptyList<JournalSnapshotEntity>() } as JournalSnapshotDao
            override fun userPluginDao() = Proxy.newProxyInstance(UserPluginDao::class.java.classLoader, arrayOf(UserPluginDao::class.java)) { _, _, _ -> emptyList<UserPluginEntity>() } as UserPluginDao
            override fun pluginRecordDao() = Proxy.newProxyInstance(PluginRecordDao::class.java.classLoader, arrayOf(PluginRecordDao::class.java)) { _, _, _ -> emptyList<PluginRecordEntity>() } as PluginRecordDao
            override fun relocationNonceDao() = Proxy.newProxyInstance(RelocationNonceDao::class.java.classLoader, arrayOf(RelocationNonceDao::class.java)) { _, _, _ -> emptyList<String>() } as RelocationNonceDao
        }

        val calls = mutableListOf<String>()
        val api = Proxy.newProxyInstance(
            OrivaApi::class.java.classLoader,
            arrayOf(OrivaApi::class.java),
        ) { _, method, args ->
            calls += method.name
            when (method.name) {
                "reportExecution" -> {
                    assertEquals(77L, (args[0] as ExecutionRecordRequest).planId)
                    ApiResponse<Unit>(1003, "计划不存在", null)
                }
                "reportViolation" -> {
                    assertEquals(77L, (args[0] as ViolationRecordRequest).planId)
                    ApiResponse<Unit>(1003, "计划不存在", null)
                }
                "reportUnlock" -> {
                    assertEquals(77L, (args[0] as UnlockRecordRequest).planId)
                    ApiResponse<Unit>(1003, "计划不存在", null)
                }
                else -> error("Unexpected API call: ${method.name}")
            }
        } as OrivaApi

        val recordStore = RecordStore.forUnitTest(db, historyScope = { scope })
        val client = SyncClient(api, recordStore)
        client.pushPendingRecords()

        assertEquals(listOf("reportExecution", "reportViolation", "reportUnlock"), calls)
        assertTrue(recordStore.pending().isEmpty())
        assertTrue(
            "1003 NOT_FOUND on trashed plan history must drain cleanly without wedging outbox",
            pending.none { it.type in setOf("execution", "violation", "unlock") },
        )
    }
}
