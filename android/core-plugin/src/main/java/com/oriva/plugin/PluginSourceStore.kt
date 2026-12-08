package com.oriva.plugin

import android.content.Context
import com.oriva.app.api.BuiltInPluginSigners
import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class CustomPluginSource(
    val id: String,
    val name: String,
    val catalogUrl: String,
    val lanAllowed: Boolean = false,
    val trustedFingerprints: Set<String> = emptySet(),
)

/** Validates third-party source URLs, trust anchor isolation, and safe-mode download gates. */
object PluginSourcePolicy {
    val reservedSourceIds: Set<String> = Collections.unmodifiableSet(
        BuiltInPluginSigners.bySource.keys.mapTo(linkedSetOf()) { it.lowercase(Locale.ROOT) },
    )
    private val idPattern = Regex("[A-Za-z0-9._-]+")
    private val hex64Pattern = Regex("[0-9A-F]{64}")

    fun isReservedSourceId(sourceId: String): Boolean = sourceId.trim().lowercase(Locale.ROOT) in reservedSourceIds

    fun validateSourceId(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.length in 1..64 && idPattern.matches(trimmed) && trimmed != "." && trimmed != "..") {
            "来源 ID 仅支持字母、数字、点、下划线与连字符"
        }
        require(!isReservedSourceId(trimmed)) { "不得使用内置来源 ID：$trimmed" }
        return trimmed
    }

    fun deriveSourceId(catalogUrl: String, existingIds: Set<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(catalogUrl.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val base = "custom-${digest.take(8)}"
        if (base !in existingIds && !isReservedSourceId(base)) return base
        var suffix = 2
        while ("$base-$suffix" in existingIds) suffix++
        return "$base-$suffix"
    }

    fun validateCatalogUrl(
        raw: String,
        lanAllowed: Boolean,
        approvedLanOrigin: String? = null,
    ): String {
        val trimmed = raw.trim()
        require(trimmed.length in 1..2048 && trimmed.none { it.isWhitespace() || it.isISOControl() || it == '\\' }) {
            "目录地址格式无效"
        }
        val uri = runCatching { URI(trimmed) }.getOrElse { throw IllegalArgumentException("目录地址格式无效") }
        require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
            "目录地址不得包含凭据、查询参数或片段"
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        require(scheme == "https" || scheme == "http") { "目录地址仅支持 HTTPS（或同源受控内网 HTTP）" }
        val host = uri.host?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("目录地址缺少主机名")
        val lanHost = isLanHost(host)
        require(scheme == "https" || (lanAllowed && lanHost)) {
            "独立自定义第三方来源须使用 HTTPS；私有 HTTP 仅限与当前连接配置同源且已启用内网连接时可用"
        }
        require(!lanHost || lanAllowed) { "内网或本机目录须显式开启允许内网连接" }
        if (scheme == "http" && approvedLanOrigin != null) {
            require(hasSameOrigin(trimmed, approvedLanOrigin)) {
                "独立自定义第三方来源仅支持 HTTPS；私有 HTTP 仅限与当前连接配置的插件目录同源"
            }
        }
        return trimmed
    }

    fun hasSameOrigin(urlA: String, urlB: String): Boolean {
        val a = runCatching { URI(urlA.trim()) }.getOrNull() ?: return false
        val b = runCatching { URI(urlB.trim()) }.getOrNull() ?: return false
        val schemeA = a.scheme?.lowercase(Locale.ROOT) ?: return false
        val schemeB = b.scheme?.lowercase(Locale.ROOT) ?: return false
        val hostA = a.host?.lowercase(Locale.ROOT) ?: return false
        val hostB = b.host?.lowercase(Locale.ROOT) ?: return false
        val portA = effectivePort(schemeA, a.port)
        val portB = effectivePort(schemeB, b.port)
        return schemeA == schemeB && hostA == hostB && portA == portB
    }

    private fun effectivePort(scheme: String, port: Int): Int = when {
        port > 0 -> port
        scheme == "https" -> 443
        scheme == "http" -> 80
        else -> -1
    }

    fun validateCatalogForCustomSource(
        source: CustomPluginSource,
        document: PluginCatalogDocument,
    ): PluginCatalogDocument {
        require(document.sourceType == PluginSourceType.THIRD_PARTY) { "自定义来源不得声明为官方仓库" }
        require(!isReservedSourceId(document.sourceId)) {
            "自定义来源不得冒用内置来源 ID：${document.sourceId}"
        }
        if (source.trustedFingerprints.isNotEmpty()) {
            require(document.sourceId == source.id) {
                "目录来源 ID（${document.sourceId}）与已配置的来源 ID（${source.id}）不一致，无法匹配信任锚"
            }
        }
        return document
    }

    /** Enforces that an unanchored custom source stays discovery-only and cannot borrow another source's trust anchor. */
    fun validateInstallForCustomSource(
        source: CustomPluginSource,
        entry: PluginCatalogEntry,
    ) {
        require(source.trustedFingerprints.isNotEmpty()) {
            "该第三方来源尚未配置信任锚，仅支持目录发现，已禁止下载与安装"
        }
        require(entry.manifest.sourceType == PluginSourceType.THIRD_PARTY) {
            "自定义来源不得声明为官方仓库"
        }
        require(!isReservedSourceId(entry.manifest.sourceId)) {
            "自定义来源不得冒用内置来源 ID：${entry.manifest.sourceId}"
        }
        require(entry.manifest.sourceId == source.id) {
            "目录来源 ID（${entry.manifest.sourceId}）与已配置的来源 ID（${source.id}）不一致，无法匹配信任锚"
        }
    }

    fun validateResolvedDownloadUrl(catalogUrl: String, resolvedUrl: String, lanAllowed: Boolean): String {
        val safeUrl = PluginMetadataValidator.requireOptionalHttpUrl(resolvedUrl, "downloadUrl")
            ?: throw IllegalArgumentException("Invalid plugin downloadUrl")
        val targetUri = URI(safeUrl)
        val targetScheme = targetUri.scheme.lowercase(Locale.ROOT)
        val targetHost = targetUri.host
        val catalogScheme = runCatching { URI(catalogUrl).scheme?.lowercase(Locale.ROOT) }.getOrNull()
        if (catalogScheme == "https" && targetScheme != "https") {
            require(lanAllowed && isLanHost(targetHost)) { "HTTPS 目录不得降级到非 HTTPS 下载地址" }
        }
        if (targetScheme == "http") {
            require(lanAllowed && isLanHost(targetHost)) { "公网插件包下载必须使用 HTTPS" }
        }
        return safeUrl
    }

    fun normalizeFingerprint(raw: String): String {
        val compact = raw.replace(":", "").replace(" ", "").trim().uppercase(Locale.ROOT)
        require(hex64Pattern.matches(compact)) { "证书指纹须为 64 位 SHA-256 十六进制字符串" }
        return compact.chunked(2).joinToString(":")
    }

    fun parseFingerprints(raw: String): Set<String> = raw
        .split(',', ';', '\n', '\r', '\t')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map(::normalizeFingerprint)
        .toSet()

    fun validateCustomSource(source: CustomPluginSource): CustomPluginSource {
        val id = validateSourceId(source.id)
        val name = PluginMetadataValidator.sanitizeOptionalText(source.name, maxLength = 80)
            ?: throw IllegalArgumentException("来源名称不能为空")
        val url = validateCatalogUrl(source.catalogUrl, source.lanAllowed)
        val fingerprints = source.trustedFingerprints.map(::normalizeFingerprint).toSet()
        return source.copy(
            id = id,
            name = name,
            catalogUrl = url,
            trustedFingerprints = fingerprints,
        )
    }

    /** Custom sources never overwrite or weaken built-in official/third-party trust anchors. */
    fun mergeTrustAnchors(
        builtIn: Map<String, Set<String>>,
        customSources: List<CustomPluginSource>,
    ): Map<String, Set<String>> {
        val customAnchors = customSources
            .filter { !isReservedSourceId(it.id) && it.id !in builtIn.keys && it.trustedFingerprints.isNotEmpty() }
            .associate { it.id to it.trustedFingerprints }
        return customAnchors + builtIn
    }

    fun canDownloadFromSource(sourceType: PluginSourceType, safeMode: Boolean): Boolean =
        !(safeMode && sourceType != PluginSourceType.OFFICIAL)

    /** Never resolve arbitrary hostnames during validation; inspect literal/local host syntax only. */
    fun isLanHost(rawHost: String): Boolean {
        val host = rawHost.trim().removePrefix("[").removeSuffix("]").lowercase(Locale.ROOT)
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan") || (!host.contains('.') && !host.contains(':'))) {
            return true
        }
        if (host.contains(':') || host.matches(Regex("[0-9.]+"))) {
            return runCatching { isLanAddress(InetAddress.getByName(host)) }.getOrDefault(false)
        }
        return false
    }

    private fun isLanAddress(address: InetAddress): Boolean =
        address.isSiteLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            (address.address.size == 16 && address.address[0].toInt() and 0xfe == 0xfc)
}

class PluginSourceStore internal constructor(private val preferences: android.content.SharedPreferences) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE),
    )

    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun list(): List<CustomPluginSource> {
        val raw = preferences.getString(KEY_SOURCES, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<CustomPluginSource>>(raw) }
            .getOrDefault(emptyList())
            .filter { !PluginSourcePolicy.isReservedSourceId(it.id) }
    }

    @Synchronized
    fun find(id: String): CustomPluginSource? = list().firstOrNull { it.id == id }

    @Synchronized
    fun add(source: CustomPluginSource): List<CustomPluginSource> {
        val validated = PluginSourcePolicy.validateCustomSource(source)
        val current = list()
        require(current.none { it.id.equals(validated.id, ignoreCase = true) }) { "来源 ID 已存在：${validated.id}" }
        require(current.none { it.catalogUrl.equals(validated.catalogUrl, ignoreCase = true) }) { "该目录地址已存在" }
        val updated = current + validated
        val bindings = signerBindings(current)
        val id = validated.id.lowercase(Locale.ROOT)
        require(bindings[id]?.let { it == validated.trustedFingerprints } != false) {
            "此来源 ID 已绑定其他签名证书，请使用新的来源 ID"
        }
        if (validated.trustedFingerprints.isNotEmpty()) bindings[id] = validated.trustedFingerprints
        saveAll(updated, bindings)
        return updated
    }

    @Synchronized
    fun remove(id: String): List<CustomPluginSource> {
        val current = list()
        val updated = current.filterNot { it.id == id }
        saveAll(updated, signerBindings(current))
        return updated
    }

    private fun signerBindings(sources: List<CustomPluginSource>): MutableMap<String, Set<String>> {
        val raw = preferences.getString(KEY_SIGNERS, null)
        val bindings = raw?.let { json.decodeFromString<Map<String, Set<String>>>(it) }.orEmpty().toMutableMap()
        sources.filter { it.trustedFingerprints.isNotEmpty() }.forEach {
            bindings.putIfAbsent(it.id.lowercase(Locale.ROOT), it.trustedFingerprints.map(PluginSourcePolicy::normalizeFingerprint).toSet())
        }
        return bindings
    }

    private fun saveAll(sources: List<CustomPluginSource>, bindings: Map<String, Set<String>>) {
        check(preferences.edit()
            .putString(KEY_SOURCES, json.encodeToString(sources))
            .putString(KEY_SIGNERS, json.encodeToString(bindings)).commit()) { "Plugin source bindings could not be saved" }
    }

    companion object {
        private const val PREFERENCES = "oriva_plugin_sources"
        private const val KEY_SOURCES = "custom_sources_v1"
        private const val KEY_SIGNERS = "custom_source_signers_v1"
    }
}
