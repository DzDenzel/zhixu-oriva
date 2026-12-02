package com.oriva.feature.plan

import com.oriva.app.api.PlanTypeDefinition
import com.oriva.app.api.WeatherLocation
import com.oriva.app.api.WeatherSnapshot
import com.oriva.app.record.TimelineEntry
import com.oriva.app.record.TimelineKind
import com.oriva.app.record.TimelineState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v4.3 方案 B：卡片元信息第一项与最右侧状态。 */
class TodayRowLabelTest {
    private fun entry(kind: TimelineKind, state: TimelineState, source: String = "计划") =
        TimelineEntry(kind, 1, "x", 540, 600, state = state, sourceLabel = source)

    @Test fun kindUsesPlanTypeOrFallsBack() {
        assertEquals("学习", todayRowKind(entry(TimelineKind.PLAN, TimelineState.UPCOMING), "学习"))
        assertEquals("写作", todayRowKind(entry(TimelineKind.PLAN, TimelineState.UPCOMING), "custom:abc", listOf(PlanTypeDefinition("custom:abc", "写作", "rose"))))
        assertEquals("其他", todayRowKind(entry(TimelineKind.PLAN, TimelineState.UPCOMING), "custom:missing"))
        assertEquals("计划", todayRowKind(entry(TimelineKind.PLAN, TimelineState.UPCOMING), " "))
        assertEquals("计划", todayRowKind(entry(TimelineKind.PLAN, TimelineState.UPCOMING), null))
        assertEquals("日程", todayRowKind(entry(TimelineKind.SCHEDULE, TimelineState.UPCOMING, "日程"), "学习"))
    }

    @Test fun stateLabelPerStateAndNoneForAllDay() {
        assertEquals("待开始", todayRowStateLabel(entry(TimelineKind.PLAN, TimelineState.UPCOMING)))
        assertEquals("已结束", todayRowStateLabel(entry(TimelineKind.PLAN, TimelineState.ENDED)))
        assertEquals("已暂停", todayRowStateLabel(entry(TimelineKind.PLAN, TimelineState.PAUSED)))
        assertNull(todayRowStateLabel(TimelineEntry(TimelineKind.SCHEDULE, 2, "生日", 0, 1440, state = TimelineState.RUNNING, sourceLabel = "全天日程")))
    }

    @Test fun timeLabelsHandleCrossMidnightAndAllDayWithoutMidnightZero() {
        val regular = TimelineEntry(TimelineKind.PLAN, 1, "学习", 540, 600, state = TimelineState.UPCOMING, sourceLabel = "计划")
        assertEquals(TodayRowTimeLabels("09:00", "10:00"), todayRowTimeLabels(regular))

        val tonightSegment = TimelineEntry(
            TimelineKind.PLAN, 2, "睡觉", 1380, 1440,
            clippedStart = false, clippedEnd = true,
            state = TimelineState.UPCOMING, sourceLabel = "计划",
            originalStartMin = 1380, originalEndMin = 480,
        )
        assertEquals(TodayRowTimeLabels("23:00", "次日 08:00"), todayRowTimeLabels(tonightSegment))

        val yesterdaySegment = TimelineEntry(
            TimelineKind.PLAN, 2, "睡觉", 0, 480,
            clippedStart = true, clippedEnd = false,
            state = TimelineState.RUNNING, sourceLabel = "计划",
            originalStartMin = 1380, originalEndMin = 480,
        )
        assertEquals(TodayRowTimeLabels("昨日 23:00", "08:00"), todayRowTimeLabels(yesterdaySegment))

        val allDay = TimelineEntry(TimelineKind.SCHEDULE, 3, "生日", 0, 1440, state = TimelineState.RUNNING, sourceLabel = "全天日程")
        assertEquals(TodayRowTimeLabels("全天", null), todayRowTimeLabels(allDay))

        val multiDayMiddle = TimelineEntry(
            TimelineKind.SCHEDULE, 4, "跨五日出差", 0, 1440,
            clippedStart = true, clippedEnd = true,
            state = TimelineState.RUNNING, sourceLabel = "日程",
            originalStartMin = 1380, originalEndMin = 480,
        )
        assertEquals(TodayRowTimeLabels("跨多日", "全时段"), todayRowTimeLabels(multiDayMiddle))
    }

    @Test fun activeRunningPlanIsFilteredOutOfTimelineRowsAndStatsUseDistractionCopy() {
        val running = TimelineEntry(TimelineKind.PLAN, 10L, "睡觉", 1380, 1440, state = TimelineState.RUNNING, sourceLabel = "计划")
        val upcoming = TimelineEntry(TimelineKind.PLAN, 11L, "晨读", 420, 480, state = TimelineState.UPCOMING, sourceLabel = "计划")
        val schedule = TimelineEntry(TimelineKind.SCHEDULE, 10L, "同号日程", 540, 600, state = TimelineState.RUNNING, sourceLabel = "日程")
        val allDay = TimelineEntry(TimelineKind.SCHEDULE, 12L, "生日", 0, 1440, state = TimelineState.RUNNING, sourceLabel = "全天日程")

        val filtered = todayTimelineRows(listOf(running, upcoming, schedule, allDay), activeRunningPlanId = 10L)
        assertEquals(listOf(upcoming, schedule, allDay), filtered)

        val stats = todayStatsSummaryItems(streak = 3, unlocks = 1)
        assertEquals(listOf("连续 3 天", "提前解锁 1"), stats)
        assertTrue(stats.none { it.contains("分心") })
    }

    @Test fun todayWeatherSummaryFormatsConditionAndTemperature() {
        assertNull(formatTodayWeatherSummary(null))
        val loc = WeatherLocation("北京", 39.9, 116.4, "Asia/Shanghai")
        assertEquals("晴 23°", formatTodayWeatherSummary(WeatherSnapshot(loc, 23.4, 0, "2026-12-02T16:00", 0L)))
        assertEquals("雨 -2°", formatTodayWeatherSummary(WeatherSnapshot(loc, -1.6, 61, "2026-12-02T16:00", 0L)))
    }
}
