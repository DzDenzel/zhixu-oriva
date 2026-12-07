package com.oriva.app.api

import java.net.IDN
import java.net.URLEncoder
import java.util.Locale
import java.util.TimeZone

/**
 * Pure literal allowlist validator and template renderer for the deployment & relocation wizard (§4.2).
 * Performs zero DNS lookups, zero outbound network I/O, and zero disk I/O.
 */
object DeploymentWizardValidator {

    enum class Topology {
        LAN_HTTP,
        PUBLIC_CADDY_HTTPS,
        EXTERNAL_REVERSE_PROXY,
    }

    data class WizardInput(
        val topology: Topology,
        val domain: String? = null,
        val lanHost: String? = null,
        val port: Int = 8080,
        val externalHttpsPort: Int? = 443,
        val projectName: String = "oriva",
        val timezone: String = "Asia/Shanghai",
        val mavenMirrorUrl: String? = null,
    )

    data class RenderedWizardOutput(
        val canonicalOrigin: String,
        val connectUri: String,
        val envSnippet: String,
        val caddyfileSnippet: String?,
        val nginxSseSnippet: String?,
        val posixCommand: String,
        val powershellCommand: String,
    )

    private val RESERVED_TLDS = setOf("local", "lan", "localhost", "internal", "invalid", "test")
    private val BANNED_LAN_HOSTNAMES = setOf(
        "localhost", "ip6-localhost", "broadcasthost", "backend", "mysql", "redis", "caddy"
    )
    private val DOMAIN_LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
    private val DOMAIN_TLD_REGEX = Regex("^[a-z]{2,63}$")
    private val LAN_HOSTNAME_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.(?:local|lan))?$")
    private val PROJECT_NAME_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,39}$")
    private val TIMEZONE_REGEX = Regex(
        "^(?:UTC|GMT|Etc/UTC|[A-Z][A-Za-z0-9_+-]{1,31}/[A-Z][A-Za-z0-9_+-]{1,31}(?:/[A-Z][A-Za-z0-9_+-]{1,31})?)$"
    )
    private val MIRROR_HOST_REGEX = Regex("^(?=.{4,120}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$")
    private val MIRROR_PATH_REGEX = Regex("^/[A-Za-z0-9._/-]{1,140}$")
    private val AVAILABLE_TIMEZONES: Set<String> by lazy { TimeZone.getAvailableIDs().toSet() }

    private val BANNED_PORTS = setOf(
        2049, 2375, 2376, 3306, 33060, 4045, 5060, 5061, 5432, 6379, 6566, 6697, 9000, 10080
    )

    fun parseAsciiPort(raw: String): Int {
        requireNoControlOrBidiChars(raw)
        val trimmed = raw.trim()
        require(trimmed.matches(Regex("^(?:443|[1-9][0-9]{3,4})$"))) { "端口必须为纯 ASCII 十进制数字" }
        return trimmed.toInt()
    }

    fun validateAndRender(input: WizardInput): RenderedWizardOutput {
        requireNoControlOrBidiChars(input.domain)
        requireNoControlOrBidiChars(input.lanHost)
        requireNoControlOrBidiChars(input.projectName)
        requireNoControlOrBidiChars(input.timezone)
        requireNoControlOrBidiChars(input.mavenMirrorUrl)

        var normalizedDomain: String? = null
        var normalizedLanHost: String? = null
        var lanUrlHost: String? = null

        if (input.topology == Topology.LAN_HTTP) {
            require(input.domain.isNullOrBlank()) { "局域网模式不允许填写公网域名" }
            val parsedLan = parseLanHost(input.lanHost)
            normalizedLanHost = parsedLan.first
            lanUrlHost = parsedLan.second
        } else {
            require(input.lanHost.isNullOrBlank()) { "公网/反代模式不允许填写局域网主机" }
            normalizedDomain = parsePublicDomain(input.domain)
        }

        require(isSafeNonPrivilegedPort(input.port)) { "监听端口不在安全非特权端口范围内" }
        val resolvedExternalPort = if (input.topology == Topology.EXTERNAL_REVERSE_PROXY) {
            val ep = input.externalHttpsPort ?: 443
            require(ep == 443 || isSafeNonPrivilegedPort(ep)) { "外部 HTTPS 端口不合法" }
            ep
        } else {
            443
        }

        val resolvedProject = input.projectName.trim().ifEmpty { "oriva" }
        require(PROJECT_NAME_REGEX.matches(resolvedProject)) { "项目名称格式不合法" }

        val resolvedTz = input.timezone.trim().ifEmpty { "Asia/Shanghai" }
        require(TIMEZONE_REGEX.matches(resolvedTz) && resolvedTz in AVAILABLE_TIMEZONES) { "时区标识无效" }

        val resolvedMirror = parseMavenMirrorUrl(input.mavenMirrorUrl)

        val canonicalOrigin = when (input.topology) {
            Topology.LAN_HTTP -> "http://${lanUrlHost}:${input.port}"
            Topology.PUBLIC_CADDY_HTTPS -> "https://$normalizedDomain"
            Topology.EXTERNAL_REVERSE_PROXY -> if (resolvedExternalPort != 443) {
                "https://$normalizedDomain:$resolvedExternalPort"
            } else {
                "https://$normalizedDomain"
            }
        }
        val connectUri = "oriva://connect?url=" + URLEncoder.encode(canonicalOrigin, "UTF-8")

        val envSnippet = buildString {
            append("COMPOSE_PROJECT_NAME=").append(resolvedProject).append('\n')
            append("TZ=").append(resolvedTz).append('\n')
            append("ORIVA_DEPLOYMENT_ENABLED=true\n")
            append("ORIVA_PORT=").append(input.port).append('\n')
            when (input.topology) {
                Topology.PUBLIC_CADDY_HTTPS -> append("ORIVA_DOMAIN=").append(normalizedDomain).append('\n')
                Topology.EXTERNAL_REVERSE_PROXY -> append("ORIVA_EXTERNAL_ORIGIN=").append(canonicalOrigin).append('\n')
                Topology.LAN_HTTP -> append("ORIVA_LAN_HOST=").append(normalizedLanHost).append('\n')
            }
            if (resolvedMirror != null) {
                append("ORIVA_MAVEN_MIRROR=").append(resolvedMirror).append('\n')
            }
        }

        val caddyfile = if (input.topology == Topology.PUBLIC_CADDY_HTTPS) {
            """
            |$normalizedDomain {
            |    reverse_proxy backend:8080 {
            |        flush_interval -1
            |    }
            |    header {
            |        X-Content-Type-Options nosniff
            |        Referrer-Policy no-referrer
            |    }
            |    log {
            |        output discard
            |        format filter {
            |            wrap json
            |            fields {
            |                request>uri query {
            |                    delete *
            |                }
            |                request>headers>Authorization delete
            |            }
            |        }
            |    }
            |}
            |""".trimMargin()
        } else null

        val nginx = if (input.topology == Topology.EXTERNAL_REVERSE_PROXY) {
            """
            |log_format oriva_sanitized '${'$'}remote_addr - [${'$'}time_local] "${'$'}request_method ${'$'}uri ${'$'}server_protocol" ${'$'}status ${'$'}body_bytes_sent';
            |
            |server {
            |    listen $resolvedExternalPort ssl http2;
            |    server_name $normalizedDomain;
            |    access_log /var/log/nginx/oriva_access.log oriva_sanitized;
            |
            |    location /api/v1/events {
            |        proxy_pass http://127.0.0.1:${input.port};
            |        proxy_http_version 1.1;
            |        proxy_set_header Connection '';
            |        proxy_set_header Host ${'$'}host;
            |        proxy_set_header X-Forwarded-For ${'$'}proxy_add_x_forwarded_for;
            |        proxy_set_header X-Forwarded-Proto ${'$'}scheme;
            |        proxy_buffering off;
            |        proxy_cache off;
            |        chunked_transfer_encoding on;
            |        proxy_read_timeout 1900s;
            |    }
            |
            |    location / {
            |        proxy_pass http://127.0.0.1:${input.port};
            |        proxy_set_header Host ${'$'}host;
            |        proxy_set_header X-Forwarded-For ${'$'}proxy_add_x_forwarded_for;
            |        proxy_set_header X-Forwarded-Proto ${'$'}scheme;
            |    }
            |}
            |""".trimMargin()
        } else null

        val posixCommand = buildString {
            append("sh deploy/install.sh")
            append(" --topology ").append(input.topology.name)
            append(" --project ").append(resolvedProject)
            append(" --tz ").append(resolvedTz)
            append(" --port ").append(input.port)
            if (input.topology == Topology.LAN_HTTP) {
                append(" --lan-host '").append(normalizedLanHost).append('\'')
            } else {
                append(" --domain ").append(normalizedDomain)
            }
            if (resolvedMirror != null) {
                append(" --maven-mirror '").append(resolvedMirror).append('\'')
            }
        }

        val powershellCommand = buildString {
            append("powershell -ExecutionPolicy Bypass -File .\\deploy\\install.ps1")
            append(" -Topology ").append(input.topology.name)
            append(" -ProjectName ").append(resolvedProject)
            append(" -Timezone ").append(resolvedTz)
            append(" -Port ").append(input.port)
            if (input.topology == Topology.LAN_HTTP) {
                append(" -LanHost '").append(normalizedLanHost).append('\'')
            } else {
                append(" -Domain ").append(normalizedDomain)
            }
            if (resolvedMirror != null) {
                append(" -MavenMirrorUrl '").append(resolvedMirror).append('\'')
            }
        }

        return RenderedWizardOutput(
            canonicalOrigin = canonicalOrigin,
            connectUri = connectUri,
            envSnippet = envSnippet,
            caddyfileSnippet = caddyfile,
            nginxSseSnippet = nginx,
            posixCommand = posixCommand,
            powershellCommand = powershellCommand,
        )
    }

    fun requireNoControlOrBidiChars(raw: String?) {
        if (raw == null) return
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            val type = Character.getType(cp)
            if (cp <= 0x1F || cp == 0x7F ||
                type == Character.CONTROL.toInt() ||
                type == Character.FORMAT.toInt() ||
                type == Character.LINE_SEPARATOR.toInt() ||
                type == Character.PARAGRAPH_SEPARATOR.toInt() ||
                cp in 0x202A..0x202E ||
                cp in 0x2066..0x2069
            ) {
                throw IllegalArgumentException("输入包含非法控制字符")
            }
            i += Character.charCount(cp)
        }
    }

    fun parsePublicDomain(raw: String?): String {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("公网域名不能为空")
        require(!trimmed.endsWith('.') && !trimmed.startsWith('.') && !trimmed.contains("..")) { "公网域名格式无效" }
        require(trimmed.none { it.isWhitespace() || it in setOf('/', ':', '?', '#', '@', '*') }) { "公网域名格式无效" }
        val ascii = IDN.toASCII(trimmed, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
        require(ascii.length in 4..253 && !ascii.endsWith('.')) { "公网域名长度或结构无效" }
        val labels = ascii.split('.')
        require(labels.size >= 2) { "公网域名至少包含两级标签" }
        for (label in labels) {
            require(DOMAIN_LABEL_REGEX.matches(label)) { "域名标签格式无效" }
            if (label.length >= 4 && label[2] == '-' && label[3] == '-') {
                require(label.startsWith("xn--")) { "域名标签含非法连字符" }
            }
        }
        val tld = labels.last()
        require(DOMAIN_TLD_REGEX.matches(tld) && tld !in RESERVED_TLDS) { "不允许使用保留顶级域名" }
        return ascii
    }

    fun isSafeNonPrivilegedPort(port: Int): Boolean {
        if (port !in 1024..65535) return false
        if (port in 6000..6063 || port in 6665..6669) return false
        return port !in BANNED_PORTS
    }

    fun parseMavenMirrorUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        require(trimmed.length <= 240 && trimmed.startsWith("https://")) { "Maven 镜像地址必须使用 https://" }
        require(trimmed.none { c ->
            c.code <= 0x20 || c.code >= 0x7F || c in setOf('?', '#', ';', '@', '<', '>', '&', '"', '\'', '$', '`', '\\')
        }) { "Maven 镜像地址包含非法字符" }
        val rest = trimmed.removePrefix("https://")
        val slash = rest.indexOf('/')
        require(slash > 0) { "Maven 镜像地址必须包含明确路径" }
        val authority = rest.substring(0, slash)
        val path = rest.substring(slash)
        require(!authority.contains('[') && !authority.contains(']')) { "Maven 镜像地址不支持方括号主机" }
        val colon = authority.indexOf(':')
        val host = if (colon >= 0) {
            require(authority.indexOf(':', colon + 1) < 0) { "Maven 镜像端口格式无效" }
            val portStr = authority.substring(colon + 1)
            require(portStr.matches(Regex("^(?:443|[1-9][0-9]{3,4})$"))) { "Maven 镜像端口不合法" }
            val port = portStr.toInt()
            require(port == 443 || isSafeNonPrivilegedPort(port)) { "Maven 镜像端口不在安全范围内" }
            authority.substring(0, colon)
        } else {
            authority
        }
        val lowerHost = host.lowercase(Locale.ROOT)
        require(MIRROR_HOST_REGEX.matches(lowerHost)) { "Maven 镜像主机必须是合法公网域名" }
        val tld = lowerHost.substringAfterLast('.')
        require(tld !in RESERVED_TLDS) { "Maven 镜像不允许使用保留域名后缀" }
        require(MIRROR_PATH_REGEX.matches(path) && !path.contains("//")) { "Maven 镜像路径不合法" }
        val segments = path.substring(1).split('/')
        require(segments.isNotEmpty()) { "Maven 镜像路径不能为空" }
        for (i in segments.indices) {
            val seg = segments[i]
            require(seg != "." && seg != ".." && !(seg.isEmpty() && i < segments.size - 1)) { "Maven 镜像路径禁止包含相对段" }
        }
        val portSuffix = if (colon >= 0) ":" + authority.substring(colon + 1) else ""
        return "https://$lowerHost$portSuffix$path"
    }

    private fun parseLanHost(raw: String?): Pair<String, String> {
        val trimmed = raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("局域网主机地址不能为空")
        if (trimmed.startsWith("[") || trimmed.contains(':')) {
            val inner = if (trimmed.startsWith("[")) {
                require(trimmed.endsWith("]") && trimmed.indexOf('[', 1) < 0 && trimmed.indexOf(']') == trimmed.length - 1) {
                    "IPv6 地址方括号格式无效"
                }
                trimmed.substring(1, trimmed.length - 1)
            } else {
                trimmed
            }
            require(inner.length in 4..39 && inner.matches(Regex("^[0-9a-f:]+$"))) { "IPv6 字面量格式无效" }
            val bytes = parseIpv6Literal128(inner)
            require(bytes != null && (bytes[0].toInt() and 0xFE) == 0xFC) { "仅允许 RFC4193 私有 ULA IPv6 地址 (fc00::/7)" }
            val canonical = formatIpv6Rfc5952(bytes)
            return canonical to "[$canonical]"
        }
        val octets = trimmed.split('.')
        if (octets.size == 4 && octets.all { seg -> seg.isNotEmpty() && seg.all { it in '0'..'9' } }) {
            val nums = IntArray(4) { i ->
                val seg = octets[i]
                require(seg.matches(Regex("^(?:0|[1-9][0-9]{0,2})$"))) { "IPv4 地址不允许前导零" }
                val v = seg.toInt()
                require(v in 0..255) { "IPv4 地址段越界" }
                v
            }
            val isRfc1918 = nums[0] == 10 ||
                (nums[0] == 172 && nums[1] in 16..31) ||
                (nums[0] == 192 && nums[1] == 168)
            require(isRfc1918 && nums[3] != 0 && nums[3] != 255) { "仅允许 RFC1918 私网主机 IPv4 地址" }
            val canonical = "${nums[0]}.${nums[1]}.${nums[2]}.${nums[3]}"
            return canonical to canonical
        }
        require(trimmed.length in 2..63 && LAN_HOSTNAME_REGEX.matches(trimmed) && trimmed !in BANNED_LAN_HOSTNAMES) {
            "局域网主机名无效"
        }
        return trimmed to trimmed
    }

    private fun parseIpv6Literal128(s: String): ByteArray? {
        if (":::" in s) return null
        val dbl = s.indexOf("::")
        if (dbl >= 0 && s.indexOf("::", dbl + 2) >= 0) return null
        val hextets = IntArray(8)
        if (dbl >= 0) {
            val left = s.substring(0, dbl)
            val right = s.substring(dbl + 2)
            val leftParts = if (left.isEmpty()) emptyList() else left.split(':')
            val rightParts = if (right.isEmpty()) emptyList() else right.split(':')
            if (leftParts.size + rightParts.size >= 8) return null
            for (i in leftParts.indices) {
                val v = parseHextet(leftParts[i]) ?: return null
                hextets[i] = v
            }
            val rightStart = 8 - rightParts.size
            for (i in rightParts.indices) {
                val v = parseHextet(rightParts[i]) ?: return null
                hextets[rightStart + i] = v
            }
        } else {
            val parts = s.split(':')
            if (parts.size != 8) return null
            for (i in 0 until 8) {
                hextets[i] = parseHextet(parts[i]) ?: return null
            }
        }
        val bytes = ByteArray(16)
        for (i in 0 until 8) {
            bytes[2 * i] = (hextets[i] ushr 8).toByte()
            bytes[2 * i + 1] = (hextets[i] and 0xFF).toByte()
        }
        return bytes
    }

    private fun parseHextet(part: String): Int? =
        if (part.isEmpty() || part.length > 4) null else part.toIntOrNull(16)

    private fun formatIpv6Rfc5952(addr: ByteArray): String {
        val hextets = IntArray(8) { i ->
            ((addr[2 * i].toInt() and 0xFF) shl 8) or (addr[2 * i + 1].toInt() and 0xFF)
        }
        var bestStart = -1
        var bestLen = 0
        var curStart = -1
        var curLen = 0
        for (i in 0 until 8) {
            if (hextets[i] == 0) {
                if (curStart < 0) {
                    curStart = i
                    curLen = 1
                } else {
                    curLen++
                }
                if (curLen > bestLen) {
                    bestStart = curStart
                    bestLen = curLen
                }
            } else {
                curStart = -1
                curLen = 0
            }
        }
        if (bestLen < 2) {
            bestStart = -1
            bestLen = 0
        }
        val sb = StringBuilder()
        var i = 0
        while (i < 8) {
            if (i == bestStart) {
                sb.append("::")
                i += bestLen
                continue
            }
            if (i > 0 && !(bestStart >= 0 && i == bestStart + bestLen)) {
                sb.append(':')
            }
            sb.append(hextets[i].toString(16))
            i++
        }
        return sb.toString()
    }
}
