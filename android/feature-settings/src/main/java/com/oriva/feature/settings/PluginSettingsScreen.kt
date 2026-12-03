package com.oriva.feature.settings

import android.Manifest
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.api.ConnectionStore
import com.oriva.app.sync.AppSync
import com.oriva.app.sync.MutationSyncStatus
import com.oriva.design.ChoiceChips
import com.oriva.design.DestructiveButton
import com.oriva.design.InkHue
import com.oriva.design.InkSnackbarHost
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.inkTint
import com.oriva.design.PageAtmosphere
import com.oriva.design.PersistentStatus
import com.oriva.design.PresentationCard
import com.oriva.design.RepositoryFailurePanel
import com.oriva.design.RuntimePermissionOutcome
import com.oriva.design.SettingSwitch
import com.oriva.design.SettingsGlyph
import com.oriva.design.SettingsStateTag
import com.oriva.design.SyncRefreshHost
import com.oriva.design.UIStatePanel
import com.oriva.design.UiState
import com.oriva.design.orivaAtmosphere
import com.oriva.design.rememberRuntimePermissionRequester
import com.oriva.design.startSettingsActivitySafely
import com.oriva.plugin.CustomPluginSource
import com.oriva.plugin.InstalledPluginRecord
import com.oriva.plugin.PendingCloudPluginApproval
import com.oriva.plugin.PluginCatalogClient
import com.oriva.plugin.PluginCatalogDocument
import com.oriva.plugin.PluginCatalogItem
import com.oriva.plugin.PluginInstallResult
import com.oriva.plugin.PluginPlatform
import com.oriva.plugin.PluginPlatformSnapshot
import com.oriva.plugin.PluginSourcePolicy
import com.oriva.plugin.PluginSourceType
import com.oriva.plugin.PluginTrustAnchors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class StoreTab(val label: String) {
    ALL("全部"),
    INSTALLED("已安装"),
    AVAILABLE("可安装"),
}

internal data class StoreCatalogEntry(
    val item: PluginCatalogItem,
    val document: PluginCatalogDocument,
    val customSource: CustomPluginSource?,
    val publicCatalogUrl: String? = null,
    val fallbackCandidates: List<StoreCatalogEntry> = emptyList(),
)

internal fun mergeStoreCatalogEntries(collected: List<StoreCatalogEntry>): List<StoreCatalogEntry> {
    if (collected.isEmpty()) return emptyList()
    val grouped = linkedMapOf<String, MutableList<StoreCatalogEntry>>()
    collected.forEach { entry ->
        grouped.getOrPut(entry.item.id) { mutableListOf() }.add(entry)
    }
    return grouped.values.map { list ->
        val deduped = list
            .distinctBy { Triple(it.document.sourceId, it.item.version, it.item.downloadUrl) }
            .sortedWith { a, b -> comparePluginVersions(b.item.version, a.item.version) }
        val primary = deduped.first()
        primary.copy(fallbackCandidates = deduped.drop(1))
    }
}

internal inline fun installWithCatalogFallbacks(
    candidates: List<StoreCatalogEntry>,
    existingConfigJson: String?,
    installOne: (StoreCatalogEntry, String?) -> PluginInstallResult,
): Pair<PluginInstallResult, StoreCatalogEntry?> {
    var lastFailure: PluginInstallResult.Failed? = null
    candidates.forEach { candidate ->
        if (candidate.customSource != null) {
            PluginSourcePolicy.validateCatalogForCustomSource(candidate.customSource, candidate.document)
        }
        val result = installOne(candidate, existingConfigJson)
        if (result is PluginInstallResult.Installed) {
            return result to candidate
        }
        if (result is PluginInstallResult.Failed) {
            lastFailure = result
        }
    }
    return (lastFailure ?: PluginInstallResult.Failed("未找到可用的安装包")) to null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginSettingsScreen(
    onBack: () -> Unit,
    onOpenRepository: (PluginSourceType) -> Unit,
    onOpenPlugin: (String) -> Unit,
) {
    val context = LocalContext.current
    val platform = remember { PluginPlatform.get(context) }
    val sync = remember { AppSync.get(context) }
    val client = remember { PluginCatalogClient() }
    var snapshot by remember { mutableStateOf(platform.snapshot()) }
    LaunchedEffect(platform) { platform.snapshots.collect { snapshot = it } }
    val customSources by platform.customSources.collectAsState()
    val connection by ConnectionStore.state.collectAsState()
    val syncState by sync.coordinator.state.collectAsState()
    val hasBackend = connection.config != null
    val connectionConfig = connection.config ?: ConnectionConfig.default

    var selectedTab by rememberSaveable { mutableStateOf(StoreTab.ALL) }
    var query by rememberSaveable { mutableStateOf("") }
    var storeEntries by remember { mutableStateOf<List<StoreCatalogEntry>>(emptyList()) }
    var loadingCatalog by remember { mutableStateOf(true) }
    var catalogError by remember { mutableStateOf<String?>(null) }
    var installingId by remember { mutableStateOf<String?>(null) }

    var showSecuritySheet by remember { mutableStateOf(false) }
    var developerOptionsExpanded by rememberSaveable { mutableStateOf(false) }
    var confirmDisableSafeMode by remember { mutableStateOf(false) }
    var showAddSourceDialog by remember { mutableStateOf(false) }
    var removeSourceTarget by remember { mutableStateOf<CustomPluginSource?>(null) }
    var uninstallTarget by remember { mutableStateOf<InstalledPluginRecord?>(null) }
    var previewCatalogEntry by remember { mutableStateOf<StoreCatalogEntry?>(null) }
    var pendingInstallEntry by remember { mutableStateOf<StoreCatalogEntry?>(null) }
    var pendingUpdateTarget by remember { mutableStateOf<Pair<InstalledPluginRecord, PluginCatalogUpdateMatch<StoreCatalogEntry>>?>(null) }

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(sync) {
        sync.pluginWriteError.collect { error ->
            if (error != null && snackbar.showSnackbar(error, actionLabel = "重试") == SnackbarResult.ActionPerformed) {
                sync.retryUserPluginWrites()
            }
        }
    }
    val scope = rememberCoroutineScope()
    fun feedback(text: String) { scope.launch { snackbar.showSnackbar(text) } }
    fun refreshSnapshot() { snapshot = platform.snapshot() }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, platform) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refreshSnapshot() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    suspend fun loadStoreCatalog() {
        loadingCatalog = true
        catalogError = null
        val (entries, firstError) = withContext(Dispatchers.IO) {
            val collected = mutableListOf<StoreCatalogEntry>()
            var error: Throwable? = null

            if (hasBackend) {
                runCatching {
                    val doc = client.fetch(connectionConfig.catalogUrl("official"), lanAllowed = connectionConfig.lanAllowed)
                    if (doc.sourceType == PluginSourceType.OFFICIAL) {
                        doc.plugins.forEach { collected += StoreCatalogEntry(it, doc, null, publicCatalogUrl = null) }
                    }
                }.onFailure { if (it is CancellationException) throw it; if (error == null) error = it }

                runCatching {
                    val doc = client.fetch(connectionConfig.catalogUrl("third-party"), lanAllowed = connectionConfig.lanAllowed)
                    if (doc.sourceType == PluginSourceType.THIRD_PARTY) {
                        doc.plugins.forEach { collected += StoreCatalogEntry(it, doc, null, publicCatalogUrl = null) }
                    }
                }.onFailure { if (it is CancellationException) throw it }
            }

            runCatching {
                val doc = client.fetch(
                    url = PluginTrustAnchors.OFFICIAL_PUBLIC_CATALOG_URL,
                    lanAllowed = false,
                    fallbackSourceId = "official",
                    fallbackSourceType = PluginSourceType.OFFICIAL,
                )
                if (doc.sourceType == PluginSourceType.OFFICIAL) {
                    doc.plugins.forEach {
                        collected += StoreCatalogEntry(it, doc, null, publicCatalogUrl = PluginTrustAnchors.OFFICIAL_PUBLIC_CATALOG_URL)
                    }
                }
            }.onFailure { if (it is CancellationException) throw it; if (error == null) error = it }

            runCatching {
                val doc = client.fetch(
                    url = PluginTrustAnchors.COMMUNITY_PUBLIC_CATALOG_URL,
                    lanAllowed = false,
                    fallbackSourceId = "oriva-community-examples",
                    fallbackSourceType = PluginSourceType.THIRD_PARTY,
                )
                if (doc.sourceType == PluginSourceType.THIRD_PARTY) {
                    doc.plugins.forEach {
                        collected += StoreCatalogEntry(it, doc, null, publicCatalogUrl = PluginTrustAnchors.COMMUNITY_PUBLIC_CATALOG_URL)
                    }
                }
            }.onFailure { if (it is CancellationException) throw it }

            if (!snapshot.safeMode) {
                customSources.forEach { custom ->
                    runCatching {
                        val doc = client.fetch(custom.catalogUrl, lanAllowed = custom.lanAllowed)
                        PluginSourcePolicy.validateCatalogForCustomSource(custom, doc)
                        if (doc.sourceType == PluginSourceType.THIRD_PARTY) {
                            doc.plugins.forEach { collected += StoreCatalogEntry(it, doc, custom, publicCatalogUrl = custom.catalogUrl) }
                        }
                    }.onFailure { if (it is CancellationException) throw it }
                }
            }
            mergeStoreCatalogEntries(collected) to error
        }
        storeEntries = entries
        catalogError = if (entries.isEmpty() && firstError != null) formatPluginNetworkError(firstError) else null
        loadingCatalog = false

        val currentSnapshot = platform.snapshot()
        val refreshTargets = currentSnapshot.installed.mapNotNull { record ->
            if (record.cloudUpdateNeedsApproval) return@mapNotNull null
            val grantedCaps = record.manifest.requiredCapabilities
            val match = entries.firstOrNull { candidate ->
                candidate.item.id == record.manifest.id &&
                    candidate.document.sourceId == record.manifest.sourceId &&
                    candidate.item.version == record.manifest.version &&
                    candidate.item.sha256.isNotBlank() &&
                    !candidate.item.sha256.equals(record.sha256, ignoreCase = true) &&
                    candidate.item.requiredCapabilities.all { it in grantedCaps }
            } ?: return@mapNotNull null
            record to match
        }
        if (refreshTargets.isNotEmpty()) {
            val refreshedNames = withContext(Dispatchers.IO) {
                val names = mutableListOf<String>()
                refreshTargets.forEach { (record, match) ->
                    val grantedCaps = record.manifest.requiredCapabilities.toSet()
                    val candidates = listOf(match) + match.fallbackCandidates.filter {
                        it.document.sourceId == match.document.sourceId &&
                            it.item.version == match.item.version &&
                            it.item.requiredCapabilities.all { cap -> cap in grantedCaps }
                    }
                    runCatching {
                        val (result, _) = installWithCatalogFallbacks(candidates, null) { candidate, _ ->
                            platform.install(
                                entry = candidate.item.toEntry(candidate.document),
                                customSource = candidate.customSource,
                                enableAfterInstall = record.enabled,
                                configJson = record.configJson,
                                expectedScope = currentSnapshot.activeScope,
                                expectedSignerSha256 = record.signerFingerprint,
                                expectedAllowedCapabilities = grantedCaps,
                            )
                        }
                        if (result is PluginInstallResult.Installed) {
                            names += result.manifest.name
                        }
                    }.onFailure { if (it is CancellationException) throw it }
                }
                names
            }
            refreshSnapshot()
            if (refreshedNames.isNotEmpty()) {
                feedback("已自动更新：${refreshedNames.joinToString("、")}")
            }
        }
    }

    LaunchedEffect(hasBackend, connectionConfig.pluginsCatalogUrl, snapshot.safeMode, customSources) {
        if (hasBackend) sync.coordinator.refresh(userInitiated = false)
        loadStoreCatalog()
    }

    fun togglePlugin(record: InstalledPluginRecord) {
        val identity = sync.captureUserPluginWriteIdentity()
        val nextEnabled = !record.enabled
        scope.launch {
            var message: String? = null
            try {
                check(snapshot.activeScope == identity.scope) { "账号已切换，请重试" }
                val wasGlobalEnabled = platform.snapshot().globalEnabled
                if (sync.changeInstalledPluginEnabled(platform, record.identity, nextEnabled, identity, updateGlobalEnabled = nextEnabled)) {
                    val syncStatus = sync.syncMutationNow()
                    val placement = formatPluginPlacementSummary(record.manifest.contributions)
                    val suffix = formatPluginSyncSuffix(syncStatus)
                    message = when {
                        nextEnabled && !wasGlobalEnabled -> "已启用 ${record.manifest.name}（$placement · 已开启扩展总开关$suffix）"
                        nextEnabled -> "已启用 ${record.manifest.name}（$placement$suffix）"
                        else -> "扩展已停用" + if (syncStatus == MutationSyncStatus.OFFLINE_QUEUED) "" else "（${suffix.removePrefix(" · ")}）"
                    }
                } else message = "扩展制品或授权已变更，请刷新后重试"
                refreshSnapshot()
                message?.let(::feedback)
            } catch (stale: IllegalStateException) {
                feedback(stale.message ?: "扩展状态更新失败，请重试")
            }
        }
    }

    fun confirmLocalApproval(record: InstalledPluginRecord) {
        val identity = sync.captureUserPluginWriteIdentity()
        scope.launch {
            try {
                check(snapshot.activeScope == identity.scope) { "账号已切换，请重试" }
                val ok = sync.confirmLocalPluginSettings(
                    platform = platform,
                    artifact = record.identity,
                    identity = identity,
                    expectedSyncVersion = record.syncVersion,
                )
                val syncStatus = if (ok) sync.syncMutationNow() else MutationSyncStatus.OFFLINE_QUEUED
                refreshSnapshot()
                feedback(
                    if (!ok) "扩展制品或授权已变更，请刷新后重试"
                    else if (syncStatus == MutationSyncStatus.SYNCED) "已确认保留本机设置并同步"
                    else if (syncStatus == MutationSyncStatus.FAILED) "已保留本机设置；同步未完成，可下拉重试"
                    else "已确认保留本机设置并加入同步队列",
                )
            } catch (stale: IllegalStateException) {
                refreshSnapshot()
                feedback(stale.message ?: "确认失败，请重试")
            }
        }
    }

    fun dismissPendingCloud(pending: PendingCloudPluginApproval) {
        val identity = sync.captureUserPluginWriteIdentity()
        scope.launch {
            try {
                check(snapshot.activeScope == identity.scope) { "账号已切换，请重试" }
                val ok = sync.dismissPendingCloudPlugin(
                    platform = platform,
                    pluginId = pending.pluginId,
                    version = pending.version,
                    sourceId = pending.sourceId,
                    identity = identity,
                    expectedSignerSha256 = pending.signerSha256,
                    expectedSyncVersion = pending.syncVersion,
                )
                val syncStatus = if (ok) sync.syncMutationNow() else MutationSyncStatus.OFFLINE_QUEUED
                refreshSnapshot()
                feedback(
                    if (!ok) "云端待确认记录已变更，请刷新后重试"
                    else if (syncStatus == MutationSyncStatus.FAILED) "已移除本地记录；同步未完成，可下拉重试"
                    else "已移除云端待确认记录",
                )
            } catch (stale: IllegalStateException) {
                refreshSnapshot()
                feedback(stale.message ?: "移除失败，请重试")
            }
        }
    }

    fun executeInstall(
        entry: StoreCatalogEntry,
        preserveExistingConfig: Boolean = false,
        isUpdate: Boolean = false,
    ) {
        if (installingId != null) return
        val identity = sync.captureUserPluginWriteIdentity()
        val failureLabel = if (isUpdate) "更新失败" else "安装失败"
        scope.launch {
            installingId = entry.item.id
            val msg = try {
                val wasGlobalEnabled = platform.snapshot().globalEnabled
                val candidates = listOf(entry) + entry.fallbackCandidates.filter {
                    it.document.sourceId == entry.document.sourceId && it.item.version == entry.item.version
                }
                val (result, succeededEntry) = withContext(Dispatchers.IO) {
                    installWithCatalogFallbacks(candidates, null) { candidate, _ ->
                        sync.installAccountPlugin(
                            platform = platform,
                            entry = candidate.item.toEntry(candidate.document),
                            customSource = candidate.customSource,
                            identity = identity,
                            preserveExistingConfig = preserveExistingConfig,
                        )
                    }
                }
                when (result) {
                    is PluginInstallResult.Installed -> {
                        val publicUrl = succeededEntry?.publicCatalogUrl
                            ?: candidates.firstOrNull { it.publicCatalogUrl != null }?.publicCatalogUrl
                        if (hasBackend && publicUrl != null) {
                            sync.bestEffortCachePlugin(
                                sourceId = result.manifest.sourceId,
                                pluginId = result.manifest.id,
                                catalogUrl = publicUrl,
                            )
                        }
                        val syncStatus = sync.syncMutationNow()
                        refreshSnapshot()
                        val suffix = formatPluginSyncSuffix(syncStatus)
                        val actionSummary = if (isUpdate) {
                            "已更新至 v${result.manifest.version}"
                        } else {
                            "已安装"
                        }
                        when {
                            !wasGlobalEnabled && platform.snapshot().globalEnabled -> {
                                val enabledAction = if (isUpdate) actionSummary else "${actionSummary}并启用"
                                "${result.manifest.name} $enabledAction（已开启扩展总开关$suffix）"
                            }
                            suffix.isNotEmpty() ->
                                "${result.manifest.name} $actionSummary（${suffix.removePrefix(" · ")}）"
                            else ->
                                "${result.manifest.name} $actionSummary"
                        }
                    }
                    is PluginInstallResult.Failed -> {
                        refreshSnapshot()
                        "$failureLabel：${formatPluginInstallError(result.message)}"
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IllegalArgumentException) {
                "$failureLabel：${failure.message ?: "来源校验未通过"}"
            } catch (_: Exception) {
                "$failureLabel，请检查网络后重试"
            } finally {
                installingId = null
            }
            feedback(msg)
        }
    }

    pendingInstallEntry?.let { entry ->
        AlertDialog(
            onDismissRequest = { pendingInstallEntry = null },
            title = { Text("确认安装「${entry.item.name}」") },
            text = { Text(formatPermissionConfirmCopy(entry.item.name, entry.item.requiredCapabilities)) },
            confirmButton = {
                Button(onClick = {
                    pendingInstallEntry = null
                    executeInstall(entry)
                }) { Text("安装并启用") }
            },
            dismissButton = {
                TextButton(onClick = { pendingInstallEntry = null }) { Text("取消") }
            },
        )
    }

    pendingUpdateTarget?.let { (record, update) ->
        AlertDialog(
            onDismissRequest = { pendingUpdateTarget = null },
            title = { Text("确认更新「${update.entry.item.name}」") },
            text = {
                Text(
                    formatPluginUpdateConfirmCopy(
                        name = update.entry.item.name,
                        currentVersion = record.manifest.version,
                        targetVersion = update.version,
                        addedCapabilities = update.addedCapabilities,
                    )
                )
            },
            confirmButton = {
                Button(onClick = {
                    pendingUpdateTarget = null
                    executeInstall(update.entry, preserveExistingConfig = true, isUpdate = true)
                }) { Text("立即更新") }
            },
            dismissButton = {
                TextButton(onClick = { pendingUpdateTarget = null }) { Text("取消") }
            },
        )
    }

    if (confirmDisableSafeMode) {
        AlertDialog(
            onDismissRequest = { confirmDisableSafeMode = false },
            title = { Text("允许自定义第三方扩展？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("自定义外部来源不由项目审核或保证，并与知序运行在同一应用进程。")
                    Text("确认后可在开发者选项中浏览并安装自定义的第三方来源扩展。")
                }
            },
            confirmButton = {
                Button(onClick = {
                    platform.setSafeMode(false)
                    confirmDisableSafeMode = false
                    refreshSnapshot()
                    feedback("安全模式已关闭")
                }) { Text("确认关闭") }
            },
            dismissButton = { TextButton(onClick = { confirmDisableSafeMode = false }) { Text("保持开启") } },
        )
    }

    uninstallTarget?.let { record ->
        AlertDialog(
            onDismissRequest = { uninstallTarget = null },
            title = { Text("卸载 ${record.manifest.name}？") },
            text = { Text("卸载后该扩展的功能和界面将立即移除。") },
            confirmButton = {
                DestructiveButton("卸载", onClick = {
                    val manifest = record.manifest
                    val identity = sync.captureUserPluginWriteIdentity()
                    uninstallTarget = null
                    scope.launch {
                        try {
                            var pendingWrite: kotlinx.coroutines.Deferred<Unit>? = null
                            sync.withUserPluginWriteIdentity(identity) {
                                platform.uninstall(manifest.id, expectedScope = identity.scope) {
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
                            val syncStatus = sync.syncMutationNow()
                            refreshSnapshot()
                            val suffix = formatPluginSyncSuffix(syncStatus)
                            feedback(if (suffix.isEmpty()) "扩展已卸载" else "扩展已卸载（${suffix.removePrefix(" · ")}）")
                        } catch (stale: IllegalStateException) {
                            feedback(stale.message ?: "扩展卸载失败，请重试")
                        }
                    }
                })
            },
            dismissButton = { TextButton(onClick = { uninstallTarget = null }) { Text("取消") } },
        )
    }

    removeSourceTarget?.let { source ->
        AlertDialog(
            onDismissRequest = { removeSourceTarget = null },
            title = { Text("移除自定义来源 ${source.name}？") },
            text = { Text("移除后将不再从该地址获取目录。") },
            confirmButton = {
                DestructiveButton("移除", onClick = {
                    platform.removeCustomSource(source.id)
                    removeSourceTarget = null
                    feedback("已移除自定义来源")
                })
            },
            dismissButton = { TextButton(onClick = { removeSourceTarget = null }) { Text("取消") } },
        )
    }

    if (showAddSourceDialog) {
        AddCustomPluginSourceDialog(
            existingIds = customSources.mapTo(mutableSetOf()) { it.id },
            connectionConfig = connectionConfig,
            onDismiss = { showAddSourceDialog = false },
            onAdd = { source ->
                platform.addCustomSource(source)
                showAddSourceDialog = false
                feedback("已添加来源：${source.name}")
            },
        )
    }

    previewCatalogEntry?.let { entry ->
        StoreCatalogDetailDialog(
            entry = entry,
            installed = entry.item.id in snapshot.installed.map { it.manifest.id },
            onInstall = {
                previewCatalogEntry = null
                pendingInstallEntry = entry
            },
            onDismiss = { previewCatalogEntry = null },
        )
    }

    if (showSecuritySheet) {
        ModalBottomSheet(
            onDismissRequest = { showSecuritySheet = false },
            containerColor = InkTone.raised,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("扩展选项", style = MaterialTheme.typography.titleLarge)
                PluginCard {
                    PluginSwitchRow("扩展总开关", "关闭后所有已安装扩展停止生效", snapshot.globalEnabled) {
                        platform.setGlobalEnabled(it)
                        refreshSnapshot()
                        if (it && hasBackend) sync.coordinator.refresh(userInitiated = false)
                        feedback(if (it) "扩展已开启" else "扩展已关闭")
                    }
                    HorizontalDivider()
                    PluginSwitchRow("安全模式", "开启时仅允许官方精选与已收录的社区扩展", snapshot.safeMode) { enabled ->
                        if (enabled) {
                            platform.setSafeMode(true)
                            refreshSnapshot()
                            feedback("安全模式已开启")
                        } else {
                            confirmDisableSafeMode = true
                        }
                    }
                }
                PluginCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { developerOptionsExpanded = !developerOptionsExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("开发者选项", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text("自定义外部目录地址与签名指纹", style = InkText.caption, color = InkTone.soft)
                        }
                        Icon(
                            imageVector = if (developerOptionsExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription = if (developerOptionsExpanded) "收起开发者选项" else "展开开发者选项",
                            tint = InkTone.soft,
                        )
                    }
                    if (developerOptionsExpanded) {
                        HorizontalDivider()
                        RepositoryRow("官方扩展目录", "查看个人后端中的官方目录") {
                            platform.selectThirdPartySource(null)
                            showSecuritySheet = false
                            onOpenRepository(PluginSourceType.OFFICIAL)
                        }
                        if (!snapshot.safeMode) {
                            RepositoryRow("第三方扩展目录", "查看个人后端中的第三方目录") {
                                platform.selectThirdPartySource(null)
                                showSecuritySheet = false
                                onOpenRepository(PluginSourceType.THIRD_PARTY)
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("自定义外部来源", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            OutlinedButton(onClick = { showAddSourceDialog = true }) { Text("添加来源") }
                        }
                        if (customSources.isEmpty()) {
                            Text("暂无自定义外部来源。", style = MaterialTheme.typography.bodySmall, color = InkTone.soft)
                        } else {
                            customSources.forEach { source ->
                                CustomSourceCard(
                                    source = source,
                                    safeMode = snapshot.safeMode,
                                    onBrowse = {
                                        platform.selectThirdPartySource(source.id)
                                        showSecuritySheet = false
                                        onOpenRepository(PluginSourceType.THIRD_PARTY)
                                    },
                                    onRemove = { removeSourceTarget = source },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val installedById = snapshot.installed.associateBy { it.manifest.id }
    val updatesByPluginId = snapshot.installed
        .asSequence()
        .filterNot { it.cloudUpdateNeedsApproval }
        .mapNotNull { record ->
            resolveInstalledPluginUpdate(record, storeEntries)?.let { record.manifest.id to it }
        }
        .toMap()
    val pendingCloudIds = snapshot.pendingCloudApprovals.mapTo(mutableSetOf()) { it.pluginId }
    val matchingInstalled = snapshot.installed.filter { record ->
        query.isBlank() ||
            record.manifest.name.contains(query, ignoreCase = true) ||
            record.manifest.description.contains(query, ignoreCase = true)
    }
    val matchingPendingCloud = snapshot.pendingCloudApprovals.filter { pending ->
        query.isBlank() ||
            pending.pluginId.contains(query, ignoreCase = true) ||
            pending.sourceId.contains(query, ignoreCase = true)
    }
    val matchingAvailable = storeEntries.filter { entry ->
        entry.item.id !in installedById &&
            (query.isBlank() ||
                entry.item.name.contains(query, ignoreCase = true) ||
                entry.item.description.contains(query, ignoreCase = true))
    }

    Scaffold(
        modifier = Modifier.orivaAtmosphere(PageAtmosphere.QUIET),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                title = { Text("扩展商店") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") } },
                actions = {
                    TextButton(onClick = { showSecuritySheet = true }) {
                        Icon(Icons.Outlined.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("选项")
                    }
                },
            )
        },
        snackbarHost = { InkSnackbarHost(snackbar) },
    ) { padding ->
        SyncRefreshHost(
            running = syncState.running,
            error = syncState.error,
            onRefresh = {
                scope.launch { loadStoreCatalog() }
                sync.coordinator.refresh()
            },
            modifier = Modifier.fillMaxSize().padding(padding),
            loginRequired = syncState.loginRequired,
            errorEventKey = "${com.oriva.app.api.TokenStore.userId}:${syncState.attempts}:plugin-store",
        ) { _ ->
        LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = 20.dp),
            contentPadding = PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("搜索扩展功能") },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) { Icon(Icons.Filled.Close, contentDescription = "清空") }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item {
                ChoiceChips(
                    options = listOf(
                        StoreTab.ALL to "全部",
                        StoreTab.INSTALLED to "已安装",
                        StoreTab.AVAILABLE to "可安装",
                    ),
                    selected = selectedTab,
                    onSelect = { selectedTab = it },
                )
            }
            if (updatesByPluginId.isNotEmpty() && selectedTab != StoreTab.AVAILABLE) {
                item {
                    PresentationCard {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SettingsGlyph("新", InkHue.amber, size = 36.dp)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("发现 ${updatesByPluginId.size} 个扩展有新版本", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text("在下方已安装卡片中点击即可平滑更新", style = InkText.caption, color = InkTone.soft)
                            }
                        }
                    }
                }
            }
            if (!snapshot.globalEnabled && snapshot.installed.isNotEmpty()) {
                item {
                    PresentationCard {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("扩展总开关已关闭", style = MaterialTheme.typography.titleSmall)
                                Text("开启后已启用的扩展才会生效", style = InkText.caption, color = InkTone.soft)
                            }
                            TextButton(onClick = {
                                platform.setGlobalEnabled(true)
                                refreshSnapshot()
                                if (hasBackend) sync.coordinator.refresh(userInitiated = false)
                            }) { Text("立即开启") }
                        }
                    }
                }
            }

            when (selectedTab) {
                StoreTab.INSTALLED -> {
                    if (matchingInstalled.isEmpty() && matchingPendingCloud.isEmpty()) {
                        item {
                            UIStatePanel(
                                UiState.EMPTY,
                                if (query.isBlank()) "暂未安装任何扩展，可切换到「可安装」浏览扩展商店" else "未找到匹配的已安装扩展",
                                emptySubject = "扩展",
                            )
                        }
                    } else {
                        installedPluginItems(
                            keyPrefix = "",
                            installed = matchingInstalled,
                            pendingCloud = matchingPendingCloud,
                            snapshot = snapshot,
                            updatesByPluginId = updatesByPluginId,
                            installingId = installingId,
                            onOpenPlugin = onOpenPlugin,
                            onToggle = ::togglePlugin,
                            onConfirmLocal = ::confirmLocalApproval,
                            onRequestUpdate = { record, match -> pendingUpdateTarget = record to match },
                            onUninstall = { uninstallTarget = it },
                            onDismissPendingCloud = ::dismissPendingCloud,
                        )
                    }
                }

                StoreTab.AVAILABLE -> {
                    when {
                        loadingCatalog && storeEntries.isEmpty() -> item { UIStatePanel(UiState.LOADING, "正在获取扩展商店") }
                        catalogError != null -> item {
                            StoreNetworkNotice(catalogError!!) { scope.launch { loadStoreCatalog() } }
                        }
                        matchingAvailable.isEmpty() -> item {
                            UIStatePanel(
                                UiState.EMPTY,
                                if (query.isBlank()) "商店里的扩展均已安装" else "未找到可安装的相关扩展",
                                emptySubject = "扩展",
                            )
                        }
                        else -> items(matchingAvailable, key = { "avail-${it.document.sourceId}-${it.item.id}" }) { entry ->
                            StoreAvailableCard(
                                entry = entry,
                                pendingCloudApproval = entry.item.id in pendingCloudIds,
                                installing = installingId == entry.item.id,
                                actionsEnabled = installingId == null,
                                onInstall = { pendingInstallEntry = entry },
                                onInspect = { previewCatalogEntry = entry },
                            )
                        }
                    }
                }

                StoreTab.ALL -> {
                    if (matchingInstalled.isNotEmpty() || matchingPendingCloud.isNotEmpty()) {
                        item { Text("已安装 (${matchingInstalled.size})", style = InkText.caption, color = InkTone.soft) }
                        installedPluginItems(
                            keyPrefix = "all-",
                            installed = matchingInstalled,
                            pendingCloud = matchingPendingCloud,
                            snapshot = snapshot,
                            updatesByPluginId = updatesByPluginId,
                            installingId = installingId,
                            onOpenPlugin = onOpenPlugin,
                            onToggle = ::togglePlugin,
                            onConfirmLocal = ::confirmLocalApproval,
                            onRequestUpdate = { record, match -> pendingUpdateTarget = record to match },
                            onUninstall = { uninstallTarget = it },
                            onDismissPendingCloud = ::dismissPendingCloud,
                        )
                    }
                    item { Text("发现扩展", style = InkText.caption, color = InkTone.soft) }
                    when {
                        loadingCatalog && storeEntries.isEmpty() -> item { UIStatePanel(UiState.LOADING, "正在获取扩展商店") }
                        catalogError != null -> item {
                            StoreNetworkNotice(catalogError!!) { scope.launch { loadStoreCatalog() } }
                        }
                        matchingAvailable.isEmpty() -> if (matchingInstalled.isEmpty()) {
                            item { UIStatePanel(UiState.EMPTY, if (query.isBlank()) "暂无可用扩展" else "未找到相关扩展", emptySubject = "扩展") }
                        } else {
                            item { Text("商店中其余扩展均已安装", style = InkText.caption, color = InkTone.soft) }
                        }
                        else -> items(matchingAvailable, key = { "all-avail-${it.document.sourceId}-${it.item.id}" }) { entry ->
                            StoreAvailableCard(
                                entry = entry,
                                pendingCloudApproval = entry.item.id in pendingCloudIds,
                                installing = installingId == entry.item.id,
                                actionsEnabled = installingId == null,
                                onInstall = { pendingInstallEntry = entry },
                                onInspect = { previewCatalogEntry = entry },
                            )
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun StoreNetworkNotice(message: String, onRetry: () -> Unit) {
    PresentationCard {
        Text("暂时无法连接扩展商店", style = MaterialTheme.typography.titleMedium)
        Text(message, style = MaterialTheme.typography.bodySmall, color = InkTone.soft)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onRetry) { Text("重试") }
        }
    }
}

@Composable
private fun PendingCloudApprovalCard(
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

private fun LazyListScope.installedPluginItems(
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
private fun StoreInstalledCard(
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
private fun StoreAvailableCard(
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
private fun StoreCatalogDetailDialog(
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginRepositoryScreen(sourceType: PluginSourceType, onBack: () -> Unit) {
    val context = LocalContext.current
    val platform = remember { PluginPlatform.get(context) }
    val sync = remember { AppSync.get(context) }
    val client = remember { PluginCatalogClient() }
    val scope = rememberCoroutineScope()
    var catalog by remember { mutableStateOf<PluginCatalogDocument?>(null) }
    var platformSnapshot by remember { mutableStateOf(platform.snapshot()) }
    LaunchedEffect(platform) { platform.snapshots.collect { platformSnapshot = it } }
    val customSources by platform.customSources.collectAsState()
    val selectedCustomId by platform.selectedThirdPartySourceId.collectAsState()
    val activeCustomSource = if (sourceType == PluginSourceType.THIRD_PARTY) {
        customSources.firstOrNull { it.id == selectedCustomId }
    } else null
    var query by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var installingId by remember { mutableStateOf<String?>(null) }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(sync) {
        sync.pluginWriteError.collect { error ->
            if (error != null && snackbar.showSnackbar(error, actionLabel = "重试") == SnackbarResult.ActionPerformed) {
                sync.retryUserPluginWrites()
            }
        }
    }

    val sourcePath = if (sourceType == PluginSourceType.OFFICIAL) "official" else "third-party"
    val connection by ConnectionStore.state.collectAsState()
    val connectionConfig = connection.config ?: ConnectionConfig.default
    val catalogUrl = activeCustomSource?.catalogUrl ?: connectionConfig.catalogUrl(sourcePath)
    val lanAllowed = activeCustomSource?.lanAllowed ?: connectionConfig.lanAllowed
    val blockedBySafeMode = sourceType == PluginSourceType.THIRD_PARTY && platformSnapshot.safeMode

    suspend fun load() {
        if (blockedBySafeMode) {
            catalog = null
            loadError = null
            loading = false
            return
        }
        loading = true
        val result = withContext(Dispatchers.IO) {
            try {
                val doc = client.fetch(catalogUrl, lanAllowed = lanAllowed)
                if (activeCustomSource != null) {
                    PluginSourcePolicy.validateCatalogForCustomSource(activeCustomSource, doc)
                }
                Result.success(doc)
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { Result.failure(failure) }
        }
        catalog = result.getOrNull()?.takeIf { it.sourceType == sourceType }
        loadError = if (catalog == null) formatPluginNetworkError(result.exceptionOrNull()) else null
        loading = false
    }
    LaunchedEffect(sourceType, catalogUrl, blockedBySafeMode) { load() }
    val visible = catalog?.plugins.orEmpty().filter {
        query.isBlank() || it.name.contains(query, ignoreCase = true) || it.description.contains(query, ignoreCase = true)
    }

    val title = when {
        sourceType == PluginSourceType.OFFICIAL -> "官方扩展目录"
        activeCustomSource != null -> activeCustomSource.name
        else -> "第三方扩展目录"
    }
    PluginScaffold(title = title, onBack = onBack, snackbar = snackbar) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp),
            contentPadding = PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (sourceType == PluginSourceType.THIRD_PARTY) {
                item {
                    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.errorContainer) {
                        Text(
                            "第三方扩展不由项目审核或保证，请确认来源可信。",
                            modifier = Modifier.padding(16.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
                if (customSources.isNotEmpty() && !blockedBySafeMode) {
                    item {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = activeCustomSource == null,
                                onClick = { platform.selectThirdPartySource(null) },
                                label = { Text("内置第三方目录") },
                            )
                            customSources.forEach { custom ->
                                FilterChip(
                                    selected = activeCustomSource?.id == custom.id,
                                    onClick = { platform.selectThirdPartySource(custom.id) },
                                    label = { Text(custom.name) },
                                )
                            }
                        }
                    }
                }
                if (activeCustomSource != null && activeCustomSource.trustedFingerprints.isEmpty()) {
                    item {
                        PersistentStatus(
                            "未配置签名指纹 · 仅目录发现",
                            "当前自定义来源未登记受信任签名指纹，系统不会安装未验证扩展。",
                        )
                    }
                }
            }
            if (blockedBySafeMode) {
                item {
                    UIStatePanel(UiState.EMPTY, "安全模式已开启，已禁止访问自定义第三方目录", emptySubject = "扩展")
                }
            } else {
                item { OutlinedTextField(value = query, onValueChange = { query = it }, label = { Text("搜索扩展") }, modifier = Modifier.fillMaxWidth(), singleLine = true) }
                when {
                    loading -> item { UIStatePanel(UiState.LOADING, "正在读取商店目录") }
                    loadError != null -> item { RepositoryFailurePanel(loadError!!) { scope.launch { load() } } }
                    visible.isEmpty() -> item { UIStatePanel(UiState.EMPTY, if (query.isBlank()) "暂无扩展" else "未找到匹配扩展", emptySubject = "扩展") }
                    else -> item { Text("${visible.size} 个扩展", style = MaterialTheme.typography.labelMedium) }
                }
                val pendingCloudIds = platformSnapshot.pendingCloudApprovals.mapTo(mutableSetOf()) { it.pluginId }
                items(visible, key = { it.id }) { item ->
                    val installed = platformSnapshot.installed.firstOrNull { it.manifest.id == item.id }
                    val presentation = catalogPluginPresentation(
                        isInstalled = installed != null,
                        isEnabled = installed?.enabled == true,
                    )
                    CatalogPluginCard(item, sourceType, presentation, item.id in pendingCloudIds, installingId == item.id, installingId == null) {
                        if (installingId != null) return@CatalogPluginCard
                        val identity = sync.captureUserPluginWriteIdentity()
                        scope.launch {
                            installingId = item.id
                            val message = try {
                                val doc = catalog!!
                                if (activeCustomSource != null) {
                                    PluginSourcePolicy.validateCatalogForCustomSource(activeCustomSource, doc)
                                }
                                val wasGlobalEnabled = platform.snapshot().globalEnabled
                                val result = withContext(Dispatchers.IO) {
                                    sync.installAccountPlugin(platform, item.toEntry(doc), activeCustomSource, identity)
                                }
                                platformSnapshot = platform.snapshot()
                                when (result) {
                                    is PluginInstallResult.Installed -> {
                                        if (!wasGlobalEnabled && platformSnapshot.globalEnabled) {
                                            "${result.manifest.name} 已安装并启用（已开启扩展总开关）"
                                        } else {
                                            "${result.manifest.name} 已安装"
                                        }
                                    }
                                    is PluginInstallResult.Failed -> "安装失败：${formatPluginInstallError(result.message)}"
                                }
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: IllegalArgumentException) { "安装失败：${failure.message ?: "来源校验未通过"}" }
                            catch (_: Exception) { "安装失败，请重试" }
                            finally { installingId = null }
                            snackbar.showSnackbar(message)
                        }
                    }
                }
            }
        }
    }
}

internal data class CatalogPluginPresentation(
    val statusLabel: String,
    val actionLabel: String,
    val installAvailable: Boolean,
)

internal fun catalogPluginPresentation(isInstalled: Boolean, isEnabled: Boolean): CatalogPluginPresentation = when {
    isEnabled -> CatalogPluginPresentation("状态：已启用", "已启用", false)
    isInstalled -> CatalogPluginPresentation("状态：已安装（未启用）", "已安装", false)
    else -> CatalogPluginPresentation("状态：未安装", "下载并安装", true)
}

@Composable
private fun CatalogPluginCard(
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
private fun CustomSourceCard(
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
private fun AddCustomPluginSourceDialog(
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
                    intent = com.oriva.app.security.PermissionIntent.appDetails(context),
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
                        startSettingsActivitySafely(context, com.oriva.app.security.PermissionIntent.appDetails(context))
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

internal fun pluginSourceLabel(sourceType: PluginSourceType): String = when (sourceType) {
    PluginSourceType.OFFICIAL -> "来源：官方"
    PluginSourceType.THIRD_PARTY -> "来源：第三方"
}

@Composable
private fun RepositoryRow(title: String, summary: String, onClick: () -> Unit) {
    PluginCard(Modifier.clickable(onClick = onClick)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "进入")
        }
    }
}

@Composable
private fun PluginSwitchRow(title: String, summary: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    SettingSwitch(title, summary, checked, onCheckedChange)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PluginScaffold(title: String, onBack: () -> Unit, snackbar: SnackbarHostState? = null, content: @Composable (PaddingValues) -> Unit) {
    Scaffold(
        modifier = Modifier.orivaAtmosphere(PageAtmosphere.QUIET),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = { TopAppBar(colors = TopAppBarDefaults.topAppBarColors(containerColor = androidx.compose.ui.graphics.Color.Transparent), title = { Text(title) }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") } }) },
        snackbarHost = { snackbar?.let { InkSnackbarHost(it) } },
        content = content,
    )
}

@Composable
internal fun PluginCard(modifier: Modifier = Modifier, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    PresentationCard(modifier, content)
}
