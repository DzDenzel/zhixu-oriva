package com.oriva.app.record

import android.database.Cursor
import androidx.room.DatabaseConfiguration
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.oriva.app.api.dto.RhythmBehavior
import com.oriva.app.api.dto.ScheduleUpsertRequest
import com.oriva.app.api.dto.SyncJournalItem
import com.oriva.app.api.dto.SyncPlanItem
import com.oriva.app.api.dto.SyncStrategyItem
import com.oriva.app.record.dao.*
import com.oriva.app.record.entity.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class MigrateScopeConflictTest {

    private data class PlanRow(var scope: String, var id: Long, val name: String)
    private data class StrategyRow(var scope: String, var id: Long, var planId: Long)
    private data class ScheduleRow(var scope: String, var id: Long, var linkedPlanId: Long?)
    private data class JournalRow(var scope: String, var id: Long, val content: String)
    private data class AggregateRow(var scope: String, var planId: Long, val pkg: String, val src: String, val duration: Long)
    private data class HistoryRow(var scope: String, val key: String, var planId: Long)
    private data class BehaviorHistoryRow(var scope: String, val key: String, var planId: Long, var payload: String)
    private data class PendingRow(
        var scope: String,
        val id: Long,
        val type: String,
        var planId: Long?,
        var clientId: String,
        var payload: String?,
        var localSnapshot: String? = null,
    )
    private data class TypeRow(var scope: String, val typeKey: String)
    private data class CursorRow(var scope: String)
    private data class UserPluginRow(var scope: String, val pluginId: String)
    private data class PluginRecordRow(var scope: String, val pluginId: String, val recordKey: String)
    private data class NonceRow(val nonce: String, val instanceId: String, val at: Long)

    private class FakeDbState {
        var plans = mutableListOf<PlanRow>()
        var strategies = mutableListOf<StrategyRow>()
        var schedules = mutableListOf<ScheduleRow>()
        var journals = mutableListOf<JournalRow>()
        var aggregates = mutableListOf<AggregateRow>()
        var histories = mutableListOf<HistoryRow>()
        var behaviorHistories = mutableListOf<BehaviorHistoryRow>()
        var pending = mutableListOf<PendingRow>()
        var types = mutableListOf<TypeRow>()
        var cursors = mutableListOf<CursorRow>()
        var userPlugins = mutableListOf<UserPluginRow>()
        var pluginRecords = mutableListOf<PluginRecordRow>()
        var nonces = mutableListOf<NonceRow>()
        val executedSql = mutableListOf<String>()

        fun copyFrom(other: FakeDbState) {
            plans = other.plans.map { it.copy() }.toMutableList()
            strategies = other.strategies.map { it.copy() }.toMutableList()
            schedules = other.schedules.map { it.copy() }.toMutableList()
            journals = other.journals.map { it.copy() }.toMutableList()
            aggregates = other.aggregates.map { it.copy() }.toMutableList()
            histories = other.histories.map { it.copy() }.toMutableList()
            behaviorHistories = other.behaviorHistories.map { it.copy() }.toMutableList()
            pending = other.pending.map { it.copy() }.toMutableList()
            types = other.types.map { it.copy() }.toMutableList()
            cursors = other.cursors.map { it.copy() }.toMutableList()
            userPlugins = other.userPlugins.map { it.copy() }.toMutableList()
            pluginRecords = other.pluginRecords.map { it.copy() }.toMutableList()
            nonces = other.nonces.map { it.copy() }.toMutableList()
        }

        fun snapshot(): FakeDbState = FakeDbState().also { it.copyFrom(this) }
    }

    private fun cursorFor(rows: List<List<Any?>>): Cursor {
        var idx = -1
        return Proxy.newProxyInstance(
            Cursor::class.java.classLoader,
            arrayOf(Cursor::class.java),
        ) { _, method, args ->
            when (method.name) {
                "moveToFirst" -> { idx = 0; rows.isNotEmpty() }
                "moveToNext" -> { idx++; idx < rows.size }
                "isNull" -> rows[idx][(args[0] as Int)] == null
                "getString" -> rows[idx][(args[0] as Int)] as? String
                "getLong" -> (rows[idx][(args[0] as Int)] as Number).toLong()
                "close" -> Unit
                else -> error("Unexpected Cursor call: ${method.name}")
            }
        } as Cursor
    }

    private fun FakeDbState.asSupportDb(): SupportSQLiteDatabase {
        var txBackup: FakeDbState? = null
        var txSuccessful = false

        fun execUpdateScope(table: String, dst: String, src: String) {
            when (table) {
                "plan_snapshot" -> plans.filter { it.scope == src }.forEach { r ->
                    check(plans.none { it.scope == dst && it.id == r.id }) { "UNIQUE constraint failed: plan_snapshot ($dst, ${r.id})" }
                    r.scope = dst
                }
                "strategy_snapshot" -> strategies.filter { it.scope == src }.forEach { r ->
                    check(strategies.none { it.scope == dst && it.id == r.id }) { "UNIQUE constraint failed: strategy_snapshot ($dst, ${r.id})" }
                    r.scope = dst
                }
                "pending_record" -> pending.filter { it.scope == src }.forEach { it.scope = dst }
                "schedule_snapshot" -> schedules.filter { it.scope == src }.forEach { r ->
                    check(schedules.none { it.scope == dst && it.id == r.id }) { "UNIQUE constraint failed: schedule_snapshot" }
                    r.scope = dst
                }
                "behavior_aggregate" -> aggregates.filter { it.scope == src }.forEach { r ->
                    check(aggregates.none { it.scope == dst && it.planId == r.planId && it.pkg == r.pkg && it.src == r.src }) { "UNIQUE constraint failed: behavior_aggregate" }
                    r.scope = dst
                }
                "execution_history" -> histories.filter { it.scope == src }.forEach { r ->
                    check(histories.none { it.scope == dst && it.key == r.key }) { "UNIQUE constraint failed: execution_history" }
                    r.scope = dst
                }
                "record_history_cursor" -> cursors.filter { it.scope == src }.forEach { r ->
                    check(cursors.none { it.scope == dst }) { "UNIQUE constraint failed: record_history_cursor" }
                    r.scope = dst
                }
                "plan_type_snapshot" -> types.filter { it.scope == src }.forEach { r ->
                    check(types.none { it.scope == dst && it.typeKey == r.typeKey }) { "UNIQUE constraint failed: plan_type_snapshot" }
                    r.scope = dst
                }
                "behavior_history" -> behaviorHistories.filter { it.scope == src }.forEach { r ->
                    check(behaviorHistories.none { it.scope == dst && it.key == r.key }) { "UNIQUE constraint failed: behavior_history" }
                    r.scope = dst
                }
                "journal_snapshot" -> journals.filter { it.scope == src }.forEach { r ->
                    check(journals.none { it.scope == dst && it.id == r.id }) { "UNIQUE constraint failed: journal_snapshot" }
                    r.scope = dst
                }
                "user_plugins" -> userPlugins.filter { it.scope == src }.forEach { r ->
                    check(userPlugins.none { it.scope == dst && it.pluginId == r.pluginId }) { "UNIQUE constraint failed: user_plugins" }
                    r.scope = dst
                }
                "plugin_records" -> pluginRecords.filter { it.scope == src }.forEach { r ->
                    check(pluginRecords.none { it.scope == dst && it.pluginId == r.pluginId && it.recordKey == r.recordKey }) { "UNIQUE constraint failed: plugin_records" }
                    r.scope = dst
                }
            }
        }

        return Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            when (method.name) {
                "beginTransactionNonExclusive", "beginTransaction" -> {
                    txBackup = snapshot()
                    txSuccessful = false
                    Unit
                }
                "setTransactionSuccessful" -> { txSuccessful = true; Unit }
                "endTransaction" -> {
                    if (!txSuccessful && txBackup != null) copyFrom(txBackup!!)
                    txBackup = null
                    Unit
                }
                "query" -> {
                    val sql = (args[0] as String).trim()
                    val bind = if (args.size > 1 && args[1] != null) args[1] as Array<out Any?> else emptyArray()
                    when {
                        sql.startsWith("SELECT instanceId FROM consumed_relocation_nonces") -> {
                            val nonce = bind[0] as String
                            cursorFor(nonces.filter { it.nonce == nonce }.map { listOf(it.instanceId) })
                        }
                        sql.startsWith("SELECT MIN(v) FROM") -> {
                            val mins = listOfNotNull(
                                plans.filter { it.id < 0 }.minOfOrNull { it.id },
                                strategies.filter { it.id < 0 }.minOfOrNull { it.id },
                                schedules.filter { it.id < 0 }.minOfOrNull { it.id },
                                journals.filter { it.id < 0 }.minOfOrNull { it.id },
                                pending.mapNotNull { it.planId }.filter { it < 0 }.minOrNull(),
                            )
                            cursorFor(listOf(listOf(mins.minOrNull())))
                        }
                        sql == "SELECT id FROM plan_snapshot WHERE scope = ? AND id < 0" -> {
                            cursorFor(plans.filter { it.scope == bind[0] && it.id < 0 }.map { listOf(it.id) })
                        }
                        sql == "SELECT id, planId FROM strategy_snapshot WHERE scope = ? AND (id < 0 OR planId < 0)" -> {
                            cursorFor(strategies.filter { it.scope == bind[0] && (it.id < 0 || it.planId < 0) }.map { listOf(it.id, it.planId) })
                        }
                        sql == "SELECT id, linkedPlanId FROM schedule_snapshot WHERE scope = ? AND (id < 0 OR linkedPlanId < 0)" -> {
                            cursorFor(schedules.filter { it.scope == bind[0] && (it.id < 0 || (it.linkedPlanId ?: 0L) < 0) }.map { listOf(it.id, it.linkedPlanId) })
                        }
                        sql == "SELECT id FROM journal_snapshot WHERE scope = ? AND id < 0" -> {
                            cursorFor(journals.filter { it.scope == bind[0] && it.id < 0 }.map { listOf(it.id) })
                        }
                        sql == "SELECT planId FROM behavior_aggregate WHERE scope = ? AND planId < 0" -> {
                            cursorFor(aggregates.filter { it.scope == bind[0] && it.planId < 0 }.map { listOf(it.planId) })
                        }
                        sql == "SELECT planId FROM execution_history WHERE scope = ? AND planId < 0" -> {
                            cursorFor(histories.filter { it.scope == bind[0] && it.planId < 0 }.map { listOf(it.planId) })
                        }
                        sql == "SELECT planId FROM behavior_history WHERE scope = ? AND planId < 0" -> {
                            cursorFor(behaviorHistories.filter { it.scope == bind[0] && it.planId < 0 }.map { listOf(it.planId) })
                        }
                        sql == "SELECT type, planId, payload, localSnapshot FROM pending_record WHERE scope = ?" -> {
                            cursorFor(pending.filter { it.scope == bind[0] }.map { listOf(it.type, it.planId, it.payload, it.localSnapshot) })
                        }
                        sql == "SELECT type, planId, payload, localSnapshot FROM pending_record" -> {
                            cursorFor(pending.map { listOf(it.type, it.planId, it.payload, it.localSnapshot) })
                        }
                        sql.startsWith("SELECT key, planId, payload FROM behavior_history") -> {
                            val src = bind[0] as String
                            cursorFor(behaviorHistories.filter { it.scope == src && it.planId < 0 }.map { listOf(it.key, it.planId, it.payload) })
                        }
                        sql == "SELECT id, type, planId, clientId, payload, localSnapshot FROM pending_record WHERE scope = ?" -> {
                            val src = bind[0] as String
                            cursorFor(pending.filter { it.scope == src }.map { listOf(it.id, it.type, it.planId, it.clientId, it.payload, it.localSnapshot) })
                        }
                        sql.startsWith("SELECT id, payload FROM pending_record WHERE scope = ? AND type = 'sync_conflict'") -> {
                            val src = bind[0] as String
                            cursorFor(pending.filter { it.scope == src && it.type == "sync_conflict" }.map { listOf(it.id, it.payload) })
                        }
                        else -> error("Unexpected query: $sql")
                    }
                }
                "execSQL" -> {
                    val sql = (args[0] as String).trim()
                    val bind = if (args.size > 1 && args[1] != null) args[1] as Array<out Any?> else emptyArray()
                    executedSql += sql
                    assertFalse("Must never use UPDATE OR IGNORE: $sql", sql.contains("OR IGNORE", ignoreCase = true))
                    assertFalse("Must never silently DELETE rows: $sql", sql.startsWith("DELETE ", ignoreCase = true))
                    when {
                        sql.startsWith("INSERT INTO consumed_relocation_nonces") -> {
                            nonces += NonceRow(bind[0] as String, bind[1] as String, (bind[2] as Number).toLong())
                        }
                        sql == "UPDATE plan_snapshot SET id = ? WHERE scope = ? AND id = ?" -> {
                            plans.filter { it.scope == bind[1] && it.id == (bind[2] as Number).toLong() }.forEach { it.id = (bind[0] as Number).toLong() }
                        }
                        sql == "UPDATE strategy_snapshot SET planId = ? WHERE scope = ? AND planId = ?" -> {
                            strategies.filter { it.scope == bind[1] && it.planId == (bind[2] as Number).toLong() }.forEach { it.planId = (bind[0] as Number).toLong() }
                        }
                        sql == "UPDATE schedule_snapshot SET linkedPlanId = ? WHERE scope = ? AND linkedPlanId = ?" -> {
                            schedules.filter { it.scope == bind[1] && it.linkedPlanId == (bind[2] as Number).toLong() }.forEach { it.linkedPlanId = (bind[0] as Number).toLong() }
                        }
                        sql == "UPDATE behavior_aggregate SET planId = ? WHERE scope = ? AND planId = ?" -> {
                            aggregates.filter { it.scope == bind[1] && it.planId == (bind[2] as Number).toLong() }.forEach { it.planId = (bind[0] as Number).toLong() }
                        }
                        sql == "UPDATE execution_history SET planId = ? WHERE scope = ? AND planId = ?" -> {
                            histories.filter { it.scope == bind[1] && it.planId == (bind[2] as Number).toLong() }.forEach { it.planId = (bind[0] as Number).toLong() }
                        }
                        sql == "UPDATE strategy_snapshot SET id = ? WHERE scope = ? AND id = ?" -> {
                            strategies.filter { it.scope == bind[1] && it.id == (bind[2] as Number).toLong() }.forEach { it.id = (bind[0] as Number).toLong() }
                        }
                        sql == "UPDATE schedule_snapshot SET id = ? WHERE scope = ? AND id = ?" -> {
                            schedules.filter { it.scope == bind[1] && it.id == (bind[2] as Number).toLong() }.forEach { it.id = (bind[0] as Number).toLong() }
                        }
                        sql == "UPDATE journal_snapshot SET id = ? WHERE scope = ? AND id = ?" -> {
                            journals.filter { it.scope == bind[1] && it.id == (bind[2] as Number).toLong() }.forEach { it.id = (bind[0] as Number).toLong() }
                        }
                        sql == "UPDATE behavior_history SET planId = ?, payload = ? WHERE scope = ? AND key = ?" -> {
                            behaviorHistories.filter { it.scope == bind[2] && it.key == bind[3] }.forEach {
                                it.planId = (bind[0] as Number).toLong()
                                it.payload = bind[1] as String
                            }
                        }
                        sql == "UPDATE pending_record SET planId = ?, clientId = ?, payload = ?, localSnapshot = ? WHERE id = ?" -> {
                            pending.filter { it.id == (bind[4] as Number).toLong() }.forEach {
                                it.planId = (bind[0] as Number?)?.toLong()
                                it.clientId = bind[1] as String
                                it.payload = bind[2] as String?
                                it.localSnapshot = bind[3] as String?
                            }
                        }
                        sql == "UPDATE pending_record SET payload = ? WHERE id = ?" -> {
                            pending.filter { it.id == (bind[1] as Number).toLong() }.forEach {
                                it.payload = bind[0] as String?
                            }
                        }
                        sql.startsWith("UPDATE ") && sql.endsWith(" SET scope = ? WHERE scope = ?") -> {
                            val table = sql.removePrefix("UPDATE ").substringBefore(" SET scope = ?")
                            execUpdateScope(table, bind[0] as String, bind[1] as String)
                        }
                        sql.startsWith("UPDATE ") && sql.endsWith(" SET scope=?,userId=? WHERE scope=?") -> {
                            val table = sql.removePrefix("UPDATE ").substringBefore(" SET scope=?,userId=?")
                            execUpdateScope(table, bind[0] as String, bind[2] as String)
                        }
                        sql.startsWith("UPDATE ") && sql.endsWith(" SET scope=? WHERE scope=?") -> {
                            val table = sql.removePrefix("UPDATE ").substringBefore(" SET scope=?")
                            execUpdateScope(table, bind[0] as String, bind[1] as String)
                        }
                        else -> error("Unexpected execSQL: $sql")
                    }
                    Unit
                }
                else -> error("Unexpected SupportSQLiteDatabase call: ${method.name}")
            }
        } as SupportSQLiteDatabase
    }

    @Test
    fun negativeLocalIdCollisionsAreRemappedAcrossAllTablesAndPayloadsWithoutDataLoss() {
        val state = FakeDbState().apply {
            plans += PlanRow("src", -1L, "Source Plan")
            plans += PlanRow("dst", -1L, "Dest Plan")
            strategies += StrategyRow("src", -1L, -1L)
            strategies += StrategyRow("dst", -1L, -1L)
            schedules += ScheduleRow("src", -1L, -1L)
            schedules += ScheduleRow("dst", -1L, -1L)
            journals += JournalRow("src", -1L, "Source Journal")
            journals += JournalRow("dst", -1L, "Dest Journal")
            aggregates += AggregateRow("src", -1L, "com.example", "ACCESSIBILITY", 5000L)
            histories += HistoryRow("src", "exec-1", -1L)
            behaviorHistories += BehaviorHistoryRow(
                scope = "src",
                key = "bh-1",
                planId = -1L,
                payload = Json.encodeToString(RhythmBehavior(clientId = "c1", planId = -1L)),
            )
            pending += PendingRow(
                scope = "src",
                id = 1L,
                type = "plan_upsert",
                planId = -1L,
                clientId = "plan-1",
                payload = Json.encodeToString(SyncPlanItem(id = -1L, name = "Source Plan", type = "学习", clientId = "m1")),
            )
            pending += PendingRow(
                scope = "src",
                id = 2L,
                type = "strategy_upsert",
                planId = -1L,
                clientId = "strat-1",
                payload = Json.encodeToString(SyncStrategyItem(planId = -1L, blacklistApps = "[]", autoDnd = false)),
            )
            pending += PendingRow(
                scope = "src",
                id = 3L,
                type = "schedule_upsert",
                planId = null,
                clientId = "sched-1",
                payload = Json.encodeToString(SchedulePendingUpsert(-1L, null, ScheduleUpsertRequest(title = "S", startDate = "2026-12-04", endDate = "2026-12-04", linkedPlanId = -1L, clientId = "sched-1"))),
            )
            pending += PendingRow(
                scope = "src",
                id = 4L,
                type = "journal_upsert",
                planId = null,
                clientId = "jour-1",
                payload = Json.encodeToString(JournalPendingUpsert(-1L, null, SyncJournalItem(entryDate = "2026-12-04", content = "Source Journal", clientId = "jour-1"))),
            )
            pending += PendingRow(
                scope = "src",
                id = 5L,
                type = "sync_conflict",
                planId = null,
                clientId = "conflict:plan:-1",
                payload = Json.encodeToString(SyncConfirmation(kind = "plan", id = -1L, scope = "src")),
            )
        }

        val db = state.asSupportDb()
        OrivaDatabase.migrateScopeOnDatabase(
            db = db,
            sourceScope = "src",
            destinationScope = "dst",
            consumedNonce = "nonce-ok",
            instanceId = "inst-1",
            nowMs = 1000L,
        )

        assertEquals(2, state.plans.count { it.scope == "dst" })
        assertTrue(state.plans.any { it.scope == "dst" && it.id == -1L && it.name == "Dest Plan" })
        val remappedPlanId = state.plans.first { it.scope == "dst" && it.name == "Source Plan" }.id
        assertTrue(remappedPlanId < -1L)
        assertEquals(remappedPlanId, state.strategies.first { it.scope == "dst" && it.id < -1L }.planId)
        assertEquals(remappedPlanId, state.schedules.first { it.scope == "dst" && it.id < -1L }.linkedPlanId)
        assertEquals(remappedPlanId, state.aggregates.single().planId)
        assertEquals(remappedPlanId, state.histories.single().planId)
        assertEquals(remappedPlanId, Json.decodeFromString<RhythmBehavior>(state.behaviorHistories.single().payload).planId)

        val conflict = Json.decodeFromString<SyncConfirmation>(state.pending.first { it.type == "sync_conflict" }.payload!!)
        assertEquals("dst", conflict.scope)
        assertEquals(remappedPlanId, conflict.id)
        assertEquals("conflict:plan:$remappedPlanId", state.pending.first { it.type == "sync_conflict" }.clientId)
        assertEquals(1, state.nonces.size)

        val replayFailed = runCatching {
            OrivaDatabase.migrateScopeOnDatabase(db, null, null, "nonce-ok", "inst-1", 1001L, allowIdempotentNonce = false)
        }.isFailure
        assertTrue(replayFailed)

        OrivaDatabase.migrateScopeOnDatabase(db, null, null, "nonce-ok", "inst-1", 1002L, allowIdempotentNonce = true)
    }

    @Test
    fun tombstoneOnlyNegativeIdsAndLocalSnapshotScheduleAreRemappedWithoutCollisions() {
        val deletedSchedule = ScheduleSnapshotEntity(
            id = -7L,
            userId = 1L,
            title = "Deleted Schedule",
            startDate = "2026-12-06",
            startTime = null,
            endDate = "2026-12-06",
            endTime = null,
            allDay = true,
            location = null,
            note = null,
            remindAdvanceMin = null,
            repeatRule = null,
            linkedPlanId = -8L,
            tzId = "Asia/Shanghai",
            status = 1,
            version = 0L,
            scope = "src",
        )
        val deletedPlan = PlanSnapshotEntity(
            id = -8L,
            userId = 1L,
            name = "Deleted Plan",
            type = "学习",
            startTime = null,
            endTime = null,
            repeatRule = null,
            color = null,
            icon = null,
            remindAdvanceMin = null,
            remindMethods = null,
            status = 1,
            version = 0L,
            scope = "src",
        )
        val deletedStrategy = StrategySnapshotEntity(
            id = -9L,
            planId = -8L,
            blacklistApps = null,
            whitelistApps = null,
            autoDnd = false,
            notifySilence = false,
            version = 0L,
            scope = "src",
        )

        val state = FakeDbState().apply {
            // Destination has live or tombstone -7, -8, -9
            schedules += ScheduleRow("dst", -7L, -8L)
            plans += PlanRow("dst", -8L, "Dst Existing Plan")
            pending += PendingRow(
                scope = "dst",
                id = 10L,
                type = "plan_delete",
                planId = -8L,
                clientId = "dst-plan-del",
                payload = "-8",
                localSnapshot = Json.encodeToString(deletedStrategy.let { DeletedSnapshot(strategy = it.copy(scope = "dst")) }),
            )

            // Source has ONLY tombstones with -7 (schedule_delete + localSnapshot) and -8 (plan_delete + localSnapshot)
            pending += PendingRow(
                scope = "src",
                id = 1L,
                type = "schedule_delete",
                planId = null,
                clientId = "src-sched-del",
                payload = "-7",
                localSnapshot = Json.encodeToString(DeletedSnapshot(schedule = deletedSchedule)),
            )
            pending += PendingRow(
                scope = "src",
                id = 2L,
                type = "plan_delete",
                planId = -8L,
                clientId = "src-plan-del",
                payload = "-8",
                localSnapshot = Json.encodeToString(DeletedSnapshot(plan = deletedPlan, strategy = deletedStrategy)),
            )
        }

        val db = state.asSupportDb()
        OrivaDatabase.migrateScopeOnDatabase(db, sourceScope = "src", destinationScope = "dst")

        val migratedSchedTombstone = state.pending.first { it.clientId == "src-sched-del" }
        val newSchedId = migratedSchedTombstone.payload!!.toLong()
        assertTrue(newSchedId < -9L)
        val migratedSchedSnap = Json.decodeFromString<DeletedSnapshot>(migratedSchedTombstone.localSnapshot!!)
        assertEquals(newSchedId, migratedSchedSnap.schedule!!.id)

        val migratedPlanTombstone = state.pending.first { it.clientId == "src-plan-del" }
        val newPlanId = migratedPlanTombstone.planId!!
        assertTrue(newPlanId < -9L)
        assertEquals(newPlanId.toString(), migratedPlanTombstone.payload)
        assertEquals(newPlanId, migratedSchedSnap.schedule!!.linkedPlanId)

        val migratedPlanSnap = Json.decodeFromString<DeletedSnapshot>(migratedPlanTombstone.localSnapshot!!)
        assertEquals(newPlanId, migratedPlanSnap.plan!!.id)
        assertEquals(newPlanId, migratedPlanSnap.strategy!!.planId)
        assertTrue(migratedPlanSnap.strategy!!.id < -9L)
    }

    @Test
    fun positivePrimaryKeyCollisionAbortsAndRollsBackEntireTransactionIncludingNonce() {
        val state = FakeDbState().apply {
            plans += PlanRow("src", 99L, "Src Server Plan")
            plans += PlanRow("dst", 99L, "Dst Server Plan")
        }
        val db = state.asSupportDb()
        val failed = runCatching {
            OrivaDatabase.migrateScopeOnDatabase(
                db = db,
                sourceScope = "src",
                destinationScope = "dst",
                consumedNonce = "nonce-rollback",
                instanceId = "inst-1",
                nowMs = 2000L,
            )
        }.isFailure

        assertTrue(failed)
        assertTrue(state.nonces.isEmpty())
        assertEquals("src", state.plans.first { it.name == "Src Server Plan" }.scope)
        assertEquals("dst", state.plans.first { it.name == "Dst Server Plan" }.scope)
    }

    @Test
    fun planIdentityAliasPayloadIsRemappedWhenCollidingWithDestinationLivePlan() {
        val state = FakeDbState().apply {
            // Destination holds an active unsynced plan with id = -1
            plans += PlanRow("dst", -1L, "Dest Unsynced Local Plan")

            // Source holds acknowledged plan_identity mapping old local id -1 -> serverId 9001
            pending += PendingRow(
                scope = "src",
                id = 50L,
                type = "plan_identity",
                planId = 9001L,
                clientId = "plan-identity--1",
                payload = "-1",
            )
            // Source also had a pending reference to that alias in a schedule_upsert
            pending += PendingRow(
                scope = "src",
                id = 51L,
                type = "schedule_upsert",
                planId = null,
                clientId = "sched-ref",
                payload = Json.encodeToString(
                    SchedulePendingUpsert(
                        localId = -10L,
                        baseVersion = null,
                        request = ScheduleUpsertRequest(
                            title = "Linked to migrated alias",
                            startDate = "2026-12-06",
                            endDate = "2026-12-06",
                            linkedPlanId = -1L,
                            clientId = "sched-ref",
                        ),
                    )
                ),
            )
        }

        val db = state.asSupportDb()
        OrivaDatabase.migrateScopeOnDatabase(db, sourceScope = "src", destinationScope = "dst")

        val aliasRow = state.pending.first { it.id == 50L }
        assertEquals(9001L, aliasRow.planId)
        val newNegId = aliasRow.payload!!.toLong()
        assertTrue(newNegId < -10L)
        assertEquals("plan-identity-$newNegId", aliasRow.clientId)

        val schedRef = Json.decodeFromString<SchedulePendingUpsert>(state.pending.first { it.id == 51L }.payload!!)
        assertEquals(newNegId, schedRef.request.linkedPlanId)
    }

    @Test
    fun guestMergeRemapsCollidingNegativeIdsAndPlanIdentityAliasWithoutDataLoss() {
        val state = FakeDbState().apply {
            // Account destination already has an unsynced local plan -1
            plans += PlanRow("ns:dst\n42", -1L, "Account Unsynced Plan")

            // Guest source has an acknowledged plan_identity mapping old local id -1 -> serverId 9001
            pending += PendingRow(
                scope = "local\nlocal",
                id = 60L,
                type = "plan_identity",
                planId = 9001L,
                clientId = "plan-identity--1",
                payload = "-1",
            )
            // Guest source schedule_upsert references local plan -1
            pending += PendingRow(
                scope = "local\nlocal",
                id = 61L,
                type = "schedule_upsert",
                planId = null,
                clientId = "guest-sched-ref",
                payload = Json.encodeToString(
                    SchedulePendingUpsert(
                        localId = -12L,
                        baseVersion = null,
                        request = ScheduleUpsertRequest(
                            title = "Guest schedule linked to migrated alias",
                            startDate = "2026-12-06",
                            endDate = "2026-12-06",
                            linkedPlanId = -1L,
                            clientId = "guest-sched-ref",
                        ),
                    ),
                ),
            )
        }

        val db = state.asSupportDb()
        ExecutionHistoryStore.remapAndMoveGuestTables(
            sql = db,
            source = "local\nlocal",
            destination = "ns:dst\n42",
            owner = 42L,
        )

        val aliasRow = state.pending.first { it.id == 60L }
        assertEquals("ns:dst\n42", aliasRow.scope)
        assertEquals(9001L, aliasRow.planId)
        val remappedId = aliasRow.payload!!.toLong()
        assertTrue(remappedId < -12L)
        assertEquals("plan-identity-$remappedId", aliasRow.clientId)

        val schedRef = Json.decodeFromString<SchedulePendingUpsert>(state.pending.first { it.id == 61L }.payload!!)
        assertEquals(remappedId, schedRef.request.linkedPlanId)
        assertEquals(-1L, state.plans.first { it.scope == "ns:dst\n42" }.id)
    }

    private fun FakeDbState.asExecutionHistoryStore(destination: String): ExecutionHistoryStore {
        val state = this
        val supportDb = state.asSupportDb()
        val helper = Proxy.newProxyInstance(
            SupportSQLiteOpenHelper::class.java.classLoader,
            arrayOf(SupportSQLiteOpenHelper::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getWritableDatabase", "getReadableDatabase" -> supportDb
                "close" -> Unit
                else -> error("Unexpected OpenHelper call: ${method.name}")
            }
        } as SupportSQLiteOpenHelper

        val fakeRoomDb = object : OrivaDatabase() {
            override val openHelper: SupportSQLiteOpenHelper get() = helper
            override fun createOpenHelper(config: DatabaseConfiguration): SupportSQLiteOpenHelper = helper
            override fun createInvalidationTracker(): InvalidationTracker = InvalidationTracker(this, "plan_snapshot")
            override fun clearAllTables() = Unit

            override fun planSnapshotDao() = object : PlanSnapshotDao {
                override suspend fun upsertAll(plans: List<PlanSnapshotEntity>) = Unit
                override suspend fun all(scope: String) = state.plans.filter { it.scope == scope }.map {
                    PlanSnapshotEntity(it.id, 0L, it.name, "学习", null, null, null, null, null, null, null, 1, 1L, scope = it.scope)
                }
                override suspend fun allIncludingDeleted(scope: String) = all(scope)
                override suspend fun deleted(scope: String) = emptyList<PlanSnapshotEntity>()
                override suspend fun byIdIncludingDeleted(scope: String, id: Long) = byId(scope, id)
                override suspend fun clear(scope: String) = Unit
                override suspend fun replaceId(scope: String, oldId: Long, newId: Long) = Unit
                override suspend fun updateVersion(scope: String, id: Long, version: Long) = Unit
                override suspend fun byId(scope: String, id: Long): PlanSnapshotEntity? = null
                override suspend fun delete(scope: String, id: Long) = Unit
            }

            override fun scheduleSnapshotDao() = object : ScheduleSnapshotDao {
                override suspend fun replaceLinkedPlanId(scope: String, oldId: Long, newId: Long) = Unit
                override suspend fun upsertAll(items: List<ScheduleSnapshotEntity>) = Unit
                override suspend fun all(scope: String) = state.schedules.filter { it.scope == scope }.map {
                    ScheduleSnapshotEntity(it.id, 0L, "Sched ${it.id}", "2026-12-06", null, "2026-12-06", null, true, null, null, null, null, it.linkedPlanId, false, null, 1, 1L, scope = it.scope)
                }
                override suspend fun allIncludingDeleted(scope: String) = all(scope)
                override suspend fun deleted(scope: String) = emptyList<ScheduleSnapshotEntity>()
                override suspend fun byIdIncludingDeleted(scope: String, id: Long) = byId(scope, id)
                override suspend fun byId(scope: String, id: Long): ScheduleSnapshotEntity? = null
                override suspend fun byLinkedPlan(scope: String, planId: Long) = all(scope).filter { it.linkedPlanId == planId }
                override suspend fun delete(scope: String, id: Long) = Unit
                override suspend fun markPlanDeleted(scope: String, planId: Long) = Unit
                override suspend fun replaceId(scope: String, localId: Long, serverId: Long) = Unit
            }

            override fun journalSnapshotDao() = object : JournalSnapshotDao {
                override suspend fun upsertAll(items: List<JournalSnapshotEntity>) = items.forEach { item ->
                    state.journals.removeAll { it.scope == item.scope && it.id == item.id }
                    state.journals += JournalRow(item.scope, item.id, item.content)
                }
                override suspend fun active(scope: String) = all(scope)
                override suspend fun deleted(scope: String) = emptyList<JournalSnapshotEntity>()
                override suspend fun all(scope: String) = state.journals.filter { it.scope == scope }.map {
                    JournalSnapshotEntity(it.id, 0L, null, "2026-12-06", content = it.content, scope = it.scope)
                }
                override suspend fun byId(scope: String, id: Long): JournalSnapshotEntity? = null
                override suspend fun delete(scope: String, id: Long) {
                    state.journals.removeAll { it.scope == scope && it.id == id }
                }
                override suspend fun replaceId(scope: String, localId: Long, serverId: Long) = Unit
            }

            override fun pendingRecordDao() = object : PendingRecordDao {
                override fun updateSync(record: PendingRecordEntity) = error("Unexpected synchronous update")
                override fun insertSync(record: PendingRecordEntity) = error("Unexpected synchronous insert")
                override fun allSync(scope: String): List<PendingRecordEntity> = error("Unexpected synchronous read")
                override fun deleteSync(scope: String, ids: List<Long>) = error("Unexpected synchronous delete")
                override fun observeConfirmations(scope: String): Flow<List<PendingRecordEntity>> = emptyFlow()
                override suspend fun update(record: PendingRecordEntity) {
                    val idx = state.pending.indexOfFirst { it.id == record.id }
                    if (idx >= 0) {
                        state.pending[idx] = PendingRow(record.scope, record.id, record.type, record.planId, record.clientId, record.payload, record.localSnapshot)
                    }
                }
                override suspend fun insert(record: PendingRecordEntity) {
                    state.pending += PendingRow(record.scope, (state.pending.maxOfOrNull { it.id } ?: 0L) + 1L, record.type, record.planId, record.clientId, record.payload, record.localSnapshot)
                }
                override suspend fun countByClientId(scope: String, clientId: String) = state.pending.count { it.scope == scope && it.clientId == clientId }
                override suspend fun all(scope: String) = state.pending.filter { it.scope == scope }.map {
                    PendingRecordEntity(id = it.id, type = it.type, planId = it.planId, clientId = it.clientId, payload = it.payload, localSnapshot = it.localSnapshot, scope = it.scope)
                }
                override suspend fun byClientId(scope: String, clientId: String) = all(scope).firstOrNull { it.clientId == clientId }
                override suspend fun byId(scope: String, id: Long) = all(scope).firstOrNull { it.id == id }
                override suspend fun delete(scope: String, ids: List<Long>) {
                    state.pending.removeAll { it.scope == scope && it.id in ids }
                }
                override suspend fun deleteByClientId(scope: String, clientId: String) = Unit
                override suspend fun replaceProtectedPlanId(scope: String, oldId: Long, newId: Long) = Unit
                override suspend fun behaviorDetails(scope: String) = emptyList<PendingRecordEntity>()
            }

            override fun planTypeSnapshotDao() = object : PlanTypeSnapshotDao {
                override suspend fun all(scope: String) = emptyList<PlanTypeSnapshotEntity>()
                override suspend fun upsert(rows: List<PlanTypeSnapshotEntity>) = Unit
                override suspend fun clear(scope: String) = Unit
            }

            override fun userPluginDao() = object : UserPluginDao {
                override suspend fun upsertAll(items: List<UserPluginEntity>) = Unit
                override suspend fun active(scope: String) = emptyList<UserPluginEntity>()
                override suspend fun all(scope: String) = emptyList<UserPluginEntity>()
                override suspend fun byPluginId(scope: String, pluginId: String): UserPluginEntity? = null
                override suspend fun delete(scope: String, pluginId: String) = Unit
                override suspend fun deleteScope(scope: String) = Unit
            }

            override fun pluginRecordDao() = object : PluginRecordDao {
                override fun upsertAllSync(items: List<PluginRecordEntity>) = error("Unexpected synchronous upsert")
                override fun byKeySync(scope: String, pluginId: String, recordKey: String): PluginRecordEntity? = error("Unexpected synchronous read")
                override fun countActiveForPluginSync(scope: String, pluginId: String): Int = error("Unexpected synchronous count")
                override fun deleteSync(scope: String, pluginId: String, recordKey: String) = error("Unexpected synchronous delete")
                override suspend fun upsertAll(items: List<PluginRecordEntity>) = Unit
                override suspend fun all(scope: String) = emptyList<PluginRecordEntity>()
                override suspend fun allForPlugin(scope: String, pluginId: String) = emptyList<PluginRecordEntity>()
                override suspend fun activeForPlugin(scope: String, pluginId: String) = emptyList<PluginRecordEntity>()
                override suspend fun byKey(scope: String, pluginId: String, recordKey: String): PluginRecordEntity? = null
                override suspend fun countActiveForPlugin(scope: String, pluginId: String) = 0
                override suspend fun delete(scope: String, pluginId: String, recordKey: String) = Unit
                override suspend fun deleteScope(scope: String) = Unit
            }

            override fun executionHistoryDao() = object : ExecutionHistoryDao {
                override suspend fun all(scope: String) = emptyList<ExecutionHistoryEntity>()
                override suspend fun forDates(scope: String, fromDate: String, throughDate: String) = emptyList<ExecutionHistoryEntity>()
                override suspend fun upsert(rows: List<ExecutionHistoryEntity>) = Unit
                override suspend fun insert(row: ExecutionHistoryEntity) = Unit
                override suspend fun mapPlan(scope: String, oldId: Long, newId: Long) = Unit
                override suspend fun deleteScope(scope: String) = Unit
                override suspend fun cursor(scope: String): RecordHistoryCursor? = null
                override suspend fun saveCursor(value: RecordHistoryCursor) = Unit
            }

            override fun behaviorHistoryDao() = object : BehaviorHistoryDao {
                override suspend fun all(scope: String) = emptyList<BehaviorHistoryEntity>()
                override suspend fun upsert(rows: List<BehaviorHistoryEntity>) = Unit
                override suspend fun insert(row: BehaviorHistoryEntity) = Unit
                override suspend fun deleteScope(scope: String) = Unit
            }

            override fun behaviorAggregateDao() = object : BehaviorAggregateDao {
                override suspend fun upsertAll(items: List<BehaviorAggregateEntity>) = Unit
                override suspend fun deleteByPlanId(scope: String, id: Long) = Unit
                override suspend fun add(scope: String, planId: Long, packageName: String, sourceLevel: String, durationMs: Long, endedAt: String?) = Unit
                override suspend fun all(scope: String) = emptyList<BehaviorAggregateEntity>()
            }

            override fun strategySnapshotDao() = object : StrategySnapshotDao {
                override suspend fun upsertAll(strategies: List<StrategySnapshotEntity>) = Unit
                override suspend fun upsertRemote(strategies: List<StrategySnapshotEntity>) = Unit
                override suspend fun all(scope: String) = emptyList<StrategySnapshotEntity>()
                override suspend fun clear(scope: String) = Unit
                override suspend fun replacePlanId(scope: String, oldPlanId: Long, newPlanId: Long) = Unit
                override suspend fun updateVersion(scope: String, planId: Long, version: Long) = Unit
                override suspend fun byPlanId(scope: String, planId: Long): StrategySnapshotEntity? = null
                override suspend fun deleteByPlanId(scope: String, planId: Long) = Unit
            }

            override fun relocationNonceDao() = object : RelocationNonceDao {
                override suspend fun isConsumed(nonce: String) = false
                override suspend fun allNonces() = emptyList<String>()
                override suspend fun insert(entity: ConsumedRelocationNonceEntity) = Unit
            }
        }

        val runner = RecordScopeRunner(
            database = fakeRoomDb,
            historyScope = { destination },
            txRunner = { block ->
                supportDb.beginTransaction()
                try {
                    val result = block()
                    supportDb.setTransactionSuccessful()
                    result
                } finally {
                    supportDb.endTransaction()
                }
            },
        )
        return ExecutionHistoryStore(runner, PlanStrategyLocalStore(runner))
    }

    @Test
    fun acceptGuestDataEndToEndRemapsCollidingNegativeIdsBeforeJournalReconcile() = runBlocking {
        val state = FakeDbState().apply {
            // Destination holds an unsynced live plan -1 and an acknowledged journal_identity(-1 -> 9002)
            plans += PlanRow("ns:dst\n42", -1L, "Destination Unsynced Plan")
            pending += PendingRow(
                scope = "ns:dst\n42",
                id = 10L,
                type = "journal_identity",
                planId = 9002L,
                clientId = "journal-identity--1",
                payload = "-1",
            )

            // Guest source ("local\nlocal") holds BOTH journal_identity(-1 -> 9001) and plan_identity(-1 -> 9001)
            journals += JournalRow("local\nlocal", -1L, "Guest Offline Journal")
            pending += PendingRow(
                scope = "local\nlocal",
                id = 60L,
                type = "journal_identity",
                planId = 9001L,
                clientId = "journal-identity--1",
                payload = "-1",
            )
            pending += PendingRow(
                scope = "local\nlocal",
                id = 61L,
                type = "plan_identity",
                planId = 9001L,
                clientId = "plan-identity--1",
                payload = "-1",
            )
        }

        state.asExecutionHistoryStore("ns:dst\n42").acceptGuestData(listOf("local\nlocal"))

        val dstJournalIdentities = state.pending.filter { it.scope == "ns:dst\n42" && it.type == "journal_identity" }
        assertEquals(setOf(9001L, 9002L), dstJournalIdentities.mapNotNull { it.planId }.toSet())
        val migratedGuestJournalIdentity = dstJournalIdentities.first { it.planId == 9001L }
        assertTrue(migratedGuestJournalIdentity.payload!!.toLong() < -1L)
        assertEquals("journal-identity-${migratedGuestJournalIdentity.payload}", migratedGuestJournalIdentity.clientId)

        val migratedGuestJournalRow = state.journals.first { it.content == "Guest Offline Journal" }
        assertEquals("ns:dst\n42", migratedGuestJournalRow.scope)
        assertEquals(migratedGuestJournalIdentity.payload!!.toLong(), migratedGuestJournalRow.id)

        val migratedPlanIdentity = state.pending.first { it.scope == "ns:dst\n42" && it.type == "plan_identity" }
        assertEquals(9001L, migratedPlanIdentity.planId)
        assertTrue(migratedPlanIdentity.payload!!.toLong() < -1L)
        assertEquals("plan-identity-${migratedPlanIdentity.payload}", migratedPlanIdentity.clientId)
        assertEquals(-1L, state.plans.first { it.scope == "ns:dst\n42" }.id)
    }

    @Test
    fun acceptGuestDataMergesCollidingLiveNegativePlansSchedulesAndJournalAttempted() = runBlocking {
        val state = FakeDbState().apply {
            // Destination holds live offline plan -1, strategy -1, schedule -1, and offline journal -1
            plans += PlanRow("ns:dst\n42", -1L, "Account Offline Plan")
            strategies += StrategyRow("ns:dst\n42", -1L, -1L)
            schedules += ScheduleRow("ns:dst\n42", -1L, -1L)
            journals += JournalRow("ns:dst\n42", -1L, "Account Offline Journal")

            // Guest source ALSO holds live offline plan -1, strategy -1, schedule -1, journal -1, plus pending upserts & journal_attempted
            plans += PlanRow("local\nlocal", -1L, "Guest Offline Plan")
            strategies += StrategyRow("local\nlocal", -1L, -1L)
            schedules += ScheduleRow("local\nlocal", -1L, -1L)
            journals += JournalRow("local\nlocal", -1L, "Guest Offline Journal")
            pending += PendingRow(
                scope = "local\nlocal",
                id = 70L,
                type = "plan_upsert",
                planId = -1L,
                clientId = "guest-plan-upsert",
                payload = Json.encodeToString(SyncPlanItem(id = -1L, name = "Guest Offline Plan", type = "学习", clientId = "gp-1")),
            )
            pending += PendingRow(
                scope = "local\nlocal",
                id = 71L,
                type = "strategy_upsert",
                planId = -1L,
                clientId = "guest-strategy-upsert",
                payload = Json.encodeToString(SyncStrategyItem(planId = -1L, blacklistApps = "[]", autoDnd = false)),
            )
            pending += PendingRow(
                scope = "local\nlocal",
                id = 72L,
                type = "schedule_upsert",
                planId = null,
                clientId = "guest-schedule-upsert",
                payload = Json.encodeToString(
                    SchedulePendingUpsert(
                        localId = -1L,
                        baseVersion = null,
                        request = ScheduleUpsertRequest(
                            title = "Guest Offline Schedule",
                            startDate = "2026-12-06",
                            endDate = "2026-12-06",
                            linkedPlanId = -1L,
                            clientId = "guest-schedule-upsert",
                        ),
                    ),
                ),
            )
            pending += PendingRow(
                scope = "local\nlocal",
                id = 73L,
                type = "journal_attempted",
                planId = null,
                clientId = "journal-attempted:g-j-cid",
                payload = "-1",
            )
        }

        state.asExecutionHistoryStore("ns:dst\n42").acceptGuestData(listOf("local\nlocal"))

        val dstPlans = state.plans.filter { it.scope == "ns:dst\n42" }
        assertEquals(2, dstPlans.size)
        val guestPlan = dstPlans.first { it.name == "Guest Offline Plan" }
        assertTrue(guestPlan.id < -1L)
        assertEquals(-1L, dstPlans.first { it.name == "Account Offline Plan" }.id)

        val guestStrategy = state.strategies.first { it.scope == "ns:dst\n42" && it.planId == guestPlan.id }
        assertTrue(guestStrategy.id < -1L)

        val dstSchedules = state.schedules.filter { it.scope == "ns:dst\n42" }
        assertEquals(2, dstSchedules.size)
        val guestSchedule = dstSchedules.first { it.linkedPlanId == guestPlan.id }
        assertTrue(guestSchedule.id < -1L)

        val remappedPlanUpsert = Json.decodeFromString<SyncPlanItem>(state.pending.first { it.id == 70L }.payload!!)
        assertEquals(guestPlan.id, remappedPlanUpsert.id)
        val remappedStrategyUpsert = Json.decodeFromString<SyncStrategyItem>(state.pending.first { it.id == 71L }.payload!!)
        assertEquals(guestPlan.id, remappedStrategyUpsert.planId)
        val remappedScheduleUpsert = Json.decodeFromString<SchedulePendingUpsert>(state.pending.first { it.id == 72L }.payload!!)
        assertEquals(guestSchedule.id, remappedScheduleUpsert.localId)
        assertEquals(guestPlan.id, remappedScheduleUpsert.request.linkedPlanId)

        val guestJournal = state.journals.first { it.scope == "ns:dst\n42" && it.content == "Guest Offline Journal" }
        assertTrue(guestJournal.id < -1L)
        val attemptedRow = state.pending.first { it.id == 73L }
        assertEquals("ns:dst\n42", attemptedRow.scope)
        assertEquals("journal-attempted:g-j-cid", attemptedRow.clientId)
        assertEquals(guestJournal.id.toString(), attemptedRow.payload)

        // Positive server ID collisions MUST still be rejected before moving
        val positiveConflict = FakeDbState().apply {
            plans += PlanRow("local\nlocal", 77L, "Guest Server Plan")
            plans += PlanRow("ns:dst\n42", 77L, "Account Server Plan")
        }
        val failed = runCatching {
            kotlinx.coroutines.runBlocking {
                positiveConflict.asExecutionHistoryStore("ns:dst\n42").acceptGuestData(listOf("local\nlocal"))
            }
        }.isFailure
        assertTrue(failed)
    }
}
