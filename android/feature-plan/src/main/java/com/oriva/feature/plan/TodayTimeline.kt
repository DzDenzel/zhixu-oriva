package com.oriva.feature.plan

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.oriva.app.api.PlanTypeDefinition
import com.oriva.app.api.PlanTypes
import com.oriva.app.record.TimelineEntry
import com.oriva.app.record.TimelineKind
import com.oriva.app.record.TimelineState
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.app.record.entity.ScheduleSnapshotEntity
import com.oriva.design.Ink
import com.oriva.design.InkHue
import com.oriva.design.InkPulseDot
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.LocalReducedMotion
import com.oriva.design.PlanCardData
import com.oriva.design.PlanVisualState
import com.oriva.design.V2Tokens
import com.oriva.design.color
import com.oriva.design.forColorKey
import com.oriva.design.inkPressClick
import com.oriva.design.inkPressScale
import com.oriva.design.inkReveal
import com.oriva.design.inkTint
import com.oriva.design.themed
import com.oriva.design.tint
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@Composable
internal fun WeekIndicator(todayKey: String, selectedKey: String, plans: List<PlanSnapshotEntity>, schedules: List<ScheduleSnapshotEntity>, nowMinutes: Int, onSelect: (String) -> Unit) {
    val today = remember(todayKey) { SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(todayKey) }
    val start = remember(today) {
        Calendar.getInstance().apply {
            time = today ?: Date()
            add(Calendar.DAY_OF_MONTH, -((get(Calendar.DAY_OF_WEEK) + 5) % 7))
        }
    }
    val days = remember(todayKey, plans, schedules, nowMinutes, start) {
        (0..6).map { dayIndex ->
            val day = (start.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, dayIndex) }
            val key = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(day.time)
            val lunar = com.oriva.design.ChineseCalendarInfo.fromIsoDate(key)
            WeekIndicatorDay(
                label = listOf("一", "二", "三", "四", "五", "六", "日")[dayIndex],
                dayOfMonth = day.get(Calendar.DAY_OF_MONTH),
                dateKey = key,
                count = todayListEntries(todayTimeline(key, plans, schedules, if (key == todayKey) nowMinutes else 0)).size,
                lunarSubLabel = lunar?.primarySubLabel.orEmpty(),
                lunarHighlight = lunar?.let {
                    it.traditionalFestival != null || it.solarTerm != null || it.holidayBadge == com.oriva.design.HolidayBadge.REST
                } == true,
                lunarSpoken = lunar?.let { "${it.lunarMonthName}${it.lunarDayName}" }.orEmpty(),
            )
        }
    }
    val accent = InkTone.vermilion
    // v4.3（审查 U7f）：七格等分整行，并向两侧各借 14dp 页边距——日期格的可点区域在 360dp 屏上 ≥ 48dp
    //（320dp 窄屏约 43dp，为七格同排的上限）；每格高度 ≥ 68dp（含极轻农历/节气/假日副标）。
    Row(Modifier.fillMaxWidth().padding(top = 14.dp).inkReveal(1, introKey = TODAY_INTRO, introLeadMs = com.oriva.design.TODAY_INTRO_LEAD_MS).layout { measurable, constraints ->
            val extra = 14.dp.roundToPx()
            val width = constraints.maxWidth + extra * 2
            val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
            layout(constraints.maxWidth, placeable.height) { placeable.place(-extra, 0) }
        }) {
        days.forEach { day ->
            val selected = day.dateKey == selectedKey
            val isToday = day.dateKey == todayKey
            val bg by animateColorAsState(if (selected) InkTone.inverse else androidx.compose.ui.graphics.Color.Transparent,
                tween(240, easing = Ink.Easing), label = "week-day")
            Column(
                Modifier.weight(1f).heightIn(min = 68.dp).clip(RoundedCornerShape(20.dp))
                    .clickable(onClickLabel = "查看这一天") { onSelect(day.dateKey) }
                    .semantics(mergeDescendants = true) {
                        contentDescription = "周${day.label} ${day.dayOfMonth} 日" +
                            (if (day.lunarSpoken.isNotEmpty()) "，${day.lunarSpoken}" else "") +
                            (if (isToday) "，今天" else "") +
                            (if (day.count > 0) "，${day.count} 项安排" else "，无安排")
                        this.selected = day.dateKey == selectedKey
                    }
                    .padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(day.label, style = InkText.caption.copy(fontSize = 11.sp), color = if (isToday) accent else InkTone.soft)
                Box(Modifier.padding(top = 3.dp).size(32.dp).clip(androidx.compose.foundation.shape.CircleShape).background(bg),
                    contentAlignment = Alignment.Center) {
                    Text("${day.dayOfMonth}", fontFamily = InkTone.display, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                        color = when { selected -> InkTone.onInverse; isToday -> accent; else -> InkTone.text })
                }
                if (day.lunarSubLabel.isNotEmpty()) {
                    com.oriva.design.FitText(
                        day.lunarSubLabel,
                        InkText.caption.copy(
                            fontSize = 9.sp,
                            lineHeight = 11.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        ),
                        color = if (day.lunarHighlight) accent.copy(alpha = 0.88f) else InkTone.faint,
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp, start = 1.dp, end = 1.dp),
                        minSize = 7.sp,
                    )
                }
                Box(Modifier.padding(top = 2.dp).size(4.dp).clip(androidx.compose.foundation.shape.CircleShape)
                    .background(if (day.count > 0) InkTone.faint else androidx.compose.ui.graphics.Color.Transparent))
            }
        }
    }
}

private data class WeekIndicatorDay(
    val label: String,
    val dayOfMonth: Int,
    val dateKey: String,
    val count: Int,
    val lunarSubLabel: String,
    val lunarHighlight: Boolean,
    val lunarSpoken: String,
)

@Composable
private fun timelineColor(entry: TimelineEntry): androidx.compose.ui.graphics.Color = when (entry.state) {
    TimelineState.RUNNING -> InkTone.vermilion
    TimelineState.UPCOMING -> if (entry.kind == TimelineKind.PLAN) InkTone.text.copy(alpha = .75f) else InkTone.brass
    TimelineState.ENDED -> InkTone.faint.copy(alpha = .45f)
    TimelineState.PAUSED -> Ink.stone.copy(alpha = .6f)
}

/**
 * 此刻：一行名称、衬线倒计时、一根朱色细线；「结束」是文字动作。
 * v4.6（真机宽度 360dp）：「结束」移到卡片右上角——原来在右下角，正好落在右下「+」悬浮按钮下面被挡住一半；
 * 起止时间移到名称同一行右端，右下角只留倒计时与进度线，悬浮按钮压上去也不挡操作。
 */
@Composable
internal fun NowStrip(plan: PlanSnapshotEntity, nowMinutes: Int, onOpen: () -> Unit, onPause: () -> Unit) {
    val remaining = PlanTime.remainingMinutes(plan, nowMinutes)
    val progress = PlanTime.progress(plan, nowMinutes).coerceIn(0f, 1f)
    val reduced = LocalReducedMotion.current
    val grow by androidx.compose.animation.core.animateFloatAsState(progress,
        if (reduced) androidx.compose.animation.core.snap() else tween(800, easing = Ink.Easing), label = "now-progress")
    Column(
        Modifier.fillMaxWidth().padding(top = 16.dp).clip(RoundedCornerShape(20.dp))
            .background(InkTone.vermilion.inkTint())
            .clickable(onClick = onOpen)
            .padding(start = 18.dp, end = 6.dp, top = 4.dp, bottom = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            InkPulseDot(InkTone.vermilion, dotSize = 6.dp)
            Text(" 正在进行", style = InkText.caption.copy(fontWeight = FontWeight.SemiBold), color = InkTone.vermilion)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onPause, modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "提前结束计划" }) {
                Text("结束", color = InkTone.vermilion, style = MaterialTheme.typography.labelLarge)
            }
        }
        Row(Modifier.padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(plan.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = InkTone.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${PlanTime.format(plan.startTime)} — ${PlanTime.format(plan.endTime)}", style = InkText.meta, color = InkTone.soft,
                modifier = Modifier.padding(start = 8.dp), maxLines = 1)
        }
        Row(
            modifier = Modifier.padding(top = 4.dp, end = 12.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "剩余",
                style = InkText.caption.copy(fontSize = 13.sp, lineHeight = 18.sp),
                color = InkTone.soft,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            com.oriva.design.FitText(
                "%02d:%02d".format(Locale.US, remaining / 60, remaining % 60),
                V2Tokens.numeralHero.themed().copy(fontSize = 42.sp, lineHeight = 46.sp),
                InkTone.text,
                minSize = 28.sp,
            )
        }
        Box(Modifier.fillMaxWidth().padding(top = 6.dp, end = 12.dp).height(2.dp).background(InkTone.hairline)) {
            Box(Modifier.fillMaxWidth(grow).height(2.dp).background(InkTone.vermilion))
        }
    }
}

@Composable
internal fun TodayStatsStrip(items: List<String>, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(InkTone.hairline))
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items.forEachIndexed { index, label ->
                if (index > 0) {
                    Box(Modifier.width(0.5.dp).height(14.dp).background(InkTone.hairline))
                }
                Text(
                    text = label,
                    style = InkText.caption.copy(fontWeight = FontWeight.Medium),
                    color = InkTone.soft,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(InkTone.hairline))
    }
}

internal fun todayTimelineRows(
    listEntries: List<TimelineEntry>,
    activeRunningPlanId: Long?,
): List<TimelineEntry> = if (activeRunningPlanId == null) {
    listEntries
} else {
    listEntries.filterNot { it.kind == TimelineKind.PLAN && it.id == activeRunningPlanId && it.isRunningNow }
}

internal fun todayStatsSummaryItems(streak: Int, unlocks: Int): List<String> = listOfNotNull(
    "连续 $streak 天".takeIf { streak > 0 },
    "提前解锁 $unlocks".takeIf { unlocks > 0 },
)

/** 一项安排的颜色：进行中（仅定时安排）= 朱；日程 = 琥珀；计划 = 按类型。 */
internal fun entryHue(entry: TimelineEntry, type: String?, customTypes: List<PlanTypeDefinition> = emptyList()): InkHue.Hue = when {
    entry.isRunningNow -> InkHue.seal
    entry.kind == TimelineKind.SCHEDULE -> InkHue.amber
    else -> InkHue.forColorKey(PlanTypes.definition(type, customTypes).color, type)
}

/** 时间卡：类别色淡底 + 左侧色条；已结束的一项退成淡纸色。 */
@Composable
internal fun TimelineRow(entry: TimelineEntry, hue: InkHue.Hue, kind: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    // v4.3（审查 U7a/b 方案 B）：无左色条；进行中 = 时刻前呼吸点；状态在最右；元信息「类型 粗 + 来源 软」
    val running = entry.isRunningNow
    val ended = entry.state == TimelineState.ENDED || entry.state == TimelineState.PAUSED
    val color = hue.color()
    val press = com.oriva.design.rememberInkPress()
    val timeLabels = todayRowTimeLabels(entry)
    Row(
        modifier.fillMaxWidth().padding(vertical = 4.dp).then(Modifier.inkPressScale(press)).clip(RoundedCornerShape(16.dp))
            .background(if (ended) InkTone.sunk.copy(alpha = .6f) else hue.tint())
            .then(Modifier.inkPressClick(press, onClick = onClick))
            .height(androidx.compose.foundation.layout.IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.padding(start = 14.dp, end = 10.dp, top = 13.dp, bottom = 13.dp).widthIn(min = 42.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (running) { InkPulseDot(color, dotSize = 7.dp); Spacer(Modifier.width(6.dp)) }
                Text(timeLabels.start,
                    style = InkText.caption.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    color = if (ended) InkTone.soft else color,
                    maxLines = 1, softWrap = false)
            }
            timeLabels.end?.let { endLabel ->
                Text(endLabel,
                    style = InkText.caption.copy(fontSize = 11.sp),
                    color = InkTone.soft,
                    maxLines = 1, softWrap = false)
            }
        }
        Column(Modifier.weight(1f).padding(vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(entry.title, style = MaterialTheme.typography.titleMedium, color = if (ended) InkTone.soft else InkTone.text,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(kind, style = InkText.caption.copy(fontWeight = FontWeight.SemiBold), color = if (ended) InkTone.soft else color, maxLines = 1)
                if (entry.kind == TimelineKind.PLAN && kind != "计划") Text("计划", style = InkText.caption, color = InkTone.soft, maxLines = 1)
            }
        }
        val state = todayRowStateLabel(entry)
        if (state != null) Text(state, modifier = Modifier.padding(start = 6.dp, end = 14.dp),
            style = InkText.caption.copy(fontWeight = if (running) FontWeight.SemiBold else FontWeight.Normal),
            color = if (running) color else InkTone.soft, maxLines = 1, softWrap = false)
        else Spacer(Modifier.width(14.dp))
    }
}

internal fun compactTimelineBottomSpacing(index: Int, itemCount: Int): Int =
    if (index >= 0 && index < itemCount - 1) 8 else 0

internal fun PlanSnapshotEntity.toCardData(
    state: PlanVisualState? = null,
    customTypes: List<PlanTypeDefinition> = emptyList(),
) = PlanCardData(
    id = id,
    name = name,
    type = PlanTypes.label(type, customTypes),
    timeText = "${PlanTime.format(startTime)} 至 ${PlanTime.format(endTime)}",
    repeatText = repeatLabel(repeatRule),
    state = state ?: visualState(Calendar.getInstance()),
    colorKey = PlanTypes.definition(type, customTypes).color,
)

internal fun repeatLabel(raw: String?): String = when {
    raw == null || raw.contains("daily") -> "每天"
    raw.contains("1,2,3,4,5") || raw.contains("1, 2, 3, 4, 5") -> "工作日"
    raw.contains("6,7") || raw.contains("6, 7") -> "周末"
    else -> "自定义"
}
