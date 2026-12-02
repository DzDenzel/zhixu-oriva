package com.oriva.feature.settings

import com.oriva.app.sync.AppSync
import com.oriva.plugin.CustomPluginSource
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
    withUserPluginWriteIdentity(identity) {
        check(platform.snapshot().activeScope == identity.scope)
        changed = platform.setPluginEnabled(artifact, enabled, updateGlobalEnabled, expectedScope = identity.scope) {
            recordUserPluginChangePersistent(
                artifact.pluginId, artifact.version, artifact.sourceId, enabled,
                identity = identity, signerSha256 = artifact.signerSha256,
            )
        }
    }
    return changed
}

suspend fun AppSync.confirmLocalPluginSettings(
    platform: PluginPlatform,
    artifact: PluginArtifactIdentity,
    identity: AppSync.UserPluginWriteIdentity,
): Boolean = withPendingCloudApprovalWrite(
    identity = identity,
    pluginId = artifact.pluginId,
    expectedSourceId = artifact.sourceId,
    expectedVersion = artifact.version,
    expectedSignerSha256 = artifact.signerSha256,
) {
    check(platform.snapshot().activeScope == identity.scope)
    platform.confirmCloudUpdateApproval(artifact, expectedScope = identity.scope) { state ->
        recordUserPluginChangePersistent(
            pluginId = artifact.pluginId,
            pluginVersion = artifact.version,
            sourceId = artifact.sourceId,
            enabled = state.enabled,
            configJson = state.configJson,
            preserveConfigWhenNull = false,
            identity = identity,
            signerSha256 = artifact.signerSha256,
        )
    }
}

suspend fun AppSync.dismissPendingCloudPlugin(
    platform: PluginPlatform,
    pluginId: String,
    version: String,
    sourceId: String,
    identity: AppSync.UserPluginWriteIdentity,
): Boolean = withPendingCloudApprovalWrite(
    identity = identity,
    pluginId = pluginId,
    expectedSourceId = sourceId,
    expectedVersion = version,
) {
    check(platform.snapshot().activeScope == identity.scope)
    platform.dismissPendingCloudApproval(
        pluginId = pluginId,
        expectedSourceId = sourceId,
        expectedVersion = version,
        expectedScope = identity.scope,
    ) {
        recordUserPluginChangePersistent(
            pluginId = pluginId,
            pluginVersion = version,
            sourceId = sourceId,
            enabled = false,
            deleted = true,
            preserveConfigWhenNull = false,
            identity = identity,
        )
    }
}

suspend fun AppSync.installAccountPlugin(
    platform: PluginPlatform,
    entry: PluginCatalogEntry,
    customSource: CustomPluginSource?,
    identity: AppSync.UserPluginWriteIdentity,
): PluginInstallResult {
    val manifest = entry.manifest
    val approval = userPluginInstallAuthorization(manifest.id, identity)
    if (approval != null && approval.sourceId != manifest.sourceId) {
        return PluginInstallResult.Failed("请先卸载已授权的扩展，再从新来源安装")
    }
    val config = approval?.takeIf { it.version == manifest.version && it.signerSha256 != null }?.configJson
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
            recordUserPluginChangePersistent(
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
    )
}
