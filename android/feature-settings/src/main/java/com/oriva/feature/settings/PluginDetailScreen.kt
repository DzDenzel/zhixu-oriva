package com.oriva.feature.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.oriva.app.sync.AppSync
import com.oriva.app.sync.MutationSyncStatus
import com.oriva.design.DestructiveButton
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.PersistentStatus
import com.oriva.design.PluginFormContent
import com.oriva.design.UIStatePanel
import com.oriva.design.UiState
import com.oriva.design.rememberPermissionPresentation
import com.oriva.design.rememberPluginPermissionPrompt
import com.oriva.plugin.PluginCapabilityCatalog
import com.oriva.plugin.PluginContribution
import com.oriva.plugin.PluginFormField
import com.oriva.plugin.PluginLiveContributionProvider
import com.oriva.plugin.PluginPlatform
import com.oriva.plugin.PluginRuntimeRegistry
import com.oriva.plugin.PluginSourceType
import com.oriva.plugin.PluginTrustAnchors
import com.oriva.plugin.parseInstallConfigDefaults
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

internal fun mergePluginConfigJson(
    existingJson: String?,
    field: PluginFormField,
    value: String,
): String {
    val base = existingJson?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
    val updated = buildJsonObject {
        base?.forEach { (k, v) -> put(k, v) }
        val encoded = when (field.kind) {
            "switch" -> JsonPrimitive(value == "true")
            else -> JsonPrimitive(value)
        }
        put(field.id, encoded)
    }.toString()
    require(updated.toByteArray(Charsets.UTF_8).size <= 16 * 1024) { "插件配置超出 16 KiB 上限" }
    return updated
}

@Composable
fun PluginDetailScreen(pluginId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val platform = remember { PluginPlatform.get(context) }
    val sync = remember { AppSync.get(context) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(sync) {
        sync.pluginWriteError.collect { error ->
            if (error != null && snackbar.showSnackbar(error, actionLabel = "重试") == SnackbarResult.ActionPerformed) {
                sync.retryUserPluginWrites()
            }
        }
    }
    val owner = LocalLifecycleOwner.current
    val loaded by PluginRuntimeRegistry.plugins.collectAsState()
    var snapshot by remember { mutableStateOf(platform.snapshot()) }
    LaunchedEffect(platform) { platform.snapshots.collect { snapshot = it } }
    val granted = rememberPermissionPresentation().granted
    val permissionPrompt = rememberPluginPermissionPrompt()
    var confirmUninstall by remember { mutableStateOf(false) }
    var configBusy by remember { mutableStateOf(false) }
    var showDeveloperOptions by rememberSaveable { mutableStateOf(false) }

    DisposableEffect(owner, platform) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                snapshot = platform.snapshot()
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    val committedScope by com.oriva.app.api.TokenStore.committedDataScope.collectAsState()
    val displayedScope = snapshot.activeScope
    val record = snapshot.takeIf { it.accountReady && it.activeScope == committedScope?.scope }
        ?.installed?.firstOrNull { it.manifest.id == pluginId }
    if (confirmUninstall && record != null) {
        AlertDialog(
            onDismissRequest = { confirmUninstall = false },
            title = { Text("卸载 ${record.manifest.name}？") },
            text = { Text("卸载后该扩展的功能和界面将立即移除。") },
            confirmButton = {
                DestructiveButton("卸载", onClick = {
                    val manifest = record.manifest
                    val identity = sync.captureUserPluginWriteIdentity()
                    confirmUninstall = false
                    scope.launch {
                        try {
                            var pendingWrite: kotlinx.coroutines.Deferred<Unit>? = null
                            sync.withUserPluginWriteIdentity(identity) {
                                platform.uninstall(pluginId, expectedScope = identity.scope) {
                                    pendingWrite = sync.recordUserPluginChangePersistent(
                                        pluginId = manifest.id,
                                        pluginVersion = manifest.version,
                                        sourceId = manifest.sourceId,
                                        enabled = false,
                                        deleted = true,
                                        identity = identity,
                                    )
                                }
                            }
                            pendingWrite?.await()
                            sync.syncMutationNow()
                            onBack()
                        } catch (stale: IllegalStateException) {
                            snackbar.showSnackbar(stale.message ?: "扩展卸载失败，请重试")
                        }
                    }
                })
            },
            dismissButton = { TextButton(onClick = { confirmUninstall = false }) { Text("取消") } },
        )
    }

    PluginScaffold("扩展详情", onBack, snackbar = snackbar) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (record == null) {
                item { UIStatePanel(UiState.EMPTY, "此扩展已卸载或不存在", onBack, emptySubject = "扩展") }
            } else {
                val manifest = record.manifest
                val metadata = formatPluginMetadata(manifest.author, manifest.license, manifest.homepage, manifest.repository)
                val suspendedBySafeMode = snapshot.safeMode &&
                    manifest.sourceType == PluginSourceType.THIRD_PARTY &&
                    manifest.sourceId !in PluginTrustAnchors.fingerprintsBySource
                item {
                    PluginCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(manifest.name, style = MaterialTheme.typography.titleLarge)
                                Text(
                                    "v${manifest.version} · ${pluginSourceBadgeLabel(manifest.sourceId, manifest.sourceType)}",
                                    style = InkText.caption,
                                    color = InkTone.soft,
                                )
                            }
                            Switch(
                                checked = record.enabled,
                                enabled = !suspendedBySafeMode && !(record.cloudUpdateNeedsApproval && !record.signerAuthorized),
                                onCheckedChange = { enabled ->
                                    val identity = sync.captureUserPluginWriteIdentity()
                                    scope.launch {
                                        try {
                                            check(displayedScope == identity.scope) { "账号已切换，请重试" }
                                            if (!sync.changeInstalledPluginEnabled(platform, record.identity, enabled, identity)) {
                                                snapshot = platform.snapshot()
                                                snackbar.showSnackbar("扩展制品或授权已变更，请刷新后重试")
                                                return@launch
                                            }
                                            val syncStatus = sync.syncMutationNow()
                                            snapshot = platform.snapshot()
                                            val placement = formatPluginPlacementSummary(manifest.contributions)
                                            val suffix = formatPluginSyncSuffix(syncStatus)
                                            val message = when {
                                                enabled && !snapshot.globalEnabled -> "已保存启用状态。开启扩展总开关后生效$suffix"
                                                enabled -> "已启用 ${manifest.name}（$placement$suffix）"
                                                else -> if (suffix.isEmpty()) "扩展已停用" else "扩展已停用（${suffix.removePrefix(" · ")}）"
                                            }
                                            snackbar.showSnackbar(message)
                                        } catch (stale: IllegalStateException) {
                                            snackbar.showSnackbar(stale.message ?: "扩展状态更新失败，请重试")
                                        }
                                    }
                                },
                            )
                        }
                        Text(manifest.description.ifBlank { "未提供扩展说明" })
                        metadata.author?.let { Text("作者：$it", style = MaterialTheme.typography.bodyMedium, color = InkTone.soft) }
                        metadata.license?.let { Text("许可证：$it", style = MaterialTheme.typography.bodyMedium, color = InkTone.soft) }
                        metadata.homepageUrl?.let { url ->
                            Text(
                                "主页：$url",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.clickable { safeOpenExternalUrl(context, url) },
                            )
                        }
                        metadata.repositoryUrl?.let { url ->
                            Text(
                                "源码：$url",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.clickable { safeOpenExternalUrl(context, url) },
                            )
                        }
                        Text(
                            when {
                                loaded.any { it.manifest.id == pluginId } -> "状态：已启用"
                                record.lastError != null -> "状态：加载失败"
                                !snapshot.globalEnabled -> "状态：总开关已关闭"
                                suspendedBySafeMode -> "状态：安全模式已暂停"
                                else -> "状态：未启用"
                            },
                            style = InkText.caption,
                            color = InkTone.soft,
                        )
                        record.lastError?.let { PersistentStatus("加载异常", it) }
                        if (record.cloudUpdateNeedsApproval) {
                            if (record.signerAuthorized) {
                                PersistentStatus("云端扩展更新待本机确认", "云端自定义扩展更新缺少签名证明，当前保留本机设置。")
                                OutlinedButton(
                                    onClick = {
                                        val identity = sync.captureUserPluginWriteIdentity()
                                        scope.launch {
                                            try {
                                                check(displayedScope == identity.scope) { "账号已切换，请重试" }
                                                val ok = sync.confirmLocalPluginSettings(
                                                    platform = platform,
                                                    artifact = record.identity,
                                                    identity = identity,
                                                    expectedSyncVersion = record.syncVersion,
                                                )
                                                val syncStatus = if (ok) sync.syncMutationNow() else MutationSyncStatus.OFFLINE_QUEUED
                                                snapshot = platform.snapshot()
                                                snackbar.showSnackbar(
                                                    if (!ok) "扩展制品或授权已变更，请刷新后重试"
                                                    else if (syncStatus == MutationSyncStatus.SYNCED) "已确认保留本机设置并同步"
                                                    else if (syncStatus == MutationSyncStatus.FAILED) "已保留本机设置；同步未完成，可下拉重试"
                                                    else "已确认保留本机设置并加入同步队列",
                                                )
                                            } catch (stale: IllegalStateException) {
                                                snapshot = platform.snapshot()
                                                snackbar.showSnackbar(stale.message ?: "确认失败，请重试")
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text("确认保留本机设置并同步") }
                            } else {
                                PersistentStatus("云端扩展待本机安装授权", "云端自定义扩展缺少签名证明，当前已停用；请卸载后从可信来源重新安装。")
                            }
                        }
                    }
                }
                item {
                    PluginCard {
                        Text("扩展位置与功能", style = MaterialTheme.typography.titleMedium)
                        if (manifest.contributions.isEmpty()) {
                            Text("此扩展不向主界面添加额外卡片。", style = MaterialTheme.typography.bodySmall, color = InkTone.soft)
                        }
                        manifest.contributions.forEach { contribution ->
                            Text(
                                pluginSlotLabel(contribution.slot),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            when (contribution) {
                                is PluginContribution.FormSection -> {
                                    Text(contribution.title)
                                    contribution.fields.forEach { field -> Text(field.label, style = MaterialTheme.typography.bodyMedium) }
                                }
                                is PluginContribution.StatusLine -> Text(
                                    if (contribution.requiresCapability == null || contribution.requiresCapability in granted) {
                                        contribution.text
                                    } else {
                                        contribution.unavailableText.orEmpty()
                                    }
                                )
                                is PluginContribution.ActionRow -> Text(contribution.label)
                                is PluginContribution.Checklist -> Text(contribution.title)
                                is PluginContribution.QuickCapture -> Text(contribution.placeholder)
                                is PluginContribution.NoteCards -> Text(contribution.title ?: "便签卡片")
                                is PluginContribution.Badge -> Text(contribution.text)
                                is PluginContribution.AssistantTool -> Text("${contribution.label}：${contribution.description}")
                                is PluginContribution.CapabilityRequest -> {
                                    Text(contribution.reason)
                                    val available = contribution.capabilityId in granted
                                    Text("${pluginCapabilityLabel(contribution.capabilityId)}：${if (available) "已就绪" else "未开启"}")
                                    if (!available) {
                                        Button(onClick = {
                                            val current = platform.snapshot().installed.firstOrNull { it.manifest.id == pluginId }
                                            current?.let { permissionPrompt.request(it.manifest, contribution) }
                                        }) { Text("前往开启") }
                                    }
                                }
                            }
                        }
                    }
                }
                val liveContributions = (loaded.firstOrNull { it.manifest.id == pluginId }?.instance as? PluginLiveContributionProvider)
                    ?.liveContributions() ?: manifest.contributions
                val formSections = liveContributions.filterIsInstance<PluginContribution.FormSection>()
                if (formSections.isNotEmpty()) {
                    item {
                        val configDefaults = remember(record.configJson) { parseInstallConfigDefaults(record.configJson) }
                        PluginCard {
                            Text("扩展配置", style = MaterialTheme.typography.titleMedium)
                            formSections.forEach { form ->
                                val values = form.fields.associate { field ->
                                    field.id to (configDefaults[field.id] ?: field.value.content)
                                }
                                PluginFormContent(form, values, busy = configBusy) { field, value ->
                                    if (!configBusy) {
                                        configBusy = true
                                        val identity = sync.captureUserPluginWriteIdentity()
                                        scope.launch {
                                            val feedbackMsg = try {
                                                check(displayedScope == identity.scope) { "账号已切换，请重新打开扩展配置" }
                                                val artifact = record.identity
                                                val config = sync.userPluginInstallAuthorization(manifest.id, identity)
                                                    ?.takeIf { it.sourceId == artifact.sourceId && it.version == artifact.version &&
                                                        it.signerSha256 == artifact.signerSha256 }?.configJson
                                                val updatedJson = mergePluginConfigJson(config, field, value)
                                                var pendingWrite: kotlinx.coroutines.Deferred<Unit>? = null
                                                sync.withUserPluginWriteIdentity(identity) {
                                                    check(platform.hasMatchingArtifact(identity.scope, artifact)) { "扩展制品已变更，请重新打开扩展配置" }
                                                    platform.setPluginConfigJson(artifact, updatedJson, expectedScope = identity.scope) {
                                                        val updated = platform.snapshot().installed.first { it.manifest.id == manifest.id }
                                                        pendingWrite = sync.recordUserPluginChangePersistent(
                                                            pluginId = updated.manifest.id,
                                                            pluginVersion = updated.manifest.version,
                                                            sourceId = updated.manifest.sourceId,
                                                            enabled = updated.enabled,
                                                            configJson = updated.configJson,
                                                            preserveConfigWhenNull = false,
                                                            identity = identity,
                                                            signerSha256 = artifact.signerSha256,
                                                        )
                                                    }
                                                }
                                                pendingWrite?.await()
                                                val syncStatus = sync.syncMutationNow()
                                                snapshot = platform.snapshot()
                                                when (syncStatus) {
                                                    MutationSyncStatus.SYNCED -> "配置已保存并同步"
                                                    MutationSyncStatus.FAILED -> "配置已保存（未同步，可下拉重试）"
                                                    MutationSyncStatus.OFFLINE_QUEUED -> "配置已保存并加入同步队列"
                                                }
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (error: IllegalStateException) {
                                                error.message ?: "配置保存失败，请重试"
                                            } catch (e: IllegalArgumentException) {
                                                e.message ?: "配置格式或大小无效"
                                            } finally {
                                                configBusy = false
                                            }
                                            snackbar.showSnackbar(feedbackMsg)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                item {
                    PluginCard {
                        Text("权限说明", style = MaterialTheme.typography.titleMedium)
                        if (manifest.requiredCapabilities.isEmpty()) {
                            Text("无需额外的系统或数据权限。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        manifest.requiredCapabilities.forEach { capability ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(pluginCapabilityLabel(capability), style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    pluginCapabilityExplanation(capability),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = { confirmUninstall = true },
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        ) { Text("卸载扩展") }
                    }
                }
                item {
                    PluginCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showDeveloperOptions = !showDeveloperOptions },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("开发者选项", style = MaterialTheme.typography.titleSmall, color = InkTone.soft)
                            Icon(
                                imageVector = if (showDeveloperOptions) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = if (showDeveloperOptions) "收起开发者选项" else "展开开发者选项",
                                tint = InkTone.soft,
                            )
                        }
                        if (showDeveloperOptions) {
                            Text("插件标识：${manifest.id}", style = MaterialTheme.typography.bodySmall, color = InkTone.soft)
                            Text("来源标识：${manifest.sourceId}（${manifest.sourceType.name}）", style = MaterialTheme.typography.bodySmall, color = InkTone.soft)
                            Text("契约版本：v${manifest.contractVersion} · 类型：${manifest.type}", style = MaterialTheme.typography.bodySmall, color = InkTone.soft)
                            Text("包校验（SHA-256）：\n${record.sha256}", style = MaterialTheme.typography.bodySmall, color = InkTone.soft)
                            Text("签名指纹：\n${record.signerFingerprint}", style = MaterialTheme.typography.bodySmall, color = InkTone.soft)
                        }
                    }
                }
            }
        }
    }
}
