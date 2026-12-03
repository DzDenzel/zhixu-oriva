package com.oriva.feature.settings

import com.oriva.app.sync.AppSync
import com.oriva.app.sync.MutationSyncStatus
import com.oriva.plugin.CustomPluginSource
import com.oriva.plugin.PluginAccountState
import com.oriva.plugin.PluginArtifactIdentity
import com.oriva.plugin.PluginCatalogEntry
import com.oriva.plugin.PluginInstallResult
import com.oriva.plugin.PluginPlatform

/** Shared write paths for store cards and details. Room resolves any existing account config. */
suspend fun AppSync.changeInstalledPluginEnabled(
    platform: PluginPlatform,
    artifact: PluginArtifactIdentity,
    enabled: Boolean,
    identity: AppSync.UserPluginWriteIdentity,
    updateGlobalEnabled: Boolean = false,
): Boolean {
    var changed = false
    var pendingWrite: kotlinx.coroutines.Deferred<Unit>? = null
    withUserPluginWriteIdentity(identity) {
        check(platform.snapshot().activeScope == identity.scope)
        changed = platform.setPluginEnabled(artifact, enabled, updateGlobalEnabled, expectedScope = identity.scope) {
            pendingWrite = recordUserPluginChangePersistent(
                artifact.pluginId, artifact.version, artifact.sourceId, enabled,
                identity = identity, signerSha256 = artifact.signerSha256,
            )
        }
    }
    pendingWrite?.await()
    return changed
}

private fun AppSync.UserPluginDurableState.toPluginAccountState() = PluginAccountState(
    sourceId = sourceId,
    version = version,
    enabled = enabled,
    configJson = configJson,
    deleted = deleted,
    signerSha256 = signerSha256,
    cloudUpdateNeedsApproval = cloudUpdateNeedsApproval,
    syncVersion = syncVersion,
)

internal fun formatPluginSyncSuffix(status: MutationSyncStatus): String = when (status) {
    MutationSyncStatus.SYNCED -> " · 已同步"
    MutationSyncStatus.FAILED -> " · 未同步，已保留本机设置"
    MutationSyncStatus.OFFLINE_QUEUED -> ""
}

suspend fun AppSync.confirmLocalPluginSettings(
    platform: PluginPlatform,
    artifact: PluginArtifactIdentity,
    identity: AppSync.UserPluginWriteIdentity,
    expectedSyncVersion: Long? = null,
): Boolean = commitPendingCloudApprovalChange(
    identity = identity,
    pluginId = artifact.pluginId,
    expectedSourceId = artifact.sourceId,
    expectedVersion = artifact.version,
    expectedSignerSha256 = artifact.signerSha256,
    expectedSyncVersion = expectedSyncVersion,
    preparePlatform = {
        check(platform.snapshot().activeScope == identity.scope)
        platform.previewCloudUpdateApproval(
            identity = artifact,
            expectedScope = identity.scope,
            expectedSyncVersion = expectedSyncVersion,
        )?.let { state ->
            AppSync.PendingApprovalWritePlan(
                enabled = state.enabled,
                configJson = state.configJson,
                deleted = false,
                syncVersion = state.syncVersion,
            )
        }
    },
    onCommittedPlatform = { committedSyncVersion, durable ->
        val applied = platform.confirmCloudUpdateApproval(
            identity = artifact,
            expectedScope = identity.scope,
            expectedSyncVersion = committedSyncVersion,
        )
        if (!applied) {
            platform.syncAccountPluginState(
                id = artifact.pluginId,
                state = durable?.toPluginAccountState(),
                expectedScope = identity.scope,
            )
        }
    },
    onRejectedRefreshPlatform = { durable ->
        platform.syncAccountPluginState(
            id = artifact.pluginId,
            state = durable?.toPluginAccountState(),
            expectedScope = identity.scope,
        )
    },
)

suspend fun AppSync.dismissPendingCloudPlugin(
    platform: PluginPlatform,
    pluginId: String,
    version: String,
    sourceId: String,
    identity: AppSync.UserPluginWriteIdentity,
    expectedSignerSha256: String? = null,
    expectedSyncVersion: Long? = null,
): Boolean = commitPendingCloudApprovalChange(
    identity = identity,
    pluginId = pluginId,
    expectedSourceId = sourceId,
    expectedVersion = version,
    expectedSignerSha256 = expectedSignerSha256,
    expectedSyncVersion = expectedSyncVersion,
    preparePlatform = {
        check(platform.snapshot().activeScope == identity.scope)
        platform.previewPendingCloudApproval(
            pluginId = pluginId,
            expectedSourceId = sourceId,
            expectedVersion = version,
            expectedSignerSha256 = expectedSignerSha256,
            expectedSyncVersion = expectedSyncVersion,
            expectedScope = identity.scope,
        )?.let { state ->
            AppSync.PendingApprovalWritePlan(
                enabled = false,
                configJson = null,
                deleted = true,
                syncVersion = state.syncVersion,
            )
        }
    },
    onCommittedPlatform = { committedSyncVersion, durable ->
        val applied = platform.dismissPendingCloudApproval(
            pluginId = pluginId,
            expectedSourceId = sourceId,
            expectedVersion = version,
            expectedSignerSha256 = expectedSignerSha256,
            expectedSyncVersion = committedSyncVersion,
            expectedScope = identity.scope,
        )
        if (!applied) {
            platform.syncAccountPluginState(
                id = pluginId,
                state = durable?.toPluginAccountState(),
                expectedScope = identity.scope,
            )
        }
    },
    onRejectedRefreshPlatform = { durable ->
        platform.syncAccountPluginState(
            id = pluginId,
            state = durable?.toPluginAccountState(),
            expectedScope = identity.scope,
        )
    },
)

suspend fun AppSync.installAccountPlugin(
    platform: PluginPlatform,
    entry: PluginCatalogEntry,
    customSource: CustomPluginSource?,
    identity: AppSync.UserPluginWriteIdentity,
    preserveExistingConfig: Boolean = false,
): PluginInstallResult {
    val manifest = entry.manifest
    val approval = userPluginInstallAuthorization(manifest.id, identity)
    if (approval != null && approval.sourceId != manifest.sourceId) {
        return PluginInstallResult.Failed("请先卸载已授权的扩展，再从新来源安装")
    }
    val config = approval?.takeIf { (it.version == manifest.version || preserveExistingConfig) && it.signerSha256 != null }?.configJson
    var pendingWrite: kotlinx.coroutines.Deferred<Unit>? = null
    return platform.install(
        entry = entry,
        customSource = customSource,
        enableAfterInstall = true,
        configJson = config,
        updateGlobalEnabled = true,
        expectedScope = identity.scope,
        commitIfCurrent = { commit ->
            withUserPluginInstallAuthorization(identity, manifest.id, approval) {
                check(platform.snapshot().activeScope == identity.scope)
                commit()
            }
        },
        onInstalled = { record ->
            pendingWrite = recordUserPluginChangePersistent(
                pluginId = record.manifest.id,
                pluginVersion = record.manifest.version,
                sourceId = record.manifest.sourceId,
                enabled = record.enabled,
                preserveConfigWhenNull = false,
                configJson = config,
                identity = identity,
                signerSha256 = record.signerFingerprint,
            )
        },
        expectedSignerSha256 = approval?.signerSha256,
    ).also {
        pendingWrite?.await()
    }
}
