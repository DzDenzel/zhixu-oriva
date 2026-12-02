package com.oriva.app.migration

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest

internal object LegacyBridgeContract {
    const val LEGACY_PACKAGE = "com.planlock.app"
    const val NEW_PACKAGE = "com.oriva.app"
    const val BRIDGE_AUTHORITY = "com.planlock.app.migration.bridge"
    const val BRIDGE_PERMISSION = "com.planlock.app.permission.MIGRATION_BRIDGE"
    const val BRIDGE_PATH = "snapshot"
    const val BRIDGE_URI = "content://com.planlock.app.migration.bridge/snapshot"
    const val COLUMN_PAYLOAD_JSON = "payload_json"
    const val SCHEMA_VERSION = 1

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}

internal data class LegacyBridgeSnapshot(
    val schemaVersion: Int = LegacyBridgeContract.SCHEMA_VERSION,
    val sourcePackage: String = LegacyBridgeContract.LEGACY_PACKAGE,
    val versionName: String = "",
    val versionCode: Long = 0L,
    val exportedAtMs: Long = 0L,
    val instanceLabel: String? = null,
    val apiBaseUrl: String? = null,
    val pluginsCatalogUrl: String? = null,
    val lanAllowed: Boolean = false,
    val token: String? = null,
    val userId: Long? = null,
    val deviceId: Long? = null,
    val guestUserId: Long? = null,
    val signedIn: Boolean = false,
    val pendingRecordCount: Int = 0,
    val planCount: Int = 0,
    val journalCount: Int = 0,
    val pluginCount: Int = 0,
) {
    fun encode(): String = buildJsonObject {
        put("schemaVersion", JsonPrimitive(schemaVersion))
        put("sourcePackage", JsonPrimitive(sourcePackage))
        put("versionName", JsonPrimitive(versionName))
        put("versionCode", JsonPrimitive(versionCode))
        put("exportedAtMs", JsonPrimitive(exportedAtMs))
        putNullableString("instanceLabel", instanceLabel)
        putNullableString("apiBaseUrl", apiBaseUrl)
        putNullableString("pluginsCatalogUrl", pluginsCatalogUrl)
        put("lanAllowed", JsonPrimitive(lanAllowed))
        putNullableString("token", token)
        putNullableLong("userId", userId)
        putNullableLong("deviceId", deviceId)
        putNullableLong("guestUserId", guestUserId)
        put("signedIn", JsonPrimitive(signedIn))
        put("pendingRecordCount", JsonPrimitive(pendingRecordCount))
        put("planCount", JsonPrimitive(planCount))
        put("journalCount", JsonPrimitive(journalCount))
        put("pluginCount", JsonPrimitive(pluginCount))
    }.toString()

    companion object {
        private val parser = Json { ignoreUnknownKeys = true }

        fun decodeOrNull(raw: String?): LegacyBridgeSnapshot? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val obj = parser.parseToJsonElement(raw).jsonObject
                val version = obj["schemaVersion"]?.jsonPrimitive?.intOrNull ?: return null
                if (version <= 0) return null
                LegacyBridgeSnapshot(
                    schemaVersion = version,
                    sourcePackage = obj.str("sourcePackage") ?: LegacyBridgeContract.LEGACY_PACKAGE,
                    versionName = obj.str("versionName") ?: "",
                    versionCode = obj["versionCode"]?.jsonPrimitive?.longOrNull ?: 0L,
                    exportedAtMs = obj["exportedAtMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                    instanceLabel = obj.str("instanceLabel"),
                    apiBaseUrl = obj.str("apiBaseUrl"),
                    pluginsCatalogUrl = obj.str("pluginsCatalogUrl"),
                    lanAllowed = obj["lanAllowed"]?.jsonPrimitive?.booleanOrNull ?: false,
                    token = obj.str("token"),
                    userId = obj["userId"]?.jsonPrimitive?.longOrNull,
                    deviceId = obj["deviceId"]?.jsonPrimitive?.longOrNull,
                    guestUserId = obj["guestUserId"]?.jsonPrimitive?.longOrNull,
                    signedIn = obj["signedIn"]?.jsonPrimitive?.booleanOrNull ?: false,
                    pendingRecordCount = obj["pendingRecordCount"]?.jsonPrimitive?.intOrNull ?: 0,
                    planCount = obj["planCount"]?.jsonPrimitive?.intOrNull ?: 0,
                    journalCount = obj["journalCount"]?.jsonPrimitive?.intOrNull ?: 0,
                    pluginCount = obj["pluginCount"]?.jsonPrimitive?.intOrNull ?: 0,
                )
            }.getOrNull()
        }

        private fun JsonObject.str(key: String): String? {
            val element = this[key] ?: return null
            if (element is JsonNull) return null
            return element.jsonPrimitive.content
        }
    }
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putNullableString(key: String, value: String?) {
    if (value == null) put(key, JsonNull) else put(key, JsonPrimitive(value))
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putNullableLong(key: String, value: Long?) {
    if (value == null) put(key, JsonNull) else put(key, JsonPrimitive(value))
}
