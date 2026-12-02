package com.oriva.plugin

import android.content.Context
import dalvik.system.DexClassLoader
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@Serializable
data class InstalledPluginRecord(
    val manifest: PluginManifest,
    val path: String,
    val sha256: String,
    val signerFingerprint: String,
    val enabled: Boolean = false,
    val lastError: String? = null,
    val configJson: String? = null,
)

@Serializable
private data class InstalledPluginArtifact(
    val manifest: PluginManifest,
    val path: String,
    val sha256: String,
    val signerFingerprint: String,
)

@Serializable
data class PluginAccountState(
    val sourceId: String,
    val version: String,
    val enabled: Boolean = false,
    val configJson: String? = null,
    val lastError: String? = null,
    val deleted: Boolean = false,
) {
    internal fun matches(manifest: PluginManifest): Boolean =
        !deleted && sourceId == manifest.sourceId && version == manifest.version
}

data class PluginPlatformSnapshot(
    val globalEnabled: Boolean,
    val safeMode: Boolean,
    val installed: List<InstalledPluginRecord>,
    val activeScope: String? = null,
    val accountReady: Boolean = false,
)

internal object ReadOnlyPluginArtifact {
    fun seal(file: File) {
        require(file.isFile) { "Plugin artifact is missing" }
        require(file.setReadOnly() || !file.canWrite()) { "Cannot make plugin artifact read-only" }
    }
}

/** Device artifacts and the currently selected account's Room projection. */
class PluginStateStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("oriva_plugins", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private var activeScope: String? = null
    private var ready = false
    private val account = mutableMapOf<String, PluginAccountState>()

    @Synchronized fun snapshot() = PluginPlatformSnapshot(
        globalEnabled = preferences.getBoolean(GLOBAL_ENABLED, false),
        safeMode = preferences.getBoolean(SAFE_MODE, true),
        installed = ids().mapNotNull(::record),
        activeScope = activeScope,
        accountReady = ready,
    )

    @Synchronized fun switchScope(scope: String) {
        activeScope = scope
        ready = false
        account.clear()
    }

    @Synchronized fun isActiveScope(scope: String): Boolean = ready && activeScope == scope

    @Synchronized fun isEnabledForScope(scope: String, manifest: PluginManifest): Boolean =
        isActiveScope(scope) && matchingState(manifest)?.enabled == true

    @Synchronized fun projectAccount(scope: String, states: Map<String, PluginAccountState>): Boolean {
        if (scope != activeScope || ready) return false
        account.clear()
        account.putAll(states)
        ready = true
        return true
    }

    /**
     * The old device rows have no owner. Keep their artifacts; account state is restored
     * from the scoped Room rows, including rows belonging to the recorded legacy owner.
     */
    @Synchronized fun migrateLegacyArtifacts() {
        val existing = ids().mapNotNull(::legacyRecord)
        val devices = preferences.edit()
        for (row in existing) devices.putString(recordKey(row.manifest.id), json.encodeToString(row.toArtifact()))
        devices.putBoolean("account_state_separated", true)
        check(devices.commit()) { "Plugin artifact migration failed" }
    }

    @Synchronized fun needsMigration(): Boolean = !preferences.getBoolean("account_state_separated", false)

    fun setGlobalEnabled(value: Boolean) = preferences.edit().putBoolean(GLOBAL_ENABLED, value).apply()
    fun setSafeMode(value: Boolean) = preferences.edit().putBoolean(SAFE_MODE, value).apply()

    @Synchronized fun save(record: InstalledPluginRecord) {
        check(ready) { "Plugin account projection is not ready" }
        val ids = ids() + record.manifest.id
        preferences.edit().putStringSet(INSTALLED_IDS, ids)
            .putString(recordKey(record.manifest.id), json.encodeToString(record.toArtifact())).apply()
        account[record.manifest.id] = PluginAccountState(
            record.manifest.sourceId, record.manifest.version, record.enabled, record.configJson, record.lastError,
        )
    }

    @Synchronized fun updateAccountState(id: String, state: PluginAccountState): Boolean {
        if (!ready || account[id]?.copy(lastError = null) == state) return false
        account[id] = state
        return true
    }

    @Synchronized fun setEnabled(id: String, enabled: Boolean): Boolean {
        if (!ready) return false
        val manifest = artifact(id)?.manifest ?: return false
        val current = account[id]
        if (current != null && !current.deleted && !current.matches(manifest)) return false
        account[id] = (current?.takeIf { it.matches(manifest) }
            ?: PluginAccountState(manifest.sourceId, manifest.version)).copy(enabled = enabled, lastError = null)
        return true
    }

    @Synchronized fun setConfigJson(id: String, configJson: String?): Boolean {
        if (!ready) return false
        val manifest = artifact(id)?.manifest ?: return false
        val current = matchingState(manifest) ?: return false
        if (current.configJson == configJson) return false
        account[id] = current.copy(configJson = configJson)
        return true
    }

    @Synchronized fun setError(id: String, message: String?) {
        if (ready) {
            account[id]?.let { account[id] = it.copy(lastError = message) }
        }
    }

    @Synchronized fun uninstall(id: String): Boolean {
        if (!ready) return false
        val current = artifact(id) ?: return false
        File(current.path).delete()
        preferences.edit().putStringSet(INSTALLED_IDS, ids() - id).remove(recordKey(id)).apply()
        account.remove(id)
        return true
    }

    @Synchronized fun record(id: String): InstalledPluginRecord? = artifact(id)?.let { artifact ->
        val state = matchingState(artifact.manifest)
        InstalledPluginRecord(artifact.manifest, artifact.path, artifact.sha256, artifact.signerFingerprint,
            state?.enabled == true, account[id]?.lastError, state?.configJson)
    }

    @Synchronized fun hasMatchingArtifact(scope: String, manifest: PluginManifest): Boolean =
        isActiveScope(scope) && artifact(manifest.id)?.manifest?.let { installed ->
            installed.sourceId == manifest.sourceId && installed.version == manifest.version
        } == true && matchingState(manifest) != null

    @Synchronized fun configForScope(scope: String, manifest: PluginManifest): String? =
        if (hasMatchingArtifact(scope, manifest)) matchingState(manifest)?.configJson else null

    private fun matchingState(manifest: PluginManifest): PluginAccountState? =
        account[manifest.id]?.takeIf { it.matches(manifest) }

    private fun ids() = preferences.getStringSet(INSTALLED_IDS, emptySet()).orEmpty()
    private fun artifact(id: String): InstalledPluginArtifact? = decode(preferences.getString(recordKey(id), null))
    private fun legacyRecord(id: String): InstalledPluginRecord? = decode(preferences.getString(recordKey(id), null))
    private inline fun <reified T> decode(raw: String?): T? =
        raw?.let { runCatching { json.decodeFromString<T>(it) }.getOrNull() }

    private fun recordKey(id: String) = "plugin.$id"
    private fun InstalledPluginRecord.toArtifact() = InstalledPluginArtifact(manifest, path, sha256, signerFingerprint)

    companion object {
        private const val GLOBAL_ENABLED = "plugins_enabled"
        private const val SAFE_MODE = "safe_mode"
        private const val INSTALLED_IDS = "installed_ids"
    }
}

class FilePluginArtifactStore(context: Context) : PluginArtifactStore {
    private val root = File(context.applicationContext.filesDir, "plugins")

    override fun persist(source: File, manifest: PluginManifest): File {
        val sourceKey = java.security.MessageDigest.getInstance("SHA-256")
            .digest(manifest.sourceId.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val directory = File(root, "${safeSegment(manifest.id)}/${safeSegment(manifest.version)}/$sourceKey")
        require(directory.mkdirs() || directory.isDirectory) { "Cannot create plugin directory" }
        val target = File(directory, "plugin.plp")
        val staged = File.createTempFile("plugin-", ".plp", directory)
        try {
            source.copyTo(staged, overwrite = true)
            ReadOnlyPluginArtifact.seal(staged)
            android.system.Os.rename(staged.absolutePath, target.absolutePath)
            return target
        } finally {
            staged.delete()
        }
    }

    private fun safeSegment(value: String): String {
        require(value.matches(Regex("[A-Za-z0-9._-]+")) && value !in setOf(".", "..")) { "Unsafe plugin path segment" }
        return value
    }
}

class ExternalPluginLoader(
    private val context: Context,
    private val verifier: PluginPackageVerifier,
    private val stateStore: PluginStateStore,
) {
    fun loadEffective(isCurrent: () -> Boolean, reportError: (InstalledPluginRecord, String?) -> Unit = { record, error ->
        stateStore.setError(record.manifest.id, error)
    }): List<LoadedPlugin> {
        val state = stateStore.snapshot()
        val scope = state.activeScope ?: return emptyList()
        if (!state.accountReady || !state.globalEnabled) return emptyList()
        val active = { isCurrent() && stateStore.isActiveScope(scope) }
        val queries = PluginHostQueries.forScope?.invoke(scope, active) ?: PluginHostQueries
        val storage = PluginHostStorage.forScope?.invoke(scope) ?: PluginHostStorage
        return state.installed.mapNotNull { record ->
            val runtimeCurrent = { active() && stateStore.isEnabledForScope(scope, record.manifest) }
            if (!runtimeCurrent()) return@mapNotNull null
            val effectiveSafeMode = state.safeMode && record.manifest.sourceId !in PluginTrustAnchors.fingerprintsBySource
            if (!PluginLifecycle.isEffective(
                    state.globalEnabled,
                    installed = true,
                    enabled = record.enabled,
                    sourceType = record.manifest.sourceType,
                    safeMode = effectiveSafeMode,
                )
            ) return@mapNotNull null
            runCatching {
                val artifact = File(record.path)
                // Android 14+ rejects dynamically loaded code that is still writable.
                // Seal again here so plugins installed by older app versions migrate safely.
                ReadOnlyPluginArtifact.seal(artifact)
                val verified = verifier.verify(artifact, record.manifest.sourceId)
                require(verified.manifest == record.manifest &&
                    verified.sha256.equals(record.sha256, ignoreCase = true)) { "Installed plugin changed" }
                if (!runtimeCurrent()) return@mapNotNull null
                if (record.manifest.type == PluginType.JS) {
                    val source = java.util.zip.ZipFile(artifact).use { zip ->
                        val entry = zip.getEntry("index.js") ?: error("Missing JS source")
                        require(entry.size in 1..(1024 * 1024)) { "JS source is too large" }
                        zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                    }
                    val instance = JsPluginRuntime(
                        manifest = record.manifest,
                        source = source,
                        queries = queries,
                        storage = storage,
                        onContributionsUpdated = { PluginRuntimeRegistry.notifyContributionsUpdated() },
                        installConfigJson = record.configJson,
                        useScopedInstallConfig = true,
                        readConfiguration = { manifest, planId ->
                            PluginHostConfiguration.readForScope?.invoke(scope, manifest, planId).orEmpty()
                        },
                        isCurrent = runtimeCurrent,
                    )
                    instance.initialize()
                    return@runCatching LoadedPlugin(record.manifest, instance)
                }
                val optimized = File(context.codeCacheDir, "plugin-dex/${record.manifest.id}").apply { mkdirs() }
                val loader = DexClassLoader(artifact.absolutePath, optimized.absolutePath, null, context.classLoader)
                require(record.manifest.id.matches(Regex("[A-Za-z0-9._-]+")) && record.manifest.id !in setOf(".", "..")) { "Unsafe plugin state id" }
                val directory = File(context.filesDir, "plugin-state/${record.manifest.id}")
                require(directory.mkdirs() || directory.isDirectory) { "Plugin state directory unavailable" }
                if (!runtimeCurrent()) return@mapNotNull null
                val instance = instantiatePluginEntry(loader.loadClass(record.manifest.entryPoint), directory)
                LoadedPlugin(record.manifest, instance)
            }.onSuccess {
                reportError(record, null)
            }.onFailure {
                reportError(record, it.message ?: it::class.java.simpleName)
            }.getOrNull()
        }
    }
}

object PluginRuntimeRegistry {
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loaded = MutableStateFlow<List<LoadedPlugin>>(emptyList())
    val plugins: StateFlow<List<LoadedPlugin>> = loaded.asStateFlow()
    private val contributionRevisionFlow = MutableStateFlow(0L)
    val contributionRevision: StateFlow<Long> = contributionRevisionFlow.asStateFlow()
    private val dispatcher = PluginDispatcher()
    private val actionExecutors = java.util.concurrent.ConcurrentHashMap<String, PluginActionExecutor>()
    private val timedResponses = TimedResponseRegistry()
    private val jsDecisionExecutors = java.util.concurrent.ConcurrentHashMap<String, JsDecisionExecutor>()
    @Volatile private var responseScheduler: PluginResponseScheduler? = null

    fun notifyContributionsUpdated() {
        contributionRevisionFlow.value = contributionRevisionFlow.value + 1
    }

    fun refreshLoadedContributions() {
        loaded.value.forEach { plugin ->
            val runtime = plugin.instance as? JsPluginRuntime ?: return@forEach
            runCatching { runtime.initialize() }
        }
        notifyContributionsUpdated()
    }

    fun setResponseScheduler(scheduler: PluginResponseScheduler?) {
        responseScheduler = scheduler
        if (scheduler == null) timedResponses.retain(emptySet())
    }

    fun replace(plugins: List<LoadedPlugin>) {
        val previous = loaded.value
        loaded.value = plugins.toList()
        val removed = previous.filter { old -> plugins.none { it.instance === old.instance } }
        // Revocation is immediate. Closing plugin-provided code must not run under a host write lock.
        if (removed.isNotEmpty()) cleanupScope.launch { closeRuntimes(removed) }
        notifyContributionsUpdated()
        val activeIds = plugins.mapTo(mutableSetOf()) { it.manifest.id }
        jsDecisionExecutors.entries.forEach { (id, executor) ->
            if (id !in activeIds && jsDecisionExecutors.remove(id, executor)) executor.close()
        }
        timedResponses.retain(activeIds)
        actionExecutors.entries.forEach { (id, executor) ->
            // Quarantine lasts until process restart: reloading must not spawn more stuck workers.
            if (id !in activeIds && !executor.isQuarantined && actionExecutors.remove(id, executor)) executor.close()
        }
    }

    internal fun closeRuntimes(plugins: List<LoadedPlugin>) {
        for (plugin in plugins) {
            try {
                (plugin.instance as? java.io.Closeable)?.close()
            } catch (error: Exception) {
                android.util.Log.w("OrivaPlugin", "Failed to close plugin ${plugin.manifest.id}", error)
            }
        }
    }

    fun dispatch(decision: PluginDecision, capabilities: PluginCapabilities): List<PluginDispatchResult> =
        loaded.value.map { plugin ->
            if (plugin.manifest.type == PluginType.DEX) dispatchOne(plugin, decision, capabilities)
            else {
                val active = { loaded.value.any { it.instance === plugin.instance } }
                val safeCapabilities = JsMainThreadCapabilities(capabilities, active)
                val accepted = jsDecisionExecutors.computeIfAbsent(plugin.manifest.id) { JsDecisionExecutor() }.submit {
                    if (active()) dispatchOne(plugin, decision, safeCapabilities)
                }
                PluginDispatchResult(plugin.manifest.id, if (accepted) PluginDispatchStatus.QUEUED else PluginDispatchStatus.FAILED_OPEN)
            }
        }

    private fun dispatchOne(plugin: LoadedPlugin, decision: PluginDecision, capabilities: PluginCapabilities): PluginDispatchResult {
        val result = dispatcher.dispatch(listOf(plugin), decision, capabilities).single()
        timedResponses.cancel(plugin.manifest.id)
        if (result.status == PluginDispatchStatus.EXECUTED) runCatching {
            val delay = (plugin.instance as? TimedPluginResponse)?.responseDelayMillis(decision)
            val scheduler = responseScheduler
            if (delay != null && delay > 0 && scheduler != null) timedResponses.schedule(plugin.manifest.id, delay, decision, scheduler) { fresh ->
                loaded.value.firstOrNull { it.manifest.id == plugin.manifest.id }?.let { dispatchOne(it, fresh, capabilities) }
            }
        }
        return result
    }

    fun activePluginIds(): Set<String> = loaded.value.mapTo(linkedSetOf()) { it.manifest.id }

    suspend fun dispatchAction(pluginId: String, event: PluginActionEvent): PluginActionResult =
        if (loaded.value.none { it.manifest.id == pluginId }) PluginActionResult(PluginActionStatus.UNAVAILABLE)
        else actionExecutors.computeIfAbsent(pluginId) { PluginActionExecutor() }.execute {
            dispatchContributionAction(loaded.value, pluginId, event)
        }
}
