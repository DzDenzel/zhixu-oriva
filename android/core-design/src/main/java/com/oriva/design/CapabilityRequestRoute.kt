package com.oriva.design

internal enum class CapabilityRequestRoute { SYSTEM_DIALOG, SYSTEM_SETTINGS }

/**
 * Standard runtime permissions must always invoke the native Android system dialog first
 * rather than being short-circuited by local `asked` preference flags.
 */
internal fun capabilityRequestRoute(
    hasMissingRuntimePermission: Boolean,
    @Suppress("UNUSED_PARAMETER") requestedBefore: Boolean = false,
    @Suppress("UNUSED_PARAMETER") canAskAgain: Boolean = false,
): CapabilityRequestRoute =
    if (hasMissingRuntimePermission) CapabilityRequestRoute.SYSTEM_DIALOG
    else CapabilityRequestRoute.SYSTEM_SETTINGS

internal fun shouldOpenSettingsAfterRuntimeDenial(
    grantedAfter: Boolean,
    deniedPermissions: Collection<String>,
    anyShouldShowRationale: Boolean,
): Boolean = !grantedAfter && deniedPermissions.isNotEmpty() && !anyShouldShowRationale
