package com.oriva.app

import com.oriva.app.api.*
import com.oriva.app.record.*
import com.oriva.app.sync.AppSync
import com.oriva.feature.plan.PlanTime
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** One accepted projection shared by the assistant and JS queries; never requests refresh. */
suspend fun loadAssistantSnapshot(store: RecordStore, sync: AppSync, requestedDate: String = ""): AssistantSnapshot {
    val identity = sync.captureUserPluginWriteIdentity()
    val result = loadAssistantSnapshot(store, sync, requestedDate, identity.scope)
    check(identity == sync.captureUserPluginWriteIdentity()) { "User changed during query" }
    return result
}

suspend fun loadAssistantSnapshot(
    store: RecordStore,
    sync: AppSync,
    requestedDate: String,
    scope: String,
): AssistantSnapshot {
    val scoped = store.forScope(scope)
    val plans = scoped.plans()
    val now = Calendar.getInstance()
    val minutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
    val format = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
    val currentDate = format.format(now.time)
    val date = requestedDate.ifEmpty { currentDate }
    val occurrence = Calendar.getInstance().apply { time = requireNotNull(format.parse(date)) }
    val cached = sync.cache.readScope(scope)
    val reports = listOf("day", "week", "month").mapNotNull { period -> cached.stats(period)?.let { period to it } }.toMap()
    val schedules = scoped.schedules()
    return AssistantSnapshot(
        today = date,
        arrangements = DayTimeline.build(date, plans, schedules, minutes, collapseOverlaps = false)
            .map { "${DayTimeline.rangeLabel(it)} · ${it.title}（${it.sourceLabel}）" },
        plans = plans.map { AssistantPlanState(it.id, it.name, it.status == 1,
            date == currentDate && PlanOccurrence.isActive(it, minutes, OccurrenceDate.from(occurrence)),
            if (date == currentDate) PlanTime.remainingMinutes(it, minutes) else 0) },
        continuousDays = cached.stats("week")?.continuousDays, reports = reports,
        todayUnlocks = cached.today?.unlockCount.takeIf { date == currentDate },
    )
}
