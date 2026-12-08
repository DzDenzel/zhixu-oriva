package com.oriva.plugin

import android.content.Context
import android.content.SharedPreferences
import com.oriva.app.api.BuiltInPluginSigners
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

internal const val PLUGIN_ARTIFACT_NAMESPACE_PREFIX = "artifact-v1-"

@Serializable
data class InstalledPluginRecord(
    val manifest: PluginManifest,
    val path: String,
    val sha256: String,
    val signerFingerprint: String,
    val enabled: Boolean = false,
    val lastError: String? = null,
    val configJson: String? = null,
    val cloudUpdateNeedsApproval: Boolean = false,
    val signerAuthorized: Boolean = true,
    val syncVersion: Long = 0L,
) {
    val identity: PluginArtifactIdentity
        get() = PluginArtifactIdentity(manifest.id, manifest.sourceId, manifest.version, signerFingerprint)
}

data class PluginArtifactIdentity(
    val pluginId: String,
    val sourceId: String,
    val version: String,
    val signerSha256: String,
) {
    /** Same-source releases signed by the same certificate share host data. */
    val dataNamespace: String
        get() = if (BuiltInPluginSigners.matches(sourceId, signerSha256)) pluginId else artifactNamespace

    internal val artifactNamespace: String by lazy {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$pluginId\n$sourceId\n$signerSha256".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        "$PLUGIN_ARTIFACT_NAMESPACE_PREFIX$digest"
    }
}

@Serializable
private data class InstalledPluginArtifact(
    val manifest: PluginManifest,
    val path: String,
    val sha256: String,
    val signerFingerprint: String,
) {
    val identity: PluginArtifactIdentity
        get() = PluginArtifactIdentity(manifest.id, manifest.sourceId, manifest.version, signerFingerprint)
}

@Serializable
data class PluginAccountState(
    val sourceId: String,
    val version: String,
    val enabled: Boolean = false,
    val configJson: String? = null,
    val lastError: String? = null,
    val deleted: Boolean = false,
    val signerSha256: String? = null,
    val cloudUpdateNeedsApproval: Boolean = false,
    val syncVersion: Long = 0L,
) {
    internal fun matches(identity: PluginArtifactIdentity): Boolean =
        !deleted && sourceId == identity.sourceId && version == identity.version &&
            signerSha256 != null && signerSha256 == identity.signerSha256
}

data class PendingCloudPluginApproval(
    val pluginId: String,
    val sourceId: String,
    val version: String,
    val signerSha256: String? = null,
    val syncVersion: Long = 0L,
)

data class PluginPlatformSnapshot(
    val globalEnabled: Boolean,
    val safeMode: Boolean,
    val installed: List<InstalledPluginRecord>,
    val activeScope: String? = null,
    val accountReady: Boolean = false,
    val pendingCloudApprovals: List<PendingCloudPluginApproval> = emptyList(),
)

internal object ReadOnlyPluginArtifact {
    fun seal(file: File) {
        require(file.isFile) { "Plugin artifact is missing" }
        require(file.setReadOnly() || !file.canWrite()) { "Cannot make plugin artifact read-only" }
    }
}

/** Device artifacts and the currently selected account's Room projection. */
class PluginStateStore internal constructor(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("oriva_plugins", Context.MODE_PRIVATE),
    )

    private val json = Json { ignoreUnknownKeys = true }
    private var activeScope: String? = null
    private var ready = false
    private val account = mutableMapOf<String, PluginAccountState>()

    @Synchronized fun snapshot(): PluginPlatformSnapshot {
        val installed = ids().mapNotNull(::record)
        val installedIds = installed.mapTo(mutableSetOf()) { it.manifest.id }
        val pendingApprovals = account.entries
            .filter { (id, state) -> !state.deleted && state.cloudUpdateNeedsApproval && id !in installedIds }
            .map { (id, state) ->
                PendingCloudPluginApproval(id, state.sourceId, state.version, state.signerSha256, state.syncVersion)
            }
            .sortedBy { it.pluginId }
        return PluginPlatformSnapshot(
            globalEnabled = preferences.getBoolean(GLOBAL_ENABLED, false),
            safeMode = preferences.getBoolean(SAFE_MODE, true),
            installed = installed,
            activeScope = activeScope,
            accountReady = ready,
            pendingCloudApprovals = pendingApprovals,
        )
    }

    @Synchronized fun switchScope(scope: String) {
        activeScope = scope
        ready = false
        account.clear()
    }

    @Synchronized fun isActiveScope(scope: String): Boolean = ready && activeScope == scope

    @Synchronized fun isEnabledForScope(scope: String, identity: PluginArtifactIdentity): Boolean =
        isActiveScope(scope) && matchingState(identity)?.enabled == true

    @Synchronized fun accountState(id: String): PluginAccountState? = account[id]?.takeUnless { it.deleted }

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
            signerSha256 = record.signerFingerprint,
            cloudUpdateNeedsApproval = record.cloudUpdateNeedsApproval,
            syncVersion = record.syncVersion,
        )
    }

    @Synchronized fun updateAccountState(id: String, state: PluginAccountState): Boolean {
        if (!ready || account[id]?.copy(lastError = null) == state) return false
        account[id] = state
        return true
    }

    @Synchronized fun syncAccountPlugin(id: String, state: PluginAccountState?): Boolean {
        if (!ready) return false
        return if (state == null) account.remove(id) != null else updateAccountState(id, state)
    }

    @Synchronized fun setEnabled(identity: PluginArtifactIdentity, enabled: Boolean): Boolean {
        if (!ready) return false
        val id = identity.pluginId
        if (artifact(id)?.identity != identity) return false
        val current = account[id]
        if (current != null && !current.deleted && !current.matches(identity)) return false
        account[id] = (current?.takeIf { it.matches(identity) }
            ?: PluginAccountState(identity.sourceId, identity.version, signerSha256 = identity.signerSha256))
            .copy(enabled = enabled, lastError = null, cloudUpdateNeedsApproval = false)
        return true
    }

    @Synchronized fun setConfigJson(id: String, configJson: String?): Boolean {
        if (!ready) return false
        val identity = artifact(id)?.identity ?: return false
        val current = matchingState(identity) ?: return false
        if (current.configJson == configJson) return false
        account[id] = current.copy(configJson = configJson, cloudUpdateNeedsApproval = false)
        return true
    }

    @Synchronized fun pendingCloudUpdateApprovalState(
        identity: PluginArtifactIdentity,
        expectedSyncVersion: Long? = null,
    ): PluginAccountState? {
        if (!ready) return null
        val id = identity.pluginId
        if (artifact(id)?.identity != identity) return null
        val current = matchingState(identity) ?: return null
        if (!current.cloudUpdateNeedsApproval) return null
        if (expectedSyncVersion != null && current.syncVersion != expectedSyncVersion) return null
        return current
    }

    @Synchronized fun clearCloudUpdateApproval(
        identity: PluginArtifactIdentity,
        expectedSyncVersion: Long? = null,
    ): PluginAccountState? {
        val current = pendingCloudUpdateApprovalState(identity, expectedSyncVersion) ?: return null
        val updated = current.copy(cloudUpdateNeedsApproval = false)
        account[identity.pluginId] = updated
        return updated
    }

    @Synchronized fun pendingCloudRemovalState(
        id: String,
        expectedSourceId: String,
        expectedVersion: String,
        expectedSignerSha256: String? = null,
        expectedSyncVersion: Long? = null,
    ): PluginAccountState? {
        if (!ready || artifact(id) != null) return null
        val current = account[id] ?: return null
        if (current.deleted || !current.cloudUpdateNeedsApproval) return null
        if (current.sourceId != expectedSourceId || current.version != expectedVersion) return null
        if (current.signerSha256 != expectedSignerSha256) return null
        if (expectedSyncVersion != null && current.syncVersion != expectedSyncVersion) return null
        return current
    }

    @Synchronized fun dismissPendingCloudApproval(
        id: String,
        expectedSourceId: String,
        expectedVersion: String,
        expectedSignerSha256: String? = null,
        expectedSyncVersion: Long? = null,
    ): Boolean {
        pendingCloudRemovalState(
            id = id,
            expectedSourceId = expectedSourceId,
            expectedVersion = expectedVersion,
            expectedSignerSha256 = expectedSignerSha256,
            expectedSyncVersion = expectedSyncVersion,
        ) ?: return false
        account.remove(id)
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
        val state = matchingState(artifact.identity)
        val accountEntry = account[id]
        InstalledPluginRecord(artifact.manifest, artifact.path, artifact.sha256, artifact.signerFingerprint,
            state?.enabled == true, accountEntry?.lastError, state?.configJson,
            cloudUpdateNeedsApproval = accountEntry?.cloudUpdateNeedsApproval == true,
            signerAuthorized = state != null,
            syncVersion = accountEntry?.syncVersion ?: 0L)
    }

    @Synchronized fun hasMatchingArtifact(scope: String, identity: PluginArtifactIdentity): Boolean =
        isActiveScope(scope) && artifact(identity.pluginId)?.identity == identity && matchingState(identity) != null

    @Synchronized fun configForScope(scope: String, identity: PluginArtifactIdentity): String? =
        if (hasMatchingArtifact(scope, identity)) matchingState(identity)?.configJson else null

    private fun matchingState(identity: PluginArtifactIdentity): PluginAccountState? =
        account[identity.pluginId]?.takeIf { it.matches(identity) }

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

    override fun persist(source: File, verified: VerifiedPluginPackage): File {
        val manifest = verified.manifest
        val identity = PluginArtifactIdentity(manifest.id, manifest.sourceId, manifest.version, verified.signerFingerprint)
        val directory = File(root, "${safeSegment(manifest.id)}/${safeSegment(manifest.version)}/${identity.artifactNamespace}")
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
    private val context: Context?,
    private val verifier: PluginPackageVerifier,
    private val stateStore: PluginStateStore,
    private val sandboxPool: com.oriva.plugin.sandbox.IsolatedJsSandboxPool? = null,
) {
    fun loadEffective(isCurrent: () -> Boolean, reportError: (InstalledPluginRecord, String?) -> Unit = { record, error ->
        stateStore.setError(record.manifest.id, error)
    }): List<LoadedPlugin> {
        val state = stateStore.snapshot()
        val scope = state.activeScope ?: return emptyList()
        if (!state.accountReady || !state.globalEnabled) return emptyList()
        val active = { isCurrent() && stateStore.isActiveScope(scope) }
        val queries = PluginHostQueries.forScope?.invoke(scope, active) ?: PluginHostQueries
        return state.installed.mapNotNull { record ->
            val identity = record.identity
            if (identity.pluginId.startsWith(PLUGIN_ARTIFACT_NAMESPACE_PREFIX, ignoreCase = true)) return@mapNotNull null
            val runtimeCurrent = { active() && stateStore.isEnabledForScope(scope, identity) }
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
                    verified.signerFingerprint == identity.signerSha256 &&
                    verified.sha256.equals(record.sha256, ignoreCase = true)) { "Installed plugin changed" }
                if (!runtimeCurrent()) return@mapNotNull null
                if (record.manifest.type == PluginType.JS) {
                    val storage = PluginHostStorage.forArtifact?.invoke(scope, identity, runtimeCurrent) ?: PluginHostStorage
                    val limits = JsRuntimeLimits()
                    val instance = if (sandboxPool != null) {
                        JsPluginRuntime(
                            manifest = record.manifest,
                            source = "",
                            queries = queries,
                            limits = limits,
                            storage = storage,
                            onContributionsUpdated = { PluginRuntimeRegistry.notifyContributionsUpdated() },
                            installConfigJson = record.configJson,
                            readConfiguration = { manifest, planId ->
                                PluginHostConfiguration.readForScope?.invoke(scope, identity, manifest, planId).orEmpty()
                            },
                            isCurrent = runtimeCurrent,
                            sandboxEvaluator = { eventJson, capabilities ->
                                sandboxPool.evaluate(
                                    boundDataScope = scope,
                                    identity = identity,
                                    artifactFile = artifact,
                                    entryPoint = record.manifest.entryPoint,
                                    eventJson = eventJson,
                                    limits = limits,
                                    declaredCapabilities = record.manifest.requiredCapabilities,
                                    capabilities = capabilities,
                                    queries = queries,
                                    storage = storage,
                                    isCurrent = runtimeCurrent,
                                )
                            },
                        )
                    } else {
                        val source = java.util.zip.ZipFile(artifact).use { zip ->
                            val entry = zip.getEntry("index.js") ?: error("Missing JS source")
                            require(entry.size in 1..(1024 * 1024)) { "JS source is too large" }
                            zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                        }
                        JsPluginRuntime(
                            manifest = record.manifest,
                            source = source,
                            queries = queries,
                            limits = limits,
                            storage = storage,
                            onContributionsUpdated = { PluginRuntimeRegistry.notifyContributionsUpdated() },
                            installConfigJson = record.configJson,
                            readConfiguration = { manifest, planId ->
                                PluginHostConfiguration.readForScope?.invoke(scope, identity, manifest, planId).orEmpty()
                            },
                            isCurrent = runtimeCurrent,
                        )
                    }
                    instance.initialize()
                    return@runCatching LoadedPlugin(record.manifest, instance, identity)
                }
                val hostContext = requireNotNull(context) { "Android context required for DEX plugin loading" }
                if (!DexExecutionPolicy.isAllowedDex(record.manifest, verified.signerFingerprint)) {
                    File(hostContext.codeCacheDir, "plugin-dex/${record.manifest.id}").deleteRecursively()
                    DexExecutionPolicy.requireOfficialBuiltInDex(record.manifest, verified.signerFingerprint)
                }
                val optimized = File(hostContext.codeCacheDir, "plugin-dex/${record.manifest.id}").apply { mkdirs() }
                val loader = DexClassLoader(artifact.absolutePath, optimized.absolutePath, null, hostContext.classLoader)
                require(record.manifest.id.matches(Regex("[A-Za-z0-9._-]+")) && record.manifest.id !in setOf(".", "..")) { "Unsafe plugin state id" }
                val directory = scopedPluginStateDirectory(hostContext.filesDir, scope, identity)
                if (!runtimeCurrent()) return@mapNotNull null
                val instance = instantiatePluginEntry(loader.loadClass(record.manifest.entryPoint), directory)
                LoadedPlugin(record.manifest, instance, identity)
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

    suspend fun dispatchAction(
        pluginId: String,
        event: PluginActionEvent,
        expectedArtifact: PluginArtifactIdentity? = null,
    ): PluginActionResult =
        if (loaded.value.none { it.manifest.id == pluginId }) PluginActionResult(PluginActionStatus.UNAVAILABLE)
        else actionExecutors.computeIfAbsent(pluginId) { PluginActionExecutor() }.execute {
            val current = loaded.value
            dispatchContributionAction(
                if (expectedArtifact == null) current else current.filter { it.artifactIdentity == expectedArtifact },
                pluginId,
                event,
            )
        }
}
