package com.planlock.app

import android.content.Context
import com.planlock.app.api.ConnectionConfig
import com.planlock.app.api.ConnectionStore
import com.planlock.app.record.RecordStore
import com.planlock.app.record.entity.UserPluginEntity
import com.planlock.app.sync.AppSync
import com.planlock.plugin.CustomPluginSource
import com.planlock.plugin.PluginCatalogClient
import com.planlock.plugin.PluginCatalogDocument
import com.planlock.plugin.PluginCatalogEntry
import com.planlock.plugin.PluginInstallResult
import com.planlock.plugin.PluginPlatform
import com.planlock.plugin.PluginRuntimeRegistry
import com.planlock.plugin.PluginSourcePolicy
import com.planlock.plugin.PluginSourceType
import com.planlock.plugin.PluginStorageProvider
import com.planlock.plugin.PluginTrustAnchors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/**
 * 宿主存储桥接实现：严格绑定当前运行插件 pluginId 与账号 dataScope，写入 Room 并触发增量同步。
 */
class RoomPluginStorageProvider(context: Context) : PluginStorageProvider {
    private val appContext = context.applicationContext
    private val records = RecordStore(appContext)
    private val sync by lazy { AppSync.get(appContext) }

    override fun get(pluginId: String, key: String): String? = runBlocking {
        records.getPluginRecord(pluginId, key)
    }

    override fun set(pluginId: String, key: String, valueJson: String) {
        runBlocking {
            sync.withLocalMutation {
                records.setPluginRecord(pluginId, key, valueJson)
            }
        }
        sync.localChangesCommitted()
    }

    override fun remove(pluginId: String, key: String) {
        runBlocking {
            sync.withLocalMutation {
                records.removePluginRecord(pluginId, key)
            }
        }
        sync.localChangesCommitted()
    }

    override fun list(pluginId: String, prefix: String?): List<Pair<String, String>> = runBlocking {
        records.listPluginRecords(pluginId, prefix)
    }
}

internal data class ResolvedPluginCatalogCandidate(
    val entry: PluginCatalogEntry,
    val customSource: CustomPluginSource? = null,
)

internal data class ReconciledPluginState(
    val version: String,
    val enabled: Boolean,
    val configJson: String? = null,
    val healthy: Boolean = true,
)

/**
 * 处理 Room 合并后的有效 userPlugins 清单与 pluginRecords：
 * - 支持主源下载/验签失败时自动回退公网可信镜像；
 * - 支持已记录插件缺失/损坏自愈重装及版本漂移重装；
 * - 同步 configJson 与启用态至运行期。
 */
internal object PluginSyncBridge {
    suspend fun reconcilePulledUserPlugins(
        context: Context,
        effectivePlugins: List<UserPluginEntity>,
        catalogClient: PluginCatalogClient = PluginCatalogClient(),
        connectionProvider: () -> ConnectionConfig? = { ConnectionStore.state.value.config },
    ): Map<String, String> {
        val platform = PluginPlatform.get(context)
        return reconcileWithHandlers(
            remotePlugins = effectivePlugins,
            installedStates = {
                platform.snapshot().installed.associate { record ->
                    record.manifest.id to ReconciledPluginState(
                        version = record.manifest.version,
                        enabled = record.enabled,
                        configJson = record.configJson,
                        healthy = platform.isArtifactHealthy(record),
                    )
                }
            },
            onSetEnabled = { id, enabled -> platform.setPluginEnabled(id, enabled) },
            onSetConfigJson = { id, configJson -> platform.setPluginConfigJson(id, configJson) },
            onUninstall = { id -> platform.uninstall(id) },
            onInstall = { candidate, enable, configJson ->
                platform.install(
                    entry = candidate.entry,
                    customSource = candidate.customSource,
                    enableAfterInstall = enable,
                    configJson = configJson,
                )
            },
            resolveCandidates = { remote ->
                resolveCatalogCandidates(
                    remote = remote,
                    connection = connectionProvider(),
                    safeMode = platform.snapshot().safeMode,
                    customSources = platform.customSources(),
                    catalogClient = catalogClient,
                )
            },
            onInstallFailed = { id, error -> platform.markInstallFailed(id, error) },
        )
    }

    internal suspend fun reconcileWithHandlers(
        remotePlugins: List<UserPluginEntity>,
        installedStates: () -> Map<String, ReconciledPluginState>,
        onSetEnabled: (String, Boolean) -> Unit,
        onSetConfigJson: (String, String?) -> Unit,
        onUninstall: (String) -> Unit,
        onInstall: (ResolvedPluginCatalogCandidate, Boolean, String?) -> PluginInstallResult,
        resolveCandidates: suspend (UserPluginEntity) -> List<ResolvedPluginCatalogCandidate>,
        onInstallFailed: (String, String) -> Unit = { _, _ -> },
    ): Map<String, String> {
        val installed = installedStates()
        val failures = linkedMapOf<String, String>()
        remotePlugins.forEach { remote ->
            val current = installed[remote.pluginId]
            if (remote.deleted) {
                if (current != null) onUninstall(remote.pluginId)
                return@forEach
            }
            val needsInstallOrRepair = current == null ||
                current.version != remote.pluginVersion ||
                !current.healthy
            if (needsInstallOrRepair) {
                val candidates = resolveCandidates(remote)
                var installedOk = false
                var lastFailure: String? = null
                for (candidate in candidates) {
                    val result = runCatching {
                        onInstall(candidate, remote.enabled, remote.configJson)
                    }.getOrElse { err ->
                        if (err is CancellationException) throw err
                        PluginInstallResult.Failed(err.message ?: "插件安装失败")
                    }
                    if (result is PluginInstallResult.Installed) {
                        installedOk = true
                        break
                    } else if (result is PluginInstallResult.Failed) {
                        lastFailure = result.message
                    }
                }
                if (!installedOk) {
                    val message = lastFailure ?: if (candidates.isEmpty()) {
                        "所有可信目录均未找到可用安装包"
                    } else {
                        "所有来源下载或验签均失败"
                    }
                    failures[remote.pluginId] = message
                    onInstallFailed(remote.pluginId, message)
                }
            } else {
                if (current.configJson != remote.configJson) {
                    onSetConfigJson(remote.pluginId, remote.configJson)
                }
                if (current.enabled != remote.enabled) {
                    onSetEnabled(remote.pluginId, remote.enabled)
                }
            }
        }
        return failures
    }

    internal fun resolveCatalogCandidates(
        remote: UserPluginEntity,
        connection: ConnectionConfig?,
        safeMode: Boolean,
        customSources: List<CustomPluginSource>,
        catalogClient: PluginCatalogClient,
    ): List<ResolvedPluginCatalogCandidate> {
        val candidates = mutableListOf<ResolvedPluginCatalogCandidate>()
        fun addMatching(doc: PluginCatalogDocument?, custom: CustomPluginSource? = null) {
            if (doc == null) return
            val matches = doc.plugins.filter { it.id == remote.pluginId }
            val ordered = matches.sortedByDescending { it.version == remote.pluginVersion }
            ordered.forEach { item ->
                candidates += ResolvedPluginCatalogCandidate(item.toEntry(doc), custom)
            }
        }

        if (connection != null) {
            val sourcePath = if (remote.sourceId == "official") "official" else "third-party"
            val doc = runCatching {
                catalogClient.fetch(connection.catalogUrl(sourcePath), lanAllowed = connection.lanAllowed)
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
            addMatching(doc)
        }

        when (remote.sourceId) {
            "official" -> {
                val doc = runCatching {
                    catalogClient.fetch(
                        url = PluginTrustAnchors.OFFICIAL_PUBLIC_CATALOG_URL,
                        lanAllowed = false,
                        fallbackSourceId = "official",
                        fallbackSourceType = PluginSourceType.OFFICIAL,
                    )
                }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                addMatching(doc)
            }
            "oriva-community-examples" -> {
                val doc = runCatching {
                    catalogClient.fetch(
                        url = PluginTrustAnchors.COMMUNITY_PUBLIC_CATALOG_URL,
                        lanAllowed = false,
                        fallbackSourceId = "oriva-community-examples",
                        fallbackSourceType = PluginSourceType.THIRD_PARTY,
                    )
                }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                addMatching(doc)
            }
            else -> if (!safeMode) {
                val custom = customSources.firstOrNull {
                    it.id == remote.sourceId && it.trustedFingerprints.isNotEmpty()
                }
                if (custom != null) {
                    val doc = runCatching {
                        val fetched = catalogClient.fetch(custom.catalogUrl, lanAllowed = custom.lanAllowed)
                        PluginSourcePolicy.validateCatalogForCustomSource(custom, fetched)
                    }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                    addMatching(doc, custom)
                }
            }
        }

        return candidates.distinctBy {
            Triple(it.entry.manifest.sourceId, it.entry.manifest.version, it.entry.downloadUrl)
        }
    }

    fun onPluginRecordsSynced() {
        PluginRuntimeRegistry.refreshLoadedContributions()
    }
}
