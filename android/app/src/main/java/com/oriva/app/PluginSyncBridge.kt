package com.oriva.app

import android.content.Context
import com.oriva.app.api.BuiltInPluginSigners
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.api.ConnectionStore
import com.oriva.app.record.RecordStore
import com.oriva.app.record.entity.UserPluginEntity
import com.oriva.app.sync.AppSync
import com.oriva.plugin.CustomPluginSource
import com.oriva.plugin.PluginAccountState
import com.oriva.plugin.PluginArtifactIdentity
import com.oriva.plugin.PluginCapability
import com.oriva.plugin.PluginCatalogClient
import com.oriva.plugin.PluginCatalogDocument
import com.oriva.plugin.PluginCatalogEntry
import com.oriva.plugin.PluginInstallResult
import com.oriva.plugin.PluginManifest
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
class RoomPluginStorageProvider(
    context: Context,
    private val boundScope: String,
    private val artifact: PluginArtifactIdentity,
    private val isCurrent: () -> Boolean,
) : PluginStorageProvider {
    private val appContext = context.applicationContext
    private val records = RecordStore(appContext)
    private val sync by lazy { AppSync.get(appContext) }

    private fun scopedStore(pluginId: String): RecordStore {
        val current = records.currentScope()
        check(boundScope == current && artifact.pluginId == pluginId && isCurrent()) { "Plugin account or artifact changed" }
        return records.forScope(boundScope)
    }

    override fun get(pluginId: String, key: String): String? = runBlocking {
        scopedStore(pluginId).getPluginRecord(artifact.dataNamespace, key).also { check(isCurrent()) }
    }

    override fun set(pluginId: String, key: String, valueJson: String) = runBlocking {
        sync.withLocalMutation {
            scopedStore(pluginId).setPluginRecord(artifact.dataNamespace, key, valueJson)
            sync.localChangesCommitted()
        }
    }

    override fun remove(pluginId: String, key: String) = runBlocking {
        sync.withLocalMutation {
            scopedStore(pluginId).removePluginRecord(artifact.dataNamespace, key)
            sync.localChangesCommitted()
        }
    }

    override fun setWithCommitGate(
        pluginId: String,
        key: String,
        valueJson: String,
        withCommitLock: (() -> Unit) -> Unit,
        commitGate: () -> Unit,
    ) = runBlocking {
        sync.withLocalMutation {
            scopedStore(pluginId).setPluginRecordWithCommitGate(
                pluginId = artifact.dataNamespace,
                recordKey = key,
                payloadJson = valueJson,
                withCommitLock = withCommitLock,
                commitGate = commitGate,
            )
            sync.localChangesCommitted()
        }
    }

    override fun removeWithCommitGate(
        pluginId: String,
        key: String,
        withCommitLock: (() -> Unit) -> Unit,
        commitGate: () -> Unit,
    ) = runBlocking {
        sync.withLocalMutation {
            scopedStore(pluginId).removePluginRecordWithCommitGate(
                pluginId = artifact.dataNamespace,
                recordKey = key,
                withCommitLock = withCommitLock,
                commitGate = commitGate,
            )
            sync.localChangesCommitted()
        }
    }

    override fun list(pluginId: String, prefix: String?): List<Pair<String, String>> = runBlocking {
        scopedStore(pluginId).listPluginRecords(artifact.dataNamespace, prefix).also { check(isCurrent()) }
    }
}

internal data class ResolvedPluginCatalogCandidate(
    val entry: PluginCatalogEntry,
    val customSource: CustomPluginSource? = null,
)

internal data class ReconciledPluginState(
    val sourceId: String,
    val version: String,
    val healthy: Boolean = true,
    val signerSha256: String? = null,
    val sha256: String? = null,
    val requiredCapabilities: Set<PluginCapability>? = null,
)

internal fun UserPluginEntity.toPluginAccountState() =
    PluginAccountState(sourceId, pluginVersion, enabled, configJson, deleted = deleted, signerSha256 = signerSha256,
        cloudUpdateNeedsApproval = cloudUpdateNeedsApproval, syncVersion = syncVersion)

private fun UserPluginEntity.matches(manifest: PluginManifest): Boolean =
    pluginId == manifest.id && sourceId == manifest.sourceId && pluginVersion == manifest.version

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
                        sourceId = record.manifest.sourceId,
                        version = record.manifest.version,
                        healthy = platform.isArtifactHealthy(record),
                        signerSha256 = record.signerFingerprint,
                        sha256 = record.sha256,
                        requiredCapabilities = record.manifest.requiredCapabilities.toSet(),
                    )
                }
            },
            onApply = { remote ->
                val id = remote.pluginId
                commit(id) { platform.updateAccountState(id, remote.toPluginAccountState(), capturedEpochs.getValue(id)) }
            },
            onUninstall = { id ->
                commit(id) { platform.uninstall(id, expectedIntentEpoch = capturedEpochs.getValue(id)) }
            },
            onInstall = { candidate, enable, configJson ->
                val id = candidate.entry.manifest.id
                val existingAllowed = platform.installedPlugin(id)
                    ?.takeIf { it.manifest.sourceId == candidate.entry.manifest.sourceId && it.manifest.version == candidate.entry.manifest.version }
                    ?.manifest?.requiredCapabilities?.toSet()
                platform.install(
                    entry = candidate.entry,
                    customSource = candidate.customSource,
                    enableAfterInstall = enable,
                    configJson = configJson,
                    expectedIntentEpoch = capturedEpochs.getValue(id),
                    expectedSignerSha256 = projection.getValue(id).signerSha256,
                    expectedAllowedCapabilities = existingAllowed,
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
        onApply: suspend (UserPluginEntity) -> Unit,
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
            onApply(remote)
            if (!fresh()) return@forEach
            val current = installedState(remote.pluginId)
            if (remote.deleted) {
                if (current != null && fresh()) onUninstall(remote.pluginId)
                return@forEach
            }
            if (remote.signerSha256 == null) {
                val message = "扩展签名尚未授权，请从可信来源重新安装"
                failures[remote.pluginId] = message
                if (fresh()) onInstallFailed(remote.pluginId, message)
                return@forEach
            }
            val sameIdentity = current != null &&
                current.sourceId == remote.sourceId &&
                current.version == remote.pluginVersion
            val allowedCaps = if (sameIdentity) current?.requiredCapabilities else null
            val needsInstallOrRepair = current == null ||
                current.sourceId != remote.sourceId ||
                current.version != remote.pluginVersion ||
                current.signerSha256 != remote.signerSha256 ||
                !current.healthy
            if (needsInstallOrRepair) {
                val candidates = resolveCandidates(remote).filter { candidate ->
                    allowedCaps == null || candidate.entry.manifest.requiredCapabilities.all { it in allowedCaps }
                }
                if (!fresh()) return@forEach
                var installedOk = false
                var abortedStale = false
                var lastFailure: String? = null
                for (candidate in candidates) {
                    if (!remote.matches(candidate.entry.manifest)) continue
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
                    val capsAllowed = allowedCaps == null ||
                        (result is PluginInstallResult.Installed && result.manifest.requiredCapabilities.all { it in allowedCaps })
                    if (result is PluginInstallResult.Installed &&
                        capsAllowed &&
                        remote.matches(result.manifest) && result.signerFingerprint == remote.signerSha256) {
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
            } else if (!remote.cloudUpdateNeedsApproval && !current.sha256.isNullOrBlank()) {
                val candidates = resolveCandidates(remote).filter { candidate ->
                    remote.matches(candidate.entry.manifest) &&
                        candidate.entry.sha256.isNotBlank() &&
                        !candidate.entry.sha256.equals(current.sha256, ignoreCase = true) &&
                        (allowedCaps == null || candidate.entry.manifest.requiredCapabilities.all { it in allowedCaps })
                }
                for (candidate in candidates) {
                    if (!fresh()) break
                    val result = runCatching {
                        onInstall(candidate, remote.enabled, remote.configJson)
                    }.getOrElse { err ->
                        if (err is CancellationException) throw err
                        PluginInstallResult.Failed(err.message ?: "插件更新失败")
                    }
                    val capsAllowed = allowedCaps == null ||
                        (result is PluginInstallResult.Installed && result.manifest.requiredCapabilities.all { it in allowedCaps })
                    if (result is PluginInstallResult.Installed &&
                        capsAllowed &&
                        remote.matches(result.manifest) && result.signerFingerprint == remote.signerSha256) {
                        break
                    }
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
        val isBuiltInSource = remote.sourceId in BuiltInPluginSigners.bySource
        val custom = if (isBuiltInSource || PluginSourcePolicy.isReservedSourceId(remote.sourceId)) {
            null
        } else {
            customSources.firstOrNull {
                !safeMode &&
                    !PluginSourcePolicy.isReservedSourceId(it.id) &&
                    it.id == remote.sourceId &&
                    it.trustedFingerprints.isNotEmpty()
            }
        }
        fun addMatching(doc: PluginCatalogDocument?, custom: CustomPluginSource? = null) {
            if (doc == null || doc.sourceId != remote.sourceId) return
            val signers = custom?.trustedFingerprints ?: PluginTrustAnchors.fingerprintsBySource[doc.sourceId].orEmpty()
            if (remote.signerSha256 !in signers) return
            doc.plugins.filter { it.id == remote.pluginId && it.version == remote.pluginVersion }
                .forEach { item -> candidates += ResolvedPluginCatalogCandidate(item.toEntry(doc), custom) }
        }

        if (connection != null) {
            val sourcePath = if (remote.sourceId == "official") "official" else "third-party"
            val doc = runCatching {
                val fetched = catalogClient.fetch(connection.catalogUrl(sourcePath), lanAllowed = connection.lanAllowed)
                if (custom == null) fetched else PluginSourcePolicy.validateCatalogForCustomSource(custom, fetched)
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
            addMatching(doc, custom)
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
            else -> if (!isBuiltInSource && custom != null) {
                val doc = runCatching {
                    val fetched = catalogClient.fetch(custom.catalogUrl, lanAllowed = custom.lanAllowed)
                    PluginSourcePolicy.validateCatalogForCustomSource(custom, fetched)
                }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                addMatching(doc, custom)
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
