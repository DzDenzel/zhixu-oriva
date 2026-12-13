package com.oriva.feature.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.api.ConnectionState
import com.oriva.app.api.OrivaApi
import com.oriva.app.api.SseEventClient
import com.oriva.app.api.dto.AuthResponse
import com.oriva.app.api.dto.FallbackSendCodeRequest
import com.oriva.app.api.dto.FallbackVerifyRequest
import com.oriva.app.api.dto.PendingApprovalView
import com.oriva.app.sync.AppSync
import com.oriva.design.InkText
import com.oriva.design.InkTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

private val approvalJson = Json { ignoreUnknownKeys = true }

/**
 * Ephemeral 4b new-device waiting dialog. Keeps `pendingToken` strictly in Compose transient
 * state until `/claim` completes and promotes the session into [AppSync].
 */
@Composable
internal fun PendingApprovalWaitingDialog(
    api: OrivaApi,
    sync: AppSync,
    connection: ConnectionConfig?,
    authResponse: AuthResponse,
    expectedConnection: ConnectionState,
    expectedFenceEpoch: Long,
    pendingAccount: String? = null,
    onApproved: () -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val requestId = authResponse.approvalRequestId.orEmpty()
    val pendingToken = authResponse.pendingToken.orEmpty()
    val verificationCode = authResponse.verificationCode.orEmpty()
    val fallbackMethods = authResponse.fallbackMethods.orEmpty()
    val supportsAccountOtp = "ACCOUNT_OTP" in fallbackMethods
    val supportsAdminConsole = "ADMIN_CONSOLE" in fallbackMethods || authResponse.allDevicesOffline == true

    var status by remember(requestId) { mutableStateOf("PENDING") }
    var statusMessage by remember(requestId) { mutableStateOf<String?>(null) }
    var claiming by remember(requestId) { mutableStateOf(false) }

    var showOtpFallback by remember(requestId) { mutableStateOf(false) }
    var showAdminConsoleFallback by remember(requestId) { mutableStateOf(false) }
    var maskedTarget by remember(requestId) { mutableStateOf<String?>(null) }
    var otpCode by remember(requestId) { mutableStateOf("") }
    var otpCooldown by remember(requestId) { mutableIntStateOf(0) }
    var otpBusy by remember(requestId) { mutableStateOf(false) }
    var otpError by remember(requestId) { mutableStateOf<String?>(null) }

    LaunchedEffect(otpCooldown) {
        if (otpCooldown > 0) {
            delay(1_000L)
            otpCooldown--
        }
    }

    suspend fun attemptClaim() {
        if (claiming || requestId.isBlank() || pendingToken.isBlank()) return
        claiming = true
        statusMessage = "审批已通过，正在签发正式会话…"
        try {
            val res = sync.claimPendingApproval(
                requestId = requestId,
                pendingToken = pendingToken,
                connection = expectedConnection,
                expectedFenceEpoch = expectedFenceEpoch,
                account = pendingAccount,
            )
            if (res.code == 0 && res.data?.token != null) {
                onApproved()
            } else {
                statusMessage = res.message.takeIf { it.isNotBlank() } ?: "领取登录凭证失败"
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            statusMessage = "领取登录凭证时网络异常，请重试"
        } finally {
            claiming = false
        }
    }

    val sseClient = remember(requestId, pendingToken) { SseEventClient() }
    DisposableEffect(requestId, pendingToken, connection) {
        if (connection != null && pendingToken.isNotBlank()) {
            sseClient.start(
                config = connection,
                token = pendingToken,
                isPendingApprovalStream = true,
                onFrame = { frame ->
                    if (frame.event == "device.approval.resolved") {
                        val obj = frame.payload(approvalJson)
                        val resolvedId = obj?.get("requestId")?.jsonPrimitive?.contentOrNull
                        val resolvedStatus = obj?.get("status")?.jsonPrimitive?.contentOrNull
                        if (resolvedId == requestId) {
                            scope.launch {
                                when (resolvedStatus) {
                                    "APPROVED" -> {
                                        status = "APPROVED"
                                        attemptClaim()
                                    }
                                    "DENIED" -> {
                                        status = "DENIED"
                                        statusMessage = "本次新设备登录已被拒绝"
                                    }
                                    "EXPIRED" -> {
                                        status = "EXPIRED"
                                        statusMessage = "登录审批已超时，请重新发起登录"
                                    }
                                }
                            }
                        }
                    }
                },
                onTerminalStop = { httpCode, businessCode ->
                    scope.launch {
                        if (status == "PENDING" && (httpCode == 401 || businessCode == 1001 || businessCode == 1005)) {
                            status = "EXPIRED"
                            statusMessage = "审批等待会话已失效，请重新发起登录"
                        }
                    }
                },
            )
        }
        onDispose { sseClient.stop() }
    }

    // 4-second poll fallback in case SSE framing is interrupted by an external proxy.
    LaunchedEffect(requestId, pendingToken, status) {
        while (status == "PENDING" && requestId.isNotBlank() && pendingToken.isNotBlank()) {
            delay(4_000L)
            val poll = runCatching {
                withContext(Dispatchers.IO) { api.pollApproval(requestId, "Bearer $pendingToken") }
            }.getOrNull() ?: continue
            if (poll.code == 0) {
                when (poll.data?.status) {
                    "APPROVED" -> {
                        status = "APPROVED"
                        attemptClaim()
                    }
                    "DENIED" -> {
                        status = "DENIED"
                        statusMessage = "本次新设备登录已被拒绝"
                    }
                    "EXPIRED" -> {
                        status = "EXPIRED"
                        statusMessage = "登录审批已超时，请重新发起登录"
                    }
                }
            } else if (poll.code == 1001 || poll.code == 1005) {
                status = "EXPIRED"
                statusMessage = poll.message.takeIf { it.isNotBlank() } ?: "审批单已失效，请重新发起登录"
            }
        }
    }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("等待可信设备确认登录") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "为保障账号安全，请在已登录的可信设备上输入下方 6 位核对码批准本次登录。",
                    style = MaterialTheme.typography.bodySmall,
                    color = InkTone.soft,
                )
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = InkTone.raised,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("本次核对码", style = InkText.caption, color = InkTone.soft)
                        Text(
                            verificationCode.ifBlank { "------" },
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = InkTone.text,
                        )
                        val onlineCount = authResponse.onlineTrustedDeviceCount ?: 0
                        Text(
                            if (onlineCount > 0) "当前在线可信设备：$onlineCount 台" else "暂无在线可信设备",
                            style = InkText.caption,
                            color = InkTone.soft,
                        )
                    }
                }

                statusMessage?.let { msg ->
                    Text(
                        msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (status == "APPROVED") InkTone.jade else MaterialTheme.colorScheme.error,
                    )
                }

                if (supportsAccountOtp && status == "PENDING") {
                    if (!showOtpFallback) {
                        OutlinedButton(
                            onClick = { showOtpFallback = true },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                        ) {
                            Text("改用账号验证码核验")
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = InkTone.raised,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("账号验证码替代验证", style = MaterialTheme.typography.titleSmall)
                                maskedTarget?.let { target ->
                                    Text("已发送至：$target", style = InkText.caption, color = InkTone.soft)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(
                                        value = otpCode,
                                        onValueChange = { if (it.length <= 12) otpCode = it },
                                        label = { Text("验证码") },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        modifier = Modifier.weight(1f),
                                        enabled = !otpBusy,
                                    )
                                    TextButton(
                                        enabled = !otpBusy && otpCooldown == 0,
                                        onClick = {
                                            otpBusy = true
                                            otpError = null
                                            scope.launch {
                                                try {
                                                    val res = api.sendApprovalFallbackCode(
                                                        requestId,
                                                        FallbackSendCodeRequest("ACCOUNT_OTP"),
                                                        "Bearer $pendingToken",
                                                    )
                                                    if (res.code == 0 && res.data != null) {
                                                        maskedTarget = res.data?.maskedTarget
                                                        otpCooldown = (res.data?.cooldownSec ?: 60).coerceAtLeast(1)
                                                    } else {
                                                        otpError = res.message.ifBlank { "验证码发送失败" }
                                                    }
                                                } catch (c: CancellationException) {
                                                    throw c
                                                } catch (_: Exception) {
                                                    otpError = "网络异常，验证码发送失败"
                                                } finally {
                                                    otpBusy = false
                                                }
                                            }
                                        },
                                    ) {
                                        Text(if (otpCooldown > 0) "${otpCooldown}s" else "发送")
                                    }
                                }
                                otpError?.let {
                                    Text(it, style = InkText.caption, color = MaterialTheme.colorScheme.error)
                                }
                                Button(
                                    enabled = !otpBusy && otpCode.isNotBlank(),
                                    onClick = {
                                        otpBusy = true
                                        otpError = null
                                        scope.launch {
                                            try {
                                                val res = api.verifyApprovalFallbackCode(
                                                    requestId,
                                                    FallbackVerifyRequest("ACCOUNT_OTP", otpCode.trim()),
                                                    "Bearer $pendingToken",
                                                )
                                                if (res.code == 0 && res.data?.status == "APPROVED") {
                                                    status = "APPROVED"
                                                    attemptClaim()
                                                } else {
                                                    otpError = res.message.ifBlank { "验证码核验失败" }
                                                }
                                            } catch (c: CancellationException) {
                                                throw c
                                            } catch (_: Exception) {
                                                otpError = "网络异常，验证码核验失败"
                                            } finally {
                                                otpBusy = false
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("确认核验并登录")
                                }
                            }
                        }
                    }
                }

                if (supportsAdminConsole && status == "PENDING" && verificationCode.matches(Regex("[0-9]{6}"))) {
                    val posixCmd = "sh deploy/approve-login.sh $requestId $verificationCode"
                    val psCmd = "powershell -ExecutionPolicy Bypass -File .\\deploy\\approve-login.ps1 $requestId $verificationCode"
                    if (!showAdminConsoleFallback) {
                        OutlinedButton(
                            onClick = { showAdminConsoleFallback = true },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                        ) {
                            Text("通过宿主机控制台放行")
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = InkTone.raised,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("通过宿主机控制台放行", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "在自建服务器的项目目录运行适合宿主机的命令（审批单：$requestId）。",
                                    style = InkText.caption,
                                    color = InkTone.soft,
                                )
                                listOf("复制 POSIX 命令" to posixCmd, "复制 PowerShell 命令" to psCmd).forEach { (copyLabel, cmd) ->
                                    Text(cmd, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                                    TextButton(onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        val clip = ClipData.newPlainText("oriva-approve-cmd", cmd)
                                        clip.description.extras = android.os.PersistableBundle().apply {
                                            putBoolean("android.content.extra.IS_SENSITIVE", true)
                                        }
                                        cm?.setPrimaryClip(clip)
                                        statusMessage = "已复制宿主机审批命令"
                                    }) {
                                        Text(copyLabel)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (status == "APPROVED") {
                Button(
                    enabled = !claiming,
                    onClick = { scope.launch { attemptClaim() } },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(if (claiming) "签发中…" else "完成登录") }
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (status == "PENDING") "取消等待" else "关闭")
            }
        },
    )
}

/**
 * Trusted-device modal shown immediately when another device requests login approval via SSE/poll.
 */
@Composable
fun IncomingDeviceApprovalDialog(
    approval: PendingApprovalView,
    submitting: Boolean,
    error: String?,
    onDecision: (decision: String, verificationCode: String?) -> Unit,
    onDismissLater: () -> Unit,
) {
    var codeInput by remember(approval.requestId) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismissLater,
        title = { Text("新设备登录审批请求") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "检测到新设备尝试登录你的账号，请确认以下信息后再批准：",
                    style = MaterialTheme.typography.bodySmall,
                    color = InkTone.soft,
                )
                Surface(shape = RoundedCornerShape(12.dp), color = InkTone.raised, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            approval.candidateDeviceName ?: "未知设备",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val platformLabel = devicePlatformLabel(approval.candidatePlatform)
                        Text("平台：$platformLabel", style = InkText.caption, color = InkTone.soft)
                        approval.createdAt?.takeIf { it.isNotBlank() }?.let { loginAt ->
                            Text(
                                "登录时间：${formatAtomicDeviceTime(loginAt)}",
                                style = InkText.caption,
                                color = InkTone.soft,
                            )
                        }
                        formatDeviceLoginLocation(approval.candidateIp, approval.candidateLocation)?.let { place ->
                            Text(
                                "来源 IP：$place",
                                style = InkText.caption,
                                color = InkTone.soft,
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = codeInput,
                    onValueChange = { if (it.length <= 12) codeInput = it.filter { ch -> ch.isDigit() } },
                    label = { Text("输入新设备显示的 6 位核对码") },
                    singleLine = true,
                    enabled = !submitting,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, style = InkText.caption, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(
                enabled = !submitting && codeInput.trim().length == 6,
                onClick = { onDecision("APPROVE", codeInput.trim()) },
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text(if (submitting) "提交中…" else "批准登录") }
        },
        dismissButton = {
            Row {
                TextButton(
                    enabled = !submitting,
                    onClick = { onDecision("DENY", null) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("拒绝", color = MaterialTheme.colorScheme.error)
                }
                Spacer(Modifier.width(4.dp))
                TextButton(
                    enabled = !submitting,
                    onClick = onDismissLater,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("稍后") }
            }
        },
    )
}
