package com.oriva.feature.plan

import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.widthIn
import com.oriva.design.DialArc
import com.oriva.design.AssistantMark
import com.oriva.design.AssistantIdentity
import com.oriva.design.InkFab
import com.oriva.design.inkTint
import com.oriva.design.tint
import com.oriva.design.color
import com.oriva.design.forColorKey
import com.oriva.design.InkHue
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.filled.Today
import com.oriva.design.LocalReducedMotion
import com.oriva.design.InkRoundAction
import com.oriva.design.DayRibbon
import com.oriva.design.EnsoMark
import com.oriva.design.Ink
import com.oriva.design.InkMasthead
import com.oriva.design.InkPulseDot
import com.oriva.design.InkRing
import com.oriva.design.InkRule
import com.oriva.design.InkSeal
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.themed
import com.oriva.design.LocalDarkTheme
import com.oriva.design.SundialDial
import com.oriva.design.inkReveal
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import com.oriva.app.api.ApiClient
import com.oriva.app.api.PlanTypeDefinition
import com.oriva.app.api.PlanTypes
import com.oriva.app.api.orivaPreferences
import com.oriva.app.api.WeatherSnapshot
import androidx.datastore.preferences.core.edit
import com.oriva.app.engine.ExecutionEngine
import com.oriva.app.engine.ExecutionFeedback
import com.oriva.app.engine.executionHaptic
import com.oriva.app.record.PlanOccurrence
import com.oriva.app.record.OccurrenceDate
import com.oriva.app.record.DayTimeline
import com.oriva.app.record.RecordStore
import com.oriva.app.record.ScheduleReminderScheduler
import com.oriva.app.record.TimelineEntry
import com.oriva.app.record.TimelineKind
import com.oriva.app.record.TimelineState
import com.oriva.app.record.entity.JournalSnapshotEntity
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.app.record.entity.ScheduleSnapshotEntity
import com.oriva.app.sync.AppSync
import androidx.compose.runtime.collectAsState
import com.oriva.design.SyncRefreshHost
import com.oriva.design.StatusRegion
import com.oriva.app.security.BackupPasswordStore
import com.oriva.design.PlanCardData
import com.oriva.design.PlanVisualState
import com.oriva.design.UIStatePanel
import com.oriva.design.UiState
import com.oriva.design.V2Tokens
import com.oriva.design.PluginSlotSection
import com.oriva.design.orivaAtmosphere
import com.oriva.design.PageAtmosphere
import com.oriva.design.rememberPermissionPresentation
import com.oriva.design.rememberPluginPermissionPrompt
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.animation.togetherWith
import com.oriva.design.inkPressClick
import com.oriva.design.inkPressScale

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
private const val TODAY_INTRO = "today"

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

private fun greeting(clock: Calendar): String = when (clock.get(Calendar.HOUR_OF_DAY)) {
    in 5..10 -> "早上好"
    in 11..12 -> "中午好"
    in 13..17 -> "下午好"
    in 18..22 -> "晚上好"
    else -> "夜深了"
}

internal fun formatTodayWeatherSummary(weather: WeatherSnapshot?): String? =
    weather?.let { "${weatherLabel(it.weatherCode)} ${"%.0f".format(Locale.US, it.temperatureC)}°" }

@Composable
private fun TodayHeader(
    clock: Calendar,
    weather: WeatherSnapshot?,
    onWeatherInfo: () -> Unit,
    syncStatus: @Composable () -> Unit,
) {
    val weatherText = formatTodayWeatherSummary(weather)
    Column(
        Modifier.fillMaxWidth().inkReveal(0, introKey = TODAY_INTRO, introLeadMs = com.oriva.design.TODAY_INTRO_LEAD_MS),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            com.oriva.design.FitText(
                formatCurrentDate(clock),
                InkText.caption,
                InkTone.soft,
                modifier = Modifier.weight(1f),
            )
            syncStatus()
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(greeting(clock), style = InkText.masthead, color = InkTone.text, modifier = Modifier.weight(1f))
            weatherText?.let { summary ->
                Text(
                    summary,
                    style = InkText.caption,
                    color = InkTone.soft,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onWeatherInfo)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
            }
        }
    }
}

/**
 * 助理简报：今日页顶部的一句话，由助理说出「接下来是什么」。点按进入助理继续对话。
 * 这是 AI 融入日常的入口：现在由本地规则生成，接入 AI 后换成个性化的一句。
 */
@Composable
private fun AssistantBrief(
    entries: List<TimelineEntry>,
    isToday: Boolean,
    onAsk: () -> Unit,
) {
    // BUG-102：优先级见 todayBriefLine（全天日程永不作为「正在进行」）
    val line = todayBriefLine(entries, isToday)
    Row(
        Modifier.fillMaxWidth().padding(top = 16.dp).inkReveal(1, introKey = TODAY_INTRO, introLeadMs = com.oriva.design.TODAY_INTRO_LEAD_MS)
            .clip(RoundedCornerShape(18.dp)).background(InkTone.raised)
            .clickable(onClick = onAsk)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AssistantMark(markSize = 28.dp)
        // 简报换句（如一项安排开始 / 结束）时淡出淡入，让变化可见；减弱动画时直接切换
        val reduced = com.oriva.design.LocalReducedMotion.current
        androidx.compose.animation.AnimatedContent(
            targetState = line,
            modifier = Modifier.weight(1f).padding(start = 10.dp),
            transitionSpec = {
                if (reduced) androidx.compose.animation.EnterTransition.None togetherWith androidx.compose.animation.ExitTransition.None
                else androidx.compose.animation.fadeIn(tween(240, delayMillis = 80)) togetherWith androidx.compose.animation.fadeOut(tween(120))
            },
            label = "brief-line",
        ) { text ->
            Text(text ?: "和${AssistantIdentity.NAME}说说今天", style = MaterialTheme.typography.bodyMedium,
                color = if (text != null) InkTone.text else InkTone.faint, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun WeekIndicator(todayKey: String, selectedKey: String, plans: List<PlanSnapshotEntity>, schedules: List<ScheduleSnapshotEntity>, nowMinutes: Int, onSelect: (String) -> Unit) {
    val today = remember(todayKey) { SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(todayKey) }
    val start = remember(today) {
        Calendar.getInstance().apply {
            time = today ?: Date()
            add(Calendar.DAY_OF_MONTH, -((get(Calendar.DAY_OF_WEEK) + 5) % 7))
        }
    }
    val days = remember(todayKey, plans, schedules, nowMinutes, start) {
        (0..6).map { dayIndex ->
            val day = (start.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, dayIndex) }
            val key = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(day.time)
            val lunar = com.oriva.design.ChineseCalendarInfo.fromIsoDate(key)
            WeekIndicatorDay(
                label = listOf("一", "二", "三", "四", "五", "六", "日")[dayIndex],
                dayOfMonth = day.get(Calendar.DAY_OF_MONTH),
                dateKey = key,
                count = todayListEntries(todayTimeline(key, plans, schedules, if (key == todayKey) nowMinutes else 0)).size,
                lunarSubLabel = lunar?.primarySubLabel.orEmpty(),
                lunarHighlight = lunar?.let {
                    it.traditionalFestival != null || it.solarTerm != null || it.holidayBadge == com.oriva.design.HolidayBadge.REST
                } == true,
                lunarSpoken = lunar?.let { "${it.lunarMonthName}${it.lunarDayName}" }.orEmpty(),
            )
        }
    }
    val accent = InkTone.vermilion
    // v4.3（审查 U7f）：七格等分整行，并向两侧各借 14dp 页边距——日期格的可点区域在 360dp 屏上 ≥ 48dp
    //（320dp 窄屏约 43dp，为七格同排的上限）；每格高度 ≥ 68dp（含极轻农历/节气/假日副标）。
    Row(Modifier.fillMaxWidth().padding(top = 14.dp).inkReveal(1, introKey = TODAY_INTRO, introLeadMs = com.oriva.design.TODAY_INTRO_LEAD_MS).layout { measurable, constraints ->
            val extra = 14.dp.roundToPx()
            val width = constraints.maxWidth + extra * 2
            val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
            layout(constraints.maxWidth, placeable.height) { placeable.place(-extra, 0) }
        }) {
        days.forEach { day ->
            val selected = day.dateKey == selectedKey
            val isToday = day.dateKey == todayKey
            val bg by animateColorAsState(if (selected) InkTone.inverse else androidx.compose.ui.graphics.Color.Transparent,
                tween(240, easing = Ink.Easing), label = "week-day")
            Column(
                Modifier.weight(1f).heightIn(min = 68.dp).clip(RoundedCornerShape(20.dp))
                    .clickable(onClickLabel = "查看这一天") { onSelect(day.dateKey) }
                    .semantics(mergeDescendants = true) {
                        contentDescription = "周${day.label} ${day.dayOfMonth} 日" +
                            (if (day.lunarSpoken.isNotEmpty()) "，${day.lunarSpoken}" else "") +
                            (if (isToday) "，今天" else "") +
                            (if (day.count > 0) "，${day.count} 项安排" else "，无安排")
                        this.selected = day.dateKey == selectedKey
                    }
                    .padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(day.label, style = InkText.caption.copy(fontSize = 11.sp), color = if (isToday) accent else InkTone.soft)
                Box(Modifier.padding(top = 3.dp).size(32.dp).clip(androidx.compose.foundation.shape.CircleShape).background(bg),
                    contentAlignment = Alignment.Center) {
                    Text("${day.dayOfMonth}", fontFamily = InkTone.display, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                        color = when { selected -> InkTone.onInverse; isToday -> accent; else -> InkTone.text })
                }
                if (day.lunarSubLabel.isNotEmpty()) {
                    com.oriva.design.FitText(
                        day.lunarSubLabel,
                        InkText.caption.copy(
                            fontSize = 9.sp,
                            lineHeight = 11.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        ),
                        color = if (day.lunarHighlight) accent.copy(alpha = 0.88f) else InkTone.faint,
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp, start = 1.dp, end = 1.dp),
                        minSize = 7.sp,
                    )
                }
                Box(Modifier.padding(top = 2.dp).size(4.dp).clip(androidx.compose.foundation.shape.CircleShape)
                    .background(if (day.count > 0) InkTone.faint else androidx.compose.ui.graphics.Color.Transparent))
            }
        }
    }
}

private data class WeekIndicatorDay(
    val label: String,
    val dayOfMonth: Int,
    val dateKey: String,
    val count: Int,
    val lunarSubLabel: String,
    val lunarHighlight: Boolean,
    val lunarSpoken: String,
)

@Composable
private fun timelineColor(entry: TimelineEntry): androidx.compose.ui.graphics.Color = when (entry.state) {
    TimelineState.RUNNING -> InkTone.vermilion
    TimelineState.UPCOMING -> if (entry.kind == TimelineKind.PLAN) InkTone.text.copy(alpha = .75f) else InkTone.brass
    TimelineState.ENDED -> InkTone.faint.copy(alpha = .45f)
    TimelineState.PAUSED -> Ink.stone.copy(alpha = .6f)
}

@Composable
private fun WeatherInfoDialog(snapshot: WeatherSnapshot, fromCache: Boolean, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("天气数据") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(snapshot.location.displayName, style = MaterialTheme.typography.titleMedium)
                Text("${"%.1f".format(Locale.US, snapshot.temperatureC)}°C · ${weatherLabel(snapshot.weatherCode)}")
                Text("观测时间 · ${snapshot.observedAt.takeLast(5)}")
                if (fromCache) Text("当前显示上次成功获取的数据", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("© Open-Meteo.com", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("CC BY 4.0", style = V2Tokens.labelMicro.themed(), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("知道了") } },
    )
}

/**
 * 此刻：一行名称、衬线倒计时、一根朱色细线；「结束」是文字动作。
 * v4.6（真机宽度 360dp）：「结束」移到卡片右上角——原来在右下角，正好落在右下「+」悬浮按钮下面被挡住一半；
 * 起止时间移到名称同一行右端，右下角只留倒计时与进度线，悬浮按钮压上去也不挡操作。
 */
@Composable
private fun NowStrip(plan: PlanSnapshotEntity, nowMinutes: Int, onOpen: () -> Unit, onPause: () -> Unit) {
    val remaining = PlanTime.remainingMinutes(plan, nowMinutes)
    val progress = PlanTime.progress(plan, nowMinutes).coerceIn(0f, 1f)
    val reduced = LocalReducedMotion.current
    val grow by androidx.compose.animation.core.animateFloatAsState(progress,
        if (reduced) androidx.compose.animation.core.snap() else tween(800, easing = Ink.Easing), label = "now-progress")
    Column(
        Modifier.fillMaxWidth().padding(top = 16.dp).clip(RoundedCornerShape(20.dp))
            .background(InkTone.vermilion.inkTint())
            .clickable(onClick = onOpen)
            .padding(start = 18.dp, end = 6.dp, top = 4.dp, bottom = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            InkPulseDot(InkTone.vermilion, dotSize = 6.dp)
            Text(" 正在进行", style = InkText.caption.copy(fontWeight = FontWeight.SemiBold), color = InkTone.vermilion)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onPause, modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "提前结束计划" }) {
                Text("结束", color = InkTone.vermilion, style = MaterialTheme.typography.labelLarge)
            }
        }
        Row(Modifier.padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(plan.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = InkTone.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${PlanTime.format(plan.startTime)} — ${PlanTime.format(plan.endTime)}", style = InkText.meta, color = InkTone.soft,
                modifier = Modifier.padding(start = 8.dp), maxLines = 1)
        }
        Row(
            modifier = Modifier.padding(top = 4.dp, end = 12.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "剩余",
                style = InkText.caption.copy(fontSize = 13.sp, lineHeight = 18.sp),
                color = InkTone.soft,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            com.oriva.design.FitText(
                "%02d:%02d".format(Locale.US, remaining / 60, remaining % 60),
                V2Tokens.numeralHero.themed().copy(fontSize = 42.sp, lineHeight = 46.sp),
                InkTone.text,
                minSize = 28.sp,
            )
        }
        Box(Modifier.fillMaxWidth().padding(top = 6.dp, end = 12.dp).height(2.dp).background(InkTone.hairline)) {
            Box(Modifier.fillMaxWidth(grow).height(2.dp).background(InkTone.vermilion))
        }
    }
}

@Composable
private fun TodayStatsStrip(items: List<String>, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(InkTone.hairline))
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items.forEachIndexed { index, label ->
                if (index > 0) {
                    Box(Modifier.width(0.5.dp).height(14.dp).background(InkTone.hairline))
                }
                Text(
                    text = label,
                    style = InkText.caption.copy(fontWeight = FontWeight.Medium),
                    color = InkTone.soft,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(InkTone.hairline))
    }
}

internal fun todayTimelineRows(
    listEntries: List<TimelineEntry>,
    activeRunningPlanId: Long?,
): List<TimelineEntry> = if (activeRunningPlanId == null) {
    listEntries
} else {
    listEntries.filterNot { it.kind == TimelineKind.PLAN && it.id == activeRunningPlanId && it.isRunningNow }
}

internal fun todayStatsSummaryItems(streak: Int, unlocks: Int): List<String> = listOfNotNull(
    "连续 $streak 天".takeIf { streak > 0 },
    "提前解锁 $unlocks".takeIf { unlocks > 0 },
)

/** 一项安排的颜色：进行中（仅定时安排）= 朱；日程 = 琥珀；计划 = 按类型。 */
private fun entryHue(entry: TimelineEntry, type: String?, customTypes: List<PlanTypeDefinition> = emptyList()): InkHue.Hue = when {
    entry.isRunningNow -> InkHue.seal
    entry.kind == TimelineKind.SCHEDULE -> InkHue.amber
    else -> InkHue.forColorKey(PlanTypes.definition(type, customTypes).color, type)
}

/** 时间卡：类别色淡底 + 左侧色条；已结束的一项退成淡纸色。 */
@Composable
private fun TimelineRow(entry: TimelineEntry, hue: InkHue.Hue, kind: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    // v4.3（审查 U7a/b 方案 B）：无左色条；进行中 = 时刻前呼吸点；状态在最右；元信息「类型 粗 + 来源 软」
    val running = entry.isRunningNow
    val ended = entry.state == TimelineState.ENDED || entry.state == TimelineState.PAUSED
    val color = hue.color()
    val press = com.oriva.design.rememberInkPress()
    val timeLabels = todayRowTimeLabels(entry)
    Row(
        modifier.fillMaxWidth().padding(vertical = 4.dp).then(Modifier.inkPressScale(press)).clip(RoundedCornerShape(16.dp))
            .background(if (ended) InkTone.sunk.copy(alpha = .6f) else hue.tint())
            .then(Modifier.inkPressClick(press, onClick = onClick))
            .height(androidx.compose.foundation.layout.IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.padding(start = 14.dp, end = 10.dp, top = 13.dp, bottom = 13.dp).widthIn(min = 42.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (running) { InkPulseDot(color, dotSize = 7.dp); Spacer(Modifier.width(6.dp)) }
                Text(timeLabels.start,
                    style = InkText.caption.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    color = if (ended) InkTone.soft else color,
                    maxLines = 1, softWrap = false)
            }
            timeLabels.end?.let { endLabel ->
                Text(endLabel,
                    style = InkText.caption.copy(fontSize = 11.sp),
                    color = InkTone.soft,
                    maxLines = 1, softWrap = false)
            }
        }
        Column(Modifier.weight(1f).padding(vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(entry.title, style = MaterialTheme.typography.titleMedium, color = if (ended) InkTone.soft else InkTone.text,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(kind, style = InkText.caption.copy(fontWeight = FontWeight.SemiBold), color = if (ended) InkTone.soft else color, maxLines = 1)
                if (entry.kind == TimelineKind.PLAN && kind != "计划") Text("计划", style = InkText.caption, color = InkTone.soft, maxLines = 1)
            }
        }
        val state = todayRowStateLabel(entry)
        if (state != null) Text(state, modifier = Modifier.padding(start = 6.dp, end = 14.dp),
            style = InkText.caption.copy(fontWeight = if (running) FontWeight.SemiBold else FontWeight.Normal),
            color = if (running) color else InkTone.soft, maxLines = 1, softWrap = false)
        else Spacer(Modifier.width(14.dp))
    }
}

internal fun compactTimelineBottomSpacing(index: Int, itemCount: Int): Int =
    if (index >= 0 && index < itemCount - 1) 8 else 0

internal fun PlanSnapshotEntity.toCardData(
    state: PlanVisualState? = null,
    customTypes: List<PlanTypeDefinition> = emptyList(),
) = PlanCardData(
    id = id,
    name = name,
    type = PlanTypes.label(type, customTypes),
    timeText = "${PlanTime.format(startTime)} 至 ${PlanTime.format(endTime)}",
    repeatText = repeatLabel(repeatRule),
    state = state ?: visualState(Calendar.getInstance()),
    colorKey = PlanTypes.definition(type, customTypes).color,
)

internal fun repeatLabel(raw: String?): String = when {
    raw == null || raw.contains("daily") -> "每天"
    raw.contains("1,2,3,4,5") || raw.contains("1, 2, 3, 4, 5") -> "工作日"
    raw.contains("6,7") || raw.contains("6, 7") -> "周末"
    else -> "自定义"
}

private fun formatCurrentDate(clock: Calendar): String {
    val week = listOf("星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六")[clock.get(Calendar.DAY_OF_WEEK) - 1]
    return "${clock.get(Calendar.MONTH) + 1} 月 ${clock.get(Calendar.DAY_OF_MONTH)} 日 · $week"
}

private fun weatherLabel(code: Int): String = when (code) {
    0 -> "晴"
    1, 2 -> "少云"
    3 -> "阴"
    45, 48 -> "雾"
    in 51..67 -> "雨"
    in 71..77 -> "雪"
    in 80..82 -> "阵雨"
    in 85..86 -> "阵雪"
    in 95..99 -> "雷雨"
    else -> "天气"
}
