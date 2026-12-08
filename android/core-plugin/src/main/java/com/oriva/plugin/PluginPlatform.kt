package com.oriva.plugin

import android.content.Context
import com.oriva.app.api.BuiltInPluginSigners
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

object PluginTrustAnchors {
    const val OFFICIAL_PUBLIC_CATALOG_URL =
        "https://raw.githubusercontent.com/DzDenzel/zhixu-oriva/main/backend/plugins/official/catalog.json"
    const val COMMUNITY_PUBLIC_CATALOG_URL =
        "https://dzdenzel.github.io/zhixu-oriva/catalog.json"

    val fingerprintsBySource: Map<String, Set<String>> = java.util.Collections.unmodifiableMap(
        BuiltInPluginSigners.bySource.mapValues { setOf(it.value) },
    )
}

/** Process-wide façade shared by settings UI and the single host accessibility service. */
class PluginPlatform internal constructor(
    internal val stateStore: PluginStateStore,
    private val sourceStore: PluginSourceStore,
    internal val sandboxPool: com.oriva.plugin.sandbox.IsolatedJsSandboxPool,
    private val appContext: Context? = null,
) {
    private constructor(context: Context) : this(
        stateStore = PluginStateStore(context.applicationContext),
        sourceStore = PluginSourceStore(context.applicationContext),
        sandboxPool = com.oriva.plugin.sandbox.IsolatedJsSandboxPool(context.applicationContext),
        appContext = context.applicationContext,
    )

    private val currentSnapshot = MutableStateFlow(stateStore.snapshot())
    val snapshots = currentSnapshot.asStateFlow()
    private val currentCustomSources = MutableStateFlow(sourceStore.list())
    val customSources = currentCustomSources.asStateFlow()
    private val activeThirdPartySourceId = MutableStateFlow<String?>(null)
    val selectedThirdPartySourceId = activeThirdPartySourceId.asStateFlow()
    private val verifier = SignedJarPluginPackageVerifier {
        PluginSourcePolicy.mergeTrustAnchors(PluginTrustAnchors.fingerprintsBySource, sourceStore.list())
    }
    private val loader = ExternalPluginLoader(appContext, verifier, stateStore, sandboxPool)
    @Volatile
    var onCircuitBreakerPersistedDisable: ((scope: String, identity: PluginArtifactIdentity, reason: String) -> Unit)? = null
    private val reloadRequests = Channel<Unit>(Channel.CONFLATED)
    private val revision = java.util.concurrent.atomic.AtomicLong()
    private val completedLoad = MutableStateFlow(0L)
    internal val completedLoads = completedLoad.asStateFlow()
    private val reloadLock = Any()
    private val intentEpochs = mutableMapOf<String, Long>()
    private val activeLocalInstalls = mutableMapOf<String, Long>()
    private var globalSwitchEpoch = 0L
    private var intentSequence = 0L
    private var scopeEpoch = 0L
    private val installer by lazy {
        val ctx = requireNotNull(appContext) { "Android context required for plugin installation" }
        PluginInstaller(
            downloader = HttpPluginDownloader(),
            verifier = verifier,
            artifactStore = FilePluginArtifactStore(ctx),
            tempFileFactory = { File.createTempFile("download-", ".plp", ctx.cacheDir) },
        )
    }

    private fun bumpIntentEpoch(id: String): Long =
        (++intentSequence).also { intentEpochs[id] = it }

    fun intentEpoch(id: String): Long = synchronized(reloadLock) { intentEpochs[id] ?: scopeEpoch }

    fun canReconcile(id: String, expectedIntentEpoch: Long): Boolean = synchronized(reloadLock) {
        intentEpoch(id) == expectedIntentEpoch && id !in activeLocalInstalls
    }

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            for (request in reloadRequests) {
                val generation = revision.get()
                val errors = mutableListOf<Pair<InstalledPluginRecord, String?>>()
                val plugins = try {
                    loader.loadEffective(isCurrent = { generation == revision.get() }) { record, error -> errors += record to error }
                } catch (error: Exception) {
                    android.util.Log.w("OrivaPlugin", "Plugin reload failed", error)
                    emptyList()
                }
                val published = synchronized(reloadLock) {
                    if (generation != revision.get()) return@synchronized false
                    errors.forEach { (record, error) -> stateStore.setError(record.manifest.id, error) }
                    PluginRuntimeRegistry.replace(plugins)
                    currentSnapshot.value = stateStore.snapshot()
                    completedLoad.value = generation
                    true
                }
                if (!published) PluginRuntimeRegistry.closeRuntimes(plugins)
            }
        }
        sandboxPool.onCircuitBreakerTripped = { scope, identity, reason ->
            tripCircuitBreakerDisable(identity, expectedScope = scope, reason = reason)
        }
        reload()
    }

    fun setActiveScope(scope: String) = synchronized(reloadLock) {
        if (stateStore.snapshot().activeScope != scope) {
            scopeEpoch = ++intentSequence
            intentEpochs.clear()
            activeLocalInstalls.clear()
            sandboxPool.clearCircuitBreaker()
            stateStore.switchScope(scope)
            reload()
        }
    }

    fun accountProjectionEpoch(scope: String): Long? = synchronized(reloadLock) {
        scopeEpoch.takeIf { stateStore.snapshot().activeScope == scope }
    }

    fun projectAccount(scope: String, expectedEpoch: Long, states: Map<String, PluginAccountState>) =
        synchronized(reloadLock) {
            if (scopeEpoch == expectedEpoch && stateStore.snapshot().activeScope == scope) {
                if (stateStore.needsMigration()) stateStore.migrateLegacyArtifacts()
                if (stateStore.projectAccount(scope, states)) reload()
            }
        }

    fun readInstallConfig(scope: String, identity: PluginArtifactIdentity): String? =
        if (isSignerTrusted(identity)) stateStore.configForScope(scope, identity) else null

    fun hasMatchingArtifact(scope: String, identity: PluginArtifactIdentity): Boolean =
        isSignerTrusted(identity) && stateStore.hasMatchingArtifact(scope, identity)

    private fun isSignerTrusted(identity: PluginArtifactIdentity): Boolean =
        identity.signerSha256 in (PluginTrustAnchors.fingerprintsBySource[identity.sourceId]
            ?: sourceStore.find(identity.sourceId)?.trustedFingerprints.orEmpty())

    fun updateAccountState(id: String, state: PluginAccountState, expectedIntentEpoch: Long) =
        synchronized(reloadLock) {
            if (canReconcile(id, expectedIntentEpoch) && stateStore.updateAccountState(id, state)) reload()
        }

    fun snapshot(): PluginPlatformSnapshot = stateStore.snapshot()

    private fun matchesScope(expected: String?): Boolean =
        expected == null || stateStore.snapshot().activeScope == expected

    fun installedPlugin(id: String): InstalledPluginRecord? = stateStore.record(id)

    fun customSources(): List<CustomPluginSource> = sourceStore.list()

    fun addCustomSource(source: CustomPluginSource): List<CustomPluginSource> = synchronized(reloadLock) {
        sourceStore.add(source).also { updated ->
            currentCustomSources.value = updated
            reload()
        }
    }

    fun removeCustomSource(id: String): List<CustomPluginSource> = synchronized(reloadLock) {
        sourceStore.remove(id).also { updated ->
            if (activeThirdPartySourceId.value == id) activeThirdPartySourceId.value = null
            currentCustomSources.value = updated
            reload()
        }
    }

    fun selectThirdPartySource(id: String?) {
        activeThirdPartySourceId.value = id
    }

    fun setGlobalEnabled(enabled: Boolean) = synchronized(reloadLock) {
        globalSwitchEpoch++
        stateStore.setGlobalEnabled(enabled)
        runCatching { reload() }
        Unit
    }

    fun setSafeMode(enabled: Boolean) = synchronized(reloadLock) {
        stateStore.setSafeMode(enabled)
        runCatching { reload() }
        Unit
    }

    suspend fun install(
        entry: PluginCatalogEntry,
        customSource: CustomPluginSource? = null,
        enableAfterInstall: Boolean = false,
        configJson: String? = null,
        updateGlobalEnabled: Boolean = false,
        expectedIntentEpoch: Long? = null,
        expectedScope: String? = null,
        commitIfCurrent: suspend (() -> Unit) -> Unit = { it() },
        onInstalled: (InstalledPluginRecord) -> Unit = {},
        expectedSignerSha256: String? = null,
        expectedAllowedCapabilities: Set<PluginCapability>? = null,
    ): PluginInstallResult {
        val pluginId = entry.manifest.id
        val sourceId = entry.manifest.sourceId
        val localInstall = expectedIntentEpoch == null
        val account = stateStore.accountState(pluginId)
        if (account != null && account.sourceId != sourceId) {
            return PluginInstallResult.Failed("请先卸载已授权的扩展，再从新来源安装")
        }
        val pinnedSigner = account?.signerSha256 ?: expectedSignerSha256
            ?: PluginTrustAnchors.fingerprintsBySource[sourceId]?.singleOrNull()
        if ((expectedSignerSha256 != null && pinnedSigner != expectedSignerSha256) ||
            (pinnedSigner == null && (!localInstall || configJson != null))) {
            return PluginInstallResult.Failed("扩展签名未获当前账号授权")
        }
        val (epoch, switchEpoch) = synchronized(reloadLock) {
            val epoch = expectedIntentEpoch ?: bumpIntentEpoch(pluginId).also { activeLocalInstalls[pluginId] = it }
            epoch to globalSwitchEpoch
        }
        val stale = PluginInstallResult.Failed("本地插件状态已更新，请重试")
        if (!stateStore.snapshot().accountReady || !localInstall && !canReconcile(pluginId, epoch)) {
            if (localInstall) synchronized(reloadLock) { activeLocalInstalls.remove(pluginId, epoch) }
            return stale
        }
        val effectiveSafeMode = stateStore.snapshot().safeMode &&
            (customSource != null || entry.manifest.sourceId !in PluginTrustAnchors.fingerprintsBySource)
        try {
            return installer.installWithCommit(entry, effectiveSafeMode, customSource, pinnedSigner, expectedAllowedCapabilities) { verified, persist ->
                var outcome: PluginInstallResult = stale
                commitIfCurrent {
                    synchronized(reloadLock) {
                        val current = if (localInstall) intentEpoch(pluginId) == epoch else canReconcile(pluginId, epoch)
                        val verifiedIdentity = PluginArtifactIdentity(pluginId, sourceId, verified.manifest.version, verified.signerFingerprint)
                        val previousAccount = stateStore.accountState(pluginId)
                        val stillAuthorized = previousAccount?.let {
                            it.sourceId == sourceId && (it.signerSha256 == null || it.signerSha256 == verifiedIdentity.signerSha256)
                        } ?: (localInstall || sourceId in PluginTrustAnchors.fingerprintsBySource)
                        if (current && matchesScope(expectedScope) && stillAuthorized && isSignerTrusted(verifiedIdentity)) {
                            val result = persist()
                            val record = InstalledPluginRecord(
                                manifest = result.manifest,
                                path = result.file.absolutePath,
                                sha256 = result.sha256,
                                signerFingerprint = result.signerFingerprint,
                                enabled = enableAfterInstall,
                                configJson = configJson,
                                cloudUpdateNeedsApproval = !localInstall &&
                                    previousAccount?.cloudUpdateNeedsApproval == true,
                                syncVersion = previousAccount?.syncVersion ?: 0L,
                            )
                            stateStore.save(record)
                            if (localInstall) bumpIntentEpoch(pluginId)
                            if (enableAfterInstall && updateGlobalEnabled && globalSwitchEpoch == switchEpoch) {
                                stateStore.setGlobalEnabled(true)
                            }
                            commitAndPublishLocked { onInstalled(record) }
                            outcome = result
                        }
                    }
                }
                outcome
            }
        } finally {
            if (localInstall) synchronized(reloadLock) {
                if (activeLocalInstalls[pluginId] == epoch) activeLocalInstalls.remove(pluginId)
            }
        }
    }

    fun setPluginEnabled(
        identity: PluginArtifactIdentity,
        enabled: Boolean,
        updateGlobalEnabled: Boolean = false,
        expectedIntentEpoch: Long? = null,
        expectedScope: String? = null,
        onCommitted: () -> Unit = {},
    ): Boolean = synchronized(reloadLock) {
        val id = identity.pluginId
        if (!matchesScope(expectedScope) || !isSignerTrusted(identity)) return@synchronized false
        if (stateStore.record(id)?.identity != identity) return@synchronized false
        if (expectedIntentEpoch == null) bumpIntentEpoch(id)
        if (expectedIntentEpoch != null && !canReconcile(id, expectedIntentEpoch)) return@synchronized false
        if (!stateStore.setEnabled(identity, enabled)) return@synchronized false
        if (enabled) {
            stateStore.snapshot().activeScope?.let { sandboxPool.resetCircuitBreaker(it, identity) }
        }
        if (enabled && updateGlobalEnabled) {
            globalSwitchEpoch++
            stateStore.setGlobalEnabled(true)
        }
        commitAndPublishLocked(revokeBeforeCommit = !enabled) { onCommitted() }
        true
    }

    fun setPluginConfigJson(
        identity: PluginArtifactIdentity,
        configJson: String?,
        expectedScope: String? = null,
        onCommitted: () -> Unit = {},
    ): Boolean = synchronized(reloadLock) {
        val scope = expectedScope ?: stateStore.snapshot().activeScope ?: return@synchronized false
        if (!hasMatchingArtifact(scope, identity)) return@synchronized false
        val id = identity.pluginId
        bumpIntentEpoch(id)
        stateStore.setConfigJson(id, configJson).also { changed ->
            if (changed) commitAndPublishLocked { onCommitted() }
        }
    }

    fun previewCloudUpdateApproval(
        identity: PluginArtifactIdentity,
        expectedScope: String? = null,
        expectedSyncVersion: Long? = null,
    ): PluginAccountState? = synchronized(reloadLock) {
        val scope = expectedScope ?: stateStore.snapshot().activeScope ?: return@synchronized null
        if (!matchesScope(scope) || !hasMatchingArtifact(scope, identity)) return@synchronized null
        stateStore.pendingCloudUpdateApprovalState(identity, expectedSyncVersion)
    }

    fun confirmCloudUpdateApproval(
        identity: PluginArtifactIdentity,
        expectedScope: String? = null,
        expectedSyncVersion: Long? = null,
        onCommitted: (PluginAccountState) -> Unit = {},
    ): Boolean = synchronized(reloadLock) {
        val scope = expectedScope ?: stateStore.snapshot().activeScope ?: return@synchronized false
        if (!matchesScope(scope) || !hasMatchingArtifact(scope, identity)) return@synchronized false
        val updated = stateStore.clearCloudUpdateApproval(identity, expectedSyncVersion) ?: return@synchronized false
        bumpIntentEpoch(identity.pluginId)
        commitAndPublishLocked { onCommitted(updated) }
        true
    }

    fun previewPendingCloudApproval(
        pluginId: String,
        expectedSourceId: String,
        expectedVersion: String,
        expectedSignerSha256: String? = null,
        expectedSyncVersion: Long? = null,
        expectedScope: String? = null,
    ): PluginAccountState? = synchronized(reloadLock) {
        if (!matchesScope(expectedScope)) return@synchronized null
        stateStore.pendingCloudRemovalState(
            id = pluginId,
            expectedSourceId = expectedSourceId,
            expectedVersion = expectedVersion,
            expectedSignerSha256 = expectedSignerSha256,
            expectedSyncVersion = expectedSyncVersion,
        )
    }

    fun dismissPendingCloudApproval(
        pluginId: String,
        expectedSourceId: String,
        expectedVersion: String,
        expectedSignerSha256: String? = null,
        expectedSyncVersion: Long? = null,
        expectedScope: String? = null,
        onCommitted: () -> Unit = {},
    ): Boolean = synchronized(reloadLock) {
        if (!matchesScope(expectedScope)) return@synchronized false
        stateStore.dismissPendingCloudApproval(
            id = pluginId,
            expectedSourceId = expectedSourceId,
            expectedVersion = expectedVersion,
            expectedSignerSha256 = expectedSignerSha256,
            expectedSyncVersion = expectedSyncVersion,
        ).also { changed ->
            if (changed) {
                bumpIntentEpoch(pluginId)
                commitAndPublishLocked { onCommitted() }
            }
        }
    }

    fun syncAccountPluginState(
        id: String,
        state: PluginAccountState?,
        expectedScope: String? = null,
    ) = synchronized(reloadLock) {
        if (matchesScope(expectedScope) && stateStore.syncAccountPlugin(id, state)) {
            reload()
        }
    }

    fun markInstallFailed(
        id: String,
        message: String,
        expectedIntentEpoch: Long? = null,
        expectedScope: String? = null,
    ) = synchronized(reloadLock) {
        if (!matchesScope(expectedScope)) return@synchronized
        if (expectedIntentEpoch != null && !canReconcile(id, expectedIntentEpoch)) return@synchronized
        if (stateStore.record(id) != null) {
            stateStore.setError(id, message)
            currentSnapshot.value = stateStore.snapshot()
        }
    }

    fun isArtifactHealthy(record: InstalledPluginRecord): Boolean {
        val artifact = File(record.path)
        if (!artifact.isFile || artifact.length() <= 0L) return false
        return runCatching {
            val verified = verifier.verify(artifact, record.manifest.sourceId)
            verified.manifest == record.manifest && verified.signerFingerprint == record.signerFingerprint &&
                verified.sha256.equals(record.sha256, ignoreCase = true)
        }.getOrDefault(false)
    }

    fun uninstall(
        id: String,
        expectedIntentEpoch: Long? = null,
        expectedScope: String? = null,
        onCommitted: () -> Unit = {},
    ): Boolean = synchronized(reloadLock) {
        if (!matchesScope(expectedScope)) return@synchronized false
        if (expectedIntentEpoch == null) bumpIntentEpoch(id)
        if (expectedIntentEpoch != null && !canReconcile(id, expectedIntentEpoch)) return@synchronized false
        val previousRecord = stateStore.record(id)
        stateStore.uninstall(id).also { changed ->
            if (changed) {
                val activeScope = stateStore.snapshot().activeScope
                if (activeScope != null && previousRecord != null) {
                    sandboxPool.resetCircuitBreaker(activeScope, previousRecord.identity)
                }
                commitAndPublishLocked(revokeBeforeCommit = true) { onCommitted() }
            }
        }
    }

    private inline fun commitAndPublishLocked(
        revokeBeforeCommit: Boolean = false,
        onCommitted: () -> Unit,
    ) {
        if (revokeBeforeCommit) {
            publishSandboxAuthStateLocked()
        }
        try {
            onCommitted()
        } finally {
            currentSnapshot.value = stateStore.snapshot()
            publishSandboxAuthStateLocked()
            reload()
        }
    }

    fun tripCircuitBreakerDisable(
        identity: PluginArtifactIdentity,
        expectedScope: String? = null,
        reason: String = com.oriva.plugin.sandbox.PluginCrashCircuitBreaker.TRIPPED_MESSAGE,
        onCommitted: () -> Unit = {},
    ): Boolean {
        val committedScope: String? = synchronized(reloadLock) {
            if (!matchesScope(expectedScope)) return@synchronized null
            if (stateStore.record(identity.pluginId)?.identity != identity) return@synchronized null
            bumpIntentEpoch(identity.pluginId)
            // setEnabled clears lastError; setError must run immediately after inside reloadLock (§5.2.3).
            stateStore.setEnabled(identity, false)
            stateStore.setError(identity.pluginId, reason)
            publishSandboxAuthStateLocked()
            reload()
            stateStore.snapshot().activeScope
        }
        if (committedScope == null) return false
        onCommitted()
        onCircuitBreakerPersistedDisable?.invoke(committedScope, identity, reason)
        return true
    }

    private fun publishSandboxAuthStateLocked() {
        val nextState = com.oriva.plugin.sandbox.SandboxPlatformEpochState.fromSnapshot(
            snapshot = stateStore.snapshot(),
            isSignerTrusted = ::isSignerTrusted,
        )
        sandboxPool.publishAndReconcileAuthState(nextState)
    }

    fun reload() {
        // Revoke stale callbacks immediately; validation and native initialization never run on UI.
        synchronized(reloadLock) {
            revision.incrementAndGet()
            try {
                PluginRuntimeRegistry.replace(emptyList())
            } catch (error: Exception) {
                android.util.Log.w("OrivaPlugin", "Plugin runtime cleanup failed", error)
            } finally {
                publishSandboxAuthStateLocked()
                currentSnapshot.value = stateStore.snapshot()
                reloadRequests.trySend(Unit)
            }
        }
    }

    companion object {
        @Volatile private var instance: PluginPlatform? = null

        fun get(context: Context): PluginPlatform = instance ?: synchronized(this) {
            instance ?: PluginPlatform(context).also { instance = it }
        }
    }
}

@Serializable
data class PluginCatalogDocument(
    val sourceId: String,
    val sourceType: PluginSourceType,
    val plugins: List<PluginCatalogItem>,
    val catalogFormatVersion: Int = 1,
)

@Serializable
data class PluginCatalogItem(
    val id: String,
    val name: String,
    val version: String,
    val contractVersion: Int,
    val entryPoint: String,
    val requiredCapabilities: Set<PluginCapability> = emptySet(),
    val description: String = "",
    val downloadUrl: String = "",
    val sha256: String = "",
    val type: PluginType = PluginType.DEX,
    val author: String? = null,
    val homepage: String? = null,
    val repository: String? = null,
    val license: String? = null,
    val artifact: String? = null,
) {
    fun toEntry(document: PluginCatalogDocument) = PluginCatalogEntry(
        manifest = PluginManifest(
            id = id,
            name = name,
            version = version,
            contractVersion = contractVersion,
            entryPoint = entryPoint,
            sourceId = document.sourceId,
            sourceType = document.sourceType,
            requiredCapabilities = requiredCapabilities,
            description = description,
            type = type,
            author = author,
            homepage = homepage,
            repository = repository,
            license = license,
        ),
        downloadUrl = downloadUrl,
        sha256 = sha256,
    )
}

object PluginCatalogCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun decode(
        raw: String,
        fallbackSourceId: String? = null,
        fallbackSourceType: PluginSourceType? = null,
    ): PluginCatalogDocument {
        val root = Json.parseToJsonElement(raw).jsonObject
        val normalizedRaw = if (fallbackSourceId != null && fallbackSourceType != null) {
            buildJsonObject {
                root.forEach { (k, v) -> put(k, v) }
                if ("sourceId" !in root) put("sourceId", fallbackSourceId)
                if ("sourceType" !in root) put("sourceType", fallbackSourceType.name)
                val plugins = root["plugins"] as? JsonArray
                if (plugins != null) {
                    put(
                        "plugins",
                        JsonArray(
                            plugins.map { el ->
                                val obj = el as? JsonObject ?: return@map el
                                val artifact = (obj["artifact"] as? JsonPrimitive)?.content
                                val dl = (obj["downloadUrl"] as? JsonPrimitive)?.content
                                if (dl.isNullOrBlank() && !artifact.isNullOrBlank()) {
                                    buildJsonObject {
                                        obj.forEach { (k, v) -> put(k, v) }
                                        put("downloadUrl", "./$artifact")
                                        if ("type" !in obj && artifact.endsWith(".pljs")) put("type", "js")
                                    }
                                } else {
                                    obj
                                }
                            }
                        )
                    )
                }
            }.toString()
        } else {
            raw
        }
        val normalizedRoot = Json.parseToJsonElement(normalizedRaw).jsonObject
        if ("catalogFormatVersion" in normalizedRoot) {
            val primitive = normalizedRoot.getValue("catalogFormatVersion") as? JsonPrimitive
                ?: throw IllegalArgumentException("Invalid catalogFormatVersion")
            require(!primitive.isString) { "catalogFormatVersion must be a JSON integer, not a string" }
            val parsed = primitive.content.toIntOrNull()
            require(parsed != null && parsed >= 1 && primitive.content == parsed.toString()) {
                "Invalid catalogFormatVersion: ${primitive.content}"
            }
        }
        return json.decodeFromString<PluginCatalogDocument>(normalizedRaw).let { document ->
            require(document.catalogFormatVersion >= 1) {
                "Unsupported catalogFormatVersion: ${document.catalogFormatVersion}"
            }
            require(document.sourceId.isNotBlank()) { "Catalog sourceId must not be blank" }
            val normalizedPlugins = document.plugins.map { item ->
                require(item.id.isNotBlank() && item.name.isNotBlank() && item.version.isNotBlank() && item.entryPoint.isNotBlank()) {
                    "Catalog item missing required text field"
                }
                require(item.contractVersion >= 1) { "Invalid catalog contractVersion: ${item.contractVersion}" }
                val resolvedDownload = item.downloadUrl.ifBlank {
                    item.artifact?.takeIf { it.isNotBlank() }?.let { "./$it" }.orEmpty()
                }
                require(resolvedDownload.isNotBlank()) { "Catalog item downloadUrl must not be blank" }
                if (resolvedDownload.contains(":")) {
                    val lower = resolvedDownload.trim().lowercase(java.util.Locale.ROOT)
                    require(lower.startsWith("http://") || lower.startsWith("https://")) {
                        "Unsafe catalog downloadUrl scheme"
                    }
                }
                item.copy(
                    downloadUrl = resolvedDownload,
                    author = PluginMetadataValidator.sanitizeOptionalText(item.author),
                    homepage = PluginMetadataValidator.requireOptionalHttpUrl(item.homepage, "homepage"),
                    repository = PluginMetadataValidator.requireOptionalHttpUrl(item.repository, "repository"),
                    license = PluginMetadataValidator.sanitizeOptionalText(item.license),
                )
            }
            document.copy(plugins = normalizedPlugins)
        }
    }
}

/** Installed by the application; transport is public and must never attach business credentials. */
object PluginPublicTransport {
    @Volatile var get: ((String) -> ByteArray)? = null
}

class PluginCatalogClient {
    fun fetch(
        url: String,
        lanAllowed: Boolean = false,
        fallbackSourceId: String? = null,
        fallbackSourceType: PluginSourceType? = null,
    ): PluginCatalogDocument {
        PluginPublicTransport.get?.let { get ->
            val document = PluginCatalogCodec.decode(
                get(url).toString(Charsets.UTF_8),
                fallbackSourceId = fallbackSourceId,
                fallbackSourceType = fallbackSourceType,
            )
            return document.copy(plugins = document.plugins.map {
                val resolved = URL(URL(url), it.downloadUrl).toString()
                it.copy(downloadUrl = PluginSourcePolicy.validateResolvedDownloadUrl(url, resolved, lanAllowed))
            })
        }
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/json")
            require(connection.responseCode in 200..299) { "Catalog request failed: ${connection.responseCode}" }
            val document = PluginCatalogCodec.decode(
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() },
                fallbackSourceId = fallbackSourceId,
                fallbackSourceType = fallbackSourceType,
            )
            document.copy(plugins = document.plugins.map { item ->
                val resolved = URL(URL(url), item.downloadUrl).toString()
                item.copy(downloadUrl = PluginSourcePolicy.validateResolvedDownloadUrl(url, resolved, lanAllowed))
            })
        } finally {
            connection.disconnect()
        }
    }
}
