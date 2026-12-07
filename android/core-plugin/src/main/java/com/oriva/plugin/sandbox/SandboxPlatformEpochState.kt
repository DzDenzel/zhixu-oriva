package com.oriva.plugin.sandbox

import com.oriva.plugin.PluginArtifactIdentity
import com.oriva.plugin.PluginCapability
import com.oriva.plugin.PluginPlatformSnapshot
import com.oriva.plugin.PluginSourceType

/**
 * Pure immutable authorization value snapshot published atomically into `IsolatedJsSandboxPool`
 * under pure leaf `slotLock` (§5.2.3 P1-D(2) & R4-4b). Holds zero references to `PluginStateStore`,
 * `PluginPlatform`, or any mutable/synchronized registry.
 */
data class SandboxPlatformEpochState(
    val activeScope: String?,
    val accountReady: Boolean,
    val globalEnabled: Boolean,
    val safeMode: Boolean,
    val authorizedArtifacts: Map<PluginArtifactIdentity, AuthorizedPluginSpec>,
) {
    data class AuthorizedPluginSpec(
        val declaredCapabilities: Set<PluginCapability>,
        val signerTrusted: Boolean,
        val sourceType: PluginSourceType,
        val sha256: String,
    )

    fun isAuthorizedForOperation(
        scope: String,
        identity: PluginArtifactIdentity,
        requiredCapability: PluginCapability? = null,
    ): Boolean {
        if (!accountReady || !globalEnabled || activeScope != scope) return false
        val spec = authorizedArtifacts[identity] ?: return false
        if (!spec.signerTrusted) return false
        if (safeMode && spec.sourceType == PluginSourceType.THIRD_PARTY) return false
        if (requiredCapability != null && requiredCapability !in spec.declaredCapabilities) return false
        return true
    }

    companion object {
        val EMPTY = SandboxPlatformEpochState(
            activeScope = null,
            accountReady = false,
            globalEnabled = false,
            safeMode = true,
            authorizedArtifacts = emptyMap(),
        )

        fun fromSnapshot(
            snapshot: PluginPlatformSnapshot,
            isSignerTrusted: (PluginArtifactIdentity) -> Boolean,
        ): SandboxPlatformEpochState {
            val authorized = if (!snapshot.accountReady || !snapshot.globalEnabled || snapshot.activeScope == null) {
                emptyMap()
            } else {
                buildMap {
                    snapshot.installed.forEach { record ->
                        val identity = record.identity
                        val trusted = isSignerTrusted(identity)
                        if (record.enabled && trusted && !(snapshot.safeMode && record.manifest.sourceType == PluginSourceType.THIRD_PARTY)) {
                            put(
                                identity,
                                AuthorizedPluginSpec(
                                    declaredCapabilities = record.manifest.requiredCapabilities,
                                    signerTrusted = true,
                                    sourceType = record.manifest.sourceType,
                                    sha256 = record.sha256,
                                ),
                            )
                        }
                    }
                }
            }
            return SandboxPlatformEpochState(
                activeScope = snapshot.activeScope,
                accountReady = snapshot.accountReady,
                globalEnabled = snapshot.globalEnabled,
                safeMode = snapshot.safeMode,
                authorizedArtifacts = authorized,
            )
        }
    }
}
