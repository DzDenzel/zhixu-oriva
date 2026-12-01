package com.planlock.app.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class ConnectionHealthResult(
    val reachable: Boolean,
    val healthy: Boolean = false,
    val instanceLabel: String? = null,
    val initialized: Boolean? = null,
    val deploymentEnabled: Boolean? = null,
)

object ConnectionProbe {
    fun parseHealth(payload: String): ConnectionHealthResult {
        val doc = Json.parseToJsonElement(payload).jsonObject
        val status = doc["status"]?.jsonPrimitive?.contentOrNull
        val label = doc["instanceLabel"]?.jsonPrimitive?.contentOrNull
            ?.trim()
            ?.takeIf { it.length in 1..80 && it.none(Char::isISOControl) }
        val initialized = doc["initialized"]?.jsonPrimitive?.booleanOrNull
        val deploymentEnabled = doc["deploymentEnabled"]?.jsonPrimitive?.booleanOrNull
        return ConnectionHealthResult(
            reachable = true,
            healthy = status.equals("UP", ignoreCase = true),
            instanceLabel = label,
            initialized = initialized,
            deploymentEnabled = deploymentEnabled,
        )
    }

    fun probeHealth(
        config: ConnectionConfig,
        fetch: (ConnectionConfig, String) -> ByteArray = { c, url ->
            ConnectionHttp.publicGet(c, url, publicOnly = false, timeoutSeconds = 5)
        },
    ): ConnectionHealthResult = try {
        val bytes = fetch(config, config.apiBaseUrl + "health")
        parseHealth(bytes.toString(Charsets.UTF_8))
    } catch (_: Exception) {
        ConnectionHealthResult(reachable = false)
    }
}
