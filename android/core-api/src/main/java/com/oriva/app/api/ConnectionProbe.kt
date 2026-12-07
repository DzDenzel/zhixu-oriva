package com.oriva.app.api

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
    val instanceId: String? = null,
    val relocationPublicKey: String? = null,
    val version: String? = null,
)

object ConnectionProbe {
    private const val MAX_HEALTH_BYTES = 16_384

    fun parseHealth(payload: String): ConnectionHealthResult {
        val doc = Json.parseToJsonElement(payload).jsonObject
        val status = doc["status"]?.jsonPrimitive?.contentOrNull
        val label = doc["instanceLabel"]?.jsonPrimitive?.contentOrNull
            ?.trim()
            ?.takeIf { it.length in 1..80 && it.none(Char::isISOControl) }
        val initialized = doc["initialized"]?.jsonPrimitive?.booleanOrNull
        val deploymentEnabled = doc["deploymentEnabled"]?.jsonPrimitive?.booleanOrNull
        val instanceId = doc["instanceId"]?.jsonPrimitive?.contentOrNull
            ?.trim()
            ?.takeIf { it.length in 1..128 && it.none(Char::isISOControl) }
        val relocationPublicKey = doc["relocationPublicKey"]?.jsonPrimitive?.contentOrNull
            ?.trim()
            ?.takeIf { it.length in 1..512 && it.none(Char::isISOControl) }
        val version = doc["version"]?.jsonPrimitive?.contentOrNull
            ?.trim()
            ?.takeIf { it.length in 1..32 && it.none(Char::isISOControl) }
        return ConnectionHealthResult(
            reachable = true,
            healthy = status.equals("UP", ignoreCase = true),
            instanceLabel = label,
            initialized = initialized,
            deploymentEnabled = deploymentEnabled,
            instanceId = instanceId,
            relocationPublicKey = relocationPublicKey,
            version = version,
        )
    }

    fun probeHealth(
        config: ConnectionConfig,
        fetch: (ConnectionConfig, String) -> ByteArray = { c, url ->
            ConnectionHttp.publicGet(c, url, publicOnly = false, timeoutSeconds = 5, maxBytes = MAX_HEALTH_BYTES)
        },
    ): ConnectionHealthResult = try {
        val bytes = fetch(config, config.apiBaseUrl + "health")
        if (bytes.size > MAX_HEALTH_BYTES) {
            ConnectionHealthResult(reachable = false)
        } else {
            parseHealth(bytes.toString(Charsets.UTF_8))
        }
    } catch (_: Exception) {
        ConnectionHealthResult(reachable = false)
    }
}
