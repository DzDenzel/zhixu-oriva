package com.oriva.app.sync

import com.oriva.app.api.OrivaApi
import com.oriva.app.api.dto.*
import com.oriva.app.record.*
import com.oriva.app.record.entity.PendingRecordEntity
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Existing sync owner drains the durable queue; failed entities never overtake their own intents. */
class SyncClient(private val api: OrivaApi, private val recordStore: RecordStore, private val owner: () -> Long? = { null }, private val beforePlanMapping: suspend (Long, Long) -> Unit = { _, _ -> }) {
    suspend fun pull(): SyncPullResponse? = transferMutex.withLock {
        val response = api.syncPull()
        check(response.code == 0) { "同步服务返回失败" }
        val data = checkNotNull(response.data) { "同步快照缺失" }
        validateSnapshot(data)
        recordStore.saveSnapshots(
            plans = requireNotNull(data.plans),
            strategies = requireNotNull(data.strategies),
            schedules = requireNotNull(data.schedules),
            planTypes = data.planTypes.orEmpty(),
            journals = data.journals,
            userPlugins = data.userPlugins,
            pluginRecords = data.pluginRecords,
            deletedPlans = data.deletedPlans.orEmpty(),
            deletedStrategies = data.deletedStrategies.orEmpty(),
            deletedSchedules = data.deletedSchedules.orEmpty(),
        )
        data
    }

    suspend fun pullHistory() = transferMutex.withLock {
        do {
            val cursor = recordStore.historyCursor()
            val response = api.recordHistory(cursor.executionId, cursor.unlockId, behaviorAfterId = cursor.behaviorId)
            check(response.code == 0) { "执行历史同步失败" }
            val page = checkNotNull(response.data)
            check(page.executionCursor >= cursor.executionId && page.unlockCursor >= cursor.unlockId && page.behaviorCursor >= cursor.behaviorId)
            check(page.executions.all { it.id > cursor.executionId && it.id <= page.executionCursor } &&
                page.unlocks.all { it.id > cursor.unlockId && it.id <= page.unlockCursor } &&
                page.behaviors.all { it.id > cursor.behaviorId && it.id <= page.behaviorCursor }) { "执行历史游标无效" }
            check(!page.hasMore || page.executionCursor > cursor.executionId || page.unlockCursor > cursor.unlockId || page.behaviorCursor > cursor.behaviorId) { "执行历史游标未推进" }
            recordStore.mergeHistory(page)
        } while (page.hasMore)
    }

    suspend fun pushPendingRecords() = transferMutex.withLock {
        recordStore.prepareOutbox()
        val blocked = mutableSetOf<String>()
        val processed = mutableSetOf<Pair<Long, Long>>()
        while (true) {
            val pending = recordStore.pending().filterNot { (it.id to it.mutationGeneration()) in processed }
            if (pending.isEmpty()) break
            val creates = pending.filter { it.type == "plan_upsert" && (it.planId ?: 0) < 0 }.groupBy { it.planId }.values.map { rows -> rows.minBy { it.id }.id }.toSet()
            val orderedIds = pending.sortedWith(compareBy<PendingRecordEntity> {
                if (it.type == "plan_type_upsert" && !Json.decodeFromString<SyncPlanTypeItem>(it.payload.orEmpty()).deleted) 0 else if (it.id in creates) 1 else 2
            }.thenBy { it.id }).map { it.id }
            var progressed = false
            for (id in orderedIds) {
                val p = recordStore.pendingById(id) ?: continue
                val sentGeneration = p.id to p.mutationGeneration()
                if (sentGeneration in processed) continue
                processed += sentGeneration
                val entity = p.syncEntityKey() ?: when (p.type) {
                    "plan_type_upsert" -> "planType:${Json.decodeFromString<SyncPlanTypeItem>(p.payload.orEmpty()).typeKey}"
                    "schedule_upsert" -> "schedule:${Json.decodeFromString<SchedulePendingUpsert>(p.payload.orEmpty()).localId}"
                    "schedule_delete" -> "schedule:${p.payload}"
                    "journal_upsert" -> "journal:${Json.decodeFromString<JournalPendingUpsert>(p.payload.orEmpty()).localId}"
                    else -> "plan:${p.planId}"
                }
                if (entity in blocked) continue
                val ok = try { send(p) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { false }
                if (ok) progressed = true else blocked += entity
            }
            if (!progressed) break
        }
        check(recordStore.pending().isEmpty()) { "仍有本地更改或记录未补传" }
    }

    private suspend fun send(p: PendingRecordEntity): Boolean = when (p.type) {
        "plan_type_upsert" -> {
            val item = Json.decodeFromString<SyncPlanTypeItem>(p.payload.orEmpty())
            val response = api.syncPush(SyncPushRequest(planTypes = listOf(item)))
            val result = response.data?.results?.singleOrNull()
            if (response.code == 0 && result?.ok == true && result.key == "planType:${item.typeKey}" && result.clientId == item.mutationId && result.version != null && requireNotNull(result.version) >= 0) {
                recordStore.acknowledgePlanType(p, requireNotNull(result.version)); true
            } else false
        }
        "plan_upsert" -> {
            val live = recordStore.preparePlanSend(p.id) ?: return true
            val item = Json.decodeFromString<SyncPlanItem>(live.payload.orEmpty())
            val response = api.syncPush(SyncPushRequest(plans = listOf(item)))
            val result = response.data?.results?.singleOrNull()
            val valid = response.code == 0 && result?.ok == true && result.key == "plan:${item.id}" &&
                result.id != null && requireNotNull(result.id) > 0 && result.version != null && requireNotNull(result.version) >= 0 &&
                (item.id == null && result.clientId == item.clientId || item.id != null && result.id == item.id)
            val errCode = result?.code ?: response.code
            if (valid) {
                if (requireNotNull(live.planId) < 0) beforePlanMapping(requireNotNull(live.planId), requireNotNull(result?.id))
                recordStore.acknowledgePlan(live, requireNotNull(result?.id), requireNotNull(result?.version)); true
            } else if (item.id != null) {
                val snap = remoteSnapshot()
                val remote = (snap?.plans.orEmpty() + snap?.deletedPlans.orEmpty()).firstOrNull { it.id == item.id }
                if (remote != null && item.operation != "TRASH" && item.operation != "RESTORE" && item.operation != "PURGE" &&
                    samePlan(item, remote) && remote.version != null && requireNotNull(remote.version) >= 0) {
                    recordStore.acknowledgePlan(live, remote.id, requireNotNull(remote.version)); true
                } else confirmConflict(live, errCode)
            } else if (errCode == 1003) {
                confirmTombstoneDraft(live, kind = "plan")
            } else false
        }
        "strategy_upsert" -> {
            val item = Json.decodeFromString<SyncStrategyItem>(p.payload.orEmpty())
            if (item.planId <= 0) false else {
                val response = api.syncPush(SyncPushRequest(strategies = listOf(item)))
                val result = response.data?.results?.singleOrNull()
                if (response.code == 0 && result?.ok == true && result.key == "strategy:${item.planId}" && result.version != null && requireNotNull(result.version) >= 0) {
                    recordStore.acknowledgeStrategy(p, requireNotNull(result.version)); true
                } else {
                    val snap = remoteSnapshot()
                    val remote = (snap?.strategies.orEmpty() + snap?.deletedStrategies.orEmpty()).firstOrNull { it.planId == item.planId }
                    if (remote != null && sameStrategy(item, remote) && remote.version != null && requireNotNull(remote.version) >= 0) {
                        recordStore.acknowledgeStrategy(p, requireNotNull(remote.version)); true
                    } else confirmConflict(p, result?.code ?: response.code)
                }
            }
        }
        "plan_delete" -> if (requireNotNull(p.planId) <= 0) false else {
            val response = api.deletePlan(requireNotNull(p.planId), p.baseVersion)
            finish(p, response.code == 0) || confirmConflict(p, response.code)
        }
        "schedule_upsert" -> {
            val live = recordStore.prepareScheduleSend(p.id) ?: return true
            val item = Json.decodeFromString<SchedulePendingUpsert>(live.payload.orEmpty())
            if (item.request.linkedPlanId?.let { it <= 0 } == true) false else if (item.operation in setOf("TRASH", "RESTORE", "PURGE")) {
                val syncItem = SyncScheduleItem(
                    id = item.localId.takeIf { it > 0 },
                    baseVersion = item.baseVersion,
                    title = item.request.title,
                    startDate = item.request.startDate,
                    startTime = item.request.startTime,
                    endDate = item.request.endDate,
                    endTime = item.request.endTime,
                    allDay = item.request.allDay,
                    location = item.request.location,
                    note = item.request.note,
                    remindAdvanceMin = item.request.remindAdvanceMin,
                    repeatRule = item.request.repeatRule,
                    linkedPlanId = item.request.linkedPlanId,
                    tzId = item.request.tzId,
                    clientId = item.request.clientId,
                    locationLat = item.request.locationLat,
                    locationLon = item.request.locationLon,
                    operation = item.operation,
                )
                val response = api.syncPush(SyncPushRequest(schedules = listOf(syncItem)))
                val result = response.data?.results?.singleOrNull()
                val valid = response.code == 0 && result?.ok == true && result.key == "schedule:${syncItem.id}" &&
                    result.id != null && requireNotNull(result.id) > 0 && result.version != null && requireNotNull(result.version) >= 0 &&
                    (syncItem.id == null && result.clientId == syncItem.clientId || syncItem.id != null && result.id == syncItem.id)
                val errCode = result?.code ?: response.code
                if (valid) {
                    recordStore.acknowledgeSchedule(live, requireNotNull(result?.id), requireNotNull(result?.version)); true
                } else if (syncItem.id != null) {
                    confirmConflict(live, errCode)
                } else if (errCode == 1003) {
                    confirmTombstoneDraft(live, kind = "schedule")
                } else false
            } else {
                val response = if (item.baseVersion == null) api.createSchedule(item.request)
                else api.updateSchedule(item.localId, requireNotNull(item.baseVersion), item.request)
                val remote = response.data
                if (response.code == 0 && remote != null && remote.id > 0 && requireNotNull(remote.version) >= 0 && (item.baseVersion == null && remote.clientId == item.request.clientId || item.baseVersion != null && remote.id == item.localId)) {
                    recordStore.acknowledgeSchedule(live, remote.id, requireNotNull(remote.version)); true
                } else if (item.baseVersion != null) {
                    val current = remoteSnapshot()?.schedules?.firstOrNull { it.id == item.localId }
                    if (current != null && sameSchedule(item.request, current)) {
                        recordStore.acknowledgeSchedule(live, current.id, current.version); true
                    } else confirmConflict(live, response.code)
                } else if (response.code == 1003) {
                    confirmTombstoneDraft(live, kind = "schedule")
                } else false
            }
        }
        "schedule_delete" -> p.payload?.toLongOrNull()?.let {
            if (it <= 0) false else {
                val response = api.deleteSchedule(it, p.baseVersion)
                finish(p, response.code == 0) || confirmConflict(p, response.code)
            }
        } ?: false
        "journal_upsert" -> {
            val live = recordStore.prepareJournalSend(p.id) ?: return true
            val queued = Json.decodeFromString<JournalPendingUpsert>(live.payload.orEmpty())
            val response = api.syncPush(SyncPushRequest(journals = listOf(queued.item)))
            val result = response.data?.results?.singleOrNull()
            val expectedKey = "journal:${queued.item.id}"
            val valid = response.code == 0 && result?.ok == true && result.key == expectedKey &&
                result.id != null && requireNotNull(result.id) > 0 && result.version != null && requireNotNull(result.version) >= 0 &&
                (queued.item.id == null && result.clientId == queued.item.clientId || queued.item.id != null && result.id == queued.item.id)
            val errCode = result?.code ?: response.code
            if (valid) {
                recordStore.acknowledgeJournal(live, requireNotNull(result?.id), requireNotNull(result?.version), result?.status)
                true
            } else if (queued.item.id != null) {
                val remote = remoteSnapshot()?.journals?.firstOrNull { it.id == queued.item.id }
                if (remote != null && queued.item.operation != "TRASH" && queued.item.operation != "RESTORE" && queued.item.operation != "PURGE" &&
                    sameJournal(queued.item, remote) && remote.version >= 0) {
                    recordStore.acknowledgeJournal(live, remote.id, remote.version, remote.status)
                    true
                } else confirmConflict(live, errCode)
            } else if (errCode == 1003) {
                confirmTombstoneDraft(live, kind = "journal")
            } else false
        }
        "user_plugin_upsert" -> sendUserPlugin(p, allowRebaseRetry = true)
        "plugin_record_upsert" -> sendPluginRecord(p, allowRebaseRetry = true)
        else -> if (p.planId?.let { it <= 0 } == true) false else when (val upload = p.toPendingUpload()) {
            is PendingUpload.Execution -> finish(p, api.reportExecution(upload.request).let { it.code == 0 || it.code == 1003 })
            is PendingUpload.Violation -> finish(p, api.reportViolation(upload.request).let { it.code == 0 || it.code == 1003 })
            is PendingUpload.Unlock -> finish(p, api.reportUnlock(upload.request).let { it.code == 0 || it.code == 1003 })
            null -> false
        }
    }

    private suspend fun confirmTombstoneDraft(row: PendingRecordEntity, kind: String): Boolean {
        val snapshot = remoteSnapshot() ?: return false
        recordStore.markConflict(row, snapshot)
        recordStore.removePending(listOf(row.id))
        when (kind) {
            "plan" -> row.planId?.takeIf { it < 0 }?.let { recordStore.purgePlan(it, row.scope) }
            "schedule" -> Json.decodeFromString<SchedulePendingUpsert>(row.payload.orEmpty()).localId.takeIf { it < 0 }?.let {
                recordStore.purgeSchedule(it, row.scope)
            }
            "journal" -> Json.decodeFromString<JournalPendingUpsert>(row.payload.orEmpty()).localId.takeIf { it < 0 }?.let {
                recordStore.purgeJournal(it, row.scope)
            }
        }
        return true
    }

    private suspend fun sendUserPlugin(p: PendingRecordEntity, allowRebaseRetry: Boolean): Boolean {
        val queued = Json.decodeFromString<UserPluginPendingUpsert>(p.payload.orEmpty())
        val response = api.syncPush(SyncPushRequest(userPlugins = listOf(queued.item)))
        val result = response.data?.results?.singleOrNull()
        val expectedKey = "userPlugin:${queued.item.pluginId}"
        val valid = response.code == 0 && result?.ok == true && result.key == expectedKey &&
            result.version != null && requireNotNull(result.version) >= 0
        if (valid) {
            val version = if (queued.item.deleted && queued.item.baseVersion == null && result?.id == null) {
                null
            } else {
                requireNotNull(result?.version)
            }
            recordStore.acknowledgeUserPlugin(p, version)
            return true
        }
        val code = result?.code ?: response.code
        if (code in setOf(1409, 1003)) {
            val snapshot = remoteSnapshot() ?: return false
            val remote = snapshot.userPlugins?.firstOrNull { it.pluginId == queued.item.pluginId }
            if (remote != null && sameUserPlugin(queued.item, remote) && remote.syncVersion >= 0) {
                recordStore.acknowledgeUserPlugin(p, remote.syncVersion)
                return true
            }
            if (allowRebaseRetry) {
                val rebased = recordStore.rebaseUserPluginPending(p, remote) ?: return false
                return sendUserPlugin(rebased, allowRebaseRetry = false)
            }
        }
        return false
    }

    private suspend fun sendPluginRecord(p: PendingRecordEntity, allowRebaseRetry: Boolean): Boolean {
        val queued = Json.decodeFromString<PluginRecordPendingUpsert>(p.payload.orEmpty())
        val response = api.syncPush(SyncPushRequest(pluginRecords = listOf(queued.item)))
        val result = response.data?.results?.singleOrNull()
        val expectedKey = "pluginRecord:${queued.item.pluginId}:${queued.item.recordKey}"
        val valid = response.code == 0 && result?.ok == true && result.key == expectedKey &&
            result.version != null && requireNotNull(result.version) >= 0
        if (valid) {
            recordStore.acknowledgePluginRecord(p, requireNotNull(result?.version))
            return true
        }
        val code = result?.code ?: response.code
        if (code in setOf(1409, 1003)) {
            val snapshot = remoteSnapshot() ?: return false
            val remote = snapshot.pluginRecords?.firstOrNull {
                it.pluginId == queued.item.pluginId && it.recordKey == queued.item.recordKey
            }
            if (remote != null && samePluginRecord(queued.item, remote) && remote.version >= 0) {
                recordStore.acknowledgePluginRecord(p, remote.version)
                return true
            }
            if (allowRebaseRetry) {
                recordStore.rebasePluginRecordPending(p, remote)
                val rebased = recordStore.pendingById(p.id) ?: return false
                return sendPluginRecord(rebased, allowRebaseRetry = false)
            }
        }
        return false
    }

    private suspend fun remoteSnapshot(): SyncPullResponse? = api.syncPull().let {
        if (it.code == 0) it.data?.also(::validateSnapshot) else null
    }

    private suspend fun confirmConflict(row: PendingRecordEntity, code: Int): Boolean {
        if (code !in setOf(1409, 1003)) return false
        val snapshot = remoteSnapshot() ?: return false
        recordStore.markConflict(row, snapshot)
        return true
    }

    private fun validateSnapshot(data: SyncPullResponse) {
        val plans = checkNotNull(data.plans) { "计划快照不完整" }
        val deletedPlans = data.deletedPlans.orEmpty()
        val schedules = checkNotNull(data.schedules) { "日程快照不完整" }
        val deletedSchedules = data.deletedSchedules.orEmpty()
        val strategies = checkNotNull(data.strategies) { "设置快照不完整" }
        val deletedStrategies = data.deletedStrategies.orEmpty()
        val types = data.planTypes.orEmpty()
        val journals = data.journals.orEmpty()
        val allPlans = plans + deletedPlans
        val allSchedules = schedules + deletedSchedules
        val allStrategies = strategies + deletedStrategies
        check(types.map { it.typeKey }.distinct().size == types.size && types.all { it.typeKey.matches(Regex("custom:[A-Za-z0-9-]{1,57}")) && it.version >= 0 && it.color in com.oriva.app.api.PlanTypes.colors && com.oriva.app.api.PlanTypes.validateName(it.name) == it.name }) { "类型快照无效" }
        check(allPlans.all { it.id > 0 } && allPlans.map { it.id }.distinct().size == allPlans.size)
        check(allSchedules.all { it.id > 0 } && allSchedules.map { it.id }.distinct().size == allSchedules.size)
        check(journals.all { it.id > 0 && com.oriva.app.api.JournalRules.isValidIsoDate(it.entryDate) } &&
            journals.map { it.id }.distinct().size == journals.size)
        check(allStrategies.all { s -> allPlans.any { it.id == s.planId } } && allStrategies.map { it.planId }.distinct().size == allStrategies.size)
        data.userPlugins?.let { plugins ->
            check(plugins.all { it.pluginId.isNotBlank() && it.pluginVersion.isNotBlank() && it.sourceId.isNotBlank() && it.syncVersion >= 0 } &&
                plugins.map { it.pluginId }.distinct().size == plugins.size) { "插件清单快照无效" }
        }
        data.pluginRecords?.let { records ->
            check(records.all { it.pluginId.isNotBlank() && it.recordKey.isNotBlank() && it.version >= 0 } &&
                records.map { it.pluginId to it.recordKey }.distinct().size == records.size) { "插件存储快照无效" }
        }
        owner()?.let { user -> check(allPlans.all { it.userId == user } && allSchedules.all { it.userId == user } && types.all { it.userId == user } && journals.all { it.userId == user }) { "同步快照账号不匹配" } }
    }

    private suspend fun finish(p: PendingRecordEntity, ok: Boolean): Boolean {
        if (ok) recordStore.removePending(listOf(p.id))
        return ok
    }

    companion object { private val transferMutex = Mutex() }
}

internal fun samePlan(sent: SyncPlanItem, remote: SyncPlanView): Boolean =
    sent.name == remote.name && sent.type == remote.type && sent.startTime == remote.startTime && sent.endTime == remote.endTime &&
        sameJson(sent.repeatRule, remote.repeatRule) && sent.color == remote.color && sent.icon == remote.icon &&
        (sent.remindAdvanceMin ?: 15) == (remote.remindAdvanceMin ?: 15) && sameJson(sent.remindMethods, remote.remindMethods) &&
        (sent.status ?: 1) == (remote.status ?: 1) && sent.endedOccurrenceDate == remote.endedOccurrenceDate && sameJson(sent.statusLog, remote.statusLog)
internal fun sameStrategy(sent: SyncStrategyItem, remote: SyncStrategyView): Boolean =
    sameJson(sent.whitelistApps, remote.whitelistApps) && sent.autoDnd == remote.autoDnd && sent.notifySilence == remote.notifySilence
internal fun sameSchedule(sent: ScheduleUpsertRequest, remote: SyncScheduleView): Boolean =
    sent.title.trim() == remote.title && sent.startDate == remote.startDate && sameClock(sent.startTime, remote.startTime) && sent.endDate == remote.endDate &&
        sameClock(sent.endTime, remote.endTime) && sent.allDay == remote.allDay && sent.location == remote.location && sent.note == remote.note &&
        sent.remindAdvanceMin == remote.remindAdvanceMin && sameJson(sent.repeatRule, remote.repeatRule) && sent.linkedPlanId == remote.linkedPlanId && sent.tzId == remote.tzId &&
        sent.locationLat == remote.locationLat && sent.locationLon == remote.locationLon
internal fun sameJournal(sent: SyncJournalItem, remote: SyncJournalView): Boolean =
    sent.entryDate == remote.entryDate &&
        sent.mood == remote.mood &&
        sent.tags == remote.tags &&
        sent.content == remote.content &&
        sent.status == remote.status
internal fun sameUserPlugin(sent: SyncUserPluginItem, remote: SyncUserPluginView): Boolean =
    sent.pluginId == remote.pluginId &&
        sent.pluginVersion == remote.pluginVersion &&
        sent.sourceId == remote.sourceId &&
        sent.enabled == remote.enabled &&
        (sent.deleted || sameJson(sent.configJson, remote.configJson)) &&
        sent.deleted == remote.deleted
internal fun samePluginRecord(sent: SyncPluginRecordItem, remote: SyncPluginRecordView): Boolean =
    sent.pluginId == remote.pluginId &&
        sent.recordKey == remote.recordKey &&
        sent.deleted == remote.deleted &&
        (sent.deleted || sameJson(sent.payloadJson, remote.payloadJson))
private fun sameJson(a: String?, b: String?): Boolean = if (a == b) true else try {
    a != null && b != null && Json.parseToJsonElement(a) == Json.parseToJsonElement(b)
} catch (_: Exception) { false }

private fun PendingRecordEntity.mutationGeneration(): Long =
    if (type == "user_plugin_upsert") Json.decodeFromString<UserPluginPendingUpsert>(payload.orEmpty()).mutationSeq
    else 0L

private fun sameClock(a: String?, b: String?): Boolean {
    fun normalized(value: String?): String? = if (value != null && Regex("[0-2][0-9]:[0-5][0-9]").matches(value)) "$value:00" else value
    return normalized(a) == normalized(b)
}
