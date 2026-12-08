package com.oriva.app.record

import com.oriva.app.api.dto.ScheduleUpsertRequest
import com.oriva.app.api.validCoordinates
import com.oriva.app.record.entity.PendingRecordEntity
import com.oriva.app.record.entity.ScheduleSnapshotEntity
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * Local-first CRUD and outbox acknowledgement for schedules.
 */
internal class ScheduleLocalStore(private val runner: RecordScopeRunner) {
    private val scheduleDao get() = runner.scheduleDao
    private val pendingDao get() = runner.pendingDao

    suspend fun schedules(): List<ScheduleSnapshotEntity> = scheduleDao.all()

    suspend fun activeSchedulesLinkedToPlan(planId: Long): List<ScheduleSnapshotEntity> = runner.scopedTransaction {
        val canonicalPlanId = runner.resolvePlanId(planId)
        runner.database.scheduleSnapshotDao().byLinkedPlan(runner.dataScope(), canonicalPlanId)
    }

    suspend fun schedule(id: Long): ScheduleSnapshotEntity? = runner.scopedTransaction {
        scheduleDao.byId(runner.resolveScheduleId(id))
    }

    suspend fun saveLocalSchedule(item: ScheduleSnapshotEntity) = scheduleDao.upsertAll(listOf(item))

    suspend fun deleteLocalSchedule(id: Long) = scheduleDao.delete(id)

    suspend fun saveScheduleChange(input: ScheduleSnapshotEntity, original: ScheduleUpsertRequest) = runner.scopedTransaction {
        require(validCoordinates(original.locationLat, original.locationLon)) { "地点坐标无效" }
        val canonicalId = runner.resolveScheduleId(input.id)
        val linked = runner.normalizedLinkedPlan(input.linkedPlanId)
        val snapshot = input.copy(
            id = canonicalId,
            version = if (canonicalId != input.id) {
                scheduleDao.byId(canonicalId)?.version ?: input.version
            } else {
                requireNotNull(runner.rebasedVersion("schedule", canonicalId, input.version, scheduleDao.byId(canonicalId)?.version))
            },
            linkedPlanId = linked,
            linkedPlanDeleted = input.linkedPlanDeleted || input.linkedPlanId != null && linked == null,
        )
        val request = original.copy(linkedPlanId = runner.normalizedLinkedPlan(original.linkedPlanId))
        require(PlanOccurrence.isSupportedRule(request.repeatRule)) { "暂不支持该重复规则" }
        scheduleDao.upsertAll(listOf(snapshot))
        enqueueScheduleUpsert(snapshot.id, snapshot.version.takeIf { snapshot.id > 0 }, request)
    }

    suspend fun enqueueScheduleUpsert(localId: Long, baseVersion: Long?, request: ScheduleUpsertRequest) = runner.scopedTransaction {
        val marker = "schedule-${UUID.randomUUID()}"
        val previous = pendingDao.all().firstOrNull {
            it.type == "schedule_upsert" && Json.decodeFromString<SchedulePendingUpsert>(it.payload.orEmpty()).localId == localId
        }
        val identity = previous?.let { Json.decodeFromString<SchedulePendingUpsert>(it.payload.orEmpty()).request.clientId } ?: marker
        pendingDao.insert(
            PendingRecordEntity(
                type = "schedule_upsert",
                planId = null,
                clientId = marker,
                payload = Json.encodeToString(SchedulePendingUpsert(localId, baseVersion, request.copy(clientId = identity))),
            )
        )
    }

    suspend fun enqueueScheduleDelete(inputId: Long, expectedScope: String? = null) = runner.scopedTransaction {
        check(expectedScope == null || expectedScope == runner.dataScope()) { "账号已变化，请重新打开编辑页" }
        val id = runner.resolveScheduleId(inputId)
        pendingDao.insert(
            PendingRecordEntity(
                type = "schedule_delete",
                planId = null,
                clientId = "schedule-delete-${UUID.randomUUID()}",
                payload = id.toString(),
                baseVersion = scheduleDao.byId(id)?.version,
                localSnapshot = Json.encodeToString(DeletedSnapshot(schedule = scheduleDao.byId(id))),
            )
        )
        scheduleDao.delete(id)
    }

    suspend fun trashedSchedules(): List<ScheduleSnapshotEntity> = runner.scopedTransaction { scheduleDao.deleted() }

    suspend fun scheduleIncludingDeleted(id: Long): ScheduleSnapshotEntity? = runner.scopedTransaction {
        scheduleDao.byIdIncludingDeleted(runner.resolveScheduleId(id))
    }

    suspend fun prepareScheduleSend(pendingId: Long): PendingRecordEntity? = runner.scopedTransaction {
        val live = pendingDao.byId(pendingId) ?: return@scopedTransaction null
        if (live.type == "schedule_upsert") {
            val queued = runCatching { Json.decodeFromString<SchedulePendingUpsert>(live.payload.orEmpty()) }.getOrNull()
            val cid = queued?.request?.clientId
            if (queued != null && queued.localId < 0 && !cid.isNullOrBlank() && pendingDao.byClientId("schedule-attempted:$cid") == null) {
                pendingDao.insert(
                    PendingRecordEntity(
                        type = "schedule_attempted",
                        planId = null,
                        clientId = "schedule-attempted:$cid",
                        payload = queued.localId.toString(),
                    )
                )
            }
        }
        live
    }

    suspend fun softDeleteSchedule(inputId: Long, expectedScope: String? = null) = runner.scopedTransaction {
        check(expectedScope == null || expectedScope == runner.dataScope()) { "账号已变化，请重新打开编辑页" }
        val id = runner.resolveScheduleId(inputId)
        val existing = scheduleDao.byIdIncludingDeleted(id) ?: return@scopedTransaction
        if (existing.deletedAt != null) return@scopedTransaction
        val queuedRows = pendingDao.all().filter { row ->
            row.type == "schedule_upsert" && runCatching { Json.decodeFromString<SchedulePendingUpsert>(row.payload.orEmpty()).localId == id }.getOrDefault(false)
        }
        val stableClientId = queuedRows.firstNotNullOfOrNull {
            runCatching { Json.decodeFromString<SchedulePendingUpsert>(it.payload.orEmpty()).request.clientId }.getOrNull()
        }
        val hasIdentity = id > 0 || pendingDao.byClientId("schedule-identity-$id") != null
        val hasAttempted = !stableClientId.isNullOrBlank() && pendingDao.byClientId("schedule-attempted:$stableClientId") != null
        scheduleDao.upsertAll(listOf(existing.copy(deletedAt = currentLocalIsoTimestamp())))
        if (id < 0 && !hasIdentity && !hasAttempted) {
            pendingDao.delete(queuedRows.map { it.id })
            return@scopedTransaction
        }
        val req = existing.toRequest().copy(clientId = stableClientId ?: "schedule-${UUID.randomUUID()}")
        if (id < 0 && !hasIdentity) {
            pendingDao.delete(queuedRows.map { it.id })
            pendingDao.insert(
                PendingRecordEntity(
                    type = "schedule_upsert",
                    planId = null,
                    clientId = "schedule-trash-${UUID.randomUUID()}",
                    payload = Json.encodeToString(SchedulePendingUpsert(id, null, req, operation = "TRASH")),
                )
            )
            return@scopedTransaction
        }
        val baseVersion = runner.rebasedVersion("schedule", id, existing.version, existing.version)
        pendingDao.insert(
            PendingRecordEntity(
                type = "schedule_upsert",
                planId = null,
                clientId = "schedule-trash-${UUID.randomUUID()}",
                baseVersion = baseVersion,
                payload = Json.encodeToString(SchedulePendingUpsert(id, baseVersion, req, operation = "TRASH")),
            )
        )
    }

    suspend fun restoreSchedule(inputId: Long, expectedScope: String? = null): ScheduleSnapshotEntity? = runner.scopedTransaction {
        check(expectedScope == null || expectedScope == runner.dataScope()) { "账号已变化，请重新打开编辑页" }
        val id = runner.resolveScheduleId(inputId)
        val existing = scheduleDao.byIdIncludingDeleted(id) ?: return@scopedTransaction null
        if (existing.deletedAt == null) return@scopedTransaction existing
        val resolvedLinked = existing.linkedPlanId?.let { lid ->
            val canLink = runner.planDao.byIdIncludingDeleted(runner.resolvePlanId(lid)) != null &&
                runner.confirmation("plan", runner.resolvePlanId(lid))?.deleted != true
            if (canLink) runner.resolvePlanId(lid) else null
        }
        val restored = existing.copy(
            deletedAt = null,
            linkedPlanId = resolvedLinked,
            linkedPlanDeleted = existing.linkedPlanId != null && resolvedLinked == null,
        )
        scheduleDao.upsertAll(listOf(restored))
        val marker = "schedule-${UUID.randomUUID()}"
        val req = restored.toRequest().copy(clientId = marker)
        if (id < 0) {
            pendingDao.delete(
                pendingDao.all().filter { row ->
                    row.type == "schedule_upsert" && runCatching { Json.decodeFromString<SchedulePendingUpsert>(row.payload.orEmpty()).localId == id }.getOrDefault(false)
                }.map { it.id }
            )
            pendingDao.insert(
                PendingRecordEntity(
                    type = "schedule_upsert",
                    planId = null,
                    clientId = marker,
                    payload = Json.encodeToString(SchedulePendingUpsert(id, null, req, operation = "UPSERT")),
                )
            )
        } else {
            val baseVersion = runner.rebasedVersion("schedule", id, existing.version, existing.version)
            pendingDao.insert(
                PendingRecordEntity(
                    type = "schedule_upsert",
                    planId = null,
                    clientId = "schedule-restore-${UUID.randomUUID()}",
                    baseVersion = baseVersion,
                    payload = Json.encodeToString(SchedulePendingUpsert(id, baseVersion, req, operation = "RESTORE")),
                )
            )
        }
        restored
    }

    suspend fun purgeSchedule(inputId: Long, expectedScope: String? = null) = runner.scopedTransaction {
        check(expectedScope == null || expectedScope == runner.dataScope()) { "账号已变化，请重新打开编辑页" }
        val id = runner.resolveScheduleId(inputId)
        val existing = scheduleDao.byIdIncludingDeleted(id)
        val queuedRows = pendingDao.all().filter { row ->
            row.type == "schedule_upsert" && runCatching { Json.decodeFromString<SchedulePendingUpsert>(row.payload.orEmpty()).localId == id }.getOrDefault(false)
        }
        val stableClientId = queuedRows.firstNotNullOfOrNull {
            runCatching { Json.decodeFromString<SchedulePendingUpsert>(it.payload.orEmpty()).request.clientId }.getOrNull()
        }
        scheduleDao.delete(id)
        pendingDao.delete(queuedRows.map { it.id })
        if (id > 0) {
            val baseVersion = existing?.version ?: runner.rebasedVersion("schedule", id, null, null) ?: 0L
            val req = (existing ?: ScheduleSnapshotEntity(id, scopeOwner(runner.dataScope()), "", "1970-01-01", null, "1970-01-01", null, true, null, null, null, null, null, false, null, 1, baseVersion))
                .toRequest()
                .copy(clientId = stableClientId ?: "schedule-${UUID.randomUUID()}")
            pendingDao.insert(
                PendingRecordEntity(
                    type = "schedule_upsert",
                    planId = null,
                    clientId = "schedule-purge-${UUID.randomUUID()}",
                    baseVersion = baseVersion,
                    payload = Json.encodeToString(SchedulePendingUpsert(id, baseVersion, req, operation = "PURGE")),
                )
            )
        } else {
            stableClientId?.let { pendingDao.deleteByClientId("schedule-attempted:$it") }
        }
    }

    suspend fun acknowledgeSchedule(sent: PendingRecordEntity, serverId: Long, version: Long) = runner.scopedTransaction {
        check(sent.scope == runner.dataScope()) { "上传身份已变化" }
        require(serverId > 0 && version >= 0)
        val item = Json.decodeFromString<SchedulePendingUpsert>(sent.payload.orEmpty())
        item.request.clientId?.takeIf { it.isNotBlank() }?.let { pendingDao.deleteByClientId("schedule-attempted:$it") }
        if (item.localId != serverId) {
            require(item.localId < 0 && runner.resolveScheduleId(item.localId) in setOf(item.localId, serverId)) { "Conflicting schedule identity" }
            if (pendingDao.countByClientId("schedule-identity-${item.localId}") == 0) {
                pendingDao.insert(PendingRecordEntity(type = "schedule_identity", planId = serverId, clientId = "schedule-identity-${item.localId}", payload = item.localId.toString()))
            }
        }
        runner.recordAcknowledgement("schedule", serverId, item.baseVersion, version)
        if (item.operation == "PURGE") {
            scheduleDao.delete(item.localId)
            scheduleDao.delete(serverId)
        } else {
            val current = scheduleDao.byIdIncludingDeleted(item.localId)
            if (item.localId != serverId) scheduleDao.delete(serverId)
            if (current != null) {
                scheduleDao.delete(item.localId)
                val restoredDeletedAt = if (item.operation == "RESTORE") null else current.deletedAt
                scheduleDao.upsertAll(listOf(current.copy(id = serverId, version = version, deletedAt = restoredDeletedAt)))
            }
        }
        pendingDao.delete(listOf(sent.id))
        pendingDao.all().forEach { p ->
            when (p.type) {
                "schedule_restoration" -> if (p.planId == item.localId) {
                    if (p.payload == serverId.toString()) pendingDao.delete(listOf(p.id))
                    else pendingDao.update(p.copy(planId = serverId))
                }
                "schedule_upsert" -> {
                    val later = Json.decodeFromString<SchedulePendingUpsert>(p.payload.orEmpty())
                    if (later.localId == item.localId) pendingDao.update(p.copy(payload = Json.encodeToString(later.copy(localId = serverId, baseVersion = version))))
                }
                "schedule_delete" -> if (p.payload == item.localId.toString()) pendingDao.update(p.copy(payload = serverId.toString(), baseVersion = version))
            }
        }
    }
}
