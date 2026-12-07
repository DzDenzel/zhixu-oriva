package com.oriva.app.record

import androidx.room.withTransaction
import com.oriva.app.record.entity.PendingRecordEntity
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

typealias InvocationRevokedException = com.oriva.app.api.InvocationRevokedException

internal typealias CommitGateRunner = ((() -> Unit) -> Unit, () -> Unit, () -> Any?) -> Any?

/**
 * Shared ThreadLocal scope binding, Room transaction runner, and cross-entity identity/confirmation helpers.
 */
internal class RecordScopeRunner(
    val database: OrivaDatabase,
    private val historyScope: () -> String = ::currentHistoryScope,
    private val txRunner: (suspend (suspend () -> Any?) -> Any?)? = null,
    private val txGateRunner: CommitGateRunner? = null,
) {
    private val boundScope = ThreadLocal<String?>()

    val localRevision get() = database.localRevision

    val planDao = ScopedPlans(database.planSnapshotDao(), ::dataScope)
    val strategyDao = ScopedStrategies(database.strategySnapshotDao(), ::dataScope)
    val pendingDao = ScopedPending(database.pendingRecordDao(), ::dataScope)
    val scheduleDao = ScopedSchedules(database.scheduleSnapshotDao(), ::dataScope)
    val journalDao = ScopedJournals(database.journalSnapshotDao(), ::dataScope)
    val userPluginDao = ScopedUserPlugins(database.userPluginDao(), ::dataScope)
    val pluginRecordDao = ScopedPluginRecords(database.pluginRecordDao(), ::dataScope)
    val aggregateDao = ScopedAggregates(database.behaviorAggregateDao(), ::dataScope)
    val historyDao = database.executionHistoryDao()
    val behaviorHistoryDao = database.behaviorHistoryDao()
    val typeDao = database.planTypeSnapshotDao()

    fun dataScope(): String = boundScope.get() ?: historyScope()

    @Suppress("UNCHECKED_CAST")
    suspend fun <T> scopedTransaction(block: suspend () -> T): T =
        withContext(boundScope.asContextElement(dataScope())) {
            if (txRunner != null) txRunner.invoke { block() } as T
            else database.withTransaction { block() }
        }

    /**
     * Zero-window atomic SQLite commit gate for isolated-sandbox callbacks (§5.2.3 R4-4a/4c):
     * runs [block] on the caller thread holding `localIdentityLock`, then enters [withCommitLock]
     * (pure leaf lock `slotLock`) to verify [commitGate], mark successful, flip `txEnded = true`,
     * and call `endTransaction()` atomically before releasing `slotLock`.
     */
    @Suppress("UNCHECKED_CAST", "DEPRECATION")
    fun <T> scopedTransactionWithCommitGate(
        withCommitLock: (() -> Unit) -> Unit,
        commitGate: () -> Unit,
        block: () -> T,
    ): T {
        val activeScope = dataScope()
        val prevBound = boundScope.get()
        boundScope.set(activeScope)
        try {
            if (txGateRunner != null) {
                return txGateRunner.invoke(withCommitLock, commitGate) { block() } as T
            }
            database.beginTransaction()
            var txEnded = false
            return try {
                val result = block()
                withCommitLock {
                    commitGate()
                    database.setTransactionSuccessful()
                    txEnded = true
                    database.endTransaction()
                }
                result
            } finally {
                if (!txEnded) {
                    txEnded = true
                    database.endTransaction()
                }
            }
        } finally {
            if (prevBound == null) boundScope.remove() else boundScope.set(prevBound)
        }
    }

    suspend fun seedLegacyHistory() {
        if (pendingDao.byClientId("history-migration-v7") != null) return
        pendingDao.all().filter { it.type in setOf("execution", "unlock") }.forEach { historyDao.insert(it.toHistory(dataScope())) }
        pendingDao.insert(PendingRecordEntity(type = "history_seed", planId = null, clientId = "history-migration-v7"))
    }

    private suspend fun resolveId(id: Long, type: String): Long {
        if (id > 0) return id
        val aliases = pendingDao.all().filter { it.type == type && it.payload == id.toString() }
        check(aliases.mapNotNull { it.planId }.distinct().size <= 1) { "Conflicting identity mapping" }
        return aliases.firstOrNull()?.planId?.also { require(it > 0) { "Identity mapping must be canonical" } } ?: id
    }

    private suspend fun resolveRestoredId(id: Long, kind: String): Long {
        var current = resolveId(id, "${kind}_identity")
        val visited = mutableSetOf<Long>()
        while (visited.add(current)) {
            val next = pendingDao.byClientId("$kind-restoration:$current")?.planId ?: return current
            current = resolveId(next, "${kind}_identity")
        }
        error("Conflicting restored identity")
    }

    suspend fun resolvePlanId(id: Long): Long = resolveRestoredId(id, "plan")
    suspend fun resolveScheduleId(id: Long): Long = resolveRestoredId(id, "schedule")
    suspend fun resolveJournalId(id: Long): Long = resolveId(id, "journal_identity")

    fun confirmationKey(kind: String, id: Long) = "local-confirmation:$kind:$id"

    private suspend fun confirmationRow(kind: String, id: Long) = pendingDao.byClientId(confirmationKey(kind, id))?.also {
        check(it.type == "local_confirmation") { "Conflicting local confirmation" }
    }

    suspend fun confirmation(kind: String, id: Long) = confirmationRow(kind, id)?.let {
        Json.decodeFromString<LocalConfirmation>(it.payload.orEmpty()).also { state -> check(state.kind == kind) }
    }

    suspend fun saveConfirmation(kind: String, id: Long, state: LocalConfirmation) {
        val row = confirmationRow(kind, id)
        val payload = Json.encodeToString(state)
        if (row == null) pendingDao.insert(PendingRecordEntity(type = "local_confirmation", planId = id, clientId = confirmationKey(kind, id), payload = payload))
        else pendingDao.update(row.copy(payload = payload))
    }

    /** Only consecutive confirmed local requests prove a version lineage; pulls never extend it. */
    suspend fun recordAcknowledgement(kind: String, id: Long, base: Long?, version: Long) {
        val old = confirmation(kind, id)
        val next = if (base != null && base >= 0 && version == base + 1) {
            if (old != null && old.toVersion == base) old.copy(toVersion = version)
            else LocalConfirmation(kind, base, version, deleted = old?.deleted == true)
        } else {
            LocalConfirmation(
                kind, version, version,
                acceptsNullBase = kind == "strategy" && base == null && version == 0L,
                deleted = old?.deleted == true,
            )
        }
        saveConfirmation(kind, id, next)
    }

    suspend fun rebasedVersion(kind: String, id: Long, captured: Long?, current: Long?): Long? {
        if (id <= 0) return captured
        val known = confirmation(kind, id) ?: return captured
        val covered = captured?.let { it in known.fromVersion..known.toVersion } ?: known.acceptsNullBase
        return if (!known.deleted && covered && current == known.toVersion) known.toVersion else captured
    }

    suspend fun normalizedLinkedPlan(id: Long?): Long? {
        val canonical = id?.let { resolvePlanId(it) } ?: return null
        return canonical.takeUnless { confirmation("plan", it)?.deleted == true }
    }

    suspend fun rememberPlanDeleted(id: Long) {
        val previous = confirmation("plan", id) ?: LocalConfirmation("plan", 0, 0)
        saveConfirmation("plan", id, previous.copy(deleted = true))
    }

    suspend fun rememberRestoredSchedule(oldId: Long, newId: Long) {
        pendingDao.insert(PendingRecordEntity(type = "schedule_restoration", planId = newId, clientId = "schedule-restoration:$oldId", payload = oldId.toString()))
    }
}
