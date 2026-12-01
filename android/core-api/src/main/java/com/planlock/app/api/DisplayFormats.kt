package com.planlock.app.api

import android.os.Build
import java.util.Locale

/** A display-only projection shared by reports and local assistant replies. */
fun durationDisplayLabel(millis: Long): String {
    val seconds = millis.coerceAtLeast(0) / 1_000
    return "%d:%02d:%02d".format(Locale.ROOT, seconds / 3_600, seconds / 60 % 60, seconds % 60)
}

private const val MAX_DEVICE_NAME_LENGTH = 60

/** Formats a readable Android model + OS label without repeating the manufacturer prefix. */
fun formatAndroidDeviceName(manufacturer: String?, model: String?, release: String?): String {
    fun clean(raw: String?): String? = raw
        ?.filterNot(Char::isISOControl)
        ?.trim()
        ?.replace(Regex("\\s+"), " ")
        ?.takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }

    val mfr = clean(manufacturer)
    val mdl = clean(model)
    val rel = clean(release)

    val base = when {
        mfr == null && mdl == null -> "Android 手机"
        mfr == null -> mdl!!
        mdl == null -> mfr
        mdl.equals(mfr, ignoreCase = true) -> mfr
        mdl.startsWith(mfr, ignoreCase = true) && !mdl[mfr.length].isLetterOrDigit() -> mfr + mdl.substring(mfr.length)
        else -> "$mfr $mdl"
    }
    val osSuffix = when {
        rel == null -> ""
        rel.startsWith("Android", ignoreCase = true) -> " · $rel"
        else -> " · Android $rel"
    }
    val full = base + osSuffix
    if (full.length <= MAX_DEVICE_NAME_LENGTH) return full
    if (osSuffix.isNotEmpty() && osSuffix.length <= 20) {
        val trimmedBase = base.take(MAX_DEVICE_NAME_LENGTH - osSuffix.length).trimEnd()
        if (trimmedBase.isNotEmpty()) return trimmedBase + osSuffix
    }
    return full.take(MAX_DEVICE_NAME_LENGTH).trimEnd()
}

fun currentAndroidDeviceName(): String =
    formatAndroidDeviceName(Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE)
