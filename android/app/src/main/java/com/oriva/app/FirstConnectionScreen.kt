package com.oriva.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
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
import com.oriva.app.migration.LegacyBridgeContract
import com.oriva.app.migration.LegacyMigrationManager
import com.oriva.app.migration.LegacyPackageStatus
import com.oriva.app.migration.LegacyUpgradeNoticeCard
import com.oriva.design.InkTone
import com.oriva.design.orivaBackdrop
import kotlinx.coroutines.launch

/** The choice is committed before process-owned synchronization is admitted. */
@Composable
internal fun FirstConnectionScreen(
    busy: Boolean,
    error: String?,
    onLocal: () -> Unit,
    onConnect: () -> Unit,
    onMigratedFromLegacy: () -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var legacyStatus by remember { mutableStateOf<LegacyPackageStatus>(LegacyPackageStatus.NotInstalled) }
    var migrating by remember { mutableStateOf(false) }
    var migrationNote by remember { mutableStateOf<String?>(null) }
    var showDeployGuide by remember { mutableStateOf(false) }

    if (showDeployGuide) {
        AlertDialog(
            onDismissRequest = { showDeployGuide = false },
            title = { Text("电脑端部署与 Web 门户说明") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("知序自带电脑 Web 门户，打包在同一 Docker 后端镜像内，无需单独安装电脑软件。")
                    Text("1. 先在电脑或服务器安装 Docker，下载 GitHub 仓库源码 ZIP 解压 deploy/ 目录：Windows 运行 install.ps1，Linux / macOS / NAS 运行 sh install.sh。")
                    Text("2. 启动后用电脑浏览器打开初始化页，设置账号和密码并生成二维码。家用局域网通常使用 http://<电脑局域网IP>:8080/，公网服务器须配置 HTTPS 域名（或先通过 SSH 端口转发访问初始化页）。")
                    Text("3. 回到手机点「连接我的后端」，扫描或导入二维码配置后端地址，再用刚才设好的账号和密码登录，即可在手机与电脑 Web 门户之间双端实时同步。")
                    Text("若暂不部署，可先点「仅本地使用」，日后在「设置 → 后端连接 → 部署与域名迁移向导」中生成配置。")
                }
            },
            confirmButton = {
                TextButton(onClick = { showDeployGuide = false }) {
                    Text("我知道了")
                }
            },
        )
    }

    LaunchedEffect(Unit) {
        legacyStatus = LegacyMigrationManager.inspectLegacyPackage(context)
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch { legacyStatus = LegacyMigrationManager.inspectLegacyPackage(context) }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(Modifier.fillMaxSize().orivaBackdrop().windowInsetsPadding(WindowInsets.safeDrawing)
        .verticalScroll(rememberScrollState()).padding(28.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Spacer(Modifier.height(36.dp))
        Text("从这里开始", style = MaterialTheme.typography.headlineLarge, color = InkTone.text)
        Text("先安排好今天。日程、计划和执行记录，都可以保存在这台设备上。",
            style = MaterialTheme.typography.bodyLarge, color = InkTone.soft)
        LegacyUpgradeNoticeCard(
            status = legacyStatus,
            busy = busy || migrating,
            message = migrationNote,
            onImportFromBridge = { snapshot ->
                if (!migrating) scope.launch {
                    migrating = true
                    migrationNote = "正在从旧版知序导入连接与会话…"
                    val result = LegacyMigrationManager.importFromBridge(context, snapshot)
                    migrating = false
                    result.fold(
                        onSuccess = {
                            migrationNote = "导入成功，正在进入知序…"
                            onMigratedFromLegacy()
                        },
                        onFailure = { err ->
                            migrationNote = "迁移失败：${err.message ?: "请检查网络后重试"}"
                        },
                    )
                }
            },
            onOpenLegacy = {
                if (!LegacyMigrationManager.launchPackage(context, LegacyBridgeContract.LEGACY_PACKAGE)) {
                    migrationNote = "未找到旧版启动入口"
                }
            },
            onUninstallLegacy = {
                context.startActivity(LegacyMigrationManager.uninstallPackageIntent(LegacyBridgeContract.LEGACY_PACKAGE))
            },
        )
        Spacer(Modifier.height(8.dp))
        Button(onClick = onLocal, enabled = !busy && !migrating, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Text(if (busy) "正在保存…" else "仅本地使用")
        }
        Text("无需账号。以后可在设置中连接自己的后端。", style = MaterialTheme.typography.bodyMedium, color = InkTone.soft)
        HorizontalDivider(color = InkTone.hairline)
        OutlinedButton(onClick = onConnect, enabled = !busy && !migrating, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Text("连接我的后端")
        }
        Text("已有部署配置？扫码或粘贴配置，连接后使用账号与同步。", style = MaterialTheme.typography.bodyMedium, color = InkTone.soft)
        TextButton(
            onClick = { showDeployGuide = true },
            enabled = !busy && !migrating,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("还没搭后端？查看电脑端部署与 Web 门户说明")
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
    }
}
