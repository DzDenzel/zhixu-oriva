package com.oriva.feature.settings

import android.Manifest
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.security.PermissionIntent
import com.oriva.design.InkHue
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.PersistentStatus
import com.oriva.design.PresentationCard
import com.oriva.design.RuntimePermissionOutcome
import com.oriva.design.SettingsGlyph
import com.oriva.design.SettingsStateTag
import com.oriva.design.inkTint
import com.oriva.design.rememberRuntimePermissionRequester
import com.oriva.design.startSettingsActivitySafely
import com.oriva.plugin.CustomPluginSource
import com.oriva.plugin.InstalledPluginRecord
import com.oriva.plugin.PendingCloudPluginApproval
import com.oriva.plugin.PluginCatalogItem
import com.oriva.plugin.PluginPlatformSnapshot
import com.oriva.plugin.PluginSourcePolicy
import com.oriva.plugin.PluginSourceType
import com.oriva.plugin.PluginTrustAnchors

@Composable
internal fun StoreNetworkNotice(message: String, onRetry: () -> Unit) {
    PresentationCard {
        Text("暂时无法连接扩展商店", style = MaterialTheme.typography.titleMedium)
        Text(message, style = MaterialTheme.typography.bodySmall, color = InkTone.soft)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onRetry) { Text("重试") }
        }
    }
}

@Composable
internal fun PendingCloudApprovalCard(
    pending: PendingCloudPluginApproval,
    onDismiss: () -> Unit,
) {
    PluginCard {
        Text("云端扩展待本机确认：${pending.pluginId}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text("来源：${pending.sourceId} · v${pending.version}", style = InkText.caption, color = InkTone.soft)
        PersistentStatus(
            "云端扩展缺少签名证明",
            "该自定义扩展未在本机安装授权，当前已停用且未应用云端配置；请在信任来源后安装确认或移除记录。",
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onDismiss) { Text("移除云端记录", color = MaterialTheme.colorScheme.error) }
        }
    }
}

internal fun LazyListScope.installedPluginItems(
    keyPrefix: String,
    installed: List<InstalledPluginRecord>,
    pendingCloud: List<PendingCloudPluginApproval>,
    snapshot: PluginPlatformSnapshot,
    updatesByPluginId: Map<String, PluginCatalogUpdateMatch<StoreCatalogEntry>>,
    installingId: String?,
    onOpenPlugin: (String) -> Unit,
    onToggle: (InstalledPluginRecord) -> Unit,
    onConfirmLocal: (InstalledPluginRecord) -> Unit,
    onRequestUpdate: (InstalledPluginRecord, PluginCatalogUpdateMatch<StoreCatalogEntry>) -> Unit,
    onUninstall: (InstalledPluginRecord) -> Unit,
    onDismissPendingCloud: (PendingCloudPluginApproval) -> Unit,
) {
    items(installed, key = { "${keyPrefix}inst-${it.manifest.id}" }) { record ->
        val availableUpdate = updatesByPluginId[record.manifest.id]
        StoreInstalledCard(
            record = record,
            snapshot = snapshot,
            availableUpdate = availableUpdate,
            updating = installingId == record.manifest.id,
            actionsEnabled = installingId == null,
            onOpen = { onOpenPlugin(record.manifest.id) },
            onToggle = { onToggle(record) },
            onConfirmLocal = { onConfirmLocal(record) },
            onUpdate = { availableUpdate?.let { onRequestUpdate(record, it) } },
            onUninstall = { onUninstall(record) },
        )
    }
    items(pendingCloud, key = { "${keyPrefix}pending-${it.pluginId}" }) { pending ->
        PendingCloudApprovalCard(pending) { onDismissPendingCloud(pending) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StoreInstalledCard(
    record: InstalledPluginRecord,
    snapshot: PluginPlatformSnapshot,
    availableUpdate: PluginCatalogUpdateMatch<StoreCatalogEntry>? = null,
    updating: Boolean = false,
    actionsEnabled: Boolean = true,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
    onConfirmLocal: () -> Unit,
    onUpdate: () -> Unit = {},
    onUninstall: () -> Unit,
) {
    val suspendedBySafeMode = snapshot.safeMode &&
        record.manifest.sourceType == PluginSourceType.THIRD_PARTY &&
        record.manifest.sourceId !in PluginTrustAnchors.fingerprintsBySource
    val official = record.manifest.sourceType == PluginSourceType.OFFICIAL
    val active = record.enabled && snapshot.globalEnabled && !suspendedBySafeMode
    val capSummary = if (record.manifest.requiredCapabilities.isEmpty()) {
        "无需额外权限"
    } else {
        "权限：" + record.manifest.requiredCapabilities.joinToString("、", transform = ::pluginCapabilityLabel)
    }
    PluginCard(Modifier.clickable(onClick = onOpen)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SettingsGlyph(if (official) "官" else "社", if (official) InkHue.study else InkHue.amber, size = 40.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        record.manifest.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                    Box(Modifier.align(Alignment.CenterVertically)) {
                        SettingsStateTag(if (suspendedBySafeMode) "已暂停" else if (active) "已启用" else "未启用", active)
                    }
                    if (availableUpdate != null) {
                        val badgeLabel = if (availableUpdate.kind == PluginCatalogUpdateKind.NEW_VERSION) {
                            "有新版本 v${availableUpdate.version}"
                        } else {
                            "待确认更新"
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = InkTone.brass.inkTint(),
                            modifier = Modifier.align(Alignment.CenterVertically),
                        ) {
                            Text(
                                text = badgeLabel,
                                color = InkTone.brass,
                                style = InkText.caption.copy(fontWeight = FontWeight.Medium),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Text("v${record.manifest.version} · ${pluginSourceBadgeLabel(record.manifest.sourceId, record.manifest.sourceType)}", style = InkText.caption, color = InkTone.soft)
            }
            Switch(
                checked = record.enabled,
                enabled = !suspendedBySafeMode && !(record.cloudUpdateNeedsApproval && !record.signerAuthorized),
                onCheckedChange = { onToggle() },
            )
        }
        Text(
            record.manifest.description.ifBlank { "点击查看扩展说明与权限详情" },
            style = MaterialTheme.typography.bodyMedium,
            color = InkTone.soft,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(capSummary, style = InkText.caption, color = InkTone.soft)
        Text(formatPluginPlacementSummary(record.manifest.contributions), style = InkText.caption, color = InkTone.soft)
        if (suspendedBySafeMode) {
            Text("安全模式已暂停此自定义第三方扩展", style = InkText.caption, color = MaterialTheme.colorScheme.error)
        }
        record.lastError?.let { PersistentStatus("加载异常 · 查看原因", it) }
        if (availableUpdate != null) {
            val isNewVersion = availableUpdate.kind == PluginCatalogUpdateKind.NEW_VERSION
            val updateNotice = if (isNewVersion) {
                "商店已发布 v${availableUpdate.version}，当前版本仍可继续使用"
            } else {
                "新版包需要额外权限授权，确认后立即更新"
            }
            val actionText = when {
                updating -> "更新中…"
                isNewVersion -> "升级到 v${availableUpdate.version}"
                else -> "确认更新"
            }
            Text(updateNotice, style = InkText.caption, color = InkTone.brass)
            Button(
                onClick = onUpdate,
                enabled = actionsEnabled && !updating,
                modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp),
            ) {
                Text(actionText)
            }
        }
        if (record.cloudUpdateNeedsApproval) {
            if (record.signerAuthorized) {
                PersistentStatus("云端扩展更新待本机确认", "云端自定义扩展更新缺少签名证明，当前保留本机设置。")
                OutlinedButton(onClick = onConfirmLocal, modifier = Modifier.fillMaxWidth()) {
                    Text("确认保留本机设置并同步")
                }
            } else {
                PersistentStatus("云端扩展待本机安装授权", "云端自定义扩展缺少签名证明，当前已停用；请卸载后从可信来源重新安装。")
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onOpen) { Text("详情与权限") }
            TextButton(onClick = onUninstall) { Text("卸载", color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
internal fun StoreAvailableCard(
    entry: StoreCatalogEntry,
    pendingCloudApproval: Boolean,
    installing: Boolean,
    actionsEnabled: Boolean,
    onInstall: () -> Unit,
    onInspect: () -> Unit,
) {
    val item = entry.item
    val official = entry.document.sourceType == PluginSourceType.OFFICIAL
    val capSummary = if (item.requiredCapabilities.isEmpty()) {
        "无需额外权限"
    } else {
        "权限：" + item.requiredCapabilities.joinToString("、", transform = ::pluginCapabilityLabel)
    }
    PluginCard(Modifier.clickable(onClick = onInspect)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SettingsGlyph(if (official) "官" else "社", if (official) InkHue.work else InkHue.amber, size = 40.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(item.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val meta = listOfNotNull(
                    "v${item.version}",
                    pluginSourceBadgeLabel(entry.document.sourceId, entry.document.sourceType),
                    item.author?.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
                Text(meta, style = InkText.caption, color = InkTone.soft)
            }
            Button(
                onClick = onInstall,
                enabled = actionsEnabled,
                modifier = Modifier.heightIn(min = 40.dp),
            ) {
                Text(if (installing) "安装中…" else "安装")
            }
        }
        Text(
            item.description.ifBlank { "点击查看简介与权限说明" },
            style = MaterialTheme.typography.bodyMedium,
            color = InkTone.soft,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(capSummary, style = InkText.caption, color = InkTone.soft)
        if (pendingCloudApproval) {
            Text("云端已有待确认记录，安装后需在本机重新确认签名", style = InkText.caption, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
internal fun StoreCatalogDetailDialog(
    entry: StoreCatalogEntry,
    installed: Boolean,
    onInstall: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val item = entry.item
    val metadata = formatPluginMetadata(item.author, item.license, item.homepage, item.repository)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(item.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "版本 v${item.version} · ${pluginSourceBadgeLabel(entry.document.sourceId, entry.document.sourceType)}",
                    style = InkText.caption,
                    color = InkTone.soft,
                )
                Text(item.description.ifBlank { "暂无简介" }, style = MaterialTheme.typography.bodyMedium)
                metadata.author?.let { Text("作者：$it", style = MaterialTheme.typography.bodySmall, color = InkTone.soft) }
                metadata.license?.let { Text("许可证：$it", style = MaterialTheme.typography.bodySmall, color = InkTone.soft) }
                metadata.homepageUrl?.let { url ->
                    Text(
                        "主页：$url",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { safeOpenExternalUrl(context, url) },
                    )
                }
                metadata.repositoryUrl?.let { url ->
                    Text(
                        "源码：$url",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { safeOpenExternalUrl(context, url) },
                    )
                }
                Text("所需权限", style = MaterialTheme.typography.titleSmall)
                if (item.requiredCapabilities.isEmpty()) {
                    Text("无需额外系统权限", style = MaterialTheme.typography.bodySmall, color = InkTone.soft)
                } else {
                    item.requiredCapabilities.forEach { cap ->
                        Text("• ${pluginCapabilityLabel(cap)}：${pluginCapabilityExplanation(cap)}", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            if (!installed) {
                Button(onClick = onInstall) { Text("安装") }
            } else {
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        },
        dismissButton = if (!installed) ({
            TextButton(onClick = onDismiss) { Text("关闭") }
        }) else null,
    )
}

@Composable
internal fun CatalogPluginCard(
    item: PluginCatalogItem,
    sourceType: PluginSourceType,
    presentation: CatalogPluginPresentation,
    pendingCloudApproval: Boolean,
    installing: Boolean,
    actionsEnabled: Boolean,
    onInstall: () -> Unit,
) {
    val metadata = formatPluginMetadata(item.author, item.license, item.homepage, item.repository)
    PluginCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingsGlyph(if (sourceType == PluginSourceType.OFFICIAL) "官" else "社", if (sourceType == PluginSourceType.OFFICIAL) InkHue.work else InkHue.amber, size = 38.dp)
            Column(Modifier.weight(1f)) {
                Text(item.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("v${item.version} · ${pluginSourceLabel(sourceType)}", style = InkText.caption, color = InkTone.soft)
            }
            Text(presentation.statusLabel.removePrefix("状态："), style = InkText.caption, color = MaterialTheme.colorScheme.primary)
        }
        if (item.description.isNotBlank()) Text(item.description, color = InkTone.soft)
        metadata.author?.let { Text("作者：$it", style = InkText.caption, color = InkTone.soft) }
        Text("所需权限：${item.requiredCapabilities.joinToString("、") { pluginCapabilityLabel(it) }.ifBlank { "无需额外权限" }}", style = InkText.caption, color = InkTone.soft)
        if (pendingCloudApproval) {
            Text("云端已有待确认记录，安装后需在本机重新确认签名", style = InkText.caption, color = MaterialTheme.colorScheme.primary)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = onInstall, enabled = presentation.installAvailable && actionsEnabled) {
                Text(if (installing) "安装中…" else presentation.actionLabel)
            }
        }
    }
}

@Composable
internal fun CustomSourceCard(
    source: CustomPluginSource,
    safeMode: Boolean,
    onBrowse: () -> Unit,
    onRemove: () -> Unit,
) {
    PluginCard {
        Text(source.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(source.catalogUrl, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            customSourceTrustLabel(source),
            style = MaterialTheme.typography.bodySmall,
            color = if (source.trustedFingerprints.isEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onBrowse, enabled = !safeMode) {
                Text(if (safeMode) "安全模式已禁用" else "浏览目录")
            }
            TextButton(onClick = onRemove) { Text("删除") }
        }
    }
}

@Composable
internal fun AddCustomPluginSourceDialog(
    existingIds: Set<String>,
    connectionConfig: ConnectionConfig,
    onDismiss: () -> Unit,
    onAdd: (CustomPluginSource) -> Unit,
) {
    val context = LocalContext.current
    var name by remember { mutableStateOf("") }
    var catalogUrl by remember { mutableStateOf("") }
    var sourceIdInput by remember { mutableStateOf("") }
    var fingerprintsInput by remember { mutableStateOf("") }
    var lanAllowed by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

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
                errorMessage = "未获得相机权限，可重试扫码或直接粘贴目录地址"
            }
            RuntimePermissionOutcome.PERMANENTLY_DENIED_OPEN_SETTINGS -> {
                showCameraSettings = true
                errorMessage = "相机权限已被系统关闭，请在应用权限设置中开启后扫码"
                startSettingsActivitySafely(
                    context = context,
                    intent = PermissionIntent.appDetails(context),
                )
            }
        }
    }

    if (showScanner) {
        QrCodeScannerDialog(
            onResult = { scanned ->
                showScanner = false
                catalogUrl = scanned.trim()
                if (name.isBlank()) {
                    runCatching { java.net.URI(catalogUrl).host }.getOrNull()?.let { host -> name = host }
                }
                errorMessage = null
            },
            onPickFromGallery = { showScanner = false },
            onDismiss = { showScanner = false },
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加外部插件源") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = catalogUrl,
                    onValueChange = {
                        catalogUrl = it
                        errorMessage = null
                        if (name.isBlank()) {
                            runCatching { java.net.URI(it.trim()).host }.getOrNull()?.takeIf { h -> h.isNotBlank() }?.let { host -> name = host }
                        }
                    },
                    label = { Text("扩展目录地址") },
                    placeholder = { Text("https://example.org/catalog.json") },
                    trailingIcon = {
                        IconButton(onClick = {
                            cameraRequester.request(listOf(Manifest.permission.CAMERA))
                        }) {
                            Icon(Icons.Outlined.QrCodeScanner, contentDescription = "扫码填入地址")
                        }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; errorMessage = null },
                    label = { Text("来源名称（可自动识别）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (showCameraSettings) {
                    TextButton(onClick = {
                        startSettingsActivitySafely(context, PermissionIntent.appDetails(context))
                    }) { Text("打开相机权限设置") }
                }
                TextButton(onClick = { showAdvanced = !showAdvanced }) {
                    Text(if (showAdvanced) "收起签名与网络设置" else "签名指纹与内网设置")
                }
                if (showAdvanced) {
                    OutlinedTextField(
                        value = sourceIdInput,
                        onValueChange = { sourceIdInput = it; errorMessage = null },
                        label = { Text("来源 ID（配置指纹时必填）") },
                        supportingText = { Text("未配指纹留空将自动生成，仅可浏览目录") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = fingerprintsInput,
                        onValueChange = { fingerprintsInput = it; errorMessage = null },
                        label = { Text("签名证书指纹（SHA-256，可选）") },
                        supportingText = { Text("留空时系统会拒绝安装未受信任签名的包") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    PluginSwitchRow(
                        "允许同源内网地址",
                        "仅限与当前已连接后端同源且允许内网时使用 HTTP",
                        lanAllowed,
                    ) {
                        lanAllowed = it
                        errorMessage = null
                    }
                }
                errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(onClick = {
                try {
                    val trimmedUrl = catalogUrl.trim()
                    val resolvedName = name.trim().ifEmpty {
                        runCatching { java.net.URI(trimmedUrl).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: "自定义来源"
                    }
                    val fingerprints = PluginSourcePolicy.parseFingerprints(fingerprintsInput)
                    if (fingerprints.isNotEmpty() && sourceIdInput.isBlank()) {
                        throw IllegalArgumentException("配置签名指纹时请填写来源 ID（须与目录及签名包中的 sourceId 一致）")
                    }
                    PluginSourcePolicy.validateCatalogUrl(
                        raw = trimmedUrl,
                        lanAllowed = lanAllowed && connectionConfig.lanAllowed,
                        approvedLanOrigin = connectionConfig.pluginsCatalogUrl,
                    )
                    val resolvedId = if (sourceIdInput.isBlank()) {
                        PluginSourcePolicy.deriveSourceId(trimmedUrl, existingIds)
                    } else {
                        PluginSourcePolicy.validateSourceId(sourceIdInput)
                    }
                    onAdd(
                        CustomPluginSource(
                            id = resolvedId,
                            name = resolvedName,
                            catalogUrl = trimmedUrl,
                            lanAllowed = lanAllowed,
                            trustedFingerprints = fingerprints,
                        )
                    )
                } catch (error: IllegalArgumentException) {
                    errorMessage = error.message ?: "输入无效，请检查后重试"
                }
            }) { Text("添加") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
