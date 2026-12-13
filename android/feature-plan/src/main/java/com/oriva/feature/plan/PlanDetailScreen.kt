package com.oriva.feature.plan

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.oriva.app.security.grantedPluginPermissions
import com.oriva.app.security.requestPluginPermission
import com.oriva.design.DestructiveButton
import com.oriva.design.PluginContributionContent
import com.oriva.design.rememberPluginPermissionPrompt
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import com.oriva.plugin.PluginRuntimeRegistry
import com.oriva.plugin.PluginSlots
import com.oriva.plugin.PluginActionEvent
import com.oriva.plugin.PluginActionStatus
import com.oriva.plugin.PluginContribution
import com.oriva.plugin.BoundPluginContribution
import com.oriva.plugin.ContributionActionInput
import com.oriva.design.AppOption
import com.oriva.design.AppPickerSheet
import com.oriva.app.engine.AppPackageResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.oriva.plugin.projectContributions
import com.oriva.plugin.visibleContributions
import com.oriva.design.rememberPermissionPresentation
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.heightIn
import com.oriva.design.InkLedger
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.PageAtmosphere
import com.oriva.design.orivaAtmosphere
import com.oriva.app.api.ApiClient
import com.oriva.app.api.PlanTypeDefinition
import com.oriva.app.api.PlanTypes
import com.oriva.app.api.orivaPreferences
import com.oriva.app.engine.executionHaptic
import com.oriva.app.record.RecordStore
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.app.record.entity.ScheduleSnapshotEntity
import com.oriva.app.record.entity.StrategySnapshotEntity
import com.oriva.design.ExecutionStatusCard
import com.oriva.design.PlanCard
import com.oriva.design.OrivaColors
import com.oriva.design.PlanVisualState
import com.oriva.design.UIStatePanel
import com.oriva.design.UiState
import kotlinx.coroutines.launch
import java.util.Calendar
import com.oriva.app.record.PlanOccurrence
import com.oriva.app.record.OccurrenceDate

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlanDetailScreen(planId: Long, onEdit: () -> Unit = {}, onBack: () -> Unit = {}) {
    val context = LocalContext.current
    val reminderAccess = com.oriva.design.rememberCapabilityPermissionGate()
    val reminderCapabilities by reminderAccess.access.state.collectAsState()
    val store = remember { RecordStore(context) }
    val clock = rememberPlanClock()
    val authState by com.oriva.app.api.TokenStore.state.collectAsState()
    val localRevision by store.localRevision.collectAsState()
    val actionGate = remember { PlanActionGate(store, sync = com.oriva.app.sync.AppSync.get(context)) }
    val scope = rememberCoroutineScope()
    var plan by remember { mutableStateOf<PlanSnapshotEntity?>(null) }
    var resolvedPlanId by remember(planId, authState.dataScope) { mutableStateOf(planId) }
    var activeRouteKey by remember { mutableStateOf(planId to authState.dataScope) }
    var strategy by remember { mutableStateOf<StrategySnapshotEntity?>(null) }
    var executionHistory by remember { mutableStateOf<List<com.oriva.app.record.entity.ExecutionHistoryEntity>>(emptyList()) }
    var customTypes by remember { mutableStateOf<List<PlanTypeDefinition>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var deleteTarget by remember { mutableStateOf<Pair<PlanSnapshotEntity, List<ScheduleSnapshotEntity>>?>(null) }
    var pendingAction by remember { mutableStateOf<PendingPlanAction?>(null) }
    val loadedPlugins by PluginRuntimeRegistry.plugins.collectAsState()
    val granted = rememberPermissionPresentation().granted
    val contributions = visibleContributions(projectContributions(loadedPlugins, PluginSlots.PLAN_DETAIL_PROTECTION), granted)
    var actionRunning by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    var actionExplanation by remember { mutableStateOf<String?>(null) }
    actionExplanation?.let { text -> AlertDialog(onDismissRequest = { actionExplanation = null },
        title = { Text("插件说明") }, text = { Text(text) },
        confirmButton = { TextButton(onClick = { actionExplanation = null }) { Text("关闭") } }) }
    val permissionPrompt = rememberPluginPermissionPrompt()
    var applicationAction by remember { mutableStateOf<Pair<BoundPluginContribution, PluginContribution.ActionRow>?>(null) }
    var actionApps by remember { mutableStateOf<List<AppOption>>(emptyList()) }


    fun isCurrentPlanIdentity(candidateId: Long?, candidateScope: String?): Boolean =
        matchesPlanDetailIdentity(candidateId, candidateScope, planId, resolvedPlanId, authState.dataScope)

    if (isCurrentPlanIdentity(plan?.id, plan?.scope)) {
        PlanActionDialogHost(actionGate, pendingAction, onDismiss = { pendingAction = null })
    }

    suspend fun refresh(preResolvedId: Long? = null) {
        val owned = store.forScope(authState.dataScope)
        val canonicalId = preResolvedId ?: owned.resolvePlanId(planId)
        val (fromDate, throughDate) = executionHistoryDates(clock)
        val loadedPlan = owned.plan(canonicalId)
        val loadedStrategy = owned.strategy(canonicalId)
        val loadedHistory = owned.executionHistoryForDates(fromDate, throughDate)
        val loadedTypes = owned.planTypes()
        resolvedPlanId = canonicalId
        plan = loadedPlan
        strategy = loadedStrategy
        executionHistory = loadedHistory
        customTypes = loadedTypes
        loading = false
    }

    fun runContribution(bound: BoundPluginContribution, action: PluginContribution.ActionRow, app: AppOption? = null) {
        if (actionRunning) return
        actionRunning = true
        scope.launch {
            val message = try {
                val targetId = resolvedPlanId
                val currentPlan = store.forScope(authState.dataScope).plan(targetId)
                val until = currentPlan?.let { PlanTime.activeUntilMillis(it, Calendar.getInstance()) } ?: 0
                val result = PluginRuntimeRegistry.dispatchAction(bound.pluginId,
                    PluginActionEvent(currentPlan?.id ?: targetId, action.actionId, app?.id, app?.name, until))
                result.message ?: when (result.status) {
                    PluginActionStatus.EXECUTED -> "操作已完成"
                    PluginActionStatus.UNAVAILABLE -> "此动作当前不可用"
                    PluginActionStatus.FAILED_OPEN -> "此动作执行失败，计划继续执行"
                }
            } finally { actionRunning = false }
            if ('\n' in message || message.length > 120) actionExplanation = message
            else snackbar.showSnackbar(message)
        }
    }

    LaunchedEffect(applicationAction) {
        if (applicationAction != null) actionApps = withContext(Dispatchers.IO) {
            AppPackageResolver(context).installedApps().map { AppOption(it.packageName, it.name, it.category) }
        }
    }
    LaunchedEffect(loadedPlugins) {
        applicationAction?.let { pending ->
            if (loadedPlugins.none { it.manifest.id == pending.first.pluginId && pending.second in it.manifest.contributions })
                applicationAction = null
        }
    }
    applicationAction?.let { pending ->
        AppPickerSheet(title = pending.second.label, apps = actionApps, selectedIds = emptySet(),
            onToggle = { app -> applicationAction = null; runContribution(pending.first, pending.second, app) },
            onQuickAdd = {}, onDismiss = { applicationAction = null }, singleSelection = true)
    }

    fun requestAction(value: PlanSnapshotEntity, action: ProtectedPlanAction, after: () -> Unit = {}) {
        scope.launch {
            requestOrRunPlanAction(
                actionGate, value, action,
                onPrompt = {
                    if (isCurrentPlanIdentity(value.id, value.scope) && isCurrentPlanIdentity(plan?.id, plan?.scope)) {
                        pendingAction = it
                    }
                },
                onCompleted = {
                    executionHaptic(context)
                    after()
                    scope.launch { refresh() }
                },
            )
        }
    }

    LaunchedEffect(planId, authState.dataScope, localRevision, executionHistoryDates(clock)) {
        val nextRouteKey = planId to authState.dataScope
        val canonicalId = store.forScope(authState.dataScope).resolvePlanId(planId)
        val mustReset = shouldResetPlanDetailState(
            previousRouteKey = activeRouteKey,
            nextRouteKey = nextRouteKey,
            loadedPlanId = plan?.id,
            loadedPlanScope = plan?.scope,
            resolvedPlanId = canonicalId,
        )
        activeRouteKey = nextRouteKey
        resolvedPlanId = canonicalId
        if (mustReset) {
            plan = null; strategy = null; executionHistory = emptyList(); loading = true
            deleteTarget = null
            pendingAction = null
        }
        refresh(canonicalId)
    }

    deleteTarget?.takeIf { (targetPlan, _) ->
        isCurrentPlanIdentity(targetPlan.id, targetPlan.scope)
    }?.let { (targetPlan, linkedSchedules) ->
        val deleteMessage = buildPlanDeleteConfirmMessage(linkedSchedules)
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("确认删除计划？") },
            text = { Text(deleteMessage) },
            confirmButton = {
                DestructiveButton("删除", onClick = {
                    deleteTarget = null
                    if (isCurrentPlanIdentity(targetPlan.id, targetPlan.scope)) {
                        val effectivePlan = plan?.takeIf { isCurrentPlanIdentity(it.id, it.scope) } ?: targetPlan
                        requestAction(effectivePlan, ProtectedPlanAction.DELETE, onBack)
                    }
                })
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } }
        )
    }

    Scaffold(
        modifier = Modifier.orivaAtmosphere(PageAtmosphere.QUIET),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        snackbarHost = { com.oriva.design.InkSnackbarHost(snackbar) },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
        TopAppBar(
            colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
            title = { Text("计划详情", style = MaterialTheme.typography.titleLarge) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") } },
            actions = { IconButton(onClick = onEdit) { Icon(Icons.Filled.Edit, "编辑") } },
            windowInsets = WindowInsets(0, 0, 0, 0),
        )
    }) { padding ->
        when {
            loading -> UIStatePanel(UiState.LOADING, modifier = Modifier.padding(padding))
            plan == null -> UIStatePanel(UiState.ERROR, "计划不存在或已删除", onBack, Modifier.padding(padding))
            else -> {
                val value = plan!!
                val now = clock.get(Calendar.HOUR_OF_DAY) * 60 + clock.get(Calendar.MINUTE)
                // A record can arrive between minute ticks; compare its timestamp to actual now.
                val currentState = value.visualState(Calendar.getInstance(), executionHistory)
                val active = currentState == PlanVisualState.EXECUTING
                LazyColumn(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item {
                        if (active) {
                            val remaining = PlanTime.remainingMinutes(value, now)
                            ExecutionStatusCard(
                                planName = value.name,
                                remainingText = "剩余 %02d:%02d".format(remaining / 60, remaining % 60),
                                endsAtText = "${PlanTime.format(value.endTime)} 结束 · 已完成 ${(PlanTime.progress(value, now) * 100).toInt()}%",
                                progress = PlanTime.progress(value, now),
                                paused = value.status != 1,
                                onTogglePause = { requestAction(value, ProtectedPlanAction.PAUSE) },
                                sharedKey = "plan-${value.id}"
                            )
                        } else {
                            Column {
                            PlanCard(value.toCardData(currentState, customTypes), onClick = onEdit, sharedKey = "plan-${value.id}")
                            // §7.9（v4.6）：今天这一次已完成 / 已结束时，卡片下补一行下一次时间；没有下一次则不显示
                            if (currentState == PlanVisualState.TODAY_DONE || currentState == PlanVisualState.TODAY_ENDED) {
                                nextOccurrenceLabel(nextRepeatOccurrence(value, clock), clock)?.let { next ->
                                    Text(next, Modifier.padding(start = 4.dp, top = 6.dp),
                                        style = com.oriva.design.InkText.caption, color = com.oriva.design.InkTone.soft)
                                }
                            }
                            }
                        }
                    }
                    item { DetailSection("基本信息", latin = "PROFILE", rows =  listOf("类型" to PlanTypes.label(value.type, customTypes), "重复" to repeatLabel(value.repeatRule), "提醒" to (value.remindAdvanceMin?.let {
                        "提前 $it 分钟" + when {
                            reminderCapabilities[com.oriva.app.security.Capability.NOTIFICATIONS] != true -> " · 通知未授权"
                            reminderCapabilities[com.oriva.app.security.Capability.EXACT_ALARM] != true -> " · 提醒可能延迟"
                            else -> ""
                        }
                    } ?: "未设置"), "跨天" to if ((PlanTime.minutesOfDay(value.endTime) ?: 0) <= (PlanTime.minutesOfDay(value.startTime) ?: 0)) "是" else "否")) }
                    item { StrategySection(strategy) }
                    if (contributions.isNotEmpty()) item {
                        PluginContributionContent(contributions, granted,
                            onAction = { bound, action ->
                                if (action.input == ContributionActionInput.APPLICATION_SINGLE) {
                                    val currentPlan = plan?.takeIf { isCurrentPlanIdentity(it.id, it.scope) }
                                    val until = currentPlan?.let { PlanTime.activeUntilMillis(it, Calendar.getInstance()) } ?: 0L
                                    if (until == 0L) {
                                        scope.launch { snackbar.showSnackbar("当前计划未在执行，此操作仅在执行期间可用") }
                                    } else {
                                        applicationAction = bound to action
                                    }
                                } else {
                                    runContribution(bound, action)
                                }
                            },
                            onRequest = { bound, request ->
                                PluginRuntimeRegistry.plugins.value.firstOrNull { it.manifest.id == bound.pluginId }
                                    ?.let { permissionPrompt.request(it.manifest, request) }
                            },
                            actionsEnabled = !actionRunning,
                        )
                        if (actionRunning) Text("正在执行操作…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    item {
                        Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 24.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (PlanOccurrence.canToggleExecution(value, now, OccurrenceDate.from(clock))) {
                                androidx.compose.material3.Button(onClick = { requestAction(value, ProtectedPlanAction.PAUSE) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                    // BUG-121（v4.6，codex 10-20 同意只改呈现）：进行中 = 提前结束本次；启用但不在执行时段 = 暂停整个计划；停用 = 恢复
                                    Text(when {
                                        value.status != 1 -> "恢复"
                                        value.visualState(clock) == PlanVisualState.EXECUTING -> "提前结束"
                                        else -> "暂停计划"
                                    })
                                }
                            }
                            androidx.compose.material3.OutlinedButton(
                                onClick = {
                                    val snapshot = value
                                    scope.launch {
                                        val linked = runCatching {
                                            store.forScope(snapshot.scope).activeSchedulesLinkedToPlan(snapshot.id)
                                        }.getOrDefault(emptyList())
                                        if (isCurrentPlanIdentity(snapshot.id, snapshot.scope) &&
                                            isCurrentPlanIdentity(plan?.id, plan?.scope)
                                        ) {
                                            val latestPlan = plan?.takeIf { isCurrentPlanIdentity(it.id, it.scope) } ?: snapshot
                                            deleteTarget = latestPlan to linked
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = .5f))) {
                                Icon(Icons.Filled.Delete, null, tint = MaterialTheme.colorScheme.error); Text(" 删除", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StrategySection(strategy: StrategySnapshotEntity?) {
    val capabilityGate = com.oriva.design.rememberCapabilityPermissionGate()
    val capabilities by capabilityGate.access.state.collectAsState()
    val whitelist = parseAppReferences(strategy?.whitelistApps)
    InkLedger(
        title = "执行范围",
        latin = "SCOPE",
        rows = listOf(
            "免打扰" to com.oriva.app.security.capabilityEffectText(strategy?.autoDnd, capabilities[com.oriva.app.security.Capability.DND] == true),
            "通知静默" to com.oriva.app.security.capabilityEffectText(strategy?.notifySilence, capabilities[com.oriva.app.security.Capability.NOTIFICATION_SILENCE] == true),
            "不计入分心" to if (whitelist.isEmpty()) "未选择" else whitelist.joinToString("、") { it.name },
        ),
        footer = {
            Text("知序本身不计入分心", Modifier.fillMaxWidth().padding(bottom = 4.dp),
                style = com.oriva.design.InkText.caption, color = com.oriva.design.InkTone.soft,
                textAlign = androidx.compose.ui.text.style.TextAlign.End)
        },
    )
}

@Composable
private fun DetailSection(title: String, latin: String, rows: List<Pair<String, String>>) {
    InkLedger(title = title, rows = rows, latin = latin)
}

internal data class AppReference(val id: String, val name: String)

internal fun parseAppReferences(raw: String?): List<AppReference> {
    if (raw.isNullOrBlank()) return emptyList()
    // Android ICU requires the closing brace to be escaped as well.
    val jsonEntries = Regex("\\{[^}]*\\}").findAll(raw).mapNotNull { entry ->
        val name = Regex("\\\"name\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"").find(entry.value)?.groupValues?.get(1)
        val packageName = Regex("\\\"packageName\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"").find(entry.value)?.groupValues?.get(1)
        name?.let { AppReference(packageName ?: it, it) }
    }.toList()
    if (jsonEntries.isNotEmpty()) return jsonEntries
    return raw.trim('[', ']').split(',').map { it.trim().trim('"') }.filter { it.isNotEmpty() }.map { AppReference(it, it) }
}

internal fun parseAppNames(raw: String?): List<String> = parseAppReferences(raw).map { it.name }

internal fun buildPlanDeleteConfirmMessage(
    linkedSchedules: List<com.oriva.app.record.entity.ScheduleSnapshotEntity>,
): String {
    val base = "计划将移入回收站，30 天内可以恢复。执行记录仍会保留。"
    if (linkedSchedules.isEmpty()) return base
    val titles = linkedSchedules.take(3).joinToString("、") { schedule ->
        schedule.title.ifBlank { "未命名日程" }
    }
    val suffix = if (linkedSchedules.size > 3) " 等" else ""
    return "注意：仍有 ${linkedSchedules.size} 个日程关联此计划（$titles$suffix），移入回收站后这些日程将提示原计划已删除。确认继续删除吗？\n\n$base"
}

internal fun matchesPlanDetailIdentity(
    candidateId: Long?,
    candidateScope: String?,
    routePlanId: Long,
    resolvedPlanId: Long,
    currentScope: String,
): Boolean = candidateId != null &&
    candidateScope == currentScope &&
    (candidateId == routePlanId || candidateId == resolvedPlanId)

internal fun shouldResetPlanDetailState(
    previousRouteKey: Pair<Long, String>,
    nextRouteKey: Pair<Long, String>,
    loadedPlanId: Long?,
    loadedPlanScope: String?,
    resolvedPlanId: Long,
): Boolean {
    if (previousRouteKey != nextRouteKey) return true
    if (loadedPlanId == null) return false
    return !matchesPlanDetailIdentity(
        candidateId = loadedPlanId,
        candidateScope = loadedPlanScope,
        routePlanId = nextRouteKey.first,
        resolvedPlanId = resolvedPlanId,
        currentScope = nextRouteKey.second,
    )
}


