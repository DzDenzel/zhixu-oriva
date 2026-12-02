package com.oriva.app.dnd

import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.oriva.app.api.OrivaPreferenceKeys
import com.oriva.app.api.orivaPreferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

sealed interface DndResult {
    data object Noop : DndResult
    data object Kept : DndResult
    data object Applied : DndResult
    data object Restored : DndResult
    data object Cleared : DndResult
    data object PermissionMissing : DndResult
}

/** Crash-safe notification policy controller; the durable record is write-ahead. */
class DndController(private val context: Context) {
    private val preferences = context.orivaPreferences
    private val notificationManager: NotificationManager
        get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private var residualCleanupAttempted = false

    suspend fun reconcile(neededPlanId: Long?): DndResult {
        val record = readRecord()
        val hasPolicyAccess = hasPolicyAccess()
        if (!hasPolicyAccess) residualCleanupAttempted = false
        if (record != null && record.planId != neededPlanId && neededPlanId != null) {
            restoreRecord(record)
            clearRecord()
            return enableNew(neededPlanId)
        }

        val decision = decideDndAction(
            DndState(
                recordedPlanId = record?.planId,
                previousFilter = record?.previousFilter,
                currentFilter = notificationManager.currentInterruptionFilter,
                neededPlanId = neededPlanId,
                api35Plus = Build.VERSION.SDK_INT >= 35,
                hasPolicyAccess = hasPolicyAccess,
                residualCleanupAttempted = residualCleanupAttempted,
                applied = record?.applied == true,
            )
        )
        return when (decision) {
            DndAction.PermissionMissing -> DndResult.PermissionMissing
            DndAction.Keep -> DndResult.Kept
            DndAction.Enable -> if (record != null) reapply() else enableNew(checkNotNull(neededPlanId))
            is DndAction.Restore -> {
                if (!hasPolicyAccess()) return DndResult.PermissionMissing
                setFilter(decision.filter)
                clearRecord()
                DndResult.Restored
            }
            DndAction.Clear -> {
                // A changed filter belongs to the user. Only clear a residual
                // app-owned rule when there is no write-ahead record.
                if (record == null && hasPolicyAccess) {
                    try {
                        setFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                        residualCleanupAttempted = true
                    } catch (_: SecurityException) {
                        return DndResult.PermissionMissing
                    }
                }
                clearRecord()
                DndResult.Cleared
            }
            DndAction.Noop -> DndResult.Noop
        }
    }

    fun reconcileBlocking(neededPlanId: Long?): DndResult = runBlocking { reconcile(neededPlanId) }

    private suspend fun enableNew(planId: Long): DndResult {
        if (!hasPolicyAccess()) return DndResult.PermissionMissing
        writeRecord(DndRecord(planId, notificationManager.currentInterruptionFilter, appliedAt = 0L))
        return apply(planId)
    }

    private suspend fun reapply(): DndResult {
        if (!hasPolicyAccess()) return DndResult.PermissionMissing
        return apply(readRecord()?.planId ?: return DndResult.Noop)
    }

    private suspend fun apply(planId: Long): DndResult = try {
        // API 35+: a rule the user snoozed (quick settings "off") stays snoozed while it is active, so deactivate
        // it first; activating it again starts a fresh, unsnoozed activation (BUG-142).
        if (Build.VERSION.SDK_INT >= 35) setFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        setFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
        preferences.edit { p -> if (p[OrivaPreferenceKeys.dndPlanId] == planId) p[OrivaPreferenceKeys.dndAppliedAt] = System.currentTimeMillis() }
        DndResult.Applied
    } catch (_: SecurityException) {
        DndResult.PermissionMissing
    }

    private suspend fun restoreRecord(record: DndRecord) {
        if (!hasPolicyAccess()) throw SecurityException("Notification policy access missing")
        if (Build.VERSION.SDK_INT >= 35) {
            setFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        } else if (notificationManager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALARMS) {
            setFilter(record.previousFilter)
        }
    }

    private fun hasPolicyAccess(): Boolean = notificationManager.isNotificationPolicyAccessGranted

    private fun setFilter(filter: Int) {
        notificationManager.setInterruptionFilter(filter)
    }

    private data class DndRecord(val planId: Long, val previousFilter: Int, val appliedAt: Long) {
        val applied get() = appliedAt > 0L
    }

    private suspend fun readRecord(): DndRecord? {
        val p = preferences.data.first()
        val planId = p[OrivaPreferenceKeys.dndPlanId] ?: return null
        val previous = p[OrivaPreferenceKeys.dndPreviousFilter] ?: return null
        return DndRecord(planId, previous, p[OrivaPreferenceKeys.dndAppliedAt] ?: 0L)
    }

    private suspend fun writeRecord(record: DndRecord) {
        preferences.edit { p ->
            p[OrivaPreferenceKeys.dndPreviousFilter] = record.previousFilter
            p[OrivaPreferenceKeys.dndPlanId] = record.planId
            p[OrivaPreferenceKeys.dndAppliedAt] = record.appliedAt
        }
    }

    private suspend fun clearRecord() {
        preferences.edit { p ->
            p.remove(OrivaPreferenceKeys.dndPreviousFilter)
            p.remove(OrivaPreferenceKeys.dndPlanId)
            p.remove(OrivaPreferenceKeys.dndAppliedAt)
        }
    }
}
