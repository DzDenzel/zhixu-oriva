package com.oriva.feature.settings

import com.oriva.plugin.CustomPluginSource
import com.oriva.plugin.InstalledPluginRecord
import com.oriva.plugin.PluginCapability
import com.oriva.plugin.PluginCatalogDocument
import com.oriva.plugin.PluginCatalogItem
import com.oriva.plugin.PluginContribution
import com.oriva.plugin.PluginFormField
import com.oriva.plugin.PluginInstallResult
import com.oriva.plugin.PluginManifest
import com.oriva.plugin.PluginPlatformSnapshot
import com.oriva.plugin.PluginSlots
import com.oriva.plugin.PluginSourceType
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.ConnectException
import java.net.SocketTimeoutException

class PluginPresentationTest {
    @Test fun `all runtime capabilities have readable labels without altering IDs`() {
        val ids = PluginCapability.entries.map { it.name }
        assertEquals("覆盖层", pluginCapabilityLabel(PluginCapability.OVERLAY))
        assertEquals("回桌面", pluginCapabilityLabel(PluginCapability.HOME))
        assertEquals("震动", pluginCapabilityLabel(PluginCapability.HAPTIC))
        assertEquals("反馈", pluginCapabilityLabel(PluginCapability.FEEDBACK))
        assertEquals("插件存储", pluginCapabilityLabel(PluginCapability.STORAGE))
        assertEquals(13, PluginCapability.entries.map(::pluginCapabilityLabel).distinct().size)
        assertEquals(ids, PluginCapability.entries.map { it.name })
    }
    @Test fun `known platforms use familiar names and unknown platforms retain their identity`() {
        assertEquals("Android", devicePlatformLabel("android"))
        assertEquals("网页端", devicePlatformLabel("web"))
        assertEquals("网页端", devicePlatformLabel("WEB"))
        assertEquals("iOS", devicePlatformLabel("IOS"))
        assertEquals("custom-platform", devicePlatformLabel("custom-platform"))
        assertEquals("未知平台", devicePlatformLabel(null))
    }
    @Test fun `slot descriptions keep raw identifiers available separately`() {
        assertEquals("计划详情", pluginSlotLabel(PluginSlots.PLAN_DETAIL_PROTECTION))
        assertEquals("计划编辑", pluginSlotLabel(PluginSlots.PLAN_EDIT_CONFIGURATION))
        assertEquals("今日页", pluginSlotLabel(PluginSlots.TODAY_SECTION))
        assertEquals("扩展页", pluginSlotLabel(PluginSlots.NAV_EXTENSION))
        assertEquals("知序助理", pluginSlotLabel(PluginSlots.ASSISTANT_TOOL))
        assertEquals("其他界面位置", pluginSlotLabel("future.slot"))
    }

    @Test fun `hashless permission confirmation and source badge labels stay human friendly`() {
        val noCapCopy = formatPermissionConfirmCopy("每日轻单", emptySet())
        assertTrue(noCapCopy.contains("无需额外系统权限"))
        assertFalse(noCapCopy.contains("SHA"))

        val withCapCopy = formatPermissionConfirmCopy("每日轻单", setOf(PluginCapability.STORAGE))
        assertTrue(withCapCopy.contains("插件存储"))
        assertFalse(withCapCopy.contains("STORAGE"))

        assertEquals("官方精选", pluginSourceBadgeLabel("official", PluginSourceType.OFFICIAL))
        assertEquals("开源社区", pluginSourceBadgeLabel("oriva-community-examples", PluginSourceType.THIRD_PARTY))
        assertEquals("第三方扩展", pluginSourceBadgeLabel("custom-1", PluginSourceType.THIRD_PARTY))
    }
    @Test fun `optional metadata filters dangerous schemes and formats safe urls`() {
        val safe = formatPluginMetadata(
            author = "  ORIVA Team ",
            license = "MIT",
            homepage = "https://oriva.example.org",
            repository = "javascript:alert(1)",
        )
        assertEquals("ORIVA Team", safe.author)
        assertEquals("MIT", safe.license)
        assertEquals("https://oriva.example.org", safe.homepageUrl)
        assertNull(safe.repositoryUrl)

        val blocked = formatPluginMetadata(
            author = null,
            license = "   ",
            homepage = "data:text/html,hi",
            repository = "file:///etc/passwd",
        )
        assertFalse(blocked.hasAny)
    }
    @Test fun `untrusted custom source messages stay explicit`() {
        val unanchored = CustomPluginSource(
            id = "community-1",
            name = "Community",
            catalogUrl = "https://community.example.org/catalog.json",
        )
        assertTrue(customSourceTrustLabel(unanchored).contains("未配置"))
        assertTrue(formatPluginInstallError("No trust anchors registered for source community-1").contains("不会跳过签名校验"))
    }

    @Test fun `plugin overview summary and network errors use human friendly chinese`() {
        val empty = PluginPlatformSnapshot(globalEnabled = true, safeMode = true, installed = emptyList())
        assertEquals("暂未安装扩展", formatPluginOverviewSummary(empty))

        val manifest = PluginManifest("focus-advice", "专注建议", "1.0.0", 2, "entry", "official", PluginSourceType.OFFICIAL)
        val enabled = PluginPlatformSnapshot(
            globalEnabled = true,
            safeMode = true,
            installed = listOf(InstalledPluginRecord(manifest, "a.pljs", "sha", "fp", enabled = true)),
        )
        assertEquals("已启用 1 个扩展", formatPluginOverviewSummary(enabled))

        val disabledAll = enabled.copy(globalEnabled = false)
        assertTrue(formatPluginOverviewSummary(disabledAll).contains("已暂停"))

        assertFalse(formatPluginNetworkError(ConnectException("Failed to connect to /10.0.2.2:18080")).contains("10.0.2.2"))
        assertTrue(formatPluginNetworkError(SocketTimeoutException("timeout")).contains("超时"))
        assertEquals(13, PluginCapability.entries.map(::pluginCapabilityExplanation).distinct().size)
    }

    @Test fun `store catalog keeps public fallback candidates and preserves configJson across install retry`() {
        val backendDoc = PluginCatalogDocument(
            sourceId = "official",
            sourceType = PluginSourceType.OFFICIAL,
            plugins = listOf(
                PluginCatalogItem("quick-notes", "轻单", "1.0.0", 3, "entryPoint", downloadUrl = "http://lan/cache.pljs"),
            ),
        )
        val publicDoc = PluginCatalogDocument(
            sourceId = "official",
            sourceType = PluginSourceType.OFFICIAL,
            plugins = listOf(
                PluginCatalogItem("quick-notes", "轻单", "1.0.0", 3, "entryPoint", downloadUrl = "https://public/quick-notes.pljs"),
            ),
        )
        val merged = mergeStoreCatalogEntries(
            listOf(
                StoreCatalogEntry(backendDoc.plugins.single(), backendDoc, null, publicCatalogUrl = null),
                StoreCatalogEntry(publicDoc.plugins.single(), publicDoc, null, publicCatalogUrl = "https://public/catalog.json"),
            )
        ).single()
        assertEquals("http://lan/cache.pljs", merged.item.downloadUrl)
        assertEquals(1, merged.fallbackCandidates.size)
        assertEquals("https://public/quick-notes.pljs", merged.fallbackCandidates.single().item.downloadUrl)

        val triedUrls = mutableListOf<String>()
        val (result, winner) = installWithCatalogFallbacks(
            candidates = listOf(merged) + merged.fallbackCandidates,
            existingConfigJson = """{"mode":"strict"}""",
        ) { candidate, cfg ->
            assertEquals("""{"mode":"strict"}""", cfg)
            triedUrls += candidate.item.downloadUrl
            if (candidate.item.downloadUrl.startsWith("http://lan/")) {
                PluginInstallResult.Failed("cache expired")
            } else {
                PluginInstallResult.Installed(candidate.item.toEntry(candidate.document).manifest, File("ok.pljs"), 1024L, "sha", "fp")
            }
        }
        assertTrue(result is PluginInstallResult.Installed)
        assertEquals(listOf("http://lan/cache.pljs", "https://public/quick-notes.pljs"), triedUrls)
        assertEquals("https://public/catalog.json", winner?.publicCatalogUrl)
    }

    @Test fun `mergePluginConfigJson merges switch and text values cleanly`() {
        val switchField = PluginFormField(id = "autoPin", kind = "switch", label = "自动置顶", value = JsonPrimitive("false"), onEvent = "cfg")
        val textField = PluginFormField(id = "noteTitle", kind = "text", label = "默认标题", value = JsonPrimitive("便签"), onEvent = "cfg")
        val step1 = mergePluginConfigJson(null, switchField, "true")
        val step2 = mergePluginConfigJson(step1, textField, "今日重点")
        assertTrue(step2.contains("\"autoPin\":true"))
        assertTrue(step2.contains("\"noteTitle\":\"今日重点\""))
    }

    @Test fun `formatPluginPlacementSummary deduplicates slots and handles empty contributions`() {
        assertEquals("生效于扩展后台能力", formatPluginPlacementSummary(emptyList()))
        val contributions = listOf(
            PluginContribution.StatusLine("s1", PluginSlots.PLAN_DETAIL_PROTECTION, "状态"),
            PluginContribution.ActionRow("a1", PluginSlots.PLAN_DETAIL_PROTECTION, "操作", "act"),
            PluginContribution.ActionRow("a2", PluginSlots.PLAN_EDIT_CONFIGURATION, "配置", "cfg"),
        )
        assertEquals("显示于：计划详情 · 计划编辑", formatPluginPlacementSummary(contributions))
    }
}
