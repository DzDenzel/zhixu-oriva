package com.planlock.app.record

import com.planlock.app.api.dto.*
import com.planlock.app.record.entity.PlanSnapshotEntity
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Catches denominator inflation, disabled days, repeated upload, date-boundary and sorting drift. */
class RhythmStatsTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val today = requireNotNull(OccurrenceDate.parseIso("2026-10-04"))

    @Test fun sharedGoldenFixtureMatchesEveryField() {
        val fixture = json.parseToJsonElement(fixtureText()).jsonObject
        fixture.getValue("cases").jsonArray.forEach { item ->
            val test = item.jsonObject
            val plans = json.decodeFromJsonElement<List<PlanSnapshotEntity>>(test.getValue("plans"))
            val executions = json.decodeFromJsonElement<List<ExecutionRecordDto>>(test.getValue("executions"))
            val behavior = json.decodeFromJsonElement<List<RhythmBehavior>>(test.getValue("behavior"))
            val expected = json.decodeFromJsonElement<RhythmSummary>(test.getValue("expected"))
            val actual = RhythmStats.aggregate(plans, executions, behavior, today, source = RhythmSource.SYNCED)
            val legacyProjected = actual.copy(
                distraction = actual.distraction?.let { d ->
                    Distraction(
                        minutes7d = d.minutes7d,
                        topSources = d.topSources.map { DistractionSource(it.appName, it.minutes) },
                    )
                },
            )
            assertEquals(test.getValue("name").jsonPrimitive.content, expected, legacyProjected)
            if (test.getValue("name").jsonPrimitive.content == "cross-month-disabled-status3-replay-multi-device") {
                val d = requireNotNull(actual.distraction)
                assertEquals(840, d.seconds7d)
                assertEquals(4, d.eventCount7d)
                assertEquals(4, d.recentEvents.size)
            }
        }
    }

    @Test fun zeroDenominatorIsRepresentedAsZeroOverZero() {
        val summary = RhythmStats.aggregate(emptyList(), emptyList(), emptyList(), today)
        assertEquals(Ratio(0, 0), summary.completionRate7d)
        assertEquals(62, summary.days.size)
        assertNull(summary.distraction)
        assertEquals("2026-08-04", summary.days.first().date)
        assertTrue(summary.days.last().isToday)
    }

    @Test fun negativeDurationsAndNonTerminalRowsNeverCreateFocusOrMissedOccurrences() {
        val row = ExecutionRecordDto(planId = 9, planDate = "2026-10-04", status = 3)
        val summary = RhythmStats.aggregate(emptyList(), listOf(row, row.copy(status = 0),
            row.copy(id = 3, status = 1, startedAt = "2026-10-04T10:00:00", endedAt = "2026-10-04T09:00:00")), emptyList(), today)
        assertEquals(0, summary.focusMinutes30d)
        assertEquals(Ratio(1, 1), summary.completionRate7d)
        assertEquals(0, summary.days.last().missed)
    }

    @Test fun streakContinuesFromYesterdayWhenTodayIsStillEmptyAndIsNotCappedAtThirtyDays() {
        val rows = (1..40).map { offset ->
            ExecutionRecordDto(id = offset.toLong(), planId = 9, planDate = today.plusDays(-offset).iso(), status = 1)
        }
        assertEquals(40, RhythmStats.aggregate(emptyList(), rows, emptyList(), today).streakDays)
    }

    @Test fun behaviorUsesHalfOpenSevenDayBoundaryAndStableTopThree() {
        val rows = listOf(
            RhythmBehavior(clientId = "one", appName = "A", packageName = "a", startedAt = "2026-09-28T00:00:00", endedAt = "2026-09-28T00:01:00", durationMs = 60_000),
            RhythmBehavior(clientId = "next", appName = "tomorrow", packageName = "z", startedAt = "2026-10-05T00:00:00", endedAt = "2026-10-05T00:01:00", durationMs = 60_000),
        )
        val stats = RhythmStats.aggregate(emptyList(), emptyList(), rows + rows.first(), today)
        assertEquals(
            Distraction(
                minutes7d = 1,
                topSources = listOf(DistractionSource("A", 1, seconds = 60, count = 1)),
                seconds7d = 60,
                eventCount7d = 1,
                recentEvents = listOf(
                    DistractionEvent(
                        appName = "A",
                        packageName = "a",
                        planId = 0,
                        planName = "未关联计划",
                        startedAt = "2026-09-28T00:00:00",
                        endedAt = "2026-09-28T00:01:00",
                        durationSec = 60,
                        sourceLevel = null,
                    ),
                ),
            ),
            stats.distraction,
        )
    }

    @Test fun subMinuteDistractionsQaExclusionsAndRecentEventsOrderAndCap() {
        val plan = PlanSnapshotEntity(
            id = 12L, userId = 1L, name = "深度阅读", type = "学习",
            startTime = "09:00", endTime = "11:00", repeatRule = null,
            color = null, icon = null, remindAdvanceMin = null, remindMethods = null,
            status = 1, version = 1,
        )
        val qaSelf = RhythmBehavior(
            clientId = "qa-self", appName = "知序", packageName = "com.planlock.req044.qa",
            startedAt = "2026-10-04T09:10:00", endedAt = "2026-10-04T09:15:00", durationMs = 300_000,
            planId = 12L, sourceLevel = "ACCESSIBILITY",
        )
        val events = (1..25).map { idx ->
            val minute = (idx % 60).toString().padStart(2, '0')
            RhythmBehavior(
                id = idx.toLong(),
                clientId = "wx-$idx",
                appName = "微信",
                packageName = "com.tencent.mm",
                startedAt = "2026-10-04T10:$minute:00",
                endedAt = "2026-10-04T10:$minute:01",
                durationMs = if (idx == 1) 500L else 2_000L,
                planId = 12L,
                sourceLevel = "ACCESSIBILITY",
            )
        }
        val summary = RhythmStats.aggregate(listOf(plan), emptyList(), events + qaSelf, today)
        val distraction = requireNotNull(summary.distraction)
        assertEquals(0, distraction.minutes7d)
        assertEquals(48, distraction.seconds7d) // 500ms + 24 * 2000ms = 48_500ms -> 48s
        assertEquals(25, distraction.eventCount7d)
        assertEquals(1, distraction.topSources.size)
        assertEquals(DistractionSource("微信", 0, seconds = 48, count = 25), distraction.topSources.single())
        assertEquals(20, distraction.recentEvents.size)
        assertEquals("2026-10-04T10:25:00", distraction.recentEvents.first().startedAt)
        assertEquals("深度阅读", distraction.recentEvents.first().planName)
        assertEquals(2, distraction.recentEvents.first().durationSec)
        assertEquals("ACCESSIBILITY", distraction.recentEvents.first().sourceLevel)

        // Sub-second single distraction still counts as 1 second
        val tiny = RhythmStats.aggregate(listOf(plan), emptyList(), listOf(events.first()), today)
        assertEquals(1, tiny.distraction?.seconds7d)
        assertEquals(1, tiny.distraction?.recentEvents?.single()?.durationSec)
    }

    private fun OccurrenceDate.iso() = "%04d-%02d-%02d".format(year, month, day)

    @Test fun historicalHostRowsDoNotInflateDistractionAndSummariesKeepThirtyDaySemantics() {
        val own = RhythmBehavior(clientId = "host", packageName = "com.planlock.app", appName = "知序", startedAt = "2026-10-04T09:00:00", endedAt = "2026-10-04T10:00:00", durationMs = 3_600_000)
        assertNull(RhythmStats.aggregate(emptyList(), emptyList(), listOf(own), today).distraction)
        val shorter = RhythmStats.aggregate(emptyList(), emptyList(), emptyList(), today, days = 30)
        val longer = RhythmStats.aggregate(emptyList(), emptyList(), emptyList(), today)
        assertEquals(shorter.focusMinutes30d, longer.focusMinutes30d)
        assertEquals(shorter.completionRate7d, longer.completionRate7d)
        assertEquals(shorter.days, longer.days.takeLast(30))
    }
    @Test fun missingFixtureReportsItsTestResourcePath() {
        val failure = assertThrows(IllegalStateException::class.java) {
            fixtureText("missing-rhythm-golden.json")
        }
        assertTrue(failure.message.orEmpty().contains("android/core-record/src/test/resources/missing-rhythm-golden.json"))
    }

    private fun fixtureText(name: String = "rhythm-golden.json"): String {
        val stream = checkNotNull(javaClass.getResourceAsStream("/$name")) {
            "Missing test fixture: android/core-record/src/test/resources/$name; " +
                "ensure the complete source and test resources are available."
        }
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
}
