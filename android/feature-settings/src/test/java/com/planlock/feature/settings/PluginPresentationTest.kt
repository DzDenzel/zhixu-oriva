package com.planlock.feature.settings

import com.planlock.plugin.CustomPluginSource
import com.planlock.plugin.InstalledPluginRecord
import com.planlock.plugin.PluginCapability
import com.planlock.plugin.PluginManifest
import com.planlock.plugin.PluginPlatformSnapshot
import com.planlock.plugin.PluginSlots
import com.planlock.plugin.PluginSourceType
import org.junit.Assert.*
import org.junit.Test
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
}
