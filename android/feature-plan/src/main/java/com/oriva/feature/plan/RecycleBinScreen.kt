package com.oriva.feature.plan

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.oriva.app.api.ApiClient
import com.oriva.app.api.ConnectionStore
import com.oriva.app.api.TokenStore
import com.oriva.app.record.RecordStore
import com.oriva.app.record.entity.JournalSnapshotEntity
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.app.record.entity.ScheduleSnapshotEntity
import com.oriva.app.sync.AppSync
import com.oriva.design.ChoiceChips
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.PageAtmosphere
import com.oriva.design.orivaAtmosphere
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class RecycleBinFilter(val label: String) {
    ALL("全部"),
    PLANS("计划"),
    SCHEDULES("日程"),
    JOURNALS("日志"),
}

private sealed interface RecycleEntry {
    val key: String
    val kindLabel: String
    val title: String
    val subtitle: String
    val deletedAt: String?

    data class PlanItem(val entity: PlanSnapshotEntity) : RecycleEntry {
        override val key = "plan-${entity.id}"
        override val kindLabel = "计划"
        override val title = entity.name
        override val subtitle = "${entity.startTime} - ${entity.endTime}"
        override val deletedAt = entity.deletedAt
    }

    data class ScheduleItem(val entity: ScheduleSnapshotEntity) : RecycleEntry {
        override val key = "schedule-${entity.id}"
        override val kindLabel = "日程"
        override val title = entity.title
        override val subtitle = if (entity.allDay) entity.startDate else "${entity.startDate} ${entity.startTime.orEmpty()}".trim()
        override val deletedAt = entity.deletedAt
    }

    data class JournalItem(val entity: JournalSnapshotEntity) : RecycleEntry {
        override val key = "journal-${entity.id}"
        override val kindLabel = "日志"
        override val title = entity.entryDate
        override val subtitle = entity.content.ifBlank { "（无正文）" }
        override val deletedAt = entity.deletedAt
    }
}

/**
 * Local-first + cloud-synced Recycle Bin screen (§3).
 * Supports restoring and permanently purging soft-deleted Plans, Schedules, and Journal entries.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecycleBinScreen(
    onBack: () -> Unit,
    onNotice: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val store = remember { RecordStore(context) }
    val sync = remember { AppSync.get(context) }
    val api = remember { ApiClient.create() }
    val scope = rememberCoroutineScope()
    val localRevision by store.localRevision.collectAsState()
    val authState by TokenStore.state.collectAsState()
    val currentScope = authState.dataScope

    var filter by remember { mutableStateOf(RecycleBinFilter.ALL) }
    var plans by remember { mutableStateOf<List<PlanSnapshotEntity>>(emptyList()) }
    var schedules by remember { mutableStateOf<List<ScheduleSnapshotEntity>>(emptyList()) }
    var journals by remember { mutableStateOf<List<JournalSnapshotEntity>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var pendingPurge by remember { mutableStateOf<RecycleEntry?>(null) }
    var confirmEmpty by remember { mutableStateOf(false) }

    suspend fun reloadLocal() {
        val scoped = store.forScope(currentScope)
        withContext(Dispatchers.IO) {
            plans = scoped.trashedPlans()
            schedules = scoped.trashedSchedules()
            journals = scoped.trashedJournals()
        }
    }

    LaunchedEffect(currentScope, localRevision) {
        reloadLocal()
    }

    val allEntries = remember(plans, schedules, journals, filter) {
        buildList {
            if (filter == RecycleBinFilter.ALL || filter == RecycleBinFilter.PLANS) {
                addAll(plans.map { RecycleEntry.PlanItem(it) })
            }
            if (filter == RecycleBinFilter.ALL || filter == RecycleBinFilter.SCHEDULES) {
                addAll(schedules.map { RecycleEntry.ScheduleItem(it) })
            }
            if (filter == RecycleBinFilter.ALL || filter == RecycleBinFilter.JOURNALS) {
                addAll(journals.map { RecycleEntry.JournalItem(it) })
            }
        }
    }

    pendingPurge?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!busy) pendingPurge = null },
            title = { Text("彻底删除${target.kindLabel}？") },
            text = { Text("彻底删除后无法再从回收站恢复「${target.title}」。") },
            confirmButton = {
                Button(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            try {
                                when (target) {
                                    is RecycleEntry.PlanItem -> sync.purgePlan(target.entity.id, target.entity.scope)
                                    is RecycleEntry.ScheduleItem -> sync.purgeSchedule(target.entity.id, target.entity.scope)
                                    is RecycleEntry.JournalItem -> sync.purgeJournal(target.entity.id, target.entity.scope)
                                }
                                reloadLocal()
                                onNotice("已彻底删除")
                            } catch (c: CancellationException) {
                                throw c
                            } catch (_: Exception) {
                                onNotice("彻底删除失败，请重试")
                            } finally {
                                busy = false
                                pendingPurge = null
                            }
                        }
                    },
                ) { Text("彻底删除") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { pendingPurge = null }) { Text("取消") }
            },
        )
    }

    if (confirmEmpty) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirmEmpty = false },
            title = { Text("清空回收站？") },
            text = { Text("将永久删除回收站内全部 ${allEntries.size} 条记录，此操作不可撤销。") },
            confirmButton = {
                Button(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            try {
                                plans.forEach { sync.purgePlan(it.id, it.scope) }
                                schedules.forEach { sync.purgeSchedule(it.id, it.scope) }
                                journals.forEach { sync.purgeJournal(it.id, it.scope) }
                                if (ConnectionStore.state.value.config != null && TokenStore.canSync) {
                                    runCatching { api.emptyRecycleBin() }
                                }
                                reloadLocal()
                                onNotice("回收站已清空")
                            } catch (c: CancellationException) {
                                throw c
                            } catch (_: Exception) {
                                onNotice("清空回收站时出现异常，请重试")
                            } finally {
                                busy = false
                                confirmEmpty = false
                            }
                        }
                    },
                ) { Text("确认清空") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { confirmEmpty = false }) { Text("取消") }
            },
        )
    }

    Scaffold(
        modifier = Modifier.orivaAtmosphere(PageAtmosphere.QUIET),
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                title = { Text("回收站") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                    }
                },
                actions = {
                    val total = plans.size + schedules.size + journals.size
                    if (total > 0) {
                        TextButton(enabled = !busy, onClick = { confirmEmpty = true }) {
                            Text("清空", color = MaterialTheme.colorScheme.error)
                        }
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            contentPadding = PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Text(
                    "已删除的计划、日程和日志会在回收站保留 30 天，之后自动永久清理。",
                    style = InkText.caption,
                    color = InkTone.soft,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            item {
                ChoiceChips(
                    options = RecycleBinFilter.entries.map { it to it.label },
                    selected = filter,
                    onSelect = { filter = it },
                )
            }
            if (allEntries.isEmpty()) {
                item {
                    Surface(shape = RoundedCornerShape(16.dp), color = InkTone.raised, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            "回收站为空",
                            style = MaterialTheme.typography.bodyMedium,
                            color = InkTone.soft,
                            modifier = Modifier.padding(20.dp),
                        )
                    }
                }
            } else {
                items(allEntries, key = { it.key }) { item ->
                    Surface(shape = RoundedCornerShape(16.dp), color = InkTone.raised, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(item.kindLabel, style = InkText.caption, color = InkTone.soft)
                                item.deletedAt?.take(10)?.let { date ->
                                    Text("删除于 $date", style = InkText.caption, color = InkTone.faint)
                                }
                            }
                            Text(item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                item.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = InkTone.soft,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = { pendingPurge = item },
                                ) { Text("彻底删除", color = MaterialTheme.colorScheme.error) }
                                Spacer(Modifier.width(8.dp))
                                Button(
                                    enabled = !busy,
                                    onClick = {
                                        busy = true
                                        scope.launch {
                                            try {
                                                when (item) {
                                                    is RecycleEntry.PlanItem -> sync.restorePlan(item.entity.id, item.entity.scope)
                                                    is RecycleEntry.ScheduleItem -> sync.restoreSchedule(item.entity.id, item.entity.scope)
                                                    is RecycleEntry.JournalItem -> sync.restoreJournal(item.entity.id, item.entity.scope)
                                                }
                                                reloadLocal()
                                                onNotice("已恢复${item.kindLabel}")
                                            } catch (c: CancellationException) {
                                                throw c
                                            } catch (_: Exception) {
                                                onNotice("恢复失败，请重试")
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                ) { Text("恢复") }
                            }
                        }
                    }
                }
            }
        }
    }
}
