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
import com.oriva.app.api.ApiClient
import com.oriva.app.api.ConnectionProbe
import com.oriva.app.api.ConnectionStore
import com.oriva.app.api.LoginAttemptGuard
import com.oriva.app.api.SystemLocationProvider
import com.oriva.app.api.TokenStore
import com.oriva.app.api.WeatherClient
import com.oriva.app.api.WeatherLocation
import com.oriva.app.api.WeatherStore
import com.oriva.app.api.classifyAuthError
import com.oriva.app.api.currentAndroidDeviceName
import com.oriva.app.api.dto.AuthResponse
import com.oriva.app.api.dto.DeviceDto
import com.oriva.app.api.dto.SendCodeRequest
import com.oriva.app.api.orivaPreferences
import com.oriva.app.security.Capability
import com.oriva.app.sync.AppSync
import com.oriva.core.api.BuildConfig
import com.oriva.design.InkSnackbarHost
import com.oriva.design.PageAtmosphere
import com.oriva.design.PersistentStatus
import com.oriva.design.ThemeMode
import com.oriva.design.orivaAtmosphere
import com.oriva.design.rememberCapabilityPermissionGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class SettingsDetailDialog { LOGIN, WEATHER_CITY }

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
    val loginAttempts = remember { LoginAttemptGuard() }
    val loginSubmitting by loginAttempts.submitting.collectAsState()
    var loginJob by remember { mutableStateOf<Job?>(null) }
    var pendingApprovalState by remember { mutableStateOf<Triple<AuthResponse, com.oriva.app.api.ConnectionState, Long>?>(null) }
    var pendingApprovalAccount by remember { mutableStateOf("") }
    LaunchedEffect(dialog) { dialogError = null }
    val snackbar = remember { SnackbarHostState() }
    var deviceReadError by remember { mutableStateOf<String?>(null) }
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
        if (cfg != null && domain == SettingsDomain.ACCOUNT) {
            val health = withContext(Dispatchers.IO) { ConnectionProbe.probeHealth(cfg) }
            ConnectionStore.publishReachability(cfg.apiBaseUrl, health.reachable)
            if (health.reachable) {
                healthSelfHosted = health.deploymentEnabled ?: health.initialized
                health.instanceLabel?.let { serverInstanceLabel = it }
            }
        }
    }
    var weatherLocation by remember { mutableStateOf<WeatherLocation?>(null) }
    var cachedWeatherLocation by remember { mutableStateOf<WeatherLocation?>(null) }
    var parkedCity by remember { mutableStateOf(ParkedCity.get(context)) }
    // U5（v4.3）：天气城市二选一——当前位置（系统定位）或手动城市；手动优先（WeatherLocationChoice）
    val locationGate = rememberCapabilityPermissionGate()
    val located by SystemLocationProvider.get(context).state.collectAsState()
    LaunchedEffect(domain, weatherLocation) {
        if (domain == SettingsDomain.APPEARANCE && weatherLocation == null) runCatching { SystemLocationProvider.get(context).resolve() }
    }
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
    }
    LaunchedEffect(domain, canManageDevices, connection.config) {
        if (domain == SettingsDomain.ACCOUNT && canManageDevices) {
            loadDevices(liveRefresh = true)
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
                            val req = sync.buildPopLoginRequest(
                                account = account,
                                password = credential.takeUnless { useCode },
                                code = credential.takeIf { useCode },
                                deviceName = currentAndroidDeviceName(),
                            )
                            val result = try {
                                api.login(req)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                dialogError = classifyAuthError(error)
                                return@launch
                            }
                            val auth = result.data
                            if (result.code == 0 && auth?.approvalStatus == "PENDING_APPROVAL" &&
                                !auth.approvalRequestId.isNullOrBlank() && !auth.pendingToken.isNullOrBlank()
                            ) {
                                pendingApprovalAccount = account
                                pendingApprovalState = Triple(auth, loginConnection, loginFenceEpoch)
                                dialog = null
                            } else if (result.code == 0 && auth?.token != null) {
                                try {
                                    if (!loginAttempts.isCurrent(attempt)) throw CancellationException("登录操作已取消")
                                    val merged = sync.commitLogin(auth, loginConnection, loginFenceEpoch, account = account)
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

    pendingApprovalState?.let { (authResp, expectedConn, expectedFence) ->
        PendingApprovalWaitingDialog(
            api = api,
            sync = sync,
            connection = expectedConn.config,
            authResponse = authResp,
            expectedConnection = expectedConn,
            expectedFenceEpoch = expectedFence,
            pendingAccount = pendingApprovalAccount,
            onApproved = {
                pendingApprovalState = null
                accountLabel = pendingApprovalAccount
                feedback("新设备审批已通过，登录成功")
                scope.launch {
                    sync.coordinator.refresh()
                    loadDevices()
                }
            },
            onCancel = { pendingApprovalState = null },
        )
    }

    Scaffold(
        modifier = Modifier.orivaAtmosphere(PageAtmosphere.QUIET),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { InkSnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                title = { Text(if (domain == SettingsDomain.ACCOUNT) "设备管理" else domain.title) },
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
            contentPadding = PaddingValues(top = 8.dp, bottom = 28.dp),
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
                            try {
                                val res = api.setPrimaryDevice(device.id)
                                if (res.code != 0) {
                                    feedback(res.message.takeIf { it.isNotBlank() } ?: "设为主设备失败")
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                feedback("设为主设备失败，请检查网络")
                            }
                            sync.coordinator.refresh()?.join()
                            loadDevices()
                        }
                    },
                    onUnbindDevice = { device ->
                        scope.launch {
                            try {
                                val res = api.unbindDevice(device.id)
                                if (res.code != 0) {
                                    feedback(res.message.takeIf { it.isNotBlank() } ?: "解绑设备失败")
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                feedback("解绑设备失败，请检查网络")
                            }
                            sync.coordinator.refresh()?.join()
                            loadDevices()
                        }
                    },
                )
                SettingsDomain.PLUGINS, SettingsDomain.CONNECTION -> Unit
            }
            if (domain == SettingsDomain.ACCOUNT) {
                deviceReadError?.let {
                    item { PersistentStatus("设备读取异常 · 详情", it) }
                }
            }
        }
    }
}
