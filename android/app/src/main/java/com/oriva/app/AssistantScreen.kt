package com.oriva.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.oriva.app.api.*
import com.oriva.app.record.DayTimeline
import com.oriva.app.record.OccurrenceDate
import com.oriva.app.record.PlanOccurrence
import com.oriva.app.record.RecordStore
import com.oriva.app.record.ScheduleReminderScheduler
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.app.security.BackupPasswordStore
import com.oriva.app.sync.AppSync
import com.oriva.design.PageAtmosphere
import com.oriva.design.Ink
import com.oriva.design.InkPulseDot
import com.oriva.design.InkMasthead
import com.oriva.design.InkHue
import com.oriva.design.color
import com.oriva.design.inkTint
import com.oriva.design.tint
import com.oriva.design.InkRule
import com.oriva.design.InkSeal
import com.oriva.design.AssistantMark
import com.oriva.design.AssistantIdentity
import androidx.compose.runtime.saveable.rememberSaveable
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.LocalDarkTheme
import com.oriva.design.inkReveal
import androidx.compose.foundation.border
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import com.oriva.design.V2Tokens
import com.oriva.design.orivaAtmosphere
import com.oriva.design.rememberPermissionPresentation
import com.oriva.feature.plan.*
import com.oriva.plugin.BoundPluginContribution
import com.oriva.plugin.PluginActionEvent
import com.oriva.plugin.PluginActionStatus
import com.oriva.plugin.PluginContribution
import com.oriva.plugin.PluginRuntimeRegistry
import com.oriva.plugin.PluginSlots
import com.oriva.plugin.projectContributions
import com.oriva.plugin.visibleContributions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AssistantScreen(
    onOpenPage: (AssistantDestination) -> Unit = {},
    onCreatePlanDraft: (String) -> Unit = {},
    onBack: () -> Unit = {},
) {
    val context = LocalContext.current
    val store = remember { RecordStore(context) }
    val sync = remember { AppSync.get(context) }
    val reminders = remember { ScheduleReminderScheduler(context) }
    val gate = remember {
        PlanActionGate(store, ApiClient.create(), BackupPasswordStore(context.orivaPreferences),
            context.orivaPreferences, sync = sync)
    }
    val scope = rememberCoroutineScope()
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    var plans by remember { mutableStateOf<List<PlanSnapshotEntity>>(emptyList()) }
    var input by remember { mutableStateOf("") }
    // 会话线程：v2.x 本地规则逐条作答；v3.0 接入 AI 后同一线程承载多轮对话、草稿卡与档案引用。
    val thread = remember {
        mutableStateListOf<AssistantTurn>()
    }
    var mode by rememberSaveable { mutableStateOf(AssistantMode.LOCAL) }
    val connection by ConnectionStore.state.collectAsState()
    val backendConnection by sync.backendConnectionState.collectAsState()
    // AI 组件随 v3.0 内核提供；在未就绪前固定本地规则作答，不展示误导用户的假切换开关（PRD §5.2 A5）。
    val aiReady = false
    if (!aiReady && mode != AssistantMode.LOCAL) mode = AssistantMode.LOCAL
    fun post(reply: AssistantReply, question: String? = null, attachments: List<AssistantAttachment> = emptyList()) {
        thread.add(AssistantTurn(thread.size.toLong(), question, reply, attachments))
    }
    // 待发附件（CHANGE-054）：只在本次对话的内存里，不落库、不上传。
    val pending = remember { mutableStateListOf<AssistantAttachment>() }
    fun attach(uris: List<android.net.Uri>) {
        uris.forEach { uri ->
            if (pending.size < AssistantAttachmentRules.MAX_COUNT && pending.none { it.uri == uri }) pending.add(context.describeAttachment(uri))
        }
    }
    val pickImages = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia(AssistantAttachmentRules.MAX_COUNT),
    ) { uris -> attach(uris) }
    val pickFiles = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> attach(uris) }
    var busy by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<AssistantScheduleDraft?>(null) }
    var confirming by remember { mutableStateOf<AssistantAction.ChangePlan?>(null) }
    var pendingAction by remember { mutableStateOf<PendingPlanAction?>(null) }
    val loadedPlugins by PluginRuntimeRegistry.plugins.collectAsState()
    val contributionRevision by PluginRuntimeRegistry.contributionRevision.collectAsState()
    val permissionPresentation = rememberPermissionPresentation()
    val assistantTools = remember(loadedPlugins, contributionRevision, permissionPresentation.granted) {
        visibleContributions(
            projectContributions(loadedPlugins, PluginSlots.ASSISTANT_TOOL),
            permissionPresentation.granted,
        ).mapNotNull { bound -> (bound.contribution as? PluginContribution.AssistantTool)?.let { bound to it } }
    }

    PlanActionDialogHost(gate, pendingAction) { pendingAction = null }

    // Queries read Room and the existing per-user report cache only, without a refresh request.
    suspend fun snapshot(): AssistantSnapshot {
        plans = store.plans()
        return loadAssistantSnapshot(store, sync)
    }

    fun invokeAssistantTool(bound: BoundPluginContribution, tool: PluginContribution.AssistantTool, queryText: String, attachments: List<AssistantAttachment> = emptyList()) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val result = PluginRuntimeRegistry.dispatchAction(
                    bound.pluginId,
                    PluginActionEvent(
                        actionId = tool.actionId,
                        kind = "assistant",
                        queryText = queryText,
                        value = queryText,
                    ),
                )
                val actions = buildList {
                    result.draftPlan?.let { add(AssistantAction.CreatePlanDraft(it.title)) }
                }
                val replyText = result.message?.takeIf { it.isNotBlank() } ?: when (result.status) {
                    PluginActionStatus.EXECUTED -> "已处理：${tool.label}"
                    PluginActionStatus.UNAVAILABLE -> "${tool.label}当前不可用"
                    PluginActionStatus.FAILED_OPEN -> "${tool.label}执行未完成，请稍后重试"
                }
                post(AssistantReply(replyText, actions), queryText, attachments)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                post(AssistantReply("扩展工具响应失败，请稍后重试。"), queryText, attachments)
            } finally {
                busy = false
            }
        }
    }

    fun submit() {
        if (busy || (input.isBlank() && pending.isEmpty())) return
        val question = input.trim().ifEmpty { null }
        val sent = pending.toList()
        input = ""
        pending.clear()
        val matchedTool = question?.let { matchAssistantPluginTool(it, assistantTools) }
        if (matchedTool != null) {
            invokeAssistantTool(matchedTool.first, matchedTool.second, question!!, sent)
            return
        }
        busy = true
        scope.launch {
            try {
                val answer = question?.let { AssistantCapabilityRegistry.respond(it, snapshot()) }
                val note = if (sent.isEmpty()) null else attachmentNote(sent, backendConnected = connection.config != null)
                post(
                    when {
                        answer == null -> AssistantReply(note.orEmpty())
                        note == null -> answer
                        else -> answer.copy(text = answer.text + "\n\n" + note)
                    },
                    question, sent,
                )
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { post(AssistantReply("本机数据读取失败，请稍后重试。"), question, sent) }
            finally { busy = false }
        }
    }

    fun runAction(action: AssistantAction) {
        when (action) {
            is AssistantAction.OpenPage -> onOpenPage(action.destination)
            is AssistantAction.EditSchedule -> {
                scope.launch { plans = store.plans(); draft = action.draft }
            }
            is AssistantAction.ChangePlan -> confirming = action
            is AssistantAction.CreatePlanDraft -> onCreatePlanDraft(action.title)
        }
    }

    draft?.let { value ->
        ScheduleEditorSheet(
            current = null, plans = plans, draft = value, saving = saving,
            onDismiss = { draft = null }, onDelete = null,
            onSave = { request ->
                if (!saving) {
                    saving = true
                    scope.launch {
                        try {
                            saveSchedule(store, reminders, sync, request)
                            draft = null
                            post(AssistantReply("已保存日程：${request.title} · ${request.startDate}。",
                                listOf(AssistantAction.OpenPage("查看日程与计划", AssistantDestination.PLANS))))
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { post(AssistantReply("日程保存未完成，请检查后重试。")) }
                        finally { saving = false }
                    }
                }
            },
        )
    }

    confirming?.let { action ->
        AlertDialog(
            onDismissRequest = { if (!busy) confirming = null },
            title = { Text("确认${if (action.enabled) "开始" else "结束"}计划") },
            text = { Text("${action.label}？${if (action.enabled) "将恢复当前时段的执行。" else "接下来选择只结束今天，或结束整个计划。"}") },
            dismissButton = { TextButton(modifier = Modifier.heightIn(min = 48.dp), enabled = !busy, onClick = { confirming = null }) { Text("取消") } },
            confirmButton = {
                Button(modifier = Modifier.heightIn(min = 48.dp), enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        try {
                            // Re-read at confirmation so stale/repeated requests cannot invert the desired state.
                            val target = store.plan(action.planId)
                            val now = Calendar.getInstance()
                            val minutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
                            if (target == null || !PlanOccurrence.isWithinOccurrence(target, minutes, OccurrenceDate.from(now)) ||
                                !PlanOccurrence.canToggleExecution(target, minutes, OccurrenceDate.from(now))) {
                                post(AssistantReply("计划已不在当前执行时段，请重新选择。"))
                            } else if ((target.status == 1) == action.enabled) {
                                post(AssistantReply("计划已处于目标状态，无需重复操作。"))
                            } else {
                                val completed: (String?) -> Unit = { warning ->
                                    post(AssistantReply("已${if (action.enabled) "开始" else "结束"} ${target.name}。${warning.orEmpty()}"))
                                }
                                requestOrRunPlanAction(gate, target, ProtectedPlanAction.PAUSE,
                                    onPrompt = { pendingAction = it }, onCompleted = completed)
                            }
                            confirming = null
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { post(AssistantReply("计划操作未完成，请重试。")) }
                        finally { busy = false }
                    }
                }) { Text("确认") }
            },
        )
    }

    LaunchedEffect(thread.size) { if (thread.isNotEmpty()) listState.animateScrollToItem(thread.size - 1) }

    Scaffold(
        modifier = Modifier.orivaAtmosphere(PageAtmosphere.ASSISTANT),
        containerColor = Color.Transparent, contentWindowInsets = WindowInsets(0, 0, 0, 0),
        // 页头固定在顶部：对话再长、输入法再高，返回与模式开关都在手边
        topBar = {
            Box(Modifier.padding(horizontal = 12.dp)) {
                // 输入法弹出 = 全屏（导航收起）时才出现返回；平时由底部导航离开
                AssistantMasthead(mode, aiReady, backendConnection, showBack = WindowInsets.isImeVisible, onBack = onBack) { target ->
                    if (target == mode) return@AssistantMasthead
                    mode = target
                    if (target == AssistantMode.AI && !aiReady) post(AssistantReply(
                        when (backendConnection) {
                            com.oriva.app.sync.BackendConnectionState.LOCAL_ONLY -> "仅本地使用。AI 模式需要先连接你自己的个人后端。连接之前，我先用本地规则回答，查询不联网。"
                            com.oriva.app.sync.BackendConnectionState.UNREACHABLE -> "暂时连不上你的个人后端。我先用本地规则回答，查询不联网。"
                            com.oriva.app.sync.BackendConnectionState.CONNECTED -> "已连接你的个人后端，但 AI 组件还没有启用。启用之前，我先用本地规则回答。"
                        }
                    ))
                    if (target == AssistantMode.LOCAL) post(AssistantReply("已切回本地模式：本地规则作答，查询不联网。"))
                }
            }
        },
        bottomBar = {
            val baseSuggestions = if (thread.isEmpty()) {
                AssistantCapabilityRegistry.entries.drop(3).map { it.example }
            } else emptyList()
            AssistantComposer(
                value = input, onValueChange = { input = it }, busy = busy,
                onSend = ::submit,
                attachments = pending,
                onRemoveAttachment = { pending.remove(it) },
                onPickImages = {
                    pickImages.launch(androidx.activity.result.PickVisualMediaRequest(
                        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                onPickFiles = { pickFiles.launch(AssistantAttachmentRules.documentTypes) },
                suggestions = baseSuggestions,
                onSuggestion = { input = it },
                tools = assistantTools,
                onInvokeTool = { (bound, tool) ->
                    val text = input.trim().ifEmpty { tool.label }
                    input = ""
                    invokeAssistantTool(bound, tool, text)
                },
            )
        },
    ) { padding ->
        val starterEntries = remember { AssistantCapabilityRegistry.entries.take(3) }
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp), state = listState,
            contentPadding = PaddingValues(top = 12.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (thread.isEmpty() && !busy) {
                item(key = "assistant-welcome") {
                    AssistantWelcomeState(
                        starters = starterEntries,
                        enabled = !saving,
                        onSelectExample = { input = it },
                    )
                }
            }
            items(thread, key = { it.id }) { turn ->
                Column(Modifier.fillMaxWidth().inkReveal(0, distance = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (turn.attachments.isNotEmpty()) SentAttachments(turn.attachments)
                    turn.question?.let { UserBubble(it) }
                    AssistantLetter(turn.reply, enabled = !busy && !saving, onAction = ::runAction)
                }
            }
            if (busy) item { ThinkingRow() }
        }
    }
}

/** 一轮对话：用户一句（可空，系统主动回复时为空）+ 助理一封回函。 */
internal data class AssistantTurn(
    val id: Long,
    val question: String?,
    val reply: AssistantReply,
    val attachments: List<AssistantAttachment> = emptyList(),
)

/**
 * 当前作答模式。PRD §5.2 A5 要求「明确告知当前是哪种模式」：
 * 未连后端或未启用 AI = 本地规则；v3.0 起连接个人后端且启用 AI 时切到 AI 模式（同一界面，徽记换色）。
 */
internal enum class AssistantMode(val label: String, val note: String) {
    LOCAL("本地", "本地规则作答 · 查询不联网"),
    AI("AI", "经你的个人后端作答"),
}

@Composable
private fun AssistantMasthead(
    mode: AssistantMode,
    aiReady: Boolean,
    @Suppress("UNUSED_PARAMETER") backend: com.oriva.app.sync.BackendConnectionState,
    showBack: Boolean,
    onBack: () -> Unit,
    onModeChange: (AssistantMode) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 8.dp).inkReveal(0)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 返回：仅在输入法弹出、底部导航收起时出现（这时它是唯一的回路），横向展开淡入
            AnimatedVisibility(
                visible = showBack,
                enter = fadeIn(tween(180)) + expandHorizontally(tween(220, easing = Ink.Easing)),
                exit = fadeOut(tween(120)) + shrinkHorizontally(tween(180, easing = Ink.Easing)),
            ) {
                IconButton(onClick = onBack, modifier = Modifier.padding(end = 4.dp).size(40.dp)) {
                    Icon(androidx.compose.material.icons.Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = InkTone.soft)
                }
            }
            AssistantMark(markSize = 44.dp, active = true)
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(AssistantIdentity.NAME, style = InkText.masthead.copy(fontSize = 26.sp, lineHeight = 32.sp), color = InkTone.text)
                // 全屏输入态（返回箭头出现）收起理念句，窄屏下不再被挤断
                AnimatedVisibility(visible = !showBack) {
                    com.oriva.design.FitText(AssistantIdentity.TAGLINE, InkText.caption, InkTone.soft)
                }
            }
            if (aiReady) {
                ModeSwitch(mode, onModeChange)
            } else {
                LocalOnlyModeBadge {
                    if (mode != AssistantMode.LOCAL) onModeChange(AssistantMode.LOCAL)
                }
            }
        }
        Text(
            if (aiReady && mode == AssistantMode.AI) mode.note
            else if (aiReady) mode.note
            else "本地规则作答 · 查询不联网 · AI 能力暂未上线",
            style = InkText.caption,
            color = InkTone.soft,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun LocalOnlyModeBadge(onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = InkHue.sport.tint(),
    ) {
        Text(
            "本地模式",
            style = MaterialTheme.typography.labelMedium,
            color = InkHue.sport.color(),
            modifier = Modifier
                .semantics { contentDescription = "当前为本地规则模式，AI 能力暂未上线" }
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

/** BUG-135 / U-R7：AI 未就绪时的说明行按连接实况写，不在连不上时说「已连接」。 */
internal fun aiPendingNote(backend: com.oriva.app.sync.BackendConnectionState): String = when (backend) {
    com.oriva.app.sync.BackendConnectionState.CONNECTED -> "已连接你的个人后端 · AI 组件未启用，暂由本地规则回答"
    com.oriva.app.sync.BackendConnectionState.UNREACHABLE -> "暂时连不上你的个人后端 · 暂由本地规则回答"
    com.oriva.app.sync.BackendConnectionState.LOCAL_ONLY -> "仅本地使用 · 暂由本地规则回答"
}

/** 模式开关：本地 / AI 两格，选中格用该模式的颜色（本地 = 草绿，AI = 朱）。 */
@Composable
private fun ModeSwitch(mode: AssistantMode, onModeChange: (AssistantMode) -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(999.dp)).background(InkTone.sunk).padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AssistantMode.entries.forEach { option ->
            val selected = option == mode
            val hue = if (option == AssistantMode.AI) InkHue.seal.color() else InkHue.sport.color()
            val bg by androidx.compose.animation.animateColorAsState(if (selected) hue else androidx.compose.ui.graphics.Color.Transparent, label = "mode-bg")
            Text(option.label, style = MaterialTheme.typography.labelMedium,
                color = if (selected) com.oriva.design.InkTone.onAccent else InkTone.soft,
                modifier = Modifier.clip(RoundedCornerShape(999.dp)).background(bg)
                    .clickable { onModeChange(option) }
                    .semantics { contentDescription = option.label + "模式" + if (selected) "，已选中" else "" }
                    .padding(horizontal = 14.dp, vertical = 6.dp))
        }
    }
}

@Composable
private fun UserBubble(text: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Box(
            Modifier.widthIn(max = 280.dp)
                .clip(RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp))
                .background(InkTone.inverse)
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Text(text, style = MaterialTheme.typography.bodyLarge, color = InkTone.onInverse)
        }
    }
}

/** 回函：左侧小朱印 + 纸色气泡（衬线正文）；写入类动作标「草稿」。 */
@Composable
private fun AssistantLetter(reply: AssistantReply, enabled: Boolean, onAction: (AssistantAction) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        AssistantMark(markSize = 26.dp)
        Spacer(Modifier.width(10.dp))
        Column(
            Modifier.weight(1f, fill = false)
                .clip(RoundedCornerShape(4.dp, 18.dp, 18.dp, 18.dp))
                .background(InkTone.raised)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(reply.text, color = InkTone.text, style = MaterialTheme.typography.bodyLarge.copy(fontFamily = InkTone.display, lineHeight = 26.sp))
            reply.actions.forEach { action ->
                val isDraft = action is AssistantAction.EditSchedule ||
                    action is AssistantAction.ChangePlan ||
                    action is AssistantAction.CreatePlanDraft
                TextButton(onClick = { onAction(action) }, enabled = enabled, modifier = Modifier.heightIn(min = 40.dp),
                    contentPadding = PaddingValues(horizontal = 0.dp)) {
                    Text((if (isDraft) "草稿 · " else "") + action.label + " →", color = InkTone.vermilion, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun AssistantWelcomeState(
    starters: List<AssistantCapability>,
    enabled: Boolean,
    onSelectExample: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).inkReveal(0, distance = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "可以直接问我今日安排、计划进度，或轻点下方常用指令",
            style = MaterialTheme.typography.bodyMedium,
            color = InkTone.soft,
        )
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(InkTone.hairline))
        starters.forEach { entry ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(InkTone.raised.copy(alpha = 0.72f))
                    .border(0.5.dp, InkTone.hairline, RoundedCornerShape(12.dp))
                    .clickable(enabled = enabled) { onSelectExample(entry.example) }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = entry.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = InkTone.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${entry.example} · ${entry.description}",
                        style = InkText.caption,
                        color = InkTone.soft,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = InkTone.soft,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun ThinkingRow() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        AssistantMark(markSize = 26.dp, active = true)
        Spacer(Modifier.width(10.dp))
        InkPulseDot(InkTone.vermilion, dotSize = 6.dp)
        Text(" 正在查阅本机记录…", style = InkText.caption, color = InkTone.soft)
    }
}

/** 输入台：建议短句横排 + 输入框 + 朱色发送印。 */
@Composable
private fun AssistantComposer(
    value: String,
    onValueChange: (String) -> Unit,
    busy: Boolean,
    onSend: () -> Unit,
    suggestions: List<String>,
    onSuggestion: (String) -> Unit,
    attachments: List<AssistantAttachment> = emptyList(),
    onRemoveAttachment: (AssistantAttachment) -> Unit = {},
    onPickImages: () -> Unit = {},
    onPickFiles: () -> Unit = {},
    tools: List<Pair<BoundPluginContribution, PluginContribution.AssistantTool>> = emptyList(),
    onInvokeTool: (Pair<BoundPluginContribution, PluginContribution.AssistantTool>) -> Unit = {},
) {
    val canSend = !busy && (value.isNotBlank() || attachments.isNotEmpty())
    Column(
        Modifier.fillMaxWidth()
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (attachments.isNotEmpty()) AttachmentTray(attachments, onRemoveAttachment)
        if (tools.isNotEmpty() && attachments.isEmpty()) {
            androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(tools) { _, pair ->
                    Surface(
                        onClick = { onInvokeTool(pair) },
                        enabled = !busy,
                        shape = RoundedCornerShape(999.dp),
                        color = InkTone.raised,
                        border = BorderStroke(0.5.dp, InkTone.hairline),
                        modifier = Modifier.heightIn(min = 38.dp),
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                pair.second.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (!busy) InkTone.text else InkTone.faint,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
        if (suggestions.isNotEmpty() && attachments.isEmpty()) {
            androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(suggestions) { index, text ->
                    val hue = listOf(InkHue.study, InkHue.work, InkHue.sport, InkHue.sleep, InkHue.rose, InkHue.amber)[index % 6].color()
                    Surface(
                        onClick = { onSuggestion(text) },
                        shape = RoundedCornerShape(999.dp),
                        color = hue.inkTint(),
                        modifier = Modifier.heightIn(min = 38.dp),
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(text, style = MaterialTheme.typography.labelMedium, color = hue, maxLines = 1)
                        }
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AttachButton(enabled = !busy && attachments.size < AssistantAttachmentRules.MAX_COUNT, onPickImages = onPickImages, onPickFiles = onPickFiles)
            OutlinedTextField(
                value, onValueChange, placeholder = { Text("对${AssistantIdentity.NAME}说…", color = InkTone.soft) }, modifier = Modifier.weight(1f), singleLine = true,
                shape = RoundedCornerShape(28.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    unfocusedBorderColor = InkTone.hairline, focusedBorderColor = InkTone.vermilion,
                    unfocusedContainerColor = InkTone.raised, focusedContainerColor = InkTone.raised,
                ),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Send),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSend = { onSend() }),
            )
            Surface(
                onClick = onSend,
                enabled = canSend,
                shape = CircleShape,
                color = if (canSend) InkTone.vermilion else InkTone.sunk,
                modifier = Modifier.size(48.dp).semantics { contentDescription = if (busy) "处理中" else "发送" },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = InkTone.faint,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = null,
                            tint = if (canSend) InkTone.onAccent else InkTone.faint,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

internal fun matchAssistantPluginTool(
    query: String,
    tools: List<Pair<BoundPluginContribution, PluginContribution.AssistantTool>>,
): Pair<BoundPluginContribution, PluginContribution.AssistantTool>? {
    val normalized = query.trim()
    if (normalized.isEmpty()) return null
    return tools.firstOrNull { (_, tool) ->
        normalized.equals(tool.label, ignoreCase = true) ||
            normalized.equals(tool.toolName, ignoreCase = true) ||
            normalized.startsWith(tool.label, ignoreCase = true) ||
            normalized.startsWith(tool.toolName, ignoreCase = true) ||
            tool.hints.any { hint ->
                val stem = hint.substringBefore('：').substringBefore(':').trim()
                stem.length >= 2 && normalized.startsWith(stem, ignoreCase = true)
            }
    }
}
