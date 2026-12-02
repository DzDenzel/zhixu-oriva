package com.oriva.design

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.PersonOff
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.animation.animateContentSize
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.oriva.app.security.canRequestPluginPermission
import com.oriva.app.security.grantedPluginPermissions
import com.oriva.app.security.requestPluginPermission
import com.oriva.plugin.PluginContribution
import com.oriva.plugin.PluginManifest
import com.oriva.plugin.PluginCapability

// Process lifetime matches the sync coordinator's attempt identifiers. No persisted stale IDs.
internal val feedbackEvents = FeedbackEventLedger()

/** A continuing fact is always discoverable; opening its explanation never starts an action. */
@Composable
fun PersistentStatus(label: String, detail: String, modifier: Modifier = Modifier, compact: Boolean = false) {
    var expanded by remember { mutableStateOf(false) }
    if (compact) {
        // 同步异常：右上角一枚琥珀色小圆钮（云 + 斜线），点开看详情；不占标题位置
        val warn = InkHue.amber.color()
        Box(
            modifier.size(36.dp).clip(CircleShape).background(warn.inkTint())
                .clickable { expanded = true }
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.CloudOff, null, Modifier.size(18.dp), tint = warn)
        }
    } else {
        TextButton(onClick = { expanded = true }, modifier = modifier) {
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
    if (expanded) StatusDetailsDialog(label, detail) { expanded = false }
}

/**
 * 同步失败的就地提示（v4.0.2）：不再从页面中部浮出提示条，而是让页头右上角的琥珀小圆钮
 * 原地展开成一枚胶囊「同步未完成 · 重试」，停留 5 秒后收回成圆钮。
 * 点胶囊正文看详情，点「重试」立即重新同步；位置与平时的同步状态是同一处，用户不用找。
 */
@Composable
fun SyncFailureStatus(label: String, detail: String, announce: Boolean, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    val warn = InkHue.amber.color()
    Row(
        modifier.height(36.dp).clip(CircleShape)
            .background(warn.inkTint())
            .border(1.dp, warn.copy(alpha = if (announce) .35f else 0f), CircleShape)
            .animateContentSize(androidx.compose.animation.core.tween(280, easing = Ink.Easing)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(36.dp).clip(CircleShape).clickable { expanded = true }.semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.CloudOff, null, Modifier.size(18.dp), tint = warn)
        }
        if (announce) {
            Text("同步未完成", style = MaterialTheme.typography.labelMedium, color = InkTone.text, maxLines = 1,
                modifier = Modifier.clickable { expanded = true })
            Box(Modifier.padding(horizontal = 8.dp).width(1.dp).height(14.dp).background(warn.copy(alpha = .4f)))
            Text("重试", style = MaterialTheme.typography.labelMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold),
                color = warn, maxLines = 1,
                modifier = Modifier.clip(CircleShape).clickable(onClick = onRetry).padding(start = 2.dp, end = 12.dp, top = 8.dp, bottom = 8.dp)
                    .semantics { contentDescription = "重试同步" })
        }
    }
    if (expanded) StatusDetailsDialog(label, detail) { expanded = false }
}

/**
 * 未登录胶囊（v4.1）：中性色，不是失败。平时是「未登录 · 登录」；
 * 一次同步结束后展开为「未登录，未同步 · 登录」几秒。点任意处去账户页登录。
 */
@Composable
fun SyncLoginStatus(announce: Boolean, onLogin: () -> Unit, modifier: Modifier = Modifier) {
    val ink = InkTone.soft
    // v4.5（BUG-110 K3 / 续派 U-a）：窄屏（< 380dp，如 320dp + 字体 1.3）只留 36dp 圆钮，
    // 把宽度让给计划页「计划 / 日程」切换签——否则切换签的名称会被挤没。读屏仍念「未登录，点按登录」。
    if (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 380) {
        Box(
            modifier.size(36.dp).clip(CircleShape)
                .background(InkTone.raised.copy(alpha = .92f))
                .border(1.dp, if (announce) InkTone.soft.copy(alpha = .45f) else InkTone.hairline, CircleShape)
                .clickable(onClick = onLogin)
                .semantics { contentDescription = if (announce) "未登录，本次没有同步，点按登录" else "未登录，点按登录" },
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Filled.PersonOff, null, Modifier.size(18.dp), tint = ink) }
        return
    }
    Row(
        modifier.height(36.dp).clip(CircleShape)
            .background(InkTone.raised.copy(alpha = .92f))
            .border(1.dp, if (announce) InkTone.soft.copy(alpha = .45f) else InkTone.hairline, CircleShape)
            .clickable(onClick = onLogin)
            .semantics(mergeDescendants = true) { contentDescription = if (announce) "未登录，本次没有同步，点按登录" else "未登录，点按登录" }
            .animateContentSize(androidx.compose.animation.core.tween(280, easing = Ink.Easing))
            .padding(start = 10.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.PersonOff, null, Modifier.size(16.dp), tint = ink)
        Spacer(Modifier.width(6.dp))
        Text(if (announce) "未登录，未同步" else "未登录", style = MaterialTheme.typography.labelMedium,
            color = InkTone.text, maxLines = 1)
        Box(Modifier.padding(horizontal = 8.dp).width(1.dp).height(14.dp).background(InkTone.hairline))
        Text("登录", style = MaterialTheme.typography.labelMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold),
            color = InkTone.accent, maxLines = 1)
    }
}

class PluginPermissionPrompt(private val readGranted: () -> Set<PluginCapability>) {
    internal var pending by mutableStateOf<Pair<PluginManifest, PluginContribution.CapabilityRequest>?>(null)
    fun request(manifest: PluginManifest, request: PluginContribution.CapabilityRequest) {
        if (request.capabilityId !in readGranted() && canRequestPluginPermission(manifest, request)) pending = manifest to request
    }
    fun dismiss() { pending = null }
    fun confirm(onRequest: (PluginManifest, PluginContribution.CapabilityRequest) -> Unit) {
        val (manifest, request) = pending ?: return
        pending = null
        if (request.capabilityId !in readGranted() && canRequestPluginPermission(manifest, request)) {
            onRequest(manifest, request)
        }
    }
}

/** Launches runtime permission dialog first for standard permissions or opens system settings directly without an extra confirmation dialog. */
@Composable
fun rememberPluginPermissionPrompt(): PluginPermissionPrompt {
    val context = LocalContext.current
    val prompt = remember(context) { PluginPermissionPrompt { grantedPluginPermissions(context) } }
    var activeRuntime by remember(context) {
        mutableStateOf<Pair<PluginManifest, PluginContribution.CapabilityRequest>?>(null)
    }
    var recovery by remember(context) {
        mutableStateOf<Pair<PluginManifest, PluginContribution.CapabilityRequest>?>(null)
    }
    val runtime = rememberRuntimePermissionRequester("plugin-permission") { outcome ->
        val (manifest, request) = activeRuntime ?: return@rememberRuntimePermissionRequester
        activeRuntime = null
        val route = outcome.recovery()
        recovery = if (route != RuntimePermissionRecovery.NONE) manifest to request else null
        if (route == RuntimePermissionRecovery.OPEN_AND_OFFER_SETTINGS) {
            requestPluginPermission(context, manifest, request)
        }
    }

    recovery?.let { (manifest, request) ->
        val granted = rememberPermissionPresentation().granted
        if (request.capabilityId !in granted) {
            PermissionRecoveryNotice(
                title = if (request.capabilityId == PluginCapability.LOCATION) "定位权限" else "通知权限",
                onRetry = { recovery = null; prompt.request(manifest, request) },
                onSettings = { requestPluginPermission(context, manifest, request) },
                onDismiss = { recovery = null },
            )
        }
    }

    LaunchedEffect(prompt.pending) {
        prompt.pending ?: return@LaunchedEffect
        prompt.confirm { currentManifest, currentRequest ->
            val runtimePermission = when (currentRequest.capabilityId) {
                PluginCapability.LOCATION -> Manifest.permission.ACCESS_COARSE_LOCATION
                PluginCapability.NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null
                else -> null
            }
            if (runtimePermission != null &&
                ContextCompat.checkSelfPermission(context, runtimePermission) != PackageManager.PERMISSION_GRANTED
            ) {
                if (activeRuntime == null) {
                    activeRuntime = currentManifest to currentRequest
                    runtime.request(listOf(runtimePermission))
                }
            } else {
                requestPluginPermission(context, currentManifest, currentRequest)
            }
        }
    }
    return prompt
}

