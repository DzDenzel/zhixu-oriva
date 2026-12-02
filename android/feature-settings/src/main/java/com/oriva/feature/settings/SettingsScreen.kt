package com.oriva.feature.settings

import android.provider.Settings
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.edit
import com.oriva.app.api.ApiClient
import com.oriva.app.api.ConnectionProbe
import com.oriva.app.api.ConnectionStore
import com.oriva.app.api.LoginAttemptGuard
import com.oriva.app.api.OrivaPreferenceKeys
import com.oriva.app.api.TokenStore
import com.oriva.app.api.WeatherClient
import com.oriva.app.api.WeatherLocation
import com.oriva.app.api.WeatherStore
import com.oriva.app.api.currentAndroidDeviceName
import com.oriva.app.api.dto.BackupPasswordResetRequest
import com.oriva.app.api.dto.BackupPasswordSetRequest
import com.oriva.app.api.dto.DeviceDto
import com.oriva.app.api.dto.LoginRequest
import com.oriva.app.api.dto.SendCodeRequest
import com.oriva.app.api.orivaPreferences
import com.oriva.core.api.BuildConfig
import com.oriva.app.security.BackupPasswordStore
import com.oriva.app.sync.AppSync
import com.oriva.design.ChoiceChips
import com.oriva.design.InkHue
import com.oriva.design.InkSnackbarHost
import com.oriva.design.PageAtmosphere
import com.oriva.design.PersistentStatus
import com.oriva.design.SettingsCaption
import com.oriva.design.SettingsDivider
import com.oriva.design.SettingsGroup
import com.oriva.design.SettingsHero
import com.oriva.design.SettingsItem
import com.oriva.design.SettingsStateTag
import com.oriva.design.SettingsSwitchItem
import com.oriva.design.ThemeMode
import com.oriva.design.ThemeStyle
import com.oriva.design.ThemeStyleStore
import com.oriva.design.orivaAtmosphere
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class Dialog { LOGIN, SET_PASSWORD, RESET_PASSWORD, WEATHER_CITY }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsDetailScreen(
    domain: SettingsDomain,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    onBack: () -> Unit,
    autoOpenLogin: Boolean = false,
) {
    val context = LocalContext.current
    val api = remember { ApiClient.create() }
    val sync = remember { AppSync.get(context) }
    val syncState by sync.coordinator.state.collectAsState()
    val connection by ConnectionStore.state.collectAsState()
    val passwordStore = remember { BackupPasswordStore(context.orivaPreferences) }
    val weatherStore = remember { WeatherStore(context.orivaPreferences) }
    val weatherClient = remember { WeatherClient() }
    val scope = rememberCoroutineScope()
    var devices by remember { mutableStateOf<List<DeviceDto>>(emptyList()) }
    var loadingDevices by remember { mutableStateOf(true) }
    var refreshingDevices by remember { mutableStateOf(false) }
    var deviceRefreshNotice by remember { mutableStateOf<String?>(null) }
    var accountLabel by remember { mutableStateOf<String?>(null) }
    var serverInstanceLabel by remember { mutableStateOf<String?>(null) }
    var serverDeploymentEnabled by remember { mutableStateOf<Boolean?>(null) }
    var healthSelfHosted by remember { mutableStateOf<Boolean?>(null) }
    var dialog by remember { mutableStateOf<Dialog?>(null) }
    var dialogError by remember { mutableStateOf<String?>(null) }
    var passwordSubmitting by remember { mutableStateOf(false) }
    val loginAttempts = remember { LoginAttemptGuard() }
    val loginSubmitting by loginAttempts.submitting.collectAsState()
    var loginJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    LaunchedEffect(dialog) { dialogError = null; passwordSubmitting = false }
    val snackbar = remember { SnackbarHostState() }
    var deviceReadError by remember { mutableStateOf<String?>(null) }
    var preferencesReadError by remember { mutableStateOf<String?>(null) }
    fun feedback(text: String) { scope.launch { snackbar.showSnackbar(text) } }
    val authState by TokenStore.state.collectAsState()
    val effectiveInstanceLabel = serverInstanceLabel ?: connection.config?.instanceLabel
    val accountUi = accountPresentation(authState, accountLabel, effectiveInstanceLabel)
    val isSelfHosted = serverDeploymentEnabled ?: healthSelfHosted ?: (connection.config != null && !BuildConfig.USE_MOCK)
    LaunchedEffect(Unit) {
        while (true) { TokenStore.refreshLocalValidity(); delay(1_000) }
    }
    LaunchedEffect(domain, autoOpenLogin, authState.session.signedIn) {
        if (domain == SettingsDomain.ACCOUNT && autoOpenLogin && !authState.session.signedIn && dialog == null) {
            dialog = Dialog.LOGIN
        }
    }
    LaunchedEffect(connection.config) {
        val cfg = connection.config
        if (cfg != null && (domain == SettingsDomain.ACCOUNT || domain == SettingsDomain.SECURITY)) {
            val health = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ConnectionProbe.probeHealth(cfg) }
            ConnectionStore.publishReachability(cfg.apiBaseUrl, health.reachable)
            if (health.reachable) {
                healthSelfHosted = health.deploymentEnabled ?: health.initialized
                health.instanceLabel?.let { serverInstanceLabel = it }
            }
        }
    }
    var actionGateEnabled by remember { mutableStateOf(false) }
    var weatherLocation by remember { mutableStateOf<WeatherLocation?>(null) }
    var cachedWeatherLocation by remember { mutableStateOf<WeatherLocation?>(null) }
    var parkedCity by remember { mutableStateOf(ParkedCity.get(context)) }
    // U5（v4.3）：天气城市二选一——当前位置（系统定位）或手动城市；手动优先（WeatherLocationChoice）
    val locationGate = com.oriva.design.rememberCapabilityPermissionGate()
    val located by com.oriva.app.api.SystemLocationProvider.get(context).state.collectAsState()
    LaunchedEffect(domain, weatherLocation) {
        if (domain == SettingsDomain.APPEARANCE && weatherLocation == null) runCatching { com.oriva.app.api.SystemLocationProvider.get(context).resolve() }
    }
    var hasPassword by remember { mutableStateOf<Boolean?>(null) }
    var securityQuestion by remember { mutableStateOf<String?>(null) }
    // 设备只在「已登录且未退出」时可管理；退出后不展示上一个账号残留的设备快照（v4.1）。
    val canManageDevices = settingsDevicesManageable(authState)

    suspend fun loadDevices(liveRefresh: Boolean = false) {
        if (devices.isEmpty()) loadingDevices = true
        if (!settingsDevicesManageable(TokenStore.state.value)) {
            devices = emptyList(); accountLabel = null; serverInstanceLabel = null; serverDeploymentEnabled = null
            deviceReadError = null; deviceRefreshNotice = null; loadingDevices = false; refreshingDevices = false
            return
        }
        try {
            val cached = sync.cache.read(TokenStore.userId)
            devices = cached.devices.orEmpty()
            accountLabel = cached.accountLabel
            serverInstanceLabel = cached.instanceLabel
            serverDeploymentEnabled = cached.deploymentEnabled
            deviceReadError = null
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { deviceReadError = "本机设备快照读取失败，可重试同步" }
        loadingDevices = false

        if (liveRefresh && domain == SettingsDomain.ACCOUNT && ConnectionStore.state.value.config != null) {
            refreshingDevices = true
            deviceRefreshNotice = null
            try {
                val fresh = sync.refreshDevicesAndProfile()
                devices = fresh.devices.orEmpty()
                accountLabel = fresh.accountLabel
                serverInstanceLabel = fresh.instanceLabel
                serverDeploymentEnabled = fresh.deploymentEnabled
                deviceReadError = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (devices.isNotEmpty()) deviceRefreshNotice = "暂未连上服务器，当前显示上次同步的设备记录"
            } finally {
                refreshingDevices = false
            }
        }
    }
    LaunchedEffect(syncState.revision, canManageDevices) {
        loadDevices(liveRefresh = false)
        weatherLocation = weatherStore.location()
        cachedWeatherLocation = runCatching { weatherStore.cachedSnapshot()?.location }.getOrNull()
        hasPassword = runCatching { passwordStore.hasPassword() }.getOrDefault(false)
        securityQuestion = runCatching { passwordStore.securityQuestion() }.getOrNull()
    }
    LaunchedEffect(domain, canManageDevices, connection.config) {
        if (domain == SettingsDomain.ACCOUNT && canManageDevices) {
            loadDevices(liveRefresh = true)
        }
    }
    LaunchedEffect(context) {
        try {
            context.orivaPreferences.data.collect { preferences ->
                actionGateEnabled = preferences[OrivaPreferenceKeys.actionGateEnabled] ?: false
            }
        } catch (_: IOException) {
            preferencesReadError = "安全保护设置读取失败，请重新打开设置页"
        }
    }

    val guestOffer by sync.guestMergeOffer.collectAsState()
    guestOffer?.let { offer ->
        AlertDialog(onDismissRequest = { scope.launch { sync.chooseGuestMerge(false) } },
            title = { Text("未登录时的内容") },
            text = { Text("把未登录时的 ${offer.count} 条内容合并到此账号？") },
            confirmButton = { TextButton(onClick = { scope.launch {
                try { sync.chooseGuestMerge(true); sync.localChangesCommitted() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { feedback("合并未完成，游客内容已保留") }
            } }) { Text("合并到此账号") } },
            dismissButton = { TextButton(onClick = { scope.launch { sync.chooseGuestMerge(false) } }) { Text("保留在未登录") } })
    }

    dialog?.let { active ->
        when (active) {
            Dialog.LOGIN -> LoginDialog(
                error = dialogError,
                submitting = loginSubmitting,
                isSelfHosted = isSelfHosted,
                onDismiss = { loginAttempts.invalidate(); loginJob?.cancel(); dialog = null },
                sendCode = { account ->
                    try {
                        val result = api.sendCode(SendCodeRequest(account, "login"))
                        if (result.code == 0) null else result.message.takeIf { it.isNotBlank() } ?: "验证码发送失败"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        com.oriva.app.api.classifyAuthError(error)
                    }
                },
                onSubmit = loginSubmit@{ account, credential, useCode ->
                    if (loginJob?.isActive == true) return@loginSubmit
                    val attempt = loginAttempts.begin()
                    dialogError = null
                    loginJob = scope.launch {
                        val loginConnection = com.oriva.app.api.ConnectionStore.state.value
                        try {
                            val deviceUid = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "android-dev"
                            val result = try {
                                api.login(
                                    LoginRequest(
                                        account,
                                        password = credential.takeUnless { useCode },
                                        code = credential.takeIf { useCode },
                                        deviceUid = deviceUid,
                                        deviceName = currentAndroidDeviceName(),
                                        platform = "android"
                                    )
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                dialogError = com.oriva.app.api.classifyAuthError(error)
                                return@launch
                            }
                            val auth = result.data
                            if (result.code == 0 && auth?.token != null) {
                                try {
                                    if (!loginAttempts.isCurrent(attempt)) throw CancellationException("登录操作已取消")
                                    val merged = sync.commitLogin(auth, loginConnection)
                                    accountLabel = account
                                    feedback(if (merged != null) "登录成功，已合并 $merged 条本机内容" else "登录成功")
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) {
                                    dialogError = "登录身份保存失败，请重试"
                                    return@launch
                                }
                                dialog = null
                                sync.coordinator.refresh()
                                loadDevices()
                            } else {
                                dialogError = result.message.takeIf { it.isNotBlank() } ?: "登录失败，请稍后重试"
                            }
                        } finally {
                            loginAttempts.complete(attempt)
                        }
                    }
                }
            )
            Dialog.SET_PASSWORD -> SetPasswordDialog(
                submitting = passwordSubmitting,
                error = dialogError,
                onDismiss = { if (!passwordSubmitting) dialog = null },
                onSubmit = { password, question, answer ->
                    if (passwordSubmitting) return@SetPasswordDialog
                    passwordSubmitting = true
                    dialogError = null
                    scope.launch {
                        try {
                            val response = runCatching { api.setBackupPassword(BackupPasswordSetRequest(password, question, answer)) }.getOrNull()
                            if (response?.code == 0) {
                                passwordStore.set(password)
                                passwordStore.saveSecurityQuestion(question)
                                securityQuestion = question?.trim()?.takeIf { it.isNotEmpty() }
                                hasPassword = true
                                feedback("备用密码已设置")
                                dialog = null
                            } else {
                                dialogError = response?.message?.takeIf { it.isNotBlank() } ?: "设置失败，请检查输入或网络"
                            }
                        } finally {
                            passwordSubmitting = false
                        }
                    }
                }
            )
            Dialog.RESET_PASSWORD -> ResetPasswordDialog(
                submitting = passwordSubmitting,
                isSelfHosted = isSelfHosted,
                securityQuestion = securityQuestion,
                error = dialogError,
                onDismiss = { if (!passwordSubmitting) dialog = null },
                onSubmit = { account, credential, useCode, password ->
                    if (passwordSubmitting) return@ResetPasswordDialog
                    passwordSubmitting = true
                    dialogError = null
                    scope.launch {
                        try {
                            val effectiveUseCode = useCode && !isSelfHosted
                            val request = BackupPasswordResetRequest(
                                account,
                                code = credential.takeIf { effectiveUseCode },
                                securityAnswer = credential.takeUnless { effectiveUseCode },
                                newBackupPassword = password,
                            )
                            val response = runCatching { api.resetBackupPassword(request) }.getOrNull()
                            if (response?.code == 0) {
                                passwordStore.set(password)
                                hasPassword = true
                                feedback("备用密码已重置")
                                dialog = null
                            } else {
                                dialogError = response?.message?.takeIf { it.isNotBlank() }
                                    ?: if (isSelfHosted) "重置失败，请检查账号、密保答案或网络" else "重置失败，请检查验证码或密保答案"
                            }
                        } finally {
                            passwordSubmitting = false
                        }
                    }
                }
            )
            Dialog.WEATHER_CITY -> WeatherCitySearchPage(
                search = weatherClient::searchCities,
                onDismiss = { dialog = null },
                onSelect = { location ->
                    scope.launch {
                        weatherStore.saveLocation(location)
                        sync.weatherLocationChanged()
                        weatherLocation = location
                        ParkedCity.clear(context); parkedCity = null
                        feedback("天气城市已设为 ${location.displayName.substringBefore(" · ")}")
                        dialog = null
                    }
                },
                searchResult = weatherClient::searchCitiesResult,
            )
        }
    }

    Scaffold(
        modifier = Modifier.orivaAtmosphere(PageAtmosphere.QUIET),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { InkSnackbarHost(snackbar) },
        topBar = {
            TopAppBar(colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(containerColor = androidx.compose.ui.graphics.Color.Transparent), title = {},
                navigationIcon = {
                    androidx.compose.material3.IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val mark = settingsMark(domain)
            item {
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
                        if (canManageDevices && !loadingDevices) "${accountUi.description} · ${devices.size} 台已关联设备" else accountUi.description,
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
            when (domain) {
                SettingsDomain.APPEARANCE -> {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            SettingsCaption("主题")
                            SettingsGroup {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    com.oriva.design.ThemeStyleCards(inkDark = themeMode.isDark(androidx.compose.foundation.isSystemInDarkTheme()))
                                    Text("每套主题有自己的底色、字体与背景；切换时颜色渐变，不会重新加载页面。",
                                        style = com.oriva.design.InkText.meta, color = com.oriva.design.InkTone.faint)
                                }
                            }
                        }
                    }
                    if (ThemeStyleStore.current == ThemeStyle.INK) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                SettingsCaption("墨序 · 明暗")
                                SettingsGroup {
                                    Column(Modifier.padding(14.dp)) { com.oriva.design.ThemeSwatches(themeMode, onThemeModeChange) }
                                }
                            }
                        }
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                SettingsCaption("墨序 · 背景")
                                SettingsGroup {
                                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        com.oriva.design.BackdropSwatches()
                                        Text("背景铺在整个应用之下，切换页面时保持不动；晨雾会缓慢飘移，系统减弱动画时静止。",
                                            style = com.oriva.design.InkText.meta, color = com.oriva.design.InkTone.faint)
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
                                onUseMyLocation = {
                                    // 先申请定位；授权后改用定位，手动城市停放在列表里（v4.4：不再删除）
                                    locationGate.request(com.oriva.app.security.Capability.LOCATION) { granted ->
                                        if (granted) scope.launch {
                                            weatherLocation?.let { ParkedCity.put(context, it); parkedCity = it }
                                            if (weatherLocation != null) {
                                                weatherStore.clearLocation()
                                                sync.weatherLocationChanged()
                                                weatherLocation = null
                                            }
                                            val place = com.oriva.app.api.SystemLocationProvider.get(context).resolve(force = true)
                                            feedback(if (place != null) "天气将跟随当前位置：${place.displayName.substringBefore(" · ")}" else "暂未获取当前位置，可稍后再试或添加城市")
                                        }
                                    }
                                },
                                onAddCity = { dialog = Dialog.WEATHER_CITY },
                                onActivateCity = { city ->
                                    scope.launch {
                                        weatherStore.saveLocation(city)
                                        sync.weatherLocationChanged()
                                        weatherLocation = city
                                        ParkedCity.clear(context); parkedCity = null
                                        feedback("今日页改为显示 ${city.displayName.substringBefore(" · ")} 的天气")
                                    }
                                },
                                onRemoveCity = {
                                    scope.launch {
                                        val wasActive = weatherLocation != null
                                        if (wasActive) {
                                            weatherStore.clearLocation()
                                            sync.weatherLocationChanged()
                                            weatherLocation = null
                                        }
                                        ParkedCity.clear(context); parkedCity = null
                                        feedback(if (wasActive) "已移除手动城市，改为跟随当前位置" else "已移除手动城市")
                                    }
                                },
                            )
                        }
                    }
                }
                SettingsDomain.ACCOUNT -> {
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
                                        onClick = { dialog = Dialog.LOGIN },
                                    )
                                    rendered = true
                                }
                                if (accountUi.showSignOut) {
                                    if (rendered) SettingsDivider(inset = 14.dp)
                                    SettingsItem("退出登录", "本地计划与记录会保留", titleColor = MaterialTheme.colorScheme.error, onClick = {
                                        loginAttempts.invalidate()
                                        loginJob?.cancel()
                                        scope.launch {
                                            try {
                                                sync.withSessionChange { TokenStore.signOut(context.orivaPreferences) }
                                                feedback("已退出登录，本地数据已保留")
                                            } catch (cancelled: CancellationException) { throw cancelled }
                                            catch (_: Exception) { feedback("退出登录保存失败，请重试") }
                                        }
                                    })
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
                                    style = com.oriva.design.InkText.caption,
                                    color = com.oriva.design.InkTone.soft,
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
                                onPrimary = {
                                    scope.launch {
                                        runCatching { api.setPrimaryDevice(device.id) }
                                            .onFailure { feedback("设为主设备失败，请检查网络") }
                                        sync.coordinator.refresh()?.join()
                                        loadDevices()
                                    }
                                },
                                onUnbind = {
                                    scope.launch {
                                        runCatching { api.unbindDevice(device.id) }
                                            .onFailure { feedback("解绑设备失败，请检查网络") }
                                        sync.coordinator.refresh()?.join()
                                        loadDevices()
                                    }
                                },
                            )
                        }
                    }
                }
                SettingsDomain.SECURITY -> {
                    item {
                        SettingsGroup {
                            SettingsSwitchItem(
                                "执行期动作确认",
                                if (hasPassword == false) "需先设置备用密码；开启后，执行期间暂停、编辑或删除计划需要输入"
                                else "开启后，执行期间暂停、编辑或删除计划需要备用密码",
                                actionGateEnabled,
                            ) { enabled ->
                                scope.launch {
                                    runCatching { context.orivaPreferences.edit { it[OrivaPreferenceKeys.actionGateEnabled] = enabled } }
                                        .onFailure { feedback("动作确认设置保存失败，请重试") }
                                }
                            }
                        }
                    }
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            SettingsCaption("密码")
                            SettingsGroup {
                                val resetDetail = if (isSelfHosted) "通过密保问题重置" else "通过验证码或密保问题重置"
                                if (hasPassword == true) {
                                    SettingsItem("修改备用密码", "设置一个新的 4–16 位密码", onClick = { dialog = Dialog.SET_PASSWORD })
                                    SettingsDivider(inset = 14.dp)
                                    SettingsItem("忘记密码", resetDetail, onClick = { dialog = Dialog.RESET_PASSWORD })
                                } else {
                                    SettingsItem("设置备用密码", "4–16 位，用于敏感操作确认", onClick = { dialog = Dialog.SET_PASSWORD })
                                    SettingsDivider(inset = 14.dp)
                                    SettingsItem("已在其他设备设置过", "${resetDetail}后在本机使用", onClick = { dialog = Dialog.RESET_PASSWORD })
                                }
                            }
                        }
                    }
                }
                SettingsDomain.PLUGINS, SettingsDomain.CONNECTION -> Unit
            }
            if (domain == SettingsDomain.ACCOUNT) {
                deviceReadError?.let {
                    item { PersistentStatus("设备读取异常 · 详情", it) }
                }
            }
            if (domain == SettingsDomain.SECURITY) {
                preferencesReadError?.let {
                    item { PersistentStatus("设置读取异常 · 详情", it) }
                }
            }
        }
    }
}

@Composable
private fun DeviceRow(device: DeviceDto, onPrimary: () -> Unit, onUnbind: () -> Unit) {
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

@Composable
private fun LoginDialog(
    submitting: Boolean,
    isSelfHosted: Boolean,
    onDismiss: () -> Unit,
    sendCode: suspend (String) -> String?,
    error: String?,
    onSubmit: (String, String, Boolean) -> Unit
) {
    val scope = rememberCoroutineScope()
    var account by remember { mutableStateOf("") }
    var credential by remember { mutableStateOf("") }
    var useCode by remember(isSelfHosted) { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }
    var cooldown by remember { mutableIntStateOf(0) }
    var sendMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(cooldown) {
        if (cooldown > 0) {
            delay(1_000)
            cooldown--
        }
    }

    FormDialog(
        title = "账号登录",
        onDismiss = onDismiss,
        valid = !submitting && account.isNotBlank() && credential.isNotBlank(),
        onConfirm = { onSubmit(account.trim(), credential, useCode && !isSelfHosted) },
        error = error,
        confirmLabel = if (submitting) "登录中…" else "确认",
        dismissEnabled = !submitting,
    ) {
        OutlinedTextField(account, { account = it }, label = { Text("手机号或邮箱") }, singleLine = true, enabled = !submitting)
        if (!isSelfHosted) {
            ChoiceChips(
                listOf(false to "密码登录", true to "验证码登录"),
                useCode,
                { useCode = it; credential = ""; sendMessage = null },
            )
        }
        val codeMode = useCode && !isSelfHosted
        OutlinedTextField(
            credential,
            { credential = it },
            label = { Text(if (codeMode) "验证码" else "密码") },
            singleLine = true,
            enabled = !submitting,
            visualTransformation = if (codeMode || showPassword) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = if (codeMode) KeyboardType.Number else KeyboardType.Password),
            trailingIcon = if (codeMode) {
                {
                    TextButton(
                        onClick = {
                            scope.launch {
                                val err = sendCode(account.trim())
                                sendMessage = err
                                if (err == null) cooldown = 60
                            }
                        },
                        enabled = !submitting && account.isNotBlank() && cooldown == 0,
                    ) { Text(if (cooldown > 0) "${cooldown}s" else "获取验证码") }
                }
            } else {
                {
                    IconButton(onClick = { showPassword = !showPassword }) {
                        Icon(
                            if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                            contentDescription = if (showPassword) "隐藏密码" else "显示密码",
                        )
                    }
                }
            },
        )
        sendMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun SetPasswordDialog(
    submitting: Boolean,
    onDismiss: () -> Unit,
    error: String?,
    onSubmit: (String, String?, String?) -> Unit,
) {
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var question by remember { mutableStateOf("") }
    var answer by remember { mutableStateOf("") }
    FormDialog(
        title = "设置备用密码",
        onDismiss = onDismiss,
        valid = !submitting && password.length in 4..16,
        onConfirm = { onSubmit(password, question.ifBlank { null }, answer.ifBlank { null }) },
        error = error,
        confirmLabel = if (submitting) "提交中…" else "确认",
        dismissEnabled = !submitting,
    ) {
        OutlinedTextField(
            password,
            { if (it.length <= 16) password = it },
            label = { Text("4–16 位备用密码") },
            singleLine = true,
            enabled = !submitting,
            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = {
                IconButton(onClick = { showPassword = !showPassword }) {
                    Icon(
                        if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        contentDescription = if (showPassword) "隐藏密码" else "显示密码",
                    )
                }
            },
        )
        OutlinedTextField(question, { question = it }, label = { Text("密保问题（可选，建议填写）") }, singleLine = true, enabled = !submitting)
        OutlinedTextField(answer, { answer = it }, label = { Text("密保答案（可选）") }, singleLine = true, enabled = !submitting)
    }
}

@Composable
private fun ResetPasswordDialog(
    submitting: Boolean,
    isSelfHosted: Boolean,
    securityQuestion: String?,
    onDismiss: () -> Unit,
    error: String?,
    onSubmit: (String, String, Boolean, String) -> Unit,
) {
    var account by remember { mutableStateOf("") }
    var credential by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var useCode by remember(isSelfHosted) { mutableStateOf(!isSelfHosted) }
    val codeMode = useCode && !isSelfHosted
    FormDialog(
        title = "重置备用密码",
        onDismiss = onDismiss,
        valid = !submitting && account.isNotBlank() && credential.isNotBlank() && password.length in 4..16,
        onConfirm = { onSubmit(account.trim(), credential.trim(), codeMode, password) },
        error = error,
        confirmLabel = if (submitting) "提交中…" else "确认",
        dismissEnabled = !submitting,
    ) {
        OutlinedTextField(account, { account = it }, label = { Text("手机号或邮箱") }, singleLine = true, enabled = !submitting)
        if (!isSelfHosted) {
            ChoiceChips(listOf(true to "验证码", false to "密保答案"), useCode, { useCode = it; credential = "" })
        }
        if (!codeMode) {
            Text(
                securityQuestion?.let { "密保问题：$it" } ?: "请输入设置备用密码时填写的密保答案",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedTextField(
            credential,
            { credential = it },
            label = { Text(if (codeMode) "验证码" else "密保答案") },
            singleLine = true,
            enabled = !submitting,
        )
        OutlinedTextField(
            password,
            { if (it.length <= 16) password = it },
            label = { Text("新备用密码（4–16 位）") },
            singleLine = true,
            enabled = !submitting,
            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = {
                IconButton(onClick = { showPassword = !showPassword }) {
                    Icon(
                        if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        contentDescription = if (showPassword) "隐藏密码" else "显示密码",
                    )
                }
            },
        )
    }
}

@Composable
private fun FormDialog(
    title: String,
    onDismiss: () -> Unit,
    valid: Boolean,
    onConfirm: () -> Unit,
    error: String? = null,
    confirmLabel: String = "确认",
    dismissEnabled: Boolean = true,
    fields: @Composable ColumnScope.() -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) { fields(); error?.let { Text(it, color = MaterialTheme.colorScheme.error) } } },
        confirmButton = { Button(modifier = Modifier.heightIn(min = 48.dp), onClick = onConfirm, enabled = valid) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = dismissEnabled, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") } }
    )
}

