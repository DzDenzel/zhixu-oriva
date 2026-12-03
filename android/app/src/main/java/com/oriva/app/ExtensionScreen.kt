package com.oriva.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.oriva.app.sync.AppSync
import com.oriva.design.InkMasthead
import com.oriva.design.InkSnackbarHost
import com.oriva.design.PageAtmosphere
import com.oriva.design.PluginSlotSection
import com.oriva.design.SyncRefreshHost
import com.oriva.design.UIStatePanel
import com.oriva.design.UiState
import com.oriva.design.orivaAtmosphere
import com.oriva.design.rememberPermissionPresentation
import com.oriva.design.rememberPluginPermissionPrompt
import com.oriva.plugin.PluginActionStatus
import com.oriva.plugin.PluginPlatform
import com.oriva.plugin.PluginRuntimeRegistry
import com.oriva.plugin.PluginSlots
import com.oriva.plugin.projectContributions
import com.oriva.plugin.visibleContributions
import kotlinx.coroutines.launch

/**
 * 扩展独立载体页（nav.extension 插槽）：仅在存在活跃扩展贡献时从导航进入，卸载即消失。
 */
@Composable
fun ExtensionScreen(
    onCreatePlanDraft: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val sync = remember { AppSync.get(context) }
    val syncState by sync.coordinator.state.collectAsState()
    val platform = remember { PluginPlatform.get(context) }
    val loadedPlugins by PluginRuntimeRegistry.plugins.collectAsState()
    val contributionRevision by PluginRuntimeRegistry.contributionRevision.collectAsState()
    val granted = rememberPermissionPresentation().granted
    val permissionPrompt = rememberPluginPermissionPrompt()
    val items = remember(loadedPlugins, contributionRevision, granted) {
        visibleContributions(projectContributions(loadedPlugins, PluginSlots.NAV_EXTENSION), granted)
    }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }

    Scaffold(
        modifier = Modifier.orivaAtmosphere(PageAtmosphere.QUIET),
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { InkSnackbarHost(snackbar) },
    ) { padding ->
        SyncRefreshHost(
            running = syncState.running,
            error = syncState.error,
            onRefresh = { sync.coordinator.refresh() },
            modifier = Modifier.padding(padding),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
                contentPadding = PaddingValues(top = 20.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    InkMasthead(eyebrow = "", title = "扩展")
                }
                if (items.isEmpty()) {
                    item {
                        UIStatePanel(UiState.EMPTY, "暂无已启用的扩展界面", onAction = onBack, emptySubject = "扩展")
                    }
                } else {
                    item {
                        PluginSlotSection(
                            items = items,
                            granted = granted,
                            actionsEnabled = !busy,
                            onEvent = { bound, event ->
                                if (!busy) {
                                    busy = true
                                    scope.launch {
                                        try {
                                            val result = PluginRuntimeRegistry.dispatchAction(bound.pluginId, event)
                                            result.draftPlan?.let { draft -> onCreatePlanDraft(draft.title) }
                                            result.message?.takeIf { it.isNotBlank() }?.let { msg ->
                                                snackbar.showSnackbar(msg)
                                            } ?: if (result.status == PluginActionStatus.FAILED_OPEN) {
                                                snackbar.showSnackbar("操作未完成，请稍后重试")
                                            } else Unit
                                        } finally {
                                            busy = false
                                        }
                                    }
                                }
                            },
                            onRequest = { bound, req ->
                                platform.snapshot().installed.firstOrNull { it.manifest.id == bound.pluginId }?.let {
                                    permissionPrompt.request(it.manifest, req)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}
