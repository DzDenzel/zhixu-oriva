package com.oriva.feature.settings

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.oriva.app.api.AuthState
import com.oriva.app.api.SystemLocationState
import com.oriva.app.api.WeatherLocation
import com.oriva.app.api.dto.DeviceDto
import com.oriva.design.BackdropSwatches
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.SettingsCaption
import com.oriva.design.SettingsDivider
import com.oriva.design.SettingsGroup
import com.oriva.design.SettingsHero
import com.oriva.design.SettingsItem
import com.oriva.design.SettingsSwitchItem
import com.oriva.design.ThemeMode
import com.oriva.design.ThemeStyle
import com.oriva.design.ThemeStyleCards
import com.oriva.design.ThemeStyleStore
import com.oriva.design.ThemeSwatches

@Composable
internal fun SettingsDetailHero(
    domain: SettingsDomain,
    weatherLocation: WeatherLocation?,
    cachedWeatherLocation: WeatherLocation?,
    located: SystemLocationState,
    authState: AuthState,
    accountUi: AccountPresentation,
    canManageDevices: Boolean,
    loadingDevices: Boolean,
    deviceCount: Int,
    hasPassword: Boolean?,
    actionGateEnabled: Boolean,
) {
    val mark = settingsMark(domain)
    when (domain) {
        SettingsDomain.APPEARANCE -> ThemeStyleStore.current.let { style ->
            val effectiveWeather = weatherLocation ?: located.location ?: cachedWeatherLocation
            val cityShort = effectiveWeather?.displayName?.substringBefore(" · ")?.takeIf { it.isNotBlank() }
            val weatherLabel = when {
                weatherLocation != null -> "天气已设：${cityShort ?: "手动城市"}"
                located.location != null || cachedWeatherLocation != null ->
                    if (cityShort != null) "天气跟随位置（$cityShort）" else "天气跟随当前位置"
                else -> "天气未设置"
            }
            SettingsHero(mark.glyph, mark.hue, domain.title, style.label, true, "${style.motto} · $weatherLabel")
        }
        SettingsDomain.ACCOUNT -> SettingsHero(
            mark.glyph,
            mark.hue,
            domain.title,
            accountUi.title,
            authState.session.signedIn && !authState.signedOut && !authState.expired && !authState.ownershipMismatch,
            if (canManageDevices && !loadingDevices) "${accountUi.description} · $deviceCount 台已关联设备" else accountUi.description,
        )
        SettingsDomain.SECURITY -> SettingsHero(
            mark.glyph,
            mark.hue,
            domain.title,
            when (hasPassword) { null -> "读取中"; true -> "已设置"; false -> "未设置" },
            hasPassword == true,
            if (actionGateEnabled) "执行期确认已开启" else "执行期确认未开启",
        )
        SettingsDomain.PLUGINS, SettingsDomain.CONNECTION -> SettingsHero(mark.glyph, mark.hue, domain.title)
    }
}

internal fun LazyListScope.appearanceSettingsItems(
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    weatherLocation: WeatherLocation?,
    parkedCity: WeatherLocation?,
    located: SystemLocationState,
    onUseMyLocation: () -> Unit,
    onAddCity: () -> Unit,
    onActivateCity: (WeatherLocation) -> Unit,
    onRemoveCity: () -> Unit,
) {
    item {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SettingsCaption("主题")
            SettingsGroup {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    ThemeStyleCards(inkDark = themeMode.isDark(isSystemInDarkTheme()))
                    Text(
                        "每套主题有自己的底色、字体与背景；切换时颜色渐变，不会重新加载页面。",
                        style = InkText.meta,
                        color = InkTone.faint,
                    )
                }
            }
        }
    }
    if (ThemeStyleStore.current == ThemeStyle.INK) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SettingsCaption("墨序 · 明暗")
                SettingsGroup {
                    Column(Modifier.padding(14.dp)) { ThemeSwatches(themeMode, onThemeModeChange) }
                }
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SettingsCaption("墨序 · 背景")
                SettingsGroup {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        BackdropSwatches()
                        Text(
                            "背景铺在整个应用之下，切换页面时保持不动；晨雾会缓慢飘移，系统减弱动画时静止。",
                            style = InkText.meta,
                            color = InkTone.faint,
                        )
                    }
                }
            }
        }
    }
    item {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SettingsCaption("今日页天气")
            WeatherLocationsSection(
                manual = weatherLocation,
                parked = parkedCity,
                located = located,
                onUseMyLocation = onUseMyLocation,
                onAddCity = onAddCity,
                onActivateCity = onActivateCity,
                onRemoveCity = onRemoveCity,
            )
        }
    }
}

internal fun LazyListScope.accountSettingsItems(
    authState: AuthState,
    accountLabel: String?,
    effectiveInstanceLabel: String?,
    accountUi: AccountPresentation,
    isSelfHosted: Boolean,
    canManageDevices: Boolean,
    loadingDevices: Boolean,
    refreshingDevices: Boolean,
    deviceRefreshNotice: String?,
    devices: List<DeviceDto>,
    onOpenLogin: () -> Unit,
    onSignOut: () -> Unit,
    onSetPrimaryDevice: (DeviceDto) -> Unit,
    onUnbindDevice: (DeviceDto) -> Unit,
) {
    val showAccountIdentity = authState.session.signedIn && !authState.signedOut
    if (showAccountIdentity || accountUi.loginLabel.isNotEmpty() || accountUi.showSignOut) item {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SettingsCaption("账号")
            SettingsGroup {
                var rendered = false
                if (showAccountIdentity) {
                    SettingsItem(
                        title = accountLabel?.takeIf { it.isNotBlank() } ?: "已登录账号",
                        detail = effectiveInstanceLabel?.takeIf { it.isNotBlank() }?.let { "所属空间：$it" } ?: "已连接云端同步",
                    )
                    rendered = true
                }
                if (accountUi.loginLabel.isNotEmpty()) {
                    if (rendered) SettingsDivider(inset = 14.dp)
                    SettingsItem(
                        accountUi.loginLabel,
                        if (isSelfHosted) "手机号或邮箱与登录密码" else "手机号或邮箱，密码或验证码",
                        onClick = onOpenLogin,
                    )
                    rendered = true
                }
                if (accountUi.showSignOut) {
                    if (rendered) SettingsDivider(inset = 14.dp)
                    SettingsItem("退出登录", "本地计划与记录会保留", titleColor = MaterialTheme.colorScheme.error, onClick = onSignOut)
                }
            }
        }
    }
    if (!canManageDevices) item {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SettingsCaption("已关联设备")
            SettingsGroup {
                SettingsItem("未登录", "登录并联网后可查看和管理已关联设备")
            }
        }
    } else {
        item {
            SettingsCaption(
                when {
                    loadingDevices -> "正在读取设备…"
                    refreshingDevices -> "已关联设备（正在同步…）"
                    else -> "已关联设备"
                },
            )
        }
        deviceRefreshNotice?.let { notice ->
            item {
                Text(
                    notice,
                    style = InkText.caption,
                    color = InkTone.soft,
                    modifier = Modifier.padding(horizontal = 6.dp),
                )
            }
        }
        if (!loadingDevices && devices.isEmpty()) item {
            SettingsGroup { SettingsItem("暂无可管理设备", "联网同步后会显示在这里") }
        }
        if (!loadingDevices) items(devices, key = { it.id }) { device ->
            DeviceRow(
                device,
                onPrimary = { onSetPrimaryDevice(device) },
                onUnbind = { onUnbindDevice(device) },
            )
        }
    }
}

internal fun LazyListScope.securitySettingsItems(
    hasPassword: Boolean?,
    actionGateEnabled: Boolean,
    isSelfHosted: Boolean,
    onToggleActionGate: (Boolean) -> Unit,
    onOpenSetPassword: () -> Unit,
    onOpenResetPassword: () -> Unit,
) {
    item {
        SettingsGroup {
            SettingsSwitchItem(
                "执行期动作确认",
                if (hasPassword == false) "需先设置备用密码；开启后，执行期间暂停、编辑或删除计划需要输入"
                else "开启后，执行期间暂停、编辑或删除计划需要备用密码",
                actionGateEnabled,
                onCheckedChange = onToggleActionGate,
            )
        }
    }
    item {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SettingsCaption("密码")
            SettingsGroup {
                val resetDetail = if (isSelfHosted) "通过密保问题重置" else "通过验证码或密保问题重置"
                if (hasPassword == true) {
                    SettingsItem("修改备用密码", "设置一个新的 4–16 位密码", onClick = onOpenSetPassword)
                    SettingsDivider(inset = 14.dp)
                    SettingsItem("忘记密码", resetDetail, onClick = onOpenResetPassword)
                } else {
                    SettingsItem("设置备用密码", "4–16 位，用于敏感操作确认", onClick = onOpenSetPassword)
                    SettingsDivider(inset = 14.dp)
                    SettingsItem("已在其他设备设置过", "${resetDetail}后在本机使用", onClick = onOpenResetPassword)
                }
            }
        }
    }
}
