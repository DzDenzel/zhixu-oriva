package com.oriva.feature.settings

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.oriva.app.api.ApiClient
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.api.ConnectionProbe
import com.oriva.app.api.ConnectionStore
import com.oriva.app.api.DeploymentWizardValidator
import com.oriva.app.api.RelocationProofDocument
import com.oriva.app.api.TokenStore
import com.oriva.app.api.dto.WizardRenderRequest
import com.oriva.app.sync.AppSync
import com.oriva.design.ChoiceChips
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.PageAtmosphere
import com.oriva.design.RuntimePermissionOutcome
import com.oriva.design.orivaAtmosphere
import com.oriva.design.rememberRuntimePermissionRequester
import com.oriva.design.startSettingsActivitySafely
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private val wizardJson = Json { ignoreUnknownKeys = true }

private enum class WizardMode(val label: String) {
    DEPLOY("全新部署"),
    RELOCATE("域名迁移"),
}

/**
 * Self-hosted deployment & domain relocation wizard (§4).
 * Uses strict literal allowlist validation ([DeploymentWizardValidator]), renders QR codes via
 * Compose [Canvas], and probes `/api/v1/health` with zero credentials and redirects disabled.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeploymentWizardScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val connection by ConnectionStore.state.collectAsState()
    val api = remember { ApiClient.create() }

    var mode by remember { mutableStateOf(WizardMode.DEPLOY) }
    var topology by remember { mutableStateOf(DeploymentWizardValidator.Topology.LAN_HTTP) }
    var domain by remember { mutableStateOf("") }
    var lanHost by remember { mutableStateOf("192.168.1.10") }
    var portText by remember { mutableStateOf("8080") }
    var externalHttpsPortText by remember { mutableStateOf("443") }
    var projectName by remember { mutableStateOf("oriva") }
    var timezone by remember { mutableStateOf("Asia/Shanghai") }
    var mirrorUrl by remember { mutableStateOf("") }

    var rendered by remember { mutableStateOf<DeploymentWizardValidator.RenderedWizardOutput?>(null) }
    var validationError by remember { mutableStateOf<String?>(null) }
    var probing by remember { mutableStateOf(false) }
    var probeMessage by remember { mutableStateOf<String?>(null) }
    var probeIsSuccess by remember { mutableStateOf(false) }

    var proofJsonInput by remember { mutableStateOf("") }
    var migrationMessage by remember { mutableStateOf<String?>(null) }
    var migrationSuccess by remember { mutableStateOf(false) }
    var verifyingProof by remember { mutableStateOf(false) }
    var showProofScanner by remember { mutableStateOf(false) }
    var showCameraSettings by remember { mutableStateOf(false) }

    fun copyText(label: String, value: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, value))
        probeMessage = "已复制$label"
    }

    fun applyScannedProof(raw: String) {
        proofJsonInput = raw.trim()
        migrationSuccess = false
        val parsed = runCatching { wizardJson.decodeFromString<RelocationProofDocument>(proofJsonInput) }.getOrNull()
        migrationMessage = if (parsed != null) {
            "已填入迁移证明（目标：${parsed.payload.canonicalOrigin}），请点击下方按钮验证。"
        } else {
            "已填入扫码内容，请核对后点击验证。"
        }
    }

    val proofImagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            verifyingProof = true
            try {
                val text = withContext(Dispatchers.IO) { ConnectionQr.decodeFromUri(context, uri) }
                applyScannedProof(text)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                migrationSuccess = false
                migrationMessage = "未能从图片中识别到迁移证明二维码，请换用清晰截图或手动粘贴"
            } finally {
                verifyingProof = false
            }
        }
    }

    val cameraRequester = rememberRuntimePermissionRequester("CAMERA_QR") { outcome ->
        when (outcome) {
            RuntimePermissionOutcome.GRANTED -> {
                showCameraSettings = false
                showProofScanner = true
            }
            RuntimePermissionOutcome.CANCELLED -> { showCameraSettings = true }
            RuntimePermissionOutcome.DENIED_CAN_RETRY -> {
                showCameraSettings = true
                migrationSuccess = false
                migrationMessage = "未获得相机权限，可重试扫码、从相册识码或手动粘贴证明内容"
            }
            RuntimePermissionOutcome.PERMANENTLY_DENIED_OPEN_SETTINGS -> {
                showCameraSettings = true
                migrationSuccess = false
                migrationMessage = "相机权限已被系统关闭，请在权限设置中开启，或使用「相册识码」"
                startSettingsActivitySafely(context, com.oriva.app.security.PermissionIntent.appDetails(context))
            }
        }
    }

    if (showProofScanner) {
        QrCodeScannerDialog(
            title = "扫描迁移证明二维码",
            hint = "将网页端签发的迁移证明二维码放入框内",
            onResult = { scanned ->
                showProofScanner = false
                applyScannedProof(scanned)
            },
            onPickFromGallery = { proofImagePicker.launch("image/*") },
            onDismiss = { showProofScanner = false },
        )
    }

    fun generateTemplates() {
        validationError = null
        probeMessage = null
        try {
            val port = DeploymentWizardValidator.parseAsciiPort(portText)
            val extPort = if (topology == DeploymentWizardValidator.Topology.EXTERNAL_REVERSE_PROXY) {
                DeploymentWizardValidator.parseAsciiPort(externalHttpsPortText)
            } else {
                443
            }
            val input = DeploymentWizardValidator.WizardInput(
                topology = topology,
                domain = if (topology == DeploymentWizardValidator.Topology.LAN_HTTP) null else domain.trim(),
                lanHost = if (topology == DeploymentWizardValidator.Topology.LAN_HTTP) lanHost.trim() else null,
                port = port,
                externalHttpsPort = extPort,
                projectName = projectName.trim().ifEmpty { "oriva" },
                timezone = timezone.trim().ifEmpty { "Asia/Shanghai" },
                mavenMirrorUrl = mirrorUrl.trim().takeIf { it.isNotEmpty() },
            )
            val localOutput = DeploymentWizardValidator.validateAndRender(input)
            rendered = localOutput

            if (connection.config != null && TokenStore.hasSession) {
                scope.launch {
                    val serverRes = runCatching {
                        withContext(Dispatchers.IO) {
                            api.renderDeploymentWizard(
                                WizardRenderRequest(
                                    topology = topology.name,
                                    domain = input.domain,
                                    lanHost = input.lanHost,
                                    port = port,
                                    externalHttpsPort = extPort,
                                    projectName = input.projectName,
                                    timezone = input.timezone,
                                    mavenMirrorUrl = input.mavenMirrorUrl,
                                ),
                            )
                        }
                    }.getOrNull()
                    val data = serverRes?.takeIf { it.code == 0 }?.data ?: return@launch
                    rendered = DeploymentWizardValidator.RenderedWizardOutput(
                        canonicalOrigin = data.canonicalOrigin,
                        connectUri = data.connectUri,
                        envSnippet = data.envSnippet,
                        caddyfileSnippet = data.caddyfileSnippet,
                        nginxSseSnippet = data.nginxSseSnippet,
                        posixCommand = data.posixCommand,
                        powershellCommand = data.powershellCommand,
                    )
                }
            }
        } catch (err: IllegalArgumentException) {
            validationError = err.message ?: "输入参数不符合部署要求，请检查后重试"
        }
    }

    val isInstanceBound = connection.boundInstanceId != null && connection.relocationPublicKey != null

    Scaffold(
        modifier = Modifier.orivaAtmosphere(PageAtmosphere.QUIET),
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                title = { Text("部署与域名迁移向导") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ChoiceChips(
                options = WizardMode.entries.map { it to it.label },
                selected = mode,
                onSelect = {
                    mode = it
                    if (it == WizardMode.RELOCATE && topology == DeploymentWizardValidator.Topology.LAN_HTTP) {
                        topology = DeploymentWizardValidator.Topology.PUBLIC_CADDY_HTTPS
                    }
                    validationError = null
                },
            )

            if (mode == WizardMode.RELOCATE) {
                Surface(shape = RoundedCornerShape(16.dp), color = InkTone.raised, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("域名迁移证明校验", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        if (!isInstanceBound) {
                            Text(
                                "当前尚未绑定已验证的服务器实例。请先在「后端连接」中接入原实例并登录账号，再回来扫码或粘贴迁移证明完成平滑切换。",
                                style = InkText.caption,
                                color = InkTone.soft,
                            )
                        } else {
                            Text(
                                "在网页端「设备管理 › 部署与域名迁移」签发迁移证明后，扫码或粘贴证明内容，验证通过即可平滑切换服务器地址。",
                                style = InkText.caption,
                                color = InkTone.soft,
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedButton(
                                    enabled = !verifyingProof,
                                    onClick = { cameraRequester.request(listOf(Manifest.permission.CAMERA)) },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Outlined.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("扫码填入迁移证明", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                                OutlinedButton(
                                    enabled = !verifyingProof,
                                    onClick = { proofImagePicker.launch("image/*") },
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
                            OutlinedTextField(
                                value = proofJsonInput,
                                onValueChange = {
                                    if (it.length <= 16_384) {
                                        proofJsonInput = it
                                        migrationMessage = null
                                    }
                                },
                                label = { Text("迁移证明内容") },
                                placeholder = { Text("扫码自动填入，或粘贴网页端复制的迁移证明") },
                                minLines = 2,
                                maxLines = 4,
                                enabled = !verifyingProof,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(
                                enabled = !verifyingProof && proofJsonInput.isNotBlank(),
                                onClick = {
                                    verifyingProof = true
                                    scope.launch {
                                        migrationMessage = null
                                        migrationSuccess = false
                                        try {
                                            val doc = wizardJson.decodeFromString<RelocationProofDocument>(proofJsonInput.trim())
                                            val matchedOut = rendered?.takeIf { it.canonicalOrigin == doc.payload.canonicalOrigin }
                                            val baseCfg = ConnectionConfig.parseUserInput(
                                                matchedOut?.connectUri ?: doc.payload.canonicalOrigin,
                                            )
                                            val currentLabel = connection.config?.instanceLabel?.takeIf { it.isNotBlank() }
                                            val newCfg = if (matchedOut == null && currentLabel != null) {
                                                baseCfg.copy(instanceLabel = currentLabel)
                                            } else {
                                                baseCfg
                                            }
                                            val result = AppSync.get(context).relocateConnection(newCfg, doc)
                                            result.fold(
                                                onSuccess = {
                                                    migrationSuccess = true
                                                    migrationMessage = "迁移证明校验通过，已切换至新服务器地址，请在新入口重新登录。"
                                                },
                                                onFailure = { err ->
                                                    migrationSuccess = false
                                                    migrationMessage = err.message ?: "迁移证明校验或切换失败"
                                                },
                                            )
                                        } catch (c: CancellationException) {
                                            throw c
                                        } catch (err: Exception) {
                                            migrationSuccess = false
                                            migrationMessage = "迁移证明格式或签名无效：${err.message ?: "请检查后重试"}"
                                        } finally {
                                            verifyingProof = false
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(if (verifyingProof) "正在验证…" else "验签并切换至新域名")
                            }
                            migrationMessage?.let { msg ->
                                Text(
                                    msg,
                                    style = InkText.caption,
                                    color = if (migrationSuccess) InkTone.jade else InkTone.text,
                                )
                            }
                        }
                    }
                }
            }

            Text(
                if (mode == WizardMode.RELOCATE) {
                    "如需为新域名生成服务端配置，可填写下方参数生成模板。"
                } else {
                    "按安全规则本地校验域名、端口与时区，直接生成自建部署配置与手机接入二维码。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = InkTone.soft,
            )

            ChoiceChips(
                options = buildList {
                    if (mode == WizardMode.DEPLOY) {
                        add(DeploymentWizardValidator.Topology.LAN_HTTP to "局域网 HTTP")
                    }
                    add(DeploymentWizardValidator.Topology.PUBLIC_CADDY_HTTPS to "Caddy HTTPS")
                    add(DeploymentWizardValidator.Topology.EXTERNAL_REVERSE_PROXY to "外置反代")
                },
                selected = topology,
                onSelect = {
                    topology = it
                    validationError = null
                },
            )

            if (topology == DeploymentWizardValidator.Topology.LAN_HTTP) {
                OutlinedTextField(
                    value = lanHost,
                    onValueChange = { lanHost = it },
                    label = { Text("局域网 IP / 主机名") },
                    supportingText = { Text("例如 192.168.1.10 或 server.local（禁止 localhost / Docker 内网名）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                OutlinedTextField(
                    value = domain,
                    onValueChange = { domain = it },
                    label = { Text("公网 HTTPS 域名") },
                    supportingText = { Text("例如 oriva.example.com（不支持裸 IP 或保留后缀）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it },
                    label = { Text("监听端口") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                if (topology == DeploymentWizardValidator.Topology.EXTERNAL_REVERSE_PROXY) {
                    OutlinedTextField(
                        value = externalHttpsPortText,
                        onValueChange = { externalHttpsPortText = it },
                        label = { Text("外部 HTTPS 端口") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = projectName,
                    onValueChange = { projectName = it },
                    label = { Text("Compose 项目名") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = timezone,
                    onValueChange = { timezone = it },
                    label = { Text("时区 TZ") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }

            OutlinedTextField(
                value = mirrorUrl,
                onValueChange = { mirrorUrl = it },
                label = { Text("Maven 构建镜像（可选）") },
                supportingText = { Text("仅支持 HTTPS 公共仓库") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            validationError?.let { err ->
                Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            Button(onClick = ::generateTemplates, modifier = Modifier.fillMaxWidth()) {
                Text("校验并生成部署配置")
            }

            rendered?.let { out ->
                Surface(shape = RoundedCornerShape(16.dp), color = InkTone.raised, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("接入源与二维码", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(out.canonicalOrigin, style = InkText.caption, fontFamily = FontFamily.Monospace)
                        QrCodeCanvas(content = out.connectUri, modifier = Modifier.size(180.dp).align(Alignment.CenterHorizontally))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { copyText("接入链接", out.connectUri) },
                                modifier = Modifier.weight(1f),
                            ) { Text("复制接入码") }
                            Button(
                                enabled = !probing,
                                onClick = {
                                    probing = true
                                    probeMessage = null
                                    scope.launch {
                                        try {
                                            val cfg = ConnectionConfig.parseUserInput(out.connectUri)
                                            val health = withContext(Dispatchers.IO) { ConnectionProbe.probeHealth(cfg) }
                                            probeIsSuccess = health.reachable && health.healthy
                                            probeMessage = if (health.reachable) {
                                                "服务在线：版本 ${health.version ?: "未知"} · 实例 ${health.instanceId?.take(8) ?: "-"}"
                                            } else {
                                                "暂未连上 ${out.canonicalOrigin}（已按安全策略禁用跳转）"
                                            }
                                        } catch (c: CancellationException) {
                                            throw c
                                        } catch (err: Exception) {
                                            probeIsSuccess = false
                                            probeMessage = "探测失败：${err.message ?: "请检查网络"}"
                                        } finally {
                                            probing = false
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(if (probing) "探测中…" else "检查实例状态")
                            }
                        }
                        probeMessage?.let { msg ->
                            Text(
                                msg,
                                style = InkText.caption,
                                color = if (probeIsSuccess) InkTone.jade else MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }

                WizardSnippetCard(".env 配置", out.envSnippet) { copyText(".env 配置", out.envSnippet) }
                out.caddyfileSnippet?.let { caddy ->
                    WizardSnippetCard("Caddyfile (flush_interval -1 SSE 就绪)", caddy) { copyText("Caddyfile", caddy) }
                }
                out.nginxSseSnippet?.let { nginx ->
                    WizardSnippetCard("Nginx SSE 反代关键配置", nginx) { copyText("Nginx 配置", nginx) }
                }
                WizardSnippetCard("Linux / macOS 一键命令", out.posixCommand) { copyText("POSIX 命令", out.posixCommand) }
                WizardSnippetCard("Windows PowerShell 一键命令", out.powershellCommand) {
                    copyText("PowerShell 命令", out.powershellCommand)
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun WizardSnippetCard(
    title: String,
    body: String,
    onCopy: () -> Unit,
) {
    Surface(shape = RoundedCornerShape(14.dp), color = InkTone.raised, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                TextButton(onClick = onCopy) { Text("复制") }
            }
            Text(body, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun QrCodeCanvas(content: String, modifier: Modifier = Modifier) {
    val matrix: BitMatrix? = remember(content) {
        runCatching {
            QRCodeWriter().encode(
                content,
                BarcodeFormat.QR_CODE,
                256,
                256,
                mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8"),
            )
        }.getOrNull()
    }
    Surface(color = Color.White, shape = RoundedCornerShape(12.dp), modifier = modifier) {
        if (matrix != null) {
            Canvas(Modifier.fillMaxSize().padding(10.dp)) {
                val w = matrix.width
                val h = matrix.height
                val cellW = size.width / w
                val cellH = size.height / h
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        if (matrix.get(x, y)) {
                            drawRect(
                                color = Color.Black,
                                topLeft = Offset(x * cellW, y * cellH),
                                size = Size(cellW + 0.5f, cellH + 0.5f),
                            )
                        }
                    }
                }
            }
        }
    }
}
