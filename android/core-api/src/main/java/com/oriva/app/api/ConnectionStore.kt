package com.oriva.app.api

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

data class ConnectionState(
    val config: ConnectionConfig?,
    val revision: Long = 0,
    val boundInstanceId: String? = config?.boundInstanceId,
    val relocationPublicKey: String? = config?.relocationPublicKey,
) {
    val instanceId: String? get() = config?.instanceId
    val effectiveScopeKey: String?
        get() = boundInstanceId?.takeIf { it.isNotBlank() }?.let { "instance:$it" } ?: instanceId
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
        val boundId = if (config != null) prefs[TokenStore.boundInstanceIdKey]?.takeIf { it.isNotBlank() } ?: config.boundInstanceId else null
        val relKey = if (config != null) prefs[TokenStore.relocationPublicKeyKey]?.takeIf { it.isNotBlank() } ?: config.relocationPublicKey else null
        publish(config, boundId, relKey)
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
        boundInstanceId: String? = config?.boundInstanceId,
        relocationPublicKey: String? = config?.relocationPublicKey,
    ) {
        val previous = mutableState.value
        val effectiveBoundId = if (config != null) boundInstanceId?.takeIf { it.isNotBlank() } else null
        val effectiveKey = if (config != null) relocationPublicKey?.takeIf { it.isNotBlank() } else null
        if (config != previous.config || effectiveBoundId != previous.boundInstanceId || effectiveKey != previous.relocationPublicKey) {
            mutableState.value = ConnectionState(config, previous.revision + 1, effectiveBoundId, effectiveKey)
            if (config?.apiBaseUrl != previous.config?.apiBaseUrl) {
                mutableReachability.value = ConnectionReachability(apiBaseUrl = config?.apiBaseUrl)
            }
        }
    }
}
