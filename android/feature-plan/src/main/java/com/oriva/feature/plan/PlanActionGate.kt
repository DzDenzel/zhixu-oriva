package com.oriva.feature.plan

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.oriva.app.record.OccurrenceDate
import com.oriva.app.record.RecordStore
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.design.InkText
import com.oriva.design.InkTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Calendar

enum class ProtectedPlanAction(val label: String) {
    PAUSE("结束"),
    DELETE("删除"),
    EDIT("编辑"),
}

sealed interface PlanActionResult {
    data class Completed(val warning: String? = null) : PlanActionResult
    data class Failed(val message: String) : PlanActionResult
}

class PlanActionGate(
    private val store: RecordStore,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val sync: com.oriva.app.sync.AppSync? = null,
    private val preflight: (suspend () -> Unit)? = null,
) {
    private suspend fun serialize(block: suspend () -> Unit) {
        if (sync == null) block() else sync.withLocalMutation(block)
    }

    fun needsEndChoice(plan: PlanSnapshotEntity, action: ProtectedPlanAction): Boolean {
        val clock = currentClock()
        return needsEndChoice(plan, action, clockMinutes(clock), OccurrenceDate.from(clock))
    }

    fun nextRepeatDescription(plan: PlanSnapshotEntity): String = nextRepeatDescription(plan, currentClock())

    suspend fun perform(
        plan: PlanSnapshotEntity,
        action: ProtectedPlanAction,
        editOperation: (suspend () -> Unit)? = null,
        endChoice: EndPlanChoice? = null,
    ): PlanActionResult {
        if (plan.scope != store.currentScope()) return PlanActionResult.Failed("账号已变化，请重新打开计划")
        preflight?.invoke()
        if (plan.scope != store.currentScope()) return PlanActionResult.Failed("账号已变化，请重新打开计划")
        if (needsEndChoice(plan, action) && endChoice == null) return PlanActionResult.Failed("请选择结束范围")
        return try {
            when (action) {
                ProtectedPlanAction.PAUSE -> {
                    serialize {
                        check(plan.scope == store.currentScope()) { "账号已变化" }
                        val current = checkNotNull(store.plan(plan.id)) { "计划已不存在" }
                        val currentClock = currentClock()
                        check(com.oriva.app.record.PlanOccurrence.canToggleExecution(current, clockMinutes(currentClock), OccurrenceDate.from(currentClock))) { "今天这次已结束" }
                        if (endChoice != null) {
                            // A stale/repeated selection must never become a fresh enable/disable toggle.
                            store.endOccurrence(current.id, nowMillis(), endChoice == EndPlanChoice.ENTIRE_PLAN, "user_ended")
                        } else {
                            store.setPlanEnabled(current.id, plan.status != 1, nowMillis())
                        }
                    }
                }
                ProtectedPlanAction.DELETE -> {
                    if (sync != null) {
                        check(plan.scope == store.currentScope()) { "账号已变化" }
                        sync.softDeletePlan(plan.id, plan.scope)
                    } else {
                        serialize {
                            check(plan.scope == store.currentScope()) { "账号已变化" }
                            store.deletePlan(plan.id)
                        }
                    }
                }
                ProtectedPlanAction.EDIT -> {
                    check(plan.scope == store.currentScope()) { "账号已变化" }
                    checkNotNull(editOperation) { "缺少编辑保存动作" }.invoke()
                }
            }
            sync?.localChangesCommitted()
            PlanActionResult.Completed()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            PlanActionResult.Failed("操作未完成，请重试")
        }
    }

    private fun currentClock(): Calendar = Calendar.getInstance().apply { timeInMillis = nowMillis() }

    private fun clockMinutes(clock: Calendar): Int = clock.get(Calendar.HOUR_OF_DAY) * 60 + clock.get(Calendar.MINUTE)
}

data class PendingPlanAction(
    val plan: PlanSnapshotEntity,
    val action: ProtectedPlanAction,
    val editOperation: (suspend () -> Unit)? = null,
    val onCompleted: (String?) -> Unit,
    val choosingEnd: Boolean = false,
    val endChoice: EndPlanChoice? = null,
    val failure: String? = null,
)

suspend fun requestOrRunPlanAction(
    gate: PlanActionGate,
    plan: PlanSnapshotEntity,
    action: ProtectedPlanAction,
    editOperation: (suspend () -> Unit)? = null,
    onPrompt: (PendingPlanAction) -> Unit,
    onCompleted: (String?) -> Unit,
) {
    dispatchPlanAction(
        PendingPlanAction(plan, action, editOperation, onCompleted),
        choosingEnd = gate.needsEndChoice(plan, action),
        perform = { gate.perform(plan, action, editOperation) },
        onPrompt = onPrompt,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlanActionDialogHost(
    gate: PlanActionGate,
    pending: PendingPlanAction?,
    onDismiss: () -> Unit,
) {
    if (pending == null) return
    val scope = rememberCoroutineScope()
    var stage by remember(pending) { mutableStateOf(pending) }
    val current = stage
    if (current.choosingEnd) {
        var choosing by remember(pending) { mutableStateOf(false) }
        var choiceError by remember(pending) { mutableStateOf<String?>(null) }
        ModalBottomSheet(
            onDismissRequest = { if (!choosing) onDismiss() },
            containerColor = InkTone.raised,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
                Text(
                    "结束「${current.plan.name}」",
                    style = MaterialTheme.typography.titleLarge,
                    color = InkTone.text,
                    modifier = Modifier.padding(bottom = 16.dp),
                )
                EndPlanChoice.entries.forEach { choice ->
                    Surface(
                        enabled = !choosing,
                        onClick = {
                            choosing = true
                            scope.launch {
                                try {
                                    val selected = current.copy(choosingEnd = false, endChoice = choice)
                                    dispatchPlanAction(
                                        selected,
                                        choosingEnd = false,
                                        perform = { gate.perform(selected.plan, selected.action, selected.editOperation, choice) },
                                        onPrompt = { stage = it },
                                    )
                                    if (stage == current) onDismiss()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    choiceError = "操作未完成，请重试"
                                } finally {
                                    choosing = false
                                }
                            }
                        },
                        color = InkTone.raised,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
                    ) {
                        Column(Modifier.padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(if (choice == EndPlanChoice.TODAY) "只结束今天" else "结束整个计划", style = MaterialTheme.typography.titleMedium, color = InkTone.text)
                            Text(
                                if (choice == EndPlanChoice.TODAY) "今天这次记为提前结束，${gate.nextRepeatDescription(current.plan)}照常开始"
                                else "今天这次记为提前结束，之后不再自动开始，可在计划页重新开启",
                                style = InkText.meta,
                                color = InkTone.soft,
                            )
                        }
                    }
                    if (choice == EndPlanChoice.TODAY) HorizontalDivider(color = InkTone.hairline)
                }
                choiceError?.let { Text(it, color = InkTone.text, style = InkText.meta) }
                TextButton(enabled = !choosing, onClick = onDismiss, modifier = Modifier.align(Alignment.End).heightIn(min = 48.dp)) {
                    Text("取消", color = InkTone.soft)
                }
            }
        }
        return
    }
    current.failure?.let { message ->
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("操作未完成") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = onDismiss) { Text("知道了") } },
        )
    }
}
