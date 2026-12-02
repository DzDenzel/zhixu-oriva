package com.planlock.app

import android.content.Context
import com.planlock.app.api.ConnectionConfig
import com.planlock.app.api.ConnectionStore
import com.planlock.app.api.dto.SyncUserPluginView
import com.planlock.app.record.RecordStore
import com.planlock.app.sync.AppSync
import com.planlock.plugin.CustomPluginSource
import com.planlock.plugin.PluginCatalogClient
import com.planlock.plugin.PluginCatalogEntry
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

/**
 * 处理服务端拉取的 userPlugins 清单与 pluginRecords：本地缺失且有可用可信源时静默下载验签安装。
 */
internal object PluginSyncBridge {
    suspend fun reconcilePulledUserPlugins(
        context: Context,
        remotePlugins: List<SyncUserPluginView>,
        catalogClient: PluginCatalogClient = PluginCatalogClient(),
        connectionProvider: () -> ConnectionConfig? = { ConnectionStore.state.value.config },
    ) {
        val platform = PluginPlatform.get(context)
        reconcileWithHandlers(
            remotePlugins = remotePlugins,
            installedIds = { platform.snapshot().installed.associate { it.manifest.id to it.enabled } },
            onSetEnabled = { id, enabled -> platform.setPluginEnabled(id, enabled) },
            onUninstall = { id -> platform.uninstall(id) },
            onInstall = { candidate, enable ->
                platform.install(candidate.entry, candidate.customSource, enableAfterInstall = enable)
            },
            resolveCandidate = { remote ->
                resolveCatalogCandidate(
                    remote = remote,
                    connection = connectionProvider(),
                    safeMode = platform.snapshot().safeMode,
                    customSources = platform.customSources(),
                    catalogClient = catalogClient,
                )
            },
        )
    }

    internal suspend fun reconcileWithHandlers(
        remotePlugins: List<SyncUserPluginView>,
        installedIds: () -> Map<String, Boolean>,
        onSetEnabled: (String, Boolean) -> Unit,
        onUninstall: (String) -> Unit,
        onInstall: (ResolvedPluginCatalogCandidate, Boolean) -> Unit,
        resolveCandidate: suspend (SyncUserPluginView) -> ResolvedPluginCatalogCandidate?,
    ) {
        val installed = installedIds()
        remotePlugins.forEach { remote ->
            val currentEnabled = installed[remote.pluginId]
            if (remote.deleted) {
                if (currentEnabled != null) onUninstall(remote.pluginId)
            } else if (currentEnabled != null) {
                if (currentEnabled != remote.enabled) onSetEnabled(remote.pluginId, remote.enabled)
            } else {
                val candidate = resolveCandidate(remote)
                if (candidate != null) {
                    onInstall(candidate, remote.enabled)
                }
            }
        }
    }

    internal fun resolveCatalogCandidate(
        remote: SyncUserPluginView,
        connection: ConnectionConfig?,
        safeMode: Boolean,
        customSources: List<CustomPluginSource>,
        catalogClient: PluginCatalogClient,
    ): ResolvedPluginCatalogCandidate? {
        if (connection != null) {
            val sourcePath = if (remote.sourceId == "official") "official" else "third-party"
            val doc = runCatching {
                catalogClient.fetch(connection.catalogUrl(sourcePath), lanAllowed = connection.lanAllowed)
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
            val item = doc?.plugins?.firstOrNull { it.id == remote.pluginId }
            if (doc != null && item != null) {
                return ResolvedPluginCatalogCandidate(item.toEntry(doc))
            }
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
                val item = doc?.plugins?.firstOrNull { it.id == remote.pluginId }
                if (doc != null && item != null) return ResolvedPluginCatalogCandidate(item.toEntry(doc))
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
                val item = doc?.plugins?.firstOrNull { it.id == remote.pluginId }
                if (doc != null && item != null) return ResolvedPluginCatalogCandidate(item.toEntry(doc))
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
                    val item = doc?.plugins?.firstOrNull { it.id == remote.pluginId }
                    if (doc != null && item != null) return ResolvedPluginCatalogCandidate(item.toEntry(doc), custom)
                }
            }
        }
        return null
    }

    fun onPluginRecordsSynced() {
        PluginRuntimeRegistry.refreshLoadedContributions()
    }
}
