package com.oriva.feature.settings

import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.edit
import com.oriva.app.api.ApiClient
import com.oriva.app.api.ConnectionProbe
import com.oriva.app.api.ConnectionStore
import com.oriva.app.api.LoginAttemptGuard
import com.oriva.app.api.OrivaPreferenceKeys
import com.oriva.app.api.SystemLocationProvider
import com.oriva.app.api.TokenStore
import com.oriva.app.api.WeatherClient
import com.oriva.app.api.WeatherLocation
import com.oriva.app.api.WeatherStore
import com.oriva.app.api.classifyAuthError
import com.oriva.app.api.currentAndroidDeviceName
import com.oriva.app.api.dto.BackupPasswordResetRequest
import com.oriva.app.api.dto.BackupPasswordSetRequest
import com.oriva.app.api.dto.DeviceDto
import com.oriva.app.api.dto.LoginRequest
import com.oriva.app.api.dto.SendCodeRequest
import com.oriva.app.api.orivaPreferences
import com.oriva.app.security.BackupPasswordStore
import com.oriva.app.security.Capability
import com.oriva.app.sync.AppSync
import com.oriva.core.api.BuildConfig
import com.oriva.design.InkSnackbarHost
import com.oriva.design.PageAtmosphere
import com.oriva.design.PersistentStatus
import com.oriva.design.ThemeMode
import com.oriva.design.orivaAtmosphere
import com.oriva.design.rememberCapabilityPermissionGate
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class SettingsDetailDialog { LOGIN, SET_PASSWORD, RESET_PASSWORD, WEATHER_CITY }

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
    var dialog by remember { mutableStateOf<SettingsDetailDialog?>(null) }
    var dialogError by remember { mutableStateOf<String?>(null) }
    var passwordSubmitting by remember { mutableStateOf(false) }
    val loginAttempts = remember { LoginAttemptGuard() }
    val loginSubmitting by loginAttempts.submitting.collectAsState()
    var loginJob by remember { mutableStateOf<Job?>(null) }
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
            dialog = SettingsDetailDialog.LOGIN
        }
    }
    LaunchedEffect(connection.config) {
        val cfg = connection.config
        if (cfg != null && (domain == SettingsDomain.ACCOUNT || domain == SettingsDomain.SECURITY)) {
            val health = withContext(Dispatchers.IO) { ConnectionProbe.probeHealth(cfg) }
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
    val locationGate = rememberCapabilityPermissionGate()
    val located by SystemLocationProvider.get(context).state.collectAsState()
    LaunchedEffect(domain, weatherLocation) {
        if (domain == SettingsDomain.APPEARANCE && weatherLocation == null) runCatching { SystemLocationProvider.get(context).resolve() }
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
        AlertDialog(
            onDismissRequest = { scope.launch { sync.chooseGuestMerge(false) } },
            title = { Text("未登录时的内容") },
            text = { Text("把未登录时的 ${offer.count} 条内容合并到此账号？") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        try { sync.chooseGuestMerge(true); sync.localChangesCommitted() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { feedback("合并未完成，游客内容已保留") }
                    }
                }) { Text("合并到此账号") }
            },
            dismissButton = { TextButton(onClick = { scope.launch { sync.chooseGuestMerge(false) } }) { Text("保留在未登录") } },
        )
    }

    dialog?.let { active ->
        when (active) {
            SettingsDetailDialog.LOGIN -> LoginDialog(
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
                        classifyAuthError(error)
                    }
                },
                onSubmit = loginSubmit@{ account, credential, useCode ->
                    if (loginJob?.isActive == true) return@loginSubmit
                    val attempt = loginAttempts.begin()
                    dialogError = null
                    loginJob = scope.launch {
                        val loginConnection = ConnectionStore.state.value
                        val loginFenceEpoch = TokenStore.currentFenceEpoch()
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
                                dialogError = classifyAuthError(error)
                                return@launch
                            }
                            val auth = result.data
                            if (result.code == 0 && auth?.token != null) {
                                try {
                                    if (!loginAttempts.isCurrent(attempt)) throw CancellationException("登录操作已取消")
                                    val merged = sync.commitLogin(auth, loginConnection, loginFenceEpoch)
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
            SettingsDetailDialog.SET_PASSWORD -> SetPasswordDialog(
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
            SettingsDetailDialog.RESET_PASSWORD -> ResetPasswordDialog(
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
            SettingsDetailDialog.WEATHER_CITY -> WeatherCitySearchPage(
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
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                title = {},
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp),
            contentPadding = PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                SettingsDetailHero(
                    domain = domain,
                    weatherLocation = weatherLocation,
                    cachedWeatherLocation = cachedWeatherLocation,
                    located = located,
                    authState = authState,
                    accountUi = accountUi,
                    canManageDevices = canManageDevices,
                    loadingDevices = loadingDevices,
                    deviceCount = devices.size,
                    hasPassword = hasPassword,
                    actionGateEnabled = actionGateEnabled,
                )
            }
            when (domain) {
                SettingsDomain.APPEARANCE -> appearanceSettingsItems(
                    themeMode = themeMode,
                    onThemeModeChange = onThemeModeChange,
                    weatherLocation = weatherLocation,
                    parkedCity = parkedCity,
                    located = located,
                    onUseMyLocation = {
                        // 先申请定位；授权后改用定位，手动城市停放在列表里（v4.4：不再删除）
                        locationGate.request(Capability.LOCATION) { granted ->
                            if (granted) scope.launch {
                                weatherLocation?.let { ParkedCity.put(context, it); parkedCity = it }
                                if (weatherLocation != null) {
                                    weatherStore.clearLocation()
                                    sync.weatherLocationChanged()
                                    weatherLocation = null
                                }
                                val place = SystemLocationProvider.get(context).resolve(force = true)
                                feedback(if (place != null) "天气将跟随当前位置：${place.displayName.substringBefore(" · ")}" else "暂未获取当前位置，可稍后再试或添加城市")
                            }
                        }
                    },
                    onAddCity = { dialog = SettingsDetailDialog.WEATHER_CITY },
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
                SettingsDomain.ACCOUNT -> accountSettingsItems(
                    authState = authState,
                    accountLabel = accountLabel,
                    effectiveInstanceLabel = effectiveInstanceLabel,
                    accountUi = accountUi,
                    isSelfHosted = isSelfHosted,
                    canManageDevices = canManageDevices,
                    loadingDevices = loadingDevices,
                    refreshingDevices = refreshingDevices,
                    deviceRefreshNotice = deviceRefreshNotice,
                    devices = devices,
                    onOpenLogin = { dialog = SettingsDetailDialog.LOGIN },
                    onSignOut = {
                        loginAttempts.invalidate()
                        loginJob?.cancel()
                        scope.launch {
                            try {
                                sync.withSessionChange { TokenStore.signOut(context.orivaPreferences) }
                                feedback("已退出登录，本地数据已保留")
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { feedback("退出登录保存失败，请重试") }
                        }
                    },
                    onSetPrimaryDevice = { device ->
                        scope.launch {
                            runCatching { api.setPrimaryDevice(device.id) }
                                .onFailure { feedback("设为主设备失败，请检查网络") }
                            sync.coordinator.refresh()?.join()
                            loadDevices()
                        }
                    },
                    onUnbindDevice = { device ->
                        scope.launch {
                            runCatching { api.unbindDevice(device.id) }
                                .onFailure { feedback("解绑设备失败，请检查网络") }
                            sync.coordinator.refresh()?.join()
                            loadDevices()
                        }
                    },
                )
                SettingsDomain.SECURITY -> securitySettingsItems(
                    hasPassword = hasPassword,
                    actionGateEnabled = actionGateEnabled,
                    isSelfHosted = isSelfHosted,
                    onToggleActionGate = { enabled ->
                        scope.launch {
                            runCatching { context.orivaPreferences.edit { it[OrivaPreferenceKeys.actionGateEnabled] = enabled } }
                                .onFailure { feedback("动作确认设置保存失败，请重试") }
                        }
                    },
                    onOpenSetPassword = { dialog = SettingsDetailDialog.SET_PASSWORD },
                    onOpenResetPassword = { dialog = SettingsDetailDialog.RESET_PASSWORD },
                )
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
