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
import com.oriva.app.api.dto.RhythmBehavior
import com.oriva.app.api.dto.SyncPlanItem
import com.oriva.app.api.dto.SyncStrategyItem
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
    version = 17,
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
     * Atomically migrates Room rows from [sourceScope] to [destinationScope] and records the
     * consumed relocation nonce inside a single SQLite `BEGIN IMMEDIATE` transaction.
     *
     * Colliding negative local IDs (`id < 0`) are deterministically remapped to fresh negative
     * IDs across all dependent tables/payloads before moving scope. Strict `UPDATE` without
     * `OR IGNORE` is used so any unexpected positive/key conflict aborts and rolls back cleanly.
     */
    fun migrateScopeAtomically(
        sourceScope: String?,
        destinationScope: String?,
        consumedNonce: String? = null,
        instanceId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        allowIdempotentNonce: Boolean = false,
    ) {
        val hasScopeMove = !sourceScope.isNullOrBlank() && !destinationScope.isNullOrBlank() && sourceScope != destinationScope
        val hasNonce = !consumedNonce.isNullOrBlank() && !instanceId.isNullOrBlank()
        if (!hasScopeMove && !hasNonce) return

        val db = openHelper.writableDatabase
        migrateScopeOnDatabase(
            db = db,
            sourceScope = sourceScope,
            destinationScope = destinationScope,
            consumedNonce = consumedNonce,
            instanceId = instanceId,
            nowMs = nowMs,
            allowIdempotentNonce = allowIdempotentNonce,
        )
        invalidationTracker.refreshVersionsAsync()
    }

    companion object {
        internal fun migrateScopeOnDatabase(
            db: SupportSQLiteDatabase,
            sourceScope: String?,
            destinationScope: String?,
            consumedNonce: String? = null,
            instanceId: String? = null,
            nowMs: Long = System.currentTimeMillis(),
            allowIdempotentNonce: Boolean = false,
        ) {
            val hasScopeMove = !sourceScope.isNullOrBlank() && !destinationScope.isNullOrBlank() && sourceScope != destinationScope
            val hasNonce = !consumedNonce.isNullOrBlank() && !instanceId.isNullOrBlank()
            if (!hasScopeMove && !hasNonce) return

            db.beginTransactionNonExclusive()
            try {
                if (hasNonce) {
                    db.query("SELECT instanceId FROM consumed_relocation_nonces WHERE nonce = ?", arrayOf(consumedNonce)).use { cursor ->
                        if (cursor.moveToFirst()) {
                            val existingInstance = cursor.getString(0)
                            check(allowIdempotentNonce && existingInstance == instanceId) { "迁移证明随机数已被消费" }
                        } else {
                            db.execSQL(
                                "INSERT INTO consumed_relocation_nonces (nonce, instanceId, consumedAtMs) VALUES (?, ?, ?)",
                                arrayOf(consumedNonce, instanceId, nowMs),
                            )
                        }
                    }
                }
                if (hasScopeMove) {
                    val src = sourceScope!!
                    val dst = destinationScope!!
                    remapCollidingNegativeIds(db, src, dst)
                    updateSyncConflictScopes(db, src, dst)
                    for (table in SCOPED_TABLES) {
                        db.execSQL("UPDATE $table SET scope = ? WHERE scope = ?", arrayOf(dst, src))
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        private class ScopeNegativeIds(
            val plans: MutableSet<Long> = mutableSetOf(),
            val strategies: MutableSet<Long> = mutableSetOf(),
            val schedules: MutableSet<Long> = mutableSetOf(),
            val journals: MutableSet<Long> = mutableSetOf(),
        ) {
            fun minOrZero(): Long {
                val all = listOfNotNull(
                    plans.minOrNull(),
                    strategies.minOrNull(),
                    schedules.minOrNull(),
                    journals.minOrNull(),
                )
                return all.minOrNull()?.coerceAtMost(0L) ?: 0L
            }
        }

        internal fun remapCollidingNegativeIds(
            db: SupportSQLiteDatabase,
            sourceScope: String,
            destinationScope: String,
        ) {
            val srcNeg = collectScopeNegativeIds(db, sourceScope)
            val dstNeg = collectScopeNegativeIds(db, destinationScope)

            val collidingPlans = srcNeg.plans.intersect(dstNeg.plans)
            val collidingStrategies = srcNeg.strategies.intersect(dstNeg.strategies)
            val collidingSchedules = srcNeg.schedules.intersect(dstNeg.schedules)
            val collidingJournals = srcNeg.journals.intersect(dstNeg.journals)

            if (collidingPlans.isEmpty() && collidingStrategies.isEmpty() && collidingSchedules.isEmpty() && collidingJournals.isEmpty()) return

            var nextNegId = minOf(
                minNegativeIdAcrossDatabase(db),
                srcNeg.minOrZero(),
                dstNeg.minOrZero(),
                0L,
            ) - 1L
            fun alloc(): Long = nextNegId--

            val planMap = collidingPlans.sorted().associateWith { alloc() }
            val strategyMap = collidingStrategies.sorted().associateWith { alloc() }
            val scheduleMap = collidingSchedules.sorted().associateWith { alloc() }
            val journalMap = collidingJournals.sorted().associateWith { alloc() }

            planMap.forEach { (oldId, newId) ->
                db.execSQL("UPDATE plan_snapshot SET id = ? WHERE scope = ? AND id = ?", arrayOf(newId, sourceScope, oldId))
                db.execSQL("UPDATE strategy_snapshot SET planId = ? WHERE scope = ? AND planId = ?", arrayOf(newId, sourceScope, oldId))
                db.execSQL("UPDATE schedule_snapshot SET linkedPlanId = ? WHERE scope = ? AND linkedPlanId = ?", arrayOf(newId, sourceScope, oldId))
                db.execSQL("UPDATE behavior_aggregate SET planId = ? WHERE scope = ? AND planId = ?", arrayOf(newId, sourceScope, oldId))
                db.execSQL("UPDATE execution_history SET planId = ? WHERE scope = ? AND planId = ?", arrayOf(newId, sourceScope, oldId))
            }
            strategyMap.forEach { (oldId, newId) ->
                db.execSQL("UPDATE strategy_snapshot SET id = ? WHERE scope = ? AND id = ?", arrayOf(newId, sourceScope, oldId))
            }
            scheduleMap.forEach { (oldId, newId) ->
                db.execSQL("UPDATE schedule_snapshot SET id = ? WHERE scope = ? AND id = ?", arrayOf(newId, sourceScope, oldId))
            }
            journalMap.forEach { (oldId, newId) ->
                db.execSQL("UPDATE journal_snapshot SET id = ? WHERE scope = ? AND id = ?", arrayOf(newId, sourceScope, oldId))
            }

            if (planMap.isNotEmpty()) {
                db.query(
                    "SELECT key, planId, payload FROM behavior_history WHERE scope = ? AND planId < 0",
                    arrayOf(sourceScope),
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val key = cursor.getString(0)
                        val oldPlanId = cursor.getLong(1)
                        val newPlanId = planMap[oldPlanId] ?: continue
                        val rawPayload = cursor.getString(2)
                        val updatedPayload = runCatching {
                            Json.encodeToString(Json.decodeFromString<RhythmBehavior>(rawPayload).copy(planId = newPlanId))
                        }.getOrDefault(rawPayload)
                        db.execSQL(
                            "UPDATE behavior_history SET planId = ?, payload = ? WHERE scope = ? AND key = ?",
                            arrayOf(newPlanId, updatedPayload, sourceScope, key),
                        )
                    }
                }
            }

            db.query(
                "SELECT id, type, planId, clientId, payload, localSnapshot FROM pending_record WHERE scope = ?",
                arrayOf(sourceScope),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val rowId = cursor.getLong(0)
                    val type = cursor.getString(1)
                    val planId = if (cursor.isNull(2)) null else cursor.getLong(2)
                    val clientId = cursor.getString(3)
                    val payload = if (cursor.isNull(4)) null else cursor.getString(4)
                    val localSnapshot = if (cursor.isNull(5)) null else cursor.getString(5)

                    var nextPlanId = planId
                    var nextClientId = clientId
                    var nextPayload = payload
                    var nextLocalSnapshot = localSnapshot

                    when (type) {
                        "plan_upsert" -> {
                            planId?.let { planMap[it] }?.let { nextPlanId = it }
                            payload?.let {
                                val parsed = Json.decodeFromString<SyncPlanItem>(it)
                                val remapped = parsed.id?.let { id -> planMap[id] }
                                if (remapped != null) nextPayload = Json.encodeToString(parsed.copy(id = remapped))
                            }
                        }
                        "strategy_upsert" -> {
                            planId?.let { planMap[it] }?.let { nextPlanId = it }
                            payload?.let {
                                val parsed = Json.decodeFromString<SyncStrategyItem>(it)
                                val remapped = planMap[parsed.planId]
                                if (remapped != null) nextPayload = Json.encodeToString(parsed.copy(planId = remapped))
                            }
                        }
                        "plan_delete" -> {
                            planId?.let { planMap[it] }?.let { nextPlanId = it }
                            payload?.toLongOrNull()?.let { planMap[it] }?.let { nextPayload = it.toString() }
                        }
                        SnapshotProtection.LOCAL_PLAN_CHANGE, "execution", "violation", "unlock", "plan_restoration" -> {
                            planId?.let { planMap[it] }?.let { nextPlanId = it }
                        }
                        "plan_identity" -> {
                            planId?.let { planMap[it] }?.let { nextPlanId = it }
                            payload?.toLongOrNull()?.let { planMap[it] }?.let { newNeg ->
                                nextPayload = newNeg.toString()
                                nextClientId = "plan-identity-$newNeg"
                            }
                        }
                        "schedule_restoration" -> {
                            planId?.let { scheduleMap[it] }?.let { nextPlanId = it }
                        }
                        "schedule_identity" -> {
                            planId?.let { scheduleMap[it] }?.let { nextPlanId = it }
                            payload?.toLongOrNull()?.let { scheduleMap[it] }?.let { newNeg ->
                                nextPayload = newNeg.toString()
                                nextClientId = "schedule-identity-$newNeg"
                            }
                        }
                        "journal_identity" -> {
                            planId?.let { journalMap[it] }?.let { nextPlanId = it }
                            payload?.toLongOrNull()?.let { journalMap[it] }?.let { newNeg ->
                                nextPayload = newNeg.toString()
                                nextClientId = "journal-identity-$newNeg"
                            }
                        }
                        "schedule_upsert" -> payload?.let {
                            val parsed = Json.decodeFromString<SchedulePendingUpsert>(it)
                            val newLocal = scheduleMap[parsed.localId] ?: parsed.localId
                            val newLinked = parsed.request.linkedPlanId?.let { lp -> planMap[lp] ?: lp }
                            if (newLocal != parsed.localId || newLinked != parsed.request.linkedPlanId) {
                                nextPayload = Json.encodeToString(
                                    parsed.copy(localId = newLocal, request = parsed.request.copy(linkedPlanId = newLinked))
                                )
                            }
                        }
                        "schedule_delete" -> payload?.toLongOrNull()?.let { scheduleMap[it] }?.let { nextPayload = it.toString() }
                        "journal_upsert" -> payload?.let {
                            val parsed = Json.decodeFromString<JournalPendingUpsert>(it)
                            val newLocal = journalMap[parsed.localId] ?: parsed.localId
                            if (newLocal != parsed.localId) {
                                nextPayload = Json.encodeToString(parsed.copy(localId = newLocal))
                            }
                        }
                        "journal_delete" -> payload?.toLongOrNull()?.let { journalMap[it] }?.let { nextPayload = it.toString() }
                        "journal_attempted" -> payload?.toLongOrNull()?.let { journalMap[it] }?.let { nextPayload = it.toString() }
                        "local_confirmation" -> payload?.let {
                            val kind = Json.decodeFromString<LocalConfirmation>(it).kind
                            val mappedId = when (kind) {
                                "plan", "strategy" -> planId?.let { old -> planMap[old] }
                                "schedule" -> planId?.let { old -> scheduleMap[old] }
                                "journal" -> planId?.let { old -> journalMap[old] }
                                else -> null
                            }
                            if (mappedId != null) {
                                nextPlanId = mappedId
                                nextClientId = "local-confirmation:$kind:$mappedId"
                            }
                        }
                        "sync_conflict" -> payload?.let {
                            val c = Json.decodeFromString<SyncConfirmation>(it)
                            val newConflictId = when (c.kind) {
                                "plan", "strategy" -> planMap[c.id] ?: c.id
                                "schedule" -> scheduleMap[c.id] ?: c.id
                                "journal" -> journalMap[c.id] ?: c.id
                                else -> c.id
                            }
                            val updatedLocalPlan = c.localPlan?.let { lp -> planMap[lp.id]?.let { nid -> lp.copy(id = nid) } ?: lp }
                            val updatedLocalStrategy = c.localStrategy?.let { ls ->
                                ls.copy(
                                    id = strategyMap[ls.id] ?: ls.id,
                                    planId = planMap[ls.planId] ?: ls.planId,
                                )
                            }
                            val updatedLocalSchedule = c.localSchedule?.let { lsc ->
                                lsc.copy(
                                    id = scheduleMap[lsc.id] ?: lsc.id,
                                    linkedPlanId = lsc.linkedPlanId?.let { lp -> planMap[lp] ?: lp },
                                )
                            }
                            val updatedLocalJournal = c.localJournal?.let { lj -> journalMap[lj.id]?.let { nid -> lj.copy(id = nid) } ?: lj }
                            val updated = c.copy(
                                id = newConflictId,
                                localPlan = updatedLocalPlan,
                                localStrategy = updatedLocalStrategy,
                                localSchedule = updatedLocalSchedule,
                                localJournal = updatedLocalJournal,
                            )
                            if (updated != c) {
                                nextPayload = Json.encodeToString(updated)
                                nextClientId = "conflict:${c.kind}:$newConflictId"
                            }
                        }
                    }

                    if (!localSnapshot.isNullOrBlank()) {
                        runCatching { Json.decodeFromString<DeletedSnapshot>(localSnapshot) }.getOrNull()?.let { snap ->
                            val updatedSnap = snap.copy(
                                plan = snap.plan?.let { p -> planMap[p.id]?.let { nid -> p.copy(id = nid) } ?: p },
                                strategy = snap.strategy?.let { st ->
                                    st.copy(
                                        id = strategyMap[st.id] ?: st.id,
                                        planId = planMap[st.planId] ?: st.planId,
                                    )
                                },
                                schedule = snap.schedule?.let { sc ->
                                    sc.copy(
                                        id = scheduleMap[sc.id] ?: sc.id,
                                        linkedPlanId = sc.linkedPlanId?.let { lp -> planMap[lp] ?: lp },
                                    )
                                },
                            )
                            if (updatedSnap != snap) {
                                nextLocalSnapshot = Json.encodeToString(updatedSnap)
                            }
                        }
                    }

                    if (nextPlanId != planId || nextClientId != clientId || nextPayload != payload || nextLocalSnapshot != localSnapshot) {
                        db.execSQL(
                            "UPDATE pending_record SET planId = ?, clientId = ?, payload = ?, localSnapshot = ? WHERE id = ?",
                            arrayOf(nextPlanId, nextClientId, nextPayload, nextLocalSnapshot, rowId),
                        )
                    }
                }
            }
        }

        internal fun updateSyncConflictScopes(
            db: SupportSQLiteDatabase,
            sourceScope: String,
            destinationScope: String,
        ) {
            db.query(
                "SELECT id, payload FROM pending_record WHERE scope = ? AND type = 'sync_conflict'",
                arrayOf(sourceScope),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val rowId = cursor.getLong(0)
                    val payload = if (cursor.isNull(1)) continue else cursor.getString(1)
                    val parsed = runCatching { Json.decodeFromString<SyncConfirmation>(payload) }.getOrNull() ?: continue
                    val updated = parsed.copy(scope = destinationScope)
                    db.execSQL(
                        "UPDATE pending_record SET payload = ? WHERE id = ?",
                        arrayOf(Json.encodeToString(updated), rowId),
                    )
                }
            }
        }

        private fun collectScopeNegativeIds(
            db: SupportSQLiteDatabase,
            scope: String,
        ): ScopeNegativeIds {
            val out = ScopeNegativeIds()
            db.query("SELECT id FROM plan_snapshot WHERE scope = ? AND id < 0", arrayOf(scope)).use { c ->
                while (c.moveToNext()) out.plans += c.getLong(0)
            }
            db.query("SELECT id, planId FROM strategy_snapshot WHERE scope = ? AND (id < 0 OR planId < 0)", arrayOf(scope)).use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val planId = c.getLong(1)
                    if (id < 0) out.strategies += id
                    if (planId < 0) out.plans += planId
                }
            }
            db.query("SELECT id, linkedPlanId FROM schedule_snapshot WHERE scope = ? AND (id < 0 OR linkedPlanId < 0)", arrayOf(scope)).use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    if (id < 0) out.schedules += id
                    if (!c.isNull(1)) {
                        val linked = c.getLong(1)
                        if (linked < 0) out.plans += linked
                    }
                }
            }
            db.query("SELECT id FROM journal_snapshot WHERE scope = ? AND id < 0", arrayOf(scope)).use { c ->
                while (c.moveToNext()) out.journals += c.getLong(0)
            }
            db.query("SELECT planId FROM behavior_aggregate WHERE scope = ? AND planId < 0", arrayOf(scope)).use { c ->
                while (c.moveToNext()) out.plans += c.getLong(0)
            }
            db.query("SELECT planId FROM execution_history WHERE scope = ? AND planId < 0", arrayOf(scope)).use { c ->
                while (c.moveToNext()) out.plans += c.getLong(0)
            }
            db.query("SELECT planId FROM behavior_history WHERE scope = ? AND planId < 0", arrayOf(scope)).use { c ->
                while (c.moveToNext()) out.plans += c.getLong(0)
            }
            collectPendingNegativeIds(db, scope, out)
            return out
        }

        private fun collectPendingNegativeIds(
            db: SupportSQLiteDatabase,
            scope: String?,
            out: ScopeNegativeIds,
        ) {
            val cursor = if (scope != null) {
                db.query("SELECT type, planId, payload, localSnapshot FROM pending_record WHERE scope = ?", arrayOf(scope))
            } else {
                db.query("SELECT type, planId, payload, localSnapshot FROM pending_record")
            }
            cursor.use { c ->
                while (c.moveToNext()) {
                    val type = c.getString(0)
                    val planId = if (c.isNull(1)) null else c.getLong(1)
                    val payload = if (c.isNull(2)) null else c.getString(2)
                    val localSnapshot = if (c.isNull(3)) null else c.getString(3)

                    when (type) {
                        "plan_upsert" -> {
                            planId?.takeIf { it < 0 }?.let { out.plans += it }
                            payload?.let {
                                runCatching { Json.decodeFromString<SyncPlanItem>(it) }.getOrNull()?.id?.takeIf { id -> id < 0 }?.let { out.plans += it }
                            }
                        }
                        "strategy_upsert" -> {
                            planId?.takeIf { it < 0 }?.let { out.plans += it }
                            payload?.let {
                                runCatching { Json.decodeFromString<SyncStrategyItem>(it) }.getOrNull()?.planId?.takeIf { id -> id < 0 }?.let { out.plans += it }
                            }
                        }
                        "plan_delete" -> {
                            planId?.takeIf { it < 0 }?.let { out.plans += it }
                            payload?.toLongOrNull()?.takeIf { it < 0 }?.let { out.plans += it }
                        }
                        SnapshotProtection.LOCAL_PLAN_CHANGE, "execution", "violation", "unlock", "plan_restoration" -> {
                            planId?.takeIf { it < 0 }?.let { out.plans += it }
                        }
                        "plan_identity" -> {
                            planId?.takeIf { it < 0 }?.let { out.plans += it }
                            payload?.toLongOrNull()?.takeIf { it < 0 }?.let { out.plans += it }
                        }
                        "schedule_restoration" -> {
                            planId?.takeIf { it < 0 }?.let { out.schedules += it }
                        }
                        "schedule_identity" -> {
                            planId?.takeIf { it < 0 }?.let { out.schedules += it }
                            payload?.toLongOrNull()?.takeIf { it < 0 }?.let { out.schedules += it }
                        }
                        "journal_identity" -> {
                            planId?.takeIf { it < 0 }?.let { out.journals += it }
                            payload?.toLongOrNull()?.takeIf { it < 0 }?.let { out.journals += it }
                        }
                        "schedule_upsert" -> payload?.let {
                            runCatching { Json.decodeFromString<SchedulePendingUpsert>(it) }.getOrNull()?.let { parsed ->
                                if (parsed.localId < 0) out.schedules += parsed.localId
                                parsed.request.linkedPlanId?.takeIf { lp -> lp < 0 }?.let { out.plans += it }
                            }
                        }
                        "schedule_delete" -> payload?.toLongOrNull()?.takeIf { it < 0 }?.let { out.schedules += it }
                        "journal_upsert" -> payload?.let {
                            runCatching { Json.decodeFromString<JournalPendingUpsert>(it) }.getOrNull()?.localId?.takeIf { it < 0 }?.let { out.journals += it }
                        }
                        "journal_delete" -> payload?.toLongOrNull()?.takeIf { it < 0 }?.let { out.journals += it }
                        "journal_attempted" -> payload?.toLongOrNull()?.takeIf { it < 0 }?.let { out.journals += it }
                        "local_confirmation" -> payload?.let {
                            val kind = runCatching { Json.decodeFromString<LocalConfirmation>(it).kind }.getOrNull()
                            val negId = planId?.takeIf { v -> v < 0 }
                            if (negId != null) {
                                when (kind) {
                                    "plan", "strategy" -> out.plans += negId
                                    "schedule" -> out.schedules += negId
                                    "journal" -> out.journals += negId
                                }
                            }
                        }
                        "sync_conflict" -> payload?.let {
                            runCatching { Json.decodeFromString<SyncConfirmation>(it) }.getOrNull()?.let { conf ->
                                if (conf.id < 0) {
                                    when (conf.kind) {
                                        "plan", "strategy" -> out.plans += conf.id
                                        "schedule" -> out.schedules += conf.id
                                        "journal" -> out.journals += conf.id
                                    }
                                }
                                conf.localPlan?.id?.takeIf { id -> id < 0 }?.let { out.plans += it }
                                conf.localStrategy?.let { st ->
                                    if (st.id < 0) out.strategies += st.id
                                    if (st.planId < 0) out.plans += st.planId
                                }
                                conf.localSchedule?.let { sc ->
                                    if (sc.id < 0) out.schedules += sc.id
                                    sc.linkedPlanId?.takeIf { lp -> lp < 0 }?.let { out.plans += it }
                                }
                                conf.localJournal?.id?.takeIf { id -> id < 0 }?.let { out.journals += it }
                            }
                        }
                    }

                    if (!localSnapshot.isNullOrBlank()) {
                        runCatching { Json.decodeFromString<DeletedSnapshot>(localSnapshot) }.getOrNull()?.let { snap ->
                            snap.plan?.id?.takeIf { it < 0 }?.let { out.plans += it }
                            snap.strategy?.let { st ->
                                if (st.id < 0) out.strategies += st.id
                                if (st.planId < 0) out.plans += st.planId
                            }
                            snap.schedule?.let { sc ->
                                if (sc.id < 0) out.schedules += sc.id
                                sc.linkedPlanId?.takeIf { lp -> lp < 0 }?.let { out.plans += it }
                            }
                        }
                    }
                }
            }
        }

        private fun minNegativeIdAcrossDatabase(db: SupportSQLiteDatabase): Long {
            val sqlMin = db.query(
                """
                SELECT MIN(v) FROM (
                    SELECT id AS v FROM plan_snapshot WHERE id < 0
                    UNION ALL SELECT id AS v FROM strategy_snapshot WHERE id < 0
                    UNION ALL SELECT id AS v FROM schedule_snapshot WHERE id < 0
                    UNION ALL SELECT id AS v FROM journal_snapshot WHERE id < 0
                    UNION ALL SELECT planId AS v FROM pending_record WHERE planId < 0
                )
                """.trimIndent()
            ).use { cursor ->
                if (!cursor.moveToFirst() || cursor.isNull(0)) 0L else cursor.getLong(0).coerceAtMost(0L)
            }
            val pendingNeg = ScopeNegativeIds()
            collectPendingNegativeIds(db, scope = null, out = pendingNeg)
            return minOf(sqlMin, pendingNeg.minOrZero(), 0L)
        }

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
                }, cancelLegacyReminder = { ScheduleReminderScheduler(context).cancelLegacy(it) }), RecycleBinMigration).build().also { INSTANCE = it }
                }
            }
    }
}
