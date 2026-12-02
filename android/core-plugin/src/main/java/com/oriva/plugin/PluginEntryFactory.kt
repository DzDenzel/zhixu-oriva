package com.oriva.plugin

import java.io.File
import java.security.MessageDigest

internal fun scopedPluginStateDirectory(root: File, scope: String, identity: PluginArtifactIdentity): File {
    val scopeKey = MessageDigest.getInstance("SHA-256")
        .digest(scope.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    return File(root, "plugin-state/account-v1-$scopeKey/${identity.artifactNamespace}").also {
        require(it.mkdirs() || it.isDirectory) { "Plugin state directory unavailable" }
    }
}

/** Optional plugin-owned state directory; old entries keep their no-argument constructor. */
internal fun instantiatePluginEntry(entry: Class<*>, stateDirectory: File): OrivaPlugin {
    val fileConstructor = entry.constructors.firstOrNull { it.parameterTypes.contentEquals(arrayOf(File::class.java)) }
    val instance = fileConstructor?.newInstance(stateDirectory) ?: entry.getDeclaredConstructor().newInstance()
    require(instance is OrivaPlugin) { "Entry point does not implement OrivaPlugin" }
    return instance
}
