package com.oriva.feature.plan

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Today
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.oriva.app.api.ApiClient
import com.oriva.app.api.PlanTypeDefinition
import com.oriva.app.api.WeatherSnapshot
import com.oriva.app.api.orivaPreferences
import com.oriva.app.engine.ExecutionEngine
import com.oriva.app.engine.ExecutionFeedback
import com.oriva.app.engine.executionHaptic
import com.oriva.app.record.DayTimeline
import com.oriva.app.record.OccurrenceDate
import com.oriva.app.record.RecordStore
import com.oriva.app.record.ScheduleReminderScheduler
import com.oriva.app.record.TimelineEntry
import com.oriva.app.record.TimelineKind
import com.oriva.app.record.entity.JournalSnapshotEntity
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.app.record.entity.ScheduleSnapshotEntity
import com.oriva.app.security.BackupPasswordStore
import com.oriva.app.sync.AppSync
import com.oriva.design.DialArc
import com.oriva.design.InkFab
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.PageAtmosphere
import com.oriva.design.PluginSlotSection
import com.oriva.design.StatusRegion
import com.oriva.design.SundialDial
import com.oriva.design.SyncRefreshHost
import com.oriva.design.UIStatePanel
import com.oriva.design.UiState
import com.oriva.design.V2Tokens
import com.oriva.design.color
import com.oriva.design.inkReveal
import com.oriva.design.orivaAtmosphere
import com.oriva.design.rememberPermissionPresentation
import com.oriva.design.rememberPluginPermissionPrompt
import com.oriva.design.themed
import com.oriva.plugin.BoundPluginContribution
import com.oriva.plugin.PluginActionEvent
import com.oriva.plugin.PluginActionStatus
import com.oriva.plugin.PluginCapability
import com.oriva.plugin.PluginContribution
import com.oriva.plugin.PluginPlatform
import com.oriva.plugin.PluginRuntimeRegistry
import com.oriva.plugin.PluginSlots
import com.oriva.plugin.projectContributions
import com.oriva.plugin.visibleContributions
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun TodayScreen(
    onCreate: (Boolean) -> Unit,
    onOpenDetail: (Long) -> Unit,
    localHolder: TodayLocalStateHolder,
    localKey: TodayLocalKey,
    onAsk: () -> Unit = {},
    onOpenJournal: (Boolean) -> Unit = {},
    onCreatePlanDraft: (String) -> Unit = {},
    onOpenJournalEntry: (Long) -> Unit = { onOpenJournal(false) },
) {
    val context = LocalContext.current
    val api = remember { ApiClient.create() }
    val store = remember { RecordStore(context) }
    val reminderScheduler = remember { ScheduleReminderScheduler(context) }
    val actionGate = remember { PlanActionGate(store, api, BackupPasswordStore(context.orivaPreferences), context.orivaPreferences, sync = AppSync.get(context)) }
    val syncClient = remember { AppSync.get(context) }
    val syncState by syncClient.coordinator.state.collectAsState()
    val authState by com.oriva.app.api.TokenStore.state.collectAsState()
    val scope = rememberCoroutineScope()
    val clock = rememberPlanClock()
    val observedLocalKey = TodayLocalKey(
        userId = authState.localDataUserId,
        scope = authState.dataScope,
        dateKey = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(clock.time),
    )
    val currentLocalKey = if (observedLocalKey == localKey) localKey else observedLocalKey
    val localState by localHolder.state.collectAsState()
    val localRead = localState.read.takeIf { localState.key == currentLocalKey }
    val localData = localRead?.data
    val plans = localData?.plans.orEmpty()
    val schedules = localData?.schedules.orEmpty()
    val journals = localData?.journals.orEmpty()
    val loading = localData == null && localRead?.error == null
    val readError = localRead?.error
    val streak = localData?.streak ?: 0
    val unlocks = localData?.unlocks ?: 0
    var runningId by remember { mutableStateOf(ExecutionEngine.activePlanId()) }
    val weather = localData?.weather
    val weatherFromCache = weather != null
    var showWeatherInfo by remember { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf<PendingPlanAction?>(null) }
    val snackbar = remember { androidx.compose.material3.SnackbarHostState() }
    var showCreateActions by remember { mutableStateOf(false) }
    var showScheduleEditor by remember { mutableStateOf(false) }
    var savingSchedule by remember { mutableStateOf(false) }
    var editingSchedule by remember { mutableStateOf<ScheduleSnapshotEntity?>(null) }
    var selectedDate by rememberSaveable { mutableStateOf<String?>(null) }
    var timelineExpanded by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    var positionedDate by rememberSaveable { mutableStateOf<String?>(null) }
    val density = LocalDensity.current
    val loadedPlugins by PluginRuntimeRegistry.plugins.collectAsState()
    val contributionRevision by PluginRuntimeRegistry.contributionRevision.collectAsState()
    val grantedCapabilities = rememberPermissionPresentation().granted
    val permissionPrompt = rememberPluginPermissionPrompt()
    val todayContributions = remember(loadedPlugins, contributionRevision, grantedCapabilities) {
        visibleContributions(projectContributions(loadedPlugins, PluginSlots.TODAY_SECTION), grantedCapabilities)
    }
    var pluginBusy by remember { mutableStateOf(false) }
    var savingQuickJournal by remember { mutableStateOf(false) }

    PlanActionDialogHost(actionGate, pendingAction, onDismiss = { pendingAction = null })

    var handledSyncRevision by remember(localHolder, currentLocalKey) {
        mutableStateOf(
            syncState.revision.takeIf {
                localHolder.state.value.key == currentLocalKey &&
                    (localHolder.state.value.phase == TodayLocalPhase.READY ||
                        localHolder.state.value.phase == TodayLocalPhase.READING &&
                        localHolder.state.value.read?.data != null)
            },
        )
    }
    LaunchedEffect(syncState.revision, currentLocalKey) {
        if (handledSyncRevision != syncState.revision) {
            localHolder.refresh(currentLocalKey)
            handledSyncRevision = syncState.revision
        }
        while (true) {
            delay(30_000)
            localHolder.refresh(currentLocalKey)
        }
    }
    LaunchedEffect(currentLocalKey) {
        ExecutionFeedback.events.collect {
            runningId = ExecutionEngine.activePlanId()
        }
    }

    val nowMinutes = clock.get(Calendar.HOUR_OF_DAY) * 60 + clock.get(Calendar.MINUTE)
    val occurrenceDate = OccurrenceDate.from(clock)
    val active = plans.firstOrNull { it.id == runningId && PlanTime.isActive(it, nowMinutes, occurrenceDate) }
        ?: plans.firstOrNull { PlanTime.isActive(it, nowMinutes, occurrenceDate) }
    val todayKey = remember(clock) { SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(clock.timeInMillis)) }
    val selectedKey = selectedDate ?: todayKey
    val selectedNowMinutes = if (selectedKey == todayKey) nowMinutes else 0
    val timeline = remember(plans, schedules, selectedKey, selectedNowMinutes) { todayTimeline(selectedKey, plans, schedules, selectedNowMinutes) }
    val window = remember(timeline, selectedNowMinutes) { DayTimeline.window(timeline, selectedNowMinutes) }
    LaunchedEffect(loading, selectedKey, timelineExpanded) {
        if (timelineExpanded && !loading && positionedDate != selectedKey && timeline.isNotEmpty()) {
            val offset = with(density) { ((nowMinutes - window.startMin) / 60f * 56f).dp.roundToPx() }
            listState.scrollToItem(4, if (selectedKey == todayKey) offset.coerceAtLeast(0) else 0)
            positionedDate = selectedKey
        }
    }

    if (showCreateActions) CreateActionSheet(
        onDismiss = { showCreateActions = false },
        onPlan = { showCreateActions = false; onCreate(plans.isEmpty()) },
        onSchedule = { showCreateActions = false; editingSchedule = null; showScheduleEditor = true },
        onJournal = { showCreateActions = false; onOpenJournal(true) },
    )
    if (showScheduleEditor) ScheduleEditorSheet(
        current = editingSchedule,
        plans = plans,
        onDismiss = { showScheduleEditor = false },
        saving = savingSchedule,
        onSave = { request ->
            if (!savingSchedule) {
                savingSchedule = true
                scope.launch {
                    try {
                        saveSchedule(store, reminderScheduler, syncClient, request, editingSchedule)
                        showScheduleEditor = false
                    } finally {
                        savingSchedule = false
                    }
                }
            }
        },
        onDelete = editingSchedule?.let { old -> {
            scope.launch {
                deleteSchedule(store, reminderScheduler, syncClient, old)
                showScheduleEditor = false
            }
        } },
    )
    if (showWeatherInfo) weather?.let { snapshot ->
        WeatherInfoDialog(snapshot = snapshot, fromCache = weatherFromCache, onDismiss = { showWeatherInfo = false })
    }

    Scaffold(
        modifier = Modifier.orivaAtmosphere(PageAtmosphere.TODAY),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        snackbarHost = { com.oriva.design.InkSnackbarHost(snackbar) },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        floatingActionButton = { if (!loading && !WindowInsets.isImeVisible) InkFab({ showCreateActions = true }, "新建安排") },
    ) { padding ->
        SyncRefreshHost(syncState.running, readError ?: syncState.error, { localHolder.refresh(currentLocalKey); syncClient.coordinator.refresh() },
            Modifier.fillMaxSize().padding(padding),
            loginRequired = syncState.loginRequired,
            // Coordinated failures share identity across pages; local reads keep their own suffix.
            errorEventKey = "${com.oriva.app.api.TokenStore.userId}:${syncState.attempts}" +
                readError?.let { ":today-read:$it" }.orEmpty()
        ) { syncStatus ->
            if (loading) {
                UIStatePanel(UiState.LOADING)
                Box(Modifier.align(Alignment.TopEnd).padding(end = 24.dp, top = 26.dp)) { syncStatus() }
            } else {
                TodayOverviewContent(
                    syncStatus = syncStatus,
                    listState = listState,
                    model = TodayOverviewModel(
                        clock = clock,
                        plans = plans,
                        schedules = schedules,
                        streak = streak,
                        unlocks = unlocks,
                        weather = weather,
                        weatherFromCache = weatherFromCache,
                        active = active,
                        todayKey = todayKey,
                        selectedKey = selectedKey,
                        nowMinutes = nowMinutes,
                        selectedNowMinutes = selectedNowMinutes,
                        timeline = timeline,
                        timelineExpanded = timelineExpanded,
                        journals = journals,
                        customTypes = localData?.customTypes.orEmpty(),
                        pluginContributions = todayContributions,
                        grantedCapabilities = grantedCapabilities,
                        pluginActionsEnabled = !pluginBusy,
                        savingQuickJournal = savingQuickJournal,
                        activeScope = currentLocalKey.scope,
                    ),
                    actions = TodayOverviewActions(
                        onWeatherInfo = { showWeatherInfo = true },
                        onSelectDate = { key ->
                            selectedDate = key.takeUnless { it == todayKey }
                            timelineExpanded = false
                            positionedDate = null
                        },
                        onBackToday = { selectedDate = null; timelineExpanded = false; positionedDate = null },
                        onPause = { plan ->
                            scope.launch {
                                requestOrRunPlanAction(
                                    actionGate,
                                    plan,
                                    ProtectedPlanAction.PAUSE,
                                    onPrompt = { pendingAction = it },
                                    onCompleted = { warning ->
                                        executionHaptic(context)
                                        scope.launch { snackbar.showSnackbar(warning ?: "已结束本次计划") }
                                    },
                                )
                            }
                        },
                        onExpand = { timelineExpanded = true; positionedDate = null },
                        onCollapse = { timelineExpanded = false },
                        onOpenPlan = onOpenDetail,
                        onOpenSchedule = { id ->
                            editingSchedule = schedules.firstOrNull { it.id == id }
                            showScheduleEditor = true
                        },
                        onAsk = onAsk,
                        onOpenJournalHistory = { onOpenJournal(false) },
                        onOpenJournalEntry = onOpenJournalEntry,
                        onSaveJournalNote = { mood, content, onSaved ->
                            if (!savingQuickJournal) {
                                val targetDate = selectedKey
                                val targetScope = currentLocalKey.scope
                                savingQuickJournal = true
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            syncClient.withLocalMutation {
                                                check(com.oriva.app.api.TokenStore.state.value.dataScope == targetScope) { "scope_changed" }
                                                store.forScope(targetScope).saveJournalChange(
                                                    entryDate = targetDate,
                                                    mood = mood,
                                                    tags = emptyList(),
                                                    content = content,
                                                    id = null,
                                                    expectedScope = targetScope,
                                                )
                                            }
                                        }
                                        syncClient.localChangesCommitted()
                                        localHolder.refresh(currentLocalKey)
                                        onSaved()
                                        scope.launch { syncClient.syncMutationNow() }
                                        snackbar.showSnackbar("已记下今日记录")
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        snackbar.showSnackbar("保存失败，请重试")
                                    } finally {
                                        savingQuickJournal = false
                                    }
                                }
                            }
                        },
                        onPluginEvent = { bound, event ->
                            if (!pluginBusy) {
                                pluginBusy = true
                                scope.launch {
                                    try {
                                        val result = PluginRuntimeRegistry.dispatchAction(bound.pluginId, event)
                                        result.draftPlan?.let { draft -> onCreatePlanDraft(draft.title) }
                                        result.message?.takeIf { it.isNotBlank() }?.let { msg ->
                                            snackbar.showSnackbar(msg)
                                        } ?: if (result.status == PluginActionStatus.FAILED_OPEN) {
                                            snackbar.showSnackbar("操作未完成，请稍后重试")
                                        } else Unit
                                    } finally {
                                        pluginBusy = false
                                    }
                                }
                            }
                        },
                        onPluginRequest = { bound, req ->
                            PluginPlatform.get(context).snapshot().installed
                                .firstOrNull { it.manifest.id == bound.pluginId }
                                ?.let { permissionPrompt.request(it.manifest, req) }
                        },
                    ),
                )
            }
        }
    }
}

/**
 * 今日页的入场时钟键（v4.6）：首帧（开屏下）与完整今日页共用，日晷「转圈」与各块落笔只播一次、换树不重播不闪。
 */
internal const val TODAY_INTRO = "today"

/** Cheap display-only projection used under the final splash fade. */
@Composable
fun TodayFirstFrame(read: TodayLocalRead, modifier: Modifier = Modifier) {
    val commitLogged = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    SideEffect {
        if (commitLogged.compareAndSet(false, true)) {
            android.util.Log.i("OrivaSplash", "first-frame-commit event=composition-commit presented=false")
        }
    }
    Scaffold(
        modifier = modifier.orivaAtmosphere(PageAtmosphere.TODAY),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        val data = read.data
        if (data == null) {
            UIStatePanel(
                state = UiState.ERROR,
                message = read.error ?: "本机数据读取失败，请重试",
                modifier = Modifier.fillMaxSize().padding(padding),
            )
        } else {
            val clock = rememberPlanClock()
            val nowMinutes = clock.get(Calendar.HOUR_OF_DAY) * 60 + clock.get(Calendar.MINUTE)
            val occurrenceDate = OccurrenceDate.from(clock)
            val runningId = ExecutionEngine.activePlanId()
            val active = data.plans.firstOrNull { it.id == runningId && PlanTime.isActive(it, nowMinutes, occurrenceDate) }
                ?: data.plans.firstOrNull { PlanTime.isActive(it, nowMinutes, occurrenceDate) }
            val todayKey = remember(clock) { SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(clock.timeInMillis)) }
            val timeline = remember(data, todayKey, nowMinutes) {
                todayTimeline(todayKey, data.plans, data.schedules, nowMinutes)
            }
            Box(Modifier.fillMaxSize().padding(padding)) {
                TodayOverviewContent(
                    listState = rememberLazyListState(),
                    model = TodayOverviewModel(
                        clock = clock,
                        plans = data.plans,
                        schedules = data.schedules,
                        streak = data.streak,
                        unlocks = data.unlocks,
                        weather = data.weather,
                        weatherFromCache = data.weather != null,
                        active = active,
                        todayKey = todayKey,
                        selectedKey = todayKey,
                        nowMinutes = nowMinutes,
                        selectedNowMinutes = nowMinutes,
                        timeline = timeline,
                        timelineExpanded = false,
                        customTypes = data.customTypes,
                    ),
                    actions = TodayOverviewActions.EMPTY,
                )
            }
        }
    }
}

private data class TodayOverviewModel(
    val clock: Calendar,
    val plans: List<PlanSnapshotEntity>,
    val schedules: List<ScheduleSnapshotEntity>,
    val streak: Int,
    val unlocks: Int,
    val weather: WeatherSnapshot?,
    val weatherFromCache: Boolean,
    val active: PlanSnapshotEntity?,
    val todayKey: String,
    val selectedKey: String,
    val nowMinutes: Int,
    val selectedNowMinutes: Int,
    val timeline: List<TimelineEntry>,
    val timelineExpanded: Boolean,
    val journals: List<JournalSnapshotEntity> = emptyList(),
    val customTypes: List<PlanTypeDefinition> = emptyList(),
    val pluginContributions: List<BoundPluginContribution> = emptyList(),
    val grantedCapabilities: Set<PluginCapability> = emptySet(),
    val pluginActionsEnabled: Boolean = true,
    val savingQuickJournal: Boolean = false,
    val activeScope: String = "",
)

private data class TodayOverviewActions(
    val onWeatherInfo: () -> Unit,
    val onSelectDate: (String) -> Unit,
    val onBackToday: () -> Unit,
    val onPause: (PlanSnapshotEntity) -> Unit,
    val onExpand: () -> Unit,
    val onCollapse: () -> Unit,
    val onOpenPlan: (Long) -> Unit,
    val onOpenSchedule: (Long) -> Unit,
    val onAsk: () -> Unit = {},
    val onOpenJournalHistory: () -> Unit = {},
    val onOpenJournalEntry: (Long) -> Unit = {},
    val onSaveJournalNote: (mood: String?, content: String, onSuccess: () -> Unit) -> Unit = { _, _, _ -> },
    val onPluginEvent: (BoundPluginContribution, PluginActionEvent) -> Unit = { _, _ -> },
    val onPluginRequest: (BoundPluginContribution, PluginContribution.CapabilityRequest) -> Unit = { _, _ -> },
) {
    companion object {
        val EMPTY = TodayOverviewActions({}, {}, {}, {}, {}, {}, {}, {})
    }
}

@Composable
private fun TodayOverviewContent(
    listState: androidx.compose.foundation.lazy.LazyListState,
    model: TodayOverviewModel,
    actions: TodayOverviewActions,
    syncStatus: @Composable () -> Unit = { StatusRegion {} },
) {
    val isToday = model.selectedKey == model.todayKey
    val entries = model.timeline
    val listEntries = remember(entries) { todayListEntries(entries) }
    val rowEntries = remember(listEntries, model.active?.id) { todayTimelineRows(listEntries, model.active?.id) }
    val typeOf: (TimelineEntry) -> String? = { e ->
        if (e.kind == TimelineKind.PLAN) model.plans.firstOrNull { it.id == e.id }?.type else null
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(start = 22.dp, end = 22.dp, top = 20.dp, bottom = 96.dp),
    ) {
        item {
            TodayHeader(model.clock, model.weather, actions.onWeatherInfo, syncStatus)
        }
        item {
            AssistantBrief(listEntries, isToday, actions.onAsk)
        }
        item {
            // 日晷：今日页的主角。弧段按类别着色，进行中为朱色加粗。
            // 表盘是一块整体图形：直径随可用宽度收缩（上限 280dp），盘内文字随盘缩放、不随系统字号放大，
            // 避免窄屏 / 大字体下中心时间撞上刻度数字。
            androidx.compose.foundation.layout.BoxWithConstraints(
                Modifier.fillMaxWidth().padding(top = 10.dp).inkReveal(1, introKey = TODAY_INTRO, introLeadMs = com.oriva.design.TODAY_INTRO_LEAD_MS), contentAlignment = Alignment.Center,
            ) {
                val dial = minOf(280.dp, maxWidth)
                val k = dial / 280.dp
                val px = LocalDensity.current
                fun dialSp(v: Float) = with(px) { (v.dp * k).toSp() }
                // BUG-102：全天日程不画 24 小时弧段，只在内圈画一道细环
                val layers = todayDialLayers(entries)
                SundialDial(
                    introKey = TODAY_INTRO, introLeadMs = com.oriva.design.TODAY_INTRO_LEAD_MS,
                    arcs = layers.arcs.map { entry ->
                        DialArc(entry.startMin.coerceAtLeast(0), entry.endMin.coerceAtMost(1440), entryHue(entry, typeOf(entry), model.customTypes).color(),
                            emphasized = entry.isRunningNow)
                    },
                    allDayRing = layers.allDayRing?.let { entryHue(it, typeOf(it), model.customTypes).color() },
                    nowMinute = if (isToday) model.nowMinutes else model.selectedNowMinutes,
                    modifier = Modifier.size(dial),
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (isToday) {
                            // 十二时辰：给数字时间配一个有温度的名字
                            Text(com.oriva.design.shichenLabel(model.nowMinutes),
                                style = MaterialTheme.typography.labelMedium.copy(fontSize = dialSp(12f), lineHeight = dialSp(16f), letterSpacing = dialSp(3f)),
                                color = InkTone.vermilion)
                            Text("%02d:%02d".format(Locale.US, model.nowMinutes / 60, model.nowMinutes % 60),
                                style = V2Tokens.numeralLarge.themed().copy(fontSize = dialSp(46f), lineHeight = dialSp(50f)), color = InkTone.text)
                        } else {
                            Text(model.selectedKey.takeLast(5).replace('-', '.'),
                                style = V2Tokens.numeralLarge.themed().copy(fontSize = dialSp(38f), lineHeight = dialSp(44f)), color = InkTone.text)
                        }
                        // v4.3（审查 U7g）：没有安排时盘内直接说一句，而不是只留空盘
                        Text(if (listEntries.isNotEmpty()) "${listEntries.size} 项安排" else if (isToday) "今日无事" else "这天无事",
                            style = InkText.caption.copy(fontSize = dialSp(12f), lineHeight = dialSp(16f)), color = InkTone.soft)
                    }
                }
            }
        }
        item {
            WeekIndicator(model.todayKey, model.selectedKey, model.plans, model.schedules, model.nowMinutes, actions.onSelectDate)
        }
        item {
            Column {
                if (!isToday) {
                    // v4.3（审查 U7d）：图标 + 文字，不再用「←」字符当图标
                    TextButton(onClick = actions.onBackToday, modifier = Modifier.heightIn(min = 48.dp),
                        contentPadding = PaddingValues(start = 0.dp, end = 12.dp)) {
                        Icon(androidx.compose.material.icons.Icons.Filled.Today, null, tint = InkTone.vermilion, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("回到今天", color = InkTone.vermilion, style = MaterialTheme.typography.labelLarge)
                    }
                }
                model.active?.let { plan ->
                    NowStrip(
                        plan = plan,
                        nowMinutes = model.nowMinutes,
                        onOpen = { actions.onOpenPlan(plan.id) },
                        onPause = { actions.onPause(plan) },
                    )
                }
            }
        }
        if (rowEntries.isNotEmpty()) {
            item { Spacer(Modifier.height(12.dp)) }
            itemsIndexed(rowEntries, key = { _, entry -> "entry-${entry.kind}-${entry.id}-${entry.startMin}" }) { index, entry ->
                TimelineRow(entry, entryHue(entry, typeOf(entry), model.customTypes), todayRowKind(entry, typeOf(entry), model.customTypes), Modifier.inkReveal(3 + index, introKey = TODAY_INTRO, introLeadMs = com.oriva.design.TODAY_INTRO_LEAD_MS)) {
                    if (entry.kind == TimelineKind.PLAN) actions.onOpenPlan(entry.id) else actions.onOpenSchedule(entry.id)
                }
            }
        }
        val statItems = todayStatsSummaryItems(model.streak, model.unlocks)
        if (statItems.isNotEmpty()) {
            item(key = "today-stats-strip") {
                TodayStatsStrip(statItems, Modifier.padding(top = 24.dp))
            }
        }
        item(key = "today-journal-entry") {
            TodayJournalNoteSection(
                journals = model.journals,
                activeScope = model.activeScope,
                selectedDate = model.selectedKey,
                todayKey = model.todayKey,
                saving = model.savingQuickJournal,
                onSaveQuickEntry = actions.onSaveJournalNote,
                modifier = Modifier.padding(top = 24.dp),
                onOpenHistory = actions.onOpenJournalHistory,
                onEditEntry = actions.onOpenJournalEntry,
            )
        }
        if (model.pluginContributions.isNotEmpty()) {
            item(key = "today-plugin-section") {
                PluginSlotSection(
                    items = model.pluginContributions,
                    granted = model.grantedCapabilities,
                    onEvent = actions.onPluginEvent,
                    onRequest = actions.onPluginRequest,
                    actionsEnabled = model.pluginActionsEnabled,
                    modifier = Modifier.padding(top = 24.dp),
                )
            }
        }
    }
}
