package com.oriva.feature.plan

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.oriva.app.api.JournalRules
import com.oriva.app.record.entity.JournalSnapshotEntity
import com.oriva.design.InkFullScreenPage
import com.oriva.design.InkSaveBar
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.PickerField
import com.oriva.design.PlanDatePicker
import com.oriva.design.inkFormField
import com.oriva.design.inkTint
import com.oriva.design.rememberInkFormTargets
import com.oriva.design.saveBarHint
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun JournalEditorSheet(
    editorScope: String,
    current: JournalSnapshotEntity?,
    suggestedTags: List<String> = emptyList(),
    saving: Boolean = false,
    onDismiss: () -> Unit,
    onCopySingle: ((JournalSnapshotEntity) -> Unit)? = null,
    onSave: (entryDate: String, mood: String?, tags: List<String>, content: String) -> Unit,
    onDelete: (() -> Unit)? = null,
) {
    val today = remember { SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) }
    val draftKey = Triple(editorScope, current?.id, current?.scope)
    var entryDate by remember(draftKey) { mutableStateOf(current?.entryDate ?: today) }
    var mood by remember(draftKey) { mutableStateOf(current?.mood) }
    var tags by remember(draftKey) { mutableStateOf(JournalRules.parseTagsJson(current?.tagsJson)) }
    var tagInput by remember(draftKey) { mutableStateOf("") }
    var tagError by remember(draftKey) { mutableStateOf<String?>(null) }
    var content by remember(draftKey) { mutableStateOf(current?.content.orEmpty()) }

    var showDatePicker by remember(draftKey) { mutableStateOf(false) }
    var confirmDelete by remember(draftKey) { mutableStateOf(false) }
    var attempted by remember(draftKey) { mutableStateOf(false) }

    val issues = journalFormIssues(entryDate, mood, tags, content)
    val shownIssues = if (attempted) issues else emptyList()
    val targets = rememberInkFormTargets()
    val scope = rememberCoroutineScope()
    val revealFirst: () -> Unit = { issues.firstOrNull()?.let { scope.launch { targets.reveal(it.field) } } }

    if (showDatePicker) {
        PlanDatePicker(
            title = "记录日期",
            initialIsoDate = entryDate,
            onConfirm = { entryDate = it; showDatePicker = false },
            onDismiss = { showDatePicker = false },
        )
    }

    InkFullScreenPage(onDismissRequest = { if (!saving) onDismiss() }) {
        if (confirmDelete && onDelete != null) {
            AlertDialog(
                onDismissRequest = { if (!saving) confirmDelete = false },
                title = { Text("删除这条日常记录？") },
                text = { Text("删除后将从列表移除并同步到云端，无法撤销。") },
                confirmButton = {
                    TextButton(
                        enabled = !saving,
                        onClick = { confirmDelete = false; onDelete() },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("确认删除", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !saving,
                        onClick = { confirmDelete = false },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("取消")
                    }
                },
            )
        }

        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).imePadding()) {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                navigationIcon = {
                    IconButton(onClick = { if (!saving) onDismiss() }, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                title = { Text(if (current == null) "写一条" else "编辑日常") },
                actions = {
                    if (current != null && onCopySingle != null) {
                        IconButton(onClick = { onCopySingle(current) }, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Outlined.ContentCopy, contentDescription = "复制 Markdown")
                        }
                    }
                    if (current != null && onDelete != null) {
                        IconButton(
                            enabled = !saving,
                            onClick = { confirmDelete = true },
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(Icons.Outlined.DeleteOutline, contentDescription = "删除记录", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                },
            )

            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                PickerField(
                    title = "日期",
                    value = entryDate,
                    modifier = Modifier.inkFormField(targets, "date"),
                    onClick = { showDatePicker = true },
                )

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("心情（可选）", style = InkText.eyebrow, color = InkTone.soft)
                    val allMoodChoices = remember(draftKey) {
                        (JournalRules.PRESET_MOODS + listOfNotNull(current?.mood?.takeIf { it.isNotBlank() })).distinct()
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().inkFormField(targets, "mood"),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        allMoodChoices.forEach { option ->
                            val selected = mood == option
                            val tone = moodToneColor(option)
                            FilterChip(
                                selected = selected,
                                onClick = { mood = if (selected) null else option },
                                label = { Text(option) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = tone.inkTint(),
                                    selectedLabelColor = tone,
                                ),
                                modifier = Modifier.heightIn(min = 44.dp),
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier.fillMaxWidth().inkFormField(targets, "tags"),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("标签（可选）", style = InkText.eyebrow, color = InkTone.soft, modifier = Modifier.weight(1f))
                        Text("${tags.size} / ${JournalRules.MAX_TAGS_COUNT}", style = InkText.caption, color = InkTone.soft)
                    }
                    if (tags.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            tags.forEach { tag ->
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = InkTone.raised,
                                    border = BorderStroke(1.dp, InkTone.hairline),
                                    modifier = Modifier.clickable {
                                        tags = tags.filterNot { it == tag }
                                        tagError = null
                                    },
                                ) {
                                    Row(
                                        Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text("#$tag", style = InkText.caption, color = InkTone.text)
                                        Icon(Icons.Filled.Close, contentDescription = "移除标签 $tag", modifier = Modifier.size(14.dp), tint = InkTone.soft)
                                    }
                                }
                            }
                        }
                    }
                    fun appendTag(raw: String) {
                        val candidate = raw.trim()
                        if (candidate.isEmpty()) return
                        val next = tags + candidate
                        val check = runCatching { JournalRules.normalizeTags(next) }
                        if (check.isSuccess) {
                            tags = check.getOrThrow()
                            tagInput = ""
                            tagError = null
                        } else {
                            tagError = "标签最多 8 个，每个不超过 20 字且不含控制字符"
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = tagInput,
                            onValueChange = { value ->
                                tagError = null
                                if (value.contains(',') || value.contains('，') || value.contains('\n')) {
                                    value.split(',', '，', '\n').forEach { appendTag(it) }
                                } else {
                                    tagInput = value
                                }
                            },
                            placeholder = { Text("输入标签，最多 20 字") },
                            singleLine = true,
                            isError = tagError != null,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            onClick = { appendTag(tagInput) },
                            enabled = tagInput.isNotBlank() && tags.size < JournalRules.MAX_TAGS_COUNT,
                            modifier = Modifier.heightIn(min = 52.dp),
                        ) {
                            Text("添加")
                        }
                    }
                    tagError?.let { msg ->
                        Text(msg, style = InkText.caption, color = MaterialTheme.colorScheme.error)
                    }
                    val unusedSuggestions = remember(suggestedTags, tags) {
                        suggestedTags.filterNot { it in tags }.take(6)
                    }
                    if (unusedSuggestions.isNotEmpty() && tags.size < JournalRules.MAX_TAGS_COUNT) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(unusedSuggestions, key = { "suggest-$it" }) { tag ->
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(InkTone.sunk)
                                        .clickable { appendTag(tag) }
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                ) {
                                    Text("+ #$tag", style = InkText.caption, color = InkTone.soft)
                                }
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("正文", style = InkText.eyebrow, color = InkTone.soft, modifier = Modifier.weight(1f))
                        Text("${content.length} / ${JournalRules.MAX_CONTENT_LENGTH}", style = InkText.caption, color = InkTone.soft)
                    }
                    val contentIssue = shownIssues.firstOrNull { it.field == "content" }
                    OutlinedTextField(
                        value = content,
                        onValueChange = { content = it },
                        placeholder = { Text("记下今天发生的事、感受或一点想法…") },
                        isError = contentIssue != null,
                        supportingText = contentIssue?.let { issue -> { Text(issue.message) } },
                        minLines = 6,
                        maxLines = 14,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp)
                            .inkFormField(targets, "content", focusable = true),
                    )
                }
                Spacer(Modifier.height(12.dp))
            }

            InkSaveBar(
                label = "保存记录",
                busy = saving,
                hint = saveBarHint(shownIssues),
                onHint = revealFirst,
                onClick = {
                    attempted = true
                    if (issues.isNotEmpty()) {
                        revealFirst()
                    } else {
                        onSave(entryDate, mood, tags, content)
                    }
                },
            )
        }
    }
}
