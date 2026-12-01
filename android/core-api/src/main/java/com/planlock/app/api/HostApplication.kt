package com.planlock.app.api

import java.util.Locale

/** QA application IDs differ from the official host, but all host variants must stay out of behavior statistics. */
object HostApplication {
    @Volatile var packageName: String = "com.planlock.app"
    fun owns(value: String?): Boolean {
        val normalized = value?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return false
        val running = packageName.trim().lowercase(Locale.ROOT)
        return normalized == "com.planlock.app" ||
            normalized == "com.planlock.req044.qa" ||
            normalized.startsWith("com.planlock.app.") ||
            (running.isNotEmpty() && normalized == running)
    }
}
