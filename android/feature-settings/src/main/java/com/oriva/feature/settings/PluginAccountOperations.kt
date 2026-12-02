package com.oriva.feature.settings

import com.oriva.app.sync.AppSync
import com.oriva.plugin.CustomPluginSource
import com.oriva.plugin.PluginCatalogEntry
import com.oriva.plugin.PluginInstallResult
import com.oriva.plugin.PluginPlatform

/** Shared write paths for store cards and details. Room resolves any existing account config. */
suspend fun AppSync.changeInstalledPluginEnabled(
    platform: PluginPlatform,
    id: String,
    enabled: Boolean,
    identity: AppSync.UserPluginWriteIdentity,
    updateGlobalEnabled: Boolean = false,
): Boolean {
    var changed = false
    withUserPluginWriteIdentity(identity) {
        check(platform.snapshot().activeScope == identity.scope)
        changed = platform.setPluginEnabled(id, enabled, updateGlobalEnabled, expectedScope = identity.scope) {
            val manifest = checkNotNull(platform.installedPlugin(id)).manifest
            recordUserPluginChangePersistent(manifest.id, manifest.version, manifest.sourceId, enabled, identity = identity)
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
    val config = userPluginConfigJson(manifest.id, manifest.sourceId, manifest.version, identity)
    return platform.install(
        entry = entry,
        customSource = customSource,
        enableAfterInstall = true,
        configJson = config,
        updateGlobalEnabled = true,
        expectedScope = identity.scope,
        commitIfCurrent = { commit ->
            withUserPluginWriteIdentity(identity) {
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
            )
        },
    )
}
