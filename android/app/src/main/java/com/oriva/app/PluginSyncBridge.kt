package com.oriva.app

import android.content.Context
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.api.ConnectionStore
import com.oriva.app.record.RecordStore
import com.oriva.app.record.entity.UserPluginEntity
import com.oriva.app.sync.AppSync
import com.oriva.plugin.CustomPluginSource
import com.oriva.plugin.PluginCatalogClient
import com.oriva.plugin.PluginCatalogDocument
import com.oriva.plugin.PluginCatalogEntry
import com.oriva.plugin.PluginInstallResult
import com.oriva.plugin.PluginPlatform
import com.oriva.plugin.PluginRuntimeRegistry
import com.oriva.plugin.PluginSourcePolicy
import com.oriva.plugin.PluginSourceType
import com.oriva.plugin.PluginStorageProvider
import com.oriva.plugin.PluginTrustAnchors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/**
 * 宿主存储桥接实现：严格绑定当前运行插件 pluginId 与账号 dataScope，写入 Room 并触发增量同步。
 */
class RoomPluginStorageProvider(context: Context, private val boundScope: String? = null) : PluginStorageProvider {
    private val appContext = context.applicationContext
    private val records = RecordStore(appContext)
    private val sync by lazy { AppSync.get(appContext) }

    private fun scopedStore(): RecordStore {
        val current = records.currentScope()
        check(boundScope == null || boundScope == current) { "Plugin account changed" }
        return records.forScope(boundScope ?: current)
    }

    override fun get(pluginId: String, key: String): String? = runBlocking {
        scopedStore().getPluginRecord(pluginId, key)
    }

    override fun set(pluginId: String, key: String, valueJson: String) = runBlocking {
        sync.withLocalMutation {
            scopedStore().setPluginRecord(pluginId, key, valueJson)
            sync.localChangesCommitted()
        }
    }

    override fun remove(pluginId: String, key: String) = runBlocking {
        sync.withLocalMutation {
            scopedStore().removePluginRecord(pluginId, key)
            sync.localChangesCommitted()
        }
    }

    override fun list(pluginId: String, prefix: String?): List<Pair<String, String>> = runBlocking {
        scopedStore().listPluginRecords(pluginId, prefix)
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
        commitIfCurrent: suspend (UserPluginEntity, () -> Unit) -> Unit,
    ): Map<String, String> {
        val platform = PluginPlatform.get(context)
        val capturedEpochs = effectivePlugins.associate { it.pluginId to platform.intentEpoch(it.pluginId) }
        val projection = effectivePlugins.associateBy { it.pluginId }
        suspend fun commit(id: String, write: () -> Unit) =
            commitIfCurrent(checkNotNull(projection[id]), write)

        return reconcileWithHandlers(
            remotePlugins = effectivePlugins,
            installedState = { id ->
                platform.installedPlugin(id)?.let { record ->
                    ReconciledPluginState(
                        version = record.manifest.version,
                        enabled = record.enabled,
                        configJson = record.configJson,
                        healthy = platform.isArtifactHealthy(record),
                    )
                }
            },
            onSetEnabled = { id, enabled ->
                commit(id) { platform.setPluginEnabled(id, enabled, expectedIntentEpoch = capturedEpochs.getValue(id)) }
            },
            onSetConfigJson = { id, configJson ->
                commit(id) { platform.setPluginConfigJson(id, configJson, expectedIntentEpoch = capturedEpochs.getValue(id)) }
            },
            onUninstall = { id ->
                commit(id) { platform.uninstall(id, expectedIntentEpoch = capturedEpochs.getValue(id)) }
            },
            onInstall = { candidate, enable, configJson ->
                val id = candidate.entry.manifest.id
                platform.install(
                    entry = candidate.entry,
                    customSource = candidate.customSource,
                    enableAfterInstall = enable,
                    configJson = configJson,
                    expectedIntentEpoch = capturedEpochs.getValue(id),
                    commitIfCurrent = { write -> commit(id, write) },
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
            onInstallFailed = { id, error ->
                commit(id) { platform.markInstallFailed(id, error, expectedIntentEpoch = capturedEpochs.getValue(id)) }
            },
            readIntentEpoch = { id -> platform.intentEpoch(id) },
            isStillEligible = { id ->
                var eligible = false
                commit(id) { eligible = platform.canReconcile(id, capturedEpochs.getValue(id)) }
                eligible
            },
        )
    }

    internal suspend fun reconcileWithHandlers(
        remotePlugins: List<UserPluginEntity>,
        installedState: (String) -> ReconciledPluginState?,
        onSetEnabled: suspend (String, Boolean) -> Unit,
        onSetConfigJson: suspend (String, String?) -> Unit,
        onUninstall: suspend (String) -> Unit,
        onInstall: suspend (ResolvedPluginCatalogCandidate, Boolean, String?) -> PluginInstallResult,
        resolveCandidates: suspend (UserPluginEntity) -> List<ResolvedPluginCatalogCandidate>,
        onInstallFailed: suspend (String, String) -> Unit = { _, _ -> },
        readIntentEpoch: (String) -> Long = { 0L },
        isStillEligible: suspend (String) -> Boolean = { true },
    ): Map<String, String> {
        val capturedEpochs = remotePlugins.associate { it.pluginId to readIntentEpoch(it.pluginId) }
        val failures = linkedMapOf<String, String>()
        remotePlugins.forEach { remote ->
            val expectedEpoch = capturedEpochs[remote.pluginId] ?: 0L
            suspend fun fresh(): Boolean = readIntentEpoch(remote.pluginId) == expectedEpoch && isStillEligible(remote.pluginId)
            if (!fresh()) return@forEach
            val current = installedState(remote.pluginId)
            if (remote.deleted) {
                if (current != null && fresh()) onUninstall(remote.pluginId)
                return@forEach
            }
            val needsInstallOrRepair = current == null ||
                current.version != remote.pluginVersion ||
                !current.healthy
            if (needsInstallOrRepair) {
                val candidates = resolveCandidates(remote)
                if (!fresh()) return@forEach
                var installedOk = false
                var abortedStale = false
                var lastFailure: String? = null
                for (candidate in candidates) {
                    if (!fresh()) {
                        abortedStale = true
                        break
                    }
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
                if (!installedOk && !abortedStale && fresh()) {
                    val message = lastFailure ?: if (candidates.isEmpty()) {
                        "所有可信目录均未找到可用安装包"
                    } else {
                        "所有来源下载或验签均失败"
                    }
                    failures[remote.pluginId] = message
                    onInstallFailed(remote.pluginId, message)
                }
            } else {
                if (current.configJson != remote.configJson && fresh()) {
                    onSetConfigJson(remote.pluginId, remote.configJson)
                }
                if (current.enabled != remote.enabled && fresh()) {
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
