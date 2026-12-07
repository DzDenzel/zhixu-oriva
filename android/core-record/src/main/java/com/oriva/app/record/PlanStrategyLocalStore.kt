package com.oriva.app.record

import com.oriva.app.api.PlanTypeDefinition
import com.oriva.app.api.PlanTypes
import com.oriva.app.api.dto.RhythmBehavior
import com.oriva.app.api.dto.SyncPlanItem
import com.oriva.app.api.dto.SyncPlanTypeItem
import com.oriva.app.api.dto.SyncPlanTypeView
import com.oriva.app.api.dto.SyncStrategyItem
import com.oriva.app.record.entity.PendingRecordEntity
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.app.record.entity.PlanTypeSnapshotEntity
import com.oriva.app.record.entity.StrategySnapshotEntity
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * Local-first store for plan types, plans, strategies, and outbox preparation.
 */
internal class PlanStrategyLocalStore(private val runner: RecordScopeRunner) {
    private val planDao get() = runner.planDao
    private val strategyDao get() = runner.strategyDao
    private val pendingDao get() = runner.pendingDao
    private val scheduleDao get() = runner.scheduleDao
    private val aggregateDao get() = runner.aggregateDao
    private val historyDao get() = runner.historyDao
    private val behaviorHistoryDao get() = runner.behaviorHistoryDao
    private val typeDao get() = runner.typeDao

    /** Catalogs are always read in the same data scope as their plans. */
    suspend fun planTypes(): List<PlanTypeDefinition> = runner.scopedTransaction {
        typeDao.all(runner.dataScope()).filterNot { it.deleted }.map {
            PlanTypeDefinition(it.typeKey, it.name, it.color)
        }
    }

    suspend fun planTypeLabel(value: String?): String = PlanTypes.label(value, planTypes())

    suspend fun createPlanType(name: String, color: String): String = runner.scopedTransaction {
        val key = "custom:${UUID.randomUUID()}"
        savePlanType(key, name, color)
        key
    }

    suspend fun renamePlanType(key: String, name: String, color: String? = null) = runner.scopedTransaction {
        val current = checkNotNull(typeDao.all(runner.dataScope()).firstOrNull { it.typeKey == key && !it.deleted }) { "类型已不存在" }
        savePlanType(key, name, color ?: current.color)
    }

    /** UI confirms first; snapshot reassignment and its durable intents commit together. */
    suspend fun deletePlanType(key: String) = runner.scopedTransaction {
        val current = checkNotNull(typeDao.all(runner.dataScope()).firstOrNull { it.typeKey == key && !it.deleted }) { "类型已不存在" }
        reassignPlanType(key, enqueue = true)
        savePlanType(key, current.name, current.color, deleted = true)
    }

    private suspend fun savePlanType(key: String, name: String, color: String, deleted: Boolean = false) {
        require(key.startsWith("custom:") && key.length <= 64)
        require(color in PlanTypes.colors) { "无效类别色" }
        val label = PlanTypes.validateName(name)
        val version = typeDao.all(runner.dataScope()).firstOrNull { it.typeKey == key }?.version ?: 0
        typeDao.upsert(listOf(PlanTypeSnapshotEntity(runner.dataScope(), key, label, color, version, deleted)))
        val mutation = "type-${UUID.randomUUID()}"
        pendingDao.insert(
            PendingRecordEntity(
                type = "plan_type_upsert",
                planId = null,
                clientId = mutation,
                payload = Json.encodeToString(SyncPlanTypeItem(key, label, color, deleted, mutation)),
            )
        )
    }

    suspend fun reassignPlanType(key: String, enqueue: Boolean) {
        planDao.all().filter { it.type == key }.forEach {
            if (enqueue) updateLocalPlan(it.copy(type = "其他")) else planDao.upsertAll(listOf(it.copy(type = "其他")))
        }
        pendingDao.all().filter { it.type == "plan_upsert" }.forEach {
            val item = Json.decodeFromString<SyncPlanItem>(it.payload.orEmpty())
            if (item.type == key) pendingDao.update(it.copy(payload = Json.encodeToString(item.copy(type = "其他"))))
        }
    }

    suspend fun acknowledgePlanType(sent: PendingRecordEntity, version: Long) = runner.scopedTransaction {
        check(sent.scope == runner.dataScope()) { "上传身份已变化" }
        val item = Json.decodeFromString<SyncPlanTypeItem>(sent.payload.orEmpty())
        typeDao.all(runner.dataScope()).firstOrNull { it.typeKey == item.typeKey }?.let { typeDao.upsert(listOf(it.copy(version = version))) }
        pendingDao.delete(listOf(sent.id))
    }

    suspend fun mergePlanTypes(remote: List<SyncPlanTypeView>) {
        val pending = pendingDao.all().filter { it.type == "plan_type_upsert" }
        val keys = pending.map { Json.decodeFromString<SyncPlanTypeItem>(it.payload.orEmpty()).typeKey }.toSet()
        val existing = typeDao.all(runner.dataScope()).associateBy { it.typeKey }
        remote.forEach { row ->
            if (row.deleted || row.typeKey !in keys) {
                val old = existing[row.typeKey]
                if (old == null || row.version >= old.version) {
                    typeDao.upsert(listOf(PlanTypeSnapshotEntity(runner.dataScope(), row.typeKey, row.name, row.color, row.version, row.deleted)))
                }
            }
            if (row.deleted) {
                pendingDao.delete(pending.filter { Json.decodeFromString<SyncPlanTypeItem>(it.payload.orEmpty()).typeKey == row.typeKey }.map { it.id })
                reassignPlanType(row.typeKey, enqueue = false)
            }
        }
    }

    suspend fun saveLocalPlan(plan: PlanSnapshotEntity) = planDao.upsertAll(listOf(plan))

    suspend fun saveLocalStrategy(strategy: StrategySnapshotEntity) =
        strategyDao.upsertAll(listOf(strategy))

    suspend fun trashedPlans(): List<PlanSnapshotEntity> = runner.scopedTransaction { planDao.deleted() }

    suspend fun planIncludingDeleted(id: Long): PlanSnapshotEntity? = runner.scopedTransaction {
        planDao.byIdIncludingDeleted(runner.resolvePlanId(id))
    }

    suspend fun preparePlanSend(pendingId: Long): PendingRecordEntity? = runner.scopedTransaction {
        val live = pendingDao.byId(pendingId) ?: return@scopedTransaction null
        if (live.type == "plan_upsert") {
            val queued = runCatching { Json.decodeFromString<SyncPlanItem>(live.payload.orEmpty()) }.getOrNull()
            val cid = queued?.clientId
            if (queued?.id == null && !cid.isNullOrBlank() && pendingDao.byClientId("plan-attempted:$cid") == null) {
                pendingDao.insert(
                    PendingRecordEntity(
                        type = "plan_attempted",
                        planId = live.planId,
                        clientId = "plan-attempted:$cid",
                        payload = live.planId?.toString(),
                    )
                )
            }
        }
        live
    }

    suspend fun softDeletePlan(inputId: Long, expectedScope: String? = null) = runner.scopedTransaction {
        check(expectedScope == null || expectedScope == runner.dataScope()) { "账号已变化，请重新打开编辑页" }
        val id = runner.resolvePlanId(inputId)
        val existing = planDao.byIdIncludingDeleted(id) ?: return@scopedTransaction
        if (existing.deletedAt != null) return@scopedTransaction
        val queuedRows = pendingDao.all().filter { it.type == "plan_upsert" && it.planId == id }
        val queuedStrategyRows = pendingDao.all().filter { it.type == "strategy_upsert" && it.planId == id }
        val stableClientId = queuedRows.firstNotNullOfOrNull {
            runCatching { Json.decodeFromString<SyncPlanItem>(it.payload.orEmpty()).clientId }.getOrNull()
        }
        val hasIdentity = id > 0 || pendingDao.byClientId("plan-identity-$id") != null
        val hasAttempted = !stableClientId.isNullOrBlank() && pendingDao.byClientId("plan-attempted:$stableClientId") != null
        val trashed = existing.copy(deletedAt = currentLocalIsoTimestamp())
        planDao.upsertAll(listOf(trashed))
        if (id < 0 && !hasIdentity && !hasAttempted) {
            pendingDao.delete((queuedRows + queuedStrategyRows).map { it.id })
            return@scopedTransaction
        }
        if (id < 0 && !hasIdentity) {
            val cid = stableClientId ?: "plan-${UUID.randomUUID()}"
            val syncItem = trashed.toSyncItem(cid, operation = "TRASH").copy(id = null, baseVersion = null)
            pendingDao.delete(queuedRows.map { it.id })
            pendingDao.insert(
                PendingRecordEntity(
                    type = "plan_upsert",
                    planId = id,
                    clientId = "plan-trash-${UUID.randomUUID()}",
                    payload = Json.encodeToString(syncItem),
                )
            )
            return@scopedTransaction
        }
        val baseVersion = runner.rebasedVersion("plan", id, existing.version, existing.version)
        val cid = stableClientId ?: "plan-${UUID.randomUUID()}"
        val syncItem = trashed.toSyncItem(cid, operation = "TRASH").copy(id = id, baseVersion = baseVersion)
        pendingDao.insert(
            PendingRecordEntity(
                type = "plan_upsert",
                planId = id,
                clientId = "plan-trash-${UUID.randomUUID()}",
                baseVersion = baseVersion,
                payload = Json.encodeToString(syncItem),
            )
        )
    }

    suspend fun restorePlan(inputId: Long, expectedScope: String? = null) = runner.scopedTransaction {
        check(expectedScope == null || expectedScope == runner.dataScope()) { "账号已变化，请重新打开编辑页" }
        val id = runner.resolvePlanId(inputId)
        val existing = planDao.byIdIncludingDeleted(id) ?: return@scopedTransaction
        if (existing.deletedAt == null) return@scopedTransaction
        val deletedType = typeDao.all(runner.dataScope()).any { it.typeKey == existing.type && it.deleted }
        val restoredType = if (deletedType) "其他" else existing.type
        val restored = existing.copy(type = restoredType, deletedAt = null)
        planDao.upsertAll(listOf(restored))
        historyDao.saveCursor(com.oriva.app.record.entity.RecordHistoryCursor(runner.dataScope()))
        val marker = "plan-${UUID.randomUUID()}"
        if (id < 0) {
            pendingDao.delete(pendingDao.all().filter { it.type == "plan_upsert" && it.planId == id }.map { it.id })
            pendingDao.insert(
                PendingRecordEntity(
                    type = "plan_upsert",
                    planId = id,
                    clientId = marker,
                    payload = Json.encodeToString(restored.toSyncItem(marker, operation = "UPSERT")),
                )
            )
            strategyDao.byPlanId(id)?.let { st ->
                pendingDao.insert(
                    PendingRecordEntity(
                        type = "strategy_upsert",
                        planId = id,
                        clientId = "strategy-${UUID.randomUUID()}",
                        payload = Json.encodeToString(st.toSyncItem()),
                    )
                )
            }
        } else {
            val baseVersion = runner.rebasedVersion("plan", id, existing.version, existing.version)
            val syncItem = restored.toSyncItem(marker, operation = "RESTORE").copy(id = id, baseVersion = baseVersion)
            pendingDao.insert(
                PendingRecordEntity(
                    type = "plan_upsert",
                    planId = id,
                    clientId = "plan-restore-${UUID.randomUUID()}",
                    baseVersion = baseVersion,
                    payload = Json.encodeToString(syncItem),
                )
            )
        }
    }

    suspend fun purgePlan(inputId: Long, expectedScope: String? = null) = runner.scopedTransaction {
        check(expectedScope == null || expectedScope == runner.dataScope()) { "账号已变化，请重新打开编辑页" }
        val id = runner.resolvePlanId(inputId)
        val existing = planDao.byIdIncludingDeleted(id)
        val queuedRows = pendingDao.all().filter { it.type == "plan_upsert" && it.planId == id }
        val queuedStrategyRows = pendingDao.all().filter { it.type == "strategy_upsert" && it.planId == id }
        val hasIdentity = id > 0 || pendingDao.byClientId("plan-identity-$id") != null
        val stableClientId = queuedRows.firstNotNullOfOrNull {
            runCatching { Json.decodeFromString<SyncPlanItem>(it.payload.orEmpty()).clientId }.getOrNull()
        }
        val hasAttempted = !stableClientId.isNullOrBlank() && pendingDao.byClientId("plan-attempted:$stableClientId") != null
        val previous = runner.confirmation("plan", id) ?: LocalConfirmation("plan", 0, 0)
        runner.saveConfirmation("plan", id, previous.copy(deleted = true))
        scheduleDao.markPlanDeleted(id)
        pendingDao.all().filter { it.type == "schedule_upsert" }.forEach { row ->
            val queued = Json.decodeFromString<SchedulePendingUpsert>(row.payload.orEmpty())
            if (queued.request.linkedPlanId?.let { runner.resolvePlanId(it) } == id) {
                pendingDao.update(row.copy(payload = Json.encodeToString(queued.copy(request = queued.request.copy(linkedPlanId = null)))))
            }
        }
        planDao.delete(id)
        strategyDao.deleteByPlanId(id)
        pendingDao.delete((queuedRows + queuedStrategyRows).map { it.id })
        if (id > 0) {
            val baseVersion = existing?.version ?: runner.rebasedVersion("plan", id, null, null) ?: 0L
            val cid = stableClientId ?: "plan-${UUID.randomUUID()}"
            val syncItem = (existing ?: PlanSnapshotEntity(id, scopeOwner(runner.dataScope()), "", "其他", null, null, null, null, null, null, null, 1, baseVersion))
                .toSyncItem(cid, operation = "PURGE")
                .copy(id = id, baseVersion = baseVersion)
            pendingDao.insert(
                PendingRecordEntity(
                    type = "plan_upsert",
                    planId = id,
                    clientId = "plan-purge-${UUID.randomUUID()}",
                    baseVersion = baseVersion,
                    payload = Json.encodeToString(syncItem),
                )
            )
        } else if (hasIdentity || hasAttempted) {
            // Unconfirmed offline draft: cannot purge by server ID yet, nothing left locally.
            stableClientId?.let { pendingDao.deleteByClientId("plan-attempted:$it") }
        }
    }

    suspend fun plans(): List<PlanSnapshotEntity> = planDao.all()

    suspend fun mapPlanIdOrSkip(localId: Long, serverId: Long) = mapPlanId(localId, serverId)

    suspend fun plan(id: Long): PlanSnapshotEntity? = runner.scopedTransaction {
        planDao.byId(runner.resolvePlanId(id))
    }

    suspend fun strategy(planId: Long): StrategySnapshotEntity? = runner.scopedTransaction {
        strategyDao.byPlanId(runner.resolvePlanId(planId))
    }

    /** Commit the visible snapshot and immutable transmission intent in one Room transaction. */
    suspend fun updateLocalPlan(
        input: PlanSnapshotEntity,
        strategyChanged: Boolean = false,
        strategy: StrategySnapshotEntity? = null,
    ): String = runner.scopedTransaction {
        val canonicalId = runner.resolvePlanId(input.id)
        val deletedType = typeDao.all(runner.dataScope()).any { it.typeKey == input.type && it.deleted }
        val plan = input.copy(
            id = canonicalId,
            type = if (deletedType) "其他" else input.type,
            version = if (canonicalId != input.id) {
                planDao.byIdIncludingDeleted(canonicalId)?.version ?: input.version
            } else {
                runner.rebasedVersion("plan", canonicalId, input.version, planDao.byIdIncludingDeleted(canonicalId)?.version)
            },
        )
        val marker = "plan-${UUID.randomUUID()}"
        val previous = pendingDao.all().firstOrNull { it.type == "plan_upsert" && it.planId == plan.id }
        val identity = previous?.let { Json.decodeFromString<SyncPlanItem>(it.payload.orEmpty()).clientId } ?: marker
        val item = plan.toSyncItem(identity)
        pendingDao.insert(PendingRecordEntity(type = "plan_upsert", planId = plan.id, clientId = marker, payload = Json.encodeToString(item)))
        planDao.upsertAll(listOf(plan))
        val changed = strategy?.copy(
            planId = canonicalId,
            version = if (canonicalId != strategy.planId) {
                strategyDao.byPlanId(canonicalId)?.version ?: strategy.version
            } else {
                runner.rebasedVersion("strategy", canonicalId, strategy.version, strategyDao.byPlanId(canonicalId)?.version)
            },
        ) ?: if (strategyChanged) strategyDao.byPlanId(plan.id) else null
        if (changed != null) {
            strategyDao.upsertAll(listOf(changed))
            pendingDao.insert(PendingRecordEntity(type = "strategy_upsert", planId = plan.id, clientId = "strategy-${UUID.randomUUID()}", payload = Json.encodeToString(changed.toSyncItem())))
        }
        marker
    }

    /** A previous explicit strategy edit must be retried even after reopening the editor. */
    suspend fun hasPendingStrategyChange(planId: Long): Boolean = runner.scopedTransaction {
        val hasStrategy = strategyDao.byPlanId(planId) != null
        pendingDao.all().any { it.planId == planId && (it.type == "strategy_upsert" || LocalPlanChangeIntent.needsStrategyRetry(it, hasStrategy)) }
    }

    /** Clear acknowledged changes only; later edits and unacknowledged strategies stay protected. */
    suspend fun confirmLocalPlanChange(marker: String, strategyConfirmed: Boolean = false) = runner.scopedTransaction {
        val changes = pendingDao.all().filter { it.type == SnapshotProtection.LOCAL_PLAN_CHANGE }
        val confirmed = changes.firstOrNull { it.clientId == marker } ?: return@scopedTransaction
        val hasStrategy = confirmed.planId?.let { strategyDao.byPlanId(it) } != null
        pendingDao.delete(
            changes.filter {
                it.planId == confirmed.planId && it.id <= confirmed.id &&
                    LocalPlanChangeIntent.mayClear(it, hasStrategy, strategyConfirmed)
            }.map { it.id }
        )
    }

    suspend fun saveConfirmedVersions(id: Long, planVersion: Long?, strategyVersion: Long?) = runner.scopedTransaction {
        planVersion?.let { planDao.updateVersion(id, it) }
        strategyVersion?.let { strategyDao.updateVersion(id, it) }
    }

    suspend fun updateLocalStrategy(strategy: StrategySnapshotEntity) =
        strategyDao.upsertAll(listOf(strategy))

    suspend fun deletePlan(inputId: Long): String = runner.scopedTransaction {
        val id = runner.resolvePlanId(inputId)
        val marker = "plan-delete-${UUID.randomUUID()}"
        pendingDao.insert(
            PendingRecordEntity(
                type = "plan_delete",
                planId = id,
                clientId = marker,
                baseVersion = planDao.byId(id)?.version,
                localSnapshot = Json.encodeToString(DeletedSnapshot(plan = planDao.byId(id), strategy = strategyDao.byPlanId(id))),
            )
        )
        val previous = runner.confirmation("plan", id) ?: LocalConfirmation("plan", 0, 0)
        runner.saveConfirmation("plan", id, previous.copy(deleted = true))
        scheduleDao.markPlanDeleted(id)
        pendingDao.all().filter { it.type == "schedule_upsert" }.forEach { row ->
            val queued = Json.decodeFromString<SchedulePendingUpsert>(row.payload.orEmpty())
            if (queued.request.linkedPlanId?.let { runner.resolvePlanId(it) } == id) {
                pendingDao.update(row.copy(payload = Json.encodeToString(queued.copy(request = queued.request.copy(linkedPlanId = null)))))
            }
        }
        planDao.delete(id)
        strategyDao.deleteByPlanId(id)
        marker
    }

    /** All references move together, including records created before the create response arrived. */
    suspend fun replacePlanId(localId: Long, serverId: Long) = runner.scopedTransaction { mapPlanId(localId, serverId) }

    private suspend fun mapPlanId(localId: Long, serverId: Long) {
        require(serverId > 0)
        if (localId == serverId) return
        require(localId < 0 && runner.resolvePlanId(localId) in setOf(localId, serverId)) { "Conflicting plan identity" }
        if (pendingDao.countByClientId("plan-identity-$localId") == 0) {
            pendingDao.insert(PendingRecordEntity(type = "plan_identity", planId = serverId, clientId = "plan-identity-$localId", payload = localId.toString()))
        }
        planDao.delete(serverId)
        planDao.replaceId(localId, serverId)
        historyDao.mapPlan(runner.dataScope(), localId, serverId)
        behaviorHistoryDao.upsert(
            behaviorHistoryDao.all(runner.dataScope()).filter { it.planId == localId }.map { row ->
                val payload = Json.decodeFromString<RhythmBehavior>(row.payload).copy(planId = serverId)
                row.copy(planId = serverId, payload = Json.encodeToString(payload))
            }
        )
        strategyDao.deleteByPlanId(serverId)
        strategyDao.replacePlanId(localId, serverId)
        scheduleDao.replaceLinkedPlanId(localId, serverId)
        val aggregates = aggregateDao.all()
        aggregates.filter { it.planId == localId }.forEach { old ->
            val existing = aggregates.firstOrNull { it.planId == serverId && it.packageName == old.packageName && it.sourceLevel == old.sourceLevel }
            aggregateDao.upsertAll(
                listOf(
                    old.copy(
                        planId = serverId,
                        totalDurationMs = old.totalDurationMs + (existing?.totalDurationMs ?: 0),
                        occurrenceCount = old.occurrenceCount + (existing?.occurrenceCount ?: 0),
                        lastEndedAt = listOfNotNull(old.lastEndedAt, existing?.lastEndedAt).maxOrNull(),
                    )
                )
            )
        }
        aggregateDao.deleteByPlanId(localId)
        pendingDao.all().filter { it.type == "local_confirmation" && it.planId == localId }.forEach { row ->
            val kind = Json.decodeFromString<LocalConfirmation>(row.payload.orEmpty()).kind
            if (kind in setOf("plan", "strategy")) {
                val key = runner.confirmationKey(kind, serverId)
                check(pendingDao.byClientId(key) == null) { "Conflicting mapped local confirmation" }
                pendingDao.update(row.copy(clientId = key))
            }
        }
        // A restored backup can reuse the old numeric ID; a self-alias must disappear.
        pendingDao.all().filter { it.type == "plan_restoration" && it.planId == localId && it.payload == serverId.toString() }.forEach {
            pendingDao.delete(listOf(it.id))
        }
        pendingDao.replaceProtectedPlanId(localId, serverId)
        pendingDao.all().forEach { p ->
            val payload = when (p.type) {
                "plan_upsert" -> Json.encodeToString(Json.decodeFromString<SyncPlanItem>(p.payload.orEmpty()).copy(id = serverId))
                "strategy_upsert" -> Json.decodeFromString<SyncStrategyItem>(p.payload.orEmpty()).let {
                    if (it.planId == localId) Json.encodeToString(it.copy(planId = serverId)) else p.payload
                }
                "schedule_upsert" -> Json.decodeFromString<SchedulePendingUpsert>(p.payload.orEmpty()).let {
                    if (it.request.linkedPlanId == localId) Json.encodeToString(it.copy(request = it.request.copy(linkedPlanId = serverId))) else p.payload
                }
                else -> p.payload
            }
            if ((p.type != "plan_upsert" || p.planId == serverId) && payload != p.payload) pendingDao.update(p.copy(payload = payload))
        }
    }

    /** Acknowledgement removes only the transmitted row; later edits retain their own snapshot. */
    suspend fun acknowledgePlan(sent: PendingRecordEntity, serverId: Long, version: Long) = runner.scopedTransaction {
        check(sent.scope == runner.dataScope()) { "上传身份已变化" }
        val localId = requireNotNull(sent.planId)
        if (localId < 0) mapPlanId(localId, serverId)
        val baseVersion = runner.rebasedVersion("plan", serverId, Json.decodeFromString<SyncPlanItem>(sent.payload.orEmpty()).baseVersion, version)
        val sentItem = Json.decodeFromString<SyncPlanItem>(sent.payload.orEmpty())
        sentItem.clientId?.takeIf { it.isNotBlank() }?.let { pendingDao.deleteByClientId("plan-attempted:$it") }
        runner.recordAcknowledgement("plan", serverId, sentItem.baseVersion, version)
        if (sentItem.operation == "PURGE") {
            planDao.delete(serverId)
            strategyDao.deleteByPlanId(serverId)
        } else {
            planDao.updateVersion(serverId, version)
            val current = planDao.byIdIncludingDeleted(serverId)
            if (current != null && sentItem.operation == "RESTORE" && current.deletedAt != null) {
                planDao.upsertAll(listOf(current.copy(version = version, deletedAt = null)))
            }
        }
        pendingDao.delete(listOf(sent.id))
        pendingDao.all().filter { it.type == "plan_delete" && it.planId == serverId }.forEach { pendingDao.update(it.copy(baseVersion = version)) }
        pendingDao.all().filter { it.type == "plan_upsert" && it.planId == serverId }.forEach { p ->
            val item = Json.decodeFromString<SyncPlanItem>(p.payload.orEmpty())
            pendingDao.update(p.copy(payload = Json.encodeToString(item.copy(id = serverId, baseVersion = version))))
        }
    }

    suspend fun acknowledgeStrategy(sent: PendingRecordEntity, version: Long) = runner.scopedTransaction {
        check(sent.scope == runner.dataScope()) { "上传身份已变化" }
        val planId = requireNotNull(sent.planId)
        runner.recordAcknowledgement("strategy", planId, Json.decodeFromString<SyncStrategyItem>(sent.payload.orEmpty()).baseVersion, version)
        strategyDao.updateVersion(planId, version)
        pendingDao.delete(listOf(sent.id))
        pendingDao.all().filter { it.type == "strategy_upsert" && it.planId == planId }.forEach { p ->
            val item = Json.decodeFromString<SyncStrategyItem>(p.payload.orEmpty())
            pendingDao.update(p.copy(payload = Json.encodeToString(item.copy(baseVersion = version))))
        }
    }

    /** Upgrade marker-only installations once; the old local snapshot is the only recoverable payload. */
    suspend fun prepareOutbox() = runner.scopedTransaction {
        runner.seedLegacyHistory()
        // Old Guide snapshots stored comma-separated package/category tokens.
        strategyDao.all().forEach { old ->
            val normalized = StrategyWhitelistPayload.normalizeLegacy(old.whitelistApps)
            if (normalized != old.whitelistApps) strategyDao.upsertAll(listOf(old.copy(whitelistApps = normalized)))
        }
        pendingDao.all().filter { it.type == "strategy_upsert" }.forEach { row ->
            val old = Json.decodeFromString<SyncStrategyItem>(row.payload.orEmpty())
            val normalized = StrategyWhitelistPayload.normalizeLegacy(old.whitelistApps)
            if (normalized != old.whitelistApps) pendingDao.update(row.copy(payload = Json.encodeToString(old.copy(whitelistApps = normalized))))
        }
        val legacy = pendingDao.all().filter { it.type == SnapshotProtection.LOCAL_PLAN_CHANGE }
        legacy.groupBy { it.planId }.forEach { (id, rows) ->
            if (id != null) {
                val snapshot = planDao.byId(id)
                if (snapshot == null) pendingDao.insert(PendingRecordEntity(type = "plan_delete", planId = id, clientId = "legacy-delete-${rows.first().clientId}"))
                else updateLocalPlan(snapshot, strategyChanged = rows.any { LocalPlanChangeIntent.needsStrategyRetry(it, strategyDao.byPlanId(id) != null) })
            }
            pendingDao.delete(rows.map { it.id })
        }
        // BUG-005 installations could have unmarked negative creates.
        planDao.allIncludingDeleted().filter { it.id < 0 && pendingDao.all().none { p -> p.type == "plan_upsert" && p.planId == it.id } }.forEach {
            updateLocalPlan(it, strategyChanged = true)
        }
        pendingDao.all().filter { it.type == "schedule_upsert" }.forEach { p ->
            val item = Json.decodeFromString<SchedulePendingUpsert>(p.payload.orEmpty())
            if (item.request.clientId == null) pendingDao.update(p.copy(payload = Json.encodeToString(item.copy(request = item.request.copy(clientId = p.clientId)))))
        }
    }

    suspend fun replaceStrategyPlanId(localPlanId: Long, serverPlanId: Long) =
        strategyDao.replacePlanId(localPlanId, serverPlanId)
}
