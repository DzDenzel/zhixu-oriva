package com.oriva.feature.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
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
import com.oriva.design.orivaAtmosphere
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private val wizardJson = Json { ignoreUnknownKeys = true }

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

    fun copyText(label: String, value: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, value))
        probeMessage = "已复制$label"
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
            validationError = err.message ?: "参数未通过严格白名单校验"
        }
    }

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
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                "所有域名、局域网主机、端口与时区均采用纯内存严格字面量白名单校验（零外网访问），安全生成配置模板与接入二维码。",
                style = MaterialTheme.typography.bodySmall,
                color = InkTone.soft,
            )

            ChoiceChips(
                options = listOf(
                    DeploymentWizardValidator.Topology.LAN_HTTP to "局域网 HTTP",
                    DeploymentWizardValidator.Topology.PUBLIC_CADDY_HTTPS to "Caddy HTTPS",
                    DeploymentWizardValidator.Topology.EXTERNAL_REVERSE_PROXY to "外置反代",
                ),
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
                label = { Text("Maven 构建镜像（可选，仅支持 HTTPS 公共仓库）") },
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
                                                "暂未连上 ${out.canonicalOrigin}（已禁用重定向与凭据携带）"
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
                                Text(if (probing) "探测中…" else "无凭据探测健康")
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

                if (connection.boundInstanceId != null && connection.relocationPublicKey != null) {
                    Surface(shape = RoundedCornerShape(16.dp), color = InkTone.raised, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("域名迁移证明校验", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "将旧/新站点同一实例签发的 relocation-proof JSON 粘贴至此，本机 P-256 验签通过后可安全平滑迁移连接源。",
                                style = InkText.caption,
                                color = InkTone.soft,
                            )
                            OutlinedTextField(
                                value = proofJsonInput,
                                onValueChange = { if (it.length <= 16_384) proofJsonInput = it },
                                label = { Text("粘贴 relocation-proof JSON") },
                                minLines = 2,
                                maxLines = 4,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(
                                enabled = proofJsonInput.isNotBlank(),
                                onClick = {
                                    scope.launch {
                                        migrationMessage = null
                                        try {
                                            val newCfg = ConnectionConfig.parseUserInput(out.connectUri)
                                            val doc = wizardJson.decodeFromString<RelocationProofDocument>(proofJsonInput.trim())
                                            val result = AppSync.get(context).relocateConnection(newCfg, doc)
                                            migrationMessage = result.fold(
                                                onSuccess = { "已验证 P-256 迁移证明并完成域名平滑切换，请在目标站点重新登录" },
                                                onFailure = { it.message ?: "迁移证明校验或切换失败" },
                                            )
                                        } catch (c: CancellationException) {
                                            throw c
                                        } catch (err: Exception) {
                                            migrationMessage = "迁移证明格式或签名无效：${err.message ?: ""}"
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("验签并切换至新域名")
                            }
                            migrationMessage?.let { msg ->
                                Text(msg, style = InkText.caption, color = InkTone.text)
                            }
                        }
                    }
                }
            }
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
