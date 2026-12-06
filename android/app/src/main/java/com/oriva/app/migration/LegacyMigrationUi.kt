package com.oriva.app.migration

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.oriva.app.sync.AppSync
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.orivaBackdrop
import kotlinx.coroutines.launch

/** Full-screen migration wizard shown inside the final `com.planlock.app` bridge update. */
@Composable
internal fun LegacyBridgeScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var summary by remember { mutableStateOf<BridgeLocalSummary?>(null) }
    var newAppInstalled by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    var syncStatus by remember { mutableStateOf<String?>(null) }

    fun refreshState() {
        newAppInstalled = LegacyMigrationManager.isPackageInstalled(context, LegacyBridgeContract.NEW_PACKAGE)
        scope.launch { summary = LegacyMigrationManager.readCurrentSummary(context) }
    }

    LaunchedEffect(Unit) { refreshState() }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshState()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .orivaBackdrop()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("知序已启用全新包名", style = MaterialTheme.typography.headlineSmall, color = InkTone.text)
        Text(
            "本过渡版（com.planlock.app）已保留您的连接、账号与本地数据，并开启同签名安全迁移通道。请按以下三步平滑升级至新版知序 ORIVA（com.oriva.app）：",
            style = MaterialTheme.typography.bodyMedium,
            color = InkTone.soft,
        )

        summary?.let { s ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, InkTone.hairline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("当前本机状态", style = MaterialTheme.typography.titleSmall, color = InkTone.text)
                    Text(
                        "后端：${s.apiBaseUrl ?: "仅本地模式"}",
                        style = InkText.caption,
                        color = InkTone.soft,
                    )
                    Text(
                        "账号状态：${if (s.signedIn) "已登录（可同步云端）" else "未登录 / 游客"}",
                        style = InkText.caption,
                        color = InkTone.soft,
                    )
                    Text(
                        "本地记录：${s.planCount} 项计划 · ${s.journalCount} 条日常 · ${s.pluginCount} 个插件 · ${s.pendingRecordCount} 条待补传",
                        style = InkText.caption,
                        color = InkTone.soft,
                    )
                }
            }
        }

        Button(
            enabled = !syncing,
            onClick = {
                if (syncing) return@Button
                syncing = true
                syncStatus = "正在同步到当前服务器…"
                scope.launch {
                    val result = runCatching {
                        AppSync.get(context).pushPendingRecords()
                        AppSync.get(context).coordinator.refresh(userInitiated = true).join()
                    }
                    syncing = false
                    syncStatus = result.fold(
                        onSuccess = { "同步已完成，可安装或打开新版知序（com.oriva.app）。" },
                        onFailure = { err -> "同步未完成：${err.message ?: "请检查网络或连接配置"}" },
                    )
                    refreshState()
                }
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
        ) {
            Text(if (syncing) "正在同步数据…" else "第一步：先同步本地数据到云端")
        }

        syncStatus?.let { msg ->
            Text(msg, style = InkText.caption, color = InkTone.soft)
        }

        HorizontalDivider(color = InkTone.hairline)

        if (newAppInstalled) {
            Button(
                onClick = { LegacyMigrationManager.launchPackage(context, LegacyBridgeContract.NEW_PACKAGE) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            ) {
                Text("第二步：打开新版知序（com.oriva.app）完成接管")
            }
        } else {
            OutlinedButton(
                onClick = { refreshState() },
                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            ) {
                Text("请安装新版 zhixu-oriva-2.6.0.apk（点击刷新检测）")
            }
        }

        Spacer(Modifier.height(4.dp))

        OutlinedButton(
            onClick = { context.startActivity(LegacyMigrationManager.uninstallPackageIntent(context.packageName)) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text("第三步：新版确认无误后，卸载此旧包名过渡壳")
        }
    }
}

/** Compact card shown inside `com.oriva.app` when legacy `com.planlock.app` is detected on device. */
@Composable
internal fun LegacyUpgradeNoticeCard(
    status: LegacyPackageStatus,
    busy: Boolean,
    message: String?,
    onImportFromBridge: (LegacyBridgeSnapshot) -> Unit,
    onOpenLegacy: () -> Unit,
    onUninstallLegacy: () -> Unit,
) {
    if (status is LegacyPackageStatus.NotInstalled) return
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, InkTone.hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (status) {
                is LegacyPackageStatus.BridgeReady -> {
                    Text("检测到旧版过渡包（${status.versionName}）", style = MaterialTheme.typography.titleSmall, color = InkTone.text)
                    val s = status.snapshot
                    Text(
                        "同签名安全通道已就绪（${s.planCount} 计划 / ${s.journalCount} 日常 / ${s.pluginCount} 插件），可导入后端连接并在本版重新登录同步。",
                        style = InkText.caption,
                        color = InkTone.soft,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = !busy, onClick = { onImportFromBridge(s) }) {
                            Text(if (busy) "正在导入…" else "导入连接并登录")
                        }
                        OutlinedButton(enabled = !busy, onClick = onUninstallLegacy) {
                            Text("卸载旧版")
                        }
                    }
                }
                is LegacyPackageStatus.LegacyWithoutBridge -> {
                    Text("检测到旧版知序（com.planlock.app ${status.versionName}）", style = MaterialTheme.typography.titleSmall, color = InkTone.text)
                    Text(
                        "请先在旧版确认数据已同步云端（或先安装过渡版一键搬迁），在本版登录同一账号后即可安全卸载旧版。",
                        style = InkText.caption,
                        color = InkTone.soft,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = !busy, onClick = onOpenLegacy) {
                            Text("打开旧版")
                        }
                        OutlinedButton(enabled = !busy, onClick = onUninstallLegacy) {
                            Text("卸载旧版")
                        }
                    }
                }
                LegacyPackageStatus.NotInstalled -> Unit
            }
            message?.let { Text(it, style = InkText.caption, color = InkTone.soft) }
        }
    }
}
