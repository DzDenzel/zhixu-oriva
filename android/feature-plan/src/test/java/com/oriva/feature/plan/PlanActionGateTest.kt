package com.oriva.feature.plan

import com.oriva.app.record.OccurrenceDate
import com.oriva.app.record.entity.PlanSnapshotEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanActionGateTest {
    private val active = PlanSnapshotEntity(1, 1, "计划", "学习", "09:00:00", "11:00:00", null, null, null, 15, null, 1, 0)
    private fun date(iso: Int) = OccurrenceDate(2026, 10, 4 + iso, iso)

    @Test
    fun `active pause prompts end choice while delete and edit do not`() {
        assertTrue(needsEndChoice(active, ProtectedPlanAction.PAUSE, 600, date(1)))
        assertFalse(needsEndChoice(active, ProtectedPlanAction.DELETE, 600, date(1)))
        assertFalse(needsEndChoice(active, ProtectedPlanAction.EDIT, 600, date(1)))
        assertFalse(needsEndChoice(active.copy(status = 0), ProtectedPlanAction.PAUSE, 600, date(1)))
    }
}
