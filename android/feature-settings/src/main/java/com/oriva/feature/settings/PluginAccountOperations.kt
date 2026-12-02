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
