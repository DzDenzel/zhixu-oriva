package com.oriva.feature.plan

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.oriva.app.api.JournalRules
import com.oriva.app.api.TokenStore
import com.oriva.app.record.RecordStore
import com.oriva.app.record.SyncConfirmation
import com.oriva.app.record.entity.JournalSnapshotEntity
import com.oriva.app.sync.AppSync
import com.oriva.design.InkFab
import com.oriva.design.InkSeal
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.SyncRefreshHost
import com.oriva.design.UIStatePanel
import com.oriva.design.UiState
import com.oriva.design.inkPressClick
import com.oriva.design.inkPressScale
import com.oriva.design.inkReveal
import com.oriva.design.inkTint
import com.oriva.design.rememberInkPress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun JournalScreen(
    onBack: () -> Unit,
    openComposerInitially: Boolean = false,
    onNotice: (String) -> Unit = {},
    initialEditId: Long? = null,
) {
    val context = LocalContext.current
    val store = remember { RecordStore(context) }
    val sync = remember { AppSync.get(context) }
    val syncState by sync.coordinator.state.collectAsState()
    val authState by TokenStore.state.collectAsState()
    val currentScope = authState.dataScope
    val localRevision by store.localRevision.collectAsState()
    val confirmations by remember(store, currentScope) { store.observeConfirmations() }.collectAsState(initial = emptyList())
    val journalConfirmations = remember(confirmations, currentScope) {
        filterConfirmationsForScope(confirmations, currentScope, kind = "journal")
    }
    val scope = rememberCoroutineScope()

    var journalState by remember(currentScope) {
        mutableStateOf(ScopedJournalsState(scope = currentScope, loading = true))
    }
    var reloadNonce by remember(currentScope) { mutableStateOf(0) }

    var selectedMood by rememberSaveable(currentScope) { mutableStateOf<String?>(null) }
    var selectedTag by rememberSaveable(currentScope) { mutableStateOf<String?>(null) }
    var query by rememberSaveable(currentScope) { mutableStateOf("") }

    var initialComposerConsumed by rememberSaveable { mutableStateOf(false) }
    var initialEditConsumed by rememberSaveable(currentScope, initialEditId) { mutableStateOf(false) }
    var editorSession by remember(currentScope) { mutableStateOf<JournalEditorSession?>(null) }
    var saving by remember(currentScope) { mutableStateOf(false) }
    var selectedConfirmation by remember(currentScope) { mutableStateOf<SyncConfirmation?>(null) }
    var resolvingConflict by remember(currentScope) { mutableStateOf(false) }
    var conflictError by remember(currentScope) { mutableStateOf<String?>(null) }

    LaunchedEffect(openComposerInitially, currentScope) {
        if (openComposerInitially && !initialComposerConsumed) {
            initialComposerConsumed = true
            editorSession = JournalEditorSession(scope = currentScope, targetId = null, snapshot = null)
        }
    }

    LaunchedEffect(currentScope, localRevision, syncState.revision, reloadNonce) {
        if (journalState.scope != currentScope) {
            journalState = ScopedJournalsState(scope = currentScope, loading = true)
        }
        try {
            val loaded = withContext(Dispatchers.IO) {
                store.forScope(currentScope).journals().also { rows ->
                    check(rows.all { it.scope == currentScope }) { "读取归属已变化" }
                }
            }
            if (currentScope == TokenStore.state.value.dataScope) {
                journalState = ScopedJournalsState(scope = currentScope, entries = loaded, loading = false, error = null)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (currentScope == TokenStore.state.value.dataScope) {
                journalState = journalState.copy(scope = currentScope, loading = false, error = "日常记录读取失败，请重试")
            }
        }
    }

    val entries = remember(journalState, currentScope) { visibleJournalsForScope(journalState, currentScope) }
    val loading = journalState.scope != currentScope || journalState.loading
    val loadError = journalState.error.takeIf { journalState.scope == currentScope }

    LaunchedEffect(initialEditId, currentScope, loading, entries) {
        if (initialEditId != null && !initialEditConsumed && !loading) {
            val target = entries.firstOrNull { it.id == initialEditId && it.scope == currentScope }
            initialEditConsumed = true
            if (target != null) {
                editorSession = JournalEditorSession(scope = currentScope, targetId = target.id, snapshot = target)
            }
        }
    }

    val filtered = remember(entries, selectedMood, selectedTag, query) {
        filterJournalEntries(entries, selectedMood, selectedTag, query)
    }
    val allTags = remember(entries) { distinctJournalTags(entries) }
    val moodOptions = remember(entries) {
        (JournalRules.PRESET_MOODS + entries.mapNotNull { it.mood?.trim()?.takeIf { m -> m.isNotEmpty() } }).distinct()
    }

    LaunchedEffect(journalConfirmations) {
        selectedConfirmation?.let { selected ->
            val current = journalConfirmations.firstOrNull { it.key == selected.key }
            if (current != selected) {
                selectedConfirmation = null
                if (current != null) conflictError = "对方又修改了这条记录，请重新打开确认。"
            }
        }
    }

    selectedConfirmation?.takeIf { isConfirmationInScope(it, currentScope, expectedKind = "journal") }?.let { pendingConfirmation ->
        SyncConfirmationDialog(
            confirmation = pendingConfirmation,
            busy = resolvingConflict,
            error = conflictError,
            onDismiss = { if (!resolvingConflict) { selectedConfirmation = null; conflictError = null } },
            onResolve = { keepMine ->
                if (!resolvingConflict) {
                    val liveScope = TokenStore.state.value.dataScope
                    if (!isConfirmationInScope(pendingConfirmation, liveScope, expectedKind = "journal")) {
                        selectedConfirmation = null
                        conflictError = null
                        onNotice("账号已切换，请重新确认")
                    } else {
                        resolvingConflict = true
                        conflictError = null
                        scope.launch {
                            try {
                                val confirmScope = TokenStore.state.value.dataScope
                                check(isConfirmationInScope(pendingConfirmation, confirmScope, expectedKind = "journal")) {
                                    "scope_changed"
                                }
                                sync.resolveConfirmation(pendingConfirmation, keepMine)
                                selectedConfirmation = null
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                conflictError = "同步确认失败，请重试"
                            } finally {
                                resolvingConflict = false
                            }
                        }
                    }
                }
            },
        )
    }

    editorSession?.takeIf { it.scope == currentScope }?.let { activeEditor ->
        val editingEntry = activeEditor.targetId?.let { id ->
            entries.firstOrNull { it.id == id && it.scope == activeEditor.scope } ?: activeEditor.snapshot?.takeIf { it.scope == activeEditor.scope }
        }
        JournalEditorSheet(
            editorScope = activeEditor.scope,
            current = editingEntry,
            suggestedTags = allTags,
            saving = saving,
            onDismiss = { if (!saving) editorSession = null },
            onCopySingle = { item ->
                val md = prepareScopedJournalExport(listOf(item), activeEditor.scope, TokenStore.state.value.dataScope)
                if (md == null) {
                    onNotice("账号已切换，请重新打开记录")
                } else {
                    copyMarkdownToClipboard(context, md)
                    onNotice("已复制这条日常记录为 Markdown")
                }
            },
            onSave = { entryDate, mood, tags, content ->
                if (!saving) {
                    val liveScope = TokenStore.state.value.dataScope
                    if (!canCommitJournalInScope(activeEditor.scope, liveScope, editingEntry)) {
                        editorSession = null
                        onNotice("账号已切换，请重新操作")
                    } else {
                        saving = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    sync.withLocalMutation {
                                        val nowScope = TokenStore.state.value.dataScope
                                        check(canCommitJournalInScope(activeEditor.scope, nowScope, editingEntry)) { "scope_changed" }
                                        store.forScope(activeEditor.scope).saveJournalChange(
                                            entryDate = entryDate,
                                            mood = mood,
                                            tags = tags,
                                            content = content,
                                            id = editingEntry?.id,
                                            expectedScope = activeEditor.scope,
                                        )
                                    }
                                }
                                sync.localChangesCommitted()
                                editorSession = null
                                onNotice("已保存日常记录")
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                onNotice("保存失败，请重试")
                            } finally {
                                saving = false
                            }
                        }
                    }
                }
            },
            onDelete = editingEntry?.let { target ->
                {
                    if (!saving) {
                        val liveScope = TokenStore.state.value.dataScope
                        if (!canCommitJournalInScope(activeEditor.scope, liveScope, target)) {
                            editorSession = null
                            onNotice("账号已切换，请重新操作")
                        } else {
                            saving = true
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        sync.withLocalMutation {
                                            val nowScope = TokenStore.state.value.dataScope
                                            check(canCommitJournalInScope(activeEditor.scope, nowScope, target)) { "scope_changed" }
                                            store.forScope(activeEditor.scope).softDeleteJournal(target.id, activeEditor.scope)
                                        }
                                    }
                                    sync.localChangesCommitted()
                                    editorSession = null
                                    onNotice("已删除日常记录")
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    onNotice("删除失败，请重试")
                                } finally {
                                    saving = false
                                }
                            }
                        }
                    }
                }
            },
        )
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                title = {
                    Column {
                        Text("日常记录", style = MaterialTheme.typography.titleLarge, color = InkTone.text)
                        Text(
                            if (entries.isEmpty()) "随手记下心情与片段" else "共 ${entries.size} 条",
                            style = InkText.caption,
                            color = InkTone.soft,
                        )
                    }
                },
                actions = {
                    TextButton(
                        enabled = !loading && filtered.isNotEmpty(),
                        onClick = {
                            val md = prepareScopedJournalExport(filtered, journalState.scope, TokenStore.state.value.dataScope)
                            if (md == null) {
                                onNotice("账号已切换，请刷新后重试")
                            } else {
                                copyMarkdownToClipboard(context, md)
                                onNotice("已复制 ${filtered.size} 条记录为 Markdown")
                            }
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("导出")
                    }
                },
            )
        },
        floatingActionButton = {
            if (!loading) {
                InkFab(
                    onClick = {
                        editorSession = JournalEditorSession(scope = currentScope, targetId = null, snapshot = null)
                    },
                    description = "写一条日常记录",
                )
            }
        },
    ) { innerPadding ->
        SyncRefreshHost(
            running = syncState.running,
            error = loadError ?: syncState.error,
            onRefresh = { reloadNonce++; sync.coordinator.refresh() },
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            loginRequired = syncState.loginRequired,
            errorEventKey = "${TokenStore.userId}:${syncState.attempts}" + loadError?.let { ":journal:$it" }.orEmpty(),
        ) { _ ->
            when {
                loading -> UIStatePanel(UiState.LOADING)
                loadError != null && entries.isEmpty() -> UIStatePanel(
                    state = UiState.ERROR,
                    message = loadError,
                    onAction = { reloadNonce++ },
                )
                else -> {
                    val chipColors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = InkTone.jade.inkTint(),
                        selectedLabelColor = InkTone.jade,
                    )
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 96.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (journalConfirmations.isNotEmpty()) {
                            item(key = "journal-confirmations") {
                                SyncConfirmationStatus(
                                    confirmations = journalConfirmations,
                                    bulkDeletion = null,
                                    onSelect = { selected ->
                                        if (isConfirmationInScope(selected, TokenStore.state.value.dataScope, expectedKind = "journal")) {
                                            conflictError = null
                                            selectedConfirmation = selected
                                        }
                                    },
                                    onBulkSelect = {},
                                )
                            }
                        }
                        item(key = "filters") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = query,
                                    onValueChange = { query = it },
                                    placeholder = { Text("搜索内容、标签或日期…") },
                                    singleLine = true,
                                    trailingIcon = if (query.isNotEmpty()) {
                                        {
                                            IconButton(onClick = { query = "" }, modifier = Modifier.size(48.dp)) {
                                                Icon(Icons.Filled.Close, contentDescription = "清空搜索")
                                            }
                                        }
                                    } else null,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    item(key = "mood-all") {
                                        FilterChip(
                                            selected = selectedMood == null,
                                            onClick = { selectedMood = null },
                                            label = { Text("全部") },
                                            colors = chipColors,
                                            modifier = Modifier.heightIn(min = 40.dp),
                                        )
                                    }
                                    items(moodOptions, key = { "mood-$it" }) { mood ->
                                        FilterChip(
                                            selected = selectedMood == mood,
                                            onClick = { selectedMood = if (selectedMood == mood) null else mood },
                                            label = { Text(mood) },
                                            colors = chipColors,
                                            modifier = Modifier.heightIn(min = 40.dp),
                                        )
                                    }
                                }
                                if (allTags.isNotEmpty()) {
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        items(allTags, key = { "tag-$it" }) { tag ->
                                            FilterChip(
                                                selected = selectedTag == tag,
                                                onClick = { selectedTag = if (selectedTag == tag) null else tag },
                                                label = { Text("#$tag") },
                                                colors = chipColors,
                                                modifier = Modifier.heightIn(min = 38.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (filtered.isEmpty()) {
                            item(key = "empty") {
                                Column(
                                    Modifier.fillMaxWidth().padding(vertical = 48.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    InkSeal("随", sealSize = 48.dp, color = InkTone.jade)
                                    Text(
                                        if (entries.isEmpty()) "今天想记点什么？" else "没有符合条件的记录",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = InkTone.text,
                                    )
                                    Text(
                                        if (entries.isEmpty()) "写下的心情与片段只属于你，可随时导出为 Markdown。" else "试试调整心情、标签或搜索关键词。",
                                        style = InkText.caption,
                                        color = InkTone.soft,
                                    )
                                    if (entries.isEmpty()) {
                                        OutlinedButton(
                                            onClick = {
                                                editorSession = JournalEditorSession(scope = currentScope, targetId = null, snapshot = null)
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        ) {
                                            Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("记一笔")
                                        }
                                    }
                                }
                            }
                        } else {
                            itemsIndexed(filtered, key = { _, item -> "journal-${item.scope}-${item.id}" }) { index, item ->
                                JournalEntryCard(
                                    entry = item,
                                    modifier = Modifier.inkReveal(index.coerceAtMost(8)),
                                    onClick = {
                                        if (item.scope == TokenStore.state.value.dataScope) {
                                            editorSession = JournalEditorSession(scope = item.scope, targetId = item.id, snapshot = item)
                                        }
                                    },
                                    onCopy = {
                                        val md = prepareScopedJournalExport(listOf(item), item.scope, TokenStore.state.value.dataScope)
                                        if (md == null) {
                                            onNotice("账号已切换，请刷新后重试")
                                        } else {
                                            copyMarkdownToClipboard(context, md)
                                            onNotice("已复制这条记录为 Markdown")
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JournalEntryCard(
    entry: JournalSnapshotEntity,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onCopy: () -> Unit,
) {
    val tags = remember(entry.tagsJson) { JournalRules.parseTagsJson(entry.tagsJson) }
    val moodColor = moodToneColor(entry.mood)
    val press = rememberInkPress()
    val shape = RoundedCornerShape(16.dp)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .inkPressScale(press)
            .clip(shape)
            .inkPressClick(press, onClick = onClick),
        shape = shape,
        color = InkTone.raised,
        border = BorderStroke(1.dp, InkTone.hairline.copy(alpha = 0.7f)),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(entry.entryDate, style = InkText.caption.copy(fontWeight = FontWeight.SemiBold), color = InkTone.soft)
                entry.mood?.takeIf { it.isNotBlank() }?.let { mood ->
                    Spacer(Modifier.width(8.dp))
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(moodColor.inkTint())
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(mood, style = InkText.caption.copy(fontWeight = FontWeight.SemiBold), color = moodColor, maxLines = 1)
                    }
                }
                if (entry.id < 0) {
                    Spacer(Modifier.width(8.dp))
                    Text("待同步", style = InkText.caption, color = InkTone.faint)
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onCopy, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = "复制 Markdown", tint = InkTone.soft, modifier = Modifier.size(16.dp))
                }
            }
            Text(
                text = entry.content,
                style = MaterialTheme.typography.bodyMedium,
                color = InkTone.text,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(end = 8.dp),
            )
            if (tags.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.padding(end = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    tags.forEach { tag ->
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(InkTone.sunk)
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            Text("#$tag", style = InkText.caption, color = InkTone.soft, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}
