package com.oriva.app

import android.content.Context
import com.oriva.app.api.RelocationVerifier
import com.oriva.app.record.OrivaDatabase
import com.oriva.app.record.RecordStore
import com.oriva.app.record.ScheduleReminderScheduler
import com.oriva.app.sync.AppSync

/**
 * Manual process-scoped dependency graph centralizing core data, sync, and relocation verification
 * without Hilt code generation.
 */
class AppGraph private constructor(context: Context) {
    private val appContext = context.applicationContext

    val database: OrivaDatabase by lazy { OrivaDatabase.get(appContext) }
    val recordStore: RecordStore by lazy {
        RecordStore(database, cancelReminder = { ScheduleReminderScheduler(appContext).cancel(it) })
    }
    val sync: AppSync by lazy { AppSync.get(appContext) }
    val relocationVerifier: RelocationVerifier by lazy { RelocationVerifier() }

    companion object {
        @Volatile
        private var instance: AppGraph? = null

        fun get(context: Context): AppGraph =
            instance ?: synchronized(this) {
                instance ?: AppGraph(context.applicationContext).also { instance = it }
            }
    }
}
