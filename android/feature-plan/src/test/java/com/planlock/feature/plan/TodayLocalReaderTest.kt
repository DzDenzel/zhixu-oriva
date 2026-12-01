package com.planlock.feature.plan

import com.planlock.app.api.WeatherLocation
import com.planlock.app.api.WeatherSnapshot
import com.planlock.app.api.dto.RhythmBehavior
import com.planlock.app.api.dto.StatsResponse
import com.planlock.app.api.dto.TodaySummary
import com.planlock.app.record.entity.PendingRecordEntity
import com.planlock.app.record.entity.PlanSnapshotEntity
import com.planlock.app.record.entity.ScheduleSnapshotEntity
import com.planlock.app.sync.SyncOverview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TodayLocalReaderTest {
    private val plan = PlanSnapshotEntity(7, 42, "计划", "学习", "21:00", "23:00", null, null, null, 0, null, 1, 0)
    private val schedule = ScheduleSnapshotEntity(
        8, 42, "日程", "2026-10-04", null, "2026-10-04", null,
        true, null, null, null, null, null, false, "GMT", 1, 0,
    )
    private val weather = WeatherSnapshot(WeatherLocation("本地天气", 1.0, 2.0, "GMT"), 26.0, 3, "10:00", 123)

    @Test
    fun `preload delivers plans schedules and weather without waiting for page refresh`() = runBlocking {
        val reader = TodayLocalReader(
            { listOf(plan) },
            { listOf(schedule) },
            { owner ->
                assertEquals(42L, owner)
                SyncOverview(TodaySummary("2026-10-04", null, 3, 2), StatsResponse(continuousDays = 5))
            },
            { weather },
        )
        val result = reader.read(42, "2026-10-04")
        assertNull(result.error)
        val data = requireNotNull(result.data)
        assertEquals(listOf("计划"), data.plans.map { it.name })
        assertEquals(listOf("日程"), data.schedules.map { it.title })
        assertEquals(26.0, requireNotNull(data.weather).temperatureC, .001)
        assertEquals(3, data.violations)
        assertEquals(2, data.unlocks)
        assertEquals(5, data.streak)
    }

    @Test
    fun `previous day counts do not leak into today's first frame`() = runBlocking {
        val reader = TodayLocalReader(
            { emptyList() },
            { emptyList() },
            { SyncOverview(TodaySummary("2026-10-03", null, 9, 8), StatsResponse(continuousDays = 4)) },
            { null },
        )
        val data = requireNotNull(reader.read(null, "2026-10-04").data)
        assertEquals(0, data.violations)
        assertEquals(0, data.unlocks)
        assertEquals(4, data.streak)
    }

    @Test
    fun `missing local data is successful empty content not a read failure`() = runBlocking {
        val result = TodayLocalReader({ emptyList() }, { emptyList() }, { SyncOverview() }, { null })
            .read(null, "2026-10-04")
        assertNull(result.error)
        assertTrue(requireNotNull(result.data).plans.isEmpty())
        assertTrue(result.data!!.schedules.isEmpty())
    }

    @Test
    fun `disk failure is visible rather than disguised as empty content`() = runBlocking {
        val result = TodayLocalReader(
            { throw IllegalStateException("disk") },
            { emptyList() },
            { SyncOverview() },
            { null },
        ).read(null, "2026-10-04")
        assertNull(result.data)
        assertNotNull(result.error)
    }

    @Test
    fun `cancelled activity read cannot become a completed failure seed`() = runBlocking {
        try {
            TodayLocalReader(
                { throw CancellationException("destroyed") },
                { emptyList() },
                { SyncOverview() },
                { null },
            ).read(null, "2026-10-04")
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            // Expected.
        }
    }

    @Test
    fun `local non-self distractions deduplicate behavior and pending rows and reconcile with cached today`() = runBlocking {
        val behaviors = listOf(
            RhythmBehavior(
                id = 1, clientId = "c1", packageName = "com.tencent.mm",
                startedAt = "2026-10-04T09:10:00", endedAt = "2026-10-04T09:10:30", durationMs = 30_000,
            ),
            RhythmBehavior(
                id = 2, clientId = "qa-self", packageName = "com.planlock.req044.qa",
                startedAt = "2026-10-04T09:12:00", endedAt = "2026-10-04T09:13:00", durationMs = 60_000,
            ),
            RhythmBehavior(
                id = 3, clientId = "yesterday", packageName = "com.tencent.mm",
                startedAt = "2026-10-03T22:00:00", endedAt = "2026-10-03T22:01:00", durationMs = 60_000,
            ),
        )
        val pending = listOf(
            PendingRecordEntity(
                type = "violation", planId = 7, clientId = "c1", packageName = "com.tencent.mm",
                startedAt = "2026-10-04T09:10:00", endedAt = "2026-10-04T09:10:30", durationMs = 30_000,
            ),
            PendingRecordEntity(
                type = "violation", planId = 7, clientId = "c2", packageName = "com.ss.android.ugc.aweme",
                startedAt = "2026-10-04T10:00:00", endedAt = "2026-10-04T10:00:15", durationMs = 15_000,
            ),
        )
        val reader = TodayLocalReader(
            plans = { emptyList() },
            schedules = { emptyList() },
            overview = { SyncOverview(TodaySummary("2026-10-04", null, violationCount = 1, unlockCount = 0)) },
            weather = { null },
            behaviors = { behaviors },
            pendingViolations = { pending },
        )
        val data = requireNotNull(reader.read(null, "2026-10-04").data)
        // c1 deduplicated across behavior + pending, c2 added locally, qa-self and yesterday excluded -> 2 > cached 1
        assertEquals(2, data.violations)
    }

    @Test
    fun `cached twenty plus one unpushed pending violation becomes twenty one and cross midnight uses recordAt`() = runBlocking {
        val syncedBehavior = RhythmBehavior(
            id = 101L, clientId = "synced-1", packageName = "com.tencent.mm",
            recordAt = "2026-10-04T09:00:00", startedAt = "2026-10-04T08:59:00", endedAt = "2026-10-04T09:00:00",
            durationMs = 60_000,
        )
        val unpushedBehaviorCopy = RhythmBehavior(
            id = 0L, clientId = "unpushed-21", packageName = "com.tencent.mm",
            recordAt = "2026-10-04T11:00:00", startedAt = "2026-10-04T10:59:40", endedAt = "2026-10-04T11:00:00",
            durationMs = 20_000,
        )
        val unpushedPending = PendingRecordEntity(
            type = "violation", planId = 7, clientId = "unpushed-21", packageName = "com.tencent.mm",
            recordAt = "2026-10-04T11:00:00", startedAt = "2026-10-04T10:59:40", endedAt = "2026-10-04T11:00:00",
            durationMs = 20_000,
        )
        val reader = TodayLocalReader(
            plans = { emptyList() },
            schedules = { emptyList() },
            overview = { SyncOverview(TodaySummary("2026-10-04", null, violationCount = 20, unlockCount = 0)) },
            weather = { null },
            behaviors = { listOf(syncedBehavior, unpushedBehaviorCopy) },
            pendingViolations = { listOf(unpushedPending) },
        )
        val data = requireNotNull(reader.read(null, "2026-10-04").data)
        assertEquals(21, data.violations)

        // Cross-midnight 23:59:55 -> 00:00:05 with recordAt on 2026-10-04 matches backend record_at window
        val crossMidnight = PendingRecordEntity(
            type = "violation", planId = 7, clientId = "cross-midnight-1", packageName = "com.tencent.mm",
            recordAt = "2026-10-04T00:00:05", startedAt = "2026-10-03T23:59:55", endedAt = "2026-10-04T00:00:05",
            durationMs = 10_000,
        )
        val crossReader = TodayLocalReader(
            plans = { emptyList() },
            schedules = { emptyList() },
            overview = { SyncOverview() },
            weather = { null },
            pendingViolations = { listOf(crossMidnight) },
        )
        assertEquals(0, requireNotNull(crossReader.read(null, "2026-10-03").data).violations)
        assertEquals(1, requireNotNull(crossReader.read(null, "2026-10-04").data).violations)
    }

    @Test
    fun `uploaded behavior awaiting history pull is not double counted on top of refreshed today cache`() = runBlocking {
        val uploadedAwaitingPull = RhythmBehavior(
            id = 0L,
            clientId = "c21",
            packageName = "com.tencent.mm",
            recordAt = "2026-10-04T12:00:00",
            startedAt = "2026-10-04T11:59:30",
            endedAt = "2026-10-04T12:00:00",
            durationMs = 30_000,
        )
        val reader = TodayLocalReader(
            plans = { emptyList() },
            schedules = { emptyList() },
            overview = { SyncOverview(TodaySummary("2026-10-04", null, violationCount = 21, unlockCount = 0)) },
            weather = { null },
            behaviors = { listOf(uploadedAwaitingPull) },
            pendingViolations = { emptyList() },
        )
        val data = requireNotNull(reader.read(null, "2026-10-04").data)
        assertEquals(21, data.violations)
    }
}
