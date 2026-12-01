package com.planlock.feature.settings

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.planlock.app.api.PlanLockPreferenceKeys
import com.planlock.app.api.planLockPreferences
import com.planlock.app.security.AccessibilityHealth
import com.planlock.app.security.PermissionChecker
import com.planlock.app.security.PermissionIntent
import com.planlock.app.security.PermissionKind
import com.planlock.app.security.PlanReminderChannel
import com.planlock.app.security.basePermissionKinds
import com.planlock.app.security.Capability
import com.planlock.design.rememberCapabilityPermissionGate
import com.planlock.design.PageAtmosphere
import com.planlock.design.SettingsChevron
import com.planlock.design.SettingsDivider
import com.planlock.design.SettingsGroup
import com.planlock.design.SettingsHero
import com.planlock.design.SettingsItem
import com.planlock.design.SettingsStateTag
import com.planlock.design.SettingsSwitchItem
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import com.planlock.design.planLockAtmosphere
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PermissionSettingsScreen(
    onBack: () -> Unit,
    onOpenReminderGuide: () -> Unit,
    readReminderReadiness: (suspend () -> com.planlock.app.api.ReminderReadiness)? = null,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val gate = rememberCapabilityPermissionGate()
    fun readStates() = PermissionChecker.check(context) + mapOf(
        PermissionKind.LOCATION to gate.access.check(Capability.LOCATION),
        PermissionKind.NOTIFICATIONS to gate.access.check(Capability.NOTIFICATIONS),
    )
    fun hasRequestedLocation() = context.getSharedPreferences("capability_requests", Context.MODE_PRIVATE)
        .getBoolean(Capability.LOCATION.name, false)
    var states by remember { mutableStateOf(readStates()) }
    var reminderCanAlert by remember { mutableStateOf(PlanReminderChannel.canAlert(context)) }
    var locationRequested by remember { mutableStateOf(hasRequestedLocation()) }
    var locationRationale by remember { mutableStateOf(activity?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION) == true) }
    var pendingPermission by remember { mutableStateOf<PermissionKind?>(null) }
    // 已开启的权限也能点：说明用途，并可前往系统设置查看或关闭（v4.1）。
    var grantedPermission by remember { mutableStateOf<PermissionKind?>(null) }
    val scope = rememberCoroutineScope()
    var punctualStart by remember { mutableStateOf<Boolean?>(null) }
    var timingSaving by remember { mutableStateOf(false) }
    var timingError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(context) {
        com.planlock.app.api.PlanTimingPreferences.enabled(context.planLockPreferences).collect { punctualStart = it }
    }
    // REQ-044 U-R6：权限页用单行入口汇总全屏 / 实时通知 / 后台运行三项状态与最近延期记录，细项统一收拢到 ReminderGuideScreen。
    var reminderReadiness by remember { mutableStateOf<com.planlock.app.api.ReminderReadiness?>(null) }
    suspend fun readReminderItems() = readReminderReadiness?.invoke()
        ?: kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.planlock.app.security.probeReminderReadiness(context, calendarFallbackOn = false, lastDeferral = null)
        }
    fun updateTiming(enabled: Boolean) {
        scope.launch {
            timingSaving = true; timingError = null
            try {
                com.planlock.app.sync.AppSync.get(context).setPunctualPlanStart(enabled)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                timingError = "闹钟设置更新失败，请重试"
                android.util.Log.w("OrivaAlarms", "Plan timing setting update failed", error)
            } finally { timingSaving = false }
        }
    }

    LaunchedEffect(Unit) {
        val persistedLocationRequested = runCatching {
            context.planLockPreferences.data.first()[PlanLockPreferenceKeys.locationPermissionRequested] == true
        }.getOrDefault(false)
        if (persistedLocationRequested && !hasRequestedLocation()) {
            context.getSharedPreferences("capability_requests", Context.MODE_PRIVATE)
                .edit().putBoolean(Capability.LOCATION.name, true).apply()
        }
        locationRequested = hasRequestedLocation() || persistedLocationRequested
        states = readStates()
        locationRationale = activity?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION) == true
        reminderReadiness = readReminderItems()
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch { reminderReadiness = readReminderItems() }
                states = readStates()
                reminderCanAlert = PlanReminderChannel.canAlert(context)
                locationRequested = locationRequested || hasRequestedLocation()
                locationRationale = activity?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION) == true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val locationState = locationPermissionUiState(
        granted = states[PermissionKind.LOCATION] == true,
        requestedBefore = locationRequested,
        shouldShowRationale = locationRationale,
    )

    pendingPermission?.let { kind -> AlertDialog(
        onDismissRequest = { pendingPermission = null },
        title = { Text(kind.title) },
        text = { Text("${kind.consequence}。将打开系统设置；可以取消或返回，未授权时仍可继续使用。") },
        confirmButton = { TextButton(onClick = {
            pendingPermission = null
            states = readStates()
            if (states[kind] != true) PermissionIntent.open(context, kind)
        }) { Text("继续") } },
        dismissButton = { TextButton(onClick = { pendingPermission = null }) { Text("取消") } },
    ) }

    grantedPermission?.let { kind -> AlertDialog(
        onDismissRequest = { grantedPermission = null },
        title = { Text(kind.title + " · 已开启") },
        text = { Text("${kind.consequence}。如需关闭或调整，可前往系统设置；关闭后相关功能会降级，但仍可继续使用。") },
        confirmButton = { TextButton(onClick = {
            grantedPermission = null
            if (kind == PermissionKind.LOCATION) runCatching { context.startActivity(PermissionIntent.appDetails(context)) }
            else PermissionIntent.open(context, kind)
        }) { Text("前往系统设置") } },
        dismissButton = { TextButton(onClick = { grantedPermission = null }) { Text("好") } },
    ) }

    Scaffold(
        modifier = Modifier.planLockAtmosphere(PageAtmosphere.QUIET),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(containerColor = androidx.compose.ui.graphics.Color.Transparent), title = {},
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") } },
                windowInsets = WindowInsets(0, 0, 0, 0),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val kinds = basePermissionKinds()
            val enabledCount = kinds.count { states[it] == true }
            item {
                SettingsHero(permissionsMark.glyph, permissionsMark.hue, "权限与系统能力",
                    "$enabledCount/${kinds.size} 已开启", enabledCount == kinds.size, "点按任一项查看用途或前往系统设置")
            }
            item {
                SettingsGroup {
                    kinds.forEachIndexed { index, kind ->
                        if (index > 0) SettingsDivider()
                        val granted = states[kind] == true
                        val inheritedDnd = kind == PermissionKind.DND && granted &&
                            com.planlock.app.security.CapabilityAccess(context).dndSource() == com.planlock.app.security.DndAccessSource.NOTIFICATION_LISTENER
                        val status = when {
                            kind == PermissionKind.NOTIFICATIONS && !reminderCanAlert -> "不会弹出"
                            kind == PermissionKind.LOCATION -> when (locationState) {
                                LocationPermissionUiState.ENABLED -> "已开启"
                                LocationPermissionUiState.ASK -> "去开启"
                                LocationPermissionUiState.ASK_AGAIN -> "再次申请"
                                LocationPermissionUiState.APP_SETTINGS -> "前往设置"
                            }
                            granted -> "已开启"
                            else -> "去开启"
                        }
                        val mark = permissionMark(kind)
                        SettingsItem(
                            title = kind.title,
                            detail = when {
                                kind == PermissionKind.NOTIFICATIONS && !reminderCanAlert -> "提醒不会弹出，点按前往系统设置调整"
                                inheritedDnd -> "随通知使用权获得；关闭通知使用权后，此来源的勿扰访问也会失效"
                                else -> kind.consequence
                            },
                            glyph = mark.glyph,
                            hue = mark.hue,
                            onClick = {
                                states = readStates()
                                when {
                                    kind == PermissionKind.NOTIFICATIONS && states[kind] == true && !PlanReminderChannel.canAlert(context) ->
                                        runCatching { context.startActivity(PlanReminderChannel.settingsIntent(context)) }
                                    states[kind] == true -> grantedPermission = kind
                                    kind == PermissionKind.LOCATION || kind == PermissionKind.NOTIFICATIONS -> {
                                        gate.request(if (kind == PermissionKind.LOCATION) Capability.LOCATION else Capability.NOTIFICATIONS) {
                                            states = readStates()
                                            locationRequested = locationRequested || hasRequestedLocation()
                                            locationRationale = activity?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION) == true
                                        }
                                    }
                                    else -> pendingPermission = kind
                                }
                            },
                            trailing = {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    SettingsStateTag(status, granted && (kind != PermissionKind.NOTIFICATIONS || reminderCanAlert))
                                    SettingsChevron()
                                }
                            },
                        )
                    }
                }
            }
            item {
                val reminderSummary = summarizeReminderReadiness(reminderReadiness)
                SettingsGroup {
                    SettingsSwitchItem("准时开始",
                        if (punctualStart != false) "用系统闹钟通道让计划准点开始；部分手机还需在系统里允许后台运行"
                        else "部分手机可能推迟提醒与开始",
                        checked = punctualStart != false, enabled = punctualStart != null && !timingSaving,
                    ) { enabled ->
                        if (enabled) gate.request(Capability.EXACT_ALARM) { updateTiming(true) }
                        else updateTiming(false)
                    }
                    timingError?.let { Text(it, Modifier.padding(horizontal = 14.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error) }
                    SettingsDivider()
                    SettingsItem(
                        title = "提醒运行检查",
                        detail = reminderSummary.detail,
                        glyph = "检",
                        hue = com.planlock.design.InkHue.amber,
                        onClick = onOpenReminderGuide,
                        trailing = {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                SettingsStateTag(reminderSummary.tag, reminderSummary.ready)
                                SettingsChevron()
                            }
                        },
                    )
                }
            }
        }
    }
}

internal data class ReminderReadinessSummary(val tag: String, val ready: Boolean, val detail: String)

private val reminderCheckKeys = listOf(
    com.planlock.app.api.ReadinessKey.FULL_SCREEN,
    com.planlock.app.api.ReadinessKey.PROMOTED,
    com.planlock.app.api.ReadinessKey.BACKGROUND,
)

internal fun summarizeReminderReadiness(
    readiness: com.planlock.app.api.ReminderReadiness?,
): ReminderReadinessSummary {
    if (readiness == null) {
        return ReminderReadinessSummary("去查看", false, "点按核对全屏提醒、实时通知与后台运行状态")
    }
    val itemMap = readiness.items.associate { it.key to it.state }
    return summarizeReminderReadiness(itemMap, readiness.lastDeferral != null)
}

internal fun summarizeReminderReadiness(
    items: Map<com.planlock.app.api.ReadinessKey, com.planlock.app.api.ReadinessState>,
    deferred: Boolean = false,
): ReminderReadinessSummary {
    if (items.isEmpty() && !deferred) {
        return ReminderReadinessSummary("去查看", false, "点按核对全屏提醒、实时通知与后台运行状态")
    }
    val offCount = reminderCheckKeys.count { items[it] == com.planlock.app.api.ReadinessState.OFF }
    val unknownCount = reminderCheckKeys.count {
        (items[it] ?: com.planlock.app.api.ReadinessState.UNKNOWN) == com.planlock.app.api.ReadinessState.UNKNOWN
    }
    val attentionCount = offCount + unknownCount
    if (offCount > 0 || deferred) {
        return when {
            attentionCount > 0 && deferred ->
                ReminderReadinessSummary("待处理（$attentionCount 项 · 有延期）", false, "近期有提醒被系统推迟，且有 $attentionCount 项保障待处理或核对")
            attentionCount > 0 ->
                ReminderReadinessSummary(
                    "待处理（$attentionCount 项）",
                    false,
                    if (unknownCount > 0) "有 $offCount 项未开启、$unknownCount 项待系统核对，点按逐项处理"
                    else "有 $offCount 项提醒保障未开启，点按逐项处理",
                )
            else ->
                ReminderReadinessSummary("曾有延期", false, "近期有提醒被系统推迟，点按查看系统设置排查")
        }
    }
    if (unknownCount > 0) {
        return ReminderReadinessSummary("待确认（$unknownCount 项）", false, "有 $unknownCount 项需在系统设置中核对，点按查看细节")
    }
    return ReminderReadinessSummary("已就绪", true, "全屏提醒、实时通知与后台运行均已就绪，点按可查看细节")
}

private fun permissionMark(kind: PermissionKind): SettingsMark = when (kind) {
    PermissionKind.USAGE_STATS -> SettingsMark("用", com.planlock.design.InkHue.work)
    PermissionKind.ACCESSIBILITY -> SettingsMark("辅", com.planlock.design.InkHue.sleep)
    PermissionKind.DND -> SettingsMark("静", com.planlock.design.InkHue.sleep)
    PermissionKind.NOTIFICATIONS -> SettingsMark("铃", com.planlock.design.InkHue.amber)
    PermissionKind.LOCATION -> SettingsMark("位", com.planlock.design.InkHue.study)
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
