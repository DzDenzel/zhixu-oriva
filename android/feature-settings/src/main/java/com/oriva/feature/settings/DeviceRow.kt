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

@Composable
internal fun DeviceRow(device: DeviceDto, onPrimary: () -> Unit, onUnbind: () -> Unit) {
    val online = device.online == true
    val primary = device.isPrimary == true
    SettingsGroup {
        SettingsItem(
            title = device.deviceName ?: "未命名设备",
            detail = devicePlatformLabel(device.platform) + if (primary) " · 主设备" else "",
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
