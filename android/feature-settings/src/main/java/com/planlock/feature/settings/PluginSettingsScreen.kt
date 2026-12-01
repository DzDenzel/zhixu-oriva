package com.planlock.feature.settings

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.planlock.app.api.ConnectionConfig
import com.planlock.app.api.ConnectionStore
import com.planlock.design.ChoiceChips
import com.planlock.design.DestructiveButton
import com.planlock.design.InkHue
import com.planlock.design.InkSnackbarHost
import com.planlock.design.InkText
import com.planlock.design.InkTone
import com.planlock.design.PageAtmosphere
import com.planlock.design.PersistentStatus
import com.planlock.design.PresentationCard
import com.planlock.design.RepositoryFailurePanel
import com.planlock.design.SettingSwitch
import com.planlock.design.SettingsGlyph
import com.planlock.design.SettingsStateTag
import com.planlock.design.UIStatePanel
import com.planlock.design.UiState
import com.planlock.design.planLockAtmosphere
import com.planlock.plugin.CustomPluginSource
import com.planlock.plugin.InstalledPluginRecord
import com.planlock.plugin.PluginCatalogClient
import com.planlock.plugin.PluginCatalogDocument
import com.planlock.plugin.PluginCatalogItem
import com.planlock.plugin.PluginInstallResult
import com.planlock.plugin.PluginPlatform
import com.planlock.plugin.PluginPlatformSnapshot
import com.planlock.plugin.PluginSourcePolicy
import com.planlock.plugin.PluginSourceType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class StoreTab(val label: String) {
    ALL("全部"),
    INSTALLED("已安装"),
    AVAILABLE("可安装"),
}

private data class StoreCatalogEntry(
    val item: PluginCatalogItem,
    val document: PluginCatalogDocument,
    val customSource: CustomPluginSource?,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginSettingsScreen(
    onBack: () -> Unit,
    onOpenRepository: (PluginSourceType) -> Unit,
    onOpenPlugin: (String) -> Unit,
) {
    val context = LocalContext.current
    val platform = remember { PluginPlatform.get(context) }
    val client = remember { PluginCatalogClient() }
    var snapshot by remember { mutableStateOf(platform.snapshot()) }
    LaunchedEffect(platform) { platform.snapshots.collect { snapshot = it } }
    val customSources by platform.customSources.collectAsState()
    val connection by ConnectionStore.state.collectAsState()
    val connectionConfig = connection.config ?: ConnectionConfig.default

    var selectedTab by rememberSaveable { mutableStateOf(StoreTab.ALL) }
    var query by rememberSaveable { mutableStateOf("") }
    var storeEntries by remember { mutableStateOf<List<StoreCatalogEntry>>(emptyList()) }
    var loadingCatalog by remember { mutableStateOf(true) }
    var catalogError by remember { mutableStateOf<String?>(null) }
    var installingId by remember { mutableStateOf<String?>(null) }

    var showSecuritySheet by remember { mutableStateOf(false) }
    var confirmDisableSafeMode by remember { mutableStateOf(false) }
    var showAddSourceDialog by remember { mutableStateOf(false) }
    var removeSourceTarget by remember { mutableStateOf<CustomPluginSource?>(null) }
    var uninstallTarget by remember { mutableStateOf<InstalledPluginRecord?>(null) }
    var previewCatalogEntry by remember { mutableStateOf<StoreCatalogEntry?>(null) }

    val snackbar = remember { SnackbarHostState() }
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
            runCatching {
                val doc = client.fetch(connectionConfig.catalogUrl("official"), lanAllowed = connectionConfig.lanAllowed)
                if (doc.sourceType == PluginSourceType.OFFICIAL) {
                    doc.plugins.forEach { collected += StoreCatalogEntry(it, doc, null) }
                }
            }.onFailure { if (it is CancellationException) throw it; if (error == null) error = it }

            if (!snapshot.safeMode) {
                runCatching {
                    val doc = client.fetch(connectionConfig.catalogUrl("third-party"), lanAllowed = connectionConfig.lanAllowed)
                    if (doc.sourceType == PluginSourceType.THIRD_PARTY) {
                        doc.plugins.forEach { collected += StoreCatalogEntry(it, doc, null) }
                    }
                }.onFailure { if (it is CancellationException) throw it }

                customSources.forEach { custom ->
                    runCatching {
                        val doc = client.fetch(custom.catalogUrl, lanAllowed = custom.lanAllowed)
                        PluginSourcePolicy.validateCatalogForCustomSource(custom, doc)
                        if (doc.sourceType == PluginSourceType.THIRD_PARTY) {
                            doc.plugins.forEach { collected += StoreCatalogEntry(it, doc, custom) }
                        }
                    }.onFailure { if (it is CancellationException) throw it }
                }
            }
            collected.distinctBy { "${it.document.sourceId}:${it.item.id}" } to error
        }
        storeEntries = entries
        catalogError = if (entries.isEmpty() && firstError != null) formatPluginNetworkError(firstError) else null
        loadingCatalog = false
    }

    LaunchedEffect(connectionConfig.pluginsCatalogUrl, snapshot.safeMode, customSources) {
        loadStoreCatalog()
    }

    if (confirmDisableSafeMode) {
        AlertDialog(
            onDismissRequest = { confirmDisableSafeMode = false },
            title = { Text("关闭安全模式？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("项目不审核、不背书，也不保证任何第三方插件源或其中的插件。")
                    Text("第三方插件与知序运行在同一应用进程，当前无法通过技术手段实现进程级隔离。")
                    Text("确认后即可访问、搜索和下载第三方插件，不会再次逐项弹窗确认。")
                }
            },
            confirmButton = {
                Button(onClick = {
                    platform.setSafeMode(false)
                    confirmDisableSafeMode = false
                    refreshSnapshot()
                    feedback("安全模式已关闭")
                }) { Text("理解风险并关闭") }
            },
            dismissButton = { TextButton(onClick = { confirmDisableSafeMode = false }) { Text("保持开启") } },
        )
    }

    uninstallTarget?.let { record ->
        AlertDialog(
            onDismissRequest = { uninstallTarget = null },
            title = { Text("卸载 ${record.manifest.name}？") },
            text = { Text("此扩展的界面贡献与响应将立即停止。") },
            confirmButton = {
                DestructiveButton("卸载", onClick = {
                    platform.uninstall(record.manifest.id)
                    uninstallTarget = null
                    refreshSnapshot()
                    feedback("扩展已卸载")
                })
            },
            dismissButton = { TextButton(onClick = { uninstallTarget = null }) { Text("取消") } },
        )
    }

    removeSourceTarget?.let { source ->
        AlertDialog(
            onDismissRequest = { removeSourceTarget = null },
            title = { Text("移除自定义来源 ${source.name}？") },
            text = { Text("移除后将不再从该地址获取目录，其配置的信任锚也会一并撤销。") },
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
                Text("扩展安全与来源管理", style = MaterialTheme.typography.titleLarge)
                PluginCard {
                    PluginSwitchRow("扩展总开关", "关闭后所有扩展停止接收计划事件", snapshot.globalEnabled) {
                        platform.setGlobalEnabled(it)
                        refreshSnapshot()
                        feedback(if (it) "扩展已开启" else "扩展已关闭")
                    }
                    HorizontalDivider()
                    PluginSwitchRow("安全模式", "开启时仅允许官方签名扩展，停用所有第三方扩展", snapshot.safeMode) { enabled ->
                        if (enabled) {
                            platform.setSafeMode(true)
                            refreshSnapshot()
                            feedback("安全模式已开启")
                        } else {
                            confirmDisableSafeMode = true
                        }
                    }
                }
                RepositoryRow("官方扩展目录", "仅接受官方信任锚签名的扩展") {
                    platform.selectThirdPartySource(null)
                    showSecuritySheet = false
                    onOpenRepository(PluginSourceType.OFFICIAL)
                }
                if (!snapshot.safeMode) {
                    RepositoryRow("第三方扩展目录", "第三方来源不受项目审核或保证") {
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
                    Text("自定义外部来源", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    OutlinedButton(onClick = { showAddSourceDialog = true }) { Text("添加来源") }
                }
                if (customSources.isEmpty()) {
                    Text("暂无自定义外部来源；默认仅使用官方扩展源。", style = MaterialTheme.typography.bodySmall, color = InkTone.soft)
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

    val installedById = snapshot.installed.associateBy { it.manifest.id }
    val matchingInstalled = snapshot.installed.filter { record ->
        query.isBlank() ||
            record.manifest.name.contains(query, ignoreCase = true) ||
            record.manifest.description.contains(query, ignoreCase = true)
    }
    val matchingAvailable = storeEntries.filter { entry ->
        entry.item.id !in installedById &&
            (query.isBlank() ||
                entry.item.name.contains(query, ignoreCase = true) ||
                entry.item.description.contains(query, ignoreCase = true))
    }

    fun installEntry(entry: StoreCatalogEntry) {
        if (installingId != null) return
        scope.launch {
            installingId = entry.item.id
            val msg = try {
                if (entry.customSource != null) {
                    PluginSourcePolicy.validateCatalogForCustomSource(entry.customSource, entry.document)
                }
                val result = withContext(Dispatchers.IO) {
                    platform.install(entry.item.toEntry(entry.document), entry.customSource)
                }
                refreshSnapshot()
                when (result) {
                    is PluginInstallResult.Installed -> "${result.manifest.name} 已安装，可在详情或列表启用"
                    is PluginInstallResult.Failed -> "安装失败：${formatPluginInstallError(result.message)}"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IllegalArgumentException) {
                "安装失败：${failure.message ?: "来源校验未通过"}"
            } catch (_: Exception) {
                "安装失败，请检查网络后重试"
            } finally {
                installingId = null
            }
            feedback(msg)
        }
    }

    Scaffold(
        modifier = Modifier.planLockAtmosphere(PageAtmosphere.QUIET),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                title = { Text("插件与工坊") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") } },
                actions = {
                    TextButton(onClick = { showSecuritySheet = true }) {
                        Icon(Icons.Outlined.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("安全与源")
                    }
                },
            )
        },
        snackbarHost = { InkSnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp),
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
            if (!snapshot.globalEnabled) {
                item {
                    PresentationCard {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("扩展总开关已关闭", style = MaterialTheme.typography.titleSmall)
                                Text("开启后已启用的扩展才会生效", style = InkText.caption, color = InkTone.soft)
                            }
                            TextButton(onClick = { platform.setGlobalEnabled(true); refreshSnapshot() }) { Text("立即开启") }
                        }
                    }
                }
            }

            when (selectedTab) {
                StoreTab.INSTALLED -> {
                    if (matchingInstalled.isEmpty()) {
                        item {
                            UIStatePanel(
                                UiState.EMPTY,
                                if (query.isBlank()) "暂未安装任何扩展，可切换到「可安装」浏览扩展商店" else "未找到匹配的已安装扩展",
                                emptySubject = "扩展",
                            )
                        }
                    } else {
                        items(matchingInstalled, key = { "inst-${it.manifest.id}" }) { record ->
                            StoreInstalledCard(
                                record = record,
                                snapshot = snapshot,
                                onOpen = { onOpenPlugin(record.manifest.id) },
                                onToggle = {
                                    platform.setPluginEnabled(record.manifest.id, !record.enabled)
                                    feedback(if (record.enabled) "扩展已停用" else "已启用 ${record.manifest.name}")
                                    refreshSnapshot()
                                },
                                onUninstall = { uninstallTarget = record },
                            )
                        }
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
                                installing = installingId == entry.item.id,
                                actionsEnabled = installingId == null,
                                onInstall = { installEntry(entry) },
                                onInspect = { previewCatalogEntry = entry },
                            )
                        }
                    }
                }

                StoreTab.ALL -> {
                    if (matchingInstalled.isNotEmpty()) {
                        item { Text("已安装 (${matchingInstalled.size})", style = InkText.caption, color = InkTone.soft) }
                        items(matchingInstalled, key = { "all-inst-${it.manifest.id}" }) { record ->
                            StoreInstalledCard(
                                record = record,
                                snapshot = snapshot,
                                onOpen = { onOpenPlugin(record.manifest.id) },
                                onToggle = {
                                    platform.setPluginEnabled(record.manifest.id, !record.enabled)
                                    feedback(if (record.enabled) "扩展已停用" else "已启用 ${record.manifest.name}")
                                    refreshSnapshot()
                                },
                                onUninstall = { uninstallTarget = record },
                            )
                        }
                    }
                    item { Text("扩展商店", style = InkText.caption, color = InkTone.soft) }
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
                                installing = installingId == entry.item.id,
                                actionsEnabled = installingId == null,
                                onInstall = { installEntry(entry) },
                                onInspect = { previewCatalogEntry = entry },
                            )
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
private fun StoreInstalledCard(
    record: InstalledPluginRecord,
    snapshot: PluginPlatformSnapshot,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
    onUninstall: () -> Unit,
) {
    val suspendedBySafeMode = snapshot.safeMode && record.manifest.sourceType == PluginSourceType.THIRD_PARTY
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
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(record.manifest.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    SettingsStateTag(if (suspendedBySafeMode) "已暂停" else if (active) "已启用" else "未启用", active)
                }
                Text("v${record.manifest.version} · ${if (official) "官方扩展" else "社区扩展"}", style = InkText.caption, color = InkTone.soft)
            }
            Switch(checked = record.enabled, enabled = !suspendedBySafeMode, onCheckedChange = { onToggle() })
        }
        Text(
            record.manifest.description.ifBlank { "查看扩展说明与权限详情" },
            style = MaterialTheme.typography.bodyMedium,
            color = InkTone.soft,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(capSummary, style = InkText.caption, color = InkTone.soft)
        if (suspendedBySafeMode) {
            Text("安全模式已暂停此第三方扩展", style = InkText.caption, color = MaterialTheme.colorScheme.error)
        }
        record.lastError?.let { PersistentStatus("加载异常 · 查看原因", it) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onOpen) { Text("详情与权限") }
            TextButton(onClick = onUninstall) { Text("卸载", color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun StoreAvailableCard(
    entry: StoreCatalogEntry,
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
                val meta = listOfNotNull("v${item.version}", if (official) "官方扩展" else "社区扩展", item.author?.takeIf { it.isNotBlank() }).joinToString(" · ")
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
            item.description.ifBlank { "安装后可在扩展详情中查看使用说明" },
            style = MaterialTheme.typography.bodyMedium,
            color = InkTone.soft,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(capSummary, style = InkText.caption, color = InkTone.soft)
    }
}

@Composable
private fun StoreCatalogDetailDialog(
    entry: StoreCatalogEntry,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val item = entry.item
    val metadata = formatPluginMetadata(item.author, item.license, item.homepage, item.repository)
    var showTech by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(item.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("版本 v${item.version} · ${pluginSourceLabel(entry.document.sourceType)}", style = InkText.caption, color = InkTone.soft)
                Text(item.description.ifBlank { "暂无简介" }, style = MaterialTheme.typography.bodyMedium)
                metadata.author?.let { Text("作者：$it", style = MaterialTheme.typography.bodySmall, color = InkTone.soft) }
                metadata.license?.let { Text("许可证：$it", style = MaterialTheme.typography.bodySmall, color = InkTone.soft) }
                metadata.homepageUrl?.let { url ->
                    Text("主页：$url", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { safeOpenExternalUrl(context, url) })
                }
                metadata.repositoryUrl?.let { url ->
                    Text("源码：$url", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { safeOpenExternalUrl(context, url) })
                }
                Text("所需权限", style = MaterialTheme.typography.titleSmall)
                if (item.requiredCapabilities.isEmpty()) {
                    Text("无需额外系统权限", style = MaterialTheme.typography.bodySmall, color = InkTone.soft)
                } else {
                    item.requiredCapabilities.forEach { cap ->
                        Text("• ${pluginCapabilityLabel(cap)}：${pluginCapabilityExplanation(cap)}", style = MaterialTheme.typography.bodySmall)
                    }
                }
                TextButton(onClick = { showTech = !showTech }) {
                    Text(if (showTech) "收起技术与安全详情" else "查看技术与安全详情")
                }
                if (showTech) {
                    Text(
                        "标识：${item.id}\n协议：v${item.contractVersion}\n来源：${entry.document.sourceId}\n校验码：${item.sha256}",
                        style = MaterialTheme.typography.bodySmall,
                        color = InkTone.soft,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginRepositoryScreen(sourceType: PluginSourceType, onBack: () -> Unit) {
    val context = LocalContext.current
    val platform = remember { PluginPlatform.get(context) }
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
        sourceType == PluginSourceType.OFFICIAL -> "官方扩展商店"
        activeCustomSource != null -> activeCustomSource.name
        else -> "第三方扩展商店"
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
                            "第三方插件不由项目审核、背书或保证，并与知序运行在同一进程，无法实现技术隔离。请自行判断来源可信度。",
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
                                label = { Text("内置第三方仓库") },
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
                            "未配置信任锚 · 仅目录发现",
                            "当前自定义来源未登记受信任签名证书指纹，系统不会跳过签名校验；安装任何未信任签名包都会被安全拒绝。",
                        )
                    }
                }
            }
            if (blockedBySafeMode) {
                item {
                    UIStatePanel(UiState.EMPTY, "安全模式已开启，已禁止访问和下载任意第三方插件源", emptySubject = "插件")
                }
            } else {
                item { OutlinedTextField(value = query, onValueChange = { query = it }, label = { Text("搜索扩展") }, modifier = Modifier.fillMaxWidth(), singleLine = true) }
                when {
                    loading -> item { UIStatePanel(UiState.LOADING, "正在读取商店目录") }
                    loadError != null -> item { RepositoryFailurePanel(loadError!!) { scope.launch { load() } } }
                    visible.isEmpty() -> item { UIStatePanel(UiState.EMPTY, if (query.isBlank()) "暂无扩展" else "未找到匹配扩展", emptySubject = "扩展") }
                    else -> item { Text("${visible.size} 个扩展", style = MaterialTheme.typography.labelMedium) }
                }
                items(visible, key = { it.id }) { item ->
                    val installed = platformSnapshot.installed.firstOrNull { it.manifest.id == item.id }
                    val presentation = catalogPluginPresentation(
                        isInstalled = installed != null,
                        isEnabled = installed?.enabled == true,
                    )
                    CatalogPluginCard(item, sourceType, presentation, installingId == item.id, installingId == null) {
                        if (installingId == null) scope.launch {
                            installingId = item.id
                            val message = try {
                                val doc = catalog!!
                                if (activeCustomSource != null) {
                                    PluginSourcePolicy.validateCatalogForCustomSource(activeCustomSource, doc)
                                }
                                val result = withContext(Dispatchers.IO) {
                                    platform.install(item.toEntry(doc), activeCustomSource)
                                }
                                platformSnapshot = platform.snapshot()
                                when (result) {
                                    is PluginInstallResult.Installed -> "${result.manifest.name} 已安装，默认保持停用"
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
    installing: Boolean,
    actionsEnabled: Boolean,
    onInstall: () -> Unit,
) {
    val metadata = formatPluginMetadata(item.author, item.license, item.homepage, item.repository)
    var showTechDetails by remember { mutableStateOf(false) }
    if (showTechDetails) {
        AlertDialog(
            onDismissRequest = { showTechDetails = false },
            title = { Text("技术与安全详情") },
            text = {
                Text(
                    "插件标识：${item.id}\n协议版本：v${item.contractVersion}\n来源类型：${sourceType.name}\n校验码：${item.sha256}\n能力标识：${item.requiredCapabilities.joinToString { it.name }.ifBlank { "无" }}",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = { TextButton(onClick = { showTechDetails = false }) { Text("关闭") } },
        )
    }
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
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { showTechDetails = true }) { Text("技术与安全详情") }
            Button(onClick = onInstall, enabled = presentation.installAvailable && actionsEnabled) {
                Text(if (installing) "正在下载并校验…" else presentation.actionLabel)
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

    val cameraPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) showScanner = true
        else errorMessage = "未获得相机权限，请直接粘贴目录地址"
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
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                showScanner = true
                            } else {
                                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                            }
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
                TextButton(onClick = { showAdvanced = !showAdvanced }) {
                    Text(if (showAdvanced) "收起高级安全设置" else "高级安全设置（信任锚指纹与来源 ID）")
                }
                if (showAdvanced) {
                    OutlinedTextField(
                        value = sourceIdInput,
                        onValueChange = { sourceIdInput = it; errorMessage = null },
                        label = { Text("来源 ID（配置信任锚时必填）") },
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
                        throw IllegalArgumentException("配置信任锚时请填写来源 ID（须与目录及签名包中的 sourceId 一致）")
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
        modifier = Modifier.planLockAtmosphere(PageAtmosphere.QUIET),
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
