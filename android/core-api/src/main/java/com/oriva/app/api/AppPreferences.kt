package com.oriva.app.api

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object OrivaPreferenceKeys {
    val basicToolsEnabled = booleanPreferencesKey("basic_tools_enabled")
    val pluginsEnabled = booleanPreferencesKey("plugins_enabled")
    val actionGateEnabled = booleanPreferencesKey("action_gate_enabled")
    val cachedContinuousDays = intPreferencesKey("cached_continuous_days")
    val cachedTodayUnlocks = intPreferencesKey("cached_today_unlocks")
    val dndPreviousFilter = intPreferencesKey("dnd_previous_filter")
    val dndPlanId = longPreferencesKey("dnd_plan_id")
    val dndAppliedAt = longPreferencesKey("dnd_applied_at")
    val permissionGuideDismissedAt = longPreferencesKey("perm_guide_dismissed_at")
    val notificationPermissionRequested = booleanPreferencesKey("notification_permission_requested")
    val locationPermissionRequested = booleanPreferencesKey("location_permission_requested")
    val punctualPlanStart = booleanPreferencesKey("punctual_plan_start")
}

// 全进程共用一份实例，主题迁移和身份更新不会相互覆盖。
val Context.orivaPreferences: DataStore<Preferences> by preferencesDataStore(
    name = "oriva",
    produceMigrations = { listOf(SharedPreferencesMigration(it, "appearance", setOf("theme_mode"))) }
)

data class AuthSession(
    val token: String? = null,
    val userId: Long? = null,
    val deviceId: Long? = null,
    val guestUserId: Long? = null,
    val signedIn: Boolean = false
) {
    val usable: Boolean get() = !token.isNullOrBlank() && userId != null && deviceId != null
}

object TokenStore {
    private val lock = Mutex()
    private val stateLock = Any()
    private val mutableState = MutableStateFlow(AuthState())
    val state = mutableState.asStateFlow()
    data class CommittedDataScope(val scope: String, val revision: Long)

    private val committedScope = MutableStateFlow<CommittedDataScope?>(null)
    val committedDataScope = committedScope.asStateFlow()
    private var beforeDataScopeChange: (String) -> Unit = {}

    fun setBeforeDataScopeChange(listener: (String) -> Unit) = synchronized(stateLock) {
        beforeDataScopeChange = listener
        committedScope.value?.let { listener(it.scope) }
        Unit
    }

    // The host revokes the previous account's runtime before publishing the new identity.
    private fun publishIdentity(next: AuthState) {
        val previous = committedScope.value
        val changed = previous?.scope != next.dataScope
        if (changed) beforeDataScopeChange(next.dataScope)
        mutableState.value = next
        if (changed) committedScope.value = CommittedDataScope(next.dataScope, (previous?.revision ?: 0) + 1)
    }

    private val session get() = state.value.session
    val token get() = session.token
    val userId get() = session.userId
    val deviceId get() = session.deviceId
    val guestUserId get() = session.guestUserId
    val signedIn get() = session.signedIn
    val hasSession get() = session.usable
    val canRegisterDevice get() = ConnectionStore.state.value.config != null && !state.value.signedOut && !state.value.ownershipMismatch
    val canSync get() = ConnectionStore.state.value.config != null && hasSession && !state.value.signedOut && !state.value.ownershipMismatch
    val localDataUserId get() = state.value.localDataUserId

    private val tokenKey = stringPreferencesKey("token")
    private val userKey = longPreferencesKey("user_id")
    private val deviceKey = longPreferencesKey("device_id")
    private val guestKey = longPreferencesKey("guest_user_id")
    private val signedInKey = booleanPreferencesKey("signed_in")
    private val signedOutKey = booleanPreferencesKey("auth_signed_out")
    private val everSignedInKey = booleanPreferencesKey("auth_ever_signed_in")
    private val dataOwnerKey = longPreferencesKey("auth_data_owner")
    private val dataOwnerInstanceKey = stringPreferencesKey("auth_data_owner_instance")
    internal val boundInstanceIdKey = stringPreferencesKey("bound_instance_id_v1")
    internal val relocationPublicKeyKey = stringPreferencesKey("relocation_public_key_v1")
    private val consumedRelocationNoncesKey = stringPreferencesKey("consumed_relocation_nonces_v1")
    // Room 7 rows have no instance column. Freeze their provenance before any new login.
    val legacyOwnerInstanceKey = stringPreferencesKey("auth_legacy_owner_instance_v8")
    private val legacyOwnerUserKey = longPreferencesKey("auth_legacy_owner_user_v8")
    private val legacyOwnerCapturedKey = booleanPreferencesKey("auth_legacy_owner_captured_v8")

    enum class EnrollmentResult { ENROLLED, ALREADY_PINNED, MISMATCH_CLEARED }

    suspend fun consumedRelocationNonces(store: DataStore<Preferences>): Set<String> =
        decodeNonces(store.data.first()[consumedRelocationNoncesKey])

    private fun decodeNonces(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return runCatching { Json.decodeFromString<List<String>>(raw).toSet() }.getOrDefault(emptySet())
    }

    private fun encodeNonces(nonces: Set<String>): String =
        Json.encodeToString(nonces.toList().takeLast(256))

    private fun captureLegacyOwner(p: MutablePreferences) {
        if (p[legacyOwnerCapturedKey] == true) return
        p[legacyOwnerInstanceKey] = p[dataOwnerInstanceKey] ?: ConnectionConfig.legacyInstanceId
        (p[dataOwnerKey] ?: p[userKey])?.let { p[legacyOwnerUserKey] = it }
        p[legacyOwnerCapturedKey] = true
    }

    fun legacyOwnerScope(p: Preferences): String? = p[legacyOwnerUserKey]?.let { owner ->
        p[legacyOwnerInstanceKey]?.let { instance -> "$instance\n$owner" }
    }

    suspend fun restore(store: DataStore<Preferences>): AuthValidity = lock.withLock {
        ConnectionStore.restore(store)
        val savedPreferences = store.data.first()
        val p = if (savedPreferences[legacyOwnerCapturedKey] == true) savedPreferences
            else store.edit { captureLegacyOwner(it) }
        val saved = AuthSession(p[tokenKey], p[userKey], p[deviceKey], p[guestKey], p[signedInKey] ?: false)
        synchronized(stateLock) {
            val previous = state.value
            val restored = if (saved.usable) saved else AuthSession(guestUserId = saved.guestUserId)
            val validity = when {
                previous.session.token == restored.token && previous.validity == AuthValidity.REJECTED -> AuthValidity.REJECTED
                jwtExpiredLocally(restored.token, System.currentTimeMillis() / 1000) -> AuthValidity.EXPIRED_LOCAL
                previous.session.token == restored.token -> previous.validity
                else -> AuthValidity.UNKNOWN
            }
            val connState = ConnectionStore.state.value
            publishIdentity(AuthState(restored, validity, p[signedOutKey] ?: false,
                p[dataOwnerKey] ?: saved.userId,
                instanceId = connState.instanceId,
                dataOwnerInstance = p[dataOwnerInstanceKey] ?: saved.userId?.let { ConnectionConfig.legacyInstanceId },
                hasSignedInBefore = p[everSignedInKey] ?: saved.signedIn,
                boundInstanceId = connState.boundInstanceId))
            validity
        }
    }

    suspend fun save(store: DataStore<Preferences>, value: AuthSession,
        expectedConnection: ConnectionState = ConnectionStore.state.value) = lock.withLock {
        require(value.usable) { "不完整的登录身份" }
        check(expectedConnection == ConnectionStore.state.value && expectedConnection.config != null) { "连接已改变，请重新登录" }
        val instance = checkNotNull(expectedConnection.instanceId)
        val boundId = expectedConnection.boundInstanceId
        val scopeInstance = boundId?.takeIf { it.isNotBlank() }?.let { "instance:$it" } ?: instance
        val committed = store.edit { p ->
            captureLegacyOwner(p)
            p[tokenKey] = checkNotNull(value.token)
            p[userKey] = checkNotNull(value.userId)
            p[deviceKey] = checkNotNull(value.deviceId)
            value.guestUserId?.let { p[guestKey] = it } ?: p.remove(guestKey)
            p[signedInKey] = value.signedIn
            p[signedOutKey] = false
            p[dataOwnerKey] = checkNotNull(value.userId)
            p[dataOwnerInstanceKey] = scopeInstance
            if (value.signedIn) p[everSignedInKey] = true
        }
        // 成功落盘后一次性发布，避免请求看到半份身份或虚假的登录成功。
        synchronized(stateLock) {
            publishIdentity(AuthState(value,
                if (jwtExpiredLocally(value.token, System.currentTimeMillis() / 1000)) AuthValidity.EXPIRED_LOCAL else AuthValidity.UNKNOWN,
                dataOwner = committed[dataOwnerKey], instanceId = instance, dataOwnerInstance = committed[dataOwnerInstanceKey],
                hasSignedInBefore = committed[everSignedInKey] ?: false,
                boundInstanceId = boundId))
        }
    }

    /** Remove credentials only; keep local data and its account boundary through cold starts. */
    suspend fun signOut(store: DataStore<Preferences>) = lock.withLock {
        val committed = store.edit { p ->
            captureLegacyOwner(p)
            val owner = p[dataOwnerKey] ?: p[userKey].takeIf { p[signedInKey] == true }
            owner?.let { p[dataOwnerKey] = it }
            state.value.dataOwnerInstance?.let { p[dataOwnerInstanceKey] = it }
            p.remove(tokenKey); p.remove(userKey); p.remove(deviceKey); p.remove(signedInKey)
            p[signedOutKey] = true
        }
        synchronized(stateLock) {
            val connState = ConnectionStore.state.value
            publishIdentity(AuthState(AuthSession(guestUserId = committed[guestKey]),
                signedOut = true, dataOwner = committed[dataOwnerKey], instanceId = connState.instanceId,
                dataOwnerInstance = committed[dataOwnerInstanceKey] ?: state.value.dataOwnerInstance,
                hasSignedInBefore = committed[everSignedInKey] ?: state.value.hasSignedInBefore,
                boundInstanceId = connState.boundInstanceId))
        }
    }

    /**
     * Caller also holds AppSync's session lock, so no old-instance transfer can overlap this commit.
     * Endpoint changes without a verified cryptographic relocation proof ALWAYS reset auth/session and isolate scopes.
     */
    suspend fun changeConnection(store: DataStore<Preferences>, next: ConnectionConfig?) = lock.withLock {
        val validated = next?.validated()
        val previous = ConnectionStore.state.value
        val urlSwitched = previous.instanceId != validated?.instanceId
        val keyOrUuidConflict = !urlSwitched && validated != null && (
            (validated.boundInstanceId != null && previous.boundInstanceId != null && validated.boundInstanceId != previous.boundInstanceId) ||
                (validated.relocationPublicKey != null && previous.relocationPublicKey != null && validated.relocationPublicKey != previous.relocationPublicKey)
            )
        val switched = urlSwitched || keyOrUuidConflict
        // Never carry unverified boundInstanceId / relocationPublicKey across an unverified endpoint switch.
        val config = when {
            validated == null -> null
            switched -> validated.copy(boundInstanceId = null, relocationPublicKey = null)
            else -> validated.copy(
                boundInstanceId = validated.boundInstanceId ?: previous.boundInstanceId,
                relocationPublicKey = validated.relocationPublicKey ?: previous.relocationPublicKey,
            )
        }
        if (switched) ApiClient.cancelAllRequests()
        val committed = store.edit { p ->
            captureLegacyOwner(p)
            if (switched) {
                val owner = p[dataOwnerKey] ?: p[userKey]
                val mustLogin = p[signedOutKey] == true || p[signedInKey] == true
                owner?.let { p[dataOwnerKey] = it }
                if (owner != null && p[dataOwnerInstanceKey] == null) {
                    (state.value.dataOwnerInstance ?: previous.instanceId)?.let { p[dataOwnerInstanceKey] = it }
                }
                p.remove(tokenKey); p.remove(userKey); p.remove(deviceKey); p.remove(guestKey); p.remove(signedInKey)
                p.remove(boundInstanceIdKey); p.remove(relocationPublicKeyKey)
                p[signedOutKey] = mustLogin
            }
            p[ConnectionStore.localOnlyKey] = config == null
            config?.let { p[ConnectionStore.configKey] = it.encode() } ?: p.remove(ConnectionStore.configKey)
        }
        synchronized(stateLock) {
            val effectiveBoundId = if (switched) null else config?.boundInstanceId
            val effectiveKey = if (switched) null else config?.relocationPublicKey
            if (switched) publishIdentity(AuthState(signedOut = committed[signedOutKey] ?: false, dataOwner = committed[dataOwnerKey],
                instanceId = config?.instanceId, dataOwnerInstance = committed[dataOwnerInstanceKey],
                hasSignedInBefore = committed[everSignedInKey] ?: state.value.hasSignedInBefore,
                boundInstanceId = effectiveBoundId))
            ConnectionStore.publish(config, effectiveBoundId, effectiveKey)
        }
    }

    /**
     * Enrolls `(instanceUuid, publicKey)` obtained over an authenticated connection.
     * Detects any post-pin identity mismatch and immediately clears auth/session state.
     */
    suspend fun enrollInstanceIdentity(
        store: DataStore<Preferences>,
        expectedConnection: ConnectionState,
        instanceUuid: String,
        publicKey: String,
        onMigrateScope: suspend (sourceScope: String, destinationScope: String) -> Unit = { _, _ -> },
    ): EnrollmentResult {
        require(instanceUuid.isNotBlank() && instanceUuid.length <= 128 && instanceUuid.none { it.isISOControl() }) { "实例标识无效" }
        require(RelocationVerifier.isValidPublicKey(publicKey)) { "实例公钥无效" }
        return lock.withLock {
            val currentConn = ConnectionStore.state.value
            check(expectedConnection.config != null && currentConn.config?.apiBaseUrl == expectedConnection.config.apiBaseUrl) {
                "连接已改变，取消绑定实例身份"
            }
            val p = store.data.first()
            val existingId = p[boundInstanceIdKey]?.takeIf { it.isNotBlank() } ?: currentConn.boundInstanceId
            val existingKey = p[relocationPublicKeyKey]?.takeIf { it.isNotBlank() } ?: currentConn.relocationPublicKey
            if (existingId != null || existingKey != null) {
                if (existingId == instanceUuid && existingKey == publicKey) {
                    return@withLock EnrollmentResult.ALREADY_PINNED
                }
                ApiClient.cancelAllRequests()
                val clearedConfig = currentConn.config.copy(boundInstanceId = null, relocationPublicKey = null)
                val committed = store.edit { prefs ->
                    captureLegacyOwner(prefs)
                    prefs.remove(tokenKey); prefs.remove(userKey); prefs.remove(deviceKey); prefs.remove(guestKey); prefs.remove(signedInKey)
                    prefs.remove(boundInstanceIdKey); prefs.remove(relocationPublicKeyKey)
                    prefs[signedOutKey] = true
                    prefs[ConnectionStore.configKey] = clearedConfig.encode()
                }
                synchronized(stateLock) {
                    publishIdentity(AuthState(
                        signedOut = true,
                        dataOwner = committed[dataOwnerKey],
                        instanceId = clearedConfig.instanceId,
                        dataOwnerInstance = committed[dataOwnerInstanceKey],
                        hasSignedInBefore = committed[everSignedInKey] ?: state.value.hasSignedInBefore,
                        boundInstanceId = null,
                    ))
                    ConnectionStore.publish(clearedConfig, null, null)
                }
                return@withLock EnrollmentResult.MISMATCH_CLEARED
            }

            val activeUserId = p[userKey].takeUnless { p[signedOutKey] == true }
            val activeUrl = currentConn.config.apiBaseUrl
            if (activeUserId != null) {
                onMigrateScope("$activeUrl\n$activeUserId", "instance:$instanceUuid\n$activeUserId")
            }
            val guestId = p[guestKey]
            if (guestId != null && guestId != activeUserId) {
                onMigrateScope("$activeUrl\n$guestId", "instance:$instanceUuid\n$guestId")
            }
            val updatedConfig = currentConn.config.copy(boundInstanceId = instanceUuid, relocationPublicKey = publicKey)
            val committed = store.edit { prefs ->
                prefs[boundInstanceIdKey] = instanceUuid
                prefs[relocationPublicKeyKey] = publicKey
                if (activeUserId != null) prefs[dataOwnerInstanceKey] = "instance:$instanceUuid"
                prefs[ConnectionStore.configKey] = updatedConfig.encode()
            }
            synchronized(stateLock) {
                val cur = state.value
                publishIdentity(cur.copy(
                    dataOwnerInstance = committed[dataOwnerInstanceKey] ?: cur.dataOwnerInstance,
                    boundInstanceId = instanceUuid,
                ))
                ConnectionStore.publish(updatedConfig, instanceUuid, publicKey)
            }
            EnrollmentResult.ENROLLED
        }
    }

    /**
     * Cryptographically verifies a signed relocation proof against the previously pinned public key,
     * cancels in-flight HTTP requests, atomically migrates Room scopes, consumes the nonce, and
     * forces a fresh destination login on the new endpoint.
     */
    suspend fun relocateConnection(
        store: DataStore<Preferences>,
        nextConfig: ConnectionConfig,
        proofDoc: RelocationProofDocument?,
        verifier: RelocationVerifier = RelocationVerifier(),
        extraConsumedNonces: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
        onMigrateAndConsume: suspend (sourceScope: String?, destinationScope: String?, instanceId: String, nonce: String) -> Unit = { _, _, _, _ -> },
    ): Result<Unit> {
        ApiClient.cancelAllRequests()
        return lock.withLock {
            val p = store.data.first()
            val currentConn = ConnectionStore.state.value
            val pinnedId = p[boundInstanceIdKey]?.takeIf { it.isNotBlank() } ?: currentConn.boundInstanceId
            val pinnedKey = p[relocationPublicKeyKey]?.takeIf { it.isNotBlank() } ?: currentConn.relocationPublicKey
            val persistedNonces = decodeNonces(p[consumedRelocationNoncesKey])
            val verification = verifier.verify(
                newConfig = nextConfig,
                proofDoc = proofDoc,
                pinnedInstanceId = pinnedId,
                pinnedPublicKeyBase64 = pinnedKey,
                consumedNonces = persistedNonces + extraConsumedNonces,
                nowMs = nowMs,
            )
            if (verification is RelocationVerificationResult.Invalid) {
                val clearedConfig = currentConn.config?.copy(boundInstanceId = null, relocationPublicKey = null)
                val committed = store.edit { prefs ->
                    captureLegacyOwner(prefs)
                    val owner = prefs[dataOwnerKey] ?: prefs[userKey]
                    owner?.let { prefs[dataOwnerKey] = it }
                    prefs.remove(tokenKey); prefs.remove(userKey); prefs.remove(deviceKey); prefs.remove(guestKey); prefs.remove(signedInKey)
                    prefs.remove(boundInstanceIdKey); prefs.remove(relocationPublicKeyKey)
                    prefs[signedOutKey] = true
                    clearedConfig?.let { prefs[ConnectionStore.configKey] = it.encode() }
                }
                synchronized(stateLock) {
                    publishIdentity(AuthState(
                        signedOut = true,
                        dataOwner = committed[dataOwnerKey],
                        instanceId = clearedConfig?.instanceId,
                        dataOwnerInstance = committed[dataOwnerInstanceKey],
                        hasSignedInBefore = committed[everSignedInKey] ?: state.value.hasSignedInBefore,
                        boundInstanceId = null,
                    ))
                    ConnectionStore.publish(clearedConfig, null, null)
                }
                return@withLock Result.failure(SecurityException(verification.reason))
            }

            val payload = (verification as RelocationVerificationResult.Valid).payload
            val boundId = checkNotNull(pinnedId)
            val boundKey = checkNotNull(pinnedKey)
            val validatedConfig = nextConfig.validated().copy(boundInstanceId = boundId, relocationPublicKey = boundKey)
            val previousUrl = currentConn.config?.apiBaseUrl
            val activeUserId = p[userKey] ?: p[dataOwnerKey]
            val sourceScope = if (previousUrl != null && activeUserId != null) "$previousUrl\n$activeUserId" else null
            val destScope = if (activeUserId != null) "instance:$boundId\n$activeUserId" else null

            try {
                onMigrateAndConsume(sourceScope, destScope, boundId, payload.nonce)
            } catch (e: Exception) {
                return@withLock Result.failure(e)
            }

            val updatedNonces = persistedNonces + extraConsumedNonces + payload.nonce
            val committed = store.edit { prefs ->
                captureLegacyOwner(prefs)
                if (activeUserId != null) {
                    prefs[dataOwnerKey] = activeUserId
                    prefs[dataOwnerInstanceKey] = "instance:$boundId"
                }
                prefs.remove(tokenKey); prefs.remove(userKey); prefs.remove(deviceKey); prefs.remove(guestKey); prefs.remove(signedInKey)
                prefs[signedOutKey] = true
                prefs[boundInstanceIdKey] = boundId
                prefs[relocationPublicKeyKey] = boundKey
                prefs[consumedRelocationNoncesKey] = encodeNonces(updatedNonces)
                prefs[ConnectionStore.localOnlyKey] = false
                prefs[ConnectionStore.configKey] = validatedConfig.encode()
            }
            synchronized(stateLock) {
                publishIdentity(AuthState(
                    signedOut = true,
                    dataOwner = committed[dataOwnerKey],
                    instanceId = validatedConfig.instanceId,
                    dataOwnerInstance = committed[dataOwnerInstanceKey],
                    hasSignedInBefore = committed[everSignedInKey] ?: state.value.hasSignedInBefore,
                    boundInstanceId = boundId,
                ))
                ConnectionStore.publish(validatedConfig, boundId, boundKey)
            }
            Result.success(Unit)
        }
    }

    fun observeResponse(requestToken: String?, httpStatus: Int, businessCode: Int?) = synchronized(stateLock) {
        val current = state.value
        if (requestToken.isNullOrBlank() || requestToken != current.session.token) return@synchronized
        val validity = when {
            httpStatus == 401 || businessCode == 1001 -> AuthValidity.REJECTED
            httpStatus in 200..299 && businessCode == 0 -> AuthValidity.VALID
            else -> return@synchronized
        }
        mutableState.value = current.copy(validity = validity)
    }

    fun refreshLocalValidity(nowEpochSeconds: Long = System.currentTimeMillis() / 1000) = synchronized(stateLock) {
        val current = state.value
        if (current.validity != AuthValidity.REJECTED && jwtExpiredLocally(current.session.token, nowEpochSeconds)) {
            mutableState.value = current.copy(validity = AuthValidity.EXPIRED_LOCAL)
        }
    }
}
