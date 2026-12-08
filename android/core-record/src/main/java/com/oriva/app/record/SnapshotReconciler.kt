package com.oriva.app.record

import androidx.room.withTransaction
import com.oriva.app.api.dto.*
import com.oriva.app.record.entity.*
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/** All decisions and data changes share a SQLite transaction; no network calls occur here. */
internal class SnapshotReconciler(
    private val db: OrivaDatabase,
    private val store: RecordStore,
    private val cancelReminder: (Long) -> Unit,
) {
    private val pending get() = store.pendingDao
    private val plans get() = store.planDao
    private val strategies get() = store.strategyDao
    private val schedules get() = store.scheduleDao
    private val journals get() = store.journalDao

    private fun decodeConfirmation(row: PendingRecordEntity): SyncConfirmation {
        val parsed = Json.decodeFromString<SyncConfirmation>(row.payload.orEmpty())
        return if (parsed.scope == row.scope) parsed else parsed.copy(scope = row.scope)
    }

    fun observeConfirmations(expectedScope: String = store.dataScope()) = pending.observeConfirmations().map { rows ->
        rows.filter { it.type == CONFLICT && it.scope == expectedScope }
            .map { decodeConfirmation(it) }
            .filter { it.scope == expectedScope }
    }
    fun observeBulkDeletion() = pending.observeConfirmations().map { rows ->
        rows.firstOrNull { it.type == BULK }?.let { Json.decodeFromString<BulkDeletion>(it.payload.orEmpty()) }
    }
    suspend fun confirmations(): List<SyncConfirmation> {
        val expectedScope = store.dataScope()
        return pending.all()
            .filter { it.type == CONFLICT && it.scope == expectedScope }
            .map { decodeConfirmation(it) }
            .filter { it.scope == expectedScope }
    }
    suspend fun bulkDeletion() = pending.byClientId(BULK)?.let { Json.decodeFromString<BulkDeletion>(it.payload.orEmpty()) }

    private suspend fun metadata(type: String, key: String, payload: String) {
        val previous = pending.byClientId(key)
        if (previous == null) pending.insert(PendingRecordEntity(type = type, planId = null, clientId = key, payload = payload))
        else pending.update(previous.copy(payload = payload))
    }

    private suspend fun capture(kind: String, id: Long, remote: SyncPullResponse): SyncConfirmation {
        val rowScope = store.dataScope()
        val intents = pending.all().filter { it.syncEntityKey() == "$kind:$id" }
        val last = intents.lastOrNull()
        if (kind == "journal") {
            val lastQueued = last?.let { Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()) }
            val deleting = lastQueued?.item?.status == 0
            val archived = last?.localSnapshot?.let { Json.decodeFromString<DeletedSnapshot>(it) }
            val localRow = journals.byId(id) ?: archived?.let { null } ?: lastQueued?.let {
                reconstructJournalSnapshot(it, rowScope, targetId = id)
            }
            return SyncConfirmation(
                kind = "journal",
                id = id,
                deleting = deleting,
                localJournal = localRow,
                remoteJournal = remote.journals?.firstOrNull { it.id == id },
                intentIds = intents.map { it.id },
                scope = rowScope,
            )
        }
        val deleting = last?.type in setOf("plan_delete", "schedule_delete")
        val archive = last?.localSnapshot?.let { Json.decodeFromString<DeletedSnapshot>(it) }
        return SyncConfirmation(kind, id, deleting,
            plans.byId(id) ?: archive?.plan, strategies.byPlanId(id) ?: archive?.strategy,
            schedules.byId(id) ?: archive?.schedule,
            remote.plans?.firstOrNull { it.id == id }, remote.strategies?.firstOrNull { it.planId == id },
            remote.schedules?.firstOrNull { it.id == id }, intents.map { it.id },
            intents.any { it.type == "strategy_upsert" } || deleting && archive?.strategy != null,
            scope = rowScope)
    }

    suspend fun markConflict(row: PendingRecordEntity, remote: SyncPullResponse) = store.scopedTransaction {
        val key = row.syncEntityKey() ?: return@scopedTransaction
        val id = key.substringAfter(':').toLong()
        if (id <= 0 || pending.byId(row.id) == null) return@scopedTransaction
        val value = capture(key.substringBefore(':'), id, remote)
        metadata(CONFLICT, "conflict:$key", Json.encodeToString(value))
    }

    suspend fun reconcile(
        remotePlans: List<SyncPlanView>,
        remoteStrategies: List<SyncStrategyView>,
        remoteSchedules: List<SyncScheduleView>,
        remoteJournals: List<SyncJournalView>? = emptyList(),
        remoteDeletedPlans: List<SyncPlanView> = emptyList(),
        remoteDeletedStrategies: List<SyncStrategyView> = emptyList(),
        remoteDeletedSchedules: List<SyncScheduleView> = emptyList(),
    ) = store.scopedTransaction {
        val allRemotePlans = remotePlans + remoteDeletedPlans
        val allRemoteStrategies = remoteStrategies + remoteDeletedStrategies
        val allRemoteSchedules = remoteSchedules + remoteDeletedSchedules
        val remote = SyncPullResponse(
            plans = remotePlans,
            schedules = remoteSchedules,
            strategies = remoteStrategies,
            journals = remoteJournals,
            deletedPlans = remoteDeletedPlans,
            deletedStrategies = remoteDeletedStrategies,
            deletedSchedules = remoteDeletedSchedules,
        )
        val planIds = allRemotePlans.map { it.id }.toSet()
        val scheduleIds = allRemoteSchedules.map { it.id }.toSet()
        // A complete pull is also the acknowledgement for a deletion whose response was lost.
        pending.all().filter { it.type in setOf("plan_delete", "schedule_delete") }.forEach { row ->
            val key = requireNotNull(row.syncEntityKey())
            val id = key.substringAfter(':').toLong()
            if (id > 0 && id !in (if (row.type == "plan_delete") planIds else scheduleIds)) {
                // The deletion acknowledges only the lineage before it, never a later editor save.
                pending.delete(pending.all().filter { it.syncEntityKey() == key && it.id <= row.id }.map { it.id })
                pending.deleteByClientId("conflict:$key")
            }
        }
        pending.all().filter { it.type in setOf("plan_upsert", "strategy_upsert", "schedule_upsert") }.forEach { row ->
            val key = requireNotNull(row.syncEntityKey())
            val id = key.substringAfter(':').toLong()
            if (id > 0 && id !in (if (key.startsWith("plan:")) planIds else scheduleIds)) markConflict(row, remote)
        }
        if (remoteJournals != null) {
            val activeScope = store.dataScope()
            val remoteJournalById = remoteJournals.associateBy { it.id }
            val remoteJournalIds = remoteJournalById.keys
            val activeJournalIds = remoteJournals.filter { it.status == 1 }.map { it.id }.toSet()
            val remoteJournalByClientId = remoteJournals
                .mapNotNull { entry -> entry.clientId?.takeIf { it.isNotBlank() }?.let { it to entry } }
                .toMap()
            val journalUpserts = pending.all()
                .filter { it.type == "journal_upsert" }
                .map { it to Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()) }

            // Group missing positive localId rows together so earlier history items never discard latest edits.
            journalUpserts
                .filter { (_, q) -> q.localId > 0 && q.localId !in remoteJournalIds }
                .groupBy { (_, q) -> q.localId }
                .forEach { (oldLocalId, groupPairs) ->
                    val sortedPairs = groupPairs.sortedBy { it.first.id }
                    val groupRows = sortedPairs.map { it.first }
                    val groupIds = groupRows.map { it.id }.toSet()
                    val lastRow = groupRows.last()
                    val lastQueued = sortedPairs.last().second
                    val currentSnapshot = journals.byId(oldLocalId)
                        ?: reconstructJournalSnapshot(lastQueued, activeScope, targetId = oldLocalId)
                    val targetRemote = sortedPairs.asReversed()
                        .firstNotNullOfOrNull { (_, q) -> q.item.clientId?.let { remoteJournalByClientId[it] } }
                    if (targetRemote != null) {
                        val hasConcurrentDestPending = pending.all().any { other ->
                            other.type == "journal_upsert" &&
                                other.id !in groupIds &&
                                Json.decodeFromString<JournalPendingUpsert>(other.payload.orEmpty()).localId == targetRemote.id
                        }
                        if (hasConcurrentDestPending) {
                            journals.upsertAll(listOf(currentSnapshot))
                            markConflict(lastRow, remote)
                        } else if (targetRemote.status == 0 && canDropZeroStatusPending(lastQueued, targetRemote)) {
                            pending.delete(groupRows.map { it.id })
                            pending.deleteByClientId("conflict:journal:$oldLocalId")
                            journals.delete(oldLocalId)
                        } else if (lastQueued.item.operation != "PURGE" && sameJournalContent(lastQueued.item, targetRemote)) {
                            pending.delete(groupRows.map { it.id })
                            pending.deleteByClientId("conflict:journal:$oldLocalId")
                            journals.delete(oldLocalId)
                            journals.upsertAll(listOf(targetRemote.toSnapshot()))
                        } else {
                            journals.delete(oldLocalId)
                            val migratedSnapshot = currentSnapshot.copy(
                                id = targetRemote.id,
                                clientId = targetRemote.clientId ?: currentSnapshot.clientId,
                                status = lastQueued.item.status,
                            )
                            journals.upsertAll(listOf(migratedSnapshot))
                            val supersededIds = groupRows.dropLast(1).map { it.id }
                            if (supersededIds.isNotEmpty()) {
                                pending.delete(supersededIds)
                            }
                            val reboundQueued = lastQueued.copy(
                                localId = targetRemote.id,
                                baseVersion = targetRemote.version,
                                item = lastQueued.item.copy(
                                    id = targetRemote.id,
                                    baseVersion = targetRemote.version,
                                    clientId = targetRemote.clientId ?: lastQueued.item.clientId,
                                ),
                            )
                            val reboundLastRow = lastRow.copy(payload = Json.encodeToString(reboundQueued))
                            pending.update(reboundLastRow)
                            pending.deleteByClientId("conflict:journal:$oldLocalId")
                            markConflict(reboundLastRow, remote)
                        }
                    } else if (lastQueued.item.status == 0) {
                        pending.delete(groupRows.map { it.id })
                        pending.deleteByClientId("conflict:journal:$oldLocalId")
                    } else {
                        markConflict(lastRow, remote)
                    }
                }

            pending.all().filter { it.type == "journal_upsert" }.forEach { row ->
                val queued = Json.decodeFromString<JournalPendingUpsert>(row.payload.orEmpty())
                if (queued.localId > 0 && queued.localId in remoteJournalIds) {
                    val remoteJournal = remoteJournalById.getValue(queued.localId)
                    if (queued.localId !in activeJournalIds && canDropZeroStatusPending(queued, remoteJournal)) {
                        val key = requireNotNull(row.syncEntityKey())
                        pending.delete(pending.all().filter { it.syncEntityKey() == key && it.id <= row.id }.map { it.id })
                        pending.deleteByClientId("conflict:$key")
                    } else if (queued.item.status == 1 && queued.localId !in activeJournalIds) {
                        val restoringCurrentTrash = queued.item.operation == "RESTORE" &&
                            remoteJournal.deletedAt != null && queued.baseVersion == remoteJournal.version
                        if (!restoringCurrentTrash) markConflict(row, remote)
                    }
                }
            }
        }
        // Refresh the comparison atomically, including edits made while a dialog was open.
        confirmations().forEach { old ->
            if (old.kind != "journal" || remoteJournals != null) {
                metadata(CONFLICT, "conflict:${old.key}", Json.encodeToString(capture(old.kind, old.id, remote)))
            }
        }
        val rows = pending.all()
        val protection = SnapshotProtection.from(rows)
        val localPlans = plans.allIncludingDeleted()
        val localSchedules = schedules.allIncludingDeleted()
        val missing = BulkDeletion(
            localPlans.filter { it.id > 0 && it.id !in planIds && it.id !in protection.plans }.map { it.id }.sorted(),
            localSchedules.filter { it.id > 0 && it.id !in scheduleIds && it.id !in protection.schedules }.map { it.id }.sorted(),
        )
        val confirmedTotal = localPlans.count { it.id > 0 && it.id !in protection.plans } + localSchedules.count { it.id > 0 && it.id !in protection.schedules }
        val previous = bulkDeletion()
        val approved = previous?.approved == true && previous.copy(approved = false) == missing
        val deferredPlans = if (missing.needsConfirmation(confirmedTotal) && !approved) missing.plans.toSet() else emptySet()
        if (missing.needsConfirmation(confirmedTotal) && !approved) {
            metadata(BULK, BULK, Json.encodeToString(missing))
        } else {
            missing.plans.forEach { removePlan(it) }
            missing.schedules.forEach { removeSchedule(it) }
            pending.deleteByClientId(BULK)
        }
        val planKeys = rows.filter { it.type == "plan_upsert" }.mapNotNull { Json.decodeFromString<SyncPlanItem>(it.payload.orEmpty()).clientId }.toSet()
        val scheduleKeys = rows.filter { it.type == "schedule_upsert" }.mapNotNull { Json.decodeFromString<SchedulePendingUpsert>(it.payload.orEmpty()).request.clientId }.toSet()
        val protectedRemotePlans = allRemotePlans.filter { it.clientId != null && it.clientId in planKeys }.map { it.id }.toSet()
        plans.upsertAll(allRemotePlans.filterNot { it.id in protection.plans || it.id in protectedRemotePlans }.map { it.toSnapshot() })
        val remoteStrategyPlans = allRemoteStrategies.map { it.planId }.toSet()
        strategies.all().filter { it.planId > 0 && it.planId !in protection.plans && it.planId !in protectedRemotePlans && it.planId !in deferredPlans && it.planId !in remoteStrategyPlans }.forEach { strategies.deleteByPlanId(it.planId) }
        strategies.upsertRemote(allRemoteStrategies.filterNot { it.planId in protection.plans || it.planId in protectedRemotePlans }.map { it.toSnapshot() })
        schedules.upsertAll(allRemoteSchedules.filterNot { it.id in protection.schedules || it.clientId != null && it.clientId in scheduleKeys }.map { it.toSnapshot() })
        if (remoteJournals != null) {
            val remoteJournalIds = remoteJournals.map { it.id }.toSet()
            journals.all()
                .filter { it.id > 0 && it.id !in remoteJournalIds && it.id !in protection.journals }
                .forEach { journals.delete(it.id) }
            val journalKeys = rows.filter { it.type == "journal_upsert" }
                .mapNotNull { Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()).item.clientId }
                .toSet()
            journals.upsertAll(remoteJournals.filterNot {
                it.id in protection.journals || (it.clientId != null && it.clientId in journalKeys)
            }.map { it.toSnapshot() })
        }
    }

    private suspend fun removePlan(id: Long) {
        store.rememberPlanDeleted(id)
        plans.delete(id)
        strategies.deleteByPlanId(id)
        schedules.markPlanDeleted(id)
        pending.all().filter { it.type == "schedule_upsert" }.forEach { row ->
            val item = Json.decodeFromString<SchedulePendingUpsert>(row.payload.orEmpty())
            if (item.request.linkedPlanId == id) pending.update(row.copy(payload = Json.encodeToString(item.copy(request = item.request.copy(linkedPlanId = null)))))
        }
    }
    private suspend fun removeSchedule(id: Long) {
        schedules.delete(id)
        cancelReminder(id)
    }

    suspend fun approveBulkDeletion(expected: BulkDeletion) = store.scopedTransaction {
        check(bulkDeletion() == expected) { "待清理的记录已变化，请重新确认" }
        metadata(BULK, BULK, Json.encodeToString(expected.copy(approved = true)))
    }

    suspend fun resolve(expected: SyncConfirmation, keepMine: Boolean) {
        val resolved = store.scopedTransaction {
            val activeScope = store.dataScope()
            check(expected.scope.isNotEmpty() && expected.scope == activeScope) {
                "账号已变化，请重新查看冲突记录"
            }
            val row = pending.byClientId("conflict:${expected.key}") ?: return@scopedTransaction false
            if (row.scope != activeScope) return@scopedTransaction false
            val old = decodeConfirmation(row)
            val remote = SyncPullResponse(
                listOfNotNull(old.remotePlan),
                listOfNotNull(old.remoteSchedule),
                listOfNotNull(old.remoteStrategy),
                journals = listOfNotNull(old.remoteJournal),
            )
            val current = capture(old.kind, old.id, remote)
            if (old.scope != activeScope || old != expected || current != old) {
                metadata(CONFLICT, row.clientId, Json.encodeToString(current))
                return@scopedTransaction false
            }
            pending.delete(old.intentIds)
            pending.deleteByClientId(row.clientId)
            pending.deleteByClientId("local-confirmation:${old.kind}:${old.id}")
            if (old.kind == "plan") pending.deleteByClientId("local-confirmation:strategy:${old.id}")
            if (!keepMine) {
                when (old.kind) {
                    "plan" -> {
                        if (old.remoteDeleted) removePlan(old.id)
                        else { plans.delete(old.id); strategies.deleteByPlanId(old.id) }
                        old.remotePlan?.let { plans.upsertAll(listOf(it.toSnapshot())) }
                        old.remoteStrategy?.let { strategies.upsertRemote(listOf(it.toSnapshot())) }
                    }
                    "journal" -> {
                        val remoteRow = old.remoteJournal
                        if (remoteRow != null) journals.upsertAll(listOf(remoteRow.toSnapshot()))
                        else journals.delete(old.id)
                    }
                    else -> {
                        removeSchedule(old.id)
                        old.remoteSchedule?.let { schedules.upsertAll(listOf(it.toSnapshot())) }
                    }
                }
            } else if (old.deleting) {
                if (!old.remoteDeleted) {
                    when (old.kind) {
                        "plan" -> {
                            plans.upsertAll(listOf((old.localPlan ?: requireNotNull(old.remotePlan).toSnapshot()).copy(version = old.remotePlan?.version)))
                            old.localStrategy?.let { strategies.upsertAll(listOf(it)) }
                            store.deletePlan(old.id)
                        }
                        "journal" -> {
                            val remoteRow = requireNotNull(old.remoteJournal)
                            journals.upsertAll(listOf((old.localJournal ?: remoteRow.toSnapshot()).copy(status = 1, version = remoteRow.version)))
                            store.softDeleteJournal(old.id)
                        }
                        else -> {
                            schedules.upsertAll(listOf((old.localSchedule ?: requireNotNull(old.remoteSchedule).toSnapshot()).copy(version = requireNotNull(old.remoteSchedule).version)))
                            store.enqueueScheduleDelete(old.id)
                        }
                    }
                }
            } else if (old.kind == "journal") {
                val local = requireNotNull(old.localJournal) { "本机版本缺失，已保留确认状态" }
                val tags = com.oriva.app.api.JournalRules.parseTagsJson(local.tagsJson)
                if (old.remoteDeleted) {
                    old.remoteJournal?.let { journals.upsertAll(listOf(it.toSnapshot())) } ?: journals.delete(old.id)
                    store.saveJournalChange(local.entryDate, local.mood, tags, local.content, id = null)
                } else {
                    val version = old.remoteJournal?.version ?: local.version
                    journals.upsertAll(listOf(local.copy(status = 1, version = version)))
                    store.saveJournalChange(local.entryDate, local.mood, tags, local.content, id = old.id)
                }
            } else if (old.kind == "plan") {
                val local = requireNotNull(old.localPlan) { "本机版本缺失，已保留确认状态" }
                val id = if (old.remoteDeleted) newLocalId() else old.id
                plans.delete(old.id)
                strategies.deleteByPlanId(old.id)
                // A deleted plan restored as a new creation retains local linked schedules.
                if (id != old.id) {
                    store.moveRestoredPlanRecords(old.id, id)
                    schedules.replaceLinkedPlanId(old.id, id)
                    pending.all().filter { it.type == "schedule_upsert" }.forEach { queued ->
                        val item = Json.decodeFromString<SchedulePendingUpsert>(queued.payload.orEmpty())
                        if (item.request.linkedPlanId == old.id) pending.update(queued.copy(payload = Json.encodeToString(item.copy(request = item.request.copy(linkedPlanId = id)))))
                    }
                }
                // The choice is the complete displayed version, including execution settings.
                val strategy = old.localStrategy?.copy(planId = id, version = old.remoteStrategy?.version)
                    ?: old.remoteStrategy?.let { StrategySnapshotEntity(it.id,id,null,null,false,false,it.version) }
                store.updateLocalPlan(local.copy(id = id, version = old.remotePlan?.version), strategy = strategy)
            } else {
                val local = requireNotNull(old.localSchedule) { "本机版本缺失，已保留确认状态" }
                val id = if (old.remoteDeleted) newLocalId() else old.id
                if (id != old.id) store.rememberRestoredSchedule(old.id, id)
                schedules.delete(old.id)
                cancelReminder(old.id)
                val restored = local.copy(id = id, version = old.remoteSchedule?.version ?: 0)
                store.saveScheduleChange(restored, restored.toRequest())
            }
            true
        }
        check(resolved) { "内容已更新，请重新查看两边的版本后确认" }
    }

    companion object {
        const val CONFLICT = "sync_conflict"
        const val BULK = "bulk_delete"
        private fun newLocalId() = -(UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE).coerceAtLeast(1)
    }
}

internal fun SyncStrategyView.toSnapshot() = StrategySnapshotEntity(id,planId,null,whitelistApps,autoDnd,notifySilence,version)
internal fun SyncScheduleView.toSnapshot() = ScheduleSnapshotEntity(id,userId,title,startDate,startTime,endDate,endTime,allDay,location,note,remindAdvanceMin,repeatRule,linkedPlanId,false,tzId,status,version,locationLat=locationLat,locationLon=locationLon,deletedAt=deletedAt)
internal fun SyncJournalView.toSnapshot() = JournalSnapshotEntity(
    id = id,
    userId = userId,
    clientId = clientId,
    entryDate = entryDate,
    mood = mood,
    tagsJson = tags.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) },
    content = content,
    status = status,
    version = version,
    createdAt = createdAt,
    updatedAt = updatedAt,
    deletedAt = deletedAt,
)
private fun reconstructJournalSnapshot(
    queued: JournalPendingUpsert,
    scope: String,
    targetId: Long = queued.localId,
    clientIdOverride: String? = null,
) = JournalSnapshotEntity(
    id = targetId,
    userId = scopeOwner(scope),
    clientId = clientIdOverride ?: queued.item.clientId,
    entryDate = queued.item.entryDate,
    mood = queued.item.mood,
    tagsJson = queued.item.tags.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) },
    content = queued.item.content,
    status = queued.item.status,
    version = queued.baseVersion ?: 0L,
    scope = scope,
)

private fun canDropZeroStatusPending(queued: JournalPendingUpsert, remote: SyncJournalView): Boolean =
    queued.item.status == 0 && !(queued.item.operation == "PURGE" && remote.deletedAt != null)

private fun sameJournalContent(item: SyncJournalItem, remote: SyncJournalView): Boolean =
    item.entryDate == remote.entryDate &&
        item.mood == remote.mood &&
        item.tags == remote.tags &&
        item.content == remote.content &&
        item.status == remote.status

internal fun ScheduleSnapshotEntity.toRequest() = ScheduleUpsertRequest(title,startDate,startTime,endDate,endTime,allDay,location,note,remindAdvanceMin,repeatRule,linkedPlanId,tzId,locationLat=locationLat,locationLon=locationLon)
