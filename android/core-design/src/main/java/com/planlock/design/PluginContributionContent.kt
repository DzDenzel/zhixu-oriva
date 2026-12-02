package com.planlock.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.planlock.plugin.BoundPluginContribution
import com.planlock.plugin.ContributionTone
import com.planlock.plugin.PluginActionEvent
import com.planlock.plugin.PluginCapability
import com.planlock.plugin.PluginContribution
import com.planlock.plugin.PluginInlineBadge
import com.planlock.plugin.visibleContributions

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
    if (visible.isEmpty()) return
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            visible.forEach { bound ->
                when (val item = bound.contribution) {
                    // Form sections belong to the dedicated plan editor renderer, never detail slots.
                    is PluginContribution.FormSection -> Unit
                    is PluginContribution.StatusLine -> PluginStatusLineRow(item, granted)
                    is PluginContribution.ActionRow -> Button(onClick = { onAction(bound, item) }, enabled = actionsEnabled) { Text(item.label) }
                    is PluginContribution.CapabilityRequest -> if (item.capabilityId !in granted) {
                        Text(item.reason, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Button(onClick = { onRequest(bound, item) }) { Text("要求授权") }
                    }
                    is PluginContribution.Badge -> PluginBadgePill(item.text, item.tone)
                    else -> Unit
                }
            }
        }
    }
}

/**
 * Contract v3 通用插槽渲染器：支持 Checklist / QuickCapture / NoteCards / Badge / StatusLine / ActionRow / CapabilityRequest。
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
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        visible.forEach { bound ->
            when (val item = bound.contribution) {
                is PluginContribution.FormSection,
                is PluginContribution.AssistantTool -> Unit
                is PluginContribution.Badge -> PluginBadgePill(item.text, item.tone)
                is PluginContribution.StatusLine -> {
                    InkSlotCard {
                        PluginStatusLineRow(item, granted)
                    }
                }
                is PluginContribution.ActionRow -> {
                    InkSlotCard {
                        Button(
                            onClick = { onEvent(bound, PluginActionEvent(actionId = item.actionId)) },
                            enabled = actionsEnabled,
                        ) { Text(item.label) }
                    }
                }
                is PluginContribution.CapabilityRequest -> if (item.capabilityId !in granted) {
                    InkSlotCard {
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
private fun InkSlotCard(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = InkTone.raised,
        border = BorderStroke(0.5.dp, InkTone.hairline),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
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
        ContributionTone.ACTIVE -> InkHue.sport.tint() to InkHue.sport.color()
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
    InkSlotCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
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
        if (checklist.allowAdd) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = draftText,
                    onValueChange = { if (it.length <= 200) draftText = it },
                    placeholder = { Text("添加一项…", color = InkTone.faint) },
                    singleLine = true,
                    enabled = enabled,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        val trimmed = draftText.trim()
                        if (trimmed.isNotEmpty()) {
                            draftText = ""
                            onEvent(
                                bound,
                                PluginActionEvent(actionId = checklist.addEvent, value = trimmed),
                            )
                        }
                    },
                    enabled = enabled && draftText.isNotBlank(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("添加")
                }
            }
        }
        if (checklist.items.isEmpty()) {
            Text("暂无条目", style = InkText.caption, color = InkTone.faint)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                checklist.items.forEach { entry ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = entry.checked,
                            enabled = enabled,
                            onCheckedChange = { checked ->
                                onEvent(
                                    bound,
                                    PluginActionEvent(
                                        actionId = checklist.toggleEvent,
                                        itemId = entry.id,
                                        value = checked.toString(),
                                    ),
                                )
                            },
                        )
                        Text(
                            text = entry.text,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                textDecoration = if (entry.checked) TextDecoration.LineThrough else TextDecoration.None,
                            ),
                            color = if (entry.checked) InkTone.faint else InkTone.text,
                            modifier = Modifier.weight(1f),
                        )
                        val actionEvent = checklist.itemActionEvent
                        if (actionEvent != null && !entry.actionLabel.isNullOrBlank()) {
                            TextButton(
                                enabled = enabled,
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
                                Text(entry.actionLabel!!, maxLines = 1)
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
                                modifier = Modifier.size(36.dp),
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

@Composable
private fun PluginQuickCaptureCard(
    bound: BoundPluginContribution,
    capture: PluginContribution.QuickCapture,
    enabled: Boolean,
    onEvent: (BoundPluginContribution, PluginActionEvent) -> Unit,
) {
    var draftText by rememberSaveable(bound.pluginId, capture.id) { mutableStateOf("") }
    InkSlotCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = draftText,
                onValueChange = { if (it.length <= 1000) draftText = it },
                placeholder = { Text(capture.placeholder, color = InkTone.faint) },
                enabled = enabled,
                singleLine = false,
                maxLines = 3,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    val trimmed = draftText.trim()
                    if (trimmed.isNotEmpty()) {
                        draftText = ""
                        onEvent(bound, PluginActionEvent(actionId = capture.submitEvent, value = trimmed))
                    }
                },
                enabled = enabled && draftText.isNotBlank(),
                modifier = Modifier.heightIn(min = 44.dp),
            ) {
                Text(capture.submitLabel)
            }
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
    InkSlotCard {
        section.title?.takeIf { it.isNotBlank() }?.let { title ->
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = InkTone.text)
        }
        if (section.notes.isEmpty()) {
            Text("暂无便签", style = InkText.caption, color = InkTone.faint)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                section.notes.forEach { note ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = if (note.pinned) InkTone.vermilion.inkTint() else InkTone.sunk.copy(alpha = 0.45f),
                        border = BorderStroke(0.5.dp, if (note.pinned) InkTone.vermilion.copy(alpha = 0.25f) else InkTone.hairline),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(note.text, style = MaterialTheme.typography.bodyMedium, color = InkTone.text)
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
                                            modifier = Modifier.size(32.dp),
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
                                            modifier = Modifier.size(32.dp),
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
}
