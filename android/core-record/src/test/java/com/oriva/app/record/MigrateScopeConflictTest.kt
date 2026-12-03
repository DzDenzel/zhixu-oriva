package com.oriva.app.record

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import com.oriva.app.api.dto.RhythmBehavior
import com.oriva.app.api.dto.ScheduleUpsertRequest
import com.oriva.app.api.dto.SyncJournalItem
import com.oriva.app.api.dto.SyncPlanItem
import com.oriva.app.api.dto.SyncStrategyItem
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
    private data class PendingRow(var scope: String, val id: Long, val type: String, var planId: Long?, var clientId: String, var payload: String?)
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
                        sql.startsWith("SELECT s.id FROM ") -> {
                            val table = sql.removePrefix("SELECT s.id FROM ").substringBefore(" s INNER JOIN").trim()
                            val src = bind[0] as String
                            val dst = bind[1] as String
                            val ids = when (table) {
                                "plan_snapshot" -> plans.filter { it.scope == src && it.id < 0 }.map { it.id }.intersect(plans.filter { it.scope == dst && it.id < 0 }.map { it.id }.toSet()).toList()
                                "strategy_snapshot" -> strategies.filter { it.scope == src && it.id < 0 }.map { it.id }.intersect(strategies.filter { it.scope == dst && it.id < 0 }.map { it.id }.toSet()).toList()
                                "schedule_snapshot" -> schedules.filter { it.scope == src && it.id < 0 }.map { it.id }.intersect(schedules.filter { it.scope == dst && it.id < 0 }.map { it.id }.toSet()).toList()
                                "journal_snapshot" -> journals.filter { it.scope == src && it.id < 0 }.map { it.id }.intersect(journals.filter { it.scope == dst && it.id < 0 }.map { it.id }.toSet()).toList()
                                else -> emptyList()
                            }
                            cursorFor(ids.map { listOf(it) })
                        }
                        sql.startsWith("SELECT key, planId, payload FROM behavior_history") -> {
                            val src = bind[0] as String
                            cursorFor(behaviorHistories.filter { it.scope == src && it.planId < 0 }.map { listOf(it.key, it.planId, it.payload) })
                        }
                        sql.startsWith("SELECT id, type, planId, clientId, payload FROM pending_record") -> {
                            val src = bind[0] as String
                            cursorFor(pending.filter { it.scope == src }.map { listOf(it.id, it.type, it.planId, it.clientId, it.payload) })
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
                        sql == "UPDATE pending_record SET planId = ?, clientId = ?, payload = ? WHERE id = ?" -> {
                            pending.filter { it.id == (bind[3] as Number).toLong() }.forEach {
                                it.planId = (bind[0] as Number?)?.toLong()
                                it.clientId = bind[1] as String
                                it.payload = bind[2] as String?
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

        // All rows moved cleanly to "dst"; both original "dst" (-1L) and remapped "src" (-2L, ...) survive!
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

        // Replay of the same nonce without allowIdempotentNonce rejects & rolls back
        val replayFailed = runCatching {
            OrivaDatabase.migrateScopeOnDatabase(db, null, null, "nonce-ok", "inst-1", 1001L, allowIdempotentNonce = false)
        }.isFailure
        assertTrue(replayFailed)

        // Idempotent WAL recovery with matching instanceId succeeds
        OrivaDatabase.migrateScopeOnDatabase(db, null, null, "nonce-ok", "inst-1", 1002L, allowIdempotentNonce = true)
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
        // Complete rollback: nonce was NOT persisted, and both plans stay untouched in their own scopes!
        assertTrue(state.nonces.isEmpty())
        assertEquals("src", state.plans.first { it.name == "Src Server Plan" }.scope)
        assertEquals("dst", state.plans.first { it.name == "Dst Server Plan" }.scope)
    }
}
