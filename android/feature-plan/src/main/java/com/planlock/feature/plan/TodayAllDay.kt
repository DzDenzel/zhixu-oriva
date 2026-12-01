package com.planlock.feature.plan

import com.planlock.app.api.PlanTypeDefinition
import com.planlock.app.api.PlanTypes
import com.planlock.app.record.TimelineEntry
import com.planlock.app.record.TimelineKind
import com.planlock.app.record.TimelineState
import com.planlock.app.record.DayTimeline
import com.planlock.app.record.entity.PlanSnapshotEntity
import com.planlock.app.record.entity.ScheduleSnapshotEntity
import java.util.Locale

/*
 * BUG-102（任务包 §3）：全天日程是「今天的背景」，不是需要专心执行的事项。
 * 今日页的所有展示判断都经过这里：全天日程永不作为「正在进行」，不画 24 小时弧段，卡片不写「进行中」。
 * BUG-104：今日页统一使用完整读模型，简报、日晷、卡片和周计数不得消费折叠列表。
 */

internal fun todayTimeline(
    date: String,
    plans: List<PlanSnapshotEntity>,
    schedules: List<ScheduleSnapshotEntity>,
    nowMinutes: Int,
): List<TimelineEntry> = DayTimeline.build(date, plans, schedules, nowMinutes, collapseOverlaps = false)

/** 全天日程：读模型以 sourceLabel「全天日程」标记，范围恒为 0..1440。 */
internal val TimelineEntry.isAllDay: Boolean
    get() = kind == TimelineKind.SCHEDULE && sourceLabel == "全天日程"

/** 今日页意义上的「正在进行」：只有定时安排才算。 */
internal val TimelineEntry.isRunningNow: Boolean
    get() = state == TimelineState.RUNNING && !isAllDay

/** 日晷的两层：定时安排画弧段；全天日程只在内圈画一道细环（多条只画一圈，取第一条的颜色）。 */
internal data class TodayDialLayers(val arcs: List<TimelineEntry>, val allDayRing: TimelineEntry?)

internal fun todayDialLayers(entries: List<TimelineEntry>): TodayDialLayers =
    TodayDialLayers(entries.filterNot { it.isAllDay }, entries.firstOrNull { it.isAllDay })

private fun timelineStatePriority(state: TimelineState): Int = when (state) {
    TimelineState.RUNNING -> 0
    TimelineState.UPCOMING -> 1
    TimelineState.PAUSED -> 2
    TimelineState.ENDED -> 3
}

/**
 * BUG-148：表现层跨午夜归并。
 * 同一 (kind, id) 在同一天同时存在昨日延续段（clippedStart）与今晚新开段（clippedEnd）时，
 * 合并为 1 条展示与计数，保留真实完整起止 (originalStartMin -> 次日 originalEndMin)，
 * 状态按 RUNNING > UPCOMING > PAUSED > ENDED 收敛，并在获胜分段所在时段位置呈现。
 */
internal fun todayListEntries(entries: List<TimelineEntry>): List<TimelineEntry> {
    val grouped = entries.withIndex().groupBy { it.value.kind to it.value.id }
    val mergedAtIndex = mutableMapOf<Int, TimelineEntry>()
    val droppedIndices = mutableSetOf<Int>()
    for ((_, group) in grouped) {
        if (group.size <= 1) continue
        val hasClippedStart = group.any { it.value.clippedStart }
        val hasClippedEnd = group.any { it.value.clippedEnd }
        if (!hasClippedStart || !hasClippedEnd) continue
        val winnerIndexed = group.minWith(
            compareBy<IndexedValue<TimelineEntry>> { timelineStatePriority(it.value.state) }
                .thenBy { it.value.clippedStart }
                .thenBy { it.index },
        )
        val tonight = group.first { it.value.clippedEnd }.value
        val yesterday = group.first { it.value.clippedStart }.value
        mergedAtIndex[winnerIndexed.index] = winnerIndexed.value.copy(
            startMin = tonight.startMin,
            endMin = tonight.endMin,
            clippedStart = false,
            clippedEnd = true,
            originalStartMin = tonight.originalStartMin,
            originalEndMin = yesterday.originalEndMin,
        )
        group.forEach { if (it.index != winnerIndexed.index) droppedIndices.add(it.index) }
    }
    return entries.mapIndexedNotNull { index, entry ->
        when {
            index in droppedIndices -> null
            index in mergedAtIndex -> mergedAtIndex.getValue(index)
            else -> entry
        }
    }
}

internal data class TodayRowTimeLabels(val start: String, val end: String?)

/**
 * BUG-148：时间卡起止时刻展示。
 * 使用真实起止 originalStartMin / originalEndMin，避免 1440 % 24 出现 00:00，
 * 并为跨午夜片段补充「昨日 / 次日」前缀。
 */
internal fun todayRowTimeLabels(entry: TimelineEntry): TodayRowTimeLabels {
    if (entry.isAllDay) return TodayRowTimeLabels("全天", null)
    if (entry.clippedStart && entry.clippedEnd) return TodayRowTimeLabels("跨多日", "全时段")
    fun clock(min: Int) = "%02d:%02d".format(Locale.US, (min / 60) % 24, min % 60)
    val start = (if (entry.clippedStart) "昨日 " else "") + clock(entry.originalStartMin)
    val end = (if (entry.clippedEnd) "次日 " else "") + clock(entry.originalEndMin)
    return TodayRowTimeLabels(start, end)
}

/**
 * 简报一句话（任务包 §3.1 优先级）：
 * 正在进行的定时安排 → 下一项定时安排 → 全天日程「今天：『X』（等 N 项）。」→ 定时安排都已结束 → 空态（null）。
 * 与定时安排并存时，句子只讲定时安排。
 */
internal fun todayBriefLine(entries: List<TimelineEntry>, isToday: Boolean): String? {
    if (!isToday) return null
    val timed = entries.filterNot { it.isAllDay }
    val allDay = entries.filter { it.isAllDay }
    val running = timed.firstOrNull { it.state == TimelineState.RUNNING }
    val upcoming = timed.filter { it.state == TimelineState.UPCOMING }
    val next = upcoming.firstOrNull()
    return when {
        running != null -> "正在进行「${running.title}」，专心就好。"
        next != null -> "下一项 %02d:%02d「%s」%s".format(Locale.US, (next.startMin / 60) % 24, next.startMin % 60, next.title,
            if (upcoming.size > 1) "，之后还有 ${upcoming.size - 1} 项。" else "。")
        allDay.size == 1 -> "今天：「${allDay.first().title}」。"
        allDay.size > 1 -> "今天：「${allDay.first().title}」等 ${allDay.size} 项。"
        timed.isNotEmpty() -> "今天的安排都结束了。"
        else -> null
    }
}

/** 时间卡状态行：全天日程只写「日程」，不写「进行中」（任务包 K3）。 */
internal fun todayRowStatus(entry: TimelineEntry): String = when {
    entry.isAllDay -> "日程"
    entry.occurrenceEnded -> "计划 · 今天已结束"
    else -> (if (entry.kind == TimelineKind.PLAN) "计划" else "日程") + " · " + when (entry.state) {
        TimelineState.RUNNING -> "进行中"
        TimelineState.UPCOMING -> "待开始"
        TimelineState.ENDED -> "已结束"
        TimelineState.PAUSED -> "已暂停"
    }
}

/** v4.3（方案 B）：卡片元信息的第一项——计划写它的类型（学习 / 工作…），日程写「日程」。 */
internal fun todayRowKind(entry: TimelineEntry, planType: String?, customTypes: List<PlanTypeDefinition> = emptyList()): String =
    if (entry.kind == TimelineKind.PLAN) {
        val clean = planType?.trim()?.takeIf { it.isNotEmpty() }
        if (clean != null) PlanTypes.label(clean, customTypes) else "计划"
    } else {
        "日程"
    }

/** v4.3（方案 B）：卡片最右的状态；全天日程不写状态（它是当天的背景，BUG-102）。 */
internal fun todayRowStateLabel(entry: TimelineEntry): String? = if (entry.isAllDay) null else when (entry.state) {
    TimelineState.RUNNING -> if (entry.isRunningNow) "进行中" else "待开始"
    TimelineState.UPCOMING -> "待开始"
    TimelineState.ENDED -> "已结束"
    TimelineState.PAUSED -> "已暂停"
}
