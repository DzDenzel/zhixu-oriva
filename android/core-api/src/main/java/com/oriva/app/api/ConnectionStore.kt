package com.oriva.app.api

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

data class ConnectionState(
    val config: ConnectionConfig?,
    val revision: Long = 0,
    val namespaceId: String? = null,
    val boundInstanceId: String? = null,
    val relocationPublicKey: String? = null,
    val identityVerified: Boolean = false,
) {
    val instanceId: String? get() = config?.instanceId
    val effectiveScopeKey: String?
        get() = namespaceId?.takeIf { identityVerified && it.isNotBlank() } ?: instanceId
}

data class ConnectionReachability(
    val apiBaseUrl: String? = null,
    val reachable: Boolean? = null,
    val checkedAtMs: Long = 0L,
)

/** Process state is published only after the DataStore transaction commits. */
object ConnectionStore {
    internal val configKey = stringPreferencesKey("backend_connection_v1")
    internal val localOnlyKey = booleanPreferencesKey("backend_local_only")
    private val mutableState = MutableStateFlow(ConnectionState(ConnectionConfig.initial))
    val state = mutableState.asStateFlow()
    private val mutableReachability = MutableStateFlow(ConnectionReachability(apiBaseUrl = ConnectionConfig.initial?.apiBaseUrl))
    val reachability = mutableReachability.asStateFlow()

    suspend fun restore(store: DataStore<Preferences>) {
        val prefs = store.data.first()
        val config = restoredConfig(prefs, ConnectionConfig.initial)
        val trusted = if (config != null) TokenStore.restoredTrustedNamespace(prefs, config.apiBaseUrl) else null
        publish(
            config = config,
            namespaceId = trusted?.namespaceId,
            boundInstanceId = trusted?.trustedInstanceUuid,
            relocationPublicKey = trusted?.trustedPublicKey,
            identityVerified = trusted?.verified == true,
        )
    }

    internal fun restoredConfig(prefs: Preferences, initial: ConnectionConfig?): ConnectionConfig? = when {
        prefs[localOnlyKey] == true -> null
        prefs[configKey] != null -> ConnectionConfig.decode(requireNotNull(prefs[configKey]))
        // A persisted device session proves the implicit default once connected successfully.
        !prefs[stringPreferencesKey("token")].isNullOrBlank() && prefs[longPreferencesKey("user_id")] != null &&
            prefs[longPreferencesKey("device_id")] != null -> initial ?: ConnectionConfig.legacyDefault()
        else -> initial
    }

    suspend fun needsChoice(store: DataStore<Preferences>): Boolean {
        val prefs = store.data.first()
        return state.value.config == null && prefs[localOnlyKey] != true
    }

    fun reachabilityFor(apiBaseUrl: String?): Boolean? {
        if (apiBaseUrl == null) return null
        val current = mutableReachability.value
        return if (current.apiBaseUrl == apiBaseUrl) current.reachable else null
    }

    fun publishReachability(
        apiBaseUrl: String,
        reachable: Boolean,
        checkedAtMs: Long = System.currentTimeMillis(),
    ) {
        if (mutableState.value.config?.apiBaseUrl != apiBaseUrl) return
        mutableReachability.value = ConnectionReachability(apiBaseUrl, reachable, checkedAtMs)
    }

    internal fun publish(
        config: ConnectionConfig?,
        namespaceId: String? = null,
        boundInstanceId: String? = null,
        relocationPublicKey: String? = null,
        identityVerified: Boolean = false,
    ) {
        val previous = mutableState.value
        val effectiveNs = if (config != null) namespaceId?.takeIf { it.isNotBlank() } else null
        val effectiveBoundId = if (config != null) boundInstanceId?.takeIf { it.isNotBlank() } else null
        val effectiveKey = if (config != null) relocationPublicKey?.takeIf { it.isNotBlank() } else null
        val effectiveVerified = config != null && identityVerified && effectiveNs != null && effectiveBoundId != null && effectiveKey != null
        if (config != previous.config ||
            effectiveNs != previous.namespaceId ||
            effectiveBoundId != previous.boundInstanceId ||
            effectiveKey != previous.relocationPublicKey ||
            effectiveVerified != previous.identityVerified
        ) {
            mutableState.value = ConnectionState(
                config = config,
                revision = previous.revision + 1,
                namespaceId = effectiveNs,
                boundInstanceId = effectiveBoundId,
                relocationPublicKey = effectiveKey,
                identityVerified = effectiveVerified,
            )
            if (config?.apiBaseUrl != previous.config?.apiBaseUrl) {
                mutableReachability.value = ConnectionReachability(apiBaseUrl = config?.apiBaseUrl)
            }
        }
    }
}
