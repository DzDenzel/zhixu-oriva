package com.planlock.app

import com.planlock.app.api.ConnectionConfig
import com.planlock.app.api.dto.SyncUserPluginView
import com.planlock.plugin.BoundPluginContribution
import com.planlock.plugin.PluginCatalogClient
import com.planlock.plugin.PluginContribution
import com.planlock.plugin.PluginPublicTransport
import com.planlock.plugin.PluginSlots
import com.planlock.plugin.PluginTrustAnchors
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginSyncBridgeTest {
    @After
    fun clearTransport() {
        PluginPublicTransport.get = null
    }

    @Test
    fun `reconcileWithHandlers installs missing remote plugins syncs enabled state and uninstalls deleted`() = runBlocking {
        val installed = linkedMapOf("existing" to false, "removed" to true)
        val installedCalls = mutableListOf<String>()
        val toggleCalls = mutableListOf<String>()
        val uninstallCalls = mutableListOf<String>()

        PluginPublicTransport.get = { url ->
            assertEquals(PluginTrustAnchors.OFFICIAL_PUBLIC_CATALOG_URL, url)
            """
            {
              "plugins": [
                {
                  "artifact": "quick-notes-1.0.0.pljs",
                  "id": "quick-notes",
                  "name": "无闹钟便签与每日轻单",
                  "version": "1.0.0",
                  "contractVersion": 3,
                  "entryPoint": "entryPoint",
                  "requiredCapabilities": ["STORAGE"],
                  "description": "desc"
                }
              ]
            }
            """.trimIndent().toByteArray(Charsets.UTF_8)
        }

        val remoteList = listOf(
            SyncUserPluginView("quick-notes", "1.0.0", "official", enabled = true, syncVersion = 0L),
            SyncUserPluginView("existing", "1.0.0", "official", enabled = true, syncVersion = 1L),
            SyncUserPluginView("removed", "1.0.0", "official", enabled = false, syncVersion = 2L, deleted = true),
        )

        PluginSyncBridge.reconcileWithHandlers(
            remotePlugins = remoteList,
            installedIds = { installed.toMap() },
            onSetEnabled = { id, en ->
                installed[id] = en
                toggleCalls += "$id:$en"
            },
            onUninstall = { id ->
                installed.remove(id)
                uninstallCalls += id
            },
            onInstall = { candidate, en ->
                installed[candidate.entry.manifest.id] = en
                installedCalls += "${candidate.entry.manifest.id}:$en:${candidate.entry.downloadUrl}"
            },
            resolveCandidate = { remote ->
                PluginSyncBridge.resolveCatalogCandidate(
                    remote = remote,
                    connection = null,
                    safeMode = true,
                    customSources = emptyList(),
                    catalogClient = PluginCatalogClient(),
                )
            },
        )

        assertEquals(listOf("existing:true"), toggleCalls)
        assertEquals(listOf("removed"), uninstallCalls)
        assertEquals(1, installedCalls.size)
        assertTrue(installedCalls.single().startsWith("quick-notes:true:"))
    }

    @Test
    fun `resolveCatalogCandidate falls back from unreachable backend to public https catalog`() {
        PluginPublicTransport.get = { url ->
            if (url.startsWith("http://192.168.1.5:8080/")) {
                error("backend unreachable")
            }
            assertEquals(PluginTrustAnchors.COMMUNITY_PUBLIC_CATALOG_URL, url)
            """
            {
              "sourceId": "oriva-community-examples",
              "sourceType": "THIRD_PARTY",
              "plugins": [
                {
                  "id": "ink-focus-cue",
                  "name": "墨序专注提示",
                  "version": "0.1.0",
                  "contractVersion": 2,
                  "type": "js",
                  "entryPoint": "entryPoint",
                  "downloadUrl": "./artifacts/ink-focus-cue-0.1.0.pljs",
                  "sha256": "4D3F3CD63C17F964F1C891D1F0DD959691F38F2B3F680CC1EDB898C169DC74F1"
                }
              ]
            }
            """.trimIndent().toByteArray(Charsets.UTF_8)
        }

        val backendConfig = ConnectionConfig(
            instanceLabel = "内网",
            apiBaseUrl = "http://192.168.1.5:8080/api/v1/",
            pluginsCatalogUrl = "http://192.168.1.5:8080/api/v1/plugins/catalog/",
            lanAllowed = true,
        )
        val candidate = PluginSyncBridge.resolveCatalogCandidate(
            remote = SyncUserPluginView("ink-focus-cue", "0.1.0", "oriva-community-examples", enabled = true),
            connection = backendConfig,
            safeMode = true,
            customSources = emptyList(),
            catalogClient = PluginCatalogClient(),
        )
        assertNotNull(candidate)
        assertEquals("https://dzdenzel.github.io/zhixu-oriva/artifacts/ink-focus-cue-0.1.0.pljs", candidate!!.entry.downloadUrl)
    }

    @Test
    fun `matchAssistantPluginTool matches tool label and hint stems and returns null when empty`() {
        assertNull(matchAssistantPluginTool("记便签：买牛奶", emptyList()))

        val tool = PluginContribution.AssistantTool(
            id = "note-tool",
            slot = PluginSlots.ASSISTANT_TOOL,
            toolName = "quick_note",
            label = "记便签",
            description = "记一条便签",
            actionId = "assistant.note",
            hints = listOf("记便签：买牛奶", "查看轻单"),
        )
        val bound = BoundPluginContribution("quick-notes", "无闹钟便签与每日轻单", tool)
        val matched = matchAssistantPluginTool("记便签：买牛奶", listOf(bound to tool))
        assertNotNull(matched)
        assertEquals("assistant.note", matched!!.second.actionId)

        assertNotNull(matchAssistantPluginTool("查看轻单", listOf(bound to tool)))
        assertNull(matchAssistantPluginTool("今天有什么安排", listOf(bound to tool)))
    }
}
