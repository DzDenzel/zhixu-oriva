package com.oriva.app.record

import androidx.room.DatabaseConfiguration
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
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
import org.junit.Test
import java.lang.reflect.Proxy

class ActiveSchedulesLinkedToPlanTest {

    @Test
    fun activeSchedulesLinkedToPlanReturnsOnlyNonDeletedSchedulesInCurrentScope() = runBlocking {
        val currentScope = "ns:a\n10"
        val otherScope = "ns:b\n10"
        val rows = listOf(
            schedule(id = 1L, scope = currentScope, title = "晚自习", linkedPlanId = 42L, startDate = "2026-12-09", startTime = "19:00"),
            schedule(id = 2L, scope = currentScope, title = "晨读", linkedPlanId = 42L, startDate = "2026-12-09", startTime = "07:30"),
            schedule(id = 3L, scope = currentScope, title = "已删除关联日程", linkedPlanId = 42L, deletedAt = "2026-12-08T12:00:00Z"),
            schedule(id = 4L, scope = currentScope, title = "其他计划日程", linkedPlanId = 99L),
            schedule(id = 5L, scope = currentScope, title = "无关联日程", linkedPlanId = null),
            schedule(id = 6L, scope = otherScope, title = "其他作用域日程", linkedPlanId = 42L),
        )
        val pending = listOf(
            PendingRecordEntity(id = 10L, type = "plan_identity", planId = 42L, clientId = "plan-identity--7", payload = "-7", scope = currentScope),
        )

        val db = fakeDatabase(rows, pending)
        val store = RecordStore.forUnitTest(db, historyScope = { currentScope })

        val linked = store.activeSchedulesLinkedToPlan(42L)
        assertEquals(listOf(2L, 1L), linked.map { it.id })
        assertEquals(listOf("晨读", "晚自习"), linked.map { it.title })

        // Local alias ID (-7 -> 42) also resolves cleanly to the same active linked schedules.
        val linkedByLocalAlias = store.activeSchedulesLinkedToPlan(-7L)
        assertEquals(listOf(2L, 1L), linkedByLocalAlias.map { it.id })

        // Other scope sees only its own active schedules.
        val otherLinked = store.forScope(otherScope).activeSchedulesLinkedToPlan(42L)
        assertEquals(listOf(6L), otherLinked.map { it.id })
    }

    private fun schedule(
        id: Long,
        scope: String,
        title: String,
        linkedPlanId: Long?,
        deletedAt: String? = null,
        startDate: String = "2026-12-08",
        startTime: String? = "09:00",
    ) = ScheduleSnapshotEntity(
        id = id,
        userId = 10L,
        title = title,
        startDate = startDate,
        startTime = startTime,
        endDate = startDate,
        endTime = "10:00",
        allDay = startTime == null,
        location = null,
        note = null,
        remindAdvanceMin = null,
        repeatRule = null,
        linkedPlanId = linkedPlanId,
        linkedPlanDeleted = false,
        tzId = null,
        status = 1,
        version = 1L,
        scope = scope,
        deletedAt = deletedAt,
    )

    private fun fakeDatabase(
        schedules: List<ScheduleSnapshotEntity>,
        pending: List<PendingRecordEntity>,
    ): OrivaDatabase {
        val sqliteDb = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "inTransaction" -> false
                "isOpen" -> true
                else -> Unit
            }
        } as SupportSQLiteDatabase
        val openHelper = Proxy.newProxyInstance(
            SupportSQLiteOpenHelper::class.java.classLoader,
            arrayOf(SupportSQLiteOpenHelper::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getWritableDatabase", "getReadableDatabase" -> sqliteDb
                else -> Unit
            }
        } as SupportSQLiteOpenHelper

        return object : OrivaDatabase() {
            override val openHelper: SupportSQLiteOpenHelper get() = openHelper
            override val transactionExecutor: java.util.concurrent.Executor get() = java.util.concurrent.Executor { it.run() }
            override val queryExecutor: java.util.concurrent.Executor get() = java.util.concurrent.Executor { it.run() }
            override fun createOpenHelper(config: DatabaseConfiguration): SupportSQLiteOpenHelper = openHelper
            override fun createInvalidationTracker(): InvalidationTracker = InvalidationTracker(this, "schedule_snapshot")
            override fun clearAllTables() = Unit

            override fun scheduleSnapshotDao() = object : ScheduleSnapshotDao {
                override suspend fun replaceLinkedPlanId(scope: String, oldId: Long, newId: Long) = Unit
                override suspend fun upsertAll(items: List<ScheduleSnapshotEntity>) = Unit
                override suspend fun all(scope: String) = schedules.filter { it.scope == scope && it.deletedAt == null }
                override suspend fun allIncludingDeleted(scope: String) = schedules.filter { it.scope == scope }
                override suspend fun deleted(scope: String) = schedules.filter { it.scope == scope && it.deletedAt != null }
                override suspend fun byId(scope: String, id: Long) = schedules.firstOrNull { it.scope == scope && it.id == id && it.deletedAt == null }
                override suspend fun byLinkedPlan(scope: String, planId: Long) = schedules
                    .filter { it.scope == scope && it.linkedPlanId == planId && it.deletedAt == null }
                    .sortedWith(compareBy({ it.startDate }, { it.startTime ?: "" }, { it.id }))
                override suspend fun byIdIncludingDeleted(scope: String, id: Long) = schedules.firstOrNull { it.scope == scope && it.id == id }
                override suspend fun delete(scope: String, id: Long) = Unit
                override suspend fun markPlanDeleted(scope: String, planId: Long) = Unit
                override suspend fun replaceId(scope: String, localId: Long, serverId: Long) = Unit
            }

            override fun pendingRecordDao() = object : PendingRecordDao {
                override fun updateSync(record: PendingRecordEntity) = Unit
                override fun insertSync(record: PendingRecordEntity) = Unit
                override fun allSync(scope: String) = pending.filter { it.scope == scope }
                override fun deleteSync(scope: String, ids: List<Long>) = Unit
                override fun observeConfirmations(scope: String): Flow<List<PendingRecordEntity>> = emptyFlow()
                override suspend fun update(record: PendingRecordEntity) = Unit
                override suspend fun insert(record: PendingRecordEntity) = Unit
                override suspend fun countByClientId(scope: String, clientId: String) = pending.count { it.scope == scope && it.clientId == clientId }
                override suspend fun all(scope: String) = pending.filter { it.scope == scope }
                override suspend fun byClientId(scope: String, clientId: String) = pending.firstOrNull { it.scope == scope && it.clientId == clientId }
                override suspend fun byId(scope: String, id: Long) = pending.firstOrNull { it.scope == scope && it.id == id }
                override suspend fun delete(scope: String, ids: List<Long>) = Unit
                override suspend fun deleteByClientId(scope: String, clientId: String) = Unit
                override suspend fun replaceProtectedPlanId(scope: String, oldId: Long, newId: Long) = Unit
                override suspend fun behaviorDetails(scope: String) = emptyList<PendingRecordEntity>()
            }

            override fun planSnapshotDao() = Proxy.newProxyInstance(PlanSnapshotDao::class.java.classLoader, arrayOf(PlanSnapshotDao::class.java)) { _, _, _ -> emptyList<PlanSnapshotEntity>() } as PlanSnapshotDao
            override fun strategySnapshotDao() = Proxy.newProxyInstance(StrategySnapshotDao::class.java.classLoader, arrayOf(StrategySnapshotDao::class.java)) { _, _, _ -> emptyList<StrategySnapshotEntity>() } as StrategySnapshotDao
            override fun journalSnapshotDao() = Proxy.newProxyInstance(JournalSnapshotDao::class.java.classLoader, arrayOf(JournalSnapshotDao::class.java)) { _, _, _ -> emptyList<JournalSnapshotEntity>() } as JournalSnapshotDao
            override fun behaviorAggregateDao() = Proxy.newProxyInstance(BehaviorAggregateDao::class.java.classLoader, arrayOf(BehaviorAggregateDao::class.java)) { _, _, _ -> emptyList<BehaviorAggregateEntity>() } as BehaviorAggregateDao
            override fun executionHistoryDao() = Proxy.newProxyInstance(ExecutionHistoryDao::class.java.classLoader, arrayOf(ExecutionHistoryDao::class.java)) { _, _, _ -> emptyList<ExecutionHistoryEntity>() } as ExecutionHistoryDao
            override fun planTypeSnapshotDao() = Proxy.newProxyInstance(PlanTypeSnapshotDao::class.java.classLoader, arrayOf(PlanTypeSnapshotDao::class.java)) { _, _, _ -> emptyList<PlanTypeSnapshotEntity>() } as PlanTypeSnapshotDao
            override fun behaviorHistoryDao() = Proxy.newProxyInstance(BehaviorHistoryDao::class.java.classLoader, arrayOf(BehaviorHistoryDao::class.java)) { _, _, _ -> emptyList<BehaviorHistoryEntity>() } as BehaviorHistoryDao
            override fun userPluginDao() = Proxy.newProxyInstance(UserPluginDao::class.java.classLoader, arrayOf(UserPluginDao::class.java)) { _, _, _ -> emptyList<UserPluginEntity>() } as UserPluginDao
            override fun pluginRecordDao() = Proxy.newProxyInstance(PluginRecordDao::class.java.classLoader, arrayOf(PluginRecordDao::class.java)) { _, _, _ -> emptyList<PluginRecordEntity>() } as PluginRecordDao
            override fun relocationNonceDao() = Proxy.newProxyInstance(RelocationNonceDao::class.java.classLoader, arrayOf(RelocationNonceDao::class.java)) { _, _, _ -> emptyList<String>() } as RelocationNonceDao
        }
    }
}
