package com.oriva.feature.plan

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.oriva.app.record.entity.JournalSnapshotEntity
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.inkTint

private val TODAY_QUICK_MOODS = listOf("平静", "专注", "愉悦", "充实")

private fun scopeBoundStringSaver(expectedScope: String, fallback: String) =
    androidx.compose.runtime.saveable.listSaver<String, String>(
        save = { value -> listOf(expectedScope, value) },
        restore = { saved -> if (saved.size >= 2 && saved[0] == expectedScope) saved[1] else fallback },
    )

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TodayJournalNoteSection(
    journals: List<JournalSnapshotEntity>,
    activeScope: String,
    selectedDate: String,
    todayKey: String,
    saving: Boolean,
    onSaveQuickEntry: (mood: String?, content: String, onSuccess: () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
    onOpenHistory: () -> Unit = {},
    onEditEntry: (Long) -> Unit = {},
) {
    val dayEntries = remember(journals, selectedDate, activeScope) {
        journals.filter { it.status == 1 && it.entryDate == selectedDate && (activeScope.isEmpty() || it.scope == activeScope) }
            .sortedByDescending { it.id }
    }
    var composerExpanded by remember(activeScope, selectedDate) { mutableStateOf(false) }
    var focusOnExpand by remember(activeScope, selectedDate) { mutableStateOf(false) }
    var draftText by rememberSaveable(
        activeScope,
        selectedDate,
        stateSaver = scopeBoundStringSaver(activeScope, ""),
    ) { mutableStateOf("") }
    var selectedMood by rememberSaveable(
        activeScope,
        selectedDate,
        stateSaver = scopeBoundStringSaver(activeScope, "平静"),
    ) { mutableStateOf("平静") }
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(composerExpanded) {
        if (composerExpanded && focusOnExpand) {
            focusOnExpand = false
            focusRequester.requestFocus()
            keyboardController?.show()
        }
    }
    val showComposer = dayEntries.isEmpty() || composerExpanded
    val heading = if (selectedDate == todayKey) "今日记录" else "${selectedDate.takeLast(5).replace('-', '.')} 记录"

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = heading,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = InkTone.text,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                TextButton(
                    onClick = onOpenHistory,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "全部",
                        style = InkText.caption,
                        color = InkTone.soft,
                    )
                }
                if (dayEntries.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            if (composerExpanded) {
                                focusManager.clearFocus()
                                keyboardController?.hide()
                                composerExpanded = false
                            } else {
                                focusOnExpand = true
                                composerExpanded = true
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = if (composerExpanded) "收起" else "记一笔",
                            style = InkText.caption.copy(fontWeight = FontWeight.SemiBold),
                            color = InkTone.jade,
                        )
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(InkTone.hairline))
        Spacer(Modifier.height(10.dp))

        if (dayEntries.isNotEmpty()) {
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                dayEntries.forEach { entry ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(androidx.compose.foundation.layout.IntrinsicSize.Min)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onEditEntry(entry.id) }
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .width(2.5.dp)
                                .fillMaxHeight()
                                .padding(vertical = 3.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(InkTone.jade),
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            entry.mood?.takeIf { it.isNotBlank() }?.let { mood ->
                                Text(
                                    text = mood,
                                    style = InkText.caption.copy(fontWeight = FontWeight.SemiBold),
                                    color = InkTone.jade,
                                )
                            }
                            Text(
                                text = entry.content,
                                style = MaterialTheme.typography.bodyMedium,
                                color = InkTone.text,
                                maxLines = 8,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            if (showComposer) {
                Spacer(Modifier.height(10.dp))
            }
        }

        if (showComposer) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(InkTone.raised.copy(alpha = 0.72f))
                    .border(0.5.dp, InkTone.hairline.copy(alpha = 0.7f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TODAY_QUICK_MOODS.forEach { mood ->
                        val picked = selectedMood == mood
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (picked) InkTone.jade.inkTint() else Color.Transparent,
                            border = BorderStroke(0.5.dp, if (picked) InkTone.jade else InkTone.hairline),
                            modifier = Modifier
                                .heightIn(min = 36.dp)
                                .clickable(enabled = !saving) { selectedMood = mood },
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = mood,
                                    style = InkText.caption.copy(fontWeight = if (picked) FontWeight.SemiBold else FontWeight.Normal),
                                    color = if (picked) InkTone.jade else InkTone.soft,
                                )
                            }
                        }
                    }
                }
                BasicTextField(
                    value = draftText,
                    onValueChange = { if (it.length <= 10_000) draftText = it },
                    enabled = !saving,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = InkTone.text),
                    cursorBrush = SolidColor(InkTone.jade),
                    modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                    decorationBox = { innerTextField ->
                        Box(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            if (draftText.isEmpty()) {
                                Text(
                                    text = if (selectedDate == todayKey) "写下今天此刻的一件小事、心情或想法…" else "补充这一天的记录…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = InkTone.faint,
                                )
                            }
                            innerTextField()
                        }
                    },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val canSave = !saving && draftText.isNotBlank()
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (canSave) InkTone.jade else InkTone.sunk,
                        modifier = Modifier
                            .heightIn(min = 38.dp)
                            .clickable(enabled = canSave, role = Role.Button) {
                                val text = draftText.trim()
                                if (text.isNotEmpty()) {
                                    onSaveQuickEntry(selectedMood, text) {
                                        draftText = ""
                                        composerExpanded = false
                                        focusManager.clearFocus()
                                        keyboardController?.hide()
                                    }
                                }
                            }
                            .semantics { role = Role.Button; contentDescription = "保存今日记录" },
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = if (saving) "保存中…" else "记下",
                                style = InkText.caption.copy(fontWeight = FontWeight.SemiBold),
                                color = if (canSave) InkTone.onAccent else InkTone.faint,
                            )
                        }
                    }
                }
            }
        }
    }
}
