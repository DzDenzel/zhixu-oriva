package com.oriva.feature.settings

import com.oriva.app.api.ConnectionConfig
import com.oriva.app.sync.AppSync
import com.oriva.app.sync.MutationSyncStatus
import com.oriva.plugin.CustomPluginSource
import com.oriva.plugin.InstalledPluginRecord
import com.oriva.plugin.PendingCloudPluginApproval
import com.oriva.plugin.PluginCatalogClient
import com.oriva.plugin.PluginCatalogDocument
import com.oriva.plugin.PluginCatalogItem
import com.oriva.plugin.PluginInstallResult
import com.oriva.plugin.PluginPlatform
import com.oriva.plugin.PluginSourcePolicy
import com.oriva.plugin.PluginSourceType
import com.oriva.plugin.PluginTrustAnchors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class StoreTab(val label: String) {
    ALL("全部"),
    INSTALLED("已安装"),
    AVAILABLE("可安装"),
}

internal data class StoreCatalogEntry(
    val item: PluginCatalogItem,
    val document: PluginCatalogDocument,
    val customSource: CustomPluginSource?,
    val publicCatalogUrl: String? = null,
    val fallbackCandidates: List<StoreCatalogEntry> = emptyList(),
)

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

internal fun pluginSourceLabel(sourceType: PluginSourceType): String = when (sourceType) {
    PluginSourceType.OFFICIAL -> "来源：官方"
    PluginSourceType.THIRD_PARTY -> "来源：第三方"
}

internal fun mergeStoreCatalogEntries(collected: List<StoreCatalogEntry>): List<StoreCatalogEntry> {
    if (collected.isEmpty()) return emptyList()
    val grouped = linkedMapOf<String, MutableList<StoreCatalogEntry>>()
    collected.forEach { entry ->
        grouped.getOrPut(entry.item.id) { mutableListOf() }.add(entry)
    }
    return grouped.values.map { list ->
        val deduped = list
            .distinctBy { Triple(it.document.sourceId, it.item.version, it.item.downloadUrl) }
            .sortedWith { a, b -> comparePluginVersions(b.item.version, a.item.version) }
        val primary = deduped.first()
        primary.copy(fallbackCandidates = deduped.drop(1))
    }
}

internal inline fun installWithCatalogFallbacks(
    candidates: List<StoreCatalogEntry>,
    existingConfigJson: String?,
    installOne: (StoreCatalogEntry, String?) -> PluginInstallResult,
): Pair<PluginInstallResult, StoreCatalogEntry?> {
    var lastFailure: PluginInstallResult.Failed? = null
    candidates.forEach { candidate ->
        if (candidate.customSource != null) {
            PluginSourcePolicy.validateCatalogForCustomSource(candidate.customSource, candidate.document)
        }
        val result = installOne(candidate, existingConfigJson)
        if (result is PluginInstallResult.Installed) {
            return result to candidate
        }
        if (result is PluginInstallResult.Failed) {
            lastFailure = result
        }
    }
    return (lastFailure ?: PluginInstallResult.Failed("未找到可用的安装包")) to null
}

internal suspend fun fetchStoreCatalog(
    client: PluginCatalogClient,
    hasBackend: Boolean,
    connectionConfig: ConnectionConfig,
    safeMode: Boolean,
    customSources: List<CustomPluginSource>,
): Pair<List<StoreCatalogEntry>, String?> {
    val (entries, firstError) = withContext(Dispatchers.IO) {
        val collected = mutableListOf<StoreCatalogEntry>()
        var error: Throwable? = null

        if (hasBackend) {
            runCatching {
                val doc = client.fetch(connectionConfig.catalogUrl("official"), lanAllowed = connectionConfig.lanAllowed)
                if (doc.sourceType == PluginSourceType.OFFICIAL) {
                    doc.plugins.forEach { collected += StoreCatalogEntry(it, doc, null, publicCatalogUrl = null) }
                }
            }.onFailure { if (it is CancellationException) throw it; if (error == null) error = it }

            runCatching {
                val doc = client.fetch(connectionConfig.catalogUrl("third-party"), lanAllowed = connectionConfig.lanAllowed)
                if (doc.sourceType == PluginSourceType.THIRD_PARTY) {
                    doc.plugins.forEach { collected += StoreCatalogEntry(it, doc, null, publicCatalogUrl = null) }
                }
            }.onFailure { if (it is CancellationException) throw it }
        }

        runCatching {
            val doc = client.fetch(
                url = PluginTrustAnchors.OFFICIAL_PUBLIC_CATALOG_URL,
                lanAllowed = false,
                fallbackSourceId = "official",
                fallbackSourceType = PluginSourceType.OFFICIAL,
            )
            if (doc.sourceType == PluginSourceType.OFFICIAL) {
                doc.plugins.forEach {
                    collected += StoreCatalogEntry(it, doc, null, publicCatalogUrl = PluginTrustAnchors.OFFICIAL_PUBLIC_CATALOG_URL)
                }
            }
        }.onFailure { if (it is CancellationException) throw it; if (error == null) error = it }

        runCatching {
            val doc = client.fetch(
                url = PluginTrustAnchors.COMMUNITY_PUBLIC_CATALOG_URL,
                lanAllowed = false,
                fallbackSourceId = "oriva-community-examples",
                fallbackSourceType = PluginSourceType.THIRD_PARTY,
            )
            if (doc.sourceType == PluginSourceType.THIRD_PARTY) {
                doc.plugins.forEach {
                    collected += StoreCatalogEntry(it, doc, null, publicCatalogUrl = PluginTrustAnchors.COMMUNITY_PUBLIC_CATALOG_URL)
                }
            }
        }.onFailure { if (it is CancellationException) throw it }

        if (!safeMode) {
            customSources.forEach { custom ->
                runCatching {
                    val doc = client.fetch(custom.catalogUrl, lanAllowed = custom.lanAllowed)
                    PluginSourcePolicy.validateCatalogForCustomSource(custom, doc)
                    if (doc.sourceType == PluginSourceType.THIRD_PARTY) {
                        doc.plugins.forEach { collected += StoreCatalogEntry(it, doc, custom, publicCatalogUrl = custom.catalogUrl) }
                    }
                }.onFailure { if (it is CancellationException) throw it }
            }
        }
        mergeStoreCatalogEntries(collected) to error
    }
    val errorMessage = if (entries.isEmpty() && firstError != null) formatPluginNetworkError(firstError) else null
    return entries to errorMessage
}

internal suspend fun autoRefreshInstalledPlugins(
    platform: PluginPlatform,
    entries: List<StoreCatalogEntry>,
): List<String> {
    val currentSnapshot = platform.snapshot()
    val refreshTargets = currentSnapshot.installed.mapNotNull { record ->
        if (record.cloudUpdateNeedsApproval) return@mapNotNull null
        val grantedCaps = record.manifest.requiredCapabilities
        val match = entries.firstOrNull { candidate ->
            candidate.item.id == record.manifest.id &&
                candidate.document.sourceId == record.manifest.sourceId &&
                candidate.item.version == record.manifest.version &&
                candidate.item.sha256.isNotBlank() &&
                !candidate.item.sha256.equals(record.sha256, ignoreCase = true) &&
                candidate.item.requiredCapabilities.all { it in grantedCaps }
        } ?: return@mapNotNull null
        record to match
    }
    if (refreshTargets.isEmpty()) return emptyList()
    return withContext(Dispatchers.IO) {
        val names = mutableListOf<String>()
        refreshTargets.forEach { (record, match) ->
            val grantedCaps = record.manifest.requiredCapabilities.toSet()
            val candidates = listOf(match) + match.fallbackCandidates.filter {
                it.document.sourceId == match.document.sourceId &&
                    it.item.version == match.item.version &&
                    it.item.requiredCapabilities.all { cap -> cap in grantedCaps }
            }
            runCatching {
                val (result, _) = installWithCatalogFallbacks(candidates, null) { candidate, _ ->
                    platform.install(
                        entry = candidate.item.toEntry(candidate.document),
                        customSource = candidate.customSource,
                        enableAfterInstall = record.enabled,
                        configJson = record.configJson,
                        expectedScope = currentSnapshot.activeScope,
                        expectedSignerSha256 = record.signerFingerprint,
                        expectedAllowedCapabilities = grantedCaps,
                    )
                }
                if (result is PluginInstallResult.Installed) {
                    names += result.manifest.name
                }
            }.onFailure { if (it is CancellationException) throw it }
        }
        names
    }
}

internal suspend fun toggleInstalledPlugin(
    platform: PluginPlatform,
    sync: AppSync,
    activeScope: String?,
    record: InstalledPluginRecord,
): String {
    val identity = sync.captureUserPluginWriteIdentity()
    val nextEnabled = !record.enabled
    return try {
        check(activeScope == identity.scope) { "账号已切换，请重试" }
        val wasGlobalEnabled = platform.snapshot().globalEnabled
        if (sync.changeInstalledPluginEnabled(platform, record.identity, nextEnabled, identity, updateGlobalEnabled = nextEnabled)) {
            val syncStatus = sync.syncMutationNow()
            val placement = formatPluginPlacementSummary(record.manifest.contributions)
            val suffix = formatPluginSyncSuffix(syncStatus)
            when {
                nextEnabled && !wasGlobalEnabled -> "已启用 ${record.manifest.name}（$placement · 已开启扩展总开关$suffix）"
                nextEnabled -> "已启用 ${record.manifest.name}（$placement$suffix）"
                else -> "扩展已停用" + if (syncStatus == MutationSyncStatus.OFFLINE_QUEUED) "" else "（${suffix.removePrefix(" · ")}）"
            }
        } else {
            "扩展制品或授权已变更，请刷新后重试"
        }
    } catch (stale: IllegalStateException) {
        stale.message ?: "扩展状态更新失败，请重试"
    }
}

internal suspend fun confirmLocalPluginApproval(
    platform: PluginPlatform,
    sync: AppSync,
    activeScope: String?,
    record: InstalledPluginRecord,
): String {
    val identity = sync.captureUserPluginWriteIdentity()
    return try {
        check(activeScope == identity.scope) { "账号已切换，请重试" }
        val ok = sync.confirmLocalPluginSettings(
            platform = platform,
            artifact = record.identity,
            identity = identity,
            expectedSyncVersion = record.syncVersion,
        )
        val syncStatus = if (ok) sync.syncMutationNow() else MutationSyncStatus.OFFLINE_QUEUED
        if (!ok) "扩展制品或授权已变更，请刷新后重试"
        else if (syncStatus == MutationSyncStatus.SYNCED) "已确认保留本机设置并同步"
        else if (syncStatus == MutationSyncStatus.FAILED) "已保留本机设置；同步未完成，可下拉重试"
        else "已确认保留本机设置并加入同步队列"
    } catch (stale: IllegalStateException) {
        stale.message ?: "确认失败，请重试"
    }
}

internal suspend fun dismissPendingCloudApproval(
    platform: PluginPlatform,
    sync: AppSync,
    activeScope: String?,
    pending: PendingCloudPluginApproval,
): String {
    val identity = sync.captureUserPluginWriteIdentity()
    return try {
        check(activeScope == identity.scope) { "账号已切换，请重试" }
        val ok = sync.dismissPendingCloudPlugin(
            platform = platform,
            pluginId = pending.pluginId,
            version = pending.version,
            sourceId = pending.sourceId,
            identity = identity,
            expectedSignerSha256 = pending.signerSha256,
            expectedSyncVersion = pending.syncVersion,
        )
        val syncStatus = if (ok) sync.syncMutationNow() else MutationSyncStatus.OFFLINE_QUEUED
        if (!ok) "云端待确认记录已变更，请刷新后重试"
        else if (syncStatus == MutationSyncStatus.FAILED) "已移除本地记录；同步未完成，可下拉重试"
        else "已移除云端待确认记录"
    } catch (stale: IllegalStateException) {
        stale.message ?: "移除失败，请重试"
    }
}

internal suspend fun executeStorePluginInstall(
    platform: PluginPlatform,
    sync: AppSync,
    hasBackend: Boolean,
    entry: StoreCatalogEntry,
    preserveExistingConfig: Boolean = false,
    isUpdate: Boolean = false,
): String {
    val identity = sync.captureUserPluginWriteIdentity()
    val failureLabel = if (isUpdate) "更新失败" else "安装失败"
    return try {
        val wasGlobalEnabled = platform.snapshot().globalEnabled
        val candidates = listOf(entry) + entry.fallbackCandidates.filter {
            it.document.sourceId == entry.document.sourceId && it.item.version == entry.item.version
        }
        val (result, succeededEntry) = withContext(Dispatchers.IO) {
            installWithCatalogFallbacks(candidates, null) { candidate, _ ->
                sync.installAccountPlugin(
                    platform = platform,
                    entry = candidate.item.toEntry(candidate.document),
                    customSource = candidate.customSource,
                    identity = identity,
                    preserveExistingConfig = preserveExistingConfig,
                )
            }
        }
        when (result) {
            is PluginInstallResult.Installed -> {
                val publicUrl = succeededEntry?.publicCatalogUrl
                    ?: candidates.firstOrNull { it.publicCatalogUrl != null }?.publicCatalogUrl
                if (hasBackend && publicUrl != null) {
                    sync.bestEffortCachePlugin(
                        sourceId = result.manifest.sourceId,
                        pluginId = result.manifest.id,
                        catalogUrl = publicUrl,
                    )
                }
                val syncStatus = sync.syncMutationNow()
                val suffix = formatPluginSyncSuffix(syncStatus)
                val actionSummary = if (isUpdate) {
                    "已更新至 v${result.manifest.version}"
                } else {
                    "已安装"
                }
                when {
                    !wasGlobalEnabled && platform.snapshot().globalEnabled -> {
                        val enabledAction = if (isUpdate) actionSummary else "${actionSummary}并启用"
                        "${result.manifest.name} $enabledAction（已开启扩展总开关$suffix）"
                    }
                    suffix.isNotEmpty() ->
                        "${result.manifest.name} $actionSummary（${suffix.removePrefix(" · ")}）"
                    else ->
                        "${result.manifest.name} $actionSummary"
                }
            }
            is PluginInstallResult.Failed -> "$failureLabel：${formatPluginInstallError(result.message)}"
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalArgumentException) {
        "$failureLabel：${failure.message ?: "来源校验未通过"}"
    } catch (_: Exception) {
        "$failureLabel，请检查网络后重试"
    }
}

internal suspend fun uninstallInstalledPlugin(
    platform: PluginPlatform,
    sync: AppSync,
    record: InstalledPluginRecord,
): String {
    val manifest = record.manifest
    val identity = sync.captureUserPluginWriteIdentity()
    return try {
        var pendingWrite: Deferred<Unit>? = null
        sync.withUserPluginWriteIdentity(identity) {
            platform.uninstall(manifest.id, expectedScope = identity.scope) {
                pendingWrite = sync.recordUserPluginChangePersistent(
                    pluginId = manifest.id,
                    pluginVersion = manifest.version,
                    sourceId = manifest.sourceId,
                    enabled = false,
                    deleted = true,
                    identity = identity,
                )
            }
        }
        pendingWrite?.await()
        val syncStatus = sync.syncMutationNow()
        val suffix = formatPluginSyncSuffix(syncStatus)
        if (suffix.isEmpty()) "扩展已卸载" else "扩展已卸载（${suffix.removePrefix(" · ")}）"
    } catch (stale: IllegalStateException) {
        stale.message ?: "扩展卸载失败，请重试"
    }
}
