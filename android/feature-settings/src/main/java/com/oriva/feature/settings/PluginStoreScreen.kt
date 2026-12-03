package com.oriva.feature.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.api.ConnectionStore
import com.oriva.app.api.TokenStore
import com.oriva.app.sync.AppSync
import com.oriva.design.ChoiceChips
import com.oriva.design.DestructiveButton
import com.oriva.design.InkHue
import com.oriva.design.InkSnackbarHost
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.PageAtmosphere
import com.oriva.design.PresentationCard
import com.oriva.design.SettingSwitch
import com.oriva.design.SettingsGlyph
import com.oriva.design.SyncRefreshHost
import com.oriva.design.UIStatePanel
import com.oriva.design.UiState
import com.oriva.design.orivaAtmosphere
import com.oriva.plugin.CustomPluginSource
import com.oriva.plugin.InstalledPluginRecord
import com.oriva.plugin.PendingCloudPluginApproval
import com.oriva.plugin.PluginCatalogClient
import com.oriva.plugin.PluginPlatform
import com.oriva.plugin.PluginPlatformSnapshot
import com.oriva.plugin.PluginSourceType
import kotlinx.coroutines.launch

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
        val (entries, errorMessage) = fetchStoreCatalog(client, hasBackend, connectionConfig, snapshot.safeMode, customSources)
        storeEntries = entries
        catalogError = errorMessage
        loadingCatalog = false

        val refreshedNames = autoRefreshInstalledPlugins(platform, entries)
        if (refreshedNames.isNotEmpty()) {
            refreshSnapshot()
            feedback("已自动更新：${refreshedNames.joinToString("、")}")
        }
    }

    LaunchedEffect(hasBackend, connectionConfig.pluginsCatalogUrl, snapshot.safeMode, customSources) {
        if (hasBackend) sync.coordinator.refresh(userInitiated = false)
        loadStoreCatalog()
    }

    fun togglePlugin(record: InstalledPluginRecord) {
        scope.launch {
            val msg = toggleInstalledPlugin(platform, sync, snapshot.activeScope, record)
            refreshSnapshot()
            feedback(msg)
        }
    }

    fun confirmLocalApproval(record: InstalledPluginRecord) {
        scope.launch {
            val msg = confirmLocalPluginApproval(platform, sync, snapshot.activeScope, record)
            refreshSnapshot()
            feedback(msg)
        }
    }

    fun dismissPendingCloud(pending: PendingCloudPluginApproval) {
        scope.launch {
            val msg = dismissPendingCloudApproval(platform, sync, snapshot.activeScope, pending)
            refreshSnapshot()
            feedback(msg)
        }
    }

    fun executeInstall(
        entry: StoreCatalogEntry,
        preserveExistingConfig: Boolean = false,
        isUpdate: Boolean = false,
    ) {
        if (installingId != null) return
        scope.launch {
            installingId = entry.item.id
            val msg = try {
                executeStorePluginInstall(platform, sync, hasBackend, entry, preserveExistingConfig, isUpdate)
            } finally {
                refreshSnapshot()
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
                    uninstallTarget = null
                    scope.launch {
                        val msg = uninstallInstalledPlugin(platform, sync, record)
                        refreshSnapshot()
                        feedback(msg)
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
        PluginSecuritySheet(
            snapshot = snapshot,
            customSources = customSources,
            developerOptionsExpanded = developerOptionsExpanded,
            onToggleDeveloperOptions = { developerOptionsExpanded = !developerOptionsExpanded },
            onDismiss = { showSecuritySheet = false },
            onToggleGlobalEnabled = {
                platform.setGlobalEnabled(it)
                refreshSnapshot()
                if (it && hasBackend) sync.coordinator.refresh(userInitiated = false)
                feedback(if (it) "扩展已开启" else "扩展已关闭")
            },
            onToggleSafeMode = { enabled ->
                if (enabled) {
                    platform.setSafeMode(true)
                    refreshSnapshot()
                    feedback("安全模式已开启")
                } else {
                    confirmDisableSafeMode = true
                }
            },
            onOpenOfficialRepo = {
                platform.selectThirdPartySource(null)
                showSecuritySheet = false
                onOpenRepository(PluginSourceType.OFFICIAL)
            },
            onOpenThirdPartyRepo = {
                platform.selectThirdPartySource(null)
                showSecuritySheet = false
                onOpenRepository(PluginSourceType.THIRD_PARTY)
            },
            onAddSource = { showAddSourceDialog = true },
            onBrowseCustomSource = { source ->
                platform.selectThirdPartySource(source.id)
                showSecuritySheet = false
                onOpenRepository(PluginSourceType.THIRD_PARTY)
            },
            onRemoveCustomSource = { removeSourceTarget = it },
        )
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
            errorEventKey = "${TokenStore.userId}:${syncState.attempts}:plugin-store",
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PluginSecuritySheet(
    snapshot: PluginPlatformSnapshot,
    customSources: List<CustomPluginSource>,
    developerOptionsExpanded: Boolean,
    onToggleDeveloperOptions: () -> Unit,
    onDismiss: () -> Unit,
    onToggleGlobalEnabled: (Boolean) -> Unit,
    onToggleSafeMode: (Boolean) -> Unit,
    onOpenOfficialRepo: () -> Unit,
    onOpenThirdPartyRepo: () -> Unit,
    onAddSource: () -> Unit,
    onBrowseCustomSource: (CustomPluginSource) -> Unit,
    onRemoveCustomSource: (CustomPluginSource) -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = InkTone.raised,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("扩展选项", style = MaterialTheme.typography.titleLarge)
            PluginCard {
                PluginSwitchRow("扩展总开关", "关闭后所有已安装扩展停止生效", snapshot.globalEnabled, onToggleGlobalEnabled)
                HorizontalDivider()
                PluginSwitchRow("安全模式", "开启时仅允许官方精选与已收录的社区扩展", snapshot.safeMode, onToggleSafeMode)
            }
            PluginCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onToggleDeveloperOptions),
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
                    RepositoryRow("官方扩展目录", "查看个人后端中的官方目录", onOpenOfficialRepo)
                    if (!snapshot.safeMode) {
                        RepositoryRow("第三方扩展目录", "查看个人后端中的第三方目录", onOpenThirdPartyRepo)
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("自定义外部来源", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        OutlinedButton(onClick = onAddSource) { Text("添加来源") }
                    }
                    if (customSources.isEmpty()) {
                        Text("暂无自定义外部来源。", style = MaterialTheme.typography.bodySmall, color = InkTone.soft)
                    } else {
                        customSources.forEach { source ->
                            CustomSourceCard(
                                source = source,
                                safeMode = snapshot.safeMode,
                                onBrowse = { onBrowseCustomSource(source) },
                                onRemove = { onRemoveCustomSource(source) },
                            )
                        }
                    }
                }
            }
        }
    }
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
internal fun PluginSwitchRow(title: String, summary: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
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
internal fun PluginCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    PresentationCard(modifier, content)
}
