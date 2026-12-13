package com.oriva.app.sync

import android.content.Context
import android.provider.Settings
import com.oriva.app.api.*
import com.oriva.app.api.dto.*
import com.oriva.app.record.EffectiveUserPluginsSnapshot
import com.oriva.app.record.RecordStore
import com.oriva.app.record.entity.UserPluginEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.sync.withLock

enum class MutationSyncStatus { SYNCED, OFFLINE_QUEUED, FAILED }

/** Single process entry point for UI/service intents; never retains an Activity. */
class AppSync private constructor(context: Context) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val api = ApiClient.create()
    private val records = RecordStore(app)
    private val relocationVerifier = RelocationVerifier()
    private val sseJson = Json { ignoreUnknownKeys = true }
    var beforePlanMapping: suspend (Long, Long) -> Unit = { _, _ -> }
    var afterGuestMerge: suspend (List<String>, String) -> Unit = { _, _ -> }
    var onUserPluginsPulled: (suspend (String, List<UserPluginEntity>) -> Unit)? = null
    var onPluginRecordsPulled: (suspend (List<SyncPluginRecordView>) -> Unit)? = null
    private val client = SyncClient(api, records, owner = { TokenStore.userId }) { old, new -> beforePlanMapping(old, new) }
    val cache = SyncOverviewCache(app.orivaPreferences)
    val foregroundGate = ForegroundSyncGate()
    val coordinator = SyncCoordinator(scope) {
        android.util.Log.i("OrivaSync", "coordinated-sync-start")
        try { supervisorScope {
            val weather = async { try { refreshWeather() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { } }
            try { sessionLock.withLock { synchronize() } } finally { weather.await() }
        } }
        finally { android.util.Log.i("OrivaSync", "coordinated-sync-end") }
    }
    val backendConnectionState = combine(ConnectionStore.state, coordinator.state) { connection, sync ->
        backendConnectionState(connection.config != null, sync)
    }.stateIn(scope, SharingStarted.Eagerly, backendConnectionState(ConnectionStore.state.value.config != null, coordinator.state.value))
    private val authLock = kotlinx.coroutines.sync.Mutex()
    private val registrationGate = DeviceRegistrationGate()
    private val sessionLock = kotlinx.coroutines.sync.Mutex()
    private val localIdentityLock = kotlinx.coroutines.sync.Mutex()
    private val weatherLock = kotlinx.coroutines.sync.Mutex()
    private val mergeOffer = kotlinx.coroutines.flow.MutableStateFlow<GuestMergeOffer?>(null)
    private val mergeJournal = GuestMergeJournal(app.orivaPreferences)
    val guestMergeOffer = mergeOffer.asStateFlow()
    private val uploads = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val identityGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val pluginWriteErrorState = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val pluginWriteError = pluginWriteErrorState.asStateFlow()
    private val sseClient = SseEventClient()
    private val pendingApprovalsState = kotlinx.coroutines.flow.MutableStateFlow<List<PendingApprovalView>>(emptyList())
    val pendingApprovals = pendingApprovalsState.asStateFlow()
    private val deviceRevokedState = kotlinx.coroutines.flow.MutableStateFlow(false)
    val deviceRevokedEvent = deviceRevokedState.asStateFlow()
    private val latestReleaseState = kotlinx.coroutines.flow.MutableStateFlow<ClientReleaseView?>(null)
    val latestRelease = latestReleaseState.asStateFlow()
    var onPlanRemovedForExecution: (() -> Unit)? = null

    private val appForeground = java.util.concurrent.atomic.AtomicBoolean(false)
    private val pendingApprovalModalActive = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var sseBackgroundDisconnectJob: Job? = null
    @Volatile private var sseNudgeDebounceJob: Job? = null
    private data class SseIdentity(val apiBaseUrl: String, val token: String, val deviceId: Long?, val fenceEpoch: Long)

    @Volatile private var activeSseIdentity: SseIdentity? = null
    @Volatile private var pendingLoginAccountByUrl: Pair<String, String>? = null
    private val sseLifecycleLock = Any()

    private val pluginWriteQueue = UserPluginWriteQueue(scope) { error ->
        android.util.Log.w("OrivaPluginSync", "Plugin local persistence failed", error)
        pluginWriteErrorState.value = error.message ?: "扩展状态保存失败，请重试"
        coordinator.pendingFeedback("扩展状态保存失败，请重试")
    }

    init {
        scope.launch {
            runCatching { sessionLock.withLock { recoverPendingRelocationIfNeeded() } }
        }
        scope.launch {
            kotlinx.coroutines.flow.combine(TokenStore.state.map { it.dataScope }.distinctUntilChanged(), records.localRevision,
                PlanTimingPreferences.enabled(app.orivaPreferences)) { _, _, _ -> Unit }
                .collect {
                    withLocalMutation {
                        try { com.oriva.app.record.PlanAlarmScheduler(app).reconcile(records) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Exception) { android.util.Log.w("OrivaAlarms", "Plan alarm reconciliation failed", error) }
                    }
                }
        }
        scope.launch {
            coordinator.state.collect { value ->
                android.util.Log.i("OrivaSync", "state=${value.phase} attempt=${value.attempts} revision=${value.revision}")
            }
        }
        scope.launch {
            var lastScope: String? = null
            var lastIds = emptySet<Long>()
            kotlinx.coroutines.flow.combine(
                TokenStore.state.map { it.dataScope }.distinctUntilChanged(),
                records.localRevision,
            ) { dataScope, _ -> dataScope }.collect { dataScope ->
                val reminders = com.oriva.app.record.ScheduleReminderScheduler(app)
                if (lastScope != dataScope) {
                    mergeOffer.value = mergeJournal.read(dataScope)
                    reminders.cancelAll()
                    lastIds = emptySet()
                    lastScope = dataScope
                }
                val activeRows = records.forScope(dataScope).schedules()
                val currentIds = activeRows.map { it.id }.toSet()
                (lastIds - currentIds).forEach { removedId -> reminders.cancel(removedId, dataScope) }
                val nowMs = System.currentTimeMillis()
                activeRows.forEach { row -> reminders.schedule(row, nowMs) }
                lastIds = currentIds
            }
        }
        scope.launch {
            kotlinx.coroutines.flow.combine(ConnectionStore.state, TokenStore.state) { conn, auth -> conn to auth }
                .collect { reconcileSseLifecycle() }
        }
        scope.launch {
            for (ownerScope in uploads) {
                try {
                    withTimeout(20_000) {
                        sessionLock.withLock {
                            pluginWriteQueue.awaitIdle()
                            if (ownerScope != records.currentScope() || ConnectionStore.state.value.config == null) return@withLock
                            val owner = TokenStore.userId
                            ensureSession()
                            client.pushPendingRecords()
                            if (ownerScope == records.currentScope()) coordinator.pendingFeedback(null)
                            runCatching {
                                pullAndReconcileSnapshotLocked(expectedOwner = owner, expectedScope = ownerScope)
                            }.onFailure { if (it is CancellationException) throw it }
                            refreshTodaySummaryLocked(owner)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    if (cancelled !is TimeoutCancellationException) throw cancelled
                    if (ownerScope == records.currentScope()) coordinator.pendingFeedback("未同步，已保留本机数据；可下拉重试")
                } catch (_: Exception) { if (ownerScope == records.currentScope()) coordinator.pendingFeedback("未同步，已保留本机数据；可下拉重试") }
            }
        }
    }

    /** Local commits never queue behind an unrelated network transfer. */
    suspend fun <T> withLocalMutation(block: suspend () -> T): T = localIdentityLock.withLock { block() }

    suspend fun setPunctualPlanStart(enabled: Boolean) = withLocalMutation {
        PlanTimingPreferences.setEnabled(app.orivaPreferences, enabled)
        com.oriva.app.record.PlanAlarmScheduler(app).reconcile(records)
    }

    fun localChangesCommitted() {
        localChangesCommittedForScope(records.currentScope())
    }

    private fun localChangesCommittedForScope(targetScope: String) {
        if (targetScope != records.currentScope()) return
        coordinator.pendingFeedback("未同步，已保留本机数据")
        uploads.trySend(targetScope)
    }

    /** Nudges the background uploader after awaiting any in-flight plugin DB mutations. */
    fun requestSilentPluginUpload() {
        val targetScope = records.currentScope()
        scope.launch {
            pluginWriteQueue.awaitIdle()
            if (targetScope == records.currentScope() &&
                ConnectionStore.state.value.config != null &&
                records.forScope(targetScope).pending().isNotEmpty()
            ) {
                uploads.trySend(targetScope)
            }
        }
    }

    fun currentDataScope(): String = records.currentScope()

    suspend fun effectiveUserPlugins(): List<UserPluginEntity> {
        pluginWriteQueue.awaitIdle()
        return records.effectiveUserPlugins()
    }

    suspend fun effectiveUserPluginsSnapshot(): EffectiveUserPluginsSnapshot {
        pluginWriteQueue.awaitIdle()
        return records.effectiveUserPluginsSnapshot()
    }

    suspend fun withUserPluginReconciliation(
        expected: UserPluginEntity,
        identity: UserPluginWriteIdentity,
        commit: () -> Unit,
    ) {
        pluginWriteQueue.awaitIdle()
        localIdentityLock.withLock {
            if (identity != captureUserPluginWriteIdentity() || expected.scope != identity.scope) return@withLock
            records.withEffectiveUserPluginsSnapshot { snapshot ->
                if (snapshot.scope == expected.scope && expected.pluginId !in snapshot.pendingIds &&
                    expected.pluginId !in failedPluginWrites[identity].orEmpty() &&
                    expected in snapshot.plugins
                ) commit()
            }
        }
    }

    suspend fun withUserPluginAccountProjection(
        scope: String,
        applyProjection: (EffectiveUserPluginsSnapshot) -> Unit,
    ) {
        pluginWriteQueue.awaitIdle()
        localIdentityLock.withLock {
            if (records.currentScope() == scope) {
                records.forScope(scope).withEffectiveUserPluginsSnapshot(applyProjection)
            }
        }
    }

    suspend fun userPlugin(pluginId: String, identity: UserPluginWriteIdentity = captureUserPluginWriteIdentity()): UserPluginEntity? {
        pluginWriteQueue.awaitIdle()
        return localIdentityLock.withLock {
            checkPluginWriteIdentity(identity)
            records.forScope(identity.scope).userPlugin(pluginId)
        }
    }

    data class UserPluginInstallAuthorization(
        val sourceId: String,
        val version: String,
        val signerSha256: String?,
        val configJson: String?,
    )

    suspend fun userPluginInstallAuthorization(pluginId: String, identity: UserPluginWriteIdentity): UserPluginInstallAuthorization? =
        userPlugin(pluginId, identity).installAuthorization()

    suspend fun withUserPluginInstallAuthorization(
        identity: UserPluginWriteIdentity,
        pluginId: String,
        expected: UserPluginInstallAuthorization?,
        commit: () -> Unit,
    ) = localIdentityLock.withLock {
        checkPluginWriteIdentity(identity)
        if (records.forScope(identity.scope).userPlugin(pluginId).installAuthorization() == expected) commit()
    }

    private fun UserPluginEntity?.installAuthorization(): UserPluginInstallAuthorization? =
        this?.takeUnless { it.deleted }?.let {
            UserPluginInstallAuthorization(it.sourceId, it.pluginVersion, it.signerSha256, it.configJson.takeIf { _ -> it.signerSha256 != null })
        }

    @ConsistentCopyVisibility
    data class UserPluginWriteIdentity internal constructor(
        val scope: String,
        internal val generation: Long,
        internal val connection: ConnectionState,
    )

    fun captureUserPluginWriteIdentity(): UserPluginWriteIdentity =
        UserPluginWriteIdentity(records.currentScope(), identityGeneration.get(), ConnectionStore.state.value)

    private data class UserPluginWrite(
        val pluginId: String,
        val pluginVersion: String,
        val sourceId: String,
        val enabled: Boolean,
        val configJson: String?,
        val deleted: Boolean,
        val preserveConfigWhenNull: Boolean,
        val signerSha256: String?,
    )

    // Guarded by localIdentityLock. Keep failed intents out of projection until a retry succeeds.
    private val failedPluginWrites = mutableMapOf<UserPluginWriteIdentity, MutableMap<String, UserPluginWrite>>()

    suspend fun withUserPluginWriteIdentity(identity: UserPluginWriteIdentity, commit: () -> Unit) {
        localIdentityLock.withLock {
            checkPluginWriteIdentity(identity)
            commit()
        }
    }

    data class PendingApprovalWritePlan(
        val enabled: Boolean,
        val configJson: String?,
        val deleted: Boolean,
        val syncVersion: Long,
    )

    data class UserPluginDurableState(
        val sourceId: String,
        val version: String,
        val enabled: Boolean,
        val configJson: String?,
        val deleted: Boolean,
        val signerSha256: String?,
        val cloudUpdateNeedsApproval: Boolean,
        val syncVersion: Long,
    )

    @Volatile
    var beforeApprovalRoomWrite: (suspend () -> Unit)? = null

    suspend fun commitPendingCloudApprovalChange(
        identity: UserPluginWriteIdentity,
        pluginId: String,
        expectedSourceId: String,
        expectedVersion: String,
        expectedSignerSha256: String? = null,
        expectedSyncVersion: Long? = null,
        preparePlatform: () -> PendingApprovalWritePlan?,
        onCommittedPlatform: (Long, UserPluginDurableState?) -> Unit,
        onRejectedRefreshPlatform: (UserPluginDurableState?) -> Unit,
    ): Boolean {
        checkPluginWriteIdentity(identity)
        return pluginWriteQueue.enqueueResult {
            var committed = false
            var targetScope: String? = null
            localIdentityLock.withLock {
                checkPluginWriteIdentity(identity)
                val scopedRecords = records.forScope(identity.scope)
                val plan = preparePlatform()
                if (plan == null) {
                    onRejectedRefreshPlatform(scopedRecords.userPlugin(pluginId)?.toDurableState())
                    return@withLock
                }
                val effectiveSyncVersion = expectedSyncVersion ?: plan.syncVersion
                beforeApprovalRoomWrite?.invoke()
                val saved = scopedRecords.saveApprovedUserPluginChange(
                    pluginId = pluginId,
                    pluginVersion = expectedVersion,
                    sourceId = expectedSourceId,
                    enabled = plan.enabled,
                    configJson = plan.configJson,
                    deleted = plan.deleted,
                    preserveConfigWhenNull = false,
                    signerSha256 = if (plan.deleted) null else expectedSignerSha256,
                    expectedCloudApproval = RecordStore.CloudPluginApprovalExpectation(
                        sourceId = expectedSourceId,
                        pluginVersion = expectedVersion,
                        signerSha256 = expectedSignerSha256,
                        syncVersion = effectiveSyncVersion,
                    ),
                )
                val latestDurable = scopedRecords.userPlugin(pluginId)?.toDurableState()
                if (saved) {
                    onCommittedPlatform(effectiveSyncVersion, latestDurable)
                    committed = true
                    targetScope = identity.scope
                } else {
                    onRejectedRefreshPlatform(latestDurable)
                }
            }
            if (committed && targetScope != null) {
                localChangesCommittedForScope(targetScope!!)
            }
            committed
        }.await()
    }

    private fun UserPluginEntity.toDurableState() = UserPluginDurableState(
        sourceId = sourceId,
        version = pluginVersion,
        enabled = enabled,
        configJson = configJson,
        deleted = deleted,
        signerSha256 = signerSha256,
        cloudUpdateNeedsApproval = cloudUpdateNeedsApproval,
        syncVersion = syncVersion,
    )

    private fun checkPluginWriteIdentity(identity: UserPluginWriteIdentity) {
        check(identity == captureUserPluginWriteIdentity()) { "账号或连接已切换，请重试扩展操作" }
    }

    fun recordUserPluginChangePersistent(
        pluginId: String,
        pluginVersion: String,
        sourceId: String,
        enabled: Boolean,
        configJson: String? = null,
        deleted: Boolean = false,
        preserveConfigWhenNull: Boolean = true,
        identity: UserPluginWriteIdentity = captureUserPluginWriteIdentity(),
        signerSha256: String? = null,
    ): Deferred<Unit> {
        val request = UserPluginWrite(pluginId, pluginVersion, sourceId, enabled, configJson, deleted, preserveConfigWhenNull, signerSha256)
        return pluginWriteQueue.enqueue {
            localIdentityLock.withLock {
                checkPluginWriteIdentity(identity)
                persistUserPluginWrite(identity, request)
            }
            localChangesCommittedForScope(identity.scope)
        }
    }

    fun retryUserPluginWrites() {
        val identity = captureUserPluginWriteIdentity()
        pluginWriteErrorState.value = null
        pluginWriteQueue.enqueue {
            var firstFailure: Exception? = null
            var committed = false
            localIdentityLock.withLock {
                checkPluginWriteIdentity(identity)
                for (request in failedPluginWrites[identity].orEmpty().values.toList()) {
                    try {
                        persistUserPluginWrite(identity, request)
                        committed = true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (firstFailure == null) firstFailure = error
                    }
                }
            }
            if (committed) localChangesCommittedForScope(identity.scope)
            firstFailure?.let { throw it }
        }
    }

    private suspend fun persistUserPluginWrite(identity: UserPluginWriteIdentity, request: UserPluginWrite) {
        try {
            records.forScope(identity.scope).saveUserPlugin(
                pluginId = request.pluginId,
                pluginVersion = request.pluginVersion,
                sourceId = request.sourceId,
                enabled = request.enabled,
                configJson = request.configJson,
                deleted = request.deleted,
                preserveConfigWhenNull = request.preserveConfigWhenNull,
                signerSha256 = request.signerSha256,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failedPluginWrites.getOrPut(identity) { mutableMapOf() }[request.pluginId] = request
            throw error
        }
        val failures = failedPluginWrites[identity]
        failures?.remove(request.pluginId)
        if (failures.isNullOrEmpty()) {
            failedPluginWrites.remove(identity)
            pluginWriteErrorState.value = null
        }
    }

    suspend fun refreshDevicesAndProfile(): SyncOverview {
        if (ConnectionStore.state.value.config == null) return cache.read(TokenStore.userId)
        ensureSession()
        val owner = TokenStore.userId
        var overview = runCatching { cache.read(owner) }.getOrDefault(SyncOverview())
        val devResponse = withTimeout(10_000) { api.devices() }
        check(devResponse.code == 0) { devResponse.message.ifBlank { "设备列表拉取失败" } }
        val devList = checkNotNull(devResponse.data)
        overview = overview.copy(deviceCount = devList.size, devices = devList)
        runCatching {
            val me = withTimeout(5_000) { api.me() }
            if (me.code == 0) {
                me.data?.let { profile ->
                    overview = overview.copy(
                        accountLabel = profile.accountMasked ?: overview.accountLabel,
                        instanceLabel = profile.instanceLabel ?: overview.instanceLabel,
                        deploymentEnabled = profile.deploymentEnabled ?: overview.deploymentEnabled,
                    )
                }
            }
        }
        if (owner == TokenStore.userId) cache.save(owner, overview)
        return overview
    }

    fun bestEffortCachePlugin(sourceId: String, pluginId: String, catalogUrl: String?) {
        if (ConnectionStore.state.value.config == null) return
        scope.launch {
            runCatching {
                ensureSession()
                withTimeout(10_000) {
                    api.cachePlugin(PluginCacheSyncRequest(sourceId = sourceId, pluginId = pluginId, catalogUrl = catalogUrl))
                }
            }
        }
    }

    /**
     * Safely relocates an enrolled connection to [nextConfig] using a signed ECDSA P-256 [proofDoc]:
     * pauses sync, cancels all in-flight OkHttp requests, verifies the proof offline against the
     * pinned public key, atomically migrates Room rows inside a single BEGIN IMMEDIATE transaction,
     * and enforces fresh destination login. Any verification failure clears auth state and isolates scopes.
     */
    suspend fun relocateConnection(
        nextConfig: ConnectionConfig,
        proofDoc: RelocationProofDocument?,
        nowMs: Long = System.currentTimeMillis(),
    ): Result<Unit> = withSessionChange {
        ApiClient.cancelAllRequests()
        recoverPendingRelocationIfNeeded()
        val roomNonces = runCatching { records.consumedRelocationNonces() }.getOrDefault(emptySet())
        val result = TokenStore.relocateConnection(
            store = app.orivaPreferences,
            nextConfig = nextConfig,
            proofDoc = proofDoc,
            verifier = relocationVerifier,
            extraConsumedNonces = roomNonces,
            nowMs = nowMs,
        ) { sourceScope, destinationScope, instanceId, nonce ->
            records.migrateScopeAtomically(
                sourceScope = sourceScope,
                destinationScope = destinationScope,
                consumedNonce = nonce,
                instanceId = instanceId,
                nowMs = nowMs,
            )
        }
        mergeOffer.value = null
        result
    }

    private suspend fun recoverPendingRelocationIfNeeded() {
        TokenStore.recoverPendingRelocationIfNeeded(app.orivaPreferences) { sourceScope, destinationScope, instanceId, nonce ->
            records.migrateScopeAtomically(
                sourceScope = sourceScope,
                destinationScope = destinationScope,
                consumedNonce = nonce,
                instanceId = instanceId,
                allowIdempotentNonce = true,
            )
        }
    }

    private suspend fun verifyAndEnrollInstanceIdentityStrict(
        expectedConnection: ConnectionState = ConnectionStore.state.value,
    ) {
        verifyAndEnrollInstanceIdentity(
            store = app.orivaPreferences,
            expectedConnection = expectedConnection,
            fetchIdentity = { nonce -> withTimeout(5_000) { api.instanceIdentity(nonce) } },
            migrateScope = { sourceScope, destinationScope ->
                records.migrateScopeAtomically(sourceScope = sourceScope, destinationScope = destinationScope)
            },
            onMismatchCleared = { mergeOffer.value = null },
        )
    }

    suspend fun commitLogin(
        auth: AuthResponse,
        connection: ConnectionState,
        expectedFenceEpoch: Long = TokenStore.currentFenceEpoch(),
        account: String? = null,
    ): Long? = withSessionChange {
        recoverPendingRelocationIfNeeded()
        val previous = TokenStore.state.value
        val guestId = auth.guestUserId ?: previous.session.guestUserId
        val sources = selectLoginGuestMergeSources(previous, connection, guestId)
        val count = records.guestContentCount(sources)
        val sourceScope = if (sources.size > 1) sources.last() else null
        val previousVerifiedNs = previous.namespaceId?.takeIf {
            !previous.session.signedIn &&
                previous.identityVerified &&
                !previous.provisional &&
                isOpaqueNamespaceId(it) &&
                it == connection.namespaceId &&
                guestId != null &&
                previous.session.userId == guestId &&
                previous.dataScope == "$it\n$guestId"
        }
        val proof = if (previousVerifiedNs != null) {
            previous.session.token ?: sourceScope?.let { mergeJournal.proof(it) }
        } else {
            null
        }
        if (proof != null && previousVerifiedNs != null && guestId != null) {
            if (sourceScope != null) mergeJournal.saveProof(sourceScope, proof)
            mergeJournal.saveGuestProof(previousVerifiedNs, guestId, proof)
        }

        // Commit session in quarantine first (provisional = true) guarded by expectedFenceEpoch, and
        // fail closed unless backend ECDSA challenge-response verification succeeds.
        TokenStore.save(
            store = app.orivaPreferences,
            value = AuthSession(auth.token, auth.userId, auth.deviceId, guestId, true, auth.deviceUid),
            expectedConnection = connection,
            provisional = true,
            expectedFenceEpoch = expectedFenceEpoch,
        )
        try {
            verifyAndEnrollInstanceIdentityStrict(ConnectionStore.state.value)
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                TokenStore.clearProvisionalSession(app.orivaPreferences)
            }
            mergeOffer.value = null
            throw t
        }

        val apiBaseUrl = connection.config?.apiBaseUrl
        val effectiveAccount = account?.takeIf { it.isNotBlank() }
            ?: pendingLoginAccountByUrl?.takeIf { it.first == apiBaseUrl }?.second
        if (!auth.deviceUid.isNullOrBlank()) {
            TokenStore.recordAdoptedDeviceUid(
                store = app.orivaPreferences,
                apiBaseUrl = apiBaseUrl,
                account = effectiveAccount,
                userId = auth.userId,
                adoptedDeviceUid = auth.deviceUid,
            )
        }
        if (pendingLoginAccountByUrl?.first == apiBaseUrl) {
            pendingLoginAccountByUrl = null
        }

        val enrolledState = TokenStore.state.value
        val enrolledNs = enrolledState.namespaceId?.takeIf {
            enrolledState.identityVerified && !enrolledState.provisional && isOpaqueNamespaceId(it)
        }
        if (proof != null && enrolledNs != null && guestId != null && enrolledNs == previousVerifiedNs) {
            mergeJournal.saveGuestProof(enrolledNs, guestId, proof)
        }
        val accountScope = enrolledState.dataScope
        val offer = resolveRetainedGuestMergeOffer(
            mergeJournal = mergeJournal,
            sources = sources,
            guestId = guestId,
            count = count,
            accountScope = accountScope,
            directProof = proof,
            enrolledNamespaceId = enrolledNs,
        )
        // Write before switching identity so a process death cannot hide the pending decision.
        if (offer.count > 0 || guestId != null) mergeJournal.save(offer)
        if (offer.count == 0 && guestId == null) return@withSessionChange null
        mergeOffer.value = offer
        if (!previous.hasSignedInBefore) {
            try { mergeGuest(offer) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null } // The offer remains visible; guest data is still untouched.
        } else null
    }

    suspend fun chooseGuestMerge(merge: Boolean) = withSessionChange {
        val offer = mergeOffer.value ?: return@withSessionChange
        if (!isAllowedGuestMergeOffer(offer)) {
            mergeJournal.clearOfferAndProofs(offer)
            mergeOffer.value = null
            throw IllegalArgumentException("拒绝合并来源未校验或包含历史 URL 作用域的游客数据")
        }
        check(offer.accountScope == records.currentScope()) { "登录账号已变化" }
        if (merge) mergeGuest(offer) else { mergeJournal.clearOfferAndProofs(offer); mergeOffer.value = null }
    }

    private suspend fun mergeGuest(offer: GuestMergeOffer): Long = executeVerifiedGuestMerge(
        offer = offer,
        authState = TokenStore.state.value,
        canSync = TokenStore.canSync,
        mergeJournal = mergeJournal,
        mergeOfferState = mergeOffer,
        callMergeApi = { req -> api.merge(req) },
        onAccepted = { verifiedOffer ->
            records.acceptGuestData(verifiedOffer.sourceScopes)
            afterGuestMerge(verifiedOffer.sourceScopes, records.currentScope())
            val reminders = com.oriva.app.record.ScheduleReminderScheduler(app)
            records.schedules().forEach { reminders.schedule(it) }
            try { client.pull() } catch (c: CancellationException) { throw c } catch (_: Exception) {}
        },
    )

    /** Identity commit/merge cannot overlap an automatic transfer authenticated as the old identity. */
    suspend fun <T> withSessionChange(block: suspend () -> T): T = sessionLock.withLock {
        pluginWriteQueue.awaitIdle()
        localIdentityLock.withLock {
            val previousIdentity = captureUserPluginWriteIdentity()
            val previousScope = previousIdentity.scope
            identityGeneration.incrementAndGet()
            val previousConnection = ConnectionStore.state.value
            try {
                block()
            } finally {
                identityGeneration.incrementAndGet()
                // A scope round trip rebuilds the appearance from durable Room state.
                if (records.currentScope() != previousScope) {
                    failedPluginWrites.clear()
                    pluginWriteErrorState.value = null
                } else {
                    val retained = failedPluginWrites.remove(previousIdentity)
                    if (retained != null) {
                        failedPluginWrites[captureUserPluginWriteIdentity()] = retained
                    } else {
                        failedPluginWrites.clear()
                        pluginWriteErrorState.value = null
                    }
                }
                if (ConnectionStore.state.value.config == null || ConnectionStore.state.value != previousConnection) coordinator.clearError()
            }
        }
    }

    /** Caller holds the session lock and has checked a successful merge response. */
    suspend fun acceptMergedHistory(guestId: Long) {
        check(TokenStore.canSync)
        records.claimMergedHistory(checkNotNull(ConnectionStore.state.value.effectiveScopeKey),guestId)
    }

    private suspend fun ensureSession() {
        authLock.lock()
        try {
            recoverPendingRelocationIfNeeded()
            TokenStore.restore(app.orivaPreferences)
            if (!TokenStore.hasSession) {
                requireAutomaticRegistration(TokenStore.canRegisterDevice, TokenStore.state.value)
                val uid = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID) ?: "android-dev"
                val capturedFenceEpoch = TokenStore.currentFenceEpoch()
                val registerConnection = ConnectionStore.state.value
                val auth = registrationGate.register(registerConnection) {
                    val req = buildPopGuestRegisterRequest(uid, currentAndroidDeviceName())
                    api.deviceRegister(req)
                }
                localIdentityLock.withLock {
                    TokenStore.save(
                        store = app.orivaPreferences,
                        value = AuthSession(auth.token, auth.userId, auth.deviceId, auth.userId, signedIn = false, deviceUid = auth.deviceUid ?: uid),
                        expectedConnection = registerConnection,
                        provisional = true,
                        expectedFenceEpoch = capturedFenceEpoch,
                    )
                    try {
                        verifyAndEnrollInstanceIdentityStrict(ConnectionStore.state.value)
                    } catch (t: Throwable) {
                        withContext(NonCancellable) {
                            TokenStore.clearProvisionalSession(app.orivaPreferences)
                        }
                        throw t
                    }
                    records.acceptGuestData(listOf("local\nlocal"))
                }
            } else {
                verifyExistingSessionOrClearProvisional(
                    store = app.orivaPreferences,
                    verify = { verifyAndEnrollInstanceIdentityStrict(ConnectionStore.state.value) },
                )
            }
            check(TokenStore.canSync) { "本机数据属于原账号，自动同步已暂停，请登录原账号" }
            check(TokenStore.state.value.validity != AuthValidity.REJECTED) { "登录已过期，请重新登录" }
            check(!TokenStore.state.value.provisional && TokenStore.state.value.identityVerified) {
                "实例密码学身份尚未验证，自动同步已阻止"
            }
            if (!TokenStore.signedIn) localIdentityLock.withLock { records.acceptGuestData(listOf("local\nlocal")) }
            ensureDevicePublicKeyBoundIfNeeded()
        } finally { authLock.unlock() }
    }
    suspend fun awaitPendingPluginWrites() {
        pluginWriteQueue.awaitIdle()
    }

    /** Flushes pending local writes and immediately pulls remote plugin/account state when connected. */
    suspend fun syncMutationNow(): MutationSyncStatus {
        pluginWriteQueue.awaitIdle()
        if (ConnectionStore.state.value.config == null) return MutationSyncStatus.OFFLINE_QUEUED
        val expectedScope = records.currentScope()
        return try {
            withTimeout(20_000) {
                sessionLock.withLock {
                    pluginWriteQueue.awaitIdle()
                    if (ConnectionStore.state.value.config == null || records.currentScope() != expectedScope) {
                        return@withLock MutationSyncStatus.OFFLINE_QUEUED
                    }
                    val owner = TokenStore.userId
                    ensureSession()
                    client.pushPendingRecords()
                    pullAndReconcileSnapshotLocked(expectedOwner = owner, expectedScope = expectedScope)
                    refreshTodaySummaryLocked(owner)
                    if (expectedScope == records.currentScope()) coordinator.pendingFeedback(null)
                    MutationSyncStatus.SYNCED
                }
            }
        } catch (cancelled: CancellationException) {
            if (cancelled !is TimeoutCancellationException) throw cancelled
            if (expectedScope == records.currentScope()) coordinator.pendingFeedback("未同步，已保留本机数据；可下拉重试")
            MutationSyncStatus.FAILED
        } catch (_: Exception) {
            if (expectedScope == records.currentScope()) coordinator.pendingFeedback("未同步，已保留本机数据；可下拉重试")
            MutationSyncStatus.FAILED
        }
    }

    private suspend fun refreshTodaySummaryLocked(owner: Long?) {
        val todayResp = runCatching {
            withTimeout(5_000) { api.today(java.util.TimeZone.getDefault().id) }
        }.getOrNull()
        if (todayResp?.code == 0 && todayResp.data != null &&
            owner == TokenStore.userId && ConnectionStore.state.value.config != null
        ) {
            val currentOverview = runCatching { cache.read(owner) }.getOrDefault(SyncOverview())
            val nextToday = todayResp.data
            if (currentOverview.today != nextToday) {
                cache.save(owner, currentOverview.copy(today = nextToday))
                coordinator.notifyOverviewUpdated()
            }
        }
    }

    private suspend fun reconcilePulledSnapshot(
        pulled: SyncPullResponse,
        pushSucceeded: Boolean,
        expectedScope: String,
    ) {
        val safeProjection = selectSafePulledUserPlugins(
            pushSucceeded = pushSucceeded,
            hasPulledUserPlugins = pulled.userPlugins != null,
            expectedScope = expectedScope,
            awaitPendingWrites = { pluginWriteQueue.awaitIdle() },
            readEffectiveSnapshot = { records.effectiveUserPluginsSnapshot() },
        )
        if (safeProjection != null) {
            onUserPluginsPulled?.invoke(safeProjection.scope, safeProjection.plugins)
        }
        pulled.pluginRecords?.let { onPluginRecordsPulled?.invoke(it) }
    }

    private suspend fun pullAndReconcileSnapshotLocked(expectedOwner: Long?, expectedScope: String) {
        val pulled = withTimeout(10_000) { client.pull() } ?: return
        if (expectedOwner == TokenStore.userId) {
            reconcilePulledSnapshot(pulled, pushSucceeded = true, expectedScope = expectedScope)
        }
    }

    private suspend fun synchronize() {
        if (ConnectionStore.state.value.config == null) return
        ensureSession()
        val owner = TokenStore.userId
        val syncScope = records.currentScope()
        var overview = try { cache.read(owner) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { SyncOverview() } // A corrupt cache must be repairable by a successful refresh.
        val failures = mutableListOf<Exception>()
        suspend fun part(block: suspend () -> Unit) {
            if (TokenStore.state.value.validity == AuthValidity.REJECTED) return
            try { block() }
            catch (e: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); failures += e }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { failures += e }
        }
        pluginWriteQueue.awaitIdle()
        var pushSucceeded = false
        part {
            client.pushPendingRecords()
            pushSucceeded = true
        }
        var pulledSnapshot: SyncPullResponse? = null
        part { pulledSnapshot = withTimeout(10_000) { client.pull() } }
        part { withTimeout(30_000) { client.pullHistory() } }
        part { val r = withTimeout(10_000) { api.today(java.util.TimeZone.getDefault().id) }; check(r.code == 0); overview = overview.copy(today = checkNotNull(r.data)) }
        part {
            val reports = fetchReportScopes { period -> withTimeout(10_000) { api.stats(period) } }
            overview = overview.withReportScopes(reports, System.currentTimeMillis())
        }
        part { val r = withTimeout(10_000) { api.devices() }; check(r.code == 0); val devices = checkNotNull(r.data); overview = overview.copy(deviceCount = devices.size, devices = devices) }
        try {
            val me = withTimeout(5_000) { api.me() }
            if (me.code == 0 && me.data != null) {
                verifyAndEnrollInstanceIdentityStrict(ConnectionStore.state.value)
                overview = overview.copy(
                    accountLabel = me.data?.accountMasked ?: overview.accountLabel,
                    instanceLabel = me.data?.instanceLabel ?: overview.instanceLabel,
                    deploymentEnabled = me.data?.deploymentEnabled ?: overview.deploymentEnabled,
                )
            }
        } catch (e: CancellationException) { throw e } catch (e: SecurityException) { throw e } catch (_: Exception) { }
        // Never assign a response received across an identity change to the new account.
        if (owner == TokenStore.userId) cache.save(owner, overview)
        pulledSnapshot?.let { pulled ->
            if (owner == TokenStore.userId) {
                try {
                    reconcilePulledSnapshot(pulled, pushSucceeded = pushSucceeded, expectedScope = syncScope)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Plugin auto-fetch/reload never blocks core plan & schedule synchronization.
                }
            }
        }
        if (failures.isNotEmpty()) throw failures.first()
    }
    fun weatherLocationChanged(): Job = scope.launch {
        try { withTimeout(20_000) { refreshWeather() } }
        catch (cancelled: CancellationException) { if(cancelled !is TimeoutCancellationException) throw cancelled }
        catch (_: Exception) { }
    }
    private suspend fun refreshWeather(): Unit = weatherLock.withLock {
        val weatherStore = WeatherStore(app.orivaPreferences)
        val manual = weatherStore.location()
        val location = manual ?: SystemLocationProvider.get(app).resolve()
        if (location != null) WeatherClient().current(location)?.let { snapshot ->
            if (weatherStore.location() == manual && (manual != null || app.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED)) weatherStore.saveSnapshot(snapshot)
        }
    }
    /** Mutations and service telemetry preserve reliable pending uploads without a full pull. */
    suspend fun pushPendingRecords() = withTimeout(20_000) { sessionLock.withLock {
        pluginWriteQueue.awaitIdle()
        if (ConnectionStore.state.value.config == null) return@withLock
        if (records.pending().isEmpty()) return@withLock
        ensureSession()
        client.pushPendingRecords()
    } }

    /** A choice is a manual sync intent, serialized with connection/account changes. */
    suspend fun resolveConfirmation(expected: com.oriva.app.record.SyncConfirmation, keepMine: Boolean) {
        sessionLock.withLock {
            ensureSession()
            check(expected.scope.isNotEmpty() && expected.scope == records.currentScope()) {
                "账号已变化，请重新查看冲突记录"
            }
            client.pull() // Re-read before applying the precise versions displayed in the dialog.
            records.resolveConfirmation(expected, keepMine)
        }
        coordinator.refresh()
    }
    suspend fun approveBulkDeletion(expected: com.oriva.app.record.BulkDeletion) {
        sessionLock.withLock {
            ensureSession()
            records.approveBulkDeletion(expected)
        }
        coordinator.refresh()
    }

    fun currentDeviceUid(): String =
        Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID) ?: "android-dev"

    fun setAppForeground(visible: Boolean) {
        val prev = appForeground.getAndSet(visible)
        if (visible) {
            sseBackgroundDisconnectJob?.cancel()
            sseBackgroundDisconnectJob = null
            reconcileSseLifecycle()
            if (!prev) {
                scope.launch { refreshPendingApprovals() }
            }
        } else {
            sseBackgroundDisconnectJob?.cancel()
            sseBackgroundDisconnectJob = scope.launch {
                delay(15_000L)
                if (!appForeground.get() && !pendingApprovalModalActive.get()) {
                    synchronized(sseLifecycleLock) {
                        activeSseIdentity = null
                        sseClient.stop()
                    }
                }
            }
        }
    }

    fun setPendingApprovalModalActive(active: Boolean) {
        pendingApprovalModalActive.set(active)
        if (!active && !appForeground.get()) {
            reconcileSseLifecycle()
        }
    }

    private fun reconcileSseLifecycle() {
        synchronized(sseLifecycleLock) {
            val sseFenceEpoch = TokenStore.currentFenceEpoch()
            val conn = ConnectionStore.state.value.config
            val auth = TokenStore.state.value
            val token = auth.session.token.takeUnless { auth.signedOut }
            val usable = auth.session.usable && !auth.provisional && auth.identityVerified && !token.isNullOrBlank()
            val shouldKeep = usable && (appForeground.get() || pendingApprovalModalActive.get())
            if (!shouldKeep || conn == null || token == null) {
                activeSseIdentity = null
                sseClient.stop()
                return
            }
            val sseToken = token
            val sseDeviceId = auth.session.deviceId
            val nextIdentity = SseIdentity(conn.apiBaseUrl, sseToken, sseDeviceId, sseFenceEpoch)
            if (activeSseIdentity == nextIdentity) return
            activeSseIdentity = nextIdentity
            sseClient.start(
                config = conn,
                token = sseToken,
                localDeviceId = sseDeviceId,
                onFrame = { frame -> handleSseFrame(frame, nextIdentity) },
                onTerminalStop = { httpCode, businessCode ->
                    if (httpCode == 401 || businessCode == 1001) {
                        signOutRevokedSession(nextIdentity)
                    }
                },
            )
        }
    }

    private fun handleSseFrame(frame: SseEventClient.SseFrame, identity: SseIdentity) {
        when (frame.event) {
            "sync.nudge" -> {
                val obj = frame.payload(sseJson)
                val sourceDeviceId = obj?.get("sourceDeviceId")?.jsonPrimitive?.longOrNull
                if (sourceDeviceId != null && sourceDeviceId == TokenStore.deviceId) return
                sseNudgeDebounceJob?.cancel()
                sseNudgeDebounceJob = scope.launch {
                    delay(500L)
                    if (appForeground.get() && TokenStore.canSync) {
                        coordinator.refresh()
                    }
                }
            }
            "device.approval.requested" -> {
                val obj = frame.payload(sseJson) ?: return
                val view = runCatching { sseJson.decodeFromJsonElement<PendingApprovalView>(obj) }.getOrNull() ?: return
                if (view.requestId.isBlank() || view.decisionNonce.isNullOrBlank()) return
                pendingApprovalsState.value = listOf(view) + pendingApprovalsState.value.filterNot { it.requestId == view.requestId }
            }
            "device.approval.resolved" -> {
                val obj = frame.payload(sseJson) ?: return
                val reqId = obj["requestId"]?.jsonPrimitive?.contentOrNull ?: return
                pendingApprovalsState.value = pendingApprovalsState.value.filterNot { it.requestId == reqId }
            }
            "device.revoked" -> {
                processDeviceRevokedFrame(
                    frame = frame,
                    json = sseJson,
                    myDeviceId = identity.deviceId,
                    onSelfRevoked = { signOutRevokedSession(identity) },
                    onOtherDeviceRevoked = {
                        scope.launch {
                            if (TokenStore.currentFenceEpoch() != identity.fenceEpoch ||
                                TokenStore.token != identity.token || TokenStore.deviceId != identity.deviceId
                            ) return@launch
                            runCatching { refreshDevicesAndProfile() }
                            coordinator.refresh()
                        }
                    },
                )
            }
        }
    }

    private fun signOutRevokedSession(identity: SseIdentity) {
        scope.launch {
            val signedOut = try {
                TokenStore.signOutIfMatches(app.orivaPreferences, identity.token, identity.deviceId, identity.fenceEpoch)
            } catch (error: java.io.IOException) {
                android.util.Log.w("OrivaSync", "Could not clear revoked session", error)
                false
            }
            if (signedOut) {
                pendingApprovalsState.value = emptyList()
                deviceRevokedState.value = true
            }
        }
    }

    fun consumeDeviceRevokedEvent() {
        deviceRevokedState.value = false
    }

    suspend fun refreshPendingApprovals() {
        val auth = TokenStore.state.value
        if (ConnectionStore.state.value.config == null || !TokenStore.canSync || !auth.session.signedIn) return
        val res = runCatching { withTimeout(5_000) { api.pendingApprovals() } }.getOrNull()
        if (res?.code == 0 && res.data != null) {
            pendingApprovalsState.value = res.data.orEmpty()
        }
    }

    suspend fun submitApprovalDecision(
        requestId: String,
        decision: String,
        verificationCode: String?,
    ): ApiResponse<ApprovalDecisionResult> {
        val decisionNonce = pendingApprovalsState.value.firstOrNull { it.requestId == requestId }?.decisionNonce
        if (decisionNonce.isNullOrBlank()) return ApiResponse(code = 1005, message = "审批凭据已失效")
        val res = api.submitApprovalDecision(requestId, ApprovalDecisionRequest(decision, decisionNonce, verificationCode))
        if (res.code == 0 || res.code == 1005) {
            pendingApprovalsState.value = pendingApprovalsState.value.filterNot { it.requestId == requestId }
        }
        return res
    }

    suspend fun deviceUidForAccount(
        account: String?,
        apiBaseUrl: String? = ConnectionStore.state.value.config?.apiBaseUrl,
    ): String = TokenStore.resolveAdoptedDeviceUid(
        store = app.orivaPreferences,
        apiBaseUrl = apiBaseUrl,
        account = account,
        fallbackUid = currentDeviceUid(),
    )

    suspend fun buildPopLoginRequest(
        account: String,
        password: String?,
        code: String?,
        deviceName: String? = currentAndroidDeviceName(),
    ): LoginRequest {
        val apiBaseUrl = ConnectionStore.state.value.config?.apiBaseUrl
        if (!apiBaseUrl.isNullOrBlank() && account.isNotBlank()) {
            pendingLoginAccountByUrl = apiBaseUrl to TokenStore.normalizeAccountKey(account)
        }
        val uid = deviceUidForAccount(account, apiBaseUrl)
        val proof = runCatching {
            val ch = withTimeout(4_000) { api.loginChallenge(LoginChallengeRequest(uid)) }
            val d = ch.takeIf { it.code == 0 }?.data ?: return@runCatching null
            DeviceIdentityKeyStore.buildLoginProof(account, uid, d.challengeId, d.challengeNonce)
        }.getOrNull()
        return LoginRequest(
            account = account,
            password = password,
            code = code,
            deviceUid = uid,
            deviceName = deviceName,
            platform = "android",
            devicePublicKey = proof?.devicePublicKey,
            challengeId = proof?.challengeId,
            deviceSignature = proof?.deviceSignature,
        )
    }

    suspend fun buildPopRegisterRequest(
        account: String,
        code: String,
        password: String?,
        deviceName: String? = currentAndroidDeviceName(),
    ): RegisterRequest {
        val uid = currentDeviceUid()
        val proof = runCatching {
            val ch = withTimeout(4_000) { api.loginChallenge(LoginChallengeRequest(uid)) }
            val d = ch.takeIf { it.code == 0 }?.data ?: return@runCatching null
            DeviceIdentityKeyStore.buildRegisterProof(account, uid, d.challengeId, d.challengeNonce)
        }.getOrNull()
        return RegisterRequest(
            account = account,
            code = code,
            password = password,
            deviceUid = uid,
            deviceName = deviceName,
            platform = "android",
            devicePublicKey = proof?.devicePublicKey,
            challengeId = proof?.challengeId,
            deviceSignature = proof?.deviceSignature,
        )
    }

    private suspend fun buildPopGuestRegisterRequest(uid: String, deviceName: String): DeviceRegisterRequest {
        val proof = runCatching {
            val ch = withTimeout(4_000) { api.loginChallenge(LoginChallengeRequest(uid)) }
            val d = ch.takeIf { it.code == 0 }?.data ?: return@runCatching null
            DeviceIdentityKeyStore.buildGuestReuseProof(uid, d.challengeId, d.challengeNonce)
        }.getOrNull()
        return DeviceRegisterRequest(
            deviceUid = uid,
            deviceName = deviceName,
            platform = "android",
            devicePublicKey = proof?.devicePublicKey,
            challengeId = proof?.challengeId,
            deviceSignature = proof?.deviceSignature,
        )
    }

    private suspend fun ensureDevicePublicKeyBoundIfNeeded() {
        val auth = TokenStore.state.value
        val conn = ConnectionStore.state.value.config ?: return
        val uid = auth.session.userId ?: return
        val did = auth.session.deviceId ?: return
        if (!TokenStore.hasSession || auth.provisional || !auth.identityVerified || auth.signedOut) return
        val prefs = app.getSharedPreferences("oriva_device_pop_bound", Context.MODE_PRIVATE)
        val markerKey = "${conn.apiBaseUrl}|$uid|$did"
        if (prefs.getBoolean(markerKey, false)) return
        runCatching {
            val deviceUid = auth.session.deviceUid?.takeIf { it.isNotBlank() }
                ?: TokenStore.resolveAdoptedDeviceUidByUser(app.orivaPreferences, conn.apiBaseUrl, uid, currentDeviceUid())
            val ch = withTimeout(4_000) { api.loginChallenge(LoginChallengeRequest(deviceUid)) }
            val d = ch.takeIf { it.code == 0 }?.data ?: return
            val pop = DeviceIdentityKeyStore.buildBindPublicKeyProof(uid, did, deviceUid, d.challengeId, d.challengeNonce)
            val bound = withTimeout(4_000) {
                api.bindCurrentDevicePublicKey(BindPublicKeyRequest(pop.devicePublicKey, pop.challengeId, pop.deviceSignature))
            }
            if (bound.code == 0 || bound.code == 1409) {
                prefs.edit().putBoolean(markerKey, true).apply()
            }
        }
    }

    suspend fun claimPendingApproval(
        requestId: String,
        pendingToken: String,
        connection: ConnectionState = ConnectionStore.state.value,
        expectedFenceEpoch: Long = TokenStore.currentFenceEpoch(),
        account: String? = null,
    ): ApiResponse<AuthResponse> {
        val res = api.claimApproval(requestId, emptyMap(), "Bearer $pendingToken")
        val data = res.data
        if (res.code == 0 && data?.token != null && data.userId != null && data.deviceId != null) {
            commitLogin(data, connection, expectedFenceEpoch, account = account)
        }
        return res
    }

    suspend fun checkClientRelease(clientVersion: String, versionCode: Int): ClientReleaseView? {
        if (ConnectionStore.state.value.config == null || !TokenStore.canSync) return null
        return runCatching {
            val res = withTimeout(5_000) { api.clientRelease("android", clientVersion, versionCode) }
            res.takeIf { it.code == 0 }?.data?.also { latestReleaseState.value = it }
        }.getOrNull()
    }

    suspend fun softDeletePlan(planId: Long, expectedScope: String? = records.currentScope()) = withLocalMutation {
        records.softDeletePlan(planId, expectedScope)
        com.oriva.app.record.PlanAlarmScheduler(app).reconcile(records)
        onPlanRemovedForExecution?.invoke()
        localChangesCommitted()
    }

    suspend fun restorePlan(planId: Long, expectedScope: String? = records.currentScope()) = withLocalMutation {
        records.restorePlan(planId, expectedScope)
        com.oriva.app.record.PlanAlarmScheduler(app).reconcile(records, System.currentTimeMillis())
        onPlanRemovedForExecution?.invoke()
        localChangesCommitted()
    }

    suspend fun purgePlan(planId: Long, expectedScope: String? = records.currentScope()) = withLocalMutation {
        records.purgePlan(planId, expectedScope)
        com.oriva.app.record.PlanAlarmScheduler(app).reconcile(records)
        onPlanRemovedForExecution?.invoke()
        localChangesCommitted()
    }

    suspend fun softDeleteSchedule(scheduleId: Long, expectedScope: String? = records.currentScope()) = withLocalMutation {
        val scope = expectedScope ?: records.currentScope()
        val canonical = records.resolveScheduleId(scheduleId)
        records.softDeleteSchedule(scheduleId, expectedScope)
        com.oriva.app.record.ScheduleReminderScheduler(app).cancel(canonical, scope)
        localChangesCommitted()
    }

    suspend fun restoreSchedule(scheduleId: Long, expectedScope: String? = records.currentScope()) = withLocalMutation {
        val restored = records.restoreSchedule(scheduleId, expectedScope)
        if (restored != null) {
            com.oriva.app.record.ScheduleReminderScheduler(app).schedule(restored, System.currentTimeMillis())
        }
        localChangesCommitted()
    }

    suspend fun purgeSchedule(scheduleId: Long, expectedScope: String? = records.currentScope()) = withLocalMutation {
        val scope = expectedScope ?: records.currentScope()
        val canonical = records.resolveScheduleId(scheduleId)
        records.purgeSchedule(scheduleId, expectedScope)
        com.oriva.app.record.ScheduleReminderScheduler(app).cancel(canonical, scope)
        localChangesCommitted()
    }

    suspend fun softDeleteJournal(journalId: Long, expectedScope: String? = records.currentScope()) = withLocalMutation {
        records.softDeleteJournal(journalId, expectedScope)
        localChangesCommitted()
    }

    suspend fun restoreJournal(journalId: Long, expectedScope: String? = records.currentScope()) = withLocalMutation {
        records.restoreJournal(journalId, expectedScope)
        localChangesCommitted()
    }

    suspend fun purgeJournal(journalId: Long, expectedScope: String? = records.currentScope()) = withLocalMutation {
        records.purgeJournal(journalId, expectedScope)
        localChangesCommitted()
    }

    companion object {
        @Volatile private var instance: AppSync? = null
        fun get(context: Context): AppSync = instance ?: synchronized(this) {
            instance ?: AppSync(context.applicationContext).also { instance = it }
        }
    }
}

internal suspend fun resolveVerifiedMergeBearer(
    offer: GuestMergeOffer,
    authState: AuthState,
    canSync: Boolean,
    mergeJournal: GuestMergeJournal,
): String? {
    check(canSync && !authState.provisional && authState.identityVerified) {
        "实例身份尚未完成校验，无法合并游客数据"
    }
    require(isAllowedGuestMergeOffer(offer)) {
        "拒绝合并来源未校验或包含历史 URL 作用域的游客数据"
    }
    val enrolledNs = authState.namespaceId?.takeIf { isOpaqueNamespaceId(it) }
        ?: error("实例命名空间无效，无法合并游客数据")
    val accountNs = offer.accountScope.substringBefore('\n', "")
    check(accountNs == enrolledNs && offer.accountScope == authState.dataScope) {
        "登录账号或实例已变化"
    }
    return offer.guestId?.let { gid -> mergeJournal.guestProof(enrolledNs, gid) }
}

internal suspend fun executeVerifiedGuestMerge(
    offer: GuestMergeOffer,
    authState: AuthState,
    canSync: Boolean,
    mergeJournal: GuestMergeJournal,
    mergeOfferState: kotlinx.coroutines.flow.MutableStateFlow<GuestMergeOffer?>,
    callMergeApi: suspend (MergeRequest) -> ApiResponse<*>,
    onAccepted: suspend (GuestMergeOffer) -> Unit,
): Long {
    if (!isAllowedGuestMergeOffer(offer)) {
        mergeJournal.clearOfferAndProofs(offer)
        mergeOfferState.value = null
        throw IllegalArgumentException("拒绝合并来源未校验或包含历史 URL 作用域的游客数据")
    }
    val verifiedSendToken = resolveVerifiedMergeBearer(
        offer = offer,
        authState = authState,
        canSync = canSync,
        mergeJournal = mergeJournal,
    )
    val sanitizedOffer = if (offer.guestToken != null && offer.guestToken != verifiedSendToken) {
        offer.copy(guestToken = null).also { clean ->
            if (mergeOfferState.value == offer) mergeOfferState.value = clean
        }
    } else {
        offer.copy(guestToken = verifiedSendToken)
    }
    val response = callMergeApi(MergeRequest(offer.guestId, verifiedSendToken))
    check(response.code == 0 && response.data != null) { "游客合并未确认，内容已保留" }
    onAccepted(sanitizedOffer)
    mergeJournal.clearOfferAndProofs(offer)
    mergeOfferState.value = null
    return offer.count.toLong()
}

internal suspend fun resolveRetainedGuestMergeOffer(
    mergeJournal: GuestMergeJournal,
    sources: List<String>,
    guestId: Long?,
    count: Int,
    accountScope: String,
    directProof: String?,
    enrolledNamespaceId: String? = null,
): GuestMergeOffer {
    val accountNs = accountScope.substringBefore('\n', "")
    val verifiedNs = enrolledNamespaceId?.takeIf { isOpaqueNamespaceId(it) && it == accountNs }
    val existingOffer = mergeJournal.read(accountScope)?.takeIf { it.guestId == guestId }
    val combinedSources = buildList {
        addAll(sources)
        if (existingOffer != null) addAll(existingOffer.sourceScopes)
    }.distinct().filter { scope ->
        scope == "local\nlocal" ||
            (guestId != null && isOpaqueNamespaceId(accountNs) && scope == "$accountNs\n$guestId")
    }
    val resolvedProof = directProof
        ?: if (guestId != null && verifiedNs != null) mergeJournal.guestProof(verifiedNs, guestId) else null
    val resolvedCount = if (existingOffer != null) maxOf(count, existingOffer.count) else count
    return GuestMergeOffer(combinedSources, guestId, resolvedCount, accountScope, resolvedProof)
}

internal fun selectLoginGuestMergeSources(
    previous: AuthState,
    connection: ConnectionState,
    guestId: Long? = null,
): List<String> = buildList {
    add("local\nlocal")
    val prevNs = previous.namespaceId
    if (!previous.session.signedIn &&
        previous.identityVerified &&
        !previous.provisional &&
        prevNs != null &&
        isOpaqueNamespaceId(prevNs) &&
        prevNs == connection.namespaceId &&
        guestId != null &&
        previous.session.userId == guestId &&
        previous.dataScope == "${connection.namespaceId}\n$guestId"
    ) {
        add(previous.dataScope)
    }
}.distinct()

internal suspend fun verifyExistingSessionOrClearProvisional(
    store: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>,
    verify: suspend () -> Unit,
) {
    val restoredWasProvisional = TokenStore.state.value.provisional
    try {
        verify()
    } catch (t: Throwable) {
        if (restoredWasProvisional) {
            withContext(NonCancellable) {
                TokenStore.clearProvisionalSession(store)
            }
        }
        throw t
    }
}

internal suspend fun verifyAndEnrollInstanceIdentity(
    store: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>,
    expectedConnection: ConnectionState,
    fetchIdentity: suspend (nonce: String) -> ApiResponse<InstanceIdentityResponse>,
    migrateScope: suspend (String, String) -> Unit,
    onMismatchCleared: () -> Unit = {},
) {
    if (expectedConnection.config == null || !TokenStore.hasSession) return
    val challengeNonce = RelocationVerifier.generateIdentityChallengeNonce()
    val resp = fetchIdentity(challengeNonce)
    if (resp.code != 0) {
        throw SecurityException("获取实例身份失败 (code=${resp.code})")
    }
    val data = resp.data ?: throw SecurityException("实例身份响应为空")
    val instanceUuid = data.instanceId?.takeIf { it.isNotBlank() }
        ?: throw SecurityException("实例未返回 instanceId")
    val publicKey = data.relocationPublicKey?.takeIf { it.isNotBlank() }
        ?: throw SecurityException("实例未返回 relocationPublicKey")
    if (!RelocationVerifier.isValidPublicKey(publicKey)) {
        throw SecurityException("实例返回的 relocationPublicKey 不是合法的 P-256 公钥")
    }
    if (!RelocationVerifier.verifyIdentityChallenge(
            expectedInstanceId = instanceUuid,
            expectedNonce = challengeNonce,
            expectedPublicKeyBase64 = publicKey,
            challengeNonce = data.challengeNonce,
            challengeSignatureBase64 = data.challengeSignature,
        )
    ) {
        throw SecurityException("实例未通过 P-256 私钥持有质询校验")
    }
    val pinnedId = expectedConnection.boundInstanceId
    val pinnedKey = expectedConnection.relocationPublicKey
    if (expectedConnection.identityVerified && !pinnedId.isNullOrBlank() && !pinnedKey.isNullOrBlank()) {
        val pinnedVerified = RelocationVerifier.verifyIdentityChallenge(
            expectedInstanceId = pinnedId,
            expectedNonce = challengeNonce,
            expectedPublicKeyBase64 = pinnedKey,
            challengeNonce = data.challengeNonce,
            challengeSignatureBase64 = data.challengeSignature,
        )
        if (!pinnedVerified && instanceUuid == pinnedId && publicKey == pinnedKey) {
            throw SecurityException("实例未能用已钉扎公钥对应的私钥完成质询签名")
        }
    }
    val outcome = TokenStore.enrollInstanceIdentity(
        store = store,
        expectedConnection = expectedConnection,
        instanceUuid = instanceUuid,
        publicKey = publicKey,
        migrateScope = migrateScope,
    )
    if (outcome == TokenStore.EnrollmentResult.MISMATCH_CLEARED) {
        onMismatchCleared()
        throw SecurityException("实例密码学身份不匹配，已清除登录状态并隔离数据")
    }
}

internal suspend fun fetchReportScopes(
    request: suspend (String) -> ApiResponse<StatsResponse>,
): Map<String, StatsResponse> = buildMap {
    listOf("day", "week", "month").forEach { period ->
        val response = request(period)
        check(response.code == 0)
        val value = checkNotNull(response.data)
        check(value.period == period) { "Report period mismatch: requested=$period actual=${value.period}" }
        put(period, value)
    }
}

internal enum class DeviceRevokedAction { SELF_REVOKED, OTHER_DEVICE_REVOKED }

internal fun processDeviceRevokedFrame(
    frame: SseEventClient.SseFrame,
    json: Json,
    myDeviceId: Long?,
    onSelfRevoked: () -> Unit,
    onOtherDeviceRevoked: () -> Unit,
): DeviceRevokedAction {
    val obj = frame.payload(json)
    val revokedId = obj?.get("revokedDeviceId")?.jsonPrimitive?.longOrNull
    return if (revokedId != null && myDeviceId != null && revokedId == myDeviceId) {
        onSelfRevoked()
        DeviceRevokedAction.SELF_REVOKED
    } else {
        onOtherDeviceRevoked()
        DeviceRevokedAction.OTHER_DEVICE_REVOKED
    }
}
