package com.oriva.feature.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.oriva.plugin.CustomPluginSource
import com.oriva.plugin.InstalledPluginRecord
import com.oriva.plugin.PluginCapability
import com.oriva.plugin.PluginContribution
import com.oriva.plugin.PluginMetadataValidator
import com.oriva.plugin.PluginPlatformSnapshot
import com.oriva.plugin.PluginSlots
import com.oriva.plugin.PluginSourceType
import com.oriva.plugin.PluginTrustAnchors
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale

/** Human labels only; enum/IDs passed into the runtime stay untouched. */
internal fun pluginCapabilityLabel(capability: PluginCapability): String = when (capability) {
    PluginCapability.OVERLAY -> "覆盖层"
    PluginCapability.HOME -> "回桌面"
    PluginCapability.HAPTIC -> "震动"
    PluginCapability.FEEDBACK -> "反馈"
    PluginCapability.USAGE_STATS -> "使用情况访问"
    PluginCapability.ACCESSIBILITY -> "无障碍"
    PluginCapability.DND -> "勿扰"
    PluginCapability.NOTIFICATIONS -> "通知"
    PluginCapability.LOCATION -> "定位"
    PluginCapability.QUERY_TODAY -> "今日查询"
    PluginCapability.QUERY_PLAN -> "计划查询"
    PluginCapability.QUERY_REPORT -> "执行报告查询"
    PluginCapability.STORAGE -> "插件存储"
}

internal fun pluginSlotLabel(slot: String): String = when (slot) {
    PluginSlots.PLAN_DETAIL_PROTECTION -> "计划详情"
    PluginSlots.PLAN_EDIT_CONFIGURATION -> "计划编辑"
    PluginSlots.TODAY_SECTION -> "今日页"
    PluginSlots.NAV_EXTENSION -> "扩展页"
    PluginSlots.ASSISTANT_TOOL -> "知序助理"
    else -> "其他界面位置"
}

internal fun formatPluginPlacementSummary(contributions: List<PluginContribution>): String {
    val slots = contributions.map { pluginSlotLabel(it.slot) }.distinct()
    return if (slots.isEmpty()) "生效于扩展后台能力" else "显示于：${slots.joinToString(" · ")}"
}

internal fun pluginSourceBadgeLabel(sourceId: String, sourceType: PluginSourceType): String = when {
    sourceType == PluginSourceType.OFFICIAL -> "官方精选"
    sourceId in PluginTrustAnchors.fingerprintsBySource -> "开源社区"
    else -> "第三方扩展"
}

internal fun formatPermissionConfirmCopy(pluginName: String, capabilities: Set<PluginCapability>): String =
    if (capabilities.isEmpty()) {
        "安装并启用「$pluginName」？该扩展无需额外系统权限。"
    } else {
        val summary = capabilities.joinToString("、", transform = ::pluginCapabilityLabel)
        "安装并启用「$pluginName」？它将使用：$summary。"
    }

internal fun devicePlatformLabel(platform: String?): String = when (platform?.lowercase(Locale.ROOT)) {
    "android" -> "Android"
    "web" -> "网页端"
    "windows" -> "Windows"
    "ios" -> "iOS"
    "macos", "mac" -> "macOS"
    "linux" -> "Linux"
    else -> platform?.takeIf { it.isNotBlank() } ?: "未知平台"
}

internal data class PluginMetadataPresentation(
    val author: String? = null,
    val license: String? = null,
    val homepageUrl: String? = null,
    val repositoryUrl: String? = null,
) {
    val hasAny: Boolean get() = author != null || license != null || homepageUrl != null || repositoryUrl != null
}

internal fun formatPluginMetadata(
    author: String?,
    license: String?,
    homepage: String?,
    repository: String?,
): PluginMetadataPresentation = PluginMetadataPresentation(
    author = PluginMetadataValidator.sanitizeOptionalText(author),
    license = PluginMetadataValidator.sanitizeOptionalText(license),
    homepageUrl = PluginMetadataValidator.safeHttpUrlOrNull(homepage),
    repositoryUrl = PluginMetadataValidator.safeHttpUrlOrNull(repository),
)

internal fun formatPluginInstallError(message: String): String = when {
    message.startsWith("No trust anchors registered for source ") ->
        "该扩展来源未配置签名认证，系统不会跳过签名校验，已拒绝安装。"
    message.startsWith("Plugin signature is not trusted") ->
        "扩展包签名校验未通过，已拒绝安装。"
    message.contains("checksum mismatch", ignoreCase = true) ->
        "扩展包完整性校验未通过，请重试。"
    else -> message
}

internal fun customSourceTrustLabel(source: CustomPluginSource): String =
    if (source.trustedFingerprints.isEmpty()) {
        "未配置指纹（仅可浏览目录，不可安装）"
    } else {
        "已配置 ${source.trustedFingerprints.size} 个签名指纹"
    }

internal fun pluginCapabilityExplanation(capability: PluginCapability): String = when (capability) {
    PluginCapability.OVERLAY -> "在专注期间展示悬浮提醒或辅助界面"
    PluginCapability.HOME -> "必要时协助返回桌面"
    PluginCapability.HAPTIC -> "在开始或结束时提供轻触震动反馈"
    PluginCapability.FEEDBACK -> "在界面中展示操作结果提示"
    PluginCapability.USAGE_STATS -> "查看当前前台应用，用于辅助专注记录"
    PluginCapability.ACCESSIBILITY -> "获取精确的前台应用切换状态"
    PluginCapability.DND -> "执行期间协助开启系统勿扰模式"
    PluginCapability.NOTIFICATIONS -> "发送与计划相关的提醒通知"
    PluginCapability.LOCATION -> "获取所在位置信息用于场景判断"
    PluginCapability.QUERY_TODAY -> "读取今日安排列表以提供当日建议"
    PluginCapability.QUERY_PLAN -> "读取计划配置信息以提供规划建议"
    PluginCapability.QUERY_REPORT -> "读取历史执行统计以生成复盘建议"
    PluginCapability.STORAGE -> "在独立隔离空间内保存并跨端同步此扩展的数据"
}

internal fun formatPluginOverviewSummary(snapshot: PluginPlatformSnapshot): String {
    if (!snapshot.globalEnabled) {
        return if (snapshot.installed.isEmpty()) "扩展总开关已关闭"
        else "已暂停扩展 · 共安装 ${snapshot.installed.size} 个"
    }
    if (snapshot.installed.isEmpty()) return "暂未安装扩展"
    val activeCount = snapshot.installed.count {
        val blockedBySafe = snapshot.safeMode &&
            it.manifest.sourceType == PluginSourceType.THIRD_PARTY &&
            it.manifest.sourceId !in PluginTrustAnchors.fingerprintsBySource
        it.enabled && !blockedBySafe
    }
    return if (activeCount > 0) "已启用 $activeCount 个扩展"
    else "已安装 ${snapshot.installed.size} 个扩展 · 暂未启用"
}

internal fun formatPluginNetworkError(error: Throwable?): String {
    val msg = error?.message.orEmpty()
    return when {
        error is UnknownHostException || error is ConnectException ->
            "暂时连不上扩展商店，请检查网络连接或后端地址"
        error is SocketTimeoutException ->
            "连接扩展商店超时，请稍后重试"
        msg.contains("未允许此内网连接") ->
            "当前后端配置未允许访问该内网扩展源"
        msg.contains("HTTP 404") ->
            "当前后端暂未提供扩展目录接口"
        msg.contains("HTTP ") ->
            "扩展商店服务暂时不可用，请稍后重试"
        error is IOException ->
            "网络读取失败，请检查网络或后端连接"
        msg.contains("来源") || msg.contains("指纹") || msg.contains("签名") ->
            msg
        else -> "暂时无法获取扩展列表，请稍后重试"
    }
}

internal fun safeOpenExternalUrl(context: Context, url: String): Boolean {
    val safe = PluginMetadataValidator.safeHttpUrlOrNull(url) ?: return false
    return runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(safe)))
        true
    }.getOrDefault(false)
}

internal enum class PluginCatalogUpdateKind {
    NEW_VERSION,
    CAPABILITY_EXPANSION,
}

internal data class PluginCatalogUpdateMatch<T>(
    val entry: T,
    val kind: PluginCatalogUpdateKind,
    val version: String,
    val sha256: String,
    val addedCapabilities: Set<PluginCapability>,
)

private data class ParsedPluginVersion(
    val segments: List<String>,
    val preRelease: String?,
)

private fun stripOptionalVersionPrefix(raw: String): String {
    val trimmed = raw.trim()
    return if (trimmed.startsWith("v", ignoreCase = true) && trimmed.getOrNull(1)?.isDigit() == true) {
        trimmed.substring(1)
    } else {
        trimmed
    }
}

private fun parseDottedPluginVersion(raw: String): ParsedPluginVersion? {
    val noPrefix = stripOptionalVersionPrefix(raw)
    if (noPrefix.isEmpty()) return null
    val withoutBuild = noPrefix.substringBefore('+')
    val dashIndex = withoutBuild.indexOf('-')
    val core = if (dashIndex >= 0) withoutBuild.substring(0, dashIndex) else withoutBuild
    val preRelease = if (dashIndex >= 0) {
        val rawPre = withoutBuild.substring(dashIndex + 1)
        if (rawPre.isEmpty()) return null
        rawPre
    } else {
        null
    }
    val parts = core.split('.')
    if (parts.isEmpty() || parts.any { it.isEmpty() || !it.all(Char::isDigit) }) return null
    return ParsedPluginVersion(parts, preRelease)
}

private fun compareNumericStrings(left: String, right: String): Int {
    val l = left.trimStart('0').ifEmpty { "0" }
    val r = right.trimStart('0').ifEmpty { "0" }
    if (l.length != r.length) return l.length.compareTo(r.length)
    return l.compareTo(r)
}

private fun compareNaturalStrings(left: String, right: String): Int {
    var i = 0
    var j = 0
    while (i < left.length && j < right.length) {
        val leftDigit = left[i].isDigit()
        val rightDigit = right[j].isDigit()
        if (leftDigit && rightDigit) {
            val lEnd = (i until left.length).firstOrNull { !left[it].isDigit() } ?: left.length
            val rEnd = (j until right.length).firstOrNull { !right[it].isDigit() } ?: right.length
            val cmp = compareNumericStrings(left.substring(i, lEnd), right.substring(j, rEnd))
            if (cmp != 0) return cmp
            i = lEnd
            j = rEnd
        } else {
            val lEnd = if (leftDigit) i + 1 else (i until left.length).firstOrNull { left[it].isDigit() } ?: left.length
            val rEnd = if (rightDigit) j + 1 else (j until right.length).firstOrNull { right[it].isDigit() } ?: right.length
            val cmp = left.substring(i, lEnd).compareTo(right.substring(j, rEnd), ignoreCase = true)
            if (cmp != 0) return cmp
            i = lEnd
            j = rEnd
        }
    }
    return left.length.compareTo(right.length)
}

private fun comparePreRelease(left: String, right: String): Int {
    val lParts = left.split('.')
    val rParts = right.split('.')
    val count = minOf(lParts.size, rParts.size)
    for (idx in 0 until count) {
        val l = lParts[idx]
        val r = rParts[idx]
        val lNum = l.isNotEmpty() && l.all(Char::isDigit)
        val rNum = r.isNotEmpty() && r.all(Char::isDigit)
        val cmp = when {
            lNum && rNum -> compareNumericStrings(l, r)
            lNum != rNum -> if (lNum) -1 else 1
            else -> compareNaturalStrings(l, r)
        }
        if (cmp != 0) return cmp
    }
    return lParts.size.compareTo(rParts.size)
}

internal fun comparePluginVersions(left: String, right: String): Int {
    val parsedLeft = parseDottedPluginVersion(left)
    val parsedRight = parseDottedPluginVersion(right)
    if (parsedLeft == null || parsedRight == null) {
        return compareNaturalStrings(left.trim(), right.trim())
    }
    val maxSegments = maxOf(parsedLeft.segments.size, parsedRight.segments.size)
    for (idx in 0 until maxSegments) {
        val cmp = compareNumericStrings(
            parsedLeft.segments.getOrElse(idx) { "0" },
            parsedRight.segments.getOrElse(idx) { "0" },
        )
        if (cmp != 0) return cmp
    }
    return when {
        parsedLeft.preRelease == null && parsedRight.preRelease == null -> 0
        parsedLeft.preRelease == null -> 1
        parsedRight.preRelease == null -> -1
        else -> comparePreRelease(parsedLeft.preRelease, parsedRight.preRelease)
    }
}

internal fun resolveInstalledPluginUpdate(
    record: InstalledPluginRecord,
    entries: List<StoreCatalogEntry>,
): PluginCatalogUpdateMatch<StoreCatalogEntry>? {
    val sameSource = entries.filter {
        it.item.id == record.manifest.id && it.document.sourceId == record.manifest.sourceId
    }
    val newVersionCandidate = sameSource
        .filter { comparePluginVersions(it.item.version, record.manifest.version) > 0 }
        .maxWithOrNull { a, b -> comparePluginVersions(a.item.version, b.item.version) }
    if (newVersionCandidate != null) {
        val addedCapabilities = newVersionCandidate.item.requiredCapabilities - record.manifest.requiredCapabilities
        return PluginCatalogUpdateMatch(
            entry = newVersionCandidate,
            kind = PluginCatalogUpdateKind.NEW_VERSION,
            version = newVersionCandidate.item.version,
            sha256 = newVersionCandidate.item.sha256,
            addedCapabilities = addedCapabilities,
        )
    }
    val expansionCandidate = sameSource.firstOrNull { candidate ->
        candidate.item.version == record.manifest.version &&
            candidate.item.sha256.isNotBlank() &&
            !candidate.item.sha256.equals(record.sha256, ignoreCase = true) &&
            candidate.item.requiredCapabilities.any { it !in record.manifest.requiredCapabilities }
    } ?: return null
    val addedCapabilities = expansionCandidate.item.requiredCapabilities - record.manifest.requiredCapabilities
    return PluginCatalogUpdateMatch(
        entry = expansionCandidate,
        kind = PluginCatalogUpdateKind.CAPABILITY_EXPANSION,
        version = expansionCandidate.item.version,
        sha256 = expansionCandidate.item.sha256,
        addedCapabilities = addedCapabilities,
    )
}

internal fun formatPluginUpdateConfirmCopy(
    name: String,
    currentVersion: String,
    targetVersion: String,
    addedCapabilities: Set<PluginCapability>,
): String {
    val vCurrent = "v${stripOptionalVersionPrefix(currentVersion)}"
    val vTarget = "v${stripOptionalVersionPrefix(targetVersion)}"
    val lead = if (targetVersion != currentVersion) {
        "将「$name」从 $vCurrent 更新至 $vTarget，并保留现有配置与开关状态。"
    } else {
        "更新「$name」（$vTarget），并保留现有配置与开关状态。"
    }
    val capabilityClause = if (addedCapabilities.isEmpty()) {
        "无需新增额外系统权限。"
    } else {
        val summary = addedCapabilities.joinToString("、", transform = ::pluginCapabilityLabel)
        "新版新增权限：$summary。"
    }
    return lead + capabilityClause
}
