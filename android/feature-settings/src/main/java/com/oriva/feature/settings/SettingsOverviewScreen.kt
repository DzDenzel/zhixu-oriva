package com.oriva.feature.settings

import com.oriva.design.InkHue
import com.oriva.design.InkMasthead
import com.oriva.design.InkSnackbarHost
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.SettingsGroup
import com.oriva.design.SettingsSwitchItem
import com.oriva.design.inkReveal
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import com.oriva.app.sync.AppSync
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.oriva.app.api.OrivaPreferenceKeys
import com.oriva.app.api.SystemLocationProvider
import com.oriva.app.api.TokenStore
import com.oriva.app.api.WeatherLocation
import com.oriva.app.api.WeatherStore
import com.oriva.app.api.orivaPreferences
import com.oriva.app.security.BackupPasswordStore
import com.oriva.app.security.PermissionChecker
import com.oriva.app.security.BasePermissionSummary
import com.oriva.app.security.basePermissionSummary
import com.oriva.design.PageAtmosphere
import com.oriva.design.ThemeMode
import com.oriva.design.ThemeStyle
import com.oriva.design.ThemeStyleStore
import com.oriva.design.orivaAtmosphere
import com.oriva.plugin.PluginPlatform
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

enum class SettingsDomain(val route: String, val title: String) {
    APPEARANCE("appearance", "外观与天气"),
    PLUGINS("plugins", "插件与工坊"),
    ACCOUNT("account", "账号与设备"),
    CONNECTION("connection", "后端连接"),
    SECURITY("security", "安全保护与备用密码"),
}

internal enum class SettingsOverviewItem(
    val domain: SettingsDomain?,
    val title: String,
    val isInlineSwitch: Boolean = false,
) {
    APPEARANCE(SettingsDomain.APPEARANCE, SettingsDomain.APPEARANCE.title),
    BASIC_TOOLS(null, "基础工具不计入分心", isInlineSwitch = true),
    PLUGINS(SettingsDomain.PLUGINS, SettingsDomain.PLUGINS.title),
    ACCOUNT(SettingsDomain.ACCOUNT, SettingsDomain.ACCOUNT.title),
    CONNECTION(SettingsDomain.CONNECTION, SettingsDomain.CONNECTION.title),
    SECURITY(SettingsDomain.SECURITY, SettingsDomain.SECURITY.title),
    PERMISSIONS(null, "权限与系统能力"),
}

internal data class SettingsOverviewSection(
    val title: String,
    val items: List<SettingsOverviewItem>,
)

internal object SettingsOverviewStructure {
    val sections = listOf(
        SettingsOverviewSection(
            "偏好与体验",
            listOf(SettingsOverviewItem.APPEARANCE, SettingsOverviewItem.BASIC_TOOLS, SettingsOverviewItem.PLUGINS),
        ),
        SettingsOverviewSection(
            "账号与多端",
            listOf(SettingsOverviewItem.ACCOUNT, SettingsOverviewItem.CONNECTION),
        ),
        SettingsOverviewSection(
            "安全与系统",
            listOf(SettingsOverviewItem.SECURITY, SettingsOverviewItem.PERMISSIONS),
        ),
    )
}

internal data class SettingsSummary(
    val basicToolsEnabled: Boolean = true,
    val pluginSummary: String = "暂未安装扩展",
    val weather: String = "天气未设置",
    val password: String = "未设置",
    val actionGate: Boolean = false,
    val deviceCount: Int? = null,
    val accountLabel: String? = null,
    val instanceLabel: String? = null,
    val permissions: BasePermissionSummary = basePermissionSummary(emptyMap()),
)

internal data class SettingsSummaryLoadResult(
    val summary: SettingsSummary,
    val preferencesReadError: String? = null,
)

internal fun resolveOverviewWeatherLabel(
    manual: WeatherLocation?,
    located: WeatherLocation?,
    cached: WeatherLocation?,
): String = (manual ?: located ?: cached)
    ?.displayName
    ?.substringBefore(" · ")
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?: "天气未设置"

internal suspend fun loadSettingsOverviewSummary(
    fallback: SettingsSummary = SettingsSummary(),
    readPreferences: suspend () -> Preferences,
    readPluginSummary: suspend () -> String,
    readWeather: suspend () -> String,
    readHasPassword: suspend () -> Boolean,
    readPermissions: suspend () -> BasePermissionSummary,
    readDeviceCount: suspend () -> Int?,
): SettingsSummaryLoadResult {
    var readFailed = false
    suspend fun <T> safeRead(default: T, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: IOException) {
        readFailed = true
        default
    } catch (_: Exception) {
        readFailed = true
        default
    }

    val preferences = safeRead<Preferences?>(null) { readPreferences() }
    val pluginSummary = safeRead(fallback.pluginSummary) { readPluginSummary() }
    val weather = safeRead(fallback.weather) { readWeather() }
    val hasPassword = safeRead<Boolean?>(null) { readHasPassword() }
    val permissions = safeRead(fallback.permissions) { readPermissions() }
    val devices = try {
        readDeviceCount()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    return SettingsSummaryLoadResult(
        summary = SettingsSummary(
            basicToolsEnabled = preferences?.get(OrivaPreferenceKeys.basicToolsEnabled) ?: fallback.basicToolsEnabled,
            pluginSummary = pluginSummary,
            weather = weather,
            password = when (hasPassword) {
                true -> "已设置"
                false -> "未设置"
                null -> fallback.password
            },
            actionGate = preferences?.get(OrivaPreferenceKeys.actionGateEnabled) ?: fallback.actionGate,
            deviceCount = devices,
            permissions = permissions,
        ),
        preferencesReadError = if (readFailed) "设置读取失败，请点击重试" else null,
    )
}

@Composable
fun SettingsScreen(
    themeMode: ThemeMode,
    onOpenDomain: (SettingsDomain) -> Unit,
    onOpenPermissions: () -> Unit,
) {
    val context = LocalContext.current
    val sync = remember { AppSync.get(context) }
    val syncState by sync.coordinator.state.collectAsState()
    val authState by TokenStore.state.collectAsState()
    val connection by com.oriva.app.api.ConnectionStore.state.collectAsState()
    val located by SystemLocationProvider.get(context).state.collectAsState()
    LaunchedEffect(Unit) {
        while (true) { TokenStore.refreshLocalValidity(); kotlinx.coroutines.delay(1_000) }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var summary by remember { mutableStateOf(SettingsSummary()) }
    var preferencesReadError by remember { mutableStateOf<String?>(null) }
    var savingBasicTools by remember { mutableStateOf(false) }

    suspend fun refresh() {
        var cachedAccountLabel: String? = null
        var cachedInstanceLabel: String? = null
        val weatherStore = WeatherStore(context.orivaPreferences)
        val loaded = loadSettingsOverviewSummary(
            fallback = summary,
            readPreferences = { context.orivaPreferences.data.first() },
            readPluginSummary = {
                formatPluginOverviewSummary(PluginPlatform.get(context).snapshot())
            },
            readWeather = {
                resolveOverviewWeatherLabel(
                    manual = weatherStore.location(),
                    located = located.location,
                    cached = weatherStore.cachedSnapshot()?.location,
                )
            },
            readHasPassword = {
                BackupPasswordStore(context.orivaPreferences).hasPassword()
            },
            readPermissions = {
                basePermissionSummary(PermissionChecker.check(context))
            },
            readDeviceCount = {
                // 与账号与设备子页同源：同一份缓存的设备列表长度；未登录 / 已退出时不计数（v4.1）。
                if (settingsDevicesManageable(TokenStore.state.value)) {
                    val cached = sync.cache.read(TokenStore.userId)
                    cachedAccountLabel = cached.accountLabel
                    cachedInstanceLabel = cached.instanceLabel
                    cached.devices.orEmpty().size
                } else -1
            },
        )
        summary = loaded.summary.copy(
            accountLabel = cachedAccountLabel,
            instanceLabel = cachedInstanceLabel,
        )
        preferencesReadError = loaded.preferencesReadError
    }

    fun toggleBasicTools(enabled: Boolean) {
        if (savingBasicTools) return
        val previous = summary.basicToolsEnabled
        savingBasicTools = true
        summary = summary.copy(basicToolsEnabled = enabled)
        scope.launch {
            try {
                context.orivaPreferences.edit { it[OrivaPreferenceKeys.basicToolsEnabled] = enabled }
                preferencesReadError = null
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                summary = summary.copy(basicToolsEnabled = previous)
                snackbar.showSnackbar("基础工具设置保存失败，请重试")
            } catch (_: Exception) {
                summary = summary.copy(basicToolsEnabled = previous)
                snackbar.showSnackbar("基础工具设置保存失败，请重试")
            } finally {
                savingBasicTools = false
            }
        }
    }

    LaunchedEffect(syncState.revision, authState.signedOut, authState.session.signedIn, located.location) { refresh() }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch { refresh() }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        modifier = Modifier.orivaAtmosphere(PageAtmosphere.QUIET),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { InkSnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item {
                InkMasthead(eyebrow = "", title = "设置",
                    modifier = Modifier.padding(top = 20.dp, bottom = 4.dp, start = 6.dp, end = 6.dp).inkReveal(0))
            }
            SettingsOverviewStructure.sections.forEachIndexed { sectionIndex, section ->
                item {
                    Text(section.title, style = InkText.meta, color = InkTone.faint,
                        modifier = Modifier.padding(top = 14.dp, start = 6.dp).inkReveal(sectionIndex + 1))
                }
                item {
                    OverviewSection(
                        section = section,
                        summaryFor = { item ->
                            when (item) {
                                SettingsOverviewItem.APPEARANCE -> {
                                    val themeName = ThemeStyleStore.current.let {
                                        if (it == ThemeStyle.INK) "墨序·${themeMode.label}" else it.label
                                    }
                                    "$themeName · ${summary.weather}"
                                }
                                SettingsOverviewItem.BASIC_TOOLS ->
                                    if (summary.basicToolsEnabled) "常用工具默认不计入分心" else "关闭后按计划名单判断"
                                SettingsOverviewItem.PLUGINS -> summary.pluginSummary
                                SettingsOverviewItem.ACCOUNT -> {
                                    val accountText = when {
                                        authState.ownershipMismatch -> accountPresentation(authState).description
                                        settingsDevicesManageable(authState) && !summary.accountLabel.isNullOrBlank() -> summary.accountLabel!!
                                        else -> accountPresentation(authState).title
                                    }
                                    if (!settingsDevicesManageable(authState)) accountText
                                    else when (val count = summary.deviceCount) {
                                        null -> "$accountText · 设备读取失败"
                                        -1 -> accountText
                                        else -> "$accountText · $count 台设备"
                                    }
                                }
                                SettingsOverviewItem.CONNECTION -> summary.instanceLabel?.takeIf { it.isNotBlank() }
                                    ?: connection.config?.instanceLabel ?: "仅本地使用"
                                SettingsOverviewItem.SECURITY ->
                                    summary.password + if (summary.actionGate) " · 执行期确认开启" else " · 执行期确认关闭"
                                SettingsOverviewItem.PERMISSIONS ->
                                    "${summary.permissions.enabled}/${summary.permissions.total} 已开启"
                            }
                        },
                        basicToolsEnabled = summary.basicToolsEnabled,
                        basicToolsSwitchEnabled = !savingBasicTools,
                        onToggleBasicTools = ::toggleBasicTools,
                        onOpen = { item ->
                            item.domain?.let(onOpenDomain) ?: onOpenPermissions()
                        },
                    )
                }
            }
            preferencesReadError?.let { error ->
                item {
                    SettingsGroup(modifier = Modifier.padding(top = 10.dp)) {
                        com.oriva.design.SettingsItem(
                            title = error,
                            detail = "当前显示默认配置，点击重新读取",
                            glyph = "!",
                            hue = InkHue.amber,
                            onClick = { scope.launch { refresh() } },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OverviewSection(
    section: SettingsOverviewSection,
    summaryFor: (SettingsOverviewItem) -> String,
    basicToolsEnabled: Boolean,
    basicToolsSwitchEnabled: Boolean,
    onToggleBasicTools: (Boolean) -> Unit,
    onOpen: (SettingsOverviewItem) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = InkTone.raised,
    ) {
        Column {
            section.items.forEachIndexed { index, item ->
                if (index > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 62.dp, end = 16.dp),
                        color = InkTone.hairline.copy(alpha = .6f),
                    )
                }
                val mark = settingsMark(item)
                if (item.isInlineSwitch) {
                    SettingsSwitchItem(
                        title = item.title,
                        detail = summaryFor(item),
                        checked = basicToolsEnabled,
                        glyph = mark.glyph,
                        hue = mark.hue,
                        enabled = basicToolsSwitchEnabled,
                        onCheckedChange = onToggleBasicTools,
                    )
                } else {
                    com.oriva.design.SettingsItem(item.title, summaryFor(item), mark.glyph, mark.hue, onClick = { onOpen(item) })
                }
            }
        }
    }
}
