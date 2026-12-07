package com.oriva.app.record

import com.oriva.app.api.dto.ScheduleUpsertRequest
import com.oriva.app.api.dto.SyncJournalItem
import com.oriva.app.api.dto.SyncPlanItem
import com.oriva.app.api.dto.SyncPlanView
import com.oriva.app.api.dto.SyncPluginRecordItem
import com.oriva.app.api.dto.SyncScheduleView
import com.oriva.app.api.dto.SyncStrategyItem
import com.oriva.app.api.dto.SyncUserPluginItem
import com.oriva.app.record.entity.PlanSnapshotEntity
import com.oriva.app.record.entity.ScheduleSnapshotEntity
import com.oriva.app.record.entity.StrategySnapshotEntity
import com.oriva.app.record.entity.UserPluginEntity
import kotlinx.serialization.Serializable

@Serializable
data class SchedulePendingUpsert(
    val localId: Long,
    val baseVersion: Long?,
    val request: ScheduleUpsertRequest,
    val operation: String? = null,
)

@Serializable
data class JournalPendingUpsert(val localId: Long, val baseVersion: Long?, val item: SyncJournalItem)

data class EffectiveUserPluginsSnapshot(
    val scope: String,
    val plugins: List<UserPluginEntity>,
    val pendingIds: Set<String>,
)

@Serializable
data class UserPluginPendingUpsert(
    val item: SyncUserPluginItem,
    val mutationSeq: Long = 0L,
)

@Serializable
data class PluginRecordPendingUpsert(val item: SyncPluginRecordItem)

internal fun SyncPlanView.toSnapshot() = PlanSnapshotEntity(
    id, userId, name, type, startTime, endTime, repeatRule, color, icon,
    remindAdvanceMin, remindMethods, status, version, endedOccurrenceDate, statusLog,
    deletedAt = deletedAt,
)

internal fun SyncScheduleView.toEntity() = ScheduleSnapshotEntity(
    id, userId, title, startDate, startTime, endDate, endTime, allDay, location, note,
    remindAdvanceMin, repeatRule, linkedPlanId, false, tzId, status, version,
    locationLat = locationLat, locationLon = locationLon, deletedAt = deletedAt,
)

internal fun PlanSnapshotEntity.toSyncItem(identity: String, operation: String? = null) = SyncPlanItem(
    id = id.takeIf { it > 0 }, baseVersion = version.takeIf { id > 0 }, name = name, type = type,
    startTime = startTime, endTime = endTime, repeatRule = repeatRule, color = color, icon = icon,
    remindAdvanceMin = remindAdvanceMin, remindMethods = remindMethods, status = status, clientId = identity,
    endedOccurrenceDate = endedOccurrenceDate, statusLog = statusLog, operation = operation,
)

internal fun StrategySnapshotEntity.toSyncItem() = SyncStrategyItem(
    planId, version.takeIf { planId > 0 }, null,
    StrategyWhitelistPayload.normalizeLegacy(whitelistApps), autoDnd, notifySilence,
)

internal fun currentLocalIsoTimestamp(millis: Long = System.currentTimeMillis()): String =
    java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).format(java.util.Date(millis))

/** One bounded provenance row per entity; never uploaded or counted as pending work. */
@Serializable
internal data class LocalConfirmation(
    val kind: String,
    val fromVersion: Long,
    val toVersion: Long,
    val acceptsNullBase: Boolean = false,
    val deleted: Boolean = false,
)
