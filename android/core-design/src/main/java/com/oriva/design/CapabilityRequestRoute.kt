package com.oriva.design

enum class RuntimePermissionOutcome {
    GRANTED,
    CANCELLED,
    DENIED_CAN_RETRY,
    PERMANENTLY_DENIED_OPEN_SETTINGS,
}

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

/**
 * Evaluates a `RequestMultiplePermissions` callback without misclassifying dialog cancellation,
 * empty result maps, or missing Activity context as permanent denial.
 */
fun evaluateRuntimePermissionOutcome(
    callbackResults: Map<String, Boolean>,
    currentlyMissing: List<String>,
    hasActivity: Boolean,
    hadRationaleBefore: Map<String, Boolean>,
    shouldShowRationaleAfter: Map<String, Boolean>,
): RuntimePermissionOutcome {
    if (currentlyMissing.isEmpty()) return RuntimePermissionOutcome.GRANTED
    if (callbackResults.isEmpty()) return RuntimePermissionOutcome.CANCELLED
    if (!hasActivity) return RuntimePermissionOutcome.DENIED_CAN_RETRY

    // A false result without a rationale transition can also mean a dismissed dialog.
    // In ambiguous cases callers can offer a retry and an explicit settings action.
    val permanentlyDenied = currentlyMissing.any { permission ->
        callbackResults[permission] == false &&
            hadRationaleBefore[permission] == true &&
            shouldShowRationaleAfter[permission] == false
    }
    return if (permanentlyDenied) {
        RuntimePermissionOutcome.PERMANENTLY_DENIED_OPEN_SETTINGS
    } else {
        RuntimePermissionOutcome.DENIED_CAN_RETRY
    }
}
