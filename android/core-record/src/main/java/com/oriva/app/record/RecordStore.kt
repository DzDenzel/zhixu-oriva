package com.oriva.app.record

import android.content.Context
import com.oriva.app.api.PlanTypeDefinition
import com.oriva.app.api.TokenStore
import com.oriva.app.api.dto.ExecutionRecordDto
import com.oriva.app.api.dto.ExecutionRecordRequest
import com.oriva.app.api.dto.RecordHistoryPage
import com.oriva.app.api.dto.RhythmBehavior
import com.oriva.app.api.dto.ScheduleUpsertRequest
import com.oriva.app.api.dto.SyncJournalView
import com.oriva.app.api.dto.SyncPlanTypeView
import com.oriva.app.api.dto.SyncPlanView
import com.oriva.app.api.dto.SyncPluginRecordView
import com.oriva.app.api.dto.SyncPullResponse
import com.oriva.app.api.dto.SyncScheduleView
import com.oriva.app.api.dto.SyncStrategyView
import com.oriva.app.api.dto.SyncUserPluginView
import com.oriva.app.api.dto.UnlockRecordDto
import com.oriva.app.api.dto.UnlockRecordRequest
import com.oriva.app.api.dto.ViolationRecordRequest
import com.oriva.app.record.entity.ExecutionHistoryEntity
import com.oriva.app.record.entity.JournalSnapshotEntity
import com.oriva.app.record.entity.PendingRecordEntity
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.app.record.entity.RecordHistoryCursor
import com.oriva.app.record.entity.ScheduleSnapshotEntity
import com.oriva.app.record.entity.StrategySnapshotEntity
import com.oriva.app.record.entity.UserPluginEntity
import kotlinx.coroutines.flow.flatMapLatest

/**
 * 本地记录采集 + 计划/策略快照缓存 + 离线补传队列（Room）统一门面。
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RecordStore private constructor(
    private val database: OrivaDatabase,
    private val historyScope: () -> String = ::currentHistoryScope,
    private val cancelReminder: (Long) -> Unit = {},
    private val txRunner: (suspend (suspend () -> Any?) -> Any?)? = null,
) {
    constructor(
        database: OrivaDatabase,
        historyScope: () -> String = ::currentHistoryScope,
        cancelReminder: (Long) -> Unit = {},
    ) : this(database, historyScope, cancelReminder, null)

    private val runner = RecordScopeRunner(database, historyScope, txRunner)
    private val planStrategyStore = PlanStrategyLocalStore(runner)
    private val historyStore = ExecutionHistoryStore(runner, planStrategyStore)
    private val scheduleStore = ScheduleLocalStore(runner)
    private val journalStore = JournalLocalStore(runner, historyStore::pendingById)
    private val pluginStateStore = PluginStateLocalStore(runner)
    private val reconciler by lazy { SnapshotReconciler(database, this, cancelReminder) }

    internal fun dataScope(): String = runner.dataScope()
    internal suspend fun <T> scopedTransaction(block: suspend () -> T): T = runner.scopedTransaction(block)
    fun currentScope(): String = runner.dataScope()

    /** Bind delayed telemetry to the identity that observed it, even after a sign-out. */
    fun forScope(scope: String): RecordStore = RecordStore(database, { scope }, cancelReminder, txRunner)

    val localRevision get() = runner.localRevision

    constructor(context: Context) : this(OrivaDatabase.get(context), cancelReminder = { ScheduleReminderScheduler(context).cancel(it) })

    internal val planDao get() = runner.planDao
    internal val strategyDao get() = runner.strategyDao
    internal val pendingDao get() = runner.pendingDao
    internal val scheduleDao get() = runner.scheduleDao
    internal val journalDao get() = runner.journalDao
    internal val userPluginDao get() = runner.userPluginDao
    internal val pluginRecordDao get() = runner.pluginRecordDao

    fun observeConfirmations() = TokenStore.state.flatMapLatest { auth ->
        forScope(auth.dataScope).observeScopedConfirmations(auth.dataScope)
    }
    internal fun observeScopedConfirmations(scope: String) = reconciler.observeConfirmations(scope)
    fun observeBulkDeletion() = TokenStore.state.flatMapLatest { reconciler.observeBulkDeletion() }
    suspend fun confirmations() = reconciler.confirmations()
    suspend fun bulkDeletion() = reconciler.bulkDeletion()
    suspend fun markConflict(row: PendingRecordEntity, remote: SyncPullResponse) = reconciler.markConflict(row, remote)
    suspend fun resolveConfirmation(expected: SyncConfirmation, keepMine: Boolean) = reconciler.resolve(expected, keepMine)
    suspend fun approveBulkDeletion(expected: BulkDeletion) = reconciler.approveBulkDeletion(expected)

    // ---- Plan types, plans & strategies ----

    suspend fun planTypes(): List<PlanTypeDefinition> = planStrategyStore.planTypes()
    suspend fun planTypeLabel(value: String?): String = planStrategyStore.planTypeLabel(value)
    suspend fun createPlanType(name: String, color: String): String = planStrategyStore.createPlanType(name, color)
    suspend fun renamePlanType(key: String, name: String, color: String? = null) = planStrategyStore.renamePlanType(key, name, color)
    suspend fun deletePlanType(key: String) = planStrategyStore.deletePlanType(key)
    suspend fun acknowledgePlanType(sent: PendingRecordEntity, version: Long) = planStrategyStore.acknowledgePlanType(sent, version)

    suspend fun saveLocalPlan(plan: PlanSnapshotEntity) = planStrategyStore.saveLocalPlan(plan)
    suspend fun saveLocalStrategy(strategy: StrategySnapshotEntity) = planStrategyStore.saveLocalStrategy(strategy)
    suspend fun plans(): List<PlanSnapshotEntity> = planStrategyStore.plans()
    suspend fun plan(id: Long): PlanSnapshotEntity? = planStrategyStore.plan(id)
    suspend fun strategy(planId: Long): StrategySnapshotEntity? = planStrategyStore.strategy(planId)
    suspend fun updateLocalPlan(input: PlanSnapshotEntity, strategyChanged: Boolean = false, strategy: StrategySnapshotEntity? = null): String =
        planStrategyStore.updateLocalPlan(input, strategyChanged, strategy)
    suspend fun hasPendingStrategyChange(planId: Long): Boolean = planStrategyStore.hasPendingStrategyChange(planId)
    suspend fun confirmLocalPlanChange(marker: String, strategyConfirmed: Boolean = false) =
        planStrategyStore.confirmLocalPlanChange(marker, strategyConfirmed)
    suspend fun saveConfirmedVersions(id: Long, planVersion: Long?, strategyVersion: Long?) =
        planStrategyStore.saveConfirmedVersions(id, planVersion, strategyVersion)
    suspend fun updateLocalStrategy(strategy: StrategySnapshotEntity) = planStrategyStore.updateLocalStrategy(strategy)
    suspend fun deletePlan(inputId: Long): String = planStrategyStore.deletePlan(inputId)
    suspend fun trashedPlans(): List<PlanSnapshotEntity> = planStrategyStore.trashedPlans()
    suspend fun planIncludingDeleted(id: Long): PlanSnapshotEntity? = planStrategyStore.planIncludingDeleted(id)
    suspend fun preparePlanSend(pendingId: Long): PendingRecordEntity? = planStrategyStore.preparePlanSend(pendingId)
    suspend fun softDeletePlan(inputId: Long, expectedScope: String? = null) = planStrategyStore.softDeletePlan(inputId, expectedScope)
    suspend fun restorePlan(inputId: Long, expectedScope: String? = null) = planStrategyStore.restorePlan(inputId, expectedScope)
    suspend fun purgePlan(inputId: Long, expectedScope: String? = null) = planStrategyStore.purgePlan(inputId, expectedScope)
    suspend fun replacePlanId(localId: Long, serverId: Long) = planStrategyStore.replacePlanId(localId, serverId)
    suspend fun acknowledgePlan(sent: PendingRecordEntity, serverId: Long, version: Long) =
        planStrategyStore.acknowledgePlan(sent, serverId, version)
    suspend fun acknowledgeStrategy(sent: PendingRecordEntity, version: Long) = planStrategyStore.acknowledgeStrategy(sent, version)
    suspend fun prepareOutbox() = planStrategyStore.prepareOutbox()
    suspend fun replaceStrategyPlanId(localPlanId: Long, serverPlanId: Long) = planStrategyStore.replaceStrategyPlanId(localPlanId, serverPlanId)

    /** Caller must supply a complete, successful, owner-checked snapshot. */
    suspend fun saveSnapshots(
        plans: List<SyncPlanView>,
        strategies: List<SyncStrategyView>,
        schedules: List<SyncScheduleView> = emptyList(),
        planTypes: List<SyncPlanTypeView> = emptyList(),
        journals: List<SyncJournalView>? = emptyList(),
        userPlugins: List<SyncUserPluginView>? = null,
        pluginRecords: List<SyncPluginRecordView>? = null,
        deletedPlans: List<SyncPlanView> = emptyList(),
        deletedStrategies: List<SyncStrategyView> = emptyList(),
        deletedSchedules: List<SyncScheduleView> = emptyList(),
    ) = scopedTransaction {
        val knownIds = planDao.all().mapTo(mutableSetOf()) { it.id }
        // Guest merges can transfer old record IDs to this owner. A newly visible plan
        // invalidates the append cursor; history keys make the replay idempotent.
        if (plans.any { it.id !in knownIds }) runner.historyDao.saveCursor(RecordHistoryCursor(dataScope()))
        reconciler.reconcile(
            remotePlans = plans,
            remoteStrategies = strategies,
            remoteSchedules = schedules,
            remoteJournals = journals,
            remoteDeletedPlans = deletedPlans,
            remoteDeletedStrategies = deletedStrategies,
            remoteDeletedSchedules = deletedSchedules,
        )
        planStrategyStore.mergePlanTypes(planTypes)
        if (userPlugins != null) pluginStateStore.mergeUserPlugins(userPlugins)
        if (pluginRecords != null) pluginStateStore.mergePluginRecords(pluginRecords)
    }

    // ---- Execution, unlock, behavior history & guest merge ----

    suspend fun executionHistory(scope: String = dataScope()): List<ExecutionRecordDto> = historyStore.executionHistory(scope)
    suspend fun executionHistoryForDates(fromDate: String, throughDate: String): List<ExecutionHistoryEntity> =
        historyStore.executionHistoryForDates(fromDate, throughDate)
    suspend fun unlockHistory(scope: String = dataScope()): List<UnlockRecordDto> = historyStore.unlockHistory(scope)
    suspend fun behaviorHistory(): List<RhythmBehavior> = historyStore.behaviorHistory()
    suspend fun historyCursor() = historyStore.historyCursor()
    suspend fun mergeHistory(page: RecordHistoryPage) = historyStore.mergeHistory(page)
    suspend fun claimUnownedHistory(instance: String) = historyStore.claimUnownedHistory(instance)
    suspend fun claimMergedHistory(instance: String, guestId: Long) = historyStore.claimMergedHistory(instance, guestId)
    suspend fun guestContentCount(scopes: List<String>): Int = historyStore.guestContentCount(scopes)
    suspend fun acceptGuestData(scopes: List<String>) = historyStore.acceptGuestData(scopes)
    suspend fun activeExecution(planId: Long): ExecutionRecordRequest? = historyStore.activeExecution(planId)
    suspend fun canBeginOccurrence(planId: Long, nowMillis: Long): Boolean = historyStore.canBeginOccurrence(planId, nowMillis)
    suspend fun beginOccurrence(planId: Long, nowMillis: Long): Boolean = historyStore.beginOccurrence(planId, nowMillis)
    suspend fun setPlanEnabled(planId: Long, enabled: Boolean, nowMillis: Long) = historyStore.setPlanEnabled(planId, enabled, nowMillis)
    suspend fun endOccurrence(planId: Long, nowMillis: Long, endEntirePlan: Boolean, method: String): Boolean =
        historyStore.endOccurrence(planId, nowMillis, endEntirePlan, method)
    suspend fun finishOccurrence(planId: Long, nowMillis: Long): Boolean = historyStore.finishOccurrence(planId, nowMillis)
    suspend fun enqueueExecution(req: ExecutionRecordRequest) = historyStore.enqueueExecution(req)
    suspend fun enqueueViolation(req: ViolationRecordRequest) = historyStore.enqueueViolation(req)
    suspend fun enqueueUnlock(req: UnlockRecordRequest) = historyStore.enqueueUnlock(req)
    suspend fun pending(): List<PendingRecordEntity> = historyStore.pending()
    suspend fun pendingById(id: Long): PendingRecordEntity? = historyStore.pendingById(id)
    suspend fun behaviorAggregates() = historyStore.behaviorAggregates()
    suspend fun removePending(ids: List<Long>) = historyStore.removePending(ids)

    suspend fun resolvePlanId(id: Long): Long = runner.resolvePlanId(id)
    suspend fun resolveScheduleId(id: Long): Long = runner.resolveScheduleId(id)
    suspend fun resolveJournalId(id: Long): Long = runner.resolveJournalId(id)

    internal suspend fun rememberPlanDeleted(id: Long) = runner.rememberPlanDeleted(id)
    internal suspend fun rememberRestoredSchedule(oldId: Long, newId: Long) = runner.rememberRestoredSchedule(oldId, newId)
    internal suspend fun moveRestoredPlanRecords(oldId: Long, newId: Long) = historyStore.moveRestoredPlanRecords(oldId, newId)

    // ---- Schedules ----

    suspend fun schedules(): List<ScheduleSnapshotEntity> = scheduleStore.schedules()
    suspend fun activeSchedulesLinkedToPlan(planId: Long): List<ScheduleSnapshotEntity> = scheduleStore.activeSchedulesLinkedToPlan(planId)
    suspend fun schedule(id: Long): ScheduleSnapshotEntity? = scheduleStore.schedule(id)
    suspend fun saveLocalSchedule(item: ScheduleSnapshotEntity) = scheduleStore.saveLocalSchedule(item)
    suspend fun deleteLocalSchedule(id: Long) = scheduleStore.deleteLocalSchedule(id)
    suspend fun saveScheduleChange(input: ScheduleSnapshotEntity, original: ScheduleUpsertRequest) =
        scheduleStore.saveScheduleChange(input, original)
    suspend fun enqueueScheduleUpsert(localId: Long, baseVersion: Long?, request: ScheduleUpsertRequest) =
        scheduleStore.enqueueScheduleUpsert(localId, baseVersion, request)
    suspend fun enqueueScheduleDelete(inputId: Long, expectedScope: String? = null) =
        scheduleStore.enqueueScheduleDelete(inputId, expectedScope)
    suspend fun trashedSchedules(): List<ScheduleSnapshotEntity> = scheduleStore.trashedSchedules()
    suspend fun scheduleIncludingDeleted(id: Long): ScheduleSnapshotEntity? = scheduleStore.scheduleIncludingDeleted(id)
    suspend fun prepareScheduleSend(pendingId: Long): PendingRecordEntity? = scheduleStore.prepareScheduleSend(pendingId)
    suspend fun softDeleteSchedule(inputId: Long, expectedScope: String? = null) = scheduleStore.softDeleteSchedule(inputId, expectedScope)
    suspend fun restoreSchedule(inputId: Long, expectedScope: String? = null): ScheduleSnapshotEntity? = scheduleStore.restoreSchedule(inputId, expectedScope)
    suspend fun purgeSchedule(inputId: Long, expectedScope: String? = null) = scheduleStore.purgeSchedule(inputId, expectedScope)
    suspend fun acknowledgeSchedule(sent: PendingRecordEntity, serverId: Long, version: Long) =
        scheduleStore.acknowledgeSchedule(sent, serverId, version)

    // ---- Journals (REQ-039) ----

    suspend fun journals(mood: String? = null, query: String? = null): List<JournalSnapshotEntity> = journalStore.journals(mood, query)
    suspend fun journal(id: Long): JournalSnapshotEntity? = journalStore.journal(id)
    suspend fun saveJournalChange(
        entryDate: String,
        mood: String? = null,
        tags: List<String> = emptyList(),
        content: String,
        id: Long? = null,
        expectedScope: String? = null,
    ): Long = journalStore.saveJournalChange(entryDate, mood, tags, content, id, expectedScope)
    suspend fun prepareJournalSend(pendingId: Long): PendingRecordEntity? = journalStore.prepareJournalSend(pendingId)
    suspend fun softDeleteJournal(inputId: Long, expectedScope: String? = null) = journalStore.softDeleteJournal(inputId, expectedScope)
    suspend fun trashedJournals(): List<JournalSnapshotEntity> = journalStore.trashedJournals()
    suspend fun journalIncludingDeleted(id: Long): JournalSnapshotEntity? = journalStore.journalIncludingDeleted(id)
    suspend fun restoreJournal(inputId: Long, expectedScope: String? = null) = journalStore.restoreJournal(inputId, expectedScope)
    suspend fun purgeJournal(inputId: Long, expectedScope: String? = null) = journalStore.purgeJournal(inputId, expectedScope)
    suspend fun acknowledgeJournal(
        sent: PendingRecordEntity,
        serverId: Long,
        version: Long,
        remoteStatus: Int? = null,
    ) = journalStore.acknowledgeJournal(sent, serverId, version, remoteStatus)
    suspend fun exportJournalsMarkdown(mood: String? = null, query: String? = null): String = journalStore.exportJournalsMarkdown(mood, query)

    suspend fun consumedRelocationNonces(): Set<String> =
        database.relocationNonceDao().allNonces().toSet()

    fun migrateScopeAtomically(
        sourceScope: String?,
        destinationScope: String?,
        consumedNonce: String? = null,
        instanceId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        allowIdempotentNonce: Boolean = false,
    ) = database.migrateScopeAtomically(
        sourceScope = sourceScope,
        destinationScope = destinationScope,
        consumedNonce = consumedNonce,
        instanceId = instanceId,
        nowMs = nowMs,
        allowIdempotentNonce = allowIdempotentNonce,
    )

    // ---- Plugins (v2.6 Room v13+) ----

    data class CloudPluginApprovalExpectation(
        val sourceId: String,
        val pluginVersion: String,
        val signerSha256: String?,
        val syncVersion: Long,
    )

    suspend fun userPlugins(): List<UserPluginEntity> = pluginStateStore.userPlugins()
    suspend fun allUserPlugins(): List<UserPluginEntity> = pluginStateStore.allUserPlugins()
    suspend fun userPlugin(pluginId: String): UserPluginEntity? = pluginStateStore.userPlugin(pluginId)
    suspend fun effectiveUserPlugins(): List<UserPluginEntity> = pluginStateStore.effectiveUserPlugins()
    suspend fun pendingUserPluginIds(): Set<String> = pluginStateStore.pendingUserPluginIds()
    suspend fun effectiveUserPluginsSnapshot(): EffectiveUserPluginsSnapshot = pluginStateStore.effectiveUserPluginsSnapshot()
    suspend fun <T> withEffectiveUserPluginsSnapshot(project: (EffectiveUserPluginsSnapshot) -> T): T =
        pluginStateStore.withEffectiveUserPluginsSnapshot(project)
    suspend fun saveUserPlugin(
        pluginId: String,
        pluginVersion: String,
        sourceId: String,
        enabled: Boolean,
        configJson: String? = null,
        deleted: Boolean = false,
        preserveConfigWhenNull: Boolean = true,
        signerSha256: String? = null,
    ) = pluginStateStore.saveUserPlugin(pluginId, pluginVersion, sourceId, enabled, configJson, deleted, preserveConfigWhenNull, signerSha256)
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
    ): Boolean = pluginStateStore.saveApprovedUserPluginChange(
        pluginId, pluginVersion, sourceId, enabled, configJson, deleted, preserveConfigWhenNull, signerSha256, expectedCloudApproval,
    )
    suspend fun acknowledgeUserPlugin(sent: PendingRecordEntity, version: Long?) = pluginStateStore.acknowledgeUserPlugin(sent, version)
    suspend fun rebaseUserPluginPending(sent: PendingRecordEntity, remote: SyncUserPluginView?) =
        pluginStateStore.rebaseUserPluginPending(sent, remote)

    suspend fun getPluginRecord(pluginId: String, recordKey: String): String? = pluginStateStore.getPluginRecord(pluginId, recordKey)
    suspend fun listPluginRecords(pluginId: String, prefix: String? = null): List<Pair<String, String>> =
        pluginStateStore.listPluginRecords(pluginId, prefix)
    suspend fun setPluginRecord(pluginId: String, recordKey: String, payloadJson: String) =
        pluginStateStore.setPluginRecord(pluginId, recordKey, payloadJson)
    fun setPluginRecordWithCommitGate(
        pluginId: String,
        recordKey: String,
        payloadJson: String,
        withCommitLock: (() -> Unit) -> Unit,
        commitGate: () -> Unit,
    ) = pluginStateStore.setPluginRecordWithCommitGate(pluginId, recordKey, payloadJson, withCommitLock, commitGate)
    suspend fun removePluginRecord(pluginId: String, recordKey: String) = pluginStateStore.removePluginRecord(pluginId, recordKey)
    fun removePluginRecordWithCommitGate(
        pluginId: String,
        recordKey: String,
        withCommitLock: (() -> Unit) -> Unit,
        commitGate: () -> Unit,
    ) = pluginStateStore.removePluginRecordWithCommitGate(pluginId, recordKey, withCommitLock, commitGate)
    suspend fun acknowledgePluginRecord(sent: PendingRecordEntity, version: Long) = pluginStateStore.acknowledgePluginRecord(sent, version)
    suspend fun rebasePluginRecordPending(sent: PendingRecordEntity, remote: SyncPluginRecordView?) =
        pluginStateStore.rebasePluginRecordPending(sent, remote)

    internal fun validatePluginJson(raw: String, label: String = "单条插件数据") =
        pluginStateStore.validatePluginJson(raw, label)

    companion object {
        const val MAX_PLUGIN_RECORD_JSON_BYTES = 16 * 1024
        const val MAX_PLUGIN_RECORDS_PER_PLUGIN = 200

        fun forUnitTest(
            database: OrivaDatabase,
            historyScope: () -> String,
            txRunner: suspend (suspend () -> Any?) -> Any? = { it() },
        ): RecordStore = RecordStore(database, historyScope, {}, txRunner)
    }
}
