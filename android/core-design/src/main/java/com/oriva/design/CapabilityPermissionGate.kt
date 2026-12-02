package com.oriva.design

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.oriva.app.security.Capability
import com.oriva.app.security.CapabilityAccess
import com.oriva.app.security.PermissionIntent

internal data class PendingCapabilityRequest(
    val id: Long,
    val capability: Capability,
    val callback: (Boolean) -> Unit,
)

/** Functional permission contract; layout can be replaced without changing grants or save semantics. */
class CapabilityPermissionGate internal constructor(val access: CapabilityAccess) {
    private var nextRequestId = 1L
    internal var pending by mutableStateOf<PendingCapabilityRequest?>(null)
    internal var activeSettings: PendingCapabilityRequest? = null
    internal var activeRuntime: PendingCapabilityRequest? = null
    internal var saveMissing by mutableStateOf<Set<Capability>>(emptySet())
    internal var saveAction: () -> Unit = {}

    fun request(capability: Capability, result: (Boolean) -> Unit = {}) {
        if (access.check(capability)) {
            result(true)
            return
        }
        if (pending != null || activeRuntime != null || activeSettings != null) {
            result(false)
            return
        }
        pending = PendingCapabilityRequest(nextRequestId++, capability, result)
    }

    internal fun completeSettings(expectedId: Long) {
        val current = activeSettings ?: return
        if (current.id != expectedId) return
        activeSettings = null
        access.refresh()
        current.callback(access.check(current.capability))
    }

    internal fun completeRuntime(expectedId: Long) {
        val current = activeRuntime ?: return
        if (current.id != expectedId) return
        activeRuntime = null
        access.refresh()
        current.callback(access.check(current.capability))
    }

    fun beforeSave(required: Set<Capability>, save: () -> Unit) {
        access.refresh()
        val missing = required.filterTo(linkedSetOf()) { !access.check(it) }
        if (missing.isEmpty()) save() else { saveAction = save; saveMissing = missing }
    }
}

class RuntimePermissionRequester internal constructor(
    private val launchBlock: (List<String>) -> Unit,
) {
    fun request(permissions: List<String>) = launchBlock(permissions)
}

@Composable
fun rememberRuntimePermissionRequester(
    requestKey: String,
    onOutcome: (RuntimePermissionOutcome) -> Unit,
): RuntimePermissionRequester {
    val context = LocalContext.current
    val activity = remember(context) { context.permissionActivity() }
    val latestOnOutcome by rememberUpdatedState(onOutcome)
    return key(activity ?: context, requestKey) {
        var active by remember { mutableStateOf<Map<String, Boolean>?>(null) }
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val before = active ?: return@rememberLauncherForActivityResult
            active = null
            val currentlyMissing = before.keys.filter {
                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
            }
            latestOnOutcome(
                evaluateRuntimePermissionOutcome(
                    callbackResults = results,
                    currentlyMissing = currentlyMissing,
                    hasActivity = activity != null,
                    hadRationaleBefore = before,
                    shouldShowRationaleAfter = currentlyMissing.associateWith {
                        activity?.shouldShowRequestPermissionRationale(it) == true
                    },
                ),
            )
        }

        remember(context) {
            RuntimePermissionRequester { permissions ->
                if (active != null) return@RuntimePermissionRequester
                val missing = permissions.filter {
                    ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
                }
                if (missing.isEmpty()) {
                    latestOnOutcome(RuntimePermissionOutcome.GRANTED)
                    return@RuntimePermissionRequester
                }
                active = missing.associateWith {
                    activity?.shouldShowRequestPermissionRationale(it) == true
                }
                runCatching { launcher.launch(missing.toTypedArray()) }.onFailure {
                    active = null
                    latestOnOutcome(RuntimePermissionOutcome.CANCELLED)
                }
            }
        }
    }
}

fun startSettingsActivitySafely(context: Context, intent: Intent, fallback: Intent? = null): Boolean {
    val hasActivity = context.permissionActivity() != null
    val primary = Intent(intent).apply {
        if (!hasActivity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    if (runCatching { context.startActivity(primary) }.isSuccess) return true
    if (fallback == null) return false
    val secondary = Intent(fallback).apply {
        if (!hasActivity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching { context.startActivity(secondary) }.isSuccess
}

@Composable
fun rememberCapabilityPermissionGate(): CapabilityPermissionGate {
    val context = LocalContext.current
    val activity = remember(context) { context.permissionActivity() }
    val activityOwner = activity ?: context
    val gate = remember(activityOwner) { CapabilityPermissionGate(CapabilityAccess(context)) }

    val settings = key(activityOwner) {
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            gate.activeSettings?.let { gate.completeSettings(it.id) }
        }
    }

    fun openSettings(request: PendingCapabilityRequest) {
        if (activity == null) {
            startSettingsActivitySafely(
                context, gate.access.request(request.capability).settingsIntent, PermissionIntent.appDetails(context),
            )
            request.callback(false)
            return
        }
        gate.activeSettings = request
        val intent = gate.access.request(request.capability).settingsIntent
        val launched = runCatching { settings.launch(intent) }.isSuccess ||
            runCatching { settings.launch(PermissionIntent.appDetails(context)) }.isSuccess
        if (!launched) gate.completeSettings(request.id)
    }

    val runtime = rememberRuntimePermissionRequester("capability-gate") { outcome ->
        val active = gate.activeRuntime ?: return@rememberRuntimePermissionRequester
        if (outcome == RuntimePermissionOutcome.PERMANENTLY_DENIED_OPEN_SETTINGS) {
            gate.activeRuntime = null
            openSettings(active)
        } else {
            gate.completeRuntime(active.id)
        }
    }

    DisposableEffect(gate, activity) {
        val observation = gate.access.observe(activity)
        onDispose { observation.close() }
    }

    gate.pending?.let { pendingRequest ->
        LaunchedEffect(pendingRequest.id) {
            if (gate.pending?.id != pendingRequest.id) return@LaunchedEffect
            gate.pending = null
            val missing = gate.access.request(pendingRequest.capability).runtimePermissions.filter {
                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
            }
            if (capabilityRequestRoute(missing.isNotEmpty()) == CapabilityRequestRoute.SYSTEM_DIALOG) {
                gate.activeRuntime = pendingRequest
                runtime.request(missing)
            } else {
                openSettings(pendingRequest)
            }
        }
    }

    if (gate.saveMissing.isNotEmpty()) {
        CapabilitySaveCheckDialog(
            missing = gate.saveMissing,
            onSaveAnyway = { val save = gate.saveAction; gate.saveMissing = emptySet(); gate.saveAction = {}; save() },
            onOpen = { capability -> gate.saveMissing = emptySet(); gate.saveAction = {}; gate.request(capability) },
            onDismiss = { gate.saveMissing = emptySet(); gate.saveAction = {} },
        )
    }
    return gate
}

private tailrec fun Context.permissionActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> if (baseContext === this) null else baseContext.permissionActivity()
    else -> null
}
