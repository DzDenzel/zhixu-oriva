package com.oriva.feature.settings

import android.Manifest
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.oriva.app.api.*
import com.oriva.app.sync.AppSync
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.PresentationCard
import com.oriva.design.RuntimePermissionOutcome
import com.oriva.design.orivaAtmosphere
import com.oriva.design.rememberRuntimePermissionRequester
import com.oriva.design.startSettingsActivitySafely
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * @param firstRun 首启「连接我的后端」进入时为 true：页题改为「连接我的后端」，
 * 不显示当前连接 / 仅本地状态段，直接给出粘贴与扫码入口；设置里进入保持默认。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectionSettingsScreen(
    onBack: () -> Unit,
    onLogin: () -> Unit = {},
    firstRun: Boolean = false,
    onFinishFirstRun: () -> Unit = onBack,
    onOpenWizard: () -> Unit = {},
) {
    val context = LocalContext.current
    val connection by ConnectionStore.state.collectAsState()
    val auth by TokenStore.state.collectAsState()
    val scope = rememberCoroutineScope()
    var raw by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<ConnectionConfig?>(null) }
    var previewProbing by remember { mutableStateOf(false) }
    var previewHealth by remember { mutableStateOf<ConnectionHealthResult?>(null) }
    var previewKey by remember { mutableStateOf<String?>(null) }
    var previewProbeNonce by remember { mutableIntStateOf(0) }
    var probingCurrent by remember { mutableStateOf(false) }
    var confirmLocal by remember { mutableStateOf(false) }
    var showConfig by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }
    var connectedPrompt by remember { mutableStateOf<Pair<ConnectionConfig, Boolean>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val reachability by ConnectionStore.reachability.collectAsState()
    val currentUrl = connection.config?.apiBaseUrl
    val currentReachable = reachability.takeIf { it.apiBaseUrl == currentUrl }?.reachable

    fun probeCurrentServer(force: Boolean = false) {
        val cfg = connection.config ?: return
        if (probingCurrent) return
        val existing = ConnectionStore.reachability.value
        val isFresh = existing.apiBaseUrl == cfg.apiBaseUrl &&
            existing.reachable != null &&
            (System.currentTimeMillis() - existing.checkedAtMs) < CONNECTION_PROBE_FRESHNESS_MS
        if (!force && isFresh) return
        probingCurrent = true
        scope.launch {
            try {
                val health = withContext(Dispatchers.IO) { ConnectionProbe.probeHealth(cfg) }
                ConnectionStore.publishReachability(cfg.apiBaseUrl, health.reachable)
            } finally {
                probingCurrent = false
            }
        }
    }

    LaunchedEffect(firstRun, currentUrl) {
        if (!firstRun && currentUrl != null) {
            probeCurrentServer(force = false)
        }
    }

    fun parse(text: String) {
        preview = null
        previewHealth = null
        previewKey = null
        try {
            val parsed = ConnectionConfig.parseUserInput(text)
            preview = parsed
            previewKey = parsed.apiBaseUrl
            previewProbeNonce++
            message = null
        } catch (_: IllegalArgumentException) {
            // 校验失败时保留用户输入，方便直接修改，不清空文本框
            message = "地址或连接配置无效：请确认服务器地址格式（公网需使用 HTTPS），不要包含密码或令牌。"
        }
    }

    LaunchedEffect(previewKey, previewProbeNonce) {
        val current = preview ?: return@LaunchedEffect
        val key = previewKey ?: return@LaunchedEffect
        previewProbing = true
        previewHealth = null
        val health = withContext(Dispatchers.IO) { ConnectionProbe.probeHealth(current) }
        if (previewKey == key) {
            previewHealth = health
            previewProbing = false
            if (preview?.apiBaseUrl == key) {
                preview = resolveConnectionLabelFromHealth(preview, health)
            }
        }
    }

    fun apply(config: ConnectionConfig?) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val health = if (config != null) {
                    previewHealth?.takeIf { previewKey == config.apiBaseUrl }
                        ?: withContext(Dispatchers.IO) { ConnectionProbe.probeHealth(config) }
                } else {
                    null
                }
                val resolvedConfig = resolveConnectionLabelFromHealth(config, health)
                val reachable = health?.reachable == true
                val sameInstance = connection.instanceId == resolvedConfig?.instanceId
                AppSync.get(context).withSessionChange {
                    TokenStore.changeConnection(context.orivaPreferences, resolvedConfig)
                }
                if (resolvedConfig != null) {
                    ConnectionStore.publishReachability(resolvedConfig.apiBaseUrl, reachable)
                }
                preview = null
                previewKey = null
                previewHealth = null
                confirmLocal = false
                if (resolvedConfig != null) {
                    raw = ""
                }
                val needsLogin = resolvedConfig != null && !TokenStore.state.value.session.signedIn
                message = when {
                    resolvedConfig == null -> "已设为仅本地使用，计划与记录已保留"
                    sameInstance && reachable -> "连接已保存，重启后仍有效"
                    sameInstance -> "连接已保存（当前暂未连上服务器），重启后仍有效"
                    needsLogin && reachable -> "连接已保存，重启后仍有效。可立即登录账号开始同步，本地数据已保留。"
                    needsLogin -> "连接已保存（当前暂未连上服务器），待服务器在线后可登录同步，本地数据已保留。"
                    reachable -> "连接已保存，重启后仍有效。本地数据已保留。"
                    else -> "连接已保存（当前暂未连上服务器），重启后仍有效。本地数据已保留。"
                }
                if (firstRun && resolvedConfig != null && needsLogin) {
                    connectedPrompt = resolvedConfig to reachable
                } else if (firstRun && resolvedConfig != null) {
                    onFinishFirstRun()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = "连接保存失败，请重试；原连接和本地数据未改变"
            } finally {
                busy = false
            }
        }
    }

    val image = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            try {
                val text = withContext(Dispatchers.IO) {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        val output = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(8_192)
                        while (true) {
                            val count = input.read(chunk)
                            if (count < 0) break
                            require(output.size() + count <= 8 * 1024 * 1024)
                            output.write(chunk, 0, count)
                        }
                        output.toByteArray()
                    } ?: error("图片不可用")
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    require(options.outWidth > 0 && options.outHeight > 0)
                    var sample = 1
                    while (options.outWidth / sample > 2_048 || options.outHeight / sample > 2_048) sample *= 2
                    options.inJustDecodeBounds = false; options.inSampleSize = sample
                    val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
                    try {
                        val pixels = IntArray(bitmap.width * bitmap.height)
                        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                        ConnectionQr.decode(bitmap.width, bitmap.height, pixels)
                    } finally { bitmap.recycle() }
                }
                raw = text
                parse(text)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = "图片读取失败或没有可识别的二维码，请使用清晰的二维码图片或直接输入地址"
            } finally {
                busy = false
            }
        }
    }
    var showCameraSettings by remember { mutableStateOf(false) }
    val cameraRequester = rememberRuntimePermissionRequester("CAMERA_QR") { outcome ->
        when (outcome) {
            RuntimePermissionOutcome.GRANTED -> {
                showCameraSettings = false
                showScanner = true
            }
            RuntimePermissionOutcome.CANCELLED -> { showCameraSettings = true }
            RuntimePermissionOutcome.DENIED_CAN_RETRY -> {
                showCameraSettings = true
                message = "未获得相机权限，可重试扫码、从相册识码或直接输入服务器地址"
            }
            RuntimePermissionOutcome.PERMANENTLY_DENIED_OPEN_SETTINGS -> {
                showCameraSettings = true
                message = "相机权限已被系统关闭，请在应用权限设置中开启，或使用「相册识码」"
                startSettingsActivitySafely(
                    context = context,
                    intent = com.oriva.app.security.PermissionIntent.appDetails(context),
                )
            }
        }
    }

    if (showScanner) {
        QrCodeScannerDialog(
            onResult = { scanned ->
                showScanner = false
                raw = scanned
                parse(scanned)
            },
            onPickFromGallery = { image.launch("image/*") },
            onDismiss = { showScanner = false },
        )
    }

    connectedPrompt?.let { (config, reachable) ->
        val (promptTitle, promptBody) = connectionSaveDialogCopy(config.instanceLabel, reachable)
        AlertDialog(
            onDismissRequest = {},
            title = { Text(promptTitle) },
            text = { Text(promptBody) },
            confirmButton = {
                Button(onClick = {
                    connectedPrompt = null
                    onLogin()
                }) { Text(if (reachable) "立即登录账号" else "先前往登录") }
            },
            dismissButton = {
                TextButton(onClick = {
                    connectedPrompt = null
                    onFinishFirstRun()
                }) { Text("暂仅本地使用") }
            },
        )
    }

    preview?.let { config ->
        val previewState = connectionPreviewDialogState(
            reachable = previewHealth?.reachable,
            healthy = previewHealth?.healthy == true,
            probing = previewProbing,
        )
        AlertDialog(
            onDismissRequest = { if (!busy) { preview = null; previewKey = null; previewHealth = null } },
            title = { Text(previewState.title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(config.instanceLabel, style = MaterialTheme.typography.titleMedium)
                    Text(
                        previewState.statusText,
                        style = InkText.caption,
                        color = when {
                            previewState.statusIsError -> MaterialTheme.colorScheme.error
                            previewState.statusIsPositive -> InkTone.jade
                            else -> InkTone.soft
                        },
                    )
                    Text("服务器地址：${config.apiBaseUrl}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        if (config.lanAllowed) "局域网 / 本机连接" else "HTTPS 加密连接",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        if (auth.dataOwnerInstance == null) {
                            "本机日程、计划和未上传改动尚未关联实例，将在首次登录并同步时归入此实例。请确认这是你要使用的后端。"
                        } else {
                            "切换后需重新登录。原实例的计划、记录和未上传改动保留在本机；连接其他实例不会上传这些已归属的数据。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                when (previewState.actionMode) {
                    ConnectionPreviewActionMode.CONFIRM_CONNECT -> {
                        Button(onClick = { apply(config) }, enabled = !busy) {
                            Text(if (busy) "正在保存…" else "确认连接")
                        }
                    }
                    ConnectionPreviewActionMode.RETRY_OR_SAVE_OFFLINE -> {
                        Button(onClick = { previewProbeNonce++ }, enabled = !busy && !previewProbing) {
                            Text("重新测试")
                        }
                    }
                    ConnectionPreviewActionMode.PROBING -> {
                        TextButton(onClick = {}, enabled = false) {
                            Text("正在检测…")
                        }
                    }
                }
            },
            dismissButton = {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (previewState.actionMode == ConnectionPreviewActionMode.RETRY_OR_SAVE_OFFLINE) {
                        TextButton(onClick = { apply(config) }, enabled = !busy) {
                            Text("先保留地址（暂不连线）")
                        }
                    }
                    TextButton(
                        onClick = { preview = null; previewKey = null; previewHealth = null },
                        enabled = !busy,
                    ) { Text("取消") }
                }
            },
        )
    }
    if (confirmLocal) AlertDialog(
        onDismissRequest = { if (!busy) confirmLocal = false }, title = { Text("仅本地使用") },
        text = { Text("保留计划、记录和未上传改动，停止后端同步并移除当前登录凭据。以后可重新连接原实例恢复同步。") },
        confirmButton = { TextButton(onClick = { apply(null) }, enabled = !busy) { Text("确认") } },
        dismissButton = { TextButton(onClick = { confirmLocal = false }, enabled = !busy) { Text("取消") } },
    )
    if (showConfig) AlertDialog(
        onDismissRequest = { showConfig = false }, title = { Text("当前公开连接配置") },
        text = { Text(connection.config?.encode().orEmpty()) },
        confirmButton = { TextButton(onClick = { showConfig = false }) { Text("关闭") } },
    )
    Scaffold(
        modifier = Modifier.orivaAtmosphere(com.oriva.design.PageAtmosphere.QUIET),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                title = { Text(if (firstRun) "连接我的后端" else "后端连接") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") } },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (!firstRun) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = com.oriva.design.InkTone.raised,
                    border = BorderStroke(0.5.dp, com.oriva.design.InkTone.hairline),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("当前连接", style = InkText.caption, color = InkTone.soft)
                        Text(
                            connection.config?.instanceLabel ?: "仅本地使用",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = InkTone.text,
                        )
                        Text(
                            connection.config?.apiBaseUrl ?: "无需连接后端，也可使用本地日程与计划",
                            style = MaterialTheme.typography.bodySmall,
                            color = InkTone.soft,
                        )
                        if (connection.config != null) {
                            val statusLine = when {
                                probingCurrent -> "连接状态：正在检测服务器…"
                                currentReachable == true -> "连接状态：服务器在线"
                                currentReachable == false -> "连接状态：服务器当前不可达"
                                else -> "连接状态：尚未检测"
                            }
                            Text(
                                statusLine,
                                style = InkText.caption,
                                color = when {
                                    currentReachable == true -> InkTone.jade
                                    currentReachable == false -> MaterialTheme.colorScheme.error
                                    else -> InkTone.soft
                                },
                            )
                        }
                        Text(
                            "连接用于账号与同步；网络不可用时，本地功能继续可用。",
                            style = InkText.caption,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (!firstRun && connection.config != null && !auth.session.usable && !auth.ownershipMismatch) {
                val cardUi = connectionCardPresentation(
                    instanceLabel = connection.config?.instanceLabel.orEmpty(),
                    reachable = currentReachable,
                    probing = probingCurrent,
                )
                PresentationCard {
                    Text(cardUi.title, style = MaterialTheme.typography.titleMedium)
                    Text(cardUi.body, style = MaterialTheme.typography.bodySmall, color = InkTone.soft)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = {
                                if (cardUi.primaryIsLogin) onLogin() else probeCurrentServer(force = true)
                            },
                            enabled = !busy && (cardUi.primaryIsLogin || !probingCurrent),
                        ) { Text(cardUi.primaryLabel) }
                        TextButton(
                            onClick = {
                                if (cardUi.secondaryIsLogin) onLogin() else onBack()
                            },
                            enabled = !busy,
                        ) { Text(cardUi.secondaryLabel) }
                    }
                }
            }
            if (auth.ownershipMismatch) Text("本机数据属于原实例或原账号，同步已暂停。请连接原实例并登录原账号恢复同步。", color = MaterialTheme.colorScheme.error)
            OutlinedTextField(
                value = raw,
                onValueChange = { if (it.length <= 16_384) { raw = it; message = null } },
                label = { Text("粘贴连接配置或输入服务器地址") },
                placeholder = { Text("输入服务器地址（如 http://192.168.1.5:18080）或粘贴连接码") },
                minLines = 2,
                maxLines = 5,
                supportingText = { Text("支持直接输入 http://IP:端口 或 https://域名、oriva://connect 链接，或粘贴完整配置") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
            )
            Button(onClick = { parse(raw) }, enabled = raw.isNotBlank() && !busy, modifier = Modifier.fillMaxWidth()) { Text("校验并预览") }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = {
                        cameraRequester.request(listOf(Manifest.permission.CAMERA))
                    },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Outlined.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("扫码接入", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = { image.launch("image/*") },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Outlined.PhotoLibrary, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("相册识码", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
            if (showCameraSettings) {
                TextButton(onClick = {
                    startSettingsActivitySafely(context, com.oriva.app.security.PermissionIntent.appDetails(context))
                }) { Text("打开相机权限设置") }
            }
            if (!firstRun && connection.config != null) {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TextButton(onClick = { probeCurrentServer(force = true) }, enabled = !busy && !probingCurrent) {
                        Text(if (probingCurrent) "检测中…" else "重新检测连接", maxLines = 1, softWrap = false)
                    }
                    TextButton(onClick = { showConfig = true }, enabled = !busy) {
                        Text("查看公开配置", maxLines = 1, softWrap = false)
                    }
                    TextButton(onClick = { confirmLocal = true }, enabled = !busy) {
                        Text("仅本地使用", maxLines = 1, softWrap = false)
                    }
                }
            }
            if (!firstRun) {
                OutlinedButton(
                    onClick = onOpenWizard,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("部署与域名迁移向导")
                }
            }
            message?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (it.contains("无效") || it.contains("失败") || it.contains("未获得")) MaterialTheme.colorScheme.error else InkTone.text,
                )
            }
        }
    }
}

private const val CONNECTION_PROBE_FRESHNESS_MS = 30_000L

internal enum class ConnectionPreviewActionMode { PROBING, CONFIRM_CONNECT, RETRY_OR_SAVE_OFFLINE }

internal data class ConnectionPreviewDialogUi(
    val title: String,
    val statusText: String,
    val statusIsPositive: Boolean,
    val statusIsError: Boolean,
    val actionMode: ConnectionPreviewActionMode,
)

internal fun connectionPreviewDialogState(
    reachable: Boolean?,
    healthy: Boolean,
    probing: Boolean,
): ConnectionPreviewDialogUi = when {
    probing || reachable == null -> ConnectionPreviewDialogUi(
        title = "正在检查后端连接",
        statusText = "正在检测服务器连接…",
        statusIsPositive = false,
        statusIsError = false,
        actionMode = ConnectionPreviewActionMode.PROBING,
    )
    reachable -> ConnectionPreviewDialogUi(
        title = "确认连接后端",
        statusText = if (healthy) "服务在线 · 连接正常" else "已连上服务器（服务正在启动或未就绪）",
        statusIsPositive = healthy,
        statusIsError = false,
        actionMode = ConnectionPreviewActionMode.CONFIRM_CONNECT,
    )
    else -> ConnectionPreviewDialogUi(
        title = "暂未连上后端",
        statusText = "当前无法连接到服务器（请检查是否与电脑处于同一局域网，或服务器是否已启动）",
        statusIsPositive = false,
        statusIsError = true,
        actionMode = ConnectionPreviewActionMode.RETRY_OR_SAVE_OFFLINE,
    )
}

internal data class ConnectionCardUi(
    val title: String,
    val body: String,
    val primaryLabel: String,
    val primaryIsLogin: Boolean,
    val secondaryLabel: String,
    val secondaryIsLogin: Boolean,
)

internal fun connectionCardPresentation(
    instanceLabel: String,
    reachable: Boolean?,
    probing: Boolean,
): ConnectionCardUi = when (reachable) {
    true -> ConnectionCardUi(
        title = "已连接「$instanceLabel」",
        body = "登录你的知序账号后即可开始同步，或继续仅在本地使用。",
        primaryLabel = "立即登录账号",
        primaryIsLogin = true,
        secondaryLabel = "暂不登录",
        secondaryIsLogin = false,
    )
    false -> ConnectionCardUi(
        title = "服务器当前不可达「$instanceLabel」",
        body = "当前无法连接到服务器，请检查是否与电脑处于同一局域网，或服务器是否已启动。",
        primaryLabel = if (probing) "正在检测…" else "重新检测连接",
        primaryIsLogin = false,
        secondaryLabel = "尝试登录",
        secondaryIsLogin = true,
    )
    null -> ConnectionCardUi(
        title = "已配置「$instanceLabel」（等待连线）",
        body = if (probing) "正在检测服务器连接状态…" else "尚未确认服务器是否在线，可重新检测连接或尝试登录。",
        primaryLabel = if (probing) "正在检测…" else "重新检测连接",
        primaryIsLogin = false,
        secondaryLabel = "尝试登录",
        secondaryIsLogin = true,
    )
}

internal fun resolveConnectionLabelFromHealth(
    config: ConnectionConfig?,
    health: ConnectionHealthResult?,
): ConnectionConfig? {
    if (config == null || config.instanceLabel != "我的知序") return config
    val serverLabel = health?.instanceLabel ?: return config
    return config.copy(instanceLabel = serverLabel)
}

internal fun connectionSaveDialogCopy(instanceLabel: String, reachable: Boolean): Pair<String, String> =
    if (reachable) {
        "已连上「$instanceLabel」" to "连接已保存。现在登录你的知序账号，即可开始同步计划与日程；也可以先仅在本地使用。"
    } else {
        "已保存「$instanceLabel」" to "连接已保存，但当前暂未连上服务器。可在服务器恢复后再登录同步，或先仅在本地使用。"
    }
