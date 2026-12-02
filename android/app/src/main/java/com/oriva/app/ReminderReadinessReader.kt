package com.oriva.app

import android.content.Context
import com.oriva.app.api.ReminderReadiness
import com.oriva.app.record.PlanAlarmDeliveryLog
import com.oriva.app.record.PlanCalendarFallback
import com.oriva.app.security.probeReminderReadiness
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** UI refreshes this snapshot on resume; probing itself never changes system policy. */
object ReminderReadinessReader {
    suspend fun read(context: Context): ReminderReadiness = withContext(Dispatchers.IO) {
        probeReminderReadiness(context.applicationContext, PlanCalendarFallback(context).isEnabled(), PlanAlarmDeliveryLog(context).lastDeferral())
    }
}
