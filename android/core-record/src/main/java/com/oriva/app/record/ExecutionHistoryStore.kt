package com.oriva.app.record

import com.oriva.app.api.HostApplication
import com.oriva.app.api.JournalRules
import com.oriva.app.api.dto.ExecutionRecordDto
import com.oriva.app.api.dto.ExecutionRecordRequest
import com.oriva.app.api.dto.RecordHistoryPage
import com.oriva.app.api.dto.RhythmBehavior
import com.oriva.app.api.dto.SyncJournalItem
import com.oriva.app.api.dto.UnlockRecordDto
import com.oriva.app.api.dto.UnlockRecordRequest
import com.oriva.app.api.dto.ViolationRecordRequest
import com.oriva.app.record.entity.BehaviorHistoryEntity
import com.oriva.app.record.entity.ExecutionHistoryEntity
import com.oriva.app.record.entity.JournalSnapshotEntity
import com.oriva.app.record.entity.PendingRecordEntity
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.app.record.entity.RecordHistoryCursor
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.UUID

/**
 * Local store for occurrences, execution/unlock/behavior history, pending telemetry, aggregates, and guest merge.
 */
internal class ExecutionHistoryStore(
    private val runner: RecordScopeRunner,
    private val planStore: PlanStrategyLocalStore,
) {
    private val database get() = runner.database
    private val planDao get() = runner.planDao
    private val scheduleDao get() = runner.scheduleDao
    private val journalDao get() = runner.journalDao
    private val userPluginDao get() = runner.userPluginDao
    private val pluginRecordDao get() = runner.pluginRecordDao
    private val pendingDao get() = runner.pendingDao
    private val aggregateDao get() = runner.aggregateDao
    private val historyDao get() = runner.historyDao
    private val behaviorHistoryDao get() = runner.behaviorHistoryDao
    private val typeDao get() = runner.typeDao
    private val retention = BehaviorRetentionPolicy()

    /** No pruning yet: retain all execution history (including at least the required 13 months). */
    suspend fun executionHistory(scope: String = runner.dataScope()): List<ExecutionRecordDto> = runner.scopedTransaction {
        runner.seedLegacyHistory()
        historyDao.all(scope).filter { it.type == "execution" }.map {
            ExecutionRecordDto(it.serverId, it.planId, it.deviceId, it.planDate, it.status, it.startedAt, it.endedAt, it.clientId)
        }
    }

    /** Bounded, scoped display read. No migration, record creation, or scheduler mutation. */
    suspend fun executionHistoryForDates(fromDate: String, throughDate: String): List<ExecutionHistoryEntity> =
        runner.scopedTransaction { historyDao.forDates(runner.dataScope(), fromDate, throughDate) }

    suspend fun unlockHistory(scope: String = runner.dataScope()): List<UnlockRecordDto> = runner.scopedTransaction {
        runner.seedLegacyHistory()
        historyDao.all(scope).filter { it.type == "unlock" }.map {
            UnlockRecordDto(it.serverId, it.planId, it.unlockAt, it.method, it.clientId)
        }
    }

    suspend fun behaviorHistory(): List<RhythmBehavior> = runner.scopedTransaction {
        behaviorHistoryDao.all(runner.dataScope()).map { Json.decodeFromString<RhythmBehavior>(it.payload) }
    }

    suspend fun historyCursor(): RecordHistoryCursor = sampleHistoryCursor(
        scopedTransaction = { block -> runner.scopedTransaction { block() } },
        dataScope = runner::dataScope,
        loadCursor = historyDao::cursor,
    )

    suspend fun mergeHistory(page: RecordHistoryPage) = runner.scopedTransaction {
        val scope = runner.dataScope()
        val localKeys = historyDao.all(scope).filter { it.localOrigin }.mapTo(mutableSetOf()) { it.key }
        val incoming = page.executions.map { e ->
            ExecutionHistoryEntity(scope, historyKey("execution", e.clientId, e.id), "execution", e.id, e.planId, e.planDate, e.status, e.startedAt, e.endedAt, clientId = e.clientId, deviceId = e.deviceId)
        } + page.unlocks.map { u ->
            ExecutionHistoryEntity(scope, historyKey("unlock", u.clientId, u.id), "unlock", u.id, u.planId, unlockAt = u.unlockAt, method = u.method, clientId = u.clientId)
        }
        historyDao.upsert(incoming.map { it.copy(localOrigin = it.key in localKeys) })
        val localBehaviorKeys = behaviorHistoryDao.all(scope).filter { it.localOrigin }.mapTo(mutableSetOf()) { it.key }
        behaviorHistoryDao.upsert(page.behaviors.map { row ->
            val key = historyKey("violation", row.clientId, row.id)
            BehaviorHistoryEntity(scope, key, row.planId, row.id, Json.encodeToString(row), key in localBehaviorKeys)
        })
        historyDao.saveCursor(RecordHistoryCursor(scope, page.executionCursor, page.unlockCursor, page.behaviorCursor))
    }

    private suspend fun moveBehaviorScope(source: String, destination: String) {
        behaviorHistoryDao.all(source).forEach { behaviorHistoryDao.insert(it.copy(scope = destination)) }
        behaviorHistoryDao.deleteScope(source)
    }

    private suspend fun mapBehaviorPlan(oldId: Long, newId: Long) {
        behaviorHistoryDao.upsert(behaviorHistoryDao.all(runner.dataScope()).filter { it.planId == oldId }.map { row ->
            val payload = Json.decodeFromString<RhythmBehavior>(row.payload).copy(planId = newId)
            row.copy(planId = newId, payload = Json.encodeToString(payload))
        })
    }

    /** Registration binds previously unowned local history once, alongside the existing data owner. */
    suspend fun claimUnownedHistory(instance: String) = runner.scopedTransaction {
        runner.seedLegacyHistory()
        val destination = runner.dataScope()
        listOf(historyScopeKey("local", null), historyScopeKey(instance, null)).distinct().filter { it != destination }.forEach { source ->
            historyDao.all(source).forEach { historyDao.insert(it.copy(scope = destination)) }
            historyDao.deleteScope(source)
            moveBehaviorScope(source, destination)
        }
    }

    /** Invoke only after the backend explicitly acknowledges the guest merge. */
    suspend fun claimMergedHistory(instance: String, guestId: Long) = runner.scopedTransaction {
        runner.seedLegacyHistory()
        val source = historyScopeKey(instance, guestId)
        val destination = runner.dataScope()
        if (source != destination) {
            historyDao.all(source).forEach { historyDao.insert(it.copy(scope = destination)) }
            historyDao.deleteScope(source)
            moveBehaviorScope(source, destination)
        }
    }

    suspend fun guestContentCount(scopes: List<String>): Int = runner.scopedTransaction {
        scopes.distinct().sumOf { source ->
            database.planSnapshotDao().all(source).size +
                database.scheduleSnapshotDao().all(source).size +
                typeDao.all(source).count { !it.deleted } +
                database.journalSnapshotDao().active(source).size +
                database.userPluginDao().active(source).size +
                database.pluginRecordDao().all(source).count { !it.deleted }
        }
    }

    /** Session owner invokes this only after a successful server merge (including local-only guests). */
    suspend fun acceptGuestData(scopes: List<String>) = runner.scopedTransaction {
        val destination = runner.dataScope()
        val owner = scopeOwner(destination)
        for (source in scopes.distinct().filter { it != destination }) {
            val sourcePlans = database.planSnapshotDao().all(source)
            val sourceSchedules = database.scheduleSnapshotDao().all(source)
            val destinationTypes = typeDao.all(destination).associateBy { it.typeKey }
            typeDao.all(source).forEach { type ->
                val existing = destinationTypes[type.typeKey]
                if (existing == null || type.deleted && !existing.deleted) typeDao.upsert(listOf(type.copy(scope = destination)))
            }
            typeDao.clear(source)
            val destPlugins = userPluginDao.all().associateBy { it.pluginId }
            database.userPluginDao().all(source).forEach { row ->
                if (row.pluginId !in destPlugins) userPluginDao.upsertAll(listOf(row.copy(scope = destination)))
            }
            database.userPluginDao().deleteScope(source)
            val destRecords = pluginRecordDao.all().associateBy { it.pluginId to it.recordKey }
            database.pluginRecordDao().all(source).forEach { row ->
                if ((row.pluginId to row.recordKey) !in destRecords) pluginRecordDao.upsertAll(listOf(row.copy(scope = destination)))
            }
            database.pluginRecordDao().deleteScope(source)
            val destPlanIds = planDao.all().mapTo(mutableSetOf()) { it.id }
            val destScheduleIds = scheduleDao.all().mapTo(mutableSetOf()) { it.id }
            check(sourcePlans.none { it.id > 0 && it.id in destPlanIds } &&
                sourceSchedules.none { it.id > 0 && it.id in destScheduleIds }) { "合并身份冲突，游客内容已保留" }
            val sql = database.openHelper.writableDatabase
            OrivaDatabase.remapCollidingNegativeIds(sql, source, destination)
            OrivaDatabase.updateSyncConflictScopes(sql, source, destination)
            check(database.planSnapshotDao().all(source).none { it.id in destPlanIds } &&
                database.scheduleSnapshotDao().all(source).none { it.id in destScheduleIds }) { "合并身份冲突，游客内容已保留" }
            reconcileGuestJournalsBeforeMove(source)
            moveGuestTables(sql, source, destination, owner)
            historyDao.all(source).forEach { historyDao.insert(it.copy(scope = destination)) }
            historyDao.deleteScope(source)
            moveBehaviorScope(source, destination)
        }
        historyDao.saveCursor(RecordHistoryCursor(destination))
        typeDao.all(destination).filter { it.deleted }.forEach { planStore.reassignPlanType(it.typeKey, enqueue = false) }
    }

    private suspend fun reconcileGuestJournalsBeforeMove(source: String) {
        val srcJournalDao = database.journalSnapshotDao()
        val srcPendingDao = database.pendingRecordDao()
        val sourceJournals = srcJournalDao.all(source)
        val destJournals = journalDao.all()
        val destPending = pendingDao.all()
        val sourcePendingLocalIds = srcPendingDao.all(source)
            .filter { it.type == "journal_upsert" }
            .map { Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()).localId }
            .toSet()
        val destPendingLocalIds = destPending
            .filter { it.type == "journal_upsert" }
            .map { Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()).localId }
            .toSet()
        val usedIds = (destJournals.map { it.id } + sourceJournals.map { it.id }).toMutableSet()
        val usedClientIds = (destJournals.mapNotNull { it.clientId } + sourceJournals.mapNotNull { it.clientId }).toMutableSet()

        fun nextUniqueLocalId(): Long {
            var candidate: Long
            do {
                candidate = -(UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE).coerceAtLeast(1L)
            } while (!usedIds.add(candidate))
            return candidate
        }

        fun nextUniqueClientId(): String {
            var candidate: String
            do {
                candidate = "journal-${UUID.randomUUID()}"
            } while (!usedClientIds.add(candidate))
            return candidate
        }

        fun sameJournalContent(a: JournalSnapshotEntity, b: JournalSnapshotEntity): Boolean =
            a.entryDate == b.entryDate &&
                a.mood == b.mood &&
                JournalRules.parseTagsJson(a.tagsJson) == JournalRules.parseTagsJson(b.tagsJson) &&
                a.content == b.content &&
                a.status == b.status

        for (guest in sourceJournals) {
            val byId = destJournals.firstOrNull { it.id == guest.id }
            val byClientId = guest.clientId?.takeIf { it.isNotBlank() }?.let { cid -> destJournals.firstOrNull { it.clientId == cid } }
            val match = byId ?: byClientId ?: continue
            val dualPendingEdit = guest.id in sourcePendingLocalIds && match.id in destPendingLocalIds
            val equivalentPositive = !dualPendingEdit && guest.id > 0 && match.id > 0 && sameJournalContent(guest, match)
            if (equivalentPositive) {
                srcJournalDao.delete(source, guest.id)
                srcPendingDao.all(source).forEach { row ->
                    when (row.type) {
                        "journal_upsert" -> {
                            val q = Json.decodeFromString<JournalPendingUpsert>(row.payload.orEmpty())
                            if (q.localId == guest.id) {
                                val updated = q.copy(
                                    localId = match.id,
                                    baseVersion = match.version,
                                    item = q.item.copy(id = match.id, baseVersion = match.version, clientId = match.clientId ?: q.item.clientId),
                                )
                                srcPendingDao.update(row.copy(payload = Json.encodeToString(updated)))
                            }
                        }
                        "journal_identity" -> if (row.planId == guest.id) srcPendingDao.update(row.copy(planId = match.id))
                        "local_confirmation" -> if (row.clientId == runner.confirmationKey("journal", guest.id)) {
                            srcPendingDao.delete(source, listOf(row.id))
                        }
                        "sync_conflict" -> if (row.clientId == "conflict:journal:${guest.id}") {
                            srcPendingDao.delete(source, listOf(row.id))
                        }
                    }
                }
            } else if (dualPendingEdit || guest.id == match.id || (guest.id < 0 && byClientId != null)) {
                val targetId = if (dualPendingEdit || guest.id == match.id) nextUniqueLocalId() else guest.id
                val targetClientId = if (dualPendingEdit || guest.clientId == null || byClientId != null) nextUniqueClientId() else guest.clientId
                val updatedGuest = guest.copy(
                    id = targetId,
                    clientId = targetClientId,
                    version = if (targetId < 0) 0L else guest.version,
                )
                srcJournalDao.delete(source, guest.id)
                srcJournalDao.upsertAll(listOf(updatedGuest))
                var hadPendingUpsert = false
                srcPendingDao.all(source).forEach { row ->
                    when (row.type) {
                        "journal_upsert" -> {
                            val q = Json.decodeFromString<JournalPendingUpsert>(row.payload.orEmpty())
                            if (q.localId == guest.id) {
                                hadPendingUpsert = true
                                val updated = q.copy(
                                    localId = targetId,
                                    baseVersion = if (targetId < 0) null else q.baseVersion,
                                    item = q.item.copy(
                                        id = targetId.takeIf { it > 0 },
                                        baseVersion = if (targetId < 0) null else q.baseVersion,
                                        clientId = targetClientId,
                                    ),
                                )
                                srcPendingDao.update(row.copy(payload = Json.encodeToString(updated)))
                            }
                        }
                        "journal_attempted" -> if (row.payload == guest.id.toString()) {
                            srcPendingDao.update(row.copy(clientId = "journal-attempted:$targetClientId", payload = targetId.toString()))
                        }
                        "journal_identity", "local_confirmation", "sync_conflict" -> {
                            if (row.planId == guest.id || row.clientId == "conflict:journal:${guest.id}") {
                                srcPendingDao.delete(source, listOf(row.id))
                            }
                        }
                    }
                }
                if (!hadPendingUpsert && guest.id > 0 && targetId < 0) {
                    val syncItem = SyncJournalItem(
                        id = null,
                        baseVersion = null,
                        clientId = targetClientId,
                        entryDate = updatedGuest.entryDate,
                        mood = updatedGuest.mood,
                        tags = JournalRules.parseTagsJson(updatedGuest.tagsJson),
                        content = updatedGuest.content,
                        status = updatedGuest.status,
                    )
                    srcPendingDao.insert(
                        PendingRecordEntity(
                            scope = source,
                            type = "journal_upsert",
                            planId = null,
                            clientId = "journal-${UUID.randomUUID()}",
                            payload = Json.encodeToString(JournalPendingUpsert(targetId, null, syncItem)),
                        )
                    )
                }
            }
        }
        val metaTypes = setOf("journal_identity", "journal_attempted", "local_confirmation", "sync_conflict", "history_seed", "bulk_delete")
        val destMetadataClientIds = destPending.filter { it.type in metaTypes }.map { it.clientId }.toSet()
        val duplicateIds = srcPendingDao.all(source).filter { it.type in metaTypes && it.clientId in destMetadataClientIds }.map { it.id }
        if (duplicateIds.isNotEmpty()) {
            srcPendingDao.delete(source, duplicateIds)
        }
    }

    suspend fun activeExecution(planId: Long): ExecutionRecordRequest? = runner.scopedTransaction {
        runner.seedLegacyHistory()
        val id = runner.resolvePlanId(planId)
        val rows = historyDao.all(runner.dataScope()).filter { it.type == "execution" && it.planId == id && it.localOrigin }
        rows.filter { it.status == 0 && rows.none { end -> end.clientId == it.clientId?.removeSuffix("-start") + "-end" && end.status in listOf(1, 2, 3) } }
            .maxByOrNull { it.startedAt.orEmpty() }?.let { ExecutionRecordRequest(id, it.planDate.orEmpty(), 0, it.startedAt, clientId = requireNotNull(it.clientId)) }
    }

    /** Read-only eligibility used when releasing quiet effects in favour of another active plan. */
    suspend fun canBeginOccurrence(planId: Long, nowMillis: Long): Boolean = runner.scopedTransaction {
        eligibleOccurrence(planId, nowMillis) != null
    }

    private suspend fun eligibleOccurrence(planId: Long, nowMillis: Long): PlanSnapshotEntity? {
        val plan = planStore.plan(planId) ?: return null
        val clock = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val minutes = clock.get(Calendar.HOUR_OF_DAY) * 60 + clock.get(Calendar.MINUTE)
        val day = OccurrenceDate.from(clock)
        if (!PlanOccurrence.isActive(plan, minutes, day)) return null
        val date = PlanOccurrence.occurrenceDate(plan, minutes, day)
        runner.seedLegacyHistory()
        return plan.takeUnless {
            historyDao.all(runner.dataScope()).any {
                it.type == "execution" && it.localOrigin && it.planId == plan.id &&
                    it.planDate == date && it.status in listOf(1, 2)
            }
        }
    }

    suspend fun beginOccurrence(planId: Long, nowMillis: Long): Boolean = runner.scopedTransaction {
        val plan = eligibleOccurrence(planId, nowMillis) ?: return@scopedTransaction false
        val start = RecordEventFactory().executionStarted(plan, nowMillis).copy(clientId = "exec-${UUID.randomUUID()}-start")
        activeExecution(planId)?.let {
            if (it.planDate == start.planDate) return@scopedTransaction true
            finishOccurrence(planId, nowMillis)
        }
        enqueueExecution(start)
        true
    }

    suspend fun setPlanEnabled(planId: Long, enabled: Boolean, nowMillis: Long): Unit = runner.scopedTransaction {
        val current = checkNotNull(planStore.plan(planId)) { "计划已不存在" }
        val status = if (enabled) 1 else 0
        if (current.status != status) planStore.updateLocalPlan(current.copy(status = status, statusLog = appendStatus(current.statusLog, nowMillis, status)))
    }

    suspend fun endOccurrence(planId: Long, nowMillis: Long, endEntirePlan: Boolean, method: String): Boolean = runner.scopedTransaction {
        val current = planStore.plan(planId) ?: return@scopedTransaction false
        val clock = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val minutes = clock.get(Calendar.HOUR_OF_DAY) * 60 + clock.get(Calendar.MINUTE)
        if (current.status != 1 || !PlanOccurrence.isWithinOccurrence(current, minutes, OccurrenceDate.from(clock))) return@scopedTransaction false
        val expected = RecordEventFactory().executionStarted(current, nowMillis).copy(clientId = "exec-${UUID.randomUUID()}-start")
        runner.seedLegacyHistory()
        if (current.endedOccurrenceDate == expected.planDate || historyDao.all(runner.dataScope()).any {
                it.type == "execution" && it.localOrigin && it.planId == current.id && it.planDate == expected.planDate && it.status in listOf(1, 2)
            }
        ) return@scopedTransaction false
        val previous = activeExecution(planId)
        if (previous != null && previous.planDate != expected.planDate) finishOccurrence(planId, nowMillis)
        val start = previous?.takeIf { it.planDate == expected.planDate } ?: expected.also { enqueueExecution(it) }
        enqueueExecution(terminal(current, start, nowMillis, false))
        enqueueUnlock(RecordEventFactory().unlock(current.id, nowMillis, method).copy(clientId = "${start.clientId}-unlock"))
        planStore.updateLocalPlan(
            current.copy(
                endedOccurrenceDate = start.planDate,
                status = if (endEntirePlan) 0 else 1,
                statusLog = if (endEntirePlan) appendStatus(current.statusLog, nowMillis, 0) else current.statusLog,
            )
        )
        true
    }

    suspend fun finishOccurrence(planId: Long, nowMillis: Long): Boolean = runner.scopedTransaction {
        val current = planStore.plan(planId) ?: return@scopedTransaction false
        val start = activeExecution(planId) ?: return@scopedTransaction false
        val scheduledEnd = occurrenceEndMillis(current, start.planDate)
        val completed = current.status == 1 && nowMillis >= scheduledEnd
        enqueueExecution(terminal(current, start, if (completed) scheduledEnd else nowMillis, completed))
        true
    }

    private fun terminal(plan: PlanSnapshotEntity, start: ExecutionRecordRequest, now: Long, completed: Boolean) =
        RecordEventFactory().executionEnded(plan, now, completed).copy(
            planDate = start.planDate,
            startedAt = start.startedAt,
            clientId = start.clientId.removeSuffix("-start") + "-end",
        )

    private fun occurrenceEndMillis(plan: PlanSnapshotEntity, date: String): Long {
        val end = requireNotNull(plan.endTime).take(5)
        val parsed = requireNotNull(SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).parse("$date $end"))
        return Calendar.getInstance().apply {
            time = parsed
            if (end < requireNotNull(plan.startTime).take(5)) add(Calendar.DAY_OF_MONTH, 1)
        }.timeInMillis
    }

    suspend fun enqueueExecution(req: ExecutionRecordRequest) {
        insertPending(
            PendingRecordEntity(
                type = "execution",
                planId = req.planId,
                planDate = req.planDate,
                status = req.status,
                startedAt = req.startedAt,
                endedAt = req.endedAt,
                clientId = req.clientId,
            )
        )
    }

    suspend fun enqueueViolation(req: ViolationRecordRequest) {
        if (HostApplication.owns(req.packageName)) return
        insertPending(
            PendingRecordEntity(
                type = "violation",
                planId = req.planId,
                recordAt = req.recordAt,
                appName = req.appName,
                packageName = req.packageName,
                startedAt = req.startedAt,
                endedAt = req.endedAt,
                durationMs = req.durationMs,
                sourceLevel = req.sourceLevel,
                clientId = req.clientId,
            )
        )
    }

    suspend fun enqueueUnlock(req: UnlockRecordRequest) {
        insertPending(
            PendingRecordEntity(
                type = "unlock",
                planId = req.planId,
                unlockAt = req.unlockAt,
                method = req.method,
                clientId = req.clientId,
            )
        )
    }

    suspend fun pending(): List<PendingRecordEntity> = runner.scopedTransaction {
        val rows = pendingDao.all()
        val blocked = rows.filter { it.type == "sync_conflict" }.map { Json.decodeFromString<SyncConfirmation>(it.payload.orEmpty()).key }.toSet()
        rows.filterNot { it.type in METADATA_TYPES || it.syncEntityKey() in blocked }
    }

    suspend fun pendingById(id: Long): PendingRecordEntity? = runner.scopedTransaction {
        val row = pendingDao.byId(id) ?: return@scopedTransaction null
        if (row.type in METADATA_TYPES) return@scopedTransaction null
        val key = row.syncEntityKey()
        row.takeUnless { key != null && pendingDao.byClientId("conflict:$key") != null }
    }

    suspend fun moveRestoredPlanRecords(oldId: Long, newId: Long) {
        historyDao.mapPlan(runner.dataScope(), oldId, newId)
        mapBehaviorPlan(oldId, newId)
        pendingDao.insert(PendingRecordEntity(type = "plan_restoration", planId = newId, clientId = "plan-restoration:$oldId", payload = oldId.toString()))
        pendingDao.all().filter { it.planId == oldId && it.type in setOf("execution", "violation", "unlock") }.forEach {
            pendingDao.update(it.copy(planId = newId))
        }
        aggregateDao.all().filter { it.planId == oldId }.forEach { aggregateDao.upsertAll(listOf(it.copy(planId = newId))) }
        aggregateDao.deleteByPlanId(oldId)
    }

    suspend fun behaviorAggregates() = aggregateDao.all()

    suspend fun removePending(ids: List<Long>) = pendingDao.delete(ids)

    private suspend fun insertPending(record: PendingRecordEntity) = runner.scopedTransaction {
        runner.seedLegacyHistory()
        if (pendingDao.countByClientId(record.clientId) != 0) return@scopedTransaction
        // Resolve under the same Room transaction as insertion and aggregation.
        val canonical = record.copy(planId = record.planId?.let { runner.resolvePlanId(it) })
        pendingDao.insert(canonical)
        if (canonical.type in setOf("execution", "unlock")) historyDao.insert(canonical.toHistory(runner.dataScope()))
        if (canonical.type == "violation") {
            val behavior = RhythmBehavior(
                clientId = canonical.clientId, planId = requireNotNull(canonical.planId),
                recordAt = canonical.recordAt, appName = canonical.appName, packageName = canonical.packageName,
                startedAt = canonical.startedAt, endedAt = canonical.endedAt, durationMs = canonical.durationMs, sourceLevel = canonical.sourceLevel,
            )
            behaviorHistoryDao.insert(
                BehaviorHistoryEntity(
                    runner.dataScope(),
                    historyKey("violation", behavior.clientId, 0), behavior.planId, 0, Json.encodeToString(behavior), true,
                )
            )
        }
        val duration = canonical.durationMs
        val packageName = canonical.packageName
        if (canonical.type == "violation" && duration != null && packageName != null) {
            aggregateDao.add(
                planId = requireNotNull(canonical.planId),
                packageName = packageName,
                sourceLevel = canonical.sourceLevel ?: ObservationSource.ACCESSIBILITY.name,
                durationMs = duration,
                endedAt = canonical.endedAt,
            )
            val expiredIds = retention.idsToDelete(pendingDao.behaviorDetails(), System.currentTimeMillis())
            if (expiredIds.isNotEmpty()) pendingDao.delete(expiredIds)
        }
    }

    companion object {
        internal fun moveGuestTables(
            sql: androidx.sqlite.db.SupportSQLiteDatabase,
            source: String,
            destination: String,
            owner: Long,
        ) {
            listOf("plan_snapshot", "schedule_snapshot", "journal_snapshot").forEach {
                sql.execSQL("UPDATE $it SET scope=?,userId=? WHERE scope=?", arrayOf(destination, owner, source))
            }
            listOf("strategy_snapshot", "pending_record", "behavior_aggregate").forEach {
                sql.execSQL("UPDATE $it SET scope=? WHERE scope=?", arrayOf(destination, source))
            }
        }

        internal fun remapAndMoveGuestTables(
            sql: androidx.sqlite.db.SupportSQLiteDatabase,
            source: String,
            destination: String,
            owner: Long,
        ) {
            OrivaDatabase.remapCollidingNegativeIds(sql, source, destination)
            OrivaDatabase.updateSyncConflictScopes(sql, source, destination)
            moveGuestTables(sql, source, destination, owner)
        }

        internal suspend fun sampleHistoryCursor(
            scopedTransaction: suspend (suspend () -> com.oriva.app.record.entity.RecordHistoryCursor) -> com.oriva.app.record.entity.RecordHistoryCursor,
            dataScope: () -> String,
            loadCursor: suspend (String) -> com.oriva.app.record.entity.RecordHistoryCursor?,
        ): com.oriva.app.record.entity.RecordHistoryCursor = scopedTransaction {
            val scope = dataScope()
            loadCursor(scope) ?: com.oriva.app.record.entity.RecordHistoryCursor(scope)
        }

        private val METADATA_TYPES = setOf(
            "plan_identity", "schedule_identity", "journal_identity", "journal_attempted",
            "local_confirmation", "sync_conflict", "bulk_delete",
            "plan_restoration", "schedule_restoration", "history_seed",
        )
    }
}
