package com.oriva.plugin

import android.view.Gravity
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.json.*

/** Implementations read the host's accepted cached projections; they must never fetch a network. */
interface PluginQueryProvider {
    fun queryToday(date: String): String
    fun queryPlan(id: Long): String
    fun queryReport(period: String): String
}

object EmptyPluginQueryProvider : PluginQueryProvider {
    override fun queryToday(date: String): String = error("Host projection unavailable")
    override fun queryPlan(id: Long): String = error("Host projection unavailable")
    override fun queryReport(period: String): String = error("Host projection unavailable")
}

/** JSON is the only value crossing the JS/host boundary. No Context or reflection is exposed. */
class JsPluginBridge(
    private val declared: Set<PluginCapability>,
    private val capabilities: PluginCapabilities,
    private val queries: PluginQueryProvider,
    private val pluginId: String = "",
    private val storage: PluginStorageProvider = PluginHostStorage,
    private val isCurrent: () -> Boolean = { true },
    private val withCommitLock: (((() -> Unit) -> Unit))? = null,
    private val commitGate: ((PluginCapability?) -> Unit)? = null,
    private val wireOverride: ((ByteArray) -> ByteArray)? = null,
) {
    private var calls = 0

    fun postMessage(raw: String): String {
        if (++calls > MAX_CALLS) return failure("CALL_LIMIT", "Host call limit exceeded")
        if (raw.length > MAX_JSON_CHARS) return failure("INVALID_REQUEST", "Request is too large")
        val request = try { Json.parseToJsonElement(raw).jsonObject }
        catch (_: IllegalArgumentException) { return failure("INVALID_REQUEST", "Request must be a JSON object") }
        val op = request["op"] as? JsonPrimitive
        if (op == null || !op.isString) return failure("INVALID_REQUEST", "Operation is required")
        val needed = OPERATIONS[op.content] ?: return failure("UNKNOWN_OPERATION", "Unsupported host operation")
        if (needed !in declared) return failure("CAPABILITY_NOT_DECLARED", "Capability $needed is not declared")
        val args = request["args"] ?: JsonObject(emptyMap())
        if (args !is JsonObject) return failure("INVALID_REQUEST", "Arguments must be an object")
        return try {
            when (op.content) {
                "query.today" -> {
                    val dateValue = args["date"] as? JsonPrimitive
                    require(args["date"] == null || (dateValue != null && dateValue.isString && dateValue.content.length <= 10))
                    val date = dateValue?.content.orEmpty()
                    if (date.isNotEmpty()) {
                        require(date.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")))
                        require(runCatching { SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
                            isLenient = false; timeZone = TimeZone.getTimeZone("UTC")
                        }.parse(date) }.getOrNull() != null)
                    }
                    hostSnapshot { queries.queryToday(date) }
                }
                "query.plan" -> {
                    val id = args["id"] as? JsonPrimitive
                    require(id != null && !id.isString)
                    val number = id.longOrNull ?: throw IllegalArgumentException("Numeric id required")
                    require(number != 0L && number in -9_007_199_254_740_991L..9_007_199_254_740_991L)
                    hostSnapshot { queries.queryPlan(number) }
                }
                "query.report" -> {
                    val period = requiredString(args, "period", 64)
                    require(period in setOf("day", "week", "month"))
                    hostSnapshot { queries.queryReport(period) }
                }
                "storage.get" -> {
                    val ownerId = requireBoundPluginId()
                    val key = requiredStorageKey(args)
                    val stored = storage.get(ownerId, key)
                    success(buildJsonObject { put("value", stored?.let(::JsonPrimitive) ?: JsonNull) })
                }
                "storage.set" -> {
                    val ownerId = requireBoundPluginId()
                    val key = requiredStorageKey(args)
                    val rawValue = args["value"] ?: throw IllegalArgumentException("Storage value required")
                    require(rawValue !is JsonNull) { "Storage value cannot be null" }
                    val valueJson = if (rawValue is JsonPrimitive && rawValue.isString) rawValue.content else rawValue.toString()
                    requireValidJsonPayload(valueJson, MAX_STORAGE_VALUE_BYTES)
                    if (!isCurrent()) throw com.oriva.app.api.InvocationRevokedException("Plugin scope or state changed")
                    if (withCommitLock != null && commitGate != null) {
                        storage.setWithCommitGate(ownerId, key, valueJson, withCommitLock) { commitGate.invoke(PluginCapability.STORAGE) }
                    } else {
                        storage.set(ownerId, key, valueJson)
                    }
                    success(buildJsonObject { put("ok", true) })
                }
                "storage.remove" -> {
                    val ownerId = requireBoundPluginId()
                    val key = requiredStorageKey(args)
                    if (!isCurrent()) throw com.oriva.app.api.InvocationRevokedException("Plugin scope or state changed")
                    if (withCommitLock != null && commitGate != null) {
                        storage.removeWithCommitGate(ownerId, key, withCommitLock) { commitGate.invoke(PluginCapability.STORAGE) }
                    } else {
                        storage.remove(ownerId, key)
                    }
                    success(buildJsonObject { put("ok", true) })
                }
                "storage.list" -> {
                    val ownerId = requireBoundPluginId()
                    val prefixEl = args["prefix"]
                    val prefix = if (prefixEl == null || prefixEl is JsonNull) {
                        null
                    } else {
                        val prim = prefixEl as? JsonPrimitive
                        require(prim != null && prim.isString && prim.content.length <= MAX_STORAGE_KEY_LEN && prim.content.none { it.isISOControl() })
                        prim.content
                    }
                    val entries = storage.list(ownerId, prefix)
                    success(
                        buildJsonObject {
                            putJsonArray("items") {
                                entries.forEach { (k, v) ->
                                    addJsonObject {
                                        put("key", k)
                                        put("value", v)
                                    }
                                }
                            }
                        }
                    )
                }
                "home" -> capabilities.home()?.let { it.requestHome(); success() } ?: unavailable()
                "haptic" -> capabilities.haptic()?.let { it.perform(); success() } ?: unavailable()
                "feedback" -> {
                    val code = requiredString(args, "code", 128)
                    capabilities.feedback()?.let { it.emit(code); success() } ?: unavailable()
                }
                "overlay" -> {
                    val text = requiredString(args, "text", 500)
                    val durationValue = args["displayMillis"] as? JsonPrimitive
                    require(args["displayMillis"] == null || (durationValue != null && !durationValue.isString))
                    val duration = if (durationValue == null) 2_000L else durationValue.longOrNull
                        ?: throw IllegalArgumentException("Numeric duration required")
                    require(duration in 200L..10_000L)
                    capabilities.overlay()?.let { overlay ->
                        overlay.show(PluginViewFactory { context ->
                            TextView(context).apply {
                                this.text = text
                                textSize = 20f
                                gravity = Gravity.CENTER
                                setTextColor(0xffffffff.toInt())
                                setBackgroundColor(0xff20242b.toInt())
                                val spacing = (24 * resources.displayMetrics.density).toInt()
                                setPadding(spacing, spacing, spacing, spacing)
                            }
                        }, duration, Runnable {})
                        success()
                    } ?: unavailable()
                }
                else -> failure("UNKNOWN_OPERATION", "Unsupported host operation")
            }
        } catch (error: IllegalArgumentException) {
            val msg = error.message.orEmpty()
            if (msg.contains("上限") || msg.contains("200") || msg.contains("quota", ignoreCase = true)) {
                failure("QUOTA_EXCEEDED", "Plugin storage quota exceeded")
            } else {
                failure("INVALID_REQUEST", "Invalid operation arguments")
            }
        } catch (revoked: com.oriva.app.api.InvocationRevokedException) {
            throw revoked
        } catch (_: Exception) {
            failure("HOST_ERROR", "Host operation failed")
        }
    }

    // JNI uses UTF-8 byte arrays, avoiding Java's modified UTF-8 corruption of supplementary text.
    fun postMessageUtf8(request: ByteArray): ByteArray =
        wireOverride?.invoke(request) ?: postMessage(request.toString(Charsets.UTF_8)).toByteArray(Charsets.UTF_8)

    private fun requireBoundPluginId(): String {
        val owner = pluginId.trim()
        require(owner.isNotEmpty() && owner.length <= MAX_STORAGE_KEY_LEN && owner.none { it.isISOControl() }) {
            "Host plugin identity is not bound"
        }
        return owner
    }

    private fun requiredStorageKey(args: JsonObject): String {
        val key = requiredString(args, "key", MAX_STORAGE_KEY_LEN)
        require(key.none { it.isISOControl() }) { "Invalid storage key" }
        return key
    }

    private fun hostSnapshot(read: () -> String): String = try {
        check(isCurrent())
        val snapshot = read()
        require(snapshot.length <= MAX_JSON_CHARS)
        val response = success(Json.parseToJsonElement(snapshot))
        check(isCurrent())
        response
    } catch (_: Exception) { failure("HOST_ERROR", "Host projection unavailable") }

    private fun requiredString(args: JsonObject, key: String, maxLength: Int): String {
        val value = args[key] as? JsonPrimitive
        require(value != null && value.isString && value.content.isNotBlank() && value.content.length <= maxLength)
        return value.content
    }

    private fun unavailable() = failure("CAPABILITY_UNAVAILABLE", "Host capability is unavailable")
    private fun success(data: JsonElement = JsonNull) = buildJsonObject { put("ok", true); put("data", data) }.toString()
    private fun failure(code: String, message: String) = buildJsonObject {
        put("ok", false)
        put("code", code); put("error", message)
    }.toString()

    companion object {
        const val MAX_JSON_CHARS = 256 * 1024
        const val MAX_STORAGE_VALUE_BYTES = 16 * 1024
        const val MAX_STORAGE_KEYS = 200
        private const val MAX_STORAGE_KEY_LEN = 128
        private const val MAX_CALLS = 256
        private val strictJson = Json { isLenient = false; allowSpecialFloatingPointValues = false }
        private val OPERATIONS = mapOf(
            "overlay" to PluginCapability.OVERLAY, "home" to PluginCapability.HOME,
            "haptic" to PluginCapability.HAPTIC, "feedback" to PluginCapability.FEEDBACK,
            "query.today" to PluginCapability.QUERY_TODAY, "query.plan" to PluginCapability.QUERY_PLAN,
            "query.report" to PluginCapability.QUERY_REPORT,
            "storage.get" to PluginCapability.STORAGE,
            "storage.set" to PluginCapability.STORAGE,
            "storage.remove" to PluginCapability.STORAGE,
            "storage.list" to PluginCapability.STORAGE,
        )

        private val STRICT_JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

        internal fun requireValidJsonPayload(raw: String, maxBytes: Int = MAX_STORAGE_VALUE_BYTES) {
            val trimmed = raw.trim()
            require(trimmed.isNotEmpty()) { "Storage value must not be blank" }
            require(Charsets.UTF_8.newEncoder().canEncode(raw)) { "Storage value contains invalid UTF-8" }
            require(raw.toByteArray(Charsets.UTF_8).size <= maxBytes) {
                "Storage value exceeds $maxBytes UTF-8 bytes"
            }
            val validRoot = trimmed == "true" ||
                trimmed == "false" ||
                trimmed == "null" ||
                STRICT_JSON_NUMBER.matches(trimmed) ||
                trimmed.startsWith("{") ||
                trimmed.startsWith("[") ||
                trimmed.startsWith("\"")
            require(validRoot) { "Storage value must be valid complete JSON" }
            try {
                strictJson.parseToJsonElement(trimmed)
            } catch (error: Exception) {
                throw IllegalArgumentException("Storage value must be valid complete JSON", error)
            }
        }
    }
}
