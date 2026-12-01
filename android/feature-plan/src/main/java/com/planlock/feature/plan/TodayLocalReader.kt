package com.planlock.feature.plan

import android.content.Context
import com.planlock.app.api.HostApplication
import com.planlock.app.api.PlanTypeDefinition
import com.planlock.app.api.WeatherSnapshot
import com.planlock.app.api.WeatherStore
import com.planlock.app.api.dto.RhythmBehavior
import com.planlock.app.api.planLockPreferences
import com.planlock.app.record.RecordStore
import com.planlock.app.record.entity.JournalSnapshotEntity
import com.planlock.app.record.entity.PendingRecordEntity
import com.planlock.app.record.entity.PlanSnapshotEntity
import com.planlock.app.record.entity.ScheduleSnapshotEntity
import com.planlock.app.sync.AppSync
import com.planlock.app.sync.SyncOverview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class TodayLocalData(
    val plans: List<PlanSnapshotEntity>,
    val schedules: List<ScheduleSnapshotEntity>,
    val violations: Int,
    val unlocks: Int,
    val streak: Int,
    val weather: WeatherSnapshot?,
    val journals: List<JournalSnapshotEntity> = emptyList(),
    val customTypes: List<PlanTypeDefinition> = emptyList(),
)

data class TodayLocalRead(val data: TodayLocalData?, val error: String?)

class TodayLocalReader(
    private val plans: suspend () -> List<PlanSnapshotEntity>,
    private val schedules: suspend () -> List<ScheduleSnapshotEntity>,
    private val overview: suspend (Long?) -> SyncOverview,
    private val weather: suspend () -> WeatherSnapshot?,
    private val scopedPlans: (suspend (String) -> List<PlanSnapshotEntity>)? = null,
    private val scopedSchedules: (suspend (String) -> List<ScheduleSnapshotEntity>)? = null,
    private val scopedOverview: (suspend (String) -> SyncOverview)? = null,
    private val journals: (suspend () -> List<JournalSnapshotEntity>)? = null,
    private val scopedJournals: (suspend (String) -> List<JournalSnapshotEntity>)? = null,
    private val planTypes: (suspend () -> List<PlanTypeDefinition>)? = null,
    private val scopedPlanTypes: (suspend (String) -> List<PlanTypeDefinition>)? = null,
    private val behaviors: (suspend () -> List<RhythmBehavior>)? = null,
    private val scopedBehaviors: (suspend (String) -> List<RhythmBehavior>)? = null,
    private val pendingViolations: (suspend () -> List<PendingRecordEntity>)? = null,
    private val scopedPendingViolations: (suspend (String) -> List<PendingRecordEntity>)? = null,
) {
    /** Shared disk-only path for cold preload and every subsequent page refresh. */
    suspend fun read(userId: Long?, todayKey: String, scope: String = ""): TodayLocalRead = withContext(Dispatchers.IO) {
        try {
            val localPlans = if (scope.isNotEmpty() && scopedPlans != null) scopedPlans.invoke(scope) else plans()
            val localSchedules = if (scope.isNotEmpty() && scopedSchedules != null) scopedSchedules.invoke(scope) else schedules()
            val localJournals = if (scope.isNotEmpty() && scopedJournals != null) scopedJournals.invoke(scope) else journals?.invoke().orEmpty()
            val localTypes = if (scope.isNotEmpty() && scopedPlanTypes != null) scopedPlanTypes.invoke(scope) else planTypes?.invoke().orEmpty()
            val localBehaviors = if (scope.isNotEmpty() && scopedBehaviors != null) scopedBehaviors.invoke(scope) else behaviors?.invoke().orEmpty()
            val localPending = if (scope.isNotEmpty() && scopedPendingViolations != null) scopedPendingViolations.invoke(scope) else pendingViolations?.invoke().orEmpty()
            check(
                scope.isEmpty() || (
                    localPlans.all { it.scope == scope } &&
                        localSchedules.all { it.scope == scope } &&
                        localJournals.all { it.scope == scope } &&
                        localPending.all { it.scope == scope }
                    ),
            ) { "读取归属已变化" }
            val cached = if (scope.isNotEmpty() && scopedOverview != null) scopedOverview.invoke(scope) else overview(userId)
            val today = cached.today?.takeIf { it.date == todayKey }
            val localCounts = countTodayLocalDistractions(todayKey, localBehaviors, localPending)
            TodayLocalRead(
                data = TodayLocalData(
                    plans = localPlans,
                    schedules = localSchedules,
                    violations = maxOf((today?.violationCount ?: 0) + localCounts.unsyncedCount, localCounts.totalCount),
                    unlocks = today?.unlockCount ?: 0,
                    streak = cached.stats?.continuousDays ?: 0,
                    weather = weather(),
                    journals = localJournals,
                    customTypes = localTypes,
                ),
                error = null,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            TodayLocalRead(data = null, error = "本机数据读取失败，请重试")
        }
    }

    companion object {
        fun create(context: Context): TodayLocalReader {
            val app = context.applicationContext
            val store = RecordStore(app)
            val cache = AppSync.get(app).cache
            val weather = WeatherStore(app.planLockPreferences)
            return TodayLocalReader(store::plans, store::schedules, cache::read, weather::cachedSnapshot,
                scopedPlans = { store.forScope(it).plans() }, scopedSchedules = { store.forScope(it).schedules() }, scopedOverview = cache::readScope,
                journals = { store.journals() }, scopedJournals = { store.forScope(it).journals() },
                planTypes = { store.planTypes() }, scopedPlanTypes = { store.forScope(it).planTypes() },
                behaviors = { store.behaviorHistory() }, scopedBehaviors = { store.forScope(it).behaviorHistory() },
                pendingViolations = { store.pending().filter { it.type == "violation" } },
                scopedPendingViolations = { store.forScope(it).pending().filter { row -> row.type == "violation" } })
        }
    }
}

internal data class TodayLocalDistractionCounts(
    val totalCount: Int,
    val unsyncedCount: Int,
)

internal fun countTodayLocalDistractions(
    todayKey: String,
    behaviors: List<RhythmBehavior>,
    pendingViolations: List<PendingRecordEntity>,
): TodayLocalDistractionCounts {
    if (todayKey.length != 10) return TodayLocalDistractionCounts(0, 0)
    val totalSeen = LinkedHashSet<String>()
    val unsyncedSeen = LinkedHashSet<String>()
    val syncedClientIds = behaviors.mapNotNullTo(HashSet()) { row ->
        if (row.id != 0L) row.clientId?.takeIf(String::isNotBlank) else null
    }
    fun matchesDate(ts: String?): Boolean = ts != null && ts.length >= 10 && ts.substring(0, 10) == todayKey
    behaviors.forEachIndexed { index, row ->
        if (HostApplication.owns(row.packageName)) return@forEachIndexed
        val from = row.startedAt
        val to = row.endedAt
        if (from != null && to != null && to < from) return@forEachIndexed
        if ((row.durationMs ?: 0L) < 0L) return@forEachIndexed
        val ts = row.recordAt ?: to ?: from
        if (!matchesDate(ts)) return@forEachIndexed
        val client = row.clientId?.takeIf(String::isNotBlank)
        val key = when {
            client != null -> "client:$client"
            row.id != 0L -> "server:${row.id}"
            else -> "behavior:$index:${row.packageName.orEmpty()}:$ts:${row.durationMs ?: -1}"
        }
        totalSeen.add(key)
        if (row.id == 0L && (client == null || client !in syncedClientIds)) {
            unsyncedSeen.add(if (client != null) "client:$client" else key)
        }
    }
    pendingViolations.forEachIndexed { index, row ->
        if (row.type != "violation") return@forEachIndexed
        if (HostApplication.owns(row.packageName)) return@forEachIndexed
        val from = row.startedAt
        val to = row.endedAt
        if (from != null && to != null && to < from) return@forEachIndexed
        if ((row.durationMs ?: 0L) < 0L) return@forEachIndexed
        val ts = row.recordAt ?: to ?: from
        if (!matchesDate(ts)) return@forEachIndexed
        val client = row.clientId.takeIf(String::isNotBlank)
        val key = if (client != null) "client:$client" else "pending:$index:${row.id}"
        totalSeen.add(key)
        if (client == null || client !in syncedClientIds) {
            unsyncedSeen.add(key)
        }
    }
    return TodayLocalDistractionCounts(totalCount = totalSeen.size, unsyncedCount = unsyncedSeen.size)
}
