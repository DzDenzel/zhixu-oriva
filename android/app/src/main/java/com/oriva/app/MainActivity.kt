package com.oriva.app

import android.annotation.SuppressLint
import android.content.Intent
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.scaleIn
import com.oriva.design.Ink
import com.oriva.design.orivaBackdrop
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.animation.core.tween
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import com.oriva.design.LocalSharedScope
import com.oriva.design.LocalSharedVisibility
import com.oriva.design.LocalReducedMotion
import com.oriva.app.api.AuthSession
import com.oriva.app.api.orivaPreferences
import com.oriva.app.engine.ExecutionFeedback
import com.oriva.app.engine.FeedbackKind
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.toArgb
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.oriva.app.api.ApiClient
import com.oriva.app.api.TokenStore
import com.oriva.app.api.OrivaPreferenceKeys
import com.oriva.app.api.dto.DeviceRegisterRequest
import com.oriva.app.sync.AppSync
import com.oriva.app.record.RecordStore
import androidx.datastore.preferences.core.edit
import com.oriva.design.NavigationBar
import com.oriva.design.OrivaTheme
import com.oriva.design.ThemeMode
import com.oriva.design.TopLevelDestination
import com.oriva.design.UIStatePanel
import com.oriva.design.UiState
import com.oriva.feature.plan.JournalScreen
import com.oriva.feature.plan.PlanDetailScreen
import com.oriva.feature.plan.PlanEditScreen
import com.oriva.feature.plan.PlanScreen
import com.oriva.feature.plan.TodayScreen
import com.oriva.feature.plan.TodayLocalKey
import com.oriva.feature.plan.TodayLocalPhase
import com.oriva.feature.plan.TodayLocalStateHolder
import com.oriva.feature.plan.PlanActionGate
import com.oriva.feature.plan.PendingPlanAction
import com.oriva.feature.plan.PlanActionDialogHost
import com.oriva.feature.plan.ProtectedPlanAction
import com.oriva.feature.plan.requestOrRunPlanAction
import com.oriva.feature.settings.SettingsScreen
import com.oriva.feature.settings.SettingsDetailScreen
import com.oriva.feature.settings.SettingsDomain
import com.oriva.feature.settings.PluginSettingsScreen
import com.oriva.feature.settings.PluginDetailScreen
import com.oriva.feature.settings.PluginRepositoryScreen
import com.oriva.feature.settings.PermissionSettingsScreen
import com.oriva.feature.stats.StatsScreen
import com.oriva.plugin.PluginSourceType
import com.oriva.app.brand.BrandSplash
import com.oriva.app.brand.processSplashEntry
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val showColdSplash = processSplashEntry.claim()
        android.util.Log.i(
            "OrivaSplash",
            "activity-created instance=${System.identityHashCode(this)} cold=$showColdSplash uptimeMs=${android.os.SystemClock.uptimeMillis()}",
        )
        // BUG-103：系统启动窗口退场后、Compose 首帧前，窗口底露出的是 Theme.Oriva 的浅色启动底。
        // 非墨序主题明暗固定，直接把窗口底换成所选主题页面底色；墨序沿用随系统明暗的原资源。
        com.oriva.design.ThemeStyleStore.current.takeIf { it != com.oriva.design.ThemeStyle.INK }?.let { style ->
            val ground = com.oriva.design.InkPalettes.of(style, style.isDark(com.oriva.design.ThemeMode.SYSTEM, false)).ground
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(ground.toArgb()))
        }
        val systemSplashGone = mutableStateOf(android.os.Build.VERSION.SDK_INT < 31)
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            splashScreen.setOnExitAnimationListener {
                android.util.Log.i("OrivaSplash", "system-splash-exit uptimeMs=${android.os.SystemClock.uptimeMillis()}")
                it.remove()
                systemSplashGone.value = true
            }
        }
        setContent {
            AppRoot(showColdSplash, systemSplashGone.value) { dark ->
                // 手动主题可能与系统相反，系统栏图标必须使用实际主题。
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark },
                    navigationBarStyle = SystemBarStyle.auto(0xE6FFFFFF.toInt(), 0x801B1B1B.toInt()) { dark }
                )
            }
        }
    }
}

@Composable
private fun AppRoot(showColdSplash: Boolean, systemSplashGone: Boolean, onThemeChanged: (Boolean) -> Unit) {
    val context = LocalContext.current
    val preference = remember { ThemePreference(context) }
    var themeMode by remember { mutableStateOf(ThemeMode.SYSTEM) }
    var loaded by remember { mutableStateOf(false) }
    var needsConnectionChoice by remember { mutableStateOf(false) }
    var openAccountAfterOnboarding by remember { mutableStateOf(false) }
    var connecting by remember { mutableStateOf(false) }
    var choosingConnection by remember { mutableStateOf(false) }
    var connectionError by remember { mutableStateOf<String?>(null) }
    var loadError by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var splashVisible by remember { mutableStateOf(showColdSplash) }
    var revealComplete by remember { mutableStateOf(false) }
    val todayHolder = remember { TodayLocalStateHolder.get(context) }
    val todayState by todayHolder.state.collectAsState()
    var todayKey by remember { mutableStateOf<TodayLocalKey?>(null) }
    LaunchedEffect(retry) {
        loadError = false
        try {
            val restored = withContext(Dispatchers.IO) {
                com.oriva.app.api.ConnectionStore.restore(context.orivaPreferences)
                com.oriva.plugin.PluginPublicTransport.get = com.oriva.app.api.ConnectionHttp::publicGet
                TokenStore.restore(context.orivaPreferences)
                // Preserve request history from the former settings-only location launcher.
                if (context.orivaPreferences.data.first()[com.oriva.app.api.OrivaPreferenceKeys.locationPermissionRequested] == true) {
                    context.getSharedPreferences("capability_requests", android.content.Context.MODE_PRIVATE)
                        .edit().putBoolean(com.oriva.app.security.Capability.LOCATION.name, true).apply()
                }
                com.oriva.plugin.PluginConfigurationStore(context).registerLegacyOwner(
                    TokenStore.legacyOwnerScope(context.orivaPreferences.data.first()))
                val key = TodayLocalKey(
                    userId = TokenStore.localDataUserId,
                    scope = TokenStore.state.value.dataScope,
                    dateKey = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date()),
                )
                key to preference.mode.first()
            }
            todayKey = restored.first
            if (showColdSplash) todayHolder.prefetch(restored.first)
            themeMode = restored.second
            needsConnectionChoice = com.oriva.app.api.ConnectionStore.needsChoice(context.orivaPreferences)
            loaded = true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { loadError = true }
    }
    // 系统栏图标跟随实际明暗：墨序看明暗设置，其他主题有固定明暗
    val dark = com.oriva.design.ThemeStyleStore.current.isDark(themeMode, isSystemInDarkTheme())
    SideEffect { onThemeChanged(dark) }
    // BUG-103：系统启动窗口底色跟随所选主题（API 33+，下次冷启动生效）；偏好读完后再同步，避免用默认明暗误写
    val themeStyle = com.oriva.design.ThemeStyleStore.current
    LaunchedEffect(loaded, themeStyle, themeMode) {
        if (loaded) (context as? android.app.Activity)?.let { com.oriva.app.brand.SplashThemeSync.sync(it, themeStyle, themeMode) }
    }
    OrivaTheme(themeMode = themeMode) {
        val reducedMotion = LocalReducedMotion.current
        // 偏好读取期间（加载骨架）也铺主题底色，不露出窗口的浅色启动底（BUG-103）
        Box(Modifier.fillMaxSize().background(com.oriva.design.InkTone.ground)) {
        if (!loaded) {
            UIStatePanel(if (loadError) UiState.ERROR else UiState.LOADING,
                message = if (loadError) "本机偏好读取失败，请重试" else null,
                onAction = if (loadError) ({ retry++ }) else null)
        } else if (BuildConfig.IS_LEGACY_BRIDGE) {
            com.oriva.app.migration.LegacyBridgeScreen()
        } else if (needsConnectionChoice) {
            androidx.activity.compose.BackHandler(enabled = connecting) { connecting = false }
            if (connecting) {
                com.oriva.feature.settings.ConnectionSettingsScreen(
                    onBack = { connecting = false },
                    onLogin = {
                        openAccountAfterOnboarding = true
                        needsConnectionChoice = false
                    },
                    firstRun = true,
                    onFinishFirstRun = { needsConnectionChoice = false },
                )
            } else FirstConnectionScreen(choosingConnection, connectionError, onLocal = {
                if (!choosingConnection) scope.launch {
                    choosingConnection = true
                    try {
                        TokenStore.changeConnection(context.orivaPreferences, null)
                        needsConnectionChoice = false
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { connectionError = "选择保存失败，请重试" }
                    finally { choosingConnection = false }
                }
            }, onConnect = { connecting = true }, onMigratedFromLegacy = {
                todayKey = TodayLocalKey(
                    userId = TokenStore.localDataUserId,
                    scope = TokenStore.state.value.dataScope,
                    dateKey = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date()),
                )
                openAccountAfterOnboarding = !TokenStore.signedIn && com.oriva.app.api.ConnectionStore.state.value.config != null
                needsConnectionChoice = false
            })
        } else todayKey?.let { key ->
            val decision = startupContentDecision(showColdSplash, splashVisible, revealComplete, key, todayState)
            when (decision.stage) {
                StartupContentStage.BLOCKED -> Unit
                StartupContentStage.FULL -> AppContent(
                    themeMode = themeMode,
                    snackbar = snackbar,
                    splashVisible = splashVisible,
                    todayHolder = todayHolder,
                    todayKey = key,
                    initialOpenAccount = openAccountAfterOnboarding,
                    onConsumedInitialOpenAccount = { openAccountAfterOnboarding = false },
                ) { mode ->
                    scope.launch {
                        try { preference.save(mode); themeMode = mode }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { snackbar.showSnackbar("主题保存失败，请重试") }
                    }
                }
            }
        }
        if (splashVisible) BrandSplash(systemSplashGone) { splashVisible = false }
        LaunchedEffect(showColdSplash, systemSplashGone, splashVisible, reducedMotion) {
            if (showColdSplash && systemSplashGone && splashVisible && !reducedMotion) {
                delay(600L)
                revealComplete = true
            }
        }
        LaunchedEffect(todayState.key, todayState.phase, todayKey) {
            if (todayState.key == todayKey && todayState.phase == TodayLocalPhase.READY) {
                android.util.Log.i(
                    "OrivaSplash",
                    "local-ready event=state-commit success=${todayState.read?.error == null} presented=false",
                )
            }
        }
        }
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@SuppressLint("InlinedApi")
@Composable
private fun AppContent(
    themeMode: ThemeMode,
    snackbar: SnackbarHostState,
    splashVisible: Boolean,
    todayHolder: TodayLocalStateHolder,
    todayKey: TodayLocalKey,
    initialOpenAccount: Boolean = false,
    onConsumedInitialOpenAccount: () -> Unit = {},
    onThemeModeChange: (ThemeMode) -> Unit,
) {
    val reducedMotion = LocalReducedMotion.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val sync = remember { AppSync.get(context) }
    val notificationStore by remember { lazy { RecordStore(context) } }
    val notificationGate by remember { lazy {
        PlanActionGate(notificationStore, sync = sync)
    } }
    val notificationScope = rememberCoroutineScope()
    var notificationAction by remember { mutableStateOf<PendingPlanAction?>(null) }
    if (notificationAction != null) PlanActionDialogHost(notificationGate, notificationAction) { notificationAction = null }
    val commitLogged = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    SideEffect {
        if (commitLogged.compareAndSet(false, true)) {
            android.util.Log.i("OrivaSplash", "full-content-commit event=composition-commit presented=false")
        }
    }
    LaunchedEffect(splashVisible) {
        if (splashVisible) return@LaunchedEffect
        androidx.compose.runtime.withFrameNanos { }
        androidx.compose.runtime.withFrameNanos { }
        android.util.Log.i("OrivaSplash", "startup-effects-after-frame-boundary presented=unverified")
        sync.coordinator.coldStart()
        sync.withLocalMutation { ExecutionService.reconcile(context) }
        sync.setAppForeground(true)
        sync.refreshPendingApprovals()
        sync.checkClientRelease(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
    }

    val pendingApprovals by sync.pendingApprovals.collectAsState()
    val deviceRevoked by sync.deviceRevokedEvent.collectAsState()
    val latestRelease by sync.latestRelease.collectAsState()
    var dismissedApprovalIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var approvalDecisionBusy by remember { mutableStateOf(false) }
    var approvalDecisionError by remember { mutableStateOf<String?>(null) }
    var dismissedRequiredUpgrade by remember { mutableStateOf(false) }

    val activeIncomingApproval = pendingApprovals.firstOrNull { it.requestId !in dismissedApprovalIds }
    if (activeIncomingApproval != null) {
        com.oriva.feature.settings.IncomingDeviceApprovalDialog(
            approval = activeIncomingApproval,
            submitting = approvalDecisionBusy,
            error = approvalDecisionError,
            onDecision = { decision, code ->
                if (!approvalDecisionBusy) {
                    approvalDecisionBusy = true
                    approvalDecisionError = null
                    lifecycleOwner.lifecycleScope.launch {
                        try {
                            val res = withContext(Dispatchers.IO) {
                                sync.submitApprovalDecision(activeIncomingApproval.requestId, decision, code)
                            }
                            if (res.code == 0) {
                                lifecycleOwner.lifecycleScope.launch {
                                    snackbar.showSnackbar(if (decision == "APPROVE") "已批准新设备登录" else "已拒绝本次登录请求")
                                }
                            } else if (res.code == 1005) {
                                dismissedApprovalIds = dismissedApprovalIds + activeIncomingApproval.requestId
                                lifecycleOwner.lifecycleScope.launch { snackbar.showSnackbar("该审批请求已处理或已过期") }
                            } else {
                                approvalDecisionError = res.message.takeIf { it.isNotBlank() } ?: "审批提交失败"
                            }
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Exception) {
                            approvalDecisionError = "网络异常，请重试"
                        } finally {
                            approvalDecisionBusy = false
                        }
                    }
                }
            },
            onDismissLater = {
                approvalDecisionError = null
                dismissedApprovalIds = dismissedApprovalIds + activeIncomingApproval.requestId
            },
        )
    }

    if (deviceRevoked) {
        AlertDialog(
            onDismissRequest = { sync.consumeDeviceRevokedEvent() },
            title = { androidx.compose.material3.Text("当前设备登录已注销") },
            text = { androidx.compose.material3.Text("你的账号已移除或解绑当前设备，本地离线记录已保留；如需恢复同步，请重新登录。") },
            confirmButton = {
                Button(onClick = { sync.consumeDeviceRevokedEvent() }) {
                    androidx.compose.material3.Text("我知道了")
                }
            },
        )
    }

    val requiredUpgrade = latestRelease?.takeIf { it.comparison == "UPGRADE_REQUIRED" && !dismissedRequiredUpgrade }
    if (requiredUpgrade != null) {
        val dlUrl = (requiredUpgrade.androidDownloadUrl ?: requiredUpgrade.releasePageUrl)
            ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        AlertDialog(
            onDismissRequest = { dismissedRequiredUpgrade = true },
            title = { androidx.compose.material3.Text("需要升级知序客户端") },
            text = {
                androidx.compose.material3.Text(
                    "当前后端 v${requiredUpgrade.serverVersion} 要求客户端至少为 v${requiredUpgrade.minClientVersion}（推荐 v${requiredUpgrade.recommendedClientVersion}）。",
                )
            },
            confirmButton = {
                if (dlUrl != null) {
                    Button(onClick = {
                        dismissedRequiredUpgrade = true
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(dlUrl)))
                        }
                    }) { androidx.compose.material3.Text("前往下载") }
                } else {
                    Button(onClick = { dismissedRequiredUpgrade = true }) {
                        androidx.compose.material3.Text("确定")
                    }
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { dismissedRequiredUpgrade = true }) {
                    androidx.compose.material3.Text("稍后")
                }
            },
        )
    }

    DisposableEffect(lifecycleOwner) {
        // Keep this mark in the process owner: the old Activity can be destroyed
        // while the service/process stays alive. Attachment and rotation do not check.
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                sync.foregroundGate.stopped((context as? android.app.Activity)?.isChangingConfigurations == true)
            }
            if (event == Lifecycle.Event.ON_RESUME) {
                if (sync.foregroundGate.resumed()) sync.coordinator.foregrounded()
                lifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    sync.withLocalMutation {
                        com.oriva.app.record.PlanAlarmScheduler(context).reconcile()
                        ExecutionService.reconcile(context)
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }


    val navController = rememberNavController()
    LaunchedEffect(initialOpenAccount, navController) {
        if (initialOpenAccount) {
            onConsumedInitialOpenAccount()
            navController.navigate("settings/${SettingsDomain.ACCOUNT.route}?autoLogin=true") { launchSingleTop = true }
        }
    }
    LaunchedEffect(navController) {
        val activity = context as? android.app.Activity
        val incoming = activity?.intent
        if (incoming?.getStringExtra("notification_scope") == TokenStore.state.value.dataScope) {
            val planId = incoming.getLongExtra("notification_plan_id", Long.MIN_VALUE)
            if (planId != Long.MIN_VALUE) navController.navigate("detail/$planId")
            if (incoming.getBooleanExtra("end_plan", false) && planId != Long.MIN_VALUE) {
                val plan = withContext(Dispatchers.IO) { notificationStore.plan(planId) }
                if (plan != null && notificationGate.needsEndChoice(plan, ProtectedPlanAction.PAUSE)) {
                    requestOrRunPlanAction(notificationGate, plan, ProtectedPlanAction.PAUSE,
                        onPrompt = { notificationAction = it },
                        onCompleted = { warning -> notificationScope.launch { snackbar.showSnackbar(warning ?: "已结束本次计划") } })
                }
            }
        }
        if (incoming?.getBooleanExtra("reminder_settings", false) == true) navController.navigate("settings/reminders")
        incoming?.removeExtra("reminder_settings")
        incoming?.removeExtra("end_plan")
        incoming?.removeExtra("notification_plan_id")
        incoming?.removeExtra("notification_scope")
    }
    val entry by navController.currentBackStackEntryAsState()
    // Keep the same real nav underlay while NavHost publishes its initial entry.
    val route = entry?.destination?.route ?: TopLevelDestination.TODAY.route
    val currentRoute by rememberUpdatedState(route)
    val topRoutes = TopLevelDestination.entries.map { it.route }.toSet()
    val loadedPlugins by com.oriva.plugin.PluginRuntimeRegistry.plugins.collectAsState()
    val contributionRevision by com.oriva.plugin.PluginRuntimeRegistry.contributionRevision.collectAsState()
    val grantedPermissions = com.oriva.design.rememberPermissionPresentation().granted
    val hasExtensions = remember(loadedPlugins, contributionRevision, grantedPermissions) {
        com.oriva.plugin.visibleContributions(
            com.oriva.plugin.projectContributions(loadedPlugins, com.oriva.plugin.PluginSlots.NAV_EXTENSION),
            grantedPermissions,
        ).isNotEmpty()
    }
    LaunchedEffect(route, hasExtensions) {
        if (route == "extension" && !hasExtensions) {
            navController.popBackStack(TopLevelDestination.TODAY.route, inclusive = false)
        }
    }

    LaunchedEffect(Unit) {
        ExecutionFeedback.events.collect { event ->
            if (event.kind == FeedbackKind.COMPLETED) {
                lifecycleOwner.lifecycleScope.launch { snackbar.showSnackbar("计划已完成") }
            } else if (event.kind == FeedbackKind.DND_PERMISSION_MISSING) {
                lifecycleOwner.lifecycleScope.launch { snackbar.showSnackbar("免打扰未授权，自动勿扰未生效") }
            }
        }
    }
    Scaffold(
        // 背景画在根部：切页时背景静止，导航区与页面同一张纸
        modifier = Modifier.orivaBackdrop(),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        // 透明底的 Scaffold 推不出内容色：显式给墨 / 月白，未着色的文字在深色下不再发黑
        contentColor = androidx.compose.material3.MaterialTheme.colorScheme.onBackground,
        snackbarHost = { com.oriva.design.InkSnackbarHost(snackbar) },
        bottomBar = {
            // 输入法弹出时收起墨条，让助理输入台贴住键盘。
            @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
            val imeVisible = androidx.compose.foundation.layout.WindowInsets.Companion.isImeVisible
            if ((route in topRoutes || route == "assistant" || (route == "extension" && hasExtensions)) && !imeVisible) {
                NavigationBar(
                    selectedRoute = route,
                    onSelect = { destination ->
                        navController.navigate(destination.route) {
                            popUpTo(TopLevelDestination.TODAY.route) { saveState = true }
                            launchSingleTop = true
                            // BUG-014：恢复 TODAY 的已保存栈会把刚弹出的计划页重新压回。
                        }
                    },
                    onAssistant = {
                        if (route != "assistant") navController.navigate("assistant") { launchSingleTop = true }
                    },
                    showExtension = hasExtensions,
                    onExtension = {
                        if (route != "extension") {
                            navController.navigate("extension") {
                                popUpTo(TopLevelDestination.TODAY.route) { saveState = true }
                                launchSingleTop = true
                            }
                        }
                    },
                )
            }
        }
    ) { innerPadding ->
        SharedTransitionLayout(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalSharedScope provides this,
            // 页头「未登录 · 登录」胶囊点开账户页（v4.1）
            com.oriva.design.LocalSyncLoginAction provides remember(navController) {
                { navController.navigate("settings/${SettingsDomain.ACCOUNT.route}") { launchSingleTop = true } }
            }) {
        // 输入法：窗口改为 adjustResize，由这里统一让出键盘高度（扣除已占用的系统栏 / 导航条内边距），
        // 页面整体上移而不是被系统平移——知行页头与返回不再被推出屏幕。
        NavHost(navController, startDestination = TopLevelDestination.TODAY.route,
            modifier = Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding).imePadding(),
            // v3.0「墨序」转场：同级页「落笔」（淡入 + 微升 + 微缩放），进入详情「翻页」（横移）。
            enterTransition = {
                when {
                    reducedMotion -> fadeIn(tween(0))
                    isTabRoute(initialState.destination.route) && isTabRoute(targetState.destination.route) ->
                        fadeIn(tween(260, delayMillis = 60, easing = Ink.Easing)) +
                            slideInVertically(tween(340, easing = Ink.Easing)) { it / 30 } +
                            scaleIn(tween(340, easing = Ink.Easing), initialScale = .985f)
                    else -> fadeIn(tween(240, easing = Ink.Easing)) + slideInHorizontally(tween(340, easing = Ink.Easing)) { it / 5 }
                }
            },
            exitTransition = {
                when {
                    reducedMotion -> fadeOut(tween(0))
                    isTabRoute(initialState.destination.route) && isTabRoute(targetState.destination.route) -> fadeOut(tween(140))
                    else -> fadeOut(tween(220)) + slideOutHorizontally(tween(340, easing = Ink.Easing)) { -it / 12 }
                }
            },
            popEnterTransition = {
                if (reducedMotion) fadeIn(tween(0))
                else fadeIn(tween(240, easing = Ink.Easing)) + slideInHorizontally(tween(340, easing = Ink.Easing)) { -it / 12 }
            },
            popExitTransition = {
                if (reducedMotion) fadeOut(tween(0))
                else fadeOut(tween(200)) + slideOutHorizontally(tween(340, easing = Ink.Easing)) { it / 5 }
            }
        ) {
            composable(TopLevelDestination.TODAY.route) {
                TodayScreen(
                    onOpenDetail = { navController.navigate("detail/$it") },
                    localHolder = todayHolder,
                    localKey = todayKey,
                    onAsk = { navController.navigate("assistant") { launchSingleTop = true } },
                    onOpenJournal = { compose ->
                        navController.navigate(if (compose) "journal?compose=true" else "journal") { launchSingleTop = true }
                    },
                    onOpenJournalEntry = { entryId ->
                        navController.navigate("journal?editId=$entryId")
                    },
                    onCreatePlanDraft = { title ->
                        navController.navigate("edit/-1?draftTitle=${android.net.Uri.encode(title)}")
                    },
                )
            }
            composable(
                "journal?compose={compose}&editId={editId}",
                arguments = listOf(
                    navArgument("compose") { type = NavType.BoolType; defaultValue = false },
                    navArgument("editId") { type = NavType.StringType; nullable = true; defaultValue = null },
                ),
            ) { backStack ->
                val compose = backStack.arguments?.getBoolean("compose") ?: false
                val editId = backStack.arguments?.getString("editId")?.toLongOrNull()
                JournalScreen(
                    onBack = { navController.popBackStack() },
                    openComposerInitially = compose,
                    onNotice = { message -> lifecycleOwner.lifecycleScope.launch { snackbar.showSnackbar(message) } },
                    initialEditId = editId,
                )
            }
            composable(TopLevelDestination.PLANS.route) {
                CompositionLocalProvider(LocalSharedVisibility provides this) {
                PlanScreen(
                    onCreate = { navController.navigate("edit/-1") },
                    onOpenDetail = { navController.navigate("detail/$it") }
                )
            }
            }
            composable(TopLevelDestination.STATS.route) { StatsScreen(onOpenPlan = { id -> navController.navigate("detail/$id") }) }
            composable(TopLevelDestination.SETTINGS.route) {
                SettingsScreen(
                    themeMode = themeMode,
                    onOpenDomain = { domain -> navController.navigate("settings/${domain.route}") },
                    onOpenPermissions = { navController.navigate("settings/permissions") },
                    onOpenRecycleBin = { navController.navigate("recycle-bin") { launchSingleTop = true } },
                    clientVersion = BuildConfig.VERSION_NAME,
                    clientVersionCode = BuildConfig.VERSION_CODE,
                )
            }
            SettingsDomain.entries.filterNot { it == SettingsDomain.PLUGINS || it == SettingsDomain.CONNECTION || it == SettingsDomain.ACCOUNT }.forEach { domain ->
                composable("settings/${domain.route}") {
                    SettingsDetailScreen(domain, themeMode, onThemeModeChange, onBack = { navController.popBackStack() })
                }
            }
            composable(
                "settings/${SettingsDomain.ACCOUNT.route}?autoLogin={autoLogin}",
                arguments = listOf(navArgument("autoLogin") { type = NavType.BoolType; defaultValue = false }),
            ) { backStack ->
                SettingsDetailScreen(
                    SettingsDomain.ACCOUNT,
                    themeMode,
                    onThemeModeChange,
                    onBack = { navController.popBackStack() },
                    autoOpenLogin = backStack.arguments?.getBoolean("autoLogin") == true,
                )
            }
            composable("settings/${SettingsDomain.ACCOUNT.route}") {
                SettingsDetailScreen(SettingsDomain.ACCOUNT, themeMode, onThemeModeChange, onBack = { navController.popBackStack() })
            }
            // CHANGE-068：兼容旧版设置深链路由，全部转发至对应高内聚聚合页或设置总览
            composable("settings/theme") {
                SettingsDetailScreen(SettingsDomain.APPEARANCE, themeMode, onThemeModeChange, onBack = { navController.popBackStack() })
            }
            composable("settings/weather") {
                SettingsDetailScreen(SettingsDomain.APPEARANCE, themeMode, onThemeModeChange, onBack = { navController.popBackStack() })
            }
            composable("settings/devices") {
                SettingsDetailScreen(SettingsDomain.ACCOUNT, themeMode, onThemeModeChange, onBack = { navController.popBackStack() })
            }
            composable("settings/password") {
                SettingsScreen(
                    themeMode = themeMode,
                    onOpenDomain = { domain -> navController.navigate("settings/${domain.route}") },
                    onOpenPermissions = { navController.navigate("settings/permissions") },
                    onOpenRecycleBin = { navController.navigate("recycle-bin") { launchSingleTop = true } },
                    clientVersion = BuildConfig.VERSION_NAME,
                    clientVersionCode = BuildConfig.VERSION_CODE,
                )
            }
            composable("settings/basic-tools") {
                SettingsScreen(
                    themeMode = themeMode,
                    onOpenDomain = { domain -> navController.navigate("settings/${domain.route}") },
                    onOpenPermissions = { navController.navigate("settings/permissions") },
                    onOpenRecycleBin = { navController.navigate("recycle-bin") { launchSingleTop = true } },
                    clientVersion = BuildConfig.VERSION_NAME,
                    clientVersionCode = BuildConfig.VERSION_CODE,
                )
            }
            composable("recycle-bin") {
                com.oriva.feature.plan.RecycleBinScreen(
                    onBack = { navController.popBackStack() },
                    onNotice = { msg -> lifecycleOwner.lifecycleScope.launch { snackbar.showSnackbar(msg) } },
                )
            }
            composable("settings/recycle-bin") {
                com.oriva.feature.plan.RecycleBinScreen(
                    onBack = { navController.popBackStack() },
                    onNotice = { msg -> lifecycleOwner.lifecycleScope.launch { snackbar.showSnackbar(msg) } },
                )
            }
            composable("settings/wizard") {
                com.oriva.feature.settings.DeploymentWizardScreen(
                    onBack = { navController.popBackStack() },
                )
            }
            composable("settings/plugins") {
                PluginSettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenRepository = { source -> navController.navigate("settings/plugins/repository/${source.name}") },
                    onOpenPlugin = { id -> navController.navigate("settings/plugins/${android.net.Uri.encode(id)}") },
                )
            }
            composable("settings/connection") {
                com.oriva.feature.settings.ConnectionSettingsScreen(
                    onBack = { navController.popBackStack() },
                    onLogin = { navController.navigate("settings/${SettingsDomain.ACCOUNT.route}?autoLogin=true") { launchSingleTop = true } },
                    onOpenWizard = { navController.navigate("settings/wizard") { launchSingleTop = true } },
                )
            }
            composable(
                "settings/plugins/repository/{source}",
                arguments = listOf(navArgument("source") { type = NavType.StringType }),
            ) { backStack ->
                val source = runCatching { PluginSourceType.valueOf(backStack.arguments?.getString("source").orEmpty()) }
                    .getOrDefault(PluginSourceType.OFFICIAL)
                PluginRepositoryScreen(source, onBack = { navController.popBackStack() })
            }
            composable("settings/permissions") {
                val appContext = LocalContext.current.applicationContext
                PermissionSettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenReminderGuide = { navController.navigate("settings/reminders") { launchSingleTop = true } },
                    readReminderReadiness = { ReminderReadinessReader.read(appContext) },
                )
            }
            composable("settings/reminders") {
                val appContext = LocalContext.current.applicationContext
                com.oriva.feature.settings.ReminderGuideScreen(
                    load = { ReminderReadinessReader.read(appContext) },
                    setCalendarFallback = { on ->
                        val fallback = com.oriva.app.record.PlanCalendarFallback(appContext)
                        if (on) fallback.enable() else { fallback.disable(); true }
                    },
                    onOpenPermissions = { navController.navigate("settings/permissions") { launchSingleTop = true } },
                    onBack = { navController.popBackStack() },
                )
            }
            composable("settings/plugins/{pluginId}", arguments = listOf(navArgument("pluginId") { type = NavType.StringType })) { backStack ->
                PluginDetailScreen(backStack.arguments?.getString("pluginId").orEmpty(), onBack = { navController.popBackStack() })
            }
            composable("extension") {
                ExtensionScreen(
                    onCreatePlanDraft = { title ->
                        navController.navigate("edit/-1?draftTitle=${android.net.Uri.encode(title)}")
                    },
                    onBack = { navController.popBackStack() },
                )
            }
            composable("assistant") {
                AssistantScreen(
                    onBack = {
                        if (!navController.popBackStack()) navController.navigate(TopLevelDestination.TODAY.route) { launchSingleTop = true }
                    },
                    onCreatePlanDraft = { title ->
                        navController.navigate("edit/-1?draftTitle=${android.net.Uri.encode(title)}")
                    },
                    onOpenPage = { destination ->
                        navController.navigate(when (destination) {
                            com.oriva.app.api.AssistantDestination.TODAY -> "today"
                            com.oriva.app.api.AssistantDestination.PLANS -> "plans"
                            com.oriva.app.api.AssistantDestination.STATS -> "stats"
                        }) { launchSingleTop = true }
                    },
                )
            }
            composable(
                "edit/{planId}?draftTitle={draftTitle}",
                arguments = listOf(
                    navArgument("planId") { type = NavType.LongType },
                    navArgument("draftTitle") { type = NavType.StringType; nullable = true; defaultValue = null },
                ),
            ) { backStack ->
                val id = planIdForEdit(backStack.arguments?.getLong("planId"))
                val draftTitle = backStack.arguments?.getString("draftTitle")
                PlanEditScreen(
                    planId = id,
                    initialTitle = draftTitle,
                    onDone = {
                        lifecycleOwner.lifecycleScope.launch { snackbar.showSnackbar("保存成功") }
                        navController.navigate(TopLevelDestination.PLANS.route) {
                            popUpTo(TopLevelDestination.TODAY.route) { saveState = true }
                            launchSingleTop = true
                        }
                        // U-R5：第一次保存带提醒的计划后，若有未就绪项，打开一次提醒引导。
                        lifecycleOwner.lifecycleScope.launch {
                            if (ReminderGuideOnce.shouldShow(navController.context)) navController.navigate("settings/reminders")
                        }
                    },
                    onBack = { navController.popBackStack() }
                )
            }
            composable("detail/{planId}", arguments = listOf(navArgument("planId") { type = NavType.LongType })) { backStack ->
                val id = backStack.arguments?.getLong("planId") ?: return@composable
                CompositionLocalProvider(LocalSharedVisibility provides this) {
                    PlanDetailScreen(planId = id, onEdit = { navController.navigate("edit/$id") }, onBack = { navController.popBackStack() })
                }
            }
        }
        }
        }
    }
}

// -1 is the existing creation route; timestamp-based offline plan ids are negative too.
internal fun planIdForEdit(routeId: Long?): Long? = routeId?.takeUnless { it == -1L }

private val tabRouteSet = TopLevelDestination.entries.map { it.route }.toSet() + "assistant" + "extension"

internal fun isTabRoute(route: String?): Boolean = route in tabRouteSet
