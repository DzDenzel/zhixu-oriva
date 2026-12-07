package com.oriva.plugin

/** Registered by the application. Delegation keeps loaded plugins on the current user cache. */
object PluginHostQueries : PluginQueryProvider {
    @Volatile var provider: PluginQueryProvider = EmptyPluginQueryProvider
    @Volatile var forScope: ((String, () -> Boolean) -> PluginQueryProvider)? = null
    override fun queryToday(date: String): String = provider.queryToday(date)
    override fun queryPlan(id: Long): String = provider.queryPlan(id)
    override fun queryReport(period: String): String = provider.queryReport(period)
}

interface PluginStorageProvider {
    fun get(pluginId: String, key: String): String?
    fun set(pluginId: String, key: String, valueJson: String)
    fun remove(pluginId: String, key: String)
    fun list(pluginId: String, prefix: String? = null): List<Pair<String, String>>

    fun setWithCommitGate(
        pluginId: String,
        key: String,
        valueJson: String,
        withCommitLock: (() -> Unit) -> Unit,
        commitGate: () -> Unit,
    ) {
        withCommitLock { commitGate() }
        set(pluginId, key, valueJson)
    }

    fun removeWithCommitGate(
        pluginId: String,
        key: String,
        withCommitLock: (() -> Unit) -> Unit,
        commitGate: () -> Unit,
    ) {
        withCommitLock { commitGate() }
        remove(pluginId, key)
    }
}

object EmptyPluginStorageProvider : PluginStorageProvider {
    override fun get(pluginId: String, key: String): String? = error("Host storage unavailable")
    override fun set(pluginId: String, key: String, valueJson: String) = error("Host storage unavailable")
    override fun remove(pluginId: String, key: String) = error("Host storage unavailable")
    override fun list(pluginId: String, prefix: String?): List<Pair<String, String>> = error("Host storage unavailable")
}

/** Registered by the application. Storage reads/writes are strictly isolated by host-bound pluginId. */
object PluginHostStorage : PluginStorageProvider {
    @Volatile var provider: PluginStorageProvider = EmptyPluginStorageProvider
    @Volatile var forArtifact: ((String, PluginArtifactIdentity, () -> Boolean) -> PluginStorageProvider)? = null
    override fun get(pluginId: String, key: String): String? = provider.get(pluginId, key)
    override fun set(pluginId: String, key: String, valueJson: String) = provider.set(pluginId, key, valueJson)
    override fun remove(pluginId: String, key: String) = provider.remove(pluginId, key)
    override fun list(pluginId: String, prefix: String?): List<Pair<String, String>> = provider.list(pluginId, prefix)
}

object PluginHostConfiguration {
    @Volatile var read: (PluginManifest, Long) -> Map<String, String> = { _, _ -> emptyMap() }
    @Volatile var readForScope: ((String, PluginArtifactIdentity, PluginManifest, Long) -> Map<String, String>)? = null
    @Volatile var readInstallConfig: (PluginArtifactIdentity) -> String? = { null }
}

fun parseInstallConfigDefaults(rawJson: String?): Map<String, String> {
    val trimmed = rawJson?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyMap()
    val obj = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(trimmed) }.getOrNull()
        as? kotlinx.serialization.json.JsonObject ?: return emptyMap()
    return buildMap {
        obj.forEach { (key, el) ->
            if (el is kotlinx.serialization.json.JsonPrimitive && el !is kotlinx.serialization.json.JsonNull) {
                put(key, el.content)
            }
        }
    }
}
