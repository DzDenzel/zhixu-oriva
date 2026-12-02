package com.oriva.design

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/** Shared surface geometry; callers retain domain state and actions. */
@Composable
fun PresentationCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = InkTone.raised) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

/** 账页：小标题 + 逐行「标签 …… 值」。不画框，行间留白。 */
@Composable
fun InkLedger(title: String, rows: List<Pair<String, String>>, modifier: Modifier = Modifier, latin: String? = null,
    footer: (@Composable ColumnScope.() -> Unit)? = null) {
    Column(modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = InkTone.text)
        rows.forEach { (label, value) ->
            Row(Modifier.fillMaxWidth().padding(vertical = 9.dp), verticalAlignment = Alignment.Top) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = InkTone.soft)
                Text(value, Modifier.weight(2f), style = MaterialTheme.typography.bodyMedium, color = InkTone.text,
                    textAlign = TextAlign.End)
            }
        }
        footer?.invoke(this)
    }
}

/** 等宽选项格里的文字：居中、单行、放不下按宽缩到 10sp。 */
@Composable
fun EqualChipLabel(label: String) {
    FitText(label, MaterialTheme.typography.labelLarge.copy(textAlign = androidx.compose.ui.text.style.TextAlign.Center),
        LocalContentColor.current, Modifier.fillMaxWidth(), minSize = 10.sp)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun <T> ChoiceChips(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    // v4.6（真机）：选项少且短（≤ 5 项、每项 ≤ 4 字，如「单次 每天 每周 每月 每年」）时排成一行等宽，
    // 放不下就缩字，不再在大字号手机上掉出第二行；选项多或长（关联计划名等）仍自动换行
    singleRow: Boolean = options.size in 2..5 && options.all { it.second.length <= 4 }) {
    val controls = LocalSecondaryControlColors.current
    if (singleRow) {
        Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEach { (value, label) ->
                FilterChip(selected = selected == value, onClick = { onSelect(value) },
                    label = { EqualChipLabel(label) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = controls.container,
                        selectedLabelColor = controls.onContainer))
            }
        }
        return
    }
    FlowRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, label) ->
            FilterChip(selected = selected == value, onClick = { onSelect(value) },
                label = { Text(label) }, modifier = Modifier.heightIn(min = 48.dp),
                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = controls.container,
                    selectedLabelColor = controls.onContainer))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SectionHeading(title: String, detail: String? = null) {
    Row(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 2.dp), verticalAlignment = Alignment.Bottom) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = InkTone.text)
        detail?.let { Text("  $it", style = InkText.caption, color = InkTone.soft, modifier = Modifier.padding(bottom = 2.dp)) }
    }
}

@Composable
fun PickerField(title: String, value: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(modifier.fillMaxWidth().heightIn(min = 64.dp).semantics { role = Role.Button }
        .clickable(onClick = onClick), shape = RoundedCornerShape(14.dp),
        color = InkTone.raised) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                // v4.4：标签与数值同一字体族；标签用 soft（faint 对比度不足 4.5），数值用等宽数位，开始 / 结束两列对齐
                Text(title, style = InkText.eyebrow, color = InkTone.soft)
                // v4.6（真机）：大字号手机上「2026-10-20」曾折成两行；数值只占一行，放不下时按宽缩字
                FitText(value.ifBlank { "请选择" }, MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"),
                    LocalContentColor.current, minSize = 11.sp)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "选择$title")
        }
    }
}

@Composable
fun DestructiveButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true) {
    Button(onClick = onClick, enabled = enabled, modifier = modifier.heightIn(min = 48.dp),
        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError)) { Text(label) }
}

private fun isoFormat(prolepticGregorian: Boolean) = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
    calendar = GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.US).apply {
        // Material uses java.time on API 26+, and the legacy cutover Calendar on API 24/25.
        if (prolepticGregorian) gregorianChange = Date(Long.MIN_VALUE)
    }
    isLenient = false
    timeZone = TimeZone.getTimeZone("UTC")
}

/** Convert UTC days using the active Material calendar model, never the device offset. */
fun datePickerUtcMillis(isoDate: String, prolepticGregorian: Boolean = true): Long? {
    if (!Regex("\\d{4}-\\d{2}-\\d{2}").matches(isoDate)) return null
    val position = ParsePosition(0)
    val parsed = isoFormat(prolepticGregorian).parse(isoDate, position) ?: return null
    return parsed.time.takeIf { position.index == isoDate.length }
}

fun datePickerIsoDate(utcMillis: Long, prolepticGregorian: Boolean = true): String =
    isoFormat(prolepticGregorian).format(Date(utcMillis))

internal data class CalendarRangeSelection(
    val startIso: String?,
    val endIso: String?,
    val awaitingEnd: Boolean = false,
)

internal fun applyCalendarDayTap(
    current: CalendarRangeSelection,
    tappedIso: String,
    rangeMode: Boolean,
): CalendarRangeSelection {
    if (!rangeMode) {
        return CalendarRangeSelection(startIso = tappedIso, endIso = tappedIso, awaitingEnd = false)
    }
    val anchor = current.startIso
    if (!current.awaitingEnd || anchor == null) {
        return CalendarRangeSelection(startIso = tappedIso, endIso = tappedIso, awaitingEnd = true)
    }
    val (start, end) = if (tappedIso >= anchor) anchor to tappedIso else tappedIso to anchor
    return CalendarRangeSelection(startIso = start, endIso = end, awaitingEnd = false)
}

internal fun calendarDaysInclusive(startIso: String?, endIso: String?): Int? =
    ChineseCalendarInfo.daysInclusive(startIso, endIso)

internal fun calendarMonthGrid(year: Int, month: Int): List<ChineseDateInfo?> {
    val firstWeekday = ChineseCalendarInfo.isoDayOfWeek(year, month, 1) // 1=Mon..7=Sun
    val totalDays = ChineseCalendarInfo.solarMonthDays(year, month)
    val leadingBlanks = firstWeekday - 1
    val cells = ArrayList<ChineseDateInfo?>(42)
    repeat(leadingBlanks) { cells += null }
    for (day in 1..totalDays) {
        cells += ChineseCalendarInfo.fromGregorian(year, month, day)
    }
    while (cells.size % 7 != 0) {
        cells += null
    }
    return cells
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlanDatePicker(
    title: String,
    initialIsoDate: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    InkCalendarPickerDialog(
        title = title,
        initialStartDate = initialIsoDate,
        initialEndDate = initialIsoDate,
        allowRange = false,
        onConfirmRange = { start, _ -> onConfirm(start) },
        onDismiss = onDismiss,
    )
}

@Composable
fun InkCalendarPickerDialog(
    title: String,
    initialStartDate: String,
    initialEndDate: String = initialStartDate,
    allowRange: Boolean = false,
    initialRangeMode: Boolean = allowRange &&
        initialStartDate.isNotBlank() &&
        initialEndDate.isNotBlank() &&
        initialEndDate > initialStartDate,
    onConfirmRange: (startDate: String, endDate: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val todayIso = remember {
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getDefault() }.format(Date())
    }
    val initialStartInfo = remember(initialStartDate) { ChineseCalendarInfo.fromIsoDate(initialStartDate) }
    val initialEndInfo = remember(initialEndDate) { ChineseCalendarInfo.fromIsoDate(initialEndDate) }
    val todayInfo = remember(todayIso) { ChineseCalendarInfo.fromIsoDate(todayIso) }

    var rangeMode by remember(allowRange, initialRangeMode) { mutableStateOf(allowRange && initialRangeMode) }
    var selection by remember(initialStartDate, initialEndDate) {
        val validStart = initialStartInfo?.isoDate
        val validEnd = initialEndInfo?.isoDate?.takeIf { validStart != null && it >= validStart } ?: validStart
        mutableStateOf(CalendarRangeSelection(validStart, validEnd, awaitingEnd = false))
    }

    val anchorMonthInfo = initialStartInfo ?: todayInfo
    var displayYear by remember(anchorMonthInfo) { mutableStateOf(anchorMonthInfo?.solarYear ?: 2026) }
    var displayMonth by remember(anchorMonthInfo) { mutableStateOf(anchorMonthInfo?.solarMonth ?: 1) }

    val grid = remember(displayYear, displayMonth) { calendarMonthGrid(displayYear, displayMonth) }
    val monthLunarSubtitle = remember(grid) {
        val nonNull = grid.filterNotNull()
        val first = nonNull.firstOrNull()
        val last = nonNull.lastOrNull()
        when {
            first == null -> ""
            last == null || first.lunarMonthName == last.lunarMonthName -> "${first.ganZhiYear}年 · ${first.lunarMonthName}"
            else -> "${first.ganZhiYear}年 · ${first.lunarMonthName}–${last.lunarMonthName}"
        }
    }

    val configuration = LocalConfiguration.current
    val startInfo = selection.startIso?.let(ChineseCalendarInfo::fromIsoDate)
    val endInfo = selection.endIso?.let(ChineseCalendarInfo::fromIsoDate)
    val daySpan = calendarDaysInclusive(selection.startIso, selection.endIso)

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(horizontal = 12.dp).widthIn(max = 380.dp).fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = InkTone.raised,
            border = BorderStroke(1.dp, InkTone.hairline),
        ) {
            Column(
                Modifier
                    .heightIn(max = (configuration.screenHeightDp - 48).coerceAtLeast(320).dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(title, style = InkText.caption, color = InkTone.soft)
                    if (allowRange) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(false to "单日", true to "跨天").forEach { (mode, label) ->
                                val active = rangeMode == mode
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (active) InkTone.vermilion else InkTone.sunk,
                                    modifier = Modifier.clickable {
                                        rangeMode = mode
                                        if (!mode && selection.startIso != null) {
                                            selection = CalendarRangeSelection(selection.startIso, selection.startIso, awaitingEnd = false)
                                        } else {
                                            selection = selection.copy(awaitingEnd = false)
                                        }
                                    },
                                ) {
                                    Text(
                                        label,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (active) InkTone.onAccent else InkTone.soft,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val headline = when {
                        selection.startIso == null -> "请选择日期"
                        !rangeMode || selection.endIso == null || selection.startIso == selection.endIso -> {
                            val info = startInfo
                            if (info != null) "${info.isoDate} · ${info.headerSummary}" else selection.startIso.orEmpty()
                        }
                        else -> "${selection.startIso} 至 ${selection.endIso}" + (daySpan?.let { " · 共 $it 天" } ?: "")
                    }
                    FitText(
                        headline,
                        MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                        InkTone.text,
                        minSize = 13.sp,
                    )
                    if (rangeMode && selection.awaitingEnd) {
                        Text("已选开始日，请再点一天设为结束日期（或直接确定为单日）", style = InkText.caption, color = InkTone.vermilion)
                    } else if (rangeMode && startInfo != null && endInfo != null && startInfo.isoDate != endInfo.isoDate) {
                        Text(
                            "${startInfo.lunarMonthName}${startInfo.lunarDayName} — ${endInfo.lunarMonthName}${endInfo.lunarDayName}",
                            style = InkText.caption,
                            color = InkTone.soft,
                        )
                    } else if (startInfo != null && (startInfo.traditionalFestival != null || startInfo.solarTerm != null || startInfo.holidayBadge != null)) {
                        val tags = listOfNotNull(
                            startInfo.traditionalFestival,
                            startInfo.solarTerm,
                            startInfo.holidayBadge?.let { if (it == HolidayBadge.REST) "法定节假日" else "调休上班日" },
                        ).distinct().joinToString(" · ")
                        Text(tags, style = InkText.caption, color = InkTone.vermilion)
                    }
                }

                HorizontalDivider(color = InkTone.hairline)

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    IconButton(
                        enabled = displayYear > ChineseCalendarInfo.MIN_YEAR || displayMonth > 1,
                        onClick = {
                            if (displayMonth == 1) {
                                if (displayYear > ChineseCalendarInfo.MIN_YEAR) {
                                    displayYear--
                                    displayMonth = 12
                                }
                            } else {
                                displayMonth--
                            }
                        },
                    ) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "上一月", tint = InkTone.text)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            "%04d年%02d月".format(Locale.US, displayYear, displayMonth),
                            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                            color = InkTone.text,
                        )
                        if (monthLunarSubtitle.isNotEmpty()) {
                            Text(monthLunarSubtitle, style = InkText.caption, color = InkTone.soft)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (todayInfo != null && (displayYear != todayInfo.solarYear || displayMonth != todayInfo.solarMonth)) {
                            TextButton(
                                onClick = {
                                    displayYear = todayInfo.solarYear
                                    displayMonth = todayInfo.solarMonth
                                },
                                contentPadding = PaddingValues(horizontal = 6.dp),
                            ) {
                                Text("今", style = MaterialTheme.typography.labelMedium, color = InkTone.vermilion)
                            }
                        }
                        IconButton(
                            enabled = displayYear < ChineseCalendarInfo.MAX_YEAR || displayMonth < 12,
                            onClick = {
                                if (displayMonth == 12) {
                                    if (displayYear < ChineseCalendarInfo.MAX_YEAR) {
                                        displayYear++
                                        displayMonth = 1
                                    }
                                } else {
                                    displayMonth++
                                }
                            },
                        ) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "下一月", tint = InkTone.text)
                        }
                    }
                }

                Row(Modifier.fillMaxWidth()) {
                    listOf("一", "二", "三", "四", "五", "六", "日").forEach { dayLabel ->
                        Text(
                            dayLabel,
                            modifier = Modifier.weight(1f),
                            textAlign = TextAlign.Center,
                            style = InkText.caption,
                            color = InkTone.soft,
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    grid.chunked(7).forEach { week ->
                        Row(Modifier.fillMaxWidth()) {
                            week.forEach { info ->
                                if (info == null) {
                                    Spacer(Modifier.weight(1f).height(50.dp))
                                } else {
                                    val isStart = info.isoDate == selection.startIso
                                    val isEnd = info.isoDate == selection.endIso
                                    val isEndpoint = isStart || isEnd
                                    val inRange = selection.startIso != null &&
                                        selection.endIso != null &&
                                        info.isoDate > selection.startIso!! &&
                                        info.isoDate < selection.endIso!!
                                    val isToday = info.isoDate == todayIso

                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(50.dp)
                                            .then(
                                                if (inRange) Modifier.background(InkTone.vermilion.copy(alpha = 0.14f))
                                                else Modifier,
                                            )
                                            .padding(horizontal = 1.dp, vertical = 1.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .then(
                                                when {
                                                    isEndpoint -> Modifier.background(InkTone.vermilion)
                                                    isToday -> Modifier.border(1.dp, InkTone.vermilion, RoundedCornerShape(12.dp))
                                                    else -> Modifier
                                                },
                                            )
                                            .clickable {
                                                selection = applyCalendarDayTap(selection, info.isoDate, rangeMode)
                                            },
                                    ) {
                                        info.holidayBadge?.let { badge ->
                                            val badgeColor = when {
                                                isEndpoint -> InkTone.onAccent
                                                badge == HolidayBadge.REST -> InkHue.sport.color()
                                                else -> InkHue.amber.color()
                                            }
                                            Text(
                                                badge.label,
                                                fontSize = 8.sp,
                                                lineHeight = 9.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = badgeColor,
                                                modifier = Modifier.align(Alignment.TopEnd).padding(top = 2.dp, end = 3.dp),
                                            )
                                        }
                                        Column(
                                            modifier = Modifier.align(Alignment.Center).padding(horizontal = 1.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                        ) {
                                            Text(
                                                "${info.solarDay}",
                                                fontFamily = InkTone.display,
                                                fontSize = 14.sp,
                                                lineHeight = 16.sp,
                                                fontWeight = if (isEndpoint || isToday) FontWeight.SemiBold else FontWeight.Medium,
                                                style = TextStyle(fontFeatureSettings = "tnum"),
                                                color = when {
                                                    isEndpoint -> InkTone.onAccent
                                                    isToday -> InkTone.vermilion
                                                    else -> InkTone.text
                                                },
                                            )
                                            FitText(
                                                info.primarySubLabel,
                                                MaterialTheme.typography.labelSmall.copy(
                                                    fontSize = 9.sp,
                                                    lineHeight = 11.sp,
                                                    textAlign = TextAlign.Center,
                                                ),
                                                color = when {
                                                    isEndpoint -> InkTone.onAccent.copy(alpha = 0.92f)
                                                    info.traditionalFestival != null || info.solarTerm != null -> InkTone.vermilion
                                                    else -> InkTone.soft
                                                },
                                                modifier = Modifier.fillMaxWidth(),
                                                minSize = 7.sp,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") }
                    TextButton(
                        enabled = selection.startIso != null,
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = {
                            val start = selection.startIso ?: return@TextButton
                            val end = selection.endIso?.takeIf { it >= start } ?: start
                            onConfirmRange(start, end)
                        },
                    ) { Text("确定") }
                }
            }
        }
    }
}
