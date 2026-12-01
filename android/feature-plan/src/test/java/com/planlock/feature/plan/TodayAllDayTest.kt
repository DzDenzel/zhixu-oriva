package com.planlock.feature.plan

import com.planlock.app.record.TimelineEntry
import com.planlock.app.record.entity.PlanSnapshotEntity
import com.planlock.app.record.entity.ScheduleSnapshotEntity
import com.planlock.app.record.TimelineKind
import com.planlock.app.record.TimelineState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TodayAllDayTest {
    private val date = "2026-10-16"
    private fun snapshot(id: Long, title: String, start: String? = null, end: String? = null) =
        ScheduleSnapshotEntity(id, 1, title, date, start, date, end, start == null,
            null, null, null, null, null, false, "Asia/Shanghai", 1, 0)

    @Test fun realTimelineKeepsTimedScheduleBesideTwoAllDaySchedules() {
        val schedules = listOf(snapshot(1, "生日"), snapshot(2, "出差"), snapshot(3, "阅读", "09:00", "10:00"))
        for (now in listOf(480, 570)) {
            val entries = todayTimeline(date, emptyList(), schedules, now)
            assertEquals(listOf("生日", "出差", "阅读"), entries.map { it.title })
            assertEquals(listOf("阅读"), todayDialLayers(entries).arcs.map { it.title })
            assertEquals("生日", todayDialLayers(entries).allDayRing?.title)
            assertEquals(if (now == 480) "下一项 09:00「阅读」。" else "正在进行「阅读」，专心就好。", todayBriefLine(entries, true))
        }
    }

    @Test fun realTimelineKeepsThreeOverlappingTimedSchedules() {
        val schedules = (1L..3L).map { snapshot(it, "会议$it", "09:00", "10:00") }
        val entries = todayTimeline(date, emptyList(), schedules, 480)
        assertEquals(listOf("会议1", "会议2", "会议3"), entries.map { it.title })
        assertEquals(entries, todayDialLayers(entries).arcs)
        assertEquals("下一项 09:00「会议1」，之后还有 2 项。", todayBriefLine(entries, true))
    }

    private fun allDay(id: Long, title: String) =
        TimelineEntry(TimelineKind.SCHEDULE, id, title, 0, 1440, state = TimelineState.RUNNING, sourceLabel = "全天日程")
    private fun timed(id: Long, title: String, start: Int, end: Int, state: TimelineState, kind: TimelineKind = TimelineKind.PLAN) =
        TimelineEntry(kind, id, title, start, end, state = state, sourceLabel = if (kind == TimelineKind.PLAN) "计划" else "日程")

    private val birthday = allDay(1, "某人生日")
    private val trip = allDay(2, "出差")

    // §3.1 情形 1：有正在进行的定时安排 → 原句式，不提全天日程
    @Test fun runningTimedWins() {
        val run = timed(10, "Run 5k", 900, 960, TimelineState.RUNNING)
        assertEquals("正在进行「Run 5k」，专心就好。", todayBriefLine(listOf(birthday, run), isToday = true))
    }

    // §3.1 情形 2：无进行中、有下一项定时安排 → 原句式，计数只算定时安排
    @Test fun nextTimedWins() {
        val a = timed(10, "Run 5k", 1080, 1140, TimelineState.UPCOMING)
        val b = timed(11, "读书", 1200, 1260, TimelineState.UPCOMING, TimelineKind.SCHEDULE)
        assertEquals("下一项 18:00「Run 5k」，之后还有 1 项。", todayBriefLine(listOf(birthday, a, b), isToday = true))
    }

    // §3.1 情形 3：只有全天日程（1 项）
    @Test fun singleAllDay() {
        val line = todayBriefLine(listOf(birthday), isToday = true)
        assertEquals("今天：「某人生日」。", line)
        assertFalse(line!!.contains("正在进行") || line.contains("专心就好"))
    }

    // §3.1 情形 4：只有全天日程（≥ 2 项）
    @Test fun severalAllDay() {
        assertEquals("今天：「某人生日」等 2 项。", todayBriefLine(listOf(birthday, trip), isToday = true))
    }

    // §3.1 情形 5：什么都没有 → 原空态
    @Test fun nothing() {
        assertNull(todayBriefLine(emptyList(), isToday = true))
        assertNull(todayBriefLine(listOf(birthday), isToday = false))
    }

    // 定时安排都已结束、仍有全天日程：讲全天日程，不说「都结束了」
    @Test fun endedTimedWithAllDay() {
        val done = timed(10, "English", 360, 450, TimelineState.ENDED)
        assertEquals("今天：「某人生日」。", todayBriefLine(listOf(done, birthday), isToday = true))
        assertEquals("今天的安排都结束了。", todayBriefLine(listOf(done), isToday = true))
    }

    // 反例防线：全天日程不参与任何「正在进行」判断
    @Test fun allDayIsNeverRunning() {
        assertTrue(birthday.isAllDay)
        assertFalse(birthday.isRunningNow)
        assertTrue(timed(10, "Run", 900, 960, TimelineState.RUNNING).isRunningNow)
        assertFalse(timed(11, "会议", 900, 960, TimelineState.RUNNING, TimelineKind.SCHEDULE).isAllDay)
    }

    // K2 绘制参数：全天日程不进弧段；细环取第一条全天日程
    @Test fun dialLayers() {
        val run = timed(10, "Run 5k", 900, 960, TimelineState.RUNNING)
        val layers = todayDialLayers(listOf(birthday, run, trip))
        assertEquals(listOf(run), layers.arcs)
        assertEquals(birthday, layers.allDayRing)
        assertNull(todayDialLayers(listOf(run)).allDayRing)
    }

    // K3 卡片状态行
    @Test fun rowStatus() {
        assertEquals("日程", todayRowStatus(birthday))
        assertEquals("计划 · 进行中", todayRowStatus(timed(10, "Run", 900, 960, TimelineState.RUNNING)))
        assertEquals("日程 · 待开始", todayRowStatus(timed(11, "会议", 1000, 1060, TimelineState.UPCOMING, TimelineKind.SCHEDULE)))
    }

    // BUG-148：跨午夜计划在日晷保留双段弧，但在今日列表 / 计数 / 简报归并为 1 条且还原完整起止
    @Test fun crossMidnightPlanMergesIntoSingleListEntryAndKeepsDualDialArcs() {
        val sleep = PlanSnapshotEntity(
            id = 22,
            userId = 1,
            name = "睡觉",
            type = "sleep",
            startTime = "23:00",
            endTime = "08:00",
            repeatRule = "{\"type\":\"daily\"}",
            color = null,
            icon = null,
            remindAdvanceMin = 15,
            remindMethods = null,
            status = 1,
            version = 0,
        )
        val study = PlanSnapshotEntity(
            id = 23,
            userId = 1,
            name = "上午学习",
            type = "study",
            startTime = "09:00",
            endTime = "10:00",
            repeatRule = "{\"type\":\"daily\"}",
            color = null,
            icon = null,
            remindAdvanceMin = 15,
            remindMethods = null,
            status = 1,
            version = 0,
        )

        // 00:50：昨日延续段 RUNNING，今晚新开段 UPCOMING -> 合并为 1 条 RUNNING，放在首位（正在进行）
        val earlyEntries = todayTimeline(date, listOf(sleep, study), emptyList(), 50)
        assertEquals(2, earlyEntries.count { it.id == 22L })
        assertEquals(3, todayDialLayers(earlyEntries).arcs.size)
        val earlyList = todayListEntries(earlyEntries)
        assertEquals(listOf("睡觉", "上午学习"), earlyList.map { it.title })
        val mergedEarly = earlyList.first()
        assertEquals(TimelineState.RUNNING, mergedEarly.state)
        assertEquals(1380, mergedEarly.originalStartMin)
        assertEquals(480, mergedEarly.originalEndMin)
        assertFalse(mergedEarly.clippedStart)
        assertTrue(mergedEarly.clippedEnd)
        assertEquals(TodayRowTimeLabels("23:00", "次日 08:00"), todayRowTimeLabels(mergedEarly))
        assertEquals("正在进行「睡觉」，专心就好。", todayBriefLine(earlyList, isToday = true))

        // 10:00：昨日延续段 ENDED，今晚新开段 UPCOMING -> 合并为 1 条 UPCOMING，落在今晚 23:00 位置
        val morningEntries = todayTimeline(date, listOf(sleep, study), emptyList(), 600)
        val morningList = todayListEntries(morningEntries)
        assertEquals(listOf("上午学习", "睡觉"), morningList.map { it.title })
        assertEquals(TimelineState.UPCOMING, morningList.last().state)
        assertEquals("下一项 23:00「睡觉」。", todayBriefLine(morningList, isToday = true))

        // 23:30 且今晚已提前结束 -> 合并为 1 条 ENDED，保留 occurrenceEnded=true
        val endedTonight = sleep.copy(endedOccurrenceDate = date)
        val endedEntries = todayTimeline(date, listOf(endedTonight), emptyList(), 1410)
        val endedList = todayListEntries(endedEntries)
        assertEquals(1, endedList.size)
        assertEquals(TimelineState.ENDED, endedList.single().state)
        assertTrue(endedList.single().occurrenceEnded)
        assertEquals("计划 · 今天已结束", todayRowStatus(endedList.single()))
    }

    @Test fun todayListEntriesRespectsStatePriorityAndPreservesSingleSidedCrossMidnight() {
        val yesterdayPaused = TimelineEntry(
            TimelineKind.PLAN, 1, "跨夜A", 0, 360,
            clippedStart = true, clippedEnd = false,
            state = TimelineState.PAUSED, sourceLabel = "计划",
            originalStartMin = 1380, originalEndMin = 360,
        )
        val tonightEnded = TimelineEntry(
            TimelineKind.PLAN, 1, "跨夜A", 1380, 1440,
            clippedStart = false, clippedEnd = true,
            state = TimelineState.ENDED, sourceLabel = "计划",
            originalStartMin = 1380, originalEndMin = 360,
        )
        val singleTail = TimelineEntry(
            TimelineKind.SCHEDULE, 9, "单边跨夜日程", 0, 120,
            clippedStart = true, clippedEnd = false,
            state = TimelineState.ENDED, sourceLabel = "日程",
            originalStartMin = 1350, originalEndMin = 120,
        )
        val merged = todayListEntries(listOf(yesterdayPaused, singleTail, tonightEnded))
        assertEquals(2, merged.size)
        assertEquals(TimelineState.PAUSED, merged[0].state)
        assertEquals(TodayRowTimeLabels("23:00", "次日 06:00"), todayRowTimeLabels(merged[0]))
        assertEquals(TodayRowTimeLabels("昨日 22:30", "02:00"), todayRowTimeLabels(merged[1]))
    }

    @Test fun multiDayTimedScheduleMiddleDayDoesNotLabelYesterdayOrTomorrow() {
        val fiveDaySchedule = ScheduleSnapshotEntity(
            88L, 1L, "多日外出调研",
            "2026-11-28", "23:00", "2026-12-03", "08:00",
            false, null, null, null, null, null, false, "Asia/Shanghai", 1, 0,
        )
        val raw = todayTimeline("2026-12-01", emptyList(), listOf(fiveDaySchedule), 720)
        val list = todayListEntries(raw)
        assertEquals(1, list.size)
        val middle = list.single()
        assertTrue(middle.clippedStart && middle.clippedEnd)
        val labels = todayRowTimeLabels(middle)
        assertEquals(TodayRowTimeLabels("跨多日", "全时段"), labels)
        assertFalse(labels.start.contains("昨日"))
        assertFalse(labels.end.orEmpty().contains("次日"))
    }
}
