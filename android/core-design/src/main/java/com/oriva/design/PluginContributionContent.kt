package com.oriva.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.oriva.plugin.BoundPluginContribution
import com.oriva.plugin.ContributionTone
import com.oriva.plugin.PluginActionEvent
import com.oriva.plugin.PluginCapability
import com.oriva.plugin.PluginContribution
import com.oriva.plugin.PluginInlineBadge
import com.oriva.plugin.visibleContributions

/** Only host-owned closed shapes render; no plugin Compose/View callback crosses the slot. */
@Composable
fun PluginContributionContent(
    items: List<BoundPluginContribution>,
    granted: Set<PluginCapability>,
    onAction: (BoundPluginContribution, PluginContribution.ActionRow) -> Unit,
    onRequest: (BoundPluginContribution, PluginContribution.CapabilityRequest) -> Unit,
    actionsEnabled: Boolean = true,
) {
    val visible = visibleContributions(items, granted)
    val renderable = visible.filterNot {
        it.contribution is PluginContribution.FormSection || it.contribution is PluginContribution.AssistantTool
    }
    if (renderable.isEmpty()) return
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "扩展辅助",
                style = MaterialTheme.typography.titleSmall,
                color = InkTone.soft,
            )
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(InkTone.hairline))
        }
        renderable.forEach { bound ->
            when (val item = bound.contribution) {
                is PluginContribution.StatusLine -> PluginStatusLineRow(item, granted)
                is PluginContribution.ActionRow -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(InkTone.raised.copy(alpha = 0.72f))
                            .border(0.5.dp, InkTone.hairline, RoundedCornerShape(12.dp))
                            .clickable(enabled = actionsEnabled, role = Role.Button) { onAction(bound, item) }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = item.label,
                            style = MaterialTheme.typography.titleSmall,
                            color = if (actionsEnabled) InkTone.text else InkTone.faint,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.width(8.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "执行",
                                style = InkText.caption,
                                color = if (actionsEnabled) InkTone.jade else InkTone.faint,
                            )
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = null,
                                tint = if (actionsEnabled) InkTone.soft else InkTone.faint,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
                is PluginContribution.CapabilityRequest -> if (item.capabilityId !in granted) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(InkTone.raised.copy(alpha = 0.72f))
                            .border(0.5.dp, InkTone.hairline, RoundedCornerShape(12.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(item.reason, color = InkTone.soft, style = MaterialTheme.typography.bodySmall)
                        Button(onClick = { onRequest(bound, item) }, enabled = actionsEnabled) { Text("要求授权") }
                    }
                }
                is PluginContribution.Badge -> PluginBadgePill(item.text, item.tone)
                else -> Unit
            }
        }
    }
}

/**
 * Contract v3 通用插槽渲染器：无边框轻账页质感，对照 Apple Reminders 圆形勾选与轻盈留白。
 * 空列表直接 return，绝不占用任何像素。
 */
@Composable
fun PluginSlotSection(
    items: List<BoundPluginContribution>,
    granted: Set<PluginCapability>,
    onEvent: (BoundPluginContribution, PluginActionEvent) -> Unit,
    onRequest: (BoundPluginContribution, PluginContribution.CapabilityRequest) -> Unit = { _, _ -> },
    actionsEnabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val visible = visibleContributions(items, granted)
    if (visible.isEmpty()) return
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        visible.forEach { bound ->
            when (val item = bound.contribution) {
                is PluginContribution.FormSection,
                is PluginContribution.AssistantTool -> Unit
                is PluginContribution.Badge -> PluginBadgePill(item.text, item.tone)
                is PluginContribution.StatusLine -> {
                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        PluginStatusLineRow(item, granted)
                    }
                }
                is PluginContribution.ActionRow -> {
                    Button(
                        onClick = { onEvent(bound, PluginActionEvent(actionId = item.actionId)) },
                        enabled = actionsEnabled,
                    ) { Text(item.label) }
                }
                is PluginContribution.CapabilityRequest -> if (item.capabilityId !in granted) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(InkTone.raised.copy(alpha = 0.7f))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(item.reason, color = InkTone.soft, style = MaterialTheme.typography.bodySmall)
                        Button(onClick = { onRequest(bound, item) }, enabled = actionsEnabled) { Text("要求授权") }
                    }
                }
                is PluginContribution.Checklist -> PluginChecklistCard(
                    bound = bound,
                    checklist = item,
                    enabled = actionsEnabled,
                    onEvent = onEvent,
                )
                is PluginContribution.QuickCapture -> PluginQuickCaptureCard(
                    bound = bound,
                    capture = item,
                    enabled = actionsEnabled,
                    onEvent = onEvent,
                )
                is PluginContribution.NoteCards -> PluginNoteCardsSection(
                    bound = bound,
                    section = item,
                    enabled = actionsEnabled,
                    onEvent = onEvent,
                )
            }
        }
    }
}

@Composable
private fun PluginStatusLineRow(item: PluginContribution.StatusLine, granted: Set<PluginCapability>) {
    val available = item.requiresCapability == null || item.requiresCapability in granted
    val tone = if (available) item.tone else ContributionTone.WARN
    Text(
        text = if (available) item.text else item.unavailableText.orEmpty(),
        color = when (tone) {
            ContributionTone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
            ContributionTone.ACTIVE -> MaterialTheme.colorScheme.primary
            ContributionTone.WARN -> MaterialTheme.colorScheme.error
        },
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
fun PluginBadgePill(text: String, tone: ContributionTone) {
    val (bg, fg) = when (tone) {
        ContributionTone.NEUTRAL -> InkTone.sunk to InkTone.soft
        ContributionTone.ACTIVE -> InkTone.jade.inkTint() to InkTone.jade
        ContributionTone.WARN -> InkTone.vermilion.inkTint() to InkTone.vermilion
    }
    Surface(shape = RoundedCornerShape(999.dp), color = bg) {
        Text(
            text = text,
            color = fg,
            style = InkText.caption.copy(fontWeight = FontWeight.Medium),
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PluginChecklistCard(
    bound: BoundPluginContribution,
    checklist: PluginContribution.Checklist,
    enabled: Boolean,
    onEvent: (BoundPluginContribution, PluginActionEvent) -> Unit,
) {
    var draftText by rememberSaveable(bound.pluginId, checklist.id) { mutableStateOf("") }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = checklist.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = InkTone.text,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            checklist.badge?.let { badge: PluginInlineBadge ->
                Spacer(Modifier.width(8.dp))
                PluginBadgePill(badge.text, badge.tone)
            }
        }
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(InkTone.hairline))
        Spacer(Modifier.height(8.dp))

        if (checklist.items.isEmpty()) {
            Text(
                text = if (checklist.allowAdd) "在下方记下第一件无闹钟轻单" else "暂无轻单，可在「扩展」中添加",
                style = InkText.caption,
                color = InkTone.faint,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        } else {
            Column(modifier = Modifier.fillMaxWidth()) {
                checklist.items.forEachIndexed { index, entry ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 46.dp)
                            .clickable(
                                enabled = enabled,
                                role = Role.Checkbox,
                            ) {
                                onEvent(
                                    bound,
                                    PluginActionEvent(
                                        actionId = checklist.toggleEvent,
                                        itemId = entry.id,
                                        value = (!entry.checked).toString(),
                                    ),
                                )
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .semantics {
                                    contentDescription = if (entry.checked) "取消勾选 ${entry.text}" else "勾选完成 ${entry.text}"
                                },
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(21.dp)
                                    .clip(CircleShape)
                                    .background(if (entry.checked) InkTone.jade else androidx.compose.ui.graphics.Color.Transparent)
                                    .border(
                                        width = if (entry.checked) 0.dp else 1.5.dp,
                                        color = if (entry.checked) InkTone.jade else InkTone.soft.copy(alpha = 0.7f),
                                        shape = CircleShape,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (entry.checked) {
                                    Icon(
                                        imageVector = Icons.Filled.Check,
                                        contentDescription = null,
                                        tint = InkTone.onAccent,
                                        modifier = Modifier.size(13.dp),
                                    )
                                }
                            }
                        }
                        Text(
                            text = entry.text,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                textDecoration = if (entry.checked) TextDecoration.LineThrough else TextDecoration.None,
                            ),
                            color = if (entry.checked) InkTone.faint else InkTone.text,
                            modifier = Modifier.weight(1f).padding(end = 4.dp),
                        )
                        val actionEvent = checklist.itemActionEvent
                        if (actionEvent != null && !entry.actionLabel.isNullOrBlank()) {
                            TextButton(
                                enabled = enabled,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                onClick = {
                                    onEvent(
                                        bound,
                                        PluginActionEvent(
                                            actionId = actionEvent,
                                            itemId = entry.id,
                                            payload = entry.actionPayload,
                                        ),
                                    )
                                },
                            ) {
                                Text(entry.actionLabel!!, style = InkText.caption, maxLines = 1)
                            }
                        }
                        val deleteEvent = checklist.deleteEvent
                        if (deleteEvent != null) {
                            IconButton(
                                enabled = enabled,
                                onClick = {
                                    onEvent(
                                        bound,
                                        PluginActionEvent(actionId = deleteEvent, itemId = entry.id),
                                    )
                                },
                                modifier = Modifier.size(44.dp),
                            ) {
                                Icon(Icons.Filled.Close, contentDescription = "删除", tint = InkTone.faint, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                    if (index < checklist.items.lastIndex) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(start = 34.dp)
                                .height(0.5.dp)
                                .background(InkTone.hairline.copy(alpha = 0.85f)),
                        )
                    }
                }
            }
        }

        if (checklist.allowAdd) {
            fun submitNewItem(dismissIfBlank: Boolean = false) {
                val trimmed = draftText.trim()
                if (trimmed.isNotEmpty() && enabled) {
                    draftText = ""
                    onEvent(
                        bound,
                        PluginActionEvent(actionId = checklist.addEvent, value = trimmed),
                    )
                } else if (dismissIfBlank) {
                    focusManager.clearFocus()
                    keyboardController?.hide()
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(InkTone.sunk.copy(alpha = 0.55f))
                    .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BasicTextField(
                    value = draftText,
                    onValueChange = { if (it.length <= 200) draftText = it },
                    enabled = enabled,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = InkTone.text),
                    cursorBrush = SolidColor(InkTone.jade),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submitNewItem(dismissIfBlank = true) }),
                    modifier = Modifier.weight(1f),
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (draftText.isEmpty()) {
                                Text("新增一项轻单…", style = MaterialTheme.typography.bodyMedium, color = InkTone.faint)
                            }
                            innerTextField()
                        }
                    },
                )
                val canSubmit = enabled && draftText.isNotBlank()
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .clickable(enabled = canSubmit, role = Role.Button) { submitNewItem() }
                        .semantics { contentDescription = "添加轻单" },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(if (canSubmit) InkTone.jade else InkTone.hairline),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = null,
                            tint = if (canSubmit) InkTone.onAccent else InkTone.faint,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PluginQuickCaptureCard(
    bound: BoundPluginContribution,
    capture: PluginContribution.QuickCapture,
    enabled: Boolean,
    onEvent: (BoundPluginContribution, PluginActionEvent) -> Unit,
) {
    var draftText by rememberSaveable(bound.pluginId, capture.id) { mutableStateOf("") }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(InkTone.sunk.copy(alpha = 0.55f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(modifier = Modifier.weight(1f).padding(vertical = 4.dp)) {
            if (draftText.isEmpty()) {
                Text(capture.placeholder, style = MaterialTheme.typography.bodyMedium, color = InkTone.faint)
            }
            BasicTextField(
                value = draftText,
                onValueChange = { if (it.length <= 1000) draftText = it },
                enabled = enabled,
                singleLine = false,
                maxLines = 3,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = InkTone.text),
                cursorBrush = SolidColor(InkTone.jade),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        TextButton(
            onClick = {
                val trimmed = draftText.trim()
                if (trimmed.isNotEmpty()) {
                    draftText = ""
                    onEvent(bound, PluginActionEvent(actionId = capture.submitEvent, value = trimmed))
                }
            },
            enabled = enabled && draftText.isNotBlank(),
        ) {
            Text(capture.submitLabel)
        }
    }
}

@Composable
private fun PluginNoteCardsSection(
    bound: BoundPluginContribution,
    section: PluginContribution.NoteCards,
    enabled: Boolean,
    onEvent: (BoundPluginContribution, PluginActionEvent) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        section.title?.takeIf { it.isNotBlank() }?.let { title ->
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = InkTone.text)
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(InkTone.hairline))
        }
        if (section.notes.isEmpty()) {
            Text("暂无内容", style = InkText.caption, color = InkTone.faint)
        } else {
            section.notes.forEach { note ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (note.pinned) InkTone.vermilion.inkTint() else InkTone.raised.copy(alpha = 0.65f))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(note.text, style = MaterialTheme.typography.bodyMedium, color = InkTone.text)
                    val hasFooter = !note.meta.isNullOrBlank() ||
                        (section.itemActionEvent != null && !note.actionLabel.isNullOrBlank()) ||
                        section.pinEvent != null ||
                        section.deleteEvent != null
                    if (hasFooter) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = note.meta.orEmpty(),
                                style = InkText.caption,
                                color = InkTone.soft,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val actionEvent = section.itemActionEvent
                                if (actionEvent != null && !note.actionLabel.isNullOrBlank()) {
                                    TextButton(
                                        enabled = enabled,
                                        onClick = {
                                            onEvent(
                                                bound,
                                                PluginActionEvent(
                                                    actionId = actionEvent,
                                                    itemId = note.id,
                                                    payload = note.actionPayload,
                                                ),
                                            )
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    ) {
                                        Text(note.actionLabel!!, style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                                val pinEvent = section.pinEvent
                                if (pinEvent != null) {
                                    IconButton(
                                        enabled = enabled,
                                        onClick = {
                                            onEvent(
                                                bound,
                                                PluginActionEvent(
                                                    actionId = pinEvent,
                                                    itemId = note.id,
                                                    value = (!note.pinned).toString(),
                                                ),
                                            )
                                        },
                                        modifier = Modifier.size(44.dp),
                                    ) {
                                        Icon(
                                            imageVector = if (note.pinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                                            contentDescription = if (note.pinned) "取消置顶" else "置顶",
                                            tint = if (note.pinned) InkTone.vermilion else InkTone.faint,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                }
                                val deleteEvent = section.deleteEvent
                                if (deleteEvent != null) {
                                    IconButton(
                                        enabled = enabled,
                                        onClick = {
                                            onEvent(
                                                bound,
                                                PluginActionEvent(actionId = deleteEvent, itemId = note.id),
                                            )
                                        },
                                        modifier = Modifier.size(44.dp),
                                    ) {
                                        Icon(Icons.Filled.Close, contentDescription = "删除", tint = InkTone.faint, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
