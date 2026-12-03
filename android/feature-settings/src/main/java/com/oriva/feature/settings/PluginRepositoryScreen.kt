package com.oriva.feature.settings

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.api.ConnectionStore
import com.oriva.app.sync.AppSync
import com.oriva.design.PersistentStatus
import com.oriva.design.RepositoryFailurePanel
import com.oriva.design.UIStatePanel
import com.oriva.design.UiState
import com.oriva.plugin.PluginCatalogClient
import com.oriva.plugin.PluginCatalogDocument
import com.oriva.plugin.PluginInstallResult
import com.oriva.plugin.PluginPlatform
import com.oriva.plugin.PluginSourcePolicy
import com.oriva.plugin.PluginSourceType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
