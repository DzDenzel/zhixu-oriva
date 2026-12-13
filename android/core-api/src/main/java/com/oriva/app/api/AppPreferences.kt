package com.oriva.app.api

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

object OrivaPreferenceKeys {
    val basicToolsEnabled = booleanPreferencesKey("basic_tools_enabled")
    val pluginsEnabled = booleanPreferencesKey("plugins_enabled")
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
    val signedIn: Boolean = false,
    val deviceUid: String? = null,
) {
    val usable: Boolean get() = !token.isNullOrBlank() && userId != null && deviceId != null
}

@Serializable
data class TrustedNamespaceRecord(
    val namespaceId: String,
    val apiBaseUrl: String,
    val trustedInstanceUuid: String? = null,
    val trustedPublicKey: String? = null,
    val userId: Long? = null,
    val verified: Boolean = false,
    val mismatchIsolated: Boolean = false,
)

@Serializable
data class PendingRelocationJournal(
    val journalId: String,
    val namespaceId: String,
    val sourceScope: String?,
    val destinationScope: String?,
    val targetConfigJson: String,
    val boundInstanceId: String,
    val relocationPublicKey: String,
    val nonce: String,
    val committedAtMs: Long,
)

object TokenStore {
    private val lock = Mutex()
    private val stateLock = Any()
    private val mutableState = MutableStateFlow(AuthState())
    val state = mutableState.asStateFlow()
    data class CommittedDataScope(val scope: String, val revision: Long)

    private val committedScope = MutableStateFlow<CommittedDataScope?>(null)
    val committedDataScope = committedScope.asStateFlow()
    private var beforeDataScopeChange: (String) -> Unit = {}
    private val writerFence = AtomicLong(0L)

    val writerFenceEpoch: Long get() = writerFence.get()

    fun currentFenceEpoch(): Long = writerFence.get()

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
    val deviceUid get() = session.deviceUid
    val guestUserId get() = session.guestUserId
    val signedIn get() = session.signedIn
    val hasSession get() = session.usable
    val canRegisterDevice get() = ConnectionStore.state.value.config != null && !state.value.signedOut && !state.value.ownershipMismatch
    val canSync get() = ConnectionStore.state.value.config != null && hasSession && !state.value.signedOut && !state.value.ownershipMismatch && !state.value.provisional
    val localDataUserId get() = state.value.localDataUserId

    private val tokenKey = stringPreferencesKey("token")
    private val userKey = longPreferencesKey("user_id")
    private val deviceKey = longPreferencesKey("device_id")
    private val deviceUidKey = stringPreferencesKey("device_uid")
    private val guestKey = longPreferencesKey("guest_user_id")
    private val adoptedDeviceUidsKey = stringPreferencesKey("adopted_device_uids_v1")
    private val signedInKey = booleanPreferencesKey("signed_in")
    private val signedOutKey = booleanPreferencesKey("auth_signed_out")
    private val everSignedInKey = booleanPreferencesKey("auth_ever_signed_in")
    private val dataOwnerKey = longPreferencesKey("auth_data_owner")
    private val dataOwnerInstanceKey = stringPreferencesKey("auth_data_owner_instance")
    private val provisionalKey = booleanPreferencesKey("auth_provisional_v1")
    private val trustedNamespacesKey = stringPreferencesKey("trusted_namespaces_v1")
    private val activeNamespaceIdKey = stringPreferencesKey("active_namespace_id_v1")
    private val consumedRelocationNoncesKey = stringPreferencesKey("consumed_relocation_nonces_v1")
    private val pendingRelocationJournalKey = stringPreferencesKey("pending_relocation_journal_v1")
    // Room 7 rows have no instance column. Freeze their provenance before any new login.
    val legacyOwnerInstanceKey = stringPreferencesKey("auth_legacy_owner_instance_v8")
    private val legacyOwnerUserKey = longPreferencesKey("auth_legacy_owner_user_v8")
    private val legacyOwnerCapturedKey = booleanPreferencesKey("auth_legacy_owner_captured_v8")

    enum class EnrollmentResult { ENROLLED, ALREADY_PINNED, MISMATCH_CLEARED }

    private fun captureLegacyOwner(p: MutablePreferences) {
        if (p[legacyOwnerCapturedKey] == true) return
        p[legacyOwnerInstanceKey] = p[dataOwnerInstanceKey] ?: ConnectionConfig.legacyInstanceId
        (p[dataOwnerKey] ?: p[userKey])?.let { p[legacyOwnerUserKey] = it }
        p[legacyOwnerCapturedKey] = true
    }

    fun legacyOwnerScope(p: Preferences): String? = p[legacyOwnerUserKey]?.let { owner ->
        p[legacyOwnerInstanceKey]?.let { instance -> "$instance\n$owner" }
    }

    suspend fun consumedRelocationNonces(store: DataStore<Preferences>): Set<String> =
        decodeNonces(store.data.first()[consumedRelocationNoncesKey])

    suspend fun hasPendingRelocation(store: DataStore<Preferences>): Boolean =
        store.data.first()[pendingRelocationJournalKey] != null

    private fun decodeNonces(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return runCatching { Json.decodeFromString<List<String>>(raw).toSet() }.getOrDefault(emptySet())
    }

    private fun encodeNonces(nonces: Set<String>): String =
        Json.encodeToString(nonces.toList().takeLast(256))

    private fun decodeNamespaces(raw: String?): Map<String, TrustedNamespaceRecord> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching { Json.decodeFromString<Map<String, TrustedNamespaceRecord>>(raw) }.getOrDefault(emptyMap())
    }

    private fun encodeNamespaces(map: Map<String, TrustedNamespaceRecord>): String =
        Json.encodeToString(map)

    private fun decodeAdoptedDeviceUids(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching { Json.decodeFromString<Map<String, String>>(raw) }.getOrDefault(emptyMap())
    }

    private fun encodeAdoptedDeviceUids(map: Map<String, String>): String =
        Json.encodeToString(map)

    fun normalizeAccountKey(account: String): String =
        account.trim().lowercase(java.util.Locale.ROOT)

    internal fun isValidAdoptedDeviceUid(uid: String?): Boolean =
        !uid.isNullOrBlank() && uid.length <= 128 && uid.none { it.isISOControl() || it.isWhitespace() }

    suspend fun resolveAdoptedDeviceUid(
        store: DataStore<Preferences>,
        apiBaseUrl: String?,
        account: String?,
        fallbackUid: String,
    ): String {
        val baseUrl = apiBaseUrl?.takeIf { it.isNotBlank() } ?: return fallbackUid
        val normalizedAccount = account?.let(::normalizeAccountKey)?.takeIf { it.isNotBlank() } ?: return fallbackUid
        val map = decodeAdoptedDeviceUids(store.data.first()[adoptedDeviceUidsKey])
        return map["acct:$baseUrl\n$normalizedAccount"]?.takeIf(::isValidAdoptedDeviceUid) ?: fallbackUid
    }

    suspend fun resolveAdoptedDeviceUidByUser(
        store: DataStore<Preferences>,
        apiBaseUrl: String?,
        userId: Long?,
        fallbackUid: String,
    ): String {
        val baseUrl = apiBaseUrl?.takeIf { it.isNotBlank() } ?: return fallbackUid
        val uid = userId ?: return fallbackUid
        val map = decodeAdoptedDeviceUids(store.data.first()[adoptedDeviceUidsKey])
        return map["uid:$baseUrl\n$uid"]?.takeIf(::isValidAdoptedDeviceUid) ?: fallbackUid
    }

    suspend fun recordAdoptedDeviceUid(
        store: DataStore<Preferences>,
        apiBaseUrl: String?,
        account: String?,
        userId: Long?,
        adoptedDeviceUid: String?,
    ) = lock.withLock {
        val baseUrl = apiBaseUrl?.takeIf { it.isNotBlank() } ?: return@withLock
        val cleanUid = adoptedDeviceUid?.trim()?.takeIf(::isValidAdoptedDeviceUid) ?: return@withLock
        val normalizedAccount = account?.let(::normalizeAccountKey)?.takeIf { it.isNotBlank() }
        if (normalizedAccount == null && userId == null) return@withLock
        store.edit { p ->
            val map = decodeAdoptedDeviceUids(p[adoptedDeviceUidsKey]).toMutableMap()
            if (normalizedAccount != null) {
                map["acct:$baseUrl\n$normalizedAccount"] = cleanUid
            }
            if (userId != null) {
                map["uid:$baseUrl\n$userId"] = cleanUid
            }
            p[adoptedDeviceUidsKey] = encodeAdoptedDeviceUids(map)
        }
        Unit
    }

    private fun decodeJournal(raw: String?): PendingRelocationJournal? {
        if (raw.isNullOrBlank()) return null
        return runCatching { Json.decodeFromString<PendingRelocationJournal>(raw) }.getOrNull()
    }

    internal fun restoredTrustedNamespace(prefs: Preferences, activeApiBaseUrl: String): TrustedNamespaceRecord? {
        val activeId = prefs[activeNamespaceIdKey]?.takeIf { it.isNotBlank() } ?: return null
        val record = decodeNamespaces(prefs[trustedNamespacesKey])[activeId] ?: return null
        return record.takeIf { it.apiBaseUrl == activeApiBaseUrl }
    }

    private fun newNamespaceId(): String = "ns:${UUID.randomUUID()}"

    suspend fun restore(store: DataStore<Preferences>): AuthValidity = lock.withLock {
        ConnectionStore.restore(store)
        val savedPreferences = store.data.first()
        val initialPrefs = if (savedPreferences[legacyOwnerCapturedKey] == true) savedPreferences
            else store.edit { captureLegacyOwner(it) }
        val pendingJournal = decodeJournal(initialPrefs[pendingRelocationJournalKey])
        val saved = AuthSession(
            initialPrefs[tokenKey],
            initialPrefs[userKey],
            initialPrefs[deviceKey],
            initialPrefs[guestKey],
            initialPrefs[signedInKey] ?: false,
            initialPrefs[deviceUidKey],
        )
        val connState = ConnectionStore.state.value
        val quarantined = pendingJournal != null
        var activeRecord = if (connState.config != null) restoredTrustedNamespace(initialPrefs, connState.config.apiBaseUrl) else null
        val p = if (saved.usable && !quarantined && connState.config != null && activeRecord == null) {
            val freshId = newNamespaceId()
            val namespaces = decodeNamespaces(initialPrefs[trustedNamespacesKey]).toMutableMap()
            val created = TrustedNamespaceRecord(
                namespaceId = freshId,
                apiBaseUrl = connState.config.apiBaseUrl,
                userId = saved.userId,
                verified = false,
            )
            namespaces[freshId] = created
            activeRecord = created
            store.edit { prefs ->
                prefs[provisionalKey] = true
                prefs[activeNamespaceIdKey] = freshId
                prefs[trustedNamespacesKey] = encodeNamespaces(namespaces)
                saved.userId?.let { prefs[dataOwnerInstanceKey] = freshId }
            }
        } else {
            initialPrefs
        }
        synchronized(stateLock) {
            val previous = state.value
            val restored = if (saved.usable && !quarantined) saved else AuthSession(guestUserId = saved.guestUserId)
            val validity = when {
                quarantined -> AuthValidity.UNKNOWN
                previous.session.token == restored.token && previous.validity == AuthValidity.REJECTED -> AuthValidity.REJECTED
                jwtExpiredLocally(restored.token, System.currentTimeMillis() / 1000) -> AuthValidity.EXPIRED_LOCAL
                previous.session.token == restored.token -> previous.validity
                else -> AuthValidity.UNKNOWN
            }
            val verifiedPin = activeRecord?.verified == true
            val isProvisional = quarantined || (restored.usable && (p[provisionalKey] == true || !verifiedPin))
            if (connState.config != null && activeRecord != null && connState.namespaceId != activeRecord.namespaceId) {
                ConnectionStore.publish(
                    config = connState.config,
                    namespaceId = activeRecord.namespaceId,
                    boundInstanceId = activeRecord.trustedInstanceUuid,
                    relocationPublicKey = activeRecord.trustedPublicKey,
                    identityVerified = verifiedPin,
                )
            }
            publishIdentity(
                AuthState(
                    session = restored,
                    validity = validity,
                    signedOut = quarantined || (p[signedOutKey] ?: false),
                    dataOwner = p[dataOwnerKey] ?: saved.userId,
                    instanceId = connState.instanceId,
                    dataOwnerInstance = p[dataOwnerInstanceKey] ?: saved.userId?.let { ConnectionConfig.legacyInstanceId },
                    hasSignedInBefore = p[everSignedInKey] ?: saved.signedIn,
                    namespaceId = activeRecord?.namespaceId,
                    boundInstanceId = activeRecord?.trustedInstanceUuid,
                    identityVerified = verifiedPin,
                    provisional = isProvisional,
                )
            )
            validity
        }
    }

    suspend fun save(
        store: DataStore<Preferences>,
        value: AuthSession,
        expectedConnection: ConnectionState = ConnectionStore.state.value,
        provisional: Boolean = false,
        expectedFenceEpoch: Long? = null,
    ) = lock.withLock {
        require(value.usable) { "不完整的登录身份" }
        check(expectedFenceEpoch == null || expectedFenceEpoch == writerFence.get()) { "连接状态正在变更，请重试" }
        check(expectedConnection == ConnectionStore.state.value && expectedConnection.config != null) { "连接已改变，请重新登录" }
        val existingPrefs = store.data.first()
        check(existingPrefs[pendingRelocationJournalKey] == null) { "正在完成实例迁移，请先完成恢复" }
        val instance = checkNotNull(expectedConnection.instanceId)
        val namespaces = decodeNamespaces(existingPrefs[trustedNamespacesKey]).toMutableMap()
        val existingActiveId = existingPrefs[activeNamespaceIdKey]?.takeIf { it.isNotBlank() }
        val existingRecord = existingActiveId?.let { namespaces[it] }?.takeIf { it.apiBaseUrl == instance }
        val effectiveNsId = existingRecord?.namespaceId ?: newNamespaceId()
        val effectiveRecord = existingRecord?.copy(userId = checkNotNull(value.userId))
            ?: TrustedNamespaceRecord(
                namespaceId = effectiveNsId,
                apiBaseUrl = instance,
                userId = checkNotNull(value.userId),
                verified = false,
            )
        namespaces[effectiveNsId] = effectiveRecord
        val scopeInstance = if (effectiveRecord.verified) effectiveRecord.namespaceId else instance
        val committed = store.edit { p ->
            check(p[pendingRelocationJournalKey] == null) { "正在完成实例迁移，请先完成恢复" }
            captureLegacyOwner(p)
            p[tokenKey] = checkNotNull(value.token)
            p[userKey] = checkNotNull(value.userId)
            p[deviceKey] = checkNotNull(value.deviceId)
            value.deviceUid?.takeIf(::isValidAdoptedDeviceUid)?.let { p[deviceUidKey] = it } ?: p.remove(deviceUidKey)
            value.guestUserId?.let { p[guestKey] = it } ?: p.remove(guestKey)
            p[signedInKey] = value.signedIn
            p[signedOutKey] = false
            p[provisionalKey] = provisional
            p[dataOwnerKey] = checkNotNull(value.userId)
            p[dataOwnerInstanceKey] = scopeInstance
            p[activeNamespaceIdKey] = effectiveNsId
            p[trustedNamespacesKey] = encodeNamespaces(namespaces)
            if (value.signedIn) p[everSignedInKey] = true
        }
        // 成功落盘后一次性发布，避免请求看到半份身份或虚假的登录成功。
        synchronized(stateLock) {
            ConnectionStore.publish(
                config = expectedConnection.config,
                namespaceId = effectiveNsId,
                boundInstanceId = effectiveRecord.trustedInstanceUuid,
                relocationPublicKey = effectiveRecord.trustedPublicKey,
                identityVerified = effectiveRecord.verified,
            )
            publishIdentity(
                AuthState(
                    session = value,
                    validity = if (jwtExpiredLocally(value.token, System.currentTimeMillis() / 1000)) AuthValidity.EXPIRED_LOCAL else AuthValidity.UNKNOWN,
                    dataOwner = committed[dataOwnerKey],
                    instanceId = instance,
                    dataOwnerInstance = committed[dataOwnerInstanceKey],
                    hasSignedInBefore = committed[everSignedInKey] ?: false,
                    namespaceId = effectiveNsId,
                    boundInstanceId = effectiveRecord.trustedInstanceUuid,
                    identityVerified = effectiveRecord.verified,
                    provisional = provisional,
                )
            )
        }
    }

    /** Clears provisional or unverified session credentials while preserving existing pinned namespaces intact. */
    suspend fun clearProvisionalSession(store: DataStore<Preferences>) = lock.withLock {
        ApiClient.cancelAllRequests()
        writerFence.incrementAndGet()
        val conn = ConnectionStore.state.value
        val activeNs = conn.namespaceId
        val committed = store.edit { p ->
            captureLegacyOwner(p)
            p.remove(tokenKey); p.remove(userKey); p.remove(deviceKey); p.remove(deviceUidKey); p.remove(guestKey); p.remove(signedInKey)
            p.remove(provisionalKey)
            p[signedOutKey] = true
        }
        synchronized(stateLock) {
            ConnectionStore.publish(
                config = conn.config,
                namespaceId = activeNs,
                boundInstanceId = if (conn.identityVerified) conn.boundInstanceId else null,
                relocationPublicKey = if (conn.identityVerified) conn.relocationPublicKey else null,
                identityVerified = conn.identityVerified,
            )
            publishIdentity(
                AuthState(
                    signedOut = true,
                    dataOwner = committed[dataOwnerKey],
                    instanceId = conn.instanceId,
                    dataOwnerInstance = committed[dataOwnerInstanceKey],
                    hasSignedInBefore = committed[everSignedInKey] ?: state.value.hasSignedInBefore,
                    namespaceId = activeNs,
                    boundInstanceId = if (conn.identityVerified) conn.boundInstanceId else null,
                    identityVerified = conn.identityVerified,
                    provisional = false,
                )
            )
        }
    }

    /** Remove credentials only; keep local data and its account boundary through cold starts. */
    suspend fun signOut(store: DataStore<Preferences>) = lock.withLock {
        signOutLocked(store)
        Unit
    }

    suspend fun signOutIfMatches(
        store: DataStore<Preferences>,
        expectedToken: String,
        expectedDeviceId: Long?,
        expectedFenceEpoch: Long,
    ): Boolean = lock.withLock {
        signOutLocked(store, clearRevokedAdoptedUid = true) { p ->
            currentFenceEpoch() == expectedFenceEpoch && p[tokenKey] == expectedToken &&
                (expectedDeviceId == null || p[deviceKey] == expectedDeviceId)
        }
    }

    private suspend fun signOutLocked(
        store: DataStore<Preferences>,
        clearRevokedAdoptedUid: Boolean = false,
        matches: (Preferences) -> Boolean = { true },
    ): Boolean {
        var signedOut = false
        val activeBaseUrl = ConnectionStore.state.value.config?.apiBaseUrl
        val committed = store.edit { p ->
            if (!matches(p)) return@edit
            captureLegacyOwner(p)
            val revokedUserId = p[userKey]
            val revokedDeviceUid = p[deviceUidKey]
            val owner = p[dataOwnerKey] ?: p[userKey].takeIf { p[signedInKey] == true }
            owner?.let { p[dataOwnerKey] = it }
            state.value.dataOwnerInstance?.let { p[dataOwnerInstanceKey] = it }
            p.remove(tokenKey); p.remove(userKey); p.remove(deviceKey); p.remove(deviceUidKey); p.remove(signedInKey)
            p.remove(provisionalKey)
            p[signedOutKey] = true
            if (clearRevokedAdoptedUid && !activeBaseUrl.isNullOrBlank()) {
                val adopted = decodeAdoptedDeviceUids(p[adoptedDeviceUidsKey]).toMutableMap()
                if (adopted.isNotEmpty()) {
                    val userEntryKey = revokedUserId?.let { "uid:$activeBaseUrl\n$it" }
                    val targetUid = revokedDeviceUid ?: userEntryKey?.let { adopted[it] }
                    val acctPrefix = "acct:$activeBaseUrl\n"
                    adopted.entries.removeIf { (k, v) ->
                        (userEntryKey != null && k == userEntryKey) ||
                            (!targetUid.isNullOrBlank() && k.startsWith(acctPrefix) && v == targetUid)
                    }
                    if (adopted.isEmpty()) p.remove(adoptedDeviceUidsKey)
                    else p[adoptedDeviceUidsKey] = encodeAdoptedDeviceUids(adopted)
                }
            }
            signedOut = true
        }
        if (!signedOut) return false
        synchronized(stateLock) {
            val connState = ConnectionStore.state.value
            publishIdentity(
                AuthState(
                    session = AuthSession(guestUserId = committed[guestKey]),
                    signedOut = true,
                    dataOwner = committed[dataOwnerKey],
                    instanceId = connState.instanceId,
                    dataOwnerInstance = committed[dataOwnerInstanceKey] ?: state.value.dataOwnerInstance,
                    hasSignedInBefore = committed[everSignedInKey] ?: state.value.hasSignedInBefore,
                    namespaceId = connState.namespaceId,
                    boundInstanceId = connState.boundInstanceId,
                    identityVerified = connState.identityVerified,
                    provisional = false,
                )
            )
        }
        return true
    }

    /**
     * Caller also holds AppSync's session lock, so no old-instance transfer can overlap this commit.
     * Any endpoint switch without a verified relocation proof allocates a fresh isolated namespace,
     * preserves existing pinned namespace records untouched, and clears active credentials.
     */
    suspend fun changeConnection(store: DataStore<Preferences>, next: ConnectionConfig?) = lock.withLock {
        val config = next?.validated()
        val previous = ConnectionStore.state.value
        val switched = previous.instanceId != config?.instanceId
        val existingPrefs = store.data.first()
        check(existingPrefs[pendingRelocationJournalKey] == null) { "正在完成实例迁移，请先完成恢复" }
        val existingNamespaces = decodeNamespaces(existingPrefs[trustedNamespacesKey]).toMutableMap()
        val prevActiveId = existingPrefs[activeNamespaceIdKey]?.takeIf { it.isNotBlank() }
        val prevActiveRecord = prevActiveId?.let { existingNamespaces[it] }

        val targetNamespaceRecord: TrustedNamespaceRecord? = when {
            config == null -> null
            !switched && prevActiveRecord != null && prevActiveRecord.apiBaseUrl == config.apiBaseUrl -> prevActiveRecord
            else -> {
                val existingPinned = existingNamespaces.values.lastOrNull {
                    it.apiBaseUrl == config.apiBaseUrl && it.verified && !it.mismatchIsolated
                }
                existingPinned ?: run {
                    val freshId = newNamespaceId()
                    TrustedNamespaceRecord(
                        namespaceId = freshId,
                        apiBaseUrl = config.apiBaseUrl,
                        trustedInstanceUuid = null,
                        trustedPublicKey = null,
                        userId = null,
                        verified = false,
                    ).also { existingNamespaces[freshId] = it }
                }
            }
        }

        if (switched) {
            writerFence.incrementAndGet()
            ApiClient.cancelAllRequests()
        }
        val committed = store.edit { p ->
            captureLegacyOwner(p)
            if (switched) {
                val owner = p[dataOwnerKey] ?: p[userKey]
                val mustLogin = p[signedOutKey] == true || p[signedInKey] == true
                owner?.let { p[dataOwnerKey] = it }
                if (owner != null && p[dataOwnerInstanceKey] == null) {
                    (state.value.dataOwnerInstance ?: previous.instanceId)?.let { p[dataOwnerInstanceKey] = it }
                }
                p.remove(tokenKey); p.remove(userKey); p.remove(deviceKey); p.remove(deviceUidKey); p.remove(guestKey); p.remove(signedInKey)
                p.remove(provisionalKey)
                p[signedOutKey] = mustLogin
            }
            p[ConnectionStore.localOnlyKey] = config == null
            config?.let { p[ConnectionStore.configKey] = it.encode() } ?: p.remove(ConnectionStore.configKey)
            p[trustedNamespacesKey] = encodeNamespaces(existingNamespaces)
            targetNamespaceRecord?.let { p[activeNamespaceIdKey] = it.namespaceId } ?: p.remove(activeNamespaceIdKey)
        }
        synchronized(stateLock) {
            if (switched) {
                publishIdentity(
                    AuthState(
                        signedOut = committed[signedOutKey] ?: false,
                        dataOwner = committed[dataOwnerKey],
                        instanceId = config?.instanceId,
                        dataOwnerInstance = committed[dataOwnerInstanceKey],
                        hasSignedInBefore = committed[everSignedInKey] ?: state.value.hasSignedInBefore,
                        namespaceId = targetNamespaceRecord?.namespaceId,
                        boundInstanceId = targetNamespaceRecord?.trustedInstanceUuid,
                        identityVerified = targetNamespaceRecord?.verified == true,
                        provisional = false,
                    )
                )
            }
            ConnectionStore.publish(
                config = config,
                namespaceId = targetNamespaceRecord?.namespaceId,
                boundInstanceId = targetNamespaceRecord?.trustedInstanceUuid,
                relocationPublicKey = targetNamespaceRecord?.trustedPublicKey,
                identityVerified = targetNamespaceRecord?.verified == true,
            )
        }
    }

    /**
     * Atomically commits legacy-bridge connection import AND consumption timestamp in a single DataStore transaction,
     * rejecting double-imports inside the transaction. Never imports bearer tokens.
     */
    suspend fun importLegacyBridgeConnection(
        store: DataStore<Preferences>,
        next: ConnectionConfig?,
        bridgeMigratedAtKey: Preferences.Key<Long>,
        nowMs: Long = System.currentTimeMillis(),
    ) = lock.withLock {
        val config = next?.validated()
        val previous = ConnectionStore.state.value
        writerFence.incrementAndGet()
        ApiClient.cancelAllRequests()

        val committed = store.edit { p ->
            check((p[bridgeMigratedAtKey] ?: 0L) <= 0L) { "旧版连接迁移已完成，无需重复导入" }
            check(p[pendingRelocationJournalKey] == null) { "正在完成实例迁移，请先完成恢复" }
            captureLegacyOwner(p)
            val namespaces = decodeNamespaces(p[trustedNamespacesKey]).toMutableMap()
            val targetRecord = if (config != null) {
                val freshId = newNamespaceId()
                TrustedNamespaceRecord(
                    namespaceId = freshId,
                    apiBaseUrl = config.apiBaseUrl,
                    verified = false,
                ).also { namespaces[freshId] = it }
            } else null

            val owner = p[dataOwnerKey] ?: p[userKey]
            val mustLogin = p[signedOutKey] == true || p[signedInKey] == true
            owner?.let { p[dataOwnerKey] = it }
            if (owner != null && p[dataOwnerInstanceKey] == null) {
                (state.value.dataOwnerInstance ?: previous.instanceId)?.let { p[dataOwnerInstanceKey] = it }
            }
            p.remove(tokenKey); p.remove(userKey); p.remove(deviceKey); p.remove(deviceUidKey); p.remove(guestKey); p.remove(signedInKey)
            p.remove(provisionalKey)
            p[signedOutKey] = mustLogin
            p[ConnectionStore.localOnlyKey] = config == null
            config?.let { p[ConnectionStore.configKey] = it.encode() } ?: p.remove(ConnectionStore.configKey)
            p[trustedNamespacesKey] = encodeNamespaces(namespaces)
            targetRecord?.let { p[activeNamespaceIdKey] = it.namespaceId } ?: p.remove(activeNamespaceIdKey)
            p[bridgeMigratedAtKey] = nowMs.coerceAtLeast(1L)
        }

        val activeRecord = if (config != null) restoredTrustedNamespace(committed, config.apiBaseUrl) else null
        synchronized(stateLock) {
            publishIdentity(
                AuthState(
                    signedOut = committed[signedOutKey] ?: false,
                    dataOwner = committed[dataOwnerKey],
                    instanceId = config?.instanceId,
                    dataOwnerInstance = committed[dataOwnerInstanceKey],
                    hasSignedInBefore = committed[everSignedInKey] ?: state.value.hasSignedInBefore,
                    namespaceId = activeRecord?.namespaceId,
                    boundInstanceId = null,
                    identityVerified = false,
                    provisional = false,
                )
            )
            ConnectionStore.publish(
                config = config,
                namespaceId = activeRecord?.namespaceId,
                boundInstanceId = null,
                relocationPublicKey = null,
                identityVerified = false,
            )
        }
    }

    /**
     * Verifies and enrolls `(instanceUuid, publicKey)` over the authenticated connection.
     * - If the active namespace is already pinned: requires exact `(instanceUuid, publicKey)` match.
     *   On mismatch, preserves the old namespace pin untouched, allocates a fresh isolated namespace,
     *   clears active credentials, cancels OkHttp requests, and returns [EnrollmentResult.MISMATCH_CLEARED].
     * - If the active namespace is unpinned: binds `(instanceUuid, publicKey)` to a fresh/active opaque namespace,
     *   atomically migrates any provisional/pre-enrollment rows into that namespace, and clears provisional quarantine.
     */
    suspend fun enrollInstanceIdentity(
        store: DataStore<Preferences>,
        expectedConnection: ConnectionState,
        instanceUuid: String,
        publicKey: String,
        migrateScope: suspend (sourceScope: String, destinationScope: String) -> Unit,
    ): EnrollmentResult {
        require(instanceUuid.isNotBlank() && instanceUuid.length <= 128 && instanceUuid.none { it.isISOControl() }) { "实例标识无效" }
        require(RelocationVerifier.isValidPublicKey(publicKey)) { "实例公钥无效" }
        return lock.withLock {
            val currentConn = ConnectionStore.state.value
            check(expectedConnection.config != null && currentConn.config?.apiBaseUrl == expectedConnection.config.apiBaseUrl) {
                "连接已改变，取消绑定实例身份"
            }
            val p = store.data.first()
            check(p[pendingRelocationJournalKey] == null) { "正在完成实例迁移，请先完成恢复" }
            val namespaces = decodeNamespaces(p[trustedNamespacesKey]).toMutableMap()
            val activeId = p[activeNamespaceIdKey]?.takeIf { it.isNotBlank() }
            val existingRecord = activeId?.let { namespaces[it] }?.takeIf { it.apiBaseUrl == currentConn.config.apiBaseUrl }

            if (existingRecord != null && existingRecord.verified) {
                if (existingRecord.trustedInstanceUuid == instanceUuid && existingRecord.trustedPublicKey == publicKey) {
                    val wasProvisional = p[provisionalKey] == true
                    if (wasProvisional || !currentConn.identityVerified) {
                        val activeUserId = p[userKey].takeUnless { p[signedOutKey] == true }
                        if (activeUserId != null) {
                            migrateScope("quarantine:${existingRecord.namespaceId}\n$activeUserId", "${existingRecord.namespaceId}\n$activeUserId")
                        }
                        val updated = existingRecord.copy(userId = activeUserId ?: existingRecord.userId)
                        namespaces[existingRecord.namespaceId] = updated
                        val committed = store.edit { prefs ->
                            prefs[provisionalKey] = false
                            prefs[activeNamespaceIdKey] = existingRecord.namespaceId
                            prefs[trustedNamespacesKey] = encodeNamespaces(namespaces)
                            if (activeUserId != null) prefs[dataOwnerInstanceKey] = existingRecord.namespaceId
                        }
                        synchronized(stateLock) {
                            val cur = state.value
                            ConnectionStore.publish(
                                config = currentConn.config,
                                namespaceId = existingRecord.namespaceId,
                                boundInstanceId = existingRecord.trustedInstanceUuid,
                                relocationPublicKey = existingRecord.trustedPublicKey,
                                identityVerified = true,
                            )
                            publishIdentity(
                                cur.copy(
                                    dataOwnerInstance = committed[dataOwnerInstanceKey] ?: cur.dataOwnerInstance,
                                    namespaceId = existingRecord.namespaceId,
                                    boundInstanceId = existingRecord.trustedInstanceUuid,
                                    identityVerified = true,
                                    provisional = false,
                                )
                            )
                        }
                    }
                    return@withLock EnrollmentResult.ALREADY_PINNED
                }

                // Identity mismatch! Preserve existingRecord intact in trustedNamespacesKey; isolate into a fresh unpinned namespace.
                writerFence.incrementAndGet()
                ApiClient.cancelAllRequests()
                namespaces[existingRecord.namespaceId] = existingRecord.copy(mismatchIsolated = true)
                val freshId = newNamespaceId()
                namespaces[freshId] = TrustedNamespaceRecord(
                    namespaceId = freshId,
                    apiBaseUrl = currentConn.config.apiBaseUrl,
                    verified = false,
                )
                val committed = store.edit { prefs ->
                    captureLegacyOwner(prefs)
                    prefs.remove(tokenKey); prefs.remove(userKey); prefs.remove(deviceKey); prefs.remove(deviceUidKey); prefs.remove(guestKey); prefs.remove(signedInKey)
                    prefs.remove(provisionalKey)
                    prefs[signedOutKey] = true
                    prefs[activeNamespaceIdKey] = freshId
                    prefs[trustedNamespacesKey] = encodeNamespaces(namespaces)
                }
                synchronized(stateLock) {
                    ConnectionStore.publish(
                        config = currentConn.config,
                        namespaceId = freshId,
                        boundInstanceId = null,
                        relocationPublicKey = null,
                        identityVerified = false,
                    )
                    publishIdentity(
                        AuthState(
                            signedOut = true,
                            dataOwner = committed[dataOwnerKey],
                            instanceId = currentConn.instanceId,
                            dataOwnerInstance = committed[dataOwnerInstanceKey],
                            hasSignedInBefore = committed[everSignedInKey] ?: state.value.hasSignedInBefore,
                            namespaceId = freshId,
                            boundInstanceId = null,
                            identityVerified = false,
                            provisional = false,
                        )
                    )
                }
                return@withLock EnrollmentResult.MISMATCH_CLEARED
            }

            // First-time binding for this namespace.
            // Never sweep pre-existing legacy URL/user or URL/guest scopes unconditionally:
            // unverified sessions operate in quarantine and only promote this session's own quarantine data.
            val targetNsId = existingRecord?.namespaceId ?: newNamespaceId()
            val activeUserId = p[userKey].takeUnless { p[signedOutKey] == true }
            val activeUrl = currentConn.config.apiBaseUrl
            if (activeUserId != null) {
                migrateScope("quarantine:$targetNsId\n$activeUserId", "$targetNsId\n$activeUserId")
            }

            val pinnedRecord = TrustedNamespaceRecord(
                namespaceId = targetNsId,
                apiBaseUrl = activeUrl,
                trustedInstanceUuid = instanceUuid,
                trustedPublicKey = publicKey,
                userId = activeUserId,
                verified = true,
            )
            namespaces[targetNsId] = pinnedRecord
            val committed = store.edit { prefs ->
                prefs[provisionalKey] = false
                prefs[activeNamespaceIdKey] = targetNsId
                prefs[trustedNamespacesKey] = encodeNamespaces(namespaces)
                if (activeUserId != null) prefs[dataOwnerInstanceKey] = targetNsId
            }
            synchronized(stateLock) {
                val cur = state.value
                ConnectionStore.publish(
                    config = currentConn.config,
                    namespaceId = targetNsId,
                    boundInstanceId = instanceUuid,
                    relocationPublicKey = publicKey,
                    identityVerified = true,
                )
                publishIdentity(
                    cur.copy(
                        dataOwnerInstance = committed[dataOwnerInstanceKey] ?: cur.dataOwnerInstance,
                        namespaceId = targetNsId,
                        boundInstanceId = instanceUuid,
                        identityVerified = true,
                        provisional = false,
                    )
                )
            }
            EnrollmentResult.ENROLLED
        }
    }

    /**
     * Crash-safe two-phase cryptographic relocation under writer fencing:
     * 1) Verifies ECDSA P-256 proof offline against the active namespace's pinned public key.
     * 2) Writes [PendingRelocationJournal] & clears active credentials BEFORE touching Room/nonces.
     * 3) Executes [migrateAndConsume] inside Room's single `BEGIN IMMEDIATE` transaction.
     * 4) Finalizes DataStore namespace endpoint + consumed nonce + config and clears the journal.
     */
    suspend fun relocateConnection(
        store: DataStore<Preferences>,
        nextConfig: ConnectionConfig,
        proofDoc: RelocationProofDocument?,
        verifier: RelocationVerifier = RelocationVerifier(),
        extraConsumedNonces: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
        migrateAndConsume: suspend (sourceScope: String?, destinationScope: String?, instanceId: String, nonce: String) -> Unit,
    ): Result<Unit> {
        writerFence.incrementAndGet()
        ApiClient.cancelAllRequests()
        return lock.withLock {
            val p = store.data.first()
            check(p[pendingRelocationJournalKey] == null) { "存在未完成的迁移记录，请先执行恢复" }
            val currentConn = ConnectionStore.state.value
            val namespaces = decodeNamespaces(p[trustedNamespacesKey]).toMutableMap()
            val activeNsId = p[activeNamespaceIdKey]?.takeIf { it.isNotBlank() }
            val activeRecord = activeNsId?.let { namespaces[it] }?.takeIf {
                currentConn.config != null && it.apiBaseUrl == currentConn.config.apiBaseUrl && it.verified
            }
            val pinnedId = activeRecord?.trustedInstanceUuid
            val pinnedKey = activeRecord?.trustedPublicKey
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
                // Keep old pinned namespace intact in trustedNamespacesKey, allocate a fresh isolated unpinned namespace, and clear auth.
                writerFence.incrementAndGet()
                val freshId = newNamespaceId()
                if (currentConn.config != null) {
                    namespaces[freshId] = TrustedNamespaceRecord(
                        namespaceId = freshId,
                        apiBaseUrl = currentConn.config.apiBaseUrl,
                        verified = false,
                    )
                }
                val committed = store.edit { prefs ->
                    captureLegacyOwner(prefs)
                    val owner = prefs[dataOwnerKey] ?: prefs[userKey]
                    owner?.let { prefs[dataOwnerKey] = it }
                    prefs.remove(tokenKey); prefs.remove(userKey); prefs.remove(deviceKey); prefs.remove(deviceUidKey); prefs.remove(guestKey); prefs.remove(signedInKey)
                    prefs.remove(provisionalKey)
                    prefs[signedOutKey] = true
                    if (currentConn.config != null) {
                        prefs[activeNamespaceIdKey] = freshId
                        prefs[trustedNamespacesKey] = encodeNamespaces(namespaces)
                    } else {
                        prefs.remove(activeNamespaceIdKey)
                    }
                }
                synchronized(stateLock) {
                    val effectiveNs = if (currentConn.config != null) freshId else null
                    ConnectionStore.publish(
                        config = currentConn.config,
                        namespaceId = effectiveNs,
                        boundInstanceId = null,
                        relocationPublicKey = null,
                        identityVerified = false,
                    )
                    publishIdentity(
                        AuthState(
                            signedOut = true,
                            dataOwner = committed[dataOwnerKey],
                            instanceId = currentConn.instanceId,
                            dataOwnerInstance = committed[dataOwnerInstanceKey],
                            hasSignedInBefore = committed[everSignedInKey] ?: state.value.hasSignedInBefore,
                            namespaceId = effectiveNs,
                            boundInstanceId = null,
                            identityVerified = false,
                            provisional = false,
                        )
                    )
                }
                return@withLock Result.failure(SecurityException(verification.reason))
            }

            val payload = (verification as RelocationVerificationResult.Valid).payload
            val boundRecord = checkNotNull(activeRecord)
            val boundId = checkNotNull(pinnedId)
            val boundKey = checkNotNull(pinnedKey)
            val validatedConfig = nextConfig.validated()
            val activeUserId = p[userKey] ?: p[dataOwnerKey] ?: boundRecord.userId
            val destScope = if (activeUserId != null) "${boundRecord.namespaceId}\n$activeUserId" else null

            val journal = PendingRelocationJournal(
                journalId = UUID.randomUUID().toString(),
                namespaceId = boundRecord.namespaceId,
                sourceScope = null,
                destinationScope = destScope,
                targetConfigJson = validatedConfig.encode(),
                boundInstanceId = boundId,
                relocationPublicKey = boundKey,
                nonce = payload.nonce,
                committedAtMs = nowMs,
            )

            // Phase 1: durably record relocation intent, clear credentials both on disk and in memory,
            // and quarantine active process state before touching Room.
            writerFence.incrementAndGet()
            ApiClient.cancelAllRequests()
            val phase1Committed = store.edit { prefs ->
                captureLegacyOwner(prefs)
                if (activeUserId != null) {
                    prefs[dataOwnerKey] = activeUserId
                    prefs[dataOwnerInstanceKey] = boundRecord.namespaceId
                }
                prefs.remove(tokenKey); prefs.remove(userKey); prefs.remove(deviceKey); prefs.remove(deviceUidKey); prefs.remove(guestKey); prefs.remove(signedInKey)
                prefs[provisionalKey] = true
                prefs[signedOutKey] = true
                prefs[pendingRelocationJournalKey] = Json.encodeToString(journal)
            }
            synchronized(stateLock) {
                publishIdentity(
                    AuthState(
                        signedOut = true,
                        dataOwner = phase1Committed[dataOwnerKey],
                        instanceId = currentConn.instanceId,
                        dataOwnerInstance = phase1Committed[dataOwnerInstanceKey],
                        hasSignedInBefore = phase1Committed[everSignedInKey] ?: state.value.hasSignedInBefore,
                        namespaceId = boundRecord.namespaceId,
                        boundInstanceId = boundId,
                        identityVerified = false,
                        provisional = true,
                    )
                )
            }

            // Phase 2: single BEGIN IMMEDIATE Room nonce spend (pinned namespace scope is already URL-invariant).
            try {
                migrateAndConsume(null, destScope, boundId, payload.nonce)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                // Room transaction rolled back cleanly; clear pending journal & publish cleared in-memory auth.
                writerFence.incrementAndGet()
                ApiClient.cancelAllRequests()
                val clearedCommitted = store.edit { prefs ->
                    prefs.remove(pendingRelocationJournalKey)
                    prefs.remove(provisionalKey)
                    prefs[signedOutKey] = true
                }
                synchronized(stateLock) {
                    publishIdentity(
                        AuthState(
                            signedOut = true,
                            dataOwner = clearedCommitted[dataOwnerKey],
                            instanceId = currentConn.instanceId,
                            dataOwnerInstance = clearedCommitted[dataOwnerInstanceKey],
                            hasSignedInBefore = clearedCommitted[everSignedInKey] ?: state.value.hasSignedInBefore,
                            namespaceId = boundRecord.namespaceId,
                            boundInstanceId = boundId,
                            identityVerified = boundRecord.verified,
                            provisional = false,
                        )
                    )
                }
                return@withLock Result.failure(e)
            }

            // Phase 3: finalize DataStore state & clear journal.
            finalizeRelocationLocked(store, journal, validatedConfig, namespaces, persistedNonces + extraConsumedNonces)
            Result.success(Unit)
        }
    }

    /** Replays any interrupted Phase 2/3 relocation journal on startup so crashes never split nonce/Room/prefs. */
    suspend fun recoverPendingRelocationIfNeeded(
        store: DataStore<Preferences>,
        recoverRoom: suspend (sourceScope: String?, destinationScope: String?, instanceId: String, nonce: String) -> Unit,
    ): Boolean = lock.withLock {
        val p = store.data.first()
        val journal = decodeJournal(p[pendingRelocationJournalKey]) ?: return@withLock false
        writerFence.incrementAndGet()
        ApiClient.cancelAllRequests()
        val validatedConfig = ConnectionConfig.decode(journal.targetConfigJson)
        val effectiveSourceScope = journal.sourceScope?.takeIf { src -> src.startsWith("${journal.namespaceId}\n") }
        recoverRoom(effectiveSourceScope, journal.destinationScope, journal.boundInstanceId, journal.nonce)
        val namespaces = decodeNamespaces(p[trustedNamespacesKey]).toMutableMap()
        val persistedNonces = decodeNonces(p[consumedRelocationNoncesKey])
        finalizeRelocationLocked(store, journal, validatedConfig, namespaces, persistedNonces)
        true
    }

    private suspend fun finalizeRelocationLocked(
        store: DataStore<Preferences>,
        journal: PendingRelocationJournal,
        validatedConfig: ConnectionConfig,
        namespaces: MutableMap<String, TrustedNamespaceRecord>,
        existingNonces: Set<String>,
    ) {
        val currentRecord = namespaces[journal.namespaceId]
        val updatedRecord = TrustedNamespaceRecord(
            namespaceId = journal.namespaceId,
            apiBaseUrl = validatedConfig.apiBaseUrl,
            trustedInstanceUuid = journal.boundInstanceId,
            trustedPublicKey = journal.relocationPublicKey,
            userId = currentRecord?.userId ?: state.value.dataOwner,
            verified = true,
        )
        namespaces[journal.namespaceId] = updatedRecord
        val updatedNonces = existingNonces + journal.nonce
        val committed = store.edit { prefs ->
            prefs.remove(tokenKey); prefs.remove(userKey); prefs.remove(deviceKey); prefs.remove(deviceUidKey); prefs.remove(guestKey); prefs.remove(signedInKey)
            prefs.remove(provisionalKey)
            prefs[signedOutKey] = true
            prefs[activeNamespaceIdKey] = journal.namespaceId
            prefs[trustedNamespacesKey] = encodeNamespaces(namespaces)
            prefs[consumedRelocationNoncesKey] = encodeNonces(updatedNonces)
            prefs[ConnectionStore.localOnlyKey] = false
            prefs[ConnectionStore.configKey] = validatedConfig.encode()
            prefs.remove(pendingRelocationJournalKey)
        }
        writerFence.incrementAndGet()
        synchronized(stateLock) {
            ConnectionStore.publish(
                config = validatedConfig,
                namespaceId = journal.namespaceId,
                boundInstanceId = journal.boundInstanceId,
                relocationPublicKey = journal.relocationPublicKey,
                identityVerified = true,
            )
            publishIdentity(
                AuthState(
                    signedOut = true,
                    dataOwner = committed[dataOwnerKey],
                    instanceId = validatedConfig.instanceId,
                    dataOwnerInstance = committed[dataOwnerInstanceKey],
                    hasSignedInBefore = committed[everSignedInKey] ?: state.value.hasSignedInBefore,
                    namespaceId = journal.namespaceId,
                    boundInstanceId = journal.boundInstanceId,
                    identityVerified = true,
                    provisional = false,
                )
            )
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
