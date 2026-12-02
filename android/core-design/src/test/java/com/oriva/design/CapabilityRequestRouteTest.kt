package com.oriva.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test fun permanentDenialAfterSystemCallbackRoutesToSettings() {
        assertTrue(
            shouldOpenSettingsAfterRuntimeDenial(
                grantedAfter = false,
                deniedPermissions = listOf("android.permission.ACCESS_COARSE_LOCATION"),
                anyShouldShowRationale = false,
            ),
        )
        assertFalse(
            shouldOpenSettingsAfterRuntimeDenial(
                grantedAfter = false,
                deniedPermissions = listOf("android.permission.ACCESS_COARSE_LOCATION"),
                anyShouldShowRationale = true,
            ),
        )
        assertFalse(
            shouldOpenSettingsAfterRuntimeDenial(
                grantedAfter = true,
                deniedPermissions = emptyList(),
                anyShouldShowRationale = false,
            ),
        )
    }
}
