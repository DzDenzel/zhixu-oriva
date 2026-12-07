package com.oriva.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.oriva.app.api.dto.DeviceDto
import com.oriva.design.InkHue
import com.oriva.design.SettingsDivider
import com.oriva.design.SettingsGroup
import com.oriva.design.SettingsItem
import com.oriva.design.SettingsStateTag
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal fun formatDeviceOnlineTime(
    raw: String?,
    nowMillis: Long = System.currentTimeMillis(),
    timeZone: TimeZone = TimeZone.getDefault(),
): String {
    val millis = parseDeviceInstantMillis(raw) ?: return "未知"
    val target = Calendar.getInstance(timeZone, Locale.ROOT).apply { timeInMillis = millis }
    val now = Calendar.getInstance(timeZone, Locale.ROOT).apply { timeInMillis = nowMillis }
    val timeText = SimpleDateFormat("HH:mm", Locale.ROOT).apply { this.timeZone = timeZone }.format(Date(millis))
    val sameDay = target.get(Calendar.YEAR) == now.get(Calendar.YEAR) &&
        target.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
    if (sameDay) return "今天 $timeText"
    val datePattern = if (target.get(Calendar.YEAR) == now.get(Calendar.YEAR)) "MM-dd" else "yyyy-MM-dd"
    val dateText = SimpleDateFormat(datePattern, Locale.ROOT).apply { this.timeZone = timeZone }.format(Date(millis))
    return "$dateText $timeText"
}

private val DEVICE_FRACTION_REGEX = Regex("""\.(\d+)(?=(?:[Zz]|[+-]\d{2}:?\d{2})?$)""")

private fun parseDeviceInstantMillis(raw: String?): Long? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val iso = DEVICE_FRACTION_REGEX.replace(trimmed.replace(' ', 'T')) { match ->
        "." + match.groupValues[1].padEnd(3, '0').take(3)
    }
    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX" to null,
        "yyyy-MM-dd'T'HH:mm:ssXXX" to null,
        "yyyy-MM-dd'T'HH:mm:ss.SSS" to TimeZone.getTimeZone("UTC"),
        "yyyy-MM-dd'T'HH:mm:ss" to TimeZone.getTimeZone("UTC"),
    )
    for ((pattern, tz) in patterns) {
        val pos = ParsePosition(0)
        val fmt = SimpleDateFormat(pattern, Locale.ROOT).apply {
            isLenient = false
            if (tz != null) timeZone = tz
        }
        val parsed = fmt.parse(iso, pos)
        if (parsed != null && pos.index == iso.length) return parsed.time
    }
    return null
}

@Composable
internal fun DeviceRow(device: DeviceDto, onPrimary: () -> Unit, onUnbind: () -> Unit) {
    val online = device.online == true
    val primary = device.isPrimary == true
    val base = devicePlatformLabel(device.platform) +
        (if (primary) " · 主设备" else "") +
        (if (device.keyBound) " · 密钥已绑定" else " · 未绑定密钥")
    val loginAt = device.lastLoginAt?.takeIf { it.isNotBlank() }?.let { "上次登录 ${formatDeviceOnlineTime(it)}" }
    val loginNet = listOfNotNull(
        device.lastLoginIp?.takeIf { it.isNotBlank() },
        device.lastLoginLocation?.takeIf { it.isNotBlank() },
    ).takeIf { it.isNotEmpty() }?.joinToString(" ")
    val seen = device.lastOnlineAt?.takeIf { it.isNotBlank() }?.let { "最近在线 ${formatDeviceOnlineTime(it)}" }
    SettingsGroup {
        SettingsItem(
            title = device.deviceName ?: "未命名设备",
            detail = listOfNotNull(base, loginAt, loginNet, seen).joinToString(" · "),
            glyph = if (primary) "主" else "机",
            hue = if (primary) InkHue.seal else InkHue.amber,
            trailing = { SettingsStateTag(if (online) "在线" else "离线", online) },
        )
        SettingsDivider(inset = 14.dp)
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp), horizontalArrangement = Arrangement.End) {
            if (!primary) TextButton(onClick = onPrimary, modifier = Modifier.heightIn(min = 48.dp)) { Text("设为主设备") }
            TextButton(onClick = onUnbind, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("解绑", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
