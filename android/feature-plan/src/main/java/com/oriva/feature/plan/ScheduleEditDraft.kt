package com.oriva.feature.plan

import com.oriva.app.api.AssistantScheduleDraft
import com.oriva.app.api.dto.ScheduleUpsertRequest
import com.oriva.app.record.OccurrenceDate
import com.oriva.app.record.entity.ScheduleSnapshotEntity
import com.oriva.app.record.PlanOccurrence
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

internal data class ScheduleDateRange(
    val startDate: String,
    val endDate: String,
    val multiDay: Boolean,
) {
    fun withStartDate(nextStart: String): ScheduleDateRange {
        if (!multiDay) return ScheduleDateRange(nextStart, nextStart, multiDay = false)
        val nextEnd = if (OccurrenceDate.parseIso(nextStart) != null &&
            (OccurrenceDate.parseIso(endDate) == null || nextStart > endDate)
        ) {
            nextStart
        } else {
            endDate
        }
        return ScheduleDateRange(nextStart, nextEnd, multiDay = true)
    }

    fun withEndDate(nextEnd: String): ScheduleDateRange {
        val nextStart = if (OccurrenceDate.parseIso(nextEnd) != null &&
            OccurrenceDate.parseIso(startDate) != null &&
            nextEnd < startDate
        ) {
            nextEnd
        } else {
            startDate
        }
        return ScheduleDateRange(nextStart, nextEnd, multiDay = nextEnd > nextStart)
    }

    fun withRange(nextStart: String, nextEnd: String): ScheduleDateRange {
        val clampedEnd = if (OccurrenceDate.parseIso(nextStart) != null &&
            OccurrenceDate.parseIso(nextEnd) != null &&
            nextEnd < nextStart
        ) {
            nextStart
        } else {
            nextEnd
        }
        return ScheduleDateRange(nextStart, clampedEnd, multiDay = clampedEnd > nextStart)
    }

    fun setMultiDayMode(enabled: Boolean): ScheduleDateRange =
        if (!enabled) ScheduleDateRange(startDate, startDate, multiDay = false)
        else ScheduleDateRange(startDate, endDate.ifBlank { startDate }, multiDay = true)

    companion object {
        fun initial(startDate: String, endDate: String): ScheduleDateRange =
            ScheduleDateRange(
                startDate = startDate,
                endDate = endDate,
                multiDay = startDate.isNotBlank() && endDate.isNotBlank() && endDate > startDate,
            )
    }
}

internal fun initialScheduleAllDay(
    current: ScheduleSnapshotEntity?,
    draft: AssistantScheduleDraft?,
): Boolean = when {
    current != null -> current.allDay
    draft != null -> draft.allDay ||
        (!draft.needsTimeConfirmation && draft.startTime.isNullOrBlank() && draft.endTime.isNullOrBlank())
    else -> false
}

/** Keeps absent and unedited legacy values intact; picker defaults become data only on confirmation. */
internal data class ScheduleEditDraft(
    val original: ScheduleSnapshotEntity?,
    val startTime: String,
    val endTime: String,
    val reminder: String,
    val repeatType: String?,
    private val startTimeChanged: Boolean = false,
    private val endTimeChanged: Boolean = false,
    private val repeatChanged: Boolean = false,
) {
    val reminderValid: Boolean get() = reminder.isEmpty() || reminder.toIntOrNull()?.let { it >= 0 } == true
    val ruleCanBeSaved: Boolean get() = repeatChanged || original == null || PlanOccurrence.isSupportedRule(original.repeatRule)
    val showsPreservedRule: Boolean get() = original?.repeatRule != null && !repeatChanged && !PlanOccurrence.isSupportedRule(original.repeatRule)
    fun timesValid(allDay: Boolean): Boolean = allDay || (validTime(startTime) && validTime(endTime))
    private fun validTime(value: String) = CLOCK.matches(value) || (original != null && value.isEmpty())
    fun withStartTime(value: String) = copy(startTime = value, startTimeChanged = true)
    fun withEndTime(value: String) = copy(endTime = value, endTimeChanged = true)
    fun withReminder(value: String) = copy(reminder = value)
    fun withRepeatType(value: String?) = copy(repeatType = value, repeatChanged = true)
    fun request(title: String, startDate: String, endDate: String, allDay: Boolean,
                location: String, note: String, linkedPlanId: Long?, tzId: String): ScheduleUpsertRequest {
        val rule = if (original != null && !repeatChanged) original.repeatRule else when (repeatType) {
            "daily" -> """{"type":"daily"}"""
            "weekly" -> """{"type":"weekly","weekdays":[${isoWeekday(startDate)}]}"""
            "monthly" -> """{"type":"monthly","day":${startDate.takeLast(2).toIntOrNull() ?: 1}}"""
            "yearly" -> """{"type":"yearly","month":${startDate.substring(5, 7).toIntOrNull() ?: 1},"day":${startDate.takeLast(2).toIntOrNull() ?: 1}}"""
            else -> null
        }
        fun clock(value: String, stored: String?, changed: Boolean): String? = when {
            allDay -> null
            original != null && !changed -> stored
            else -> value.ifEmpty { null }
        }
        fun optional(value: String, stored: String?): String? =
            if (original != null && value == stored.orEmpty()) stored else value.ifBlank { null }
        return ScheduleUpsertRequest(title, startDate,
            clock(startTime, original?.startTime, startTimeChanged), endDate,
            clock(endTime, original?.endTime, endTimeChanged), allDay,
            optional(location, original?.location), optional(note, original?.note),
            reminder.toIntOrNull(), rule, linkedPlanId, if (original != null) original.tzId else tzId,
            locationLat = original?.locationLat?.takeIf { location == original.location.orEmpty() },
            locationLon = original?.locationLon?.takeIf { location == original.location.orEmpty() })
    }

    companion object {
        private val CLOCK = Regex("([01]\\d|2[0-3]):[0-5]\\d")
        fun fromSnapshot(current: ScheduleSnapshotEntity?, draft: AssistantScheduleDraft? = null) = ScheduleEditDraft(
            current,
            if (current != null) current.startTime?.take(5).orEmpty() else draft?.startTime ?: if (draft?.needsTimeConfirmation == true) "" else "09:00",
            if (current != null) current.endTime?.take(5).orEmpty() else draft?.endTime ?: if (draft?.needsTimeConfirmation == true) "" else "10:00",
            if (current != null) current.remindAdvanceMin?.toString().orEmpty() else "15",
            if (current != null) Regex("\"type\"\\s*:\\s*\"([^\"]+)\"").find(current.repeatRule.orEmpty())?.groupValues?.get(1) else draft?.repeatType,
        )
        private fun isoWeekday(date: String): Int = runCatching {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }.parse(date) ?: return 1
            val calendar = Calendar.getInstance().apply { time = parsed }
            ((calendar.get(Calendar.DAY_OF_WEEK) + 5) % 7) + 1
        }.getOrDefault(1)
    }
}
