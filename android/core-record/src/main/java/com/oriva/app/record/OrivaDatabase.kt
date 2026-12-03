package com.oriva.app.record

import android.content.Context
import com.oriva.app.api.orivaPreferences
import kotlinx.coroutines.flow.first
import androidx.room.Database
import androidx.room.AutoMigration
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.InvalidationTracker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.oriva.app.record.dao.PendingRecordDao
import com.oriva.app.record.dao.BehaviorAggregateDao
import com.oriva.app.record.dao.PlanSnapshotDao
import com.oriva.app.record.dao.StrategySnapshotDao
import com.oriva.app.record.dao.ScheduleSnapshotDao
import com.oriva.app.record.entity.PendingRecordEntity
import com.oriva.app.record.entity.BehaviorAggregateEntity
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.app.record.entity.StrategySnapshotEntity
import com.oriva.app.record.entity.ScheduleSnapshotEntity

/**
 * 本地 Room 数据库：计划/策略快照 + 补传队列。
 */
@Database(
    entities = [
        PlanSnapshotEntity::class,
        StrategySnapshotEntity::class,
        PendingRecordEntity::class,
        ScheduleSnapshotEntity::class,
        BehaviorAggregateEntity::class,
        com.oriva.app.record.entity.ExecutionHistoryEntity::class,
        com.oriva.app.record.entity.RecordHistoryCursor::class,
        com.oriva.app.record.entity.ScopeMigrationIssue::class,
        com.oriva.app.record.entity.PlanTypeSnapshotEntity::class,
        com.oriva.app.record.entity.BehaviorHistoryEntity::class,
        com.oriva.app.record.entity.JournalSnapshotEntity::class,
        com.oriva.app.record.entity.UserPluginEntity::class,
        com.oriva.app.record.entity.PluginRecordEntity::class,
        com.oriva.app.record.entity.ConsumedRelocationNonceEntity::class,
    ],
    version = 16,
    autoMigrations = [
        AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4),
        AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6),
        AutoMigration(from = 6, to = 7),
        AutoMigration(from = 13, to = 14, spec = PluginSignerMigration::class),
        AutoMigration(from = 14, to = 15, spec = PluginCloudApprovalMigration::class),
        AutoMigration(from = 15, to = 16),
    ],
    exportSchema = true
)
abstract class OrivaDatabase : RoomDatabase() {

    /** One signal per committed invalidation batch, shared by every RecordStore of this database. */
    val localRevision: StateFlow<Long> by lazy {
        val revision = MutableStateFlow(0L)
        invalidationTracker.addObserver(object : InvalidationTracker.Observer(
            "plan_snapshot", "strategy_snapshot", "schedule_snapshot", "pending_record", "behavior_aggregate",
            "execution_history", "record_history_cursor", "plan_type_snapshot", "behavior_history", "journal_snapshot",
            "user_plugins", "plugin_records",
        ) {
            override fun onInvalidated(tables: Set<String>) {
                revision.update { it + 1 }
            }
        })
        revision.asStateFlow()
    }

    abstract fun planSnapshotDao(): PlanSnapshotDao
    abstract fun strategySnapshotDao(): StrategySnapshotDao
    abstract fun pendingRecordDao(): PendingRecordDao
    abstract fun scheduleSnapshotDao(): ScheduleSnapshotDao
    abstract fun behaviorAggregateDao(): BehaviorAggregateDao
    abstract fun executionHistoryDao(): com.oriva.app.record.dao.ExecutionHistoryDao
    abstract fun planTypeSnapshotDao(): com.oriva.app.record.dao.PlanTypeSnapshotDao
    abstract fun behaviorHistoryDao(): com.oriva.app.record.dao.BehaviorHistoryDao
    abstract fun journalSnapshotDao(): com.oriva.app.record.dao.JournalSnapshotDao
    abstract fun userPluginDao(): com.oriva.app.record.dao.UserPluginDao
    abstract fun pluginRecordDao(): com.oriva.app.record.dao.PluginRecordDao
    abstract fun relocationNonceDao(): com.oriva.app.record.dao.RelocationNonceDao

    /**
     * Atomically migrates legacy URL-keyed Room rows (`${oldUrl}\n${userId}`) to
     * instance-keyed rows (`instance:${instanceUuid}\n${userId}`) and records the consumed
     * relocation nonce inside a single SQLite `BEGIN IMMEDIATE` transaction.
     */
    fun migrateScopeAtomically(
        sourceScope: String?,
        destinationScope: String?,
        consumedNonce: String? = null,
        instanceId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val hasScopeMove = !sourceScope.isNullOrBlank() && !destinationScope.isNullOrBlank() && sourceScope != destinationScope
        val hasNonce = !consumedNonce.isNullOrBlank() && !instanceId.isNullOrBlank()
        if (!hasScopeMove && !hasNonce) return

        val db = openHelper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            if (hasNonce) {
                db.query("SELECT 1 FROM consumed_relocation_nonces WHERE nonce = ?", arrayOf(consumedNonce)).use { cursor ->
                    check(!cursor.moveToFirst()) { "迁移证明随机数已被消费" }
                }
                db.execSQL(
                    "INSERT INTO consumed_relocation_nonces (nonce, instanceId, consumedAtMs) VALUES (?, ?, ?)",
                    arrayOf(consumedNonce, instanceId, nowMs),
                )
            }
            if (hasScopeMove) {
                for (table in SCOPED_TABLES) {
                    db.execSQL("UPDATE OR IGNORE $table SET scope = ? WHERE scope = ?", arrayOf(destinationScope, sourceScope))
                    db.execSQL("DELETE FROM $table WHERE scope = ?", arrayOf(sourceScope))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        invalidationTracker.refreshVersionsAsync()
    }

    companion object {
        private val SCOPED_TABLES = listOf(
            "plan_snapshot",
            "strategy_snapshot",
            "pending_record",
            "schedule_snapshot",
            "behavior_aggregate",
            "execution_history",
            "record_history_cursor",
            "plan_type_snapshot",
            "behavior_history",
            "journal_snapshot",
            "user_plugins",
            "plugin_records",
        )
        // 保留既有计划、策略和待上传记录，仅追加可空的本地列。
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE strategy_snapshot ADD COLUMN strictMode INTEGER")
            }
        }

        @Volatile
        private var INSTANCE: OrivaDatabase? = null

        fun get(context: Context): OrivaDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: run {
                    com.oriva.app.api.LegacyStorageMigration.migrateIfNeeded(context)
                    Room.databaseBuilder(
                    context.applicationContext,
                    OrivaDatabase::class.java,
                    "oriva.db"
                ).addMigrations(MIGRATION_1_2, PlanTypeMigration, BehaviorHistoryMigration, ScheduleLocationMigration, JournalMigration, PluginSyncMigration, AccountScopeMigration(legacyInstance = {
                    val preferences = kotlinx.coroutines.runBlocking { context.orivaPreferences.data.first() }
                    preferences[com.oriva.app.api.TokenStore.legacyOwnerInstanceKey]
                        ?: preferences[androidx.datastore.preferences.core.stringPreferencesKey("auth_data_owner_instance")]
                        ?: com.oriva.app.api.TokenStore.state.value.dataOwnerInstance
                        ?: com.oriva.app.api.ConnectionConfig.legacyInstanceId
                }, cancelLegacyReminder = { ScheduleReminderScheduler(context).cancelLegacy(it) })).build().also { INSTANCE = it }
                }
            }
    }
}
