package com.oriva.app.record

import android.content.Context
import androidx.room.withTransaction
import com.oriva.app.api.BuiltInPluginSigners
import com.oriva.app.api.JournalExportItem
import com.oriva.app.api.JournalRules
import com.oriva.app.api.dto.*
import kotlinx.serialization.decodeFromString
import com.oriva.app.api.dto.ExecutionRecordRequest
import com.oriva.app.api.dto.SyncPlanView
import com.oriva.app.api.dto.SyncStrategyView
import com.oriva.app.api.dto.SyncScheduleView
import com.oriva.app.api.dto.ScheduleUpsertRequest
import com.oriva.app.api.dto.UnlockRecordRequest
import com.oriva.app.api.dto.ViolationRecordRequest
import com.oriva.app.record.entity.JournalSnapshotEntity
import com.oriva.app.record.entity.PendingRecordEntity
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.app.record.entity.PluginRecordEntity
import com.oriva.app.record.entity.StrategySnapshotEntity
import com.oriva.app.record.entity.ScheduleSnapshotEntity
import com.oriva.app.record.entity.UserPluginEntity
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * 本地记录采集 + 计划/策略快照缓存 + 离线补传队列（Room）。
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RecordStore(private val database: OrivaDatabase, private val historyScope: () -> String = ::currentHistoryScope, private val cancelReminder: (Long) -> Unit = {}) {
    private val boundScope = ThreadLocal<String?>()
    internal fun dataScope(): String = boundScope.get() ?: historyScope()
    internal suspend fun <T> scopedTransaction(block: suspend () -> T): T =
        withContext(boundScope.asContextElement(dataScope())) { database.withTransaction { block() } }
    fun currentScope(): String = dataScope()
    /** Bind delayed telemetry to the identity that observed it, even after a sign-out. */
    fun forScope(scope: String): RecordStore = RecordStore(database, { scope }, cancelReminder)
    val localRevision get() = database.localRevision
    constructor(context: Context) : this(OrivaDatabase.get(context), cancelReminder = { ScheduleReminderScheduler(context).cancel(it) })
    private val reconciler by lazy { SnapshotReconciler(database, this, cancelReminder) }
    fun observeConfirmations() = com.oriva.app.api.TokenStore.state.flatMapLatest { auth ->
        forScope(auth.dataScope).observeScopedConfirmations(auth.dataScope)
    }
    internal fun observeScopedConfirmations(scope: String) = reconciler.observeConfirmations(scope)
    fun observeBulkDeletion() = com.oriva.app.api.TokenStore.state.flatMapLatest { reconciler.observeBulkDeletion() }
    suspend fun confirmations() = reconciler.confirmations()
    suspend fun bulkDeletion() = reconciler.bulkDeletion()
    suspend fun markConflict(row: PendingRecordEntity, remote: SyncPullResponse) = reconciler.markConflict(row, remote)
    suspend fun resolveConfirmation(expected: SyncConfirmation, keepMine: Boolean) = reconciler.resolve(expected, keepMine)
    suspend fun approveBulkDeletion(expected: BulkDeletion) = reconciler.approveBulkDeletion(expected)
    internal val planDao = ScopedPlans(database.planSnapshotDao(), ::dataScope)
    internal val strategyDao = ScopedStrategies(database.strategySnapshotDao(), ::dataScope)
    internal val pendingDao = ScopedPending(database.pendingRecordDao(), ::dataScope)
    internal val scheduleDao = ScopedSchedules(database.scheduleSnapshotDao(), ::dataScope)
    internal val journalDao = ScopedJournals(database.journalSnapshotDao(), ::dataScope)
    internal val userPluginDao = ScopedUserPlugins(database.userPluginDao(), ::dataScope)
    internal val pluginRecordDao = ScopedPluginRecords(database.pluginRecordDao(), ::dataScope)
    private val aggregateDao = ScopedAggregates(database.behaviorAggregateDao(), ::dataScope)
    private val retention = BehaviorRetentionPolicy()
    private val historyDao = database.executionHistoryDao()
    private val behaviorHistoryDao = database.behaviorHistoryDao()
    private val typeDao = database.planTypeSnapshotDao()

    /** Catalogs are always read in the same data scope as their plans. */
    suspend fun planTypes(): List<com.oriva.app.api.PlanTypeDefinition> = typeDao.all(dataScope()).filterNot { it.deleted }.map {
        com.oriva.app.api.PlanTypeDefinition(it.typeKey, it.name, it.color)
    }
    suspend fun planTypeLabel(value: String?): String = com.oriva.app.api.PlanTypes.label(value, planTypes())
    suspend fun createPlanType(name: String, color: String): String = scopedTransaction {
        val key = "custom:${UUID.randomUUID()}"
        savePlanType(key, name, color)
        key
    }
    suspend fun renamePlanType(key: String, name: String, color: String? = null) = scopedTransaction {
        val current = checkNotNull(typeDao.all(dataScope()).firstOrNull { it.typeKey == key && !it.deleted }) { "类型已不存在" }
        savePlanType(key, name, color ?: current.color)
    }
    /** UI confirms first; snapshot reassignment and its durable intents commit together. */
    suspend fun deletePlanType(key: String) = scopedTransaction {
        val current = checkNotNull(typeDao.all(dataScope()).firstOrNull { it.typeKey == key && !it.deleted }) { "类型已不存在" }
        reassignPlanType(key, enqueue = true)
        savePlanType(key, current.name, current.color, deleted = true)
    }
    private suspend fun savePlanType(key: String, name: String, color: String, deleted: Boolean = false) {
        require(key.startsWith("custom:") && key.length <= 64)
        require(color in com.oriva.app.api.PlanTypes.colors) { "无效类别色" }
        val label = com.oriva.app.api.PlanTypes.validateName(name)
        val version = typeDao.all(dataScope()).firstOrNull { it.typeKey == key }?.version ?: 0
        typeDao.upsert(listOf(com.oriva.app.record.entity.PlanTypeSnapshotEntity(dataScope(), key, label, color, version, deleted)))
        val mutation = "type-${UUID.randomUUID()}"
        pendingDao.insert(PendingRecordEntity(type = "plan_type_upsert", planId = null, clientId = mutation,
            payload = Json.encodeToString(SyncPlanTypeItem(key, label, color, deleted, mutation))))
    }
    private suspend fun reassignPlanType(key: String, enqueue: Boolean) {
        planDao.all().filter { it.type == key }.forEach {
            if (enqueue) updateLocalPlan(it.copy(type = "其他")) else planDao.upsertAll(listOf(it.copy(type = "其他")))
        }
        pendingDao.all().filter { it.type == "plan_upsert" }.forEach {
            val item = Json.decodeFromString<SyncPlanItem>(it.payload.orEmpty())
            if (item.type == key) pendingDao.update(it.copy(payload = Json.encodeToString(item.copy(type = "其他"))))
        }
    }
    suspend fun acknowledgePlanType(sent: PendingRecordEntity, version: Long) = scopedTransaction {
        check(sent.scope == dataScope()) { "上传身份已变化" }
        val item = Json.decodeFromString<SyncPlanTypeItem>(sent.payload.orEmpty())
        typeDao.all(dataScope()).firstOrNull { it.typeKey == item.typeKey }?.let { typeDao.upsert(listOf(it.copy(version = version))) }
        pendingDao.delete(listOf(sent.id))
    }
    private suspend fun mergePlanTypes(remote: List<SyncPlanTypeView>) {
        val pending = pendingDao.all().filter { it.type == "plan_type_upsert" }
        val keys = pending.map { Json.decodeFromString<SyncPlanTypeItem>(it.payload.orEmpty()).typeKey }.toSet()
        val existing = typeDao.all(dataScope()).associateBy { it.typeKey }
        remote.forEach { row ->
            if (row.deleted || row.typeKey !in keys) {
                val old = existing[row.typeKey]
                if (old == null || row.version >= old.version) typeDao.upsert(listOf(com.oriva.app.record.entity.PlanTypeSnapshotEntity(dataScope(), row.typeKey, row.name, row.color, row.version, row.deleted)))
            }
            if (row.deleted) {
                pendingDao.delete(pending.filter { Json.decodeFromString<SyncPlanTypeItem>(it.payload.orEmpty()).typeKey == row.typeKey }.map { it.id })
                reassignPlanType(row.typeKey, enqueue = false)
            }
        }
    }

    /** No pruning yet: retain all execution history (including at least the required 13 months). */
    suspend fun executionHistory(scope: String = dataScope()): List<ExecutionRecordDto> = scopedTransaction {
        seedLegacyHistory()
        historyDao.all(scope).filter { it.type == "execution" }.map {
            ExecutionRecordDto(it.serverId,it.planId,it.deviceId,it.planDate,it.status,it.startedAt,it.endedAt,it.clientId)
        }
    }
    /** Bounded, scoped display read. No migration, record creation, or scheduler mutation. */
    suspend fun executionHistoryForDates(fromDate: String, throughDate: String): List<com.oriva.app.record.entity.ExecutionHistoryEntity> =
        scopedTransaction { historyDao.forDates(dataScope(), fromDate, throughDate) }
    suspend fun unlockHistory(scope: String = dataScope()): List<UnlockRecordDto> = scopedTransaction {
        seedLegacyHistory()
        historyDao.all(scope).filter { it.type == "unlock" }.map {
            UnlockRecordDto(it.serverId,it.planId,it.unlockAt,it.method,it.clientId)
        }
    }
    suspend fun behaviorHistory(): List<RhythmBehavior> = scopedTransaction {
        behaviorHistoryDao.all(dataScope()).map { Json.decodeFromString<RhythmBehavior>(it.payload) }
    }
    private suspend fun seedLegacyHistory() {
        if(pendingDao.byClientId("history-migration-v7") != null) return
        pendingDao.all().filter { it.type in setOf("execution", "unlock") }.forEach { historyDao.insert(it.toHistory(dataScope())) }
        pendingDao.insert(PendingRecordEntity(type="history_seed",planId=null,clientId="history-migration-v7"))
    }
    suspend fun historyCursor() = historyDao.cursor(dataScope()) ?: com.oriva.app.record.entity.RecordHistoryCursor(dataScope())
    suspend fun mergeHistory(page: RecordHistoryPage) = scopedTransaction {
        val scope = dataScope()
        val localKeys=historyDao.all(scope).filter { it.localOrigin }.mapTo(mutableSetOf()) { it.key }
        val incoming=page.executions.map { e -> com.oriva.app.record.entity.ExecutionHistoryEntity(scope, historyKey("execution", e.clientId, e.id),"execution",e.id,e.planId,e.planDate,e.status,e.startedAt,e.endedAt,clientId=e.clientId,deviceId=e.deviceId) } +
            page.unlocks.map { u -> com.oriva.app.record.entity.ExecutionHistoryEntity(scope,historyKey("unlock",u.clientId,u.id),"unlock",u.id,u.planId,unlockAt=u.unlockAt,method=u.method,clientId=u.clientId) }
        historyDao.upsert(incoming.map { it.copy(localOrigin=it.key in localKeys) })
        val localBehaviorKeys = behaviorHistoryDao.all(scope).filter { it.localOrigin }.mapTo(mutableSetOf()) { it.key }
        behaviorHistoryDao.upsert(page.behaviors.map { row ->
            val key = historyKey("violation", row.clientId, row.id)
            com.oriva.app.record.entity.BehaviorHistoryEntity(scope, key, row.planId, row.id,
                Json.encodeToString(row), key in localBehaviorKeys)
        })
        historyDao.saveCursor(com.oriva.app.record.entity.RecordHistoryCursor(scope,page.executionCursor,page.unlockCursor,page.behaviorCursor))
    }
    private suspend fun moveBehaviorScope(source: String, destination: String) {
        behaviorHistoryDao.all(source).forEach { behaviorHistoryDao.insert(it.copy(scope = destination)) }
        behaviorHistoryDao.deleteScope(source)
    }
    private suspend fun mapBehaviorPlan(oldId: Long, newId: Long) {
        behaviorHistoryDao.upsert(behaviorHistoryDao.all(dataScope()).filter { it.planId == oldId }.map { row ->
            val payload = Json.decodeFromString<RhythmBehavior>(row.payload).copy(planId = newId)
            row.copy(planId = newId, payload = Json.encodeToString(payload))
        })
    }
    /** Registration binds previously unowned local history once, alongside the existing data owner. */
    suspend fun claimUnownedHistory(instance: String) = scopedTransaction {
        seedLegacyHistory()
        val destination = dataScope()
        listOf(historyScopeKey("local",null),historyScopeKey(instance,null)).distinct().filter { it != destination }.forEach { source ->
            historyDao.all(source).forEach { historyDao.insert(it.copy(scope=destination)) }
            historyDao.deleteScope(source)
            moveBehaviorScope(source, destination)
        }
    }
    /** Invoke only after the backend explicitly acknowledges the guest merge. */
    suspend fun claimMergedHistory(instance: String, guestId: Long) = scopedTransaction {
        seedLegacyHistory()
        val source=historyScopeKey(instance,guestId)
        val destination=dataScope()
        if(source != destination) {
            historyDao.all(source).forEach { historyDao.insert(it.copy(scope=destination)) }
            historyDao.deleteScope(source)
            moveBehaviorScope(source, destination)
        }
    }

    suspend fun guestContentCount(scopes: List<String>): Int = scopes.distinct().sumOf { source ->
        database.planSnapshotDao().all(source).size +
            database.scheduleSnapshotDao().all(source).size +
            typeDao.all(source).count { !it.deleted } +
            database.journalSnapshotDao().active(source).size +
            database.userPluginDao().active(source).size +
            database.pluginRecordDao().all(source).count { !it.deleted }
    }

    /** Session owner invokes this only after a successful server merge (including local-only guests). */
    suspend fun acceptGuestData(scopes: List<String>) = scopedTransaction {
        val destination = dataScope()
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
            check(sourcePlans.none { row -> planDao.all().any { it.id == row.id } } &&
                sourceSchedules.none { row -> scheduleDao.all().any { it.id == row.id } }) { "合并身份冲突，游客内容已保留" }
            reconcileGuestJournalsBeforeMove(source, destination)
            // SQL identifiers are a fixed internal list; values are always bound parameters.
            val sql = database.openHelper.writableDatabase
            listOf("plan_snapshot", "schedule_snapshot", "journal_snapshot").forEach {
                sql.execSQL("UPDATE $it SET scope=?,userId=? WHERE scope=?", arrayOf(destination, owner, source))
            }
            listOf("strategy_snapshot", "pending_record", "behavior_aggregate").forEach {
                sql.execSQL("UPDATE $it SET scope=? WHERE scope=?", arrayOf(destination, source))
            }
            historyDao.all(source).forEach { historyDao.insert(it.copy(scope = destination)) }
            historyDao.deleteScope(source)
            moveBehaviorScope(source, destination)
        }
        historyDao.saveCursor(com.oriva.app.record.entity.RecordHistoryCursor(destination))
        typeDao.all(destination).filter { it.deleted }.forEach { reassignPlanType(it.typeKey, enqueue = false) }
    }

    private suspend fun reconcileGuestJournalsBeforeMove(source: String, destination: String) {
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
                        "local_confirmation" -> if (row.clientId == confirmationKey("journal", guest.id)) {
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

    suspend fun activeExecution(planId: Long): ExecutionRecordRequest? = scopedTransaction {
        seedLegacyHistory()
        val id = resolvePlanId(planId)
        val rows = historyDao.all(dataScope()).filter { it.type=="execution" && it.planId == id && it.localOrigin }
        rows.filter { it.status == 0 && rows.none { end -> end.clientId == it.clientId?.removeSuffix("-start")+"-end" && end.status in listOf(1,2,3) } }
            .maxByOrNull { it.startedAt.orEmpty() }?.let { ExecutionRecordRequest(id,it.planDate.orEmpty(),0,it.startedAt,clientId=requireNotNull(it.clientId)) }
    }
    /** Read-only eligibility used when releasing quiet effects in favour of another active plan. */
    suspend fun canBeginOccurrence(planId: Long, nowMillis: Long): Boolean = scopedTransaction {
        eligibleOccurrence(planId, nowMillis) != null
    }
    private suspend fun eligibleOccurrence(planId: Long, nowMillis: Long): PlanSnapshotEntity? {
        val plan = plan(planId) ?: return null
        val clock = java.util.Calendar.getInstance().apply { timeInMillis = nowMillis }
        val minutes = clock.get(java.util.Calendar.HOUR_OF_DAY) * 60 + clock.get(java.util.Calendar.MINUTE)
        val day = OccurrenceDate.from(clock)
        if (!PlanOccurrence.isActive(plan, minutes, day)) return null
        val date = PlanOccurrence.occurrenceDate(plan, minutes, day)
        seedLegacyHistory()
        return plan.takeUnless {
            historyDao.all(dataScope()).any { it.type == "execution" && it.localOrigin && it.planId == plan.id &&
                it.planDate == date && it.status in listOf(1, 2) }
        }
    }
    suspend fun beginOccurrence(planId: Long, nowMillis: Long): Boolean = scopedTransaction {
        val plan = eligibleOccurrence(planId, nowMillis) ?: return@scopedTransaction false
        val start = RecordEventFactory().executionStarted(plan,nowMillis).copy(clientId="exec-${UUID.randomUUID()}-start")
        activeExecution(planId)?.let {
            if(it.planDate==start.planDate) return@scopedTransaction true
            finishOccurrence(planId,nowMillis)
        }
        enqueueExecution(start)
        true
    }
    suspend fun setPlanEnabled(planId: Long, enabled: Boolean, nowMillis: Long): Unit = scopedTransaction {
        val current = checkNotNull(plan(planId)) { "计划已不存在" }
        val status = if(enabled) 1 else 0
        if(current.status != status) updateLocalPlan(current.copy(status=status,statusLog=appendStatus(current.statusLog,nowMillis,status)))
    }
    suspend fun endOccurrence(planId: Long, nowMillis: Long, endEntirePlan: Boolean, method: String): Boolean = scopedTransaction {
        val current = plan(planId) ?: return@scopedTransaction false
        val clock = java.util.Calendar.getInstance().apply { timeInMillis=nowMillis }
        val minutes=clock.get(java.util.Calendar.HOUR_OF_DAY)*60+clock.get(java.util.Calendar.MINUTE)
        if(current.status != 1 || !PlanOccurrence.isWithinOccurrence(current,minutes,OccurrenceDate.from(clock))) return@scopedTransaction false
        val expected = RecordEventFactory().executionStarted(current,nowMillis).copy(clientId="exec-${UUID.randomUUID()}-start")
        seedLegacyHistory()
        if(current.endedOccurrenceDate==expected.planDate || historyDao.all(dataScope()).any { it.type=="execution" && it.localOrigin && it.planId==current.id && it.planDate==expected.planDate && it.status in listOf(1,2) }) return@scopedTransaction false
        val previous = activeExecution(planId)
        if(previous != null && previous.planDate != expected.planDate) finishOccurrence(planId,nowMillis)
        val start = previous?.takeIf { it.planDate==expected.planDate } ?: expected.also { enqueueExecution(it) }
        enqueueExecution(terminal(current,start,nowMillis,false))
        enqueueUnlock(RecordEventFactory().unlock(current.id,nowMillis,method).copy(clientId="${start.clientId}-unlock"))
        updateLocalPlan(current.copy(endedOccurrenceDate=start.planDate,status=if(endEntirePlan) 0 else 1,
            statusLog=if(endEntirePlan) appendStatus(current.statusLog,nowMillis,0) else current.statusLog))
        true
    }
    suspend fun finishOccurrence(planId: Long, nowMillis: Long): Boolean = scopedTransaction {
        val current = plan(planId) ?: return@scopedTransaction false
        val start=activeExecution(planId) ?: return@scopedTransaction false
        val scheduledEnd=occurrenceEndMillis(current,start.planDate)
        val completed=current.status==1 && nowMillis >= scheduledEnd
        enqueueExecution(terminal(current,start,if(completed) scheduledEnd else nowMillis,completed))
        true
    }
    private fun terminal(plan: PlanSnapshotEntity, start: ExecutionRecordRequest, now: Long, completed: Boolean) =
        RecordEventFactory().executionEnded(plan,now,completed).copy(planDate=start.planDate,startedAt=start.startedAt,clientId=start.clientId.removeSuffix("-start")+"-end")
    private fun occurrenceEndMillis(plan: PlanSnapshotEntity, date: String): Long {
        val end=requireNotNull(plan.endTime).take(5)
        val parsed=requireNotNull(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm",java.util.Locale.ROOT).parse("$date $end"))
        return java.util.Calendar.getInstance().apply {
            time=parsed
            if(end < requireNotNull(plan.startTime).take(5)) add(java.util.Calendar.DAY_OF_MONTH,1)
        }.timeInMillis
    }

    /** Caller must supply a complete, successful, owner-checked snapshot. */
    suspend fun saveSnapshots(
        plans: List<SyncPlanView>,
        strategies: List<SyncStrategyView>,
        schedules: List<SyncScheduleView> = emptyList(),
        planTypes: List<SyncPlanTypeView> = emptyList(),
        journals: List<SyncJournalView>? = emptyList(),
        userPlugins: List<SyncUserPluginView>? = null,
        pluginRecords: List<SyncPluginRecordView>? = null,
    ) =
        scopedTransaction {
            val knownIds=planDao.all().mapTo(mutableSetOf()) { it.id }
            // Guest merges can transfer old record IDs to this owner. A newly visible plan
            // invalidates the append cursor; history keys make the replay idempotent.
            if(plans.any { it.id !in knownIds }) historyDao.saveCursor(com.oriva.app.record.entity.RecordHistoryCursor(dataScope()))
            reconciler.reconcile(plans, strategies, schedules, journals)
            mergePlanTypes(planTypes)
            if (userPlugins != null) mergeUserPlugins(userPlugins)
            if (pluginRecords != null) mergePluginRecords(pluginRecords)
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
                clientId = req.clientId
            )
        )
    }

    suspend fun enqueueViolation(req: ViolationRecordRequest) {
        if (com.oriva.app.api.HostApplication.owns(req.packageName)) return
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
                clientId = req.clientId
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
                clientId = req.clientId
            )
        )
    }

    suspend fun pending(): List<PendingRecordEntity> {
        val rows = pendingDao.all()
        val blocked = rows.filter { it.type == "sync_conflict" }.map { Json.decodeFromString<SyncConfirmation>(it.payload.orEmpty()).key }.toSet()
        return rows.filterNot { it.type in METADATA_TYPES || it.syncEntityKey() in blocked }
    }

    suspend fun pendingById(id: Long): PendingRecordEntity? {
        val row = pendingDao.byId(id) ?: return null
        if (row.type in METADATA_TYPES) return null
        val key = row.syncEntityKey()
        return row.takeUnless { key != null && pendingDao.byClientId("conflict:$key") != null }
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

    internal suspend fun rememberPlanDeleted(id: Long) {
        val previous = confirmation("plan", id) ?: LocalConfirmation("plan", 0, 0)
        saveConfirmation("plan", id, previous.copy(deleted = true))
    }
    internal suspend fun rememberRestoredSchedule(oldId: Long, newId: Long) {
        pendingDao.insert(PendingRecordEntity(type = "schedule_restoration", planId = newId, clientId = "schedule-restoration:$oldId", payload = oldId.toString()))
    }
    internal suspend fun moveRestoredPlanRecords(oldId: Long, newId: Long) {
        historyDao.mapPlan(dataScope(),oldId,newId)
        mapBehaviorPlan(oldId, newId)
        pendingDao.insert(PendingRecordEntity(type = "plan_restoration", planId = newId, clientId = "plan-restoration:$oldId", payload = oldId.toString()))
        pendingDao.all().filter { it.planId == oldId && it.type in setOf("execution", "violation", "unlock") }.forEach {
            pendingDao.update(it.copy(planId = newId))
        }
        aggregateDao.all().filter { it.planId == oldId }.forEach { aggregateDao.upsertAll(listOf(it.copy(planId = newId))) }
        aggregateDao.deleteByPlanId(oldId)
    }

    private fun confirmationKey(kind: String, id: Long) = "local-confirmation:$kind:$id"
    private suspend fun confirmationRow(kind: String, id: Long) = pendingDao.byClientId(confirmationKey(kind, id))?.also {
        check(it.type == "local_confirmation") { "Conflicting local confirmation" }
    }
    private suspend fun confirmation(kind: String, id: Long) = confirmationRow(kind, id)?.let {
        Json.decodeFromString<LocalConfirmation>(it.payload.orEmpty()).also { state -> check(state.kind == kind) }
    }
    private suspend fun saveConfirmation(kind: String, id: Long, state: LocalConfirmation) {
        val row = confirmationRow(kind, id)
        val payload = Json.encodeToString(state)
        if (row == null) pendingDao.insert(PendingRecordEntity(type = "local_confirmation", planId = id, clientId = confirmationKey(kind, id), payload = payload))
        else pendingDao.update(row.copy(payload = payload))
    }

    /** Only consecutive confirmed local requests prove a version lineage; pulls never extend it. */
    private suspend fun recordAcknowledgement(kind: String, id: Long, base: Long?, version: Long) {
        val old = confirmation(kind, id)
        val next = if (base != null && base >= 0 && version == base + 1) {
            if (old != null && old.toVersion == base) old.copy(toVersion = version)
            else LocalConfirmation(kind, base, version, deleted = old?.deleted == true)
        } else LocalConfirmation(kind, version, version,
            acceptsNullBase = kind == "strategy" && base == null && version == 0L,
            deleted = old?.deleted == true)
        saveConfirmation(kind, id, next)
    }
    private suspend fun rebasedVersion(kind: String, id: Long, captured: Long?, current: Long?): Long? {
        if (id <= 0) return captured
        val known = confirmation(kind, id) ?: return captured
        val covered = captured?.let { it in known.fromVersion..known.toVersion } ?: known.acceptsNullBase
        return if (!known.deleted && covered && current == known.toVersion) known.toVersion else captured
    }
    private suspend fun normalizedLinkedPlan(id: Long?): Long? {
        val canonical = id?.let { resolvePlanId(it) } ?: return null
        return canonical.takeUnless { confirmation("plan", it)?.deleted == true }
    }

    suspend fun behaviorAggregates() = aggregateDao.all()

    suspend fun removePending(ids: List<Long>) = pendingDao.delete(ids)

    private suspend fun insertPending(record: PendingRecordEntity) = scopedTransaction {
        seedLegacyHistory()
        if (pendingDao.countByClientId(record.clientId) != 0) return@scopedTransaction
        // Resolve under the same Room transaction as insertion and aggregation.
        val canonical = record.copy(planId = record.planId?.let { resolvePlanId(it) })
        pendingDao.insert(canonical)
        if(canonical.type in setOf("execution","unlock")) historyDao.insert(canonical.toHistory(dataScope()))
        if (canonical.type == "violation") {
            val behavior = RhythmBehavior(clientId = canonical.clientId, planId = requireNotNull(canonical.planId),
                recordAt = canonical.recordAt, appName = canonical.appName, packageName = canonical.packageName,
                startedAt = canonical.startedAt, endedAt = canonical.endedAt, durationMs = canonical.durationMs, sourceLevel = canonical.sourceLevel)
            behaviorHistoryDao.insert(com.oriva.app.record.entity.BehaviorHistoryEntity(dataScope(),
                historyKey("violation", behavior.clientId, 0), behavior.planId, 0, Json.encodeToString(behavior), true))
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

    // ---- 本地为源闭环（BUG-005）：计划/策略先落 Room，网络可用时再同步 ----

    suspend fun saveLocalPlan(plan: PlanSnapshotEntity) = planDao.upsertAll(listOf(plan))

    suspend fun saveLocalStrategy(strategy: StrategySnapshotEntity) =
        strategyDao.upsertAll(listOf(strategy))

    suspend fun plans(): List<PlanSnapshotEntity> = planDao.all()

    suspend fun plan(id: Long): PlanSnapshotEntity? = planDao.byId(resolvePlanId(id))

    suspend fun strategy(planId: Long): StrategySnapshotEntity? = strategyDao.byPlanId(resolvePlanId(planId))

    /** Commit the visible snapshot and immutable transmission intent in one Room transaction. */
    suspend fun updateLocalPlan(input: PlanSnapshotEntity, strategyChanged: Boolean = false, strategy: StrategySnapshotEntity? = null): String = scopedTransaction {
        val canonicalId = resolvePlanId(input.id)
        val deletedType = typeDao.all(dataScope()).any { it.typeKey == input.type && it.deleted }
        val plan = input.copy(id = canonicalId, type = if (deletedType) "其他" else input.type, version = if (canonicalId != input.id) planDao.byId(canonicalId)?.version ?: input.version else rebasedVersion("plan", canonicalId, input.version, planDao.byId(canonicalId)?.version))
        val marker = "plan-${UUID.randomUUID()}"
        val previous = pendingDao.all().firstOrNull { it.type == "plan_upsert" && it.planId == plan.id }
        val identity = previous?.let { Json.decodeFromString<SyncPlanItem>(it.payload.orEmpty()).clientId } ?: marker
        val item = plan.toSyncItem(identity)
        pendingDao.insert(PendingRecordEntity(type = "plan_upsert", planId = plan.id, clientId = marker, payload = Json.encodeToString(item)))
        planDao.upsertAll(listOf(plan))
        val changed = strategy?.copy(planId = canonicalId, version = if (canonicalId != strategy.planId) strategyDao.byPlanId(canonicalId)?.version ?: strategy.version else rebasedVersion("strategy", canonicalId, strategy.version, strategyDao.byPlanId(canonicalId)?.version)) ?: if (strategyChanged) strategyDao.byPlanId(plan.id) else null
        if (changed != null) {
            strategyDao.upsertAll(listOf(changed))
            pendingDao.insert(PendingRecordEntity(type = "strategy_upsert", planId = plan.id, clientId = "strategy-${UUID.randomUUID()}", payload = Json.encodeToString(changed.toSyncItem())))
        }
        marker
    }

    /** A previous explicit strategy edit must be retried even after reopening the editor. */
    suspend fun hasPendingStrategyChange(planId: Long): Boolean = scopedTransaction {
        val hasStrategy = strategyDao.byPlanId(planId) != null
        pendingDao.all().any { it.planId == planId && (it.type == "strategy_upsert" || LocalPlanChangeIntent.needsStrategyRetry(it, hasStrategy)) }
    }

    /** Clear acknowledged changes only; later edits and unacknowledged strategies stay protected. */
    suspend fun confirmLocalPlanChange(marker: String, strategyConfirmed: Boolean = false) = scopedTransaction {
        val changes = pendingDao.all().filter { it.type == SnapshotProtection.LOCAL_PLAN_CHANGE }
        val confirmed = changes.firstOrNull { it.clientId == marker } ?: return@scopedTransaction
        val hasStrategy = confirmed.planId?.let { strategyDao.byPlanId(it) } != null
        pendingDao.delete(changes.filter {
            it.planId == confirmed.planId && it.id <= confirmed.id &&
                LocalPlanChangeIntent.mayClear(it, hasStrategy, strategyConfirmed)
        }.map { it.id })
    }

    suspend fun saveConfirmedVersions(id: Long, planVersion: Long?, strategyVersion: Long?) = scopedTransaction {
        planVersion?.let { planDao.updateVersion(id, it) }
        strategyVersion?.let { strategyDao.updateVersion(id, it) }
    }

    suspend fun updateLocalStrategy(strategy: StrategySnapshotEntity) =
        strategyDao.upsertAll(listOf(strategy))

    suspend fun deletePlan(inputId: Long): String = scopedTransaction {
        val id = resolvePlanId(inputId)
        val marker = "plan-delete-${UUID.randomUUID()}"
        pendingDao.insert(PendingRecordEntity(type = "plan_delete", planId = id, clientId = marker, baseVersion = planDao.byId(id)?.version, localSnapshot = Json.encodeToString(DeletedSnapshot(plan = planDao.byId(id), strategy = strategyDao.byPlanId(id)))))
        val previous = confirmation("plan", id) ?: LocalConfirmation("plan", 0, 0)
        saveConfirmation("plan", id, previous.copy(deleted = true))
        scheduleDao.markPlanDeleted(id)
        pendingDao.all().filter { it.type == "schedule_upsert" }.forEach { row ->
            val queued = Json.decodeFromString<SchedulePendingUpsert>(row.payload.orEmpty())
            if (queued.request.linkedPlanId?.let { resolvePlanId(it) } == id) {
                pendingDao.update(row.copy(payload = Json.encodeToString(queued.copy(request = queued.request.copy(linkedPlanId = null)))))
            }
        }
        planDao.delete(id)
        strategyDao.deleteByPlanId(id)
        marker
    }

    /** All references move together, including records created before the create response arrived. */
    suspend fun replacePlanId(localId: Long, serverId: Long) = scopedTransaction { mapPlanId(localId, serverId) }

    private suspend fun mapPlanId(localId: Long, serverId: Long) {
        require(serverId > 0)
        if (localId == serverId) return
        require(localId < 0 && resolvePlanId(localId) in setOf(localId, serverId)) { "Conflicting plan identity" }
        if (pendingDao.countByClientId("plan-identity-$localId") == 0) pendingDao.insert(PendingRecordEntity(type = "plan_identity", planId = serverId, clientId = "plan-identity-$localId", payload = localId.toString()))
        planDao.delete(serverId)
        planDao.replaceId(localId, serverId)
        historyDao.mapPlan(dataScope(),localId,serverId)
        mapBehaviorPlan(localId, serverId)
        strategyDao.deleteByPlanId(serverId)
        strategyDao.replacePlanId(localId, serverId)
        scheduleDao.replaceLinkedPlanId(localId, serverId)
        val aggregates = aggregateDao.all()
        aggregates.filter { it.planId == localId }.forEach { old ->
            val existing = aggregates.firstOrNull { it.planId == serverId && it.packageName == old.packageName && it.sourceLevel == old.sourceLevel }
            aggregateDao.upsertAll(listOf(old.copy(planId = serverId, totalDurationMs = old.totalDurationMs + (existing?.totalDurationMs ?: 0), occurrenceCount = old.occurrenceCount + (existing?.occurrenceCount ?: 0), lastEndedAt = listOfNotNull(old.lastEndedAt, existing?.lastEndedAt).maxOrNull())))
        }
        aggregateDao.deleteByPlanId(localId)
        pendingDao.all().filter { it.type == "local_confirmation" && it.planId == localId }.forEach { row ->
            val kind = Json.decodeFromString<LocalConfirmation>(row.payload.orEmpty()).kind
            if (kind in setOf("plan", "strategy")) {
                val key = confirmationKey(kind, serverId)
                check(pendingDao.byClientId(key) == null) { "Conflicting mapped local confirmation" }
                pendingDao.update(row.copy(clientId = key))
            }
        }
        // A restored backup can reuse the old numeric ID; a self-alias must disappear.
        pendingDao.all().filter { it.type == "plan_restoration" && it.planId == localId && it.payload == serverId.toString() }.forEach { pendingDao.delete(listOf(it.id)) }
        pendingDao.replaceProtectedPlanId(localId, serverId)
        pendingDao.all().forEach { p ->
            val payload = when (p.type) {
                "plan_upsert" -> Json.encodeToString(Json.decodeFromString<SyncPlanItem>(p.payload.orEmpty()).copy(id = serverId))
                "strategy_upsert" -> Json.decodeFromString<SyncStrategyItem>(p.payload.orEmpty()).let { if (it.planId == localId) Json.encodeToString(it.copy(planId = serverId)) else p.payload }
                "schedule_upsert" -> Json.decodeFromString<SchedulePendingUpsert>(p.payload.orEmpty()).let { if (it.request.linkedPlanId == localId) Json.encodeToString(it.copy(request = it.request.copy(linkedPlanId = serverId))) else p.payload }
                else -> p.payload
            }
            if ((p.type != "plan_upsert" || p.planId == serverId) && payload != p.payload) pendingDao.update(p.copy(payload = payload))
        }
    }

    /** Acknowledgement removes only the transmitted row; later edits retain their own snapshot. */
    suspend fun acknowledgePlan(sent: PendingRecordEntity, serverId: Long, version: Long) = scopedTransaction {
        check(sent.scope == dataScope()) { "上传身份已变化" }
        val localId = requireNotNull(sent.planId)
        if (localId < 0) mapPlanId(localId, serverId)
        recordAcknowledgement("plan", serverId, Json.decodeFromString<SyncPlanItem>(sent.payload.orEmpty()).baseVersion, version)
        planDao.updateVersion(serverId, version)
        pendingDao.delete(listOf(sent.id))
        pendingDao.all().filter { it.type == "plan_delete" && it.planId == serverId }.forEach { pendingDao.update(it.copy(baseVersion = version)) }
        pendingDao.all().filter { it.type == "plan_upsert" && it.planId == serverId }.forEach { p ->
            val item = Json.decodeFromString<SyncPlanItem>(p.payload.orEmpty())
            pendingDao.update(p.copy(payload = Json.encodeToString(item.copy(id = serverId, baseVersion = version))))
        }
    }

    suspend fun acknowledgeStrategy(sent: PendingRecordEntity, version: Long) = scopedTransaction {
        check(sent.scope == dataScope()) { "上传身份已变化" }
        val planId = requireNotNull(sent.planId)
        recordAcknowledgement("strategy", planId, Json.decodeFromString<SyncStrategyItem>(sent.payload.orEmpty()).baseVersion, version)
        strategyDao.updateVersion(planId, version)
        pendingDao.delete(listOf(sent.id))
        pendingDao.all().filter { it.type == "strategy_upsert" && it.planId == planId }.forEach { p ->
            val item = Json.decodeFromString<SyncStrategyItem>(p.payload.orEmpty())
            pendingDao.update(p.copy(payload = Json.encodeToString(item.copy(baseVersion = version))))
        }
    }

    /** Upgrade marker-only installations once; the old local snapshot is the only recoverable payload. */
    suspend fun prepareOutbox() = scopedTransaction {
        seedLegacyHistory()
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
        planDao.all().filter { it.id < 0 && pendingDao.all().none { p -> p.type == "plan_upsert" && p.planId == it.id } }.forEach { updateLocalPlan(it, strategyChanged = true) }
        pendingDao.all().filter { it.type == "schedule_upsert" }.forEach { p ->
            val item = Json.decodeFromString<SchedulePendingUpsert>(p.payload.orEmpty())
            if (item.request.clientId == null) pendingDao.update(p.copy(payload = Json.encodeToString(item.copy(request = item.request.copy(clientId = p.clientId)))))
        }
    }

    suspend fun replaceStrategyPlanId(localPlanId: Long, serverPlanId: Long) =
        strategyDao.replacePlanId(localPlanId, serverPlanId)

    suspend fun schedules(): List<ScheduleSnapshotEntity> = scheduleDao.all()
    suspend fun schedule(id: Long): ScheduleSnapshotEntity? = scheduleDao.byId(resolveScheduleId(id))
    suspend fun saveLocalSchedule(item: ScheduleSnapshotEntity) = scheduleDao.upsertAll(listOf(item))
    suspend fun deleteLocalSchedule(id: Long) = scheduleDao.delete(id)

    suspend fun saveScheduleChange(input: ScheduleSnapshotEntity, original: ScheduleUpsertRequest) = scopedTransaction {
        require(com.oriva.app.api.validCoordinates(original.locationLat, original.locationLon)) { "地点坐标无效" }
        val canonicalId = resolveScheduleId(input.id)
        val linked = normalizedLinkedPlan(input.linkedPlanId)
        val snapshot = input.copy(id = canonicalId, version = if (canonicalId != input.id) scheduleDao.byId(canonicalId)?.version ?: input.version else requireNotNull(rebasedVersion("schedule", canonicalId, input.version, scheduleDao.byId(canonicalId)?.version)), linkedPlanId = linked, linkedPlanDeleted = input.linkedPlanDeleted || input.linkedPlanId != null && linked == null)
        val request = original.copy(linkedPlanId = normalizedLinkedPlan(original.linkedPlanId))
        require(PlanOccurrence.isSupportedRule(request.repeatRule)) { "暂不支持该重复规则" }
        scheduleDao.upsertAll(listOf(snapshot))
        enqueueScheduleUpsert(snapshot.id, snapshot.version.takeIf { snapshot.id > 0 }, request)
    }

    suspend fun enqueueScheduleUpsert(localId: Long, baseVersion: Long?, request: ScheduleUpsertRequest) = scopedTransaction {
        val marker = "schedule-${UUID.randomUUID()}"
        val previous = pendingDao.all().firstOrNull { it.type == "schedule_upsert" && Json.decodeFromString<SchedulePendingUpsert>(it.payload.orEmpty()).localId == localId }
        val identity = previous?.let { Json.decodeFromString<SchedulePendingUpsert>(it.payload.orEmpty()).request.clientId } ?: marker
        pendingDao.insert(PendingRecordEntity(type = "schedule_upsert", planId = null, clientId = marker, payload = Json.encodeToString(SchedulePendingUpsert(localId, baseVersion, request.copy(clientId = identity)))))
    }

    suspend fun enqueueScheduleDelete(inputId: Long, expectedScope: String? = null) = scopedTransaction {
        check(expectedScope == null || expectedScope == dataScope()) { "账号已变化，请重新打开编辑页" }
        val id = resolveScheduleId(inputId)
        pendingDao.insert(PendingRecordEntity(type = "schedule_delete", planId = null, clientId = "schedule-delete-${UUID.randomUUID()}", payload = id.toString(), baseVersion = scheduleDao.byId(id)?.version, localSnapshot = Json.encodeToString(DeletedSnapshot(schedule = scheduleDao.byId(id)))))
        scheduleDao.delete(id)
    }

    suspend fun acknowledgeSchedule(sent: PendingRecordEntity, serverId: Long, version: Long) = scopedTransaction {
        check(sent.scope == dataScope()) { "上传身份已变化" }
        require(serverId > 0 && version >= 0)
        val item = Json.decodeFromString<SchedulePendingUpsert>(sent.payload.orEmpty())
        if (item.localId != serverId) {
            require(item.localId < 0 && resolveScheduleId(item.localId) in setOf(item.localId, serverId)) { "Conflicting schedule identity" }
            if (pendingDao.countByClientId("schedule-identity-${item.localId}") == 0) pendingDao.insert(PendingRecordEntity(type = "schedule_identity", planId = serverId, clientId = "schedule-identity-${item.localId}", payload = item.localId.toString()))
        }
        recordAcknowledgement("schedule", serverId, item.baseVersion, version)
        val current = scheduleDao.byId(item.localId)
        if (item.localId != serverId) scheduleDao.delete(serverId)
        if (current != null) {
            scheduleDao.delete(item.localId)
            scheduleDao.upsertAll(listOf(current.copy(id = serverId, version = version)))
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

    // ---- 日常记录（REQ-039）：本地优先存储 + journal_upsert 同步出站 ----

    suspend fun journals(mood: String? = null, query: String? = null): List<JournalSnapshotEntity> {
        val normalizedMood = JournalRules.normalizeMood(mood)
        val needle = query?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
        return journalDao.active()
            .filter { row -> normalizedMood == null || row.mood == normalizedMood }
            .filter { row ->
                if (needle == null) true
                else {
                    val tags = JournalRules.parseTagsJson(row.tagsJson)
                    row.content.lowercase().contains(needle) ||
                        row.mood.orEmpty().lowercase().contains(needle) ||
                        row.entryDate.lowercase().contains(needle) ||
                        tags.any { it.lowercase().contains(needle) }
                }
            }
    }

    suspend fun journal(id: Long): JournalSnapshotEntity? = journalDao.byId(resolveJournalId(id))

    suspend fun saveJournalChange(
        entryDate: String,
        mood: String? = null,
        tags: List<String> = emptyList(),
        content: String,
        id: Long? = null,
        expectedScope: String? = null,
    ): Long = scopedTransaction {
        check(expectedScope == null || expectedScope == dataScope()) { "账号已变化，请重新打开编辑页" }
        require(JournalRules.isValidIsoDate(entryDate)) { "记录日期无效" }
        val cleanMood = JournalRules.normalizeMood(mood)
        val cleanTags = JournalRules.normalizeTags(tags)
        val cleanTagsJson = JournalRules.encodeTagsJson(cleanTags)
        val cleanContent = JournalRules.normalizeContent(content)
        val owner = scopeOwner(dataScope())

        val canonicalId = if (id == null) {
            -(UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE).coerceAtLeast(1L)
        } else {
            resolveJournalId(id)
        }
        val existing = if (id != null) journalDao.byId(canonicalId) else null
        if (id != null) {
            check(existing != null && existing.status == 1) { "日常记录不存在或已删除" }
        }
        val baseVersion = if (canonicalId > 0) {
            rebasedVersion("journal", canonicalId, existing?.version, existing?.version)
        } else {
            null
        }
        val marker = "journal-${UUID.randomUUID()}"
        val previousPending = pendingDao.all().firstOrNull {
            it.type == "journal_upsert" && Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()).localId == canonicalId
        }
        val stableClientId = existing?.clientId
            ?: previousPending?.let { Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()).item.clientId }
            ?: marker

        val entity = JournalSnapshotEntity(
            id = canonicalId,
            userId = owner,
            clientId = stableClientId,
            entryDate = entryDate,
            mood = cleanMood,
            tagsJson = cleanTagsJson,
            content = cleanContent,
            status = 1,
            version = existing?.version ?: 0L,
            createdAt = existing?.createdAt,
            updatedAt = existing?.updatedAt,
            scope = dataScope(),
        )
        journalDao.upsertAll(listOf(entity))
        val syncItem = SyncJournalItem(
            id = canonicalId.takeIf { it > 0 },
            baseVersion = baseVersion,
            clientId = stableClientId,
            entryDate = entryDate,
            mood = cleanMood,
            tags = cleanTags,
            content = cleanContent,
            status = 1,
        )
        pendingDao.insert(
            PendingRecordEntity(
                type = "journal_upsert",
                planId = null,
                clientId = marker,
                payload = Json.encodeToString(JournalPendingUpsert(canonicalId, baseVersion, syncItem)),
            )
        )
        canonicalId
    }

    /** Record pre-flight network attempt before sending a create so a lost response still keeps tombstone intent. */
    suspend fun prepareJournalSend(pendingId: Long): PendingRecordEntity? = scopedTransaction {
        val live = pendingById(pendingId) ?: return@scopedTransaction null
        if (live.type == "journal_upsert") {
            val queued = Json.decodeFromString<JournalPendingUpsert>(live.payload.orEmpty())
            val cid = queued.item.clientId
            if (queued.item.id == null && !cid.isNullOrBlank() && pendingDao.byClientId("journal-attempted:$cid") == null) {
                pendingDao.insert(
                    PendingRecordEntity(
                        type = "journal_attempted",
                        planId = null,
                        clientId = "journal-attempted:$cid",
                        payload = queued.localId.toString(),
                    )
                )
            }
        }
        live
    }

    suspend fun softDeleteJournal(inputId: Long, expectedScope: String? = null) = scopedTransaction {
        check(expectedScope == null || expectedScope == dataScope()) { "账号已变化，请重新打开编辑页" }
        val id = resolveJournalId(inputId)
        val existing = journalDao.byId(id) ?: return@scopedTransaction
        if (existing.status == 0) return@scopedTransaction
        val queuedRows = pendingDao.all().filter {
            it.type == "journal_upsert" && Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()).localId == id
        }
        val stableClientId = existing.clientId
            ?: queuedRows.firstNotNullOfOrNull { Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()).item.clientId }
        val hasIdentity = id > 0 || pendingDao.byClientId("journal-identity-$id") != null
        val hasAttempted = !stableClientId.isNullOrBlank() && pendingDao.byClientId("journal-attempted:$stableClientId") != null
        if (id < 0 && !hasIdentity && !hasAttempted) {
            // Never sent over network: purge draft & queued creates cleanly with zero content upload.
            pendingDao.delete(queuedRows.map { it.id })
            journalDao.delete(id)
            return@scopedTransaction
        }
        val tags = JournalRules.parseTagsJson(existing.tagsJson)
        journalDao.upsertAll(listOf(existing.copy(status = 0)))
        if (id < 0 && !hasIdentity) {
            // Network attempt already occurred: retain durable soft-delete intent so a lost create ACKs cleanly.
            if (queuedRows.isNotEmpty()) {
                queuedRows.forEach { row ->
                    val queued = Json.decodeFromString<JournalPendingUpsert>(row.payload.orEmpty())
                    pendingDao.update(
                        row.copy(
                            payload = Json.encodeToString(
                                queued.copy(item = queued.item.copy(status = 0))
                            )
                        )
                    )
                }
            } else {
                val clientId = stableClientId ?: "journal-${UUID.randomUUID()}"
                val syncItem = SyncJournalItem(
                    id = null,
                    baseVersion = null,
                    clientId = clientId,
                    entryDate = existing.entryDate,
                    mood = existing.mood,
                    tags = tags,
                    content = existing.content,
                    status = 0,
                )
                pendingDao.insert(
                    PendingRecordEntity(
                        type = "journal_upsert",
                        planId = null,
                        clientId = "journal-delete-${UUID.randomUUID()}",
                        payload = Json.encodeToString(JournalPendingUpsert(id, null, syncItem)),
                    )
                )
            }
            return@scopedTransaction
        }
        val baseVersion = rebasedVersion("journal", id, existing.version, existing.version)
        val marker = "journal-delete-${UUID.randomUUID()}"
        val syncItem = SyncJournalItem(
            id = id,
            baseVersion = baseVersion,
            clientId = stableClientId,
            entryDate = existing.entryDate,
            mood = existing.mood,
            tags = tags,
            content = existing.content,
            status = 0,
        )
        pendingDao.insert(
            PendingRecordEntity(
                type = "journal_upsert",
                planId = null,
                clientId = marker,
                payload = Json.encodeToString(JournalPendingUpsert(id, baseVersion, syncItem)),
            )
        )
    }

    suspend fun acknowledgeJournal(
        sent: PendingRecordEntity,
        serverId: Long,
        version: Long,
        remoteStatus: Int? = null,
    ) = scopedTransaction {
        check(sent.scope == dataScope()) { "上传身份已变化" }
        require(serverId > 0 && version >= 0)
        val queued = Json.decodeFromString<JournalPendingUpsert>(sent.payload.orEmpty())
        if (queued.localId != serverId) {
            require(queued.localId < 0 && resolveJournalId(queued.localId) in setOf(queued.localId, serverId)) { "Conflicting journal identity" }
            if (pendingDao.countByClientId("journal-identity-${queued.localId}") == 0) {
                pendingDao.insert(
                    PendingRecordEntity(
                        type = "journal_identity",
                        planId = serverId,
                        clientId = "journal-identity-${queued.localId}",
                        payload = queued.localId.toString(),
                    )
                )
            }
        }
        queued.item.clientId?.takeIf { it.isNotBlank() }?.let { cid ->
            pendingDao.deleteByClientId("journal-attempted:$cid")
        }
        recordAcknowledgement("journal", serverId, queued.baseVersion, version)
        val current = journalDao.byId(queued.localId)
        val localIsDeleted = current == null || current.status == 0
        val needsRemoteDelete = localIsDeleted && remoteStatus != 0
        if (queued.localId != serverId) journalDao.delete(serverId)
        if (current != null) {
            journalDao.delete(queued.localId)
            journalDao.upsertAll(listOf(current.copy(id = serverId, version = version, clientId = current.clientId ?: queued.item.clientId)))
        }
        pendingDao.delete(listOf(sent.id))
        var hasQueuedDelete = false
        pendingDao.all().filter { it.type == "journal_upsert" }.forEach { p ->
            val later = Json.decodeFromString<JournalPendingUpsert>(p.payload.orEmpty())
            if (later.localId == queued.localId || later.localId == serverId) {
                if (later.item.status == 0) hasQueuedDelete = true
                pendingDao.update(
                    p.copy(
                        payload = Json.encodeToString(
                            later.copy(
                                localId = serverId,
                                baseVersion = version,
                                item = later.item.copy(id = serverId, baseVersion = version),
                            )
                        )
                    )
                )
            }
        }
        if (needsRemoteDelete && !hasQueuedDelete) {
            val baseItem = current?.let {
                SyncJournalItem(
                    id = serverId,
                    baseVersion = version,
                    clientId = it.clientId ?: queued.item.clientId,
                    entryDate = it.entryDate,
                    mood = it.mood,
                    tags = JournalRules.parseTagsJson(it.tagsJson),
                    content = it.content,
                    status = 0,
                )
            } ?: queued.item.copy(id = serverId, baseVersion = version, status = 0)
            pendingDao.insert(
                PendingRecordEntity(
                    type = "journal_upsert",
                    planId = null,
                    clientId = "journal-delete-${UUID.randomUUID()}",
                    payload = Json.encodeToString(JournalPendingUpsert(serverId, version, baseItem)),
                )
            )
        }
    }

    suspend fun exportJournalsMarkdown(mood: String? = null, query: String? = null): String {
        val items = journals(mood, query).map {
            JournalExportItem(
                id = it.id,
                entryDate = it.entryDate,
                mood = it.mood,
                tags = JournalRules.parseTagsJson(it.tagsJson),
                content = it.content,
            )
        }
        val scopeLabel = if (dataScope() == "local\nlocal") "本地游客模式" else "个人空间"
        return JournalRules.exportMarkdown(items, scopeLabel = scopeLabel)
    }

    // ---- 跨端插件清单与通用键值存储（v2.6 Room v13）：dataScope + pluginId 双重隔离 ----

    suspend fun userPlugins(): List<UserPluginEntity> = scopedTransaction { userPluginDao.active() }

    suspend fun allUserPlugins(): List<UserPluginEntity> = scopedTransaction { userPluginDao.all() }

    suspend fun userPlugin(pluginId: String): UserPluginEntity? = scopedTransaction { userPluginDao.byPluginId(pluginId) }

    suspend fun effectiveUserPlugins(): List<UserPluginEntity> = scopedTransaction { userPluginDao.all() }

    suspend fun pendingUserPluginIds(): Set<String> = scopedTransaction {
        pendingUserPluginIdsUnsafe()
    }

    suspend fun effectiveUserPluginsSnapshot(): EffectiveUserPluginsSnapshot =
        withEffectiveUserPluginsSnapshot { it }

    suspend fun <T> withEffectiveUserPluginsSnapshot(project: (EffectiveUserPluginsSnapshot) -> T): T = scopedTransaction {
        project(EffectiveUserPluginsSnapshot(dataScope(), userPluginDao.all(), pendingUserPluginIdsUnsafe()))
    }

    private suspend fun pendingUserPluginIdsUnsafe(): Set<String> =
        pendingDao.all()
            .filter { it.type == "user_plugin_upsert" }
            .mapNotNull { row ->
                runCatching { Json.decodeFromString<UserPluginPendingUpsert>(row.payload.orEmpty()).item.pluginId }.getOrNull()
            }
            .toSet()

    data class CloudPluginApprovalExpectation(
        val sourceId: String,
        val pluginVersion: String,
        val signerSha256: String?,
        val syncVersion: Long,
    )

    suspend fun saveUserPlugin(
        pluginId: String,
        pluginVersion: String,
        sourceId: String,
        enabled: Boolean,
        configJson: String? = null,
        deleted: Boolean = false,
        preserveConfigWhenNull: Boolean = true,
        signerSha256: String? = null,
    ) {
        scopedTransaction {
            saveUserPluginInTransaction(
                pluginId = pluginId,
                pluginVersion = pluginVersion,
                sourceId = sourceId,
                enabled = enabled,
                configJson = configJson,
                deleted = deleted,
                preserveConfigWhenNull = preserveConfigWhenNull,
                signerSha256 = signerSha256,
                expectedCloudApproval = null,
            )
        }
    }

    suspend fun saveApprovedUserPluginChange(
        pluginId: String,
        pluginVersion: String,
        sourceId: String,
        enabled: Boolean,
        configJson: String? = null,
        deleted: Boolean = false,
        preserveConfigWhenNull: Boolean = false,
        signerSha256: String? = null,
        expectedCloudApproval: CloudPluginApprovalExpectation,
    ): Boolean = scopedTransaction {
        saveUserPluginInTransaction(
            pluginId = pluginId,
            pluginVersion = pluginVersion,
            sourceId = sourceId,
            enabled = enabled,
            configJson = configJson,
            deleted = deleted,
            preserveConfigWhenNull = preserveConfigWhenNull,
            signerSha256 = signerSha256,
            expectedCloudApproval = expectedCloudApproval,
        )
    }

    private suspend fun saveUserPluginInTransaction(
        pluginId: String,
        pluginVersion: String,
        sourceId: String,
        enabled: Boolean,
        configJson: String?,
        deleted: Boolean,
        preserveConfigWhenNull: Boolean,
        signerSha256: String?,
        expectedCloudApproval: CloudPluginApprovalExpectation?,
    ): Boolean {
        require(pluginId.isNotBlank() && pluginId.length <= 128) { "插件标识无效" }
        require(pluginVersion.isNotBlank() && pluginVersion.length <= 64) { "插件版本无效" }
        require(sourceId.isNotBlank() && sourceId.length <= 64) { "插件来源无效" }
        val existing = userPluginDao.byPluginId(pluginId)
        if (expectedCloudApproval != null) {
            if (existing == null || existing.deleted || !existing.cloudUpdateNeedsApproval) return false
            if (existing.sourceId != expectedCloudApproval.sourceId ||
                existing.pluginVersion != expectedCloudApproval.pluginVersion ||
                existing.signerSha256 != expectedCloudApproval.signerSha256 ||
                existing.syncVersion != expectedCloudApproval.syncVersion
            ) {
                return false
            }
        }
        val signer = signerSha256 ?: existing?.takeIf { it.sourceId == sourceId }?.signerSha256
            ?: BuiltInPluginSigners.bySource[sourceId]
        require(signer == null || signer.matches(Regex("(?:[0-9A-F]{2}:){31}[0-9A-F]{2}")))
        if (!deleted && existing != null && !existing.deleted && existing.sourceId == sourceId &&
            existing.signerSha256 != null) {
            check(signer == existing.signerSha256) { "Existing plugin signer authorization cannot be replaced" }
        }
        val effectiveConfigJson = when {
            deleted -> null
            configJson != null -> configJson
            preserveConfigWhenNull -> existing?.takeIf {
                !it.deleted && it.sourceId == sourceId && it.pluginVersion == pluginVersion &&
                    it.signerSha256 != null && it.signerSha256 == signer
            }?.configJson
            else -> null
        }
        effectiveConfigJson?.let { validatePluginJson(it, "插件配置") }
        val pendingRows = pendingDao.all().filter {
            it.type == "user_plugin_upsert" && Json.decodeFromString<UserPluginPendingUpsert>(it.payload.orEmpty()).item.pluginId == pluginId
        }
        // An unsynced create may already be on the wire. Preserve its successor tombstone.
        if (deleted && existing == null && pendingRows.isEmpty()) return false
        val synced = existing?.synced == true
        val baseVersion = if (synced) existing?.syncVersion else null
        userPluginDao.upsertAll(
            listOf(
                UserPluginEntity(
                    pluginId = pluginId,
                    pluginVersion = pluginVersion,
                    sourceId = sourceId,
                    enabled = enabled,
                    configJson = effectiveConfigJson,
                    syncVersion = existing?.syncVersion ?: 0L,
                    deleted = deleted,
                    createdAt = existing?.createdAt,
                    updatedAt = existing?.updatedAt,
                    synced = synced,
                    scope = dataScope(),
                    signerSha256 = signer.takeUnless { deleted },
                )
            )
        )
        val syncItem = SyncUserPluginItem(
            pluginId = pluginId,
            pluginVersion = pluginVersion,
            sourceId = sourceId,
            enabled = enabled,
            configJson = effectiveConfigJson.takeUnless { deleted },
            baseVersion = baseVersion,
            deleted = deleted,
        )
        val latest = pendingRows.lastOrNull()
        if (latest != null) {
            if (pendingRows.size > 1) pendingDao.delete(pendingRows.dropLast(1).map { it.id })
            val prevQueued = Json.decodeFromString<UserPluginPendingUpsert>(latest.payload.orEmpty())
            val mergedItem = syncItem.copy(baseVersion = prevQueued.item.baseVersion ?: baseVersion)
            val nextSeq = prevQueued.mutationSeq + 1L
            pendingDao.update(latest.copy(payload = Json.encodeToString(UserPluginPendingUpsert(mergedItem, mutationSeq = nextSeq))))
        } else {
            pendingDao.insert(
                PendingRecordEntity(
                    type = "user_plugin_upsert",
                    planId = null,
                    clientId = "user-plugin-${UUID.randomUUID()}",
                    payload = Json.encodeToString(UserPluginPendingUpsert(syncItem, mutationSeq = 1L)),
                )
            )
        }
        return true
    }

    suspend fun acknowledgeUserPlugin(sent: PendingRecordEntity, version: Long?) = scopedTransaction {
        check(sent.scope == dataScope()) { "上传身份已变化" }
        require(version == null || version >= 0)
        val sentQueued = Json.decodeFromString<UserPluginPendingUpsert>(sent.payload.orEmpty())
        val pluginId = sentQueued.item.pluginId
        val updates = pendingDao.all().filter { it.type == "user_plugin_upsert" }
        var sentIsCurrent = false
        for (row in updates) {
            val live = Json.decodeFromString<UserPluginPendingUpsert>(row.payload.orEmpty())
            if (live.item.pluginId != pluginId) continue
            if (row.id == sent.id && live.mutationSeq == sentQueued.mutationSeq) {
                pendingDao.delete(listOf(row.id))
                sentIsCurrent = true
            } else {
                pendingDao.update(row.copy(payload = Json.encodeToString(live.copy(item = live.item.copy(baseVersion = version)))))
            }
        }
        val current = userPluginDao.byPluginId(pluginId)
        if (current != null) {
            if (sentIsCurrent && version == null && current.deleted) {
                userPluginDao.delete(pluginId)
            } else {
                userPluginDao.upsertAll(listOf(current.copy(syncVersion = version ?: 0L, synced = version != null)))
            }
        }
    }

    suspend fun rebaseUserPluginPending(sent: PendingRecordEntity, remote: SyncUserPluginView?) = scopedTransaction {
        check(sent.scope == dataScope()) { "上传身份已变化" }
        val queued = Json.decodeFromString<UserPluginPendingUpsert>(sent.payload.orEmpty())
        val pluginId = queued.item.pluginId
        val nextBase = remote?.syncVersion
        require(nextBase == null || nextBase >= 0)
        userPluginDao.byPluginId(pluginId)?.let { current ->
            userPluginDao.upsertAll(listOf(current.copy(syncVersion = nextBase ?: 0L, synced = remote != null)))
        }
        var newest: PendingRecordEntity? = null
        for (row in pendingDao.all().filter { it.type == "user_plugin_upsert" }) {
            val live = Json.decodeFromString<UserPluginPendingUpsert>(row.payload.orEmpty())
            if (live.item.pluginId != pluginId) continue
            val rebased = row.copy(payload = Json.encodeToString(live.copy(item = live.item.copy(baseVersion = nextBase))))
            pendingDao.update(rebased)
            newest = rebased
        }
        newest
    }

    private suspend fun mergeUserPlugins(remote: List<SyncUserPluginView>) {
        val pendingIds = pendingDao.all()
            .filter { it.type == "user_plugin_upsert" }
            .map { Json.decodeFromString<UserPluginPendingUpsert>(it.payload.orEmpty()).item.pluginId }
            .toSet()
        val existing = userPluginDao.all().associateBy { it.pluginId }
        for (row in remote) {
            if (row.pluginId in pendingIds) continue
            val old = existing[row.pluginId]
            if (old?.synced == true && row.syncVersion < old.syncVersion) continue
            val builtInSigner = BuiltInPluginSigners.bySource[row.sourceId]
            val customPinned = old?.takeIf {
                !row.deleted && builtInSigner == null && !it.deleted &&
                    BuiltInPluginSigners.bySource[it.sourceId] == null && it.signerSha256 != null
            }
            val merged = if (customPinned != null) {
                // The wire format has no signer proof. Advance only the cursor used by local writes.
                customPinned.copy(
                    syncVersion = maxOf(customPinned.syncVersion, row.syncVersion),
                    synced = true,
                    cloudUpdateNeedsApproval = customPinned.sourceId != row.sourceId ||
                        customPinned.pluginVersion != row.pluginVersion ||
                        customPinned.enabled != row.enabled ||
                        customPinned.configJson != row.configJson,
                )
            } else {
                val trustedSigner = builtInSigner.takeUnless { row.deleted }
                UserPluginEntity(
                    pluginId = row.pluginId,
                    pluginVersion = row.pluginVersion,
                    sourceId = row.sourceId,
                    enabled = trustedSigner != null && row.enabled,
                    configJson = row.configJson.takeIf { trustedSigner != null },
                    syncVersion = row.syncVersion,
                    deleted = row.deleted,
                    createdAt = row.createdAt,
                    updatedAt = row.updatedAt,
                    synced = true,
                    scope = dataScope(),
                    signerSha256 = trustedSigner,
                    cloudUpdateNeedsApproval = !row.deleted && trustedSigner == null,
                )
            }
            userPluginDao.upsertAll(listOf(merged))
        }
    }

    suspend fun getPluginRecord(pluginId: String, recordKey: String): String? = scopedTransaction {
        validatePluginStorageKey(pluginId, recordKey)
        pluginRecordDao.byKey(pluginId, recordKey)?.takeIf { !it.deleted }?.payloadJson
    }

    suspend fun listPluginRecords(pluginId: String, prefix: String? = null): List<Pair<String, String>> = scopedTransaction {
        require(pluginId.isNotBlank() && pluginId.length <= 128 && pluginId.none { it.isISOControl() }) { "插件标识无效" }
        val p = prefix?.takeIf { it.isNotEmpty() }
        pluginRecordDao.activeForPlugin(pluginId)
            .filter { p == null || it.recordKey.startsWith(p) }
            .map { it.recordKey to it.payloadJson }
    }

    suspend fun setPluginRecord(pluginId: String, recordKey: String, payloadJson: String) = scopedTransaction {
        validatePluginStorageKey(pluginId, recordKey)
        validatePluginJson(payloadJson, "单条插件数据")
        val existing = pluginRecordDao.byKey(pluginId, recordKey)
        if (existing == null || existing.deleted) {
            val activeCount = pluginRecordDao.countActiveForPlugin(pluginId)
            require(activeCount < MAX_PLUGIN_RECORDS_PER_PLUGIN) {
                "单插件存储键数量已达上限（200 条）"
            }
        }
        val synced = existing?.synced == true
        val baseVersion = if (synced) existing?.version else null
        val mutationClientId = "prec-${UUID.randomUUID()}"
        val pendingRows = pendingDao.all().filter { row ->
            row.type == "plugin_record_upsert" &&
                Json.decodeFromString<PluginRecordPendingUpsert>(row.payload.orEmpty()).item.let {
                    it.pluginId == pluginId && it.recordKey == recordKey
                }
        }
        pluginRecordDao.upsertAll(
            listOf(
                PluginRecordEntity(
                    pluginId = pluginId,
                    recordKey = recordKey,
                    payloadJson = payloadJson,
                    version = existing?.version ?: 0L,
                    deleted = false,
                    clientId = mutationClientId,
                    createdAt = existing?.createdAt,
                    updatedAt = existing?.updatedAt,
                    synced = synced,
                    scope = dataScope(),
                )
            )
        )
        val syncItem = SyncPluginRecordItem(
            pluginId = pluginId,
            recordKey = recordKey,
            payloadJson = payloadJson,
            baseVersion = baseVersion,
            deleted = false,
            clientId = mutationClientId,
        )
        val latest = pendingRows.lastOrNull()
        if (latest != null) {
            if (pendingRows.size > 1) pendingDao.delete(pendingRows.dropLast(1).map { it.id })
            val prevQueued = Json.decodeFromString<PluginRecordPendingUpsert>(latest.payload.orEmpty())
            val mergedItem = syncItem.copy(baseVersion = prevQueued.item.baseVersion ?: baseVersion)
            pendingDao.update(latest.copy(clientId = mutationClientId, payload = Json.encodeToString(PluginRecordPendingUpsert(mergedItem))))
        } else {
            pendingDao.insert(
                PendingRecordEntity(
                    type = "plugin_record_upsert",
                    planId = null,
                    clientId = mutationClientId,
                    payload = Json.encodeToString(PluginRecordPendingUpsert(syncItem)),
                )
            )
        }
    }

    suspend fun removePluginRecord(pluginId: String, recordKey: String) = scopedTransaction {
        validatePluginStorageKey(pluginId, recordKey)
        val existing = pluginRecordDao.byKey(pluginId, recordKey) ?: return@scopedTransaction
        val pendingRows = pendingDao.all().filter { row ->
            row.type == "plugin_record_upsert" &&
                Json.decodeFromString<PluginRecordPendingUpsert>(row.payload.orEmpty()).item.let {
                    it.pluginId == pluginId && it.recordKey == recordKey
                }
        }
        if (!existing.synced) {
            pendingDao.delete(pendingRows.map { it.id })
            pluginRecordDao.delete(pluginId, recordKey)
            return@scopedTransaction
        }
        if (existing.deleted && pendingRows.any { Json.decodeFromString<PluginRecordPendingUpsert>(it.payload.orEmpty()).item.deleted }) {
            return@scopedTransaction
        }
        val mutationClientId = "prec-del-${UUID.randomUUID()}"
        pluginRecordDao.upsertAll(
            listOf(
                existing.copy(
                    payloadJson = "{}",
                    deleted = true,
                    clientId = mutationClientId,
                )
            )
        )
        val syncItem = SyncPluginRecordItem(
            pluginId = pluginId,
            recordKey = recordKey,
            payloadJson = "{}",
            baseVersion = existing.version,
            deleted = true,
            clientId = mutationClientId,
        )
        val latest = pendingRows.lastOrNull()
        if (latest != null) {
            if (pendingRows.size > 1) pendingDao.delete(pendingRows.dropLast(1).map { it.id })
            val prevQueued = Json.decodeFromString<PluginRecordPendingUpsert>(latest.payload.orEmpty())
            val mergedItem = syncItem.copy(baseVersion = prevQueued.item.baseVersion ?: existing.version)
            pendingDao.update(latest.copy(clientId = mutationClientId, payload = Json.encodeToString(PluginRecordPendingUpsert(mergedItem))))
        } else {
            pendingDao.insert(
                PendingRecordEntity(
                    type = "plugin_record_upsert",
                    planId = null,
                    clientId = mutationClientId,
                    payload = Json.encodeToString(PluginRecordPendingUpsert(syncItem)),
                )
            )
        }
    }

    suspend fun acknowledgePluginRecord(sent: PendingRecordEntity, version: Long) = scopedTransaction {
        check(sent.scope == dataScope()) { "上传身份已变化" }
        require(version >= 0)
        val queued = Json.decodeFromString<PluginRecordPendingUpsert>(sent.payload.orEmpty())
        val current = pluginRecordDao.byKey(queued.item.pluginId, queued.item.recordKey)
        if (current != null) {
            pluginRecordDao.upsertAll(listOf(current.copy(version = version, synced = true)))
        }
        pendingDao.delete(listOf(sent.id))
        pendingDao.all().filter { it.type == "plugin_record_upsert" }.forEach { row ->
            val later = Json.decodeFromString<PluginRecordPendingUpsert>(row.payload.orEmpty())
            if (later.item.pluginId == queued.item.pluginId && later.item.recordKey == queued.item.recordKey) {
                pendingDao.update(row.copy(payload = Json.encodeToString(later.copy(item = later.item.copy(baseVersion = version)))))
            }
        }
    }

    suspend fun rebasePluginRecordPending(sent: PendingRecordEntity, remote: SyncPluginRecordView?) = scopedTransaction {
        check(sent.scope == dataScope()) { "上传身份已变化" }
        val queued = Json.decodeFromString<PluginRecordPendingUpsert>(sent.payload.orEmpty())
        val pluginId = queued.item.pluginId
        val recordKey = queued.item.recordKey
        val nextBase = remote?.version
        pluginRecordDao.byKey(pluginId, recordKey)?.let { current ->
            pluginRecordDao.upsertAll(listOf(current.copy(version = nextBase ?: 0L, synced = remote != null)))
        }
        pendingDao.all().filter { it.type == "plugin_record_upsert" }.forEach { row ->
            val item = Json.decodeFromString<PluginRecordPendingUpsert>(row.payload.orEmpty()).item
            if (item.pluginId == pluginId && item.recordKey == recordKey) {
                pendingDao.update(row.copy(payload = Json.encodeToString(PluginRecordPendingUpsert(item.copy(baseVersion = nextBase)))))
            }
        }
    }

    private suspend fun mergePluginRecords(remote: List<SyncPluginRecordView>) {
        val pendingKeys = pendingDao.all()
            .filter { it.type == "plugin_record_upsert" }
            .map {
                val item = Json.decodeFromString<PluginRecordPendingUpsert>(it.payload.orEmpty()).item
                item.pluginId to item.recordKey
            }
            .toSet()
        val existing = pluginRecordDao.all().associateBy { it.pluginId to it.recordKey }
        remote.forEach { row ->
            val key = row.pluginId to row.recordKey
            if (key !in pendingKeys) {
                val old = existing[key]
                if (old == null || !old.synced || row.version >= old.version) {
                    pluginRecordDao.upsertAll(
                        listOf(
                            PluginRecordEntity(
                                pluginId = row.pluginId,
                                recordKey = row.recordKey,
                                payloadJson = row.payloadJson,
                                version = row.version,
                                deleted = row.deleted,
                                clientId = row.clientId,
                                createdAt = row.createdAt,
                                updatedAt = row.updatedAt,
                                synced = true,
                                scope = dataScope(),
                            )
                        )
                    )
                }
            }
        }
    }

    private fun validatePluginStorageKey(pluginId: String, recordKey: String) {
        require(pluginId.isNotBlank() && pluginId.length <= 128 && pluginId.none { it.isISOControl() }) { "插件标识无效" }
        require(recordKey.isNotBlank() && recordKey.length <= 128 && recordKey.none { it.isISOControl() }) { "存储键无效" }
    }

    internal fun validatePluginJson(raw: String, label: String = "单条插件数据") {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "${label}不能为空" }
        require(Charsets.UTF_8.newEncoder().canEncode(raw)) { "${label}包含无效字符（无法 UTF-8 编码）" }
        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_PLUGIN_RECORD_JSON_BYTES) {
            "${label}不得超过 16 KiB"
        }
        val validRoot = trimmed == "true" ||
            trimmed == "false" ||
            trimmed == "null" ||
            STRICT_JSON_NUMBER.matches(trimmed) ||
            trimmed.startsWith("{") ||
            trimmed.startsWith("[") ||
            trimmed.startsWith("\"")
        require(validRoot && runCatching { strictPluginJson.parseToJsonElement(trimmed) }.isSuccess) {
            "${label}必须是合法的单根 JSON"
        }
    }

    companion object {
        const val MAX_PLUGIN_RECORD_JSON_BYTES = 16 * 1024
        const val MAX_PLUGIN_RECORDS_PER_PLUGIN = 200
        private val STRICT_JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
        private val strictPluginJson = Json {
            isLenient = false
            allowSpecialFloatingPointValues = false
        }
        private val pendingMutex = Mutex()
        private val METADATA_TYPES = setOf("plan_identity", "schedule_identity", "journal_identity", "journal_attempted", "local_confirmation", "sync_conflict", "bulk_delete", "plan_restoration", "schedule_restoration", "history_seed")
    }
}

@kotlinx.serialization.Serializable
data class SchedulePendingUpsert(val localId: Long, val baseVersion: Long?, val request: ScheduleUpsertRequest)

@kotlinx.serialization.Serializable
data class JournalPendingUpsert(val localId: Long, val baseVersion: Long?, val item: SyncJournalItem)

data class EffectiveUserPluginsSnapshot(
    val scope: String,
    val plugins: List<UserPluginEntity>,
    val pendingIds: Set<String>,
)

@kotlinx.serialization.Serializable
data class UserPluginPendingUpsert(
    val item: SyncUserPluginItem,
    val mutationSeq: Long = 0L,
)

@kotlinx.serialization.Serializable
data class PluginRecordPendingUpsert(val item: SyncPluginRecordItem)

private fun SyncScheduleView.toEntity() = ScheduleSnapshotEntity(
    id, userId, title, startDate, startTime, endDate, endTime, allDay, location, note,
    remindAdvanceMin, repeatRule, linkedPlanId, false, tzId, status, version,
    locationLat = locationLat, locationLon = locationLon,
)

private fun PlanSnapshotEntity.toSyncItem(identity: String) = SyncPlanItem(
    id = id.takeIf { it > 0 }, baseVersion = version.takeIf { id > 0 }, name = name, type = type,
    startTime = startTime, endTime = endTime, repeatRule = repeatRule, color = color, icon = icon,
    remindAdvanceMin = remindAdvanceMin, remindMethods = remindMethods, status = status, clientId = identity,
    endedOccurrenceDate = endedOccurrenceDate, statusLog = statusLog,
)
private fun StrategySnapshotEntity.toSyncItem() = SyncStrategyItem(planId, version.takeIf { planId > 0 }, null, StrategyWhitelistPayload.normalizeLegacy(whitelistApps), autoDnd, notifySilence)


/** One bounded provenance row per entity; never uploaded or counted as pending work. */
@kotlinx.serialization.Serializable
private data class LocalConfirmation(
    val kind: String,
    val fromVersion: Long,
    val toVersion: Long,
    val acceptsNullBase: Boolean = false,
    val deleted: Boolean = false,
)
