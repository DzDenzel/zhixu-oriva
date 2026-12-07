package com.oriva.plugin

import com.oriva.app.api.BuiltInPluginSigners

/**
 * Enforces retirement of third-party and custom-source DEX execution (§5.1).
 * Only the built-in official source signed by the hardcoded official signer is permitted to use DEX;
 * all external extensions must be distributed as sandboxed `.pljs` packages.
 */
object DexExecutionPolicy {
    const val REJECTION_MESSAGE = "基于安全沙箱策略，外部扩展仅支持 .pljs 跨端脚本包，已拒绝加载 DEX 代码"

    fun isOfficialBuiltInCatalogDexCandidate(manifest: PluginManifest): Boolean {
        if (manifest.type != PluginType.DEX) return true
        return manifest.sourceType == PluginSourceType.OFFICIAL && manifest.sourceId == "official"
    }

    fun isAllowedDex(manifest: PluginManifest, signerFingerprint: String?): Boolean {
        if (manifest.type != PluginType.DEX) return true
        if (manifest.sourceType != PluginSourceType.OFFICIAL || manifest.sourceId != "official") {
            return false
        }
        return signerFingerprint != null && BuiltInPluginSigners.matches("official", signerFingerprint)
    }

    fun requireOfficialBuiltInDex(manifest: PluginManifest, signerFingerprint: String?) {
        require(isAllowedDex(manifest, signerFingerprint)) { REJECTION_MESSAGE }
    }
}
