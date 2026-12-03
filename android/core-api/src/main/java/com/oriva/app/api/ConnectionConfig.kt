package com.oriva.app.api

import com.oriva.core.api.BuildConfig
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress

/** Public connection document only. Never put authentication or deployment credentials here. */
@Serializable
data class ConnectionConfig(
    val version: Int = 1,
    val instanceLabel: String,
    val apiBaseUrl: String,
    val pluginsCatalogUrl: String,
    val lanAllowed: Boolean = false,
    val boundInstanceId: String? = null,
    val relocationPublicKey: String? = null,
) {
    val instanceId: String get() = apiBaseUrl
    fun catalogUrl(source: String): String {
        require(source == "official" || source == "third-party")
        return pluginsCatalogUrl + source
    }
    fun encode(): String = codec.encodeToString(this)
    fun validated(): ConnectionConfig = decode(encode())

    companion object {
        @OptIn(ExperimentalSerializationApi::class)
        private val codec = Json { encodeDefaults = true; explicitNulls = false }
        val default: ConnectionConfig get() = ConnectionConfig(
            instanceLabel = "本机开发后端",
            apiBaseUrl = BuildConfig.API_BASE_URL.ifBlank { "https://unconnected.invalid/api/v1/" },
            pluginsCatalogUrl = BuildConfig.API_BASE_URL.ifBlank { "https://unconnected.invalid/api/v1/" } + "plugins/catalog/",
            lanAllowed = true,
        ).validated()
        val initial: ConnectionConfig? get() = default.takeIf { BuildConfig.API_BASE_URL.isNotBlank() }

        // Used only to preserve provenance of pre-connection-settings installations.
        val legacyInstanceId: String get() = "http://" + listOf(10, 0, 2, 2).joinToString(".") + ":8080/api/v1/"
        fun legacyDefault(): ConnectionConfig = ConnectionConfig(instanceLabel = "原本机开发后端",
            apiBaseUrl = legacyInstanceId, pluginsCatalogUrl = legacyInstanceId + "plugins/catalog/", lanAllowed = true)
        private val fields = setOf("version", "instanceLabel", "apiBaseUrl", "pluginsCatalogUrl", "lanAllowed")
        private val optionalFields = setOf("boundInstanceId", "relocationPublicKey")
        private const val DEFAULT_INSTANCE_LABEL = "我的知序"

        fun decode(raw: String): ConnectionConfig = parseUserInput(raw)

        /**
         * Parses any supported connection form without reflecting raw input on failure:
         * 1) legacy 5-key JSON document;
         * 2) compact deep link `oriva://connect?url=...&name=...` (or `u`/`n` aliases);
         * 3) plain server origin/URL such as `http://192.168.1.5:18080`, `192.168.1.5:18080`,
         *    or `https://oriva.example.com`.
         */
        fun parseUserInput(raw: String): ConnectionConfig {
            // A generic error deliberately never reflects user input or parser diagnostics.
            try {
                require(raw.length <= 16_384)
                val trimmed = raw.trim()
                require(trimmed.isNotEmpty() && trimmed.none { it.isISOControl() })
                return when {
                    trimmed.startsWith("{") -> decodeJson(trimmed)
                    trimmed.startsWith("oriva://", ignoreCase = true) -> decodeDeepLink(trimmed)
                    else -> fromEndpoint(trimmed, DEFAULT_INSTANCE_LABEL)
                }
            } catch (_: Exception) {
                throw IllegalArgumentException("连接配置无效：请检查地址格式或连接码；配置不得包含密码或密钥")
            }
        }

        private fun decodeJson(raw: String): ConnectionConfig {
            val doc = Json.parseToJsonElement(raw).jsonObject
            require(doc.keys.containsAll(fields) && doc.keys.all { it in fields || it in optionalFields })
            val v = doc.getValue("version").jsonPrimitive
            val lan = doc.getValue("lanAllowed").jsonPrimitive
            require(!v.isString && v.content == "1" && !lan.isString)
            val lanAllowed = requireNotNull(lan.booleanOrNull)
            fun string(key: String): String = doc.getValue(key).jsonPrimitive.also { require(it.isString) }.content
            fun optionalString(key: String, maxLength: Int): String? {
                val elem = doc[key] ?: return null
                if (elem is JsonNull) return null
                val prim = elem.jsonPrimitive
                require(prim.isString)
                val value = prim.content.trim()
                require(value.length in 1..maxLength && value.none { it.isISOControl() })
                return value
            }
            val label = string("instanceLabel").trim()
            require(label.length in 1..80 && label.none { it.isISOControl() })
            fun endpoint(key: String): String {
                val text = string(key)
                require(text.length <= 2_048 && text.none { it.isWhitespace() || it.isISOControl() || it == '\\' })
                val uri = java.net.URI(text)
                require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
                val url = requireNotNull(text.toHttpUrlOrNull())
                require(url.username.isEmpty() && url.password.isEmpty())
                require(url.scheme == "https" || lanAllowed && isLanHost(url.host))
                require(!isLanHost(url.host) || lanAllowed)
                return url.newBuilder().apply {
                    if (!url.encodedPath.endsWith('/')) addPathSegment("")
                }.build().toString()
            }
            return ConnectionConfig(
                version = 1,
                instanceLabel = label,
                apiBaseUrl = endpoint("apiBaseUrl"),
                pluginsCatalogUrl = endpoint("pluginsCatalogUrl"),
                lanAllowed = lanAllowed,
                boundInstanceId = optionalString("boundInstanceId", 128),
                relocationPublicKey = optionalString("relocationPublicKey", 512),
            )
        }

        private fun decodeDeepLink(raw: String): ConnectionConfig {
            require(raw.none { it.isWhitespace() || it.isISOControl() || it == '\\' })
            val uri = java.net.URI(raw)
            require(uri.scheme.equals("oriva", ignoreCase = true) && uri.host.equals("connect", ignoreCase = true))
            require(uri.rawUserInfo == null && uri.rawFragment == null && (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/"))
            val query = requireNotNull(uri.rawQuery?.takeIf { it.isNotBlank() })
            val params = mutableMapOf<String, String>()
            for (pair in query.split('&')) {
                require(pair.isNotEmpty())
                val eq = pair.indexOf('=')
                require(eq > 0)
                val key = java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val value = java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                require(key in setOf("url", "u", "name", "n"))
                val existing = params.putIfAbsent(key, value)
                require(existing == null || existing == value)
            }
            val urlAlias = params["url"]
            val uAlias = params["u"]
            require(urlAlias == null || uAlias == null || urlAlias == uAlias)
            val targetUrl = (urlAlias ?: uAlias)?.trim().orEmpty()
            require(targetUrl.isNotEmpty() && !targetUrl.startsWith("oriva://", ignoreCase = true))

            val nameAlias = params["name"]
            val nAlias = params["n"]
            require(nameAlias == null || nAlias == null || nameAlias == nAlias)
            val rawName = (nameAlias ?: nAlias)?.trim()
            val label = if (rawName.isNullOrEmpty()) {
                DEFAULT_INSTANCE_LABEL
            } else {
                require(rawName.length in 1..80 && rawName.none { it.isISOControl() })
                rawName
            }
            return fromEndpoint(targetUrl, label)
        }

        private fun fromEndpoint(rawEndpoint: String, label: String): ConnectionConfig {
            val trimmed = rawEndpoint.trim()
            require(trimmed.length in 1..2_048 && trimmed.none { it.isWhitespace() || it.isISOControl() || it == '\\' || it == '@' || it == '?' || it == '#' })
            val schemeSplit = trimmed.indexOf("://")
            val candidate = if (schemeSplit >= 0) {
                val scheme = trimmed.substring(0, schemeSplit).lowercase(java.util.Locale.ROOT)
                require(scheme == "http" || scheme == "https")
                "$scheme://${trimmed.substring(schemeSplit + 3)}"
            } else {
                val probe = requireNotNull("http://$trimmed".toHttpUrlOrNull())
                val scheme = if (isLanHost(probe.host)) "http" else "https"
                "$scheme://$trimmed"
            }
            val uri = java.net.URI(candidate)
            require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
            val url = requireNotNull(candidate.toHttpUrlOrNull())
            require(url.username.isEmpty() && url.password.isEmpty())
            val lan = isLanHost(url.host)
            require(url.scheme == "https" || lan)
            val cleanPath = url.encodedPath.trimEnd('/')
            val apiPath = if (cleanPath.endsWith("/api/v1")) "$cleanPath/" else "$cleanPath/api/v1/"
            val apiBaseUrl = url.newBuilder().encodedPath(apiPath).build().toString()
            val pluginsCatalogUrl = apiBaseUrl + "plugins/catalog/"
            return ConnectionConfig(1, label, apiBaseUrl, pluginsCatalogUrl, lan).validated()
        }
    }
}

/** Never resolve arbitrary hostnames during document parsing. DNS is checked again by LAN transport. */
internal fun isLanHost(host: String): Boolean {
    if (host.contains(':') || host.matches(Regex("[0-9.]+"))) return try {
        isLanAddress(InetAddress.getByName(host))
    } catch (_: Exception) { false }
    if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan") || !host.contains('.')) return true
    return false
}

internal fun isLanAddress(address: InetAddress): Boolean =
    address.isSiteLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
        (address.address.size == 16 && address.address[0].toInt() and 0xfe == 0xfc)
