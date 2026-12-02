package com.oriva.app

import com.oriva.app.api.ConnectionConfig
import com.oriva.app.record.entity.UserPluginEntity
import com.oriva.plugin.BoundPluginContribution
import com.oriva.plugin.PluginCatalogClient
import com.oriva.plugin.PluginContribution
import com.oriva.plugin.PluginInstallResult
import com.oriva.plugin.PluginPublicTransport
import com.oriva.plugin.PluginSlots
import com.oriva.plugin.PluginTrustAnchors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PluginSyncBridgeTest {
    @After
    fun clearTransport() {
        PluginPublicTransport.get = null
    }

    private fun entity(
        id: String,
        version: String = "1.0.0",
        sourceId: String = "official",
        enabled: Boolean = true,
        configJson: String? = null,
        syncVersion: Long = 0L,
        deleted: Boolean = false,
    ) = UserPluginEntity(
        pluginId = id,
        pluginVersion = version,
        sourceId = sourceId,
        enabled = enabled,
        configJson = configJson,
        syncVersion = syncVersion,
        deleted = deleted,
    )

    @Test
    fun `reconcileWithHandlers installs missing remote plugins syncs enabled and configJson and uninstalls deleted`() = runBlocking {
        val installed = linkedMapOf(
            "existing" to ReconciledPluginState(version = "1.0.0", enabled = false, configJson = null, healthy = true),
            "removed" to ReconciledPluginState(version = "1.0.0", enabled = true, configJson = null, healthy = true),
        )
        val installedCalls = mutableListOf<String>()
        val toggleCalls = mutableListOf<String>()
        val configCalls = mutableListOf<String>()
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

        val effectiveList = listOf(
            entity("quick-notes", "1.0.0", "official", enabled = true, configJson = """{"mode":"compact"}""", syncVersion = 0L),
            entity("existing", "1.0.0", "official", enabled = true, configJson = """{"goal":5}""", syncVersion = 1L),
            entity("removed", "1.0.0", "official", enabled = false, syncVersion = 2L, deleted = true),
        )

        val failures = PluginSyncBridge.reconcileWithHandlers(
            remotePlugins = effectiveList,
            installedState = installed::get,
            onSetEnabled = { id, en ->
                installed[id] = installed[id]!!.copy(enabled = en)
                toggleCalls += "$id:$en"
            },
            onSetConfigJson = { id, cfg ->
                installed[id] = installed[id]!!.copy(configJson = cfg)
                configCalls += "$id:$cfg"
            },
            onUninstall = { id ->
                installed.remove(id)
                uninstallCalls += id
            },
            onInstall = { candidate, en, cfg ->
                installed[candidate.entry.manifest.id] = ReconciledPluginState(
                    version = candidate.entry.manifest.version,
                    enabled = en,
                    configJson = cfg,
                    healthy = true,
                )
                installedCalls += "${candidate.entry.manifest.id}:$en:$cfg:${candidate.entry.downloadUrl}"
                PluginInstallResult.Installed(candidate.entry.manifest, File("dummy.pljs"), 1024L, "sha", "fp")
            },
            resolveCandidates = { remote ->
                PluginSyncBridge.resolveCatalogCandidates(
                    remote = remote,
                    connection = null,
                    safeMode = true,
                    customSources = emptyList(),
                    catalogClient = PluginCatalogClient(),
                )
            },
        )

        assertTrue(failures.isEmpty())
        assertEquals(listOf("existing:true"), toggleCalls)
        assertEquals(listOf("""existing:{"goal":5}"""), configCalls)
        assertEquals(listOf("removed"), uninstallCalls)
        assertEquals(1, installedCalls.size)
        assertTrue(installedCalls.single().startsWith("""quick-notes:true:{"mode":"compact"}:"""))
    }

    @Test
    fun `reconcileWithHandlers falls back to public catalog when backend catalog succeeds but package download fails`() = runBlocking {
        PluginPublicTransport.get = { url ->
            when {
                url.startsWith("http://192.168.1.5:8080/api/v1/plugins/catalog/") -> """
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
                          "downloadUrl": "http://192.168.1.5:8080/api/v1/plugins/cache/ink-focus-cue.pljs",
                          "sha256": "4D3F3CD63C17F964F1C891D1F0DD959691F38F2B3F680CC1EDB898C169DC74F1"
                        }
                      ]
                    }
                """.trimIndent().toByteArray(Charsets.UTF_8)
                url == PluginTrustAnchors.COMMUNITY_PUBLIC_CATALOG_URL -> """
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
                else -> error("unexpected $url")
            }
        }

        val backendConfig = ConnectionConfig(
            instanceLabel = "内网",
            apiBaseUrl = "http://192.168.1.5:8080/api/v1/",
            pluginsCatalogUrl = "http://192.168.1.5:8080/api/v1/plugins/catalog/",
            lanAllowed = true,
        )
        val installed = linkedMapOf<String, ReconciledPluginState>()
        val attemptedUrls = mutableListOf<String>()

        val failures = PluginSyncBridge.reconcileWithHandlers(
            remotePlugins = listOf(entity("ink-focus-cue", "0.1.0", "oriva-community-examples", enabled = true)),
            installedState = installed::get,
            onSetEnabled = { _, _ -> },
            onSetConfigJson = { _, _ -> },
            onUninstall = { },
            onInstall = { candidate, en, cfg ->
                attemptedUrls += candidate.entry.downloadUrl
                if (candidate.entry.downloadUrl.startsWith("http://192.168.1.5:8080/")) {
                    PluginInstallResult.Failed("HTTP 502 cache download failed")
                } else {
                    installed[candidate.entry.manifest.id] = ReconciledPluginState("0.1.0", en, cfg, healthy = true)
                    PluginInstallResult.Installed(candidate.entry.manifest, File("dummy.pljs"), 1024L, "sha", "fp")
                }
            },
            resolveCandidates = { remote ->
                PluginSyncBridge.resolveCatalogCandidates(
                    remote = remote,
                    connection = backendConfig,
                    safeMode = true,
                    customSources = emptyList(),
                    catalogClient = PluginCatalogClient(),
                )
            },
        )

        assertTrue(failures.isEmpty())
        assertEquals(2, attemptedUrls.size)
        assertEquals("http://192.168.1.5:8080/api/v1/plugins/cache/ink-focus-cue.pljs", attemptedUrls[0])
        assertEquals("https://dzdenzel.github.io/zhixu-oriva/artifacts/ink-focus-cue-0.1.0.pljs", attemptedUrls[1])
        assertTrue(installed["ink-focus-cue"]?.enabled == true)
    }

    @Test
    fun `reconcileWithHandlers repairs corrupt artifact and reports failed repair without changing intended enablement`() = runBlocking {
        PluginPublicTransport.get = { url ->
            assertEquals(PluginTrustAnchors.OFFICIAL_PUBLIC_CATALOG_URL, url)
            """
            {
              "plugins": [
                {
                  "artifact": "quick-notes-1.1.0.pljs",
                  "id": "quick-notes",
                  "name": "轻单",
                  "version": "1.1.0",
                  "contractVersion": 3,
                  "entryPoint": "entryPoint",
                  "requiredCapabilities": ["STORAGE"]
                },
                {
                  "artifact": "broken-plugin-1.0.0.pljs",
                  "id": "broken-plugin",
                  "name": "损坏插件",
                  "version": "1.0.0",
                  "contractVersion": 3,
                  "entryPoint": "entryPoint"
                }
              ]
            }
            """.trimIndent().toByteArray(Charsets.UTF_8)
        }

        val installed = linkedMapOf(
            "quick-notes" to ReconciledPluginState(version = "1.0.0", enabled = true, configJson = null, healthy = false),
            "broken-plugin" to ReconciledPluginState(version = "1.0.0", enabled = true, configJson = null, healthy = false),
        )
        val failedCallbacks = linkedMapOf<String, String>()

        val failures = PluginSyncBridge.reconcileWithHandlers(
            remotePlugins = listOf(
                entity("quick-notes", "1.1.0", "official", enabled = true, configJson = """{"limit":20}"""),
                entity("broken-plugin", "1.0.0", "official", enabled = true),
            ),
            installedState = installed::get,
            onSetEnabled = { id, en -> installed[id] = installed[id]!!.copy(enabled = en) },
            onSetConfigJson = { _, _ -> },
            onUninstall = { },
            onInstall = { candidate, en, cfg ->
                if (candidate.entry.manifest.id == "quick-notes") {
                    installed["quick-notes"] = ReconciledPluginState(candidate.entry.manifest.version, en, cfg, healthy = true)
                    PluginInstallResult.Installed(candidate.entry.manifest, File("dummy.pljs"), 1024L, "sha", "fp")
                } else {
                    PluginInstallResult.Failed("Signature verification failed")
                }
            },
            resolveCandidates = { remote ->
                PluginSyncBridge.resolveCatalogCandidates(
                    remote = remote,
                    connection = null,
                    safeMode = true,
                    customSources = emptyList(),
                    catalogClient = PluginCatalogClient(),
                )
            },
            onInstallFailed = { id, err ->
                failedCallbacks[id] = err
            },
        )

        assertEquals("1.1.0", installed["quick-notes"]?.version)
        assertTrue(installed["quick-notes"]?.healthy == true)
        assertEquals("""{"limit":20}""", installed["quick-notes"]?.configJson)

        assertTrue(installed["broken-plugin"]!!.enabled)
        assertEquals("Signature verification failed", failedCallbacks["broken-plugin"])
        assertEquals("Signature verification failed", failures["broken-plugin"])
    }

    @Test
    fun `resolveCatalogCandidates falls back from unreachable backend to public https catalog`() {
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
        val candidates = PluginSyncBridge.resolveCatalogCandidates(
            remote = entity("ink-focus-cue", "0.1.0", "oriva-community-examples", enabled = true),
            connection = backendConfig,
            safeMode = true,
            customSources = emptyList(),
            catalogClient = PluginCatalogClient(),
        )
        assertEquals(1, candidates.size)
        assertEquals("https://dzdenzel.github.io/zhixu-oriva/artifacts/ink-focus-cue-0.1.0.pljs", candidates.single().entry.downloadUrl)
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

    @Test
    fun `a suspended reconciliation cannot disable or delete plugins after new local intent`() = runBlocking<Unit> {
        withTimeout(5_000) {
            val epochs = mutableMapOf<String, Long>()
            val installed = mutableMapOf(
                "toggle" to ReconciledPluginState("1.0", enabled = false),
                "reinstall" to ReconciledPluginState("1.0", enabled = true),
                "untouched" to ReconciledPluginState("1.0", enabled = true),
            )
            val suspended = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val reconciliation = launch {
                PluginSyncBridge.reconcileWithHandlers(
                    remotePlugins = listOf(
                        entity("blocked"),
                        entity("toggle", version = "1.0", enabled = false),
                        entity("reinstall", deleted = true),
                        entity("untouched", version = "1.0", enabled = false),
                    ),
                    installedState = installed::get,
                    onSetEnabled = { id, enabled -> installed[id] = installed.getValue(id).copy(enabled = enabled) },
                    onSetConfigJson = { _, _ -> },
                    onUninstall = { installed.remove(it) },
                    onInstall = { _, _, _ -> error("No catalog candidates") },
                    resolveCandidates = {
                        suspended.complete(Unit)
                        release.await()
                        emptyList()
                    },
                    readIntentEpoch = { epochs[it] ?: 0L },
                )
            }
            suspended.await()
            epochs["toggle"] = 1
            installed["toggle"] = ReconciledPluginState("1.0", enabled = true)
            epochs["reinstall"] = 1
            installed["reinstall"] = ReconciledPluginState("2.0", enabled = true)
            release.complete(Unit)
            reconciliation.join()
            assertTrue(installed.getValue("toggle").enabled)
            assertEquals("2.0", installed.getValue("reinstall").version)
            assertTrue(installed.getValue("reinstall").enabled)
            assertFalse(installed.getValue("untouched").enabled)
        }
    }
}
