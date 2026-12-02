package com.oriva.design

import org.junit.Assert.assertEquals
import org.junit.Test

class CapabilityRequestRouteTest {
    @Test fun standardRuntimePermissionsAlwaysLaunchSystemDialogFirstRegardlessOfHistory() {
        for (asked in listOf(false, true)) for (canAskAgain in listOf(false, true)) {
            assertEquals(
                CapabilityRequestRoute.SYSTEM_DIALOG,
                capabilityRequestRoute(
                    hasMissingRuntimePermission = true,
                    requestedBefore = asked,
                    canAskAgain = canAskAgain,
                ),
            )
        }
    }

    @Test fun specialPermissionsGoDirectlyToSystemSettingsWithoutIntermediateDialog() {
        for (asked in listOf(false, true)) for (canAskAgain in listOf(false, true)) {
            assertEquals(
                CapabilityRequestRoute.SYSTEM_SETTINGS,
                capabilityRequestRoute(
                    hasMissingRuntimePermission = false,
                    requestedBefore = asked,
                    canAskAgain = canAskAgain,
                ),
            )
        }
    }


    private fun outcome(
        callback: Map<String, Boolean>,
        missing: List<String> = listOf("camera"),
        before: Map<String, Boolean> = mapOf("camera" to false),
        after: Map<String, Boolean> = mapOf("camera" to false),
        hasActivity: Boolean = true,
    ) = evaluateRuntimePermissionOutcome(callback, missing, hasActivity, before, after)

    @Test fun cancellationAndAmbiguousDenialNeverOpenSettings() {
        assertEquals(RuntimePermissionOutcome.CANCELLED, outcome(emptyMap(), before = mapOf("camera" to true)))
        val denied = mapOf("camera" to false)
        assertEquals(RuntimePermissionOutcome.DENIED_CAN_RETRY, outcome(denied))
        assertEquals(RuntimePermissionOutcome.DENIED_CAN_RETRY, outcome(denied, after = mapOf("camera" to true)))
        assertEquals(RuntimePermissionOutcome.DENIED_CAN_RETRY,
            outcome(denied, before = mapOf("camera" to true), hasActivity = false))
    }

    @Test fun rationaleTransitionOnTheMissingPermissionOpensSettings() {
        assertEquals(RuntimePermissionOutcome.PERMANENTLY_DENIED_OPEN_SETTINGS,
            outcome(mapOf("camera" to false), before = mapOf("camera" to true)))
        assertEquals(RuntimePermissionOutcome.GRANTED,
            outcome(mapOf("camera" to false), missing = emptyList()))
    }

    @Test fun partialCalendarGrantRechecksTheActualGrantOfEachPermission() {
        val callback = mapOf("read" to true, "write" to false)
        val before = mapOf("read" to true, "write" to false)
        val after = mapOf("read" to false, "write" to false)
        assertEquals(RuntimePermissionOutcome.DENIED_CAN_RETRY, outcome(callback, listOf("write"), before, after))
        assertEquals(RuntimePermissionOutcome.DENIED_CAN_RETRY, outcome(mapOf("read" to false), listOf("write"), before, after))
    }

    @Test fun missingPermissionAlwaysGetsManualRecoveryAndOnlyRationaleTransitionAutoOpens() {
        val denied = mapOf("camera" to false)
        assertEquals(RuntimePermissionRecovery.OFFER_SETTINGS, outcome(emptyMap()).recovery())
        assertEquals(RuntimePermissionRecovery.OFFER_SETTINGS,
            outcome(denied, after = mapOf("camera" to true)).recovery())
        assertEquals(RuntimePermissionRecovery.OFFER_SETTINGS, outcome(denied).recovery())
        assertEquals(RuntimePermissionRecovery.OPEN_AND_OFFER_SETTINGS,
            outcome(denied, before = mapOf("camera" to true)).recovery())
        assertEquals(RuntimePermissionRecovery.NONE, outcome(emptyMap(), missing = emptyList()).recovery())
    }

    @Test fun returningFromSettingsRechecksPermissionRegardlessOfActivityResult() {
        var actualGrant = false
        val callbacks = mutableListOf<Boolean>()
        assertEquals(false, finishPermissionSettings({ actualGrant }, callbacks::add))
        actualGrant = true
        assertEquals(true, finishPermissionSettings({ actualGrant }, callbacks::add))
        assertEquals(listOf(false, true), callbacks)
    }
}
