package com.oriva.feature.plan

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.oriva.app.api.JournalExportItem
import com.oriva.app.api.JournalRules
import com.oriva.app.record.entity.JournalSnapshotEntity
import com.oriva.design.FormIssue
import com.oriva.design.InkHue
import com.oriva.design.InkTone
import com.oriva.design.color

internal data class ScopedJournalsState(
    val scope: String = "",
    val entries: List<JournalSnapshotEntity> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
)

internal data class JournalEditorSession(
    val scope: String,
    val targetId: Long?,
    val snapshot: JournalSnapshotEntity?,
)

internal fun visibleJournalsForScope(state: ScopedJournalsState, activeScope: String): List<JournalSnapshotEntity> =
    if (state.scope == activeScope) state.entries.filter { it.scope == activeScope } else emptyList()

internal fun canCommitJournalInScope(
    editorScope: String,
    activeScope: String,
    snapshot: JournalSnapshotEntity? = null,
): Boolean = editorScope == activeScope && (snapshot == null || snapshot.scope == activeScope)

internal fun prepareScopedJournalExport(
    items: List<JournalSnapshotEntity>,
    expectedScope: String,
    activeScope: String,
): String? {
    if (expectedScope != activeScope || items.isEmpty() || items.any { it.scope != activeScope }) return null
    val exportItems = items.map {
        JournalExportItem(
            id = it.id,
            entryDate = it.entryDate,
            mood = it.mood,
            tags = JournalRules.parseTagsJson(it.tagsJson),
            content = it.content,
        )
    }
    val scopeLabel = if (activeScope == "local\nlocal") "本地游客模式" else "个人空间"
    return JournalRules.exportMarkdown(exportItems, scopeLabel = scopeLabel)
}

internal fun filterJournalEntries(
    entries: List<JournalSnapshotEntity>,
    mood: String? = null,
    tag: String? = null,
    query: String = "",
): List<JournalSnapshotEntity> {
    val needle = query.trim().lowercase()
    return entries
        .filter { it.status == 1 }
        .filter { mood == null || it.mood == mood }
        .filter { row ->
            val tags = JournalRules.parseTagsJson(row.tagsJson)
            (tag == null || tag in tags) &&
                (needle.isEmpty() ||
                    row.content.lowercase().contains(needle) ||
                    row.mood.orEmpty().lowercase().contains(needle) ||
                    row.entryDate.lowercase().contains(needle) ||
                    tags.any { it.lowercase().contains(needle) })
        }
        .sortedWith(compareByDescending<JournalSnapshotEntity> { it.entryDate }.thenByDescending { it.id })
}

internal fun distinctJournalTags(entries: List<JournalSnapshotEntity>): List<String> =
    entries.asSequence()
        .filter { it.status == 1 }
        .flatMap { JournalRules.parseTagsJson(it.tagsJson).asSequence() }
        .distinct()
        .toList()

internal fun journalFormIssues(entryDate: String, mood: String?, tags: List<String>, content: String): List<FormIssue> {
    val issues = mutableListOf<FormIssue>()
    if (!JournalRules.isValidIsoDate(entryDate)) {
        issues += FormIssue("date", "请选择有效日期")
    }
    if (content.isBlank()) {
        issues += FormIssue("content", "请填写日常记录内容")
    } else if (runCatching { JournalRules.normalizeContent(content) }.isFailure) {
        issues += FormIssue("content", "正文长度不能超过 10000 字且不能含控制字符")
    }
    if (mood != null && runCatching { JournalRules.normalizeMood(mood) }.isFailure) {
        issues += FormIssue("mood", "心情长度不能超过 24 字且不能含控制字符")
    }
    if (runCatching { JournalRules.normalizeTags(tags) }.isFailure) {
        issues += FormIssue("tags", "标签最多 8 个，每个不超过 20 字")
    }
    return issues
}

@Composable
internal fun moodToneColor(mood: String?): Color = when (mood) {
    "平静" -> InkTone.jade
    "开心", "充实" -> InkTone.vermilion
    "专注" -> InkHue.study.color()
    "疲惫" -> InkTone.brass
    "焦虑" -> InkTone.indigo
    else -> InkTone.soft
}

internal fun createSensitiveMarkdownClip(markdown: String): ClipData =
    ClipData.newPlainText("知序日常记录", markdown).apply {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            description.extras = PersistableBundle().apply {
                val extraKey = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ClipDescription.EXTRA_IS_SENSITIVE
                } else {
                    "android.content.extra.IS_SENSITIVE"
                }
                putBoolean(extraKey, true)
            }
        }
    }

internal fun copyMarkdownToClipboard(context: Context, markdown: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    clipboard?.setPrimaryClip(createSensitiveMarkdownClip(markdown))
}
