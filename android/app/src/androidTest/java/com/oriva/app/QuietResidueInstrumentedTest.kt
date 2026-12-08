package com.oriva.app

import android.app.NotificationManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.oriva.app.api.OrivaPreferenceKeys
import com.oriva.app.api.TokenStore
import com.oriva.app.api.orivaPreferences
import com.oriva.app.dnd.DndController
import com.oriva.app.dnd.DndResult
import com.oriva.app.record.OccurrenceDate
import com.oriva.app.record.PlanOccurrence
import com.oriva.app.record.RecordStore
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.app.sync.AppSync
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar

/**
 * BUG-142: a plan's DND must not outlive the plan when the process that applied it died (FGS timeout crash,
 * kill) and no END alarm arrived. Uses the real platform rule; needs no plan and no UI.
 */
class QuietResidueInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private var hadPolicyAccess = false

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private fun awaitFilter(expected: Int): Int {
        val deadline = SystemClock.elapsedRealtime() + 3_000
        while (manager.currentInterruptionFilter != expected && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
        return manager.currentInterruptionFilter
    }

    @Before fun grantPolicyAccess() {
        hadPolicyAccess = manager.isNotificationPolicyAccessGranted
        if (!hadPolicyAccess) shell("cmd notification allow_dnd ${context.packageName}")
        val deadline = SystemClock.elapsedRealtime() + 3_000
        while (!manager.isNotificationPolicyAccessGranted && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
        assumeTrue("Notification policy access unavailable", manager.isNotificationPolicyAccessGranted)
        // The test runs in the app process, whose start-up reconcile releases any DND not owned by a running plan
        // (the BUG-142 fix itself). Let that pass finish so it cannot race the fake plan's record below.
        runBlocking { AppSync.get(context).withLocalMutation { ExecutionService.reconcile(context) } }
        SystemClock.sleep(1_500)
        assumeTrue("User DND must be off before the test", manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL)
    }

    @After fun restore() = runBlocking {
        DndController(context).reconcile(null)
        if (!hadPolicyAccess) shell("cmd notification disallow_dnd ${context.packageName}")
    }

    @Test fun residualPlanDndIsReleasedOnTheNextOpportunityWhenNoPlanIsRunning() = runBlocking {
        TokenStore.restore(context.orivaPreferences)
        val clock = Calendar.getInstance()
        val minute = clock.get(Calendar.HOUR_OF_DAY) * 60 + clock.get(Calendar.MINUTE)
        assumeTrue("A real plan is active on this device", RecordStore(context).plans()
            .none { PlanOccurrence.isActive(it, minute, OccurrenceDate.from(clock)) })

        // The plan's process applied DND, then died without cleanup (the 2026-11-04 PJD110 timeline).
        assertEquals(DndResult.Applied, DndController(context).reconcile(RESIDUAL_PLAN_ID))
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALARMS, awaitFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS))

        // Opening the app / any alarm / boot reaches this with no service running. The old helper returned
        // early here, leaving the rule active indefinitely.
        AppSync.get(context).withLocalMutation { ExecutionService.reconcile(context) }

        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL, awaitFilter(NotificationManager.INTERRUPTION_FILTER_ALL))
        assertNull(context.orivaPreferences.data.first()[OrivaPreferenceKeys.dndPlanId])
    }

    @Test fun userTurningDndOffIsRespectedAndTheNextOccurrenceTurnsItOnAgain() = runBlocking {
        val dnd = DndController(context)
        assertEquals(DndResult.Applied, dnd.reconcile(RESIDUAL_PLAN_ID))
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALARMS, awaitFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS))

        // Quick-settings "off" snoozes our still-active rule. `set_dnd off` reproduces that on API 36 (ColorOS
        // PJD110, 2026-11-04) but leaves an app's implicit rule active on API 37 images: skip there, the decision
        // itself is covered by DndDecisionTest.userTurningOurAppliedDndOffIsRespectedForTheOccurrence.
        shell("cmd notification set_dnd off")
        assumeTrue("Shell cannot deactivate an app rule on this image",
            awaitFilter(NotificationManager.INTERRUPTION_FILTER_ALL) == NotificationManager.INTERRUPTION_FILTER_ALL)
        // The old decision re-enabled DND on the next 15-second evaluation.
        assertEquals(DndResult.Kept, dnd.reconcile(RESIDUAL_PLAN_ID))
        SystemClock.sleep(300)
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL, manager.currentInterruptionFilter)

        // The occurrence ends; the next one must get DND again despite the earlier snooze.
        dnd.reconcile(null)
        assertEquals(DndResult.Applied, dnd.reconcile(RESIDUAL_PLAN_ID))
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALARMS, awaitFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS))
    }


    @Test fun deletingRunningPlanReleasesItsDndRule() = runBlocking {
        val store = RecordStore(context)
        val now = java.time.LocalTime.now()
        val formatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")
        val id = -280142L
        val plan = PlanSnapshotEntity(
            id = id,
            userId = 0L,
            name = "DND recycle-bin fixture",
            type = "学习",
            startTime = now.minusMinutes(10).format(formatter),
            endTime = now.plusMinutes(10).format(formatter),
            repeatRule = """{"type":"daily"}""",
            color = null,
            icon = null,
            remindAdvanceMin = null,
            remindMethods = null,
            status = 1,
            version = null,
            scope = store.currentScope(),
        )
        try {
            store.saveLocalPlan(plan)
            assertEquals(DndResult.Applied, DndController(context).reconcile(id))
            assertEquals(NotificationManager.INTERRUPTION_FILTER_ALARMS, awaitFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS))

            AppSync.get(context).softDeletePlan(id, plan.scope)

            assertNull(store.plan(id))
            assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL, awaitFilter(NotificationManager.INTERRUPTION_FILTER_ALL))
            assertNull(context.orivaPreferences.data.first()[OrivaPreferenceKeys.dndPlanId])
        } finally {
            store.purgePlan(id, plan.scope)
        }
    }

    private companion object { const val RESIDUAL_PLAN_ID = -142L }
}
