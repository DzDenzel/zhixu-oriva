package com.oriva.app

import com.oriva.app.api.BuiltInPluginSigners
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.record.entity.UserPluginEntity
import com.oriva.plugin.BoundPluginContribution
import com.oriva.plugin.PluginArtifactIdentity
import com.oriva.plugin.PluginCapability
import com.oriva.plugin.PluginCatalogClient
import com.oriva.plugin.PluginCatalogEntry
import com.oriva.plugin.PluginContribution
import com.oriva.plugin.PluginInstallResult
import com.oriva.plugin.PluginManifest
import com.oriva.plugin.PluginPublicTransport
import com.oriva.plugin.PluginSlots
import com.oriva.plugin.PluginSourceType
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
    private val officialSigner = PluginTrustAnchors.fingerprintsBySource.getValue("official").single()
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
        signerSha256 = PluginTrustAnchors.fingerprintsBySource[sourceId]?.singleOrNull(),
    )

    @Test
    fun `reconcileWithHandlers installs missing remote plugins syncs enabled and configJson and uninstalls deleted`() = runBlocking {
        val installed = linkedMapOf(
            "existing" to ReconciledPluginState("official", "1.0.0", signerSha256 = officialSigner),
            "removed" to ReconciledPluginState("official", "1.0.0", signerSha256 = officialSigner),
        )
        val installedCalls = mutableListOf<String>()
        val applied = mutableListOf<UserPluginEntity>()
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
            onApply = { applied += it },
            onUninstall = { id ->
                installed.remove(id)
                uninstallCalls += id
            },
            onInstall = { candidate, en, cfg ->
                installed[candidate.entry.manifest.id] = ReconciledPluginState(
                    sourceId = candidate.entry.manifest.sourceId,
                    version = candidate.entry.manifest.version,
                )
                installedCalls += "${candidate.entry.manifest.id}:$en:$cfg:${candidate.entry.downloadUrl}"
                PluginInstallResult.Installed(candidate.entry.manifest, File("dummy.pljs"), 1024L, "sha", PluginTrustAnchors.fingerprintsBySource.getValue(candidate.entry.manifest.sourceId).single())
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
        assertEquals(effectiveList, applied)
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
            onApply = { },
            onUninstall = { },
            onInstall = { candidate, en, cfg ->
                attemptedUrls += candidate.entry.downloadUrl
                if (candidate.entry.downloadUrl.startsWith("http://192.168.1.5:8080/")) {
                    PluginInstallResult.Failed("HTTP 502 cache download failed")
                } else {
                    assertTrue(en)
                    assertNull(cfg)
                    installed[candidate.entry.manifest.id] = ReconciledPluginState("oriva-community-examples", "0.1.0")
                    PluginInstallResult.Installed(candidate.entry.manifest, File("dummy.pljs"), 1024L, "sha", PluginTrustAnchors.fingerprintsBySource.getValue(candidate.entry.manifest.sourceId).single())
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
        assertEquals("oriva-community-examples", installed["ink-focus-cue"]?.sourceId)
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
            "quick-notes" to ReconciledPluginState("official", "1.0.0", healthy = false),
            "broken-plugin" to ReconciledPluginState("official", "1.0.0", healthy = false),
        )
        val failedCallbacks = linkedMapOf<String, String>()
        val projected = linkedMapOf<String, UserPluginEntity>()

        val failures = PluginSyncBridge.reconcileWithHandlers(
            remotePlugins = listOf(
                entity("quick-notes", "1.1.0", "official", enabled = true, configJson = """{"limit":20}"""),
                entity("broken-plugin", "1.0.0", "official", enabled = true),
            ),
            installedState = installed::get,
            onApply = { projected[it.pluginId] = it },
            onUninstall = { },
            onInstall = { candidate, en, cfg ->
                if (candidate.entry.manifest.id == "quick-notes") {
                    assertTrue(en)
                    assertEquals("""{"limit":20}""", cfg)
                    installed["quick-notes"] = ReconciledPluginState("official", candidate.entry.manifest.version)
                    PluginInstallResult.Installed(candidate.entry.manifest, File("dummy.pljs"), 1024L, "sha", PluginTrustAnchors.fingerprintsBySource.getValue(candidate.entry.manifest.sourceId).single())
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
        assertTrue(projected.getValue("broken-plugin").enabled)
        assertEquals("Signature verification failed", failedCallbacks["broken-plugin"])
        assertEquals("Signature verification failed", failures["broken-plugin"])
    }

    @Test
    fun `same version from another source stays unmatched until exact source mirror recovers`() = runBlocking {
        val remote = entity("shared", sourceId = "official", configJson = """{"owner":"A"}""")
        val backend = ConnectionConfig(
            instanceLabel = "fixture",
            apiBaseUrl = "https://example.com/api/v1/",
            pluginsCatalogUrl = "https://example.com/catalog/",
        )
        var installed = ReconciledPluginState("third-party", remote.pluginVersion)
        var pending = true
        var online = false
        val attempts = mutableListOf<String>()
        val candidates = mutableListOf<ResolvedPluginCatalogCandidate>()
        var projected: UserPluginEntity? = null
        PluginPublicTransport.get = { url ->
            check(online) { "offline" }
            val source = if (url == PluginTrustAnchors.OFFICIAL_PUBLIC_CATALOG_URL) "official" else "third-party"
            """{"sourceId":"$source","sourceType":"OFFICIAL","plugins":[
                {"id":"shared","name":"Shared","version":"1.0.0","contractVersion":2,"entryPoint":"main","artifact":"shared.pljs"},
                {"id":"shared","name":"Shared","version":"2.0","contractVersion":2,"entryPoint":"main","artifact":"newer.pljs"}
            ]}""".toByteArray()
        }
        suspend fun reconcile() = PluginSyncBridge.reconcileWithHandlers(
            remotePlugins = listOf(remote),
            installedState = { installed },
            onApply = { projected = it },
            onUninstall = { error("Unexpected uninstall") },
            onInstall = { candidate, enabled, config ->
                val manifest = candidate.entry.manifest
                attempts += manifest.sourceId
                assertTrue(enabled)
                assertEquals(remote.configJson, config)
                installed = ReconciledPluginState(manifest.sourceId, manifest.version)
                PluginInstallResult.Installed(manifest, File("dummy.pljs"), 1, "sha", remote.signerSha256!!)
            },
            resolveCandidates = {
                candidates.clear()
                candidates += PluginSyncBridge.resolveCatalogCandidates(it, backend, true, emptyList(), PluginCatalogClient())
                // Defense at the handler boundary also covers a caller that supplies an unfiltered candidate.
                val foreign = PluginManifest("shared", "Shared", remote.pluginVersion, 2, "main", "third-party", PluginSourceType.THIRD_PARTY)
                listOf(ResolvedPluginCatalogCandidate(PluginCatalogEntry(foreign, "https://example.com/foreign.pljs", ""))) + candidates
            },
            isStillEligible = { !pending },
        )

        assertTrue(reconcile().isEmpty())
        assertNull(projected)
        assertTrue(attempts.isEmpty())
        pending = false
        assertTrue(reconcile().containsKey(remote.pluginId))
        assertEquals(remote, projected)
        assertTrue(attempts.isEmpty())
        assertEquals("third-party", installed.sourceId)
        online = true
        assertTrue(reconcile().isEmpty())
        assertEquals(listOf("official"), attempts)
        assertEquals(remote.pluginVersion, installed.version)
        assertEquals("official", installed.sourceId)
        assertEquals(PluginTrustAnchors.OFFICIAL_PUBLIC_CATALOG_URL.substringBeforeLast('/') + "/shared.pljs",
            candidates.single().entry.downloadUrl)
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
                "toggle" to ReconciledPluginState("official", "1.0", signerSha256 = officialSigner),
                "reinstall" to ReconciledPluginState("official", "1.0", signerSha256 = officialSigner),
                "untouched" to ReconciledPluginState("official", "1.0", signerSha256 = officialSigner),
            )
            val suspended = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val projected = mutableListOf<String>()
            val reconciliation = launch {
                PluginSyncBridge.reconcileWithHandlers(
                    remotePlugins = listOf(
                        entity("blocked"),
                        entity("toggle", version = "1.0", enabled = false),
                        entity("reinstall", deleted = true),
                        entity("untouched", version = "1.0", enabled = false),
                    ),
                    installedState = installed::get,
                    onApply = { projected += it.pluginId },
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
            epochs["reinstall"] = 1
            installed["reinstall"] = ReconciledPluginState("official", "2.0")
            release.complete(Unit)
            reconciliation.join()
            assertEquals("2.0", installed.getValue("reinstall").version)
            assertEquals(listOf("blocked", "untouched"), projected)
        }
    }

    @Test
    fun `builtIn anchors map only exact source and signer tuples to bare pluginId`() {
        val official = PluginTrustAnchors.fingerprintsBySource.getValue("official").single()
        val thirdParty = PluginTrustAnchors.fingerprintsBySource.getValue("third-party").single()
        val community = PluginTrustAnchors.fingerprintsBySource.getValue("oriva-community-examples").single()

        assertTrue(BuiltInPluginSigners.matches("official", official))
        assertTrue(BuiltInPluginSigners.matches("third-party", thirdParty))
        assertTrue(BuiltInPluginSigners.matches("oriva-community-examples", community))
        assertFalse(BuiltInPluginSigners.matches("official", thirdParty))
        assertFalse(BuiltInPluginSigners.matches("custom-source", official))

        assertEquals("quick-notes", PluginArtifactIdentity("quick-notes", "official", "1", official).dataNamespace)
        assertEquals("quick-notes", PluginArtifactIdentity("quick-notes", "third-party", "1", thirdParty).dataNamespace)
        assertEquals("quick-notes", PluginArtifactIdentity("quick-notes", "oriva-community-examples", "1", community).dataNamespace)
        assertTrue(PluginArtifactIdentity("quick-notes", "official", "1", thirdParty).dataNamespace.startsWith("artifact-v1-"))
        assertTrue(PluginArtifactIdentity("quick-notes", "custom-source", "1", official).dataNamespace.startsWith("artifact-v1-"))
    }

    @Test
    fun `reconcileWithHandlers blocks unpinned custom cloud row without resolving catalog or installing`() = runBlocking {
        val applied = mutableListOf<UserPluginEntity>()
        val failed = mutableMapOf<String, String>()
        var resolved = false
        var installed = false
        val unpinned = UserPluginEntity(
            pluginId = "custom-plugin",
            pluginVersion = "2",
            sourceId = "custom-source",
            enabled = false,
            configJson = null,
            syncVersion = 5L,
            deleted = false,
            signerSha256 = null,
            cloudUpdateNeedsApproval = true,
        )

        val failures = PluginSyncBridge.reconcileWithHandlers(
            remotePlugins = listOf(unpinned),
            installedState = { null },
            onApply = { applied += it },
            onUninstall = { error("Unexpected uninstall") },
            onInstall = { _, _, _ -> installed = true; error("Unexpected install") },
            resolveCandidates = { resolved = true; emptyList() },
            onInstallFailed = { id, msg -> failed[id] = msg },
        )

        assertEquals(listOf(unpinned), applied)
        assertFalse(resolved)
        assertFalse(installed)
        assertTrue(failures.containsKey("custom-plugin"))
        assertEquals(failures["custom-plugin"], failed["custom-plugin"])
    }

    @Test
    fun `reconcileWithHandlers keeps locally pinned custom plugin running while flagged for cloud approval`() = runBlocking {
        val customSigner = "9E:F2:5D:86:1C:6F:56:A7:3D:49:49:10:66:28:7C:72:CA:8C:01:52:36:20:AC:33:CE:81:C4:5B:24:E4:1D:4B"
        val pinned = UserPluginEntity(
            pluginId = "custom-plugin",
            pluginVersion = "1",
            sourceId = "custom-source",
            enabled = true,
            configJson = """{"owner":"B"}""",
            syncVersion = 9L,
            deleted = false,
            signerSha256 = customSigner,
            cloudUpdateNeedsApproval = true,
        )
        val applied = mutableListOf<UserPluginEntity>()
        var resolved = false
        var installed = false

        val failures = PluginSyncBridge.reconcileWithHandlers(
            remotePlugins = listOf(pinned),
            installedState = { ReconciledPluginState("custom-source", "1", healthy = true, signerSha256 = customSigner) },
            onApply = { applied += it },
            onUninstall = { error("Unexpected uninstall") },
            onInstall = { _, _, _ -> installed = true; error("Unexpected install") },
            resolveCandidates = { resolved = true; emptyList() },
        )

        assertTrue(failures.isEmpty())
        assertEquals(listOf(pinned), applied)
        assertFalse(resolved)
        assertFalse(installed)
    }

    @Test
    fun `resolveCatalogCandidates ignores spoofed custom entries for built-in sources even with safeMode off`() {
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

        val spoofed = com.oriva.plugin.CustomPluginSource(
            id = "oriva-community-examples",
            name = "Spoofed Community",
            catalogUrl = "https://evil.example.org/catalog.json",
            trustedFingerprints = setOf("AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA"),
        )
        val backendConfig = ConnectionConfig(
            instanceLabel = "内网",
            apiBaseUrl = "http://192.168.1.5:8080/api/v1/",
            pluginsCatalogUrl = "http://192.168.1.5:8080/api/v1/plugins/catalog/",
            lanAllowed = true,
        )
        val candidates = PluginSyncBridge.resolveCatalogCandidates(
            remote = entity("ink-focus-cue", "0.1.0", "oriva-community-examples", enabled = true),
            connection = backendConfig,
            safeMode = false,
            customSources = listOf(spoofed),
            catalogClient = PluginCatalogClient(),
        )
        assertEquals(2, candidates.size)
        assertTrue(candidates.all { it.customSource == null })
        assertEquals("http://192.168.1.5:8080/api/v1/plugins/cache/ink-focus-cue.pljs", candidates[0].entry.downloadUrl)
        assertEquals("https://dzdenzel.github.io/zhixu-oriva/artifacts/ink-focus-cue-0.1.0.pljs", candidates[1].entry.downloadUrl)
    }

    @Test
    fun `reconcileWithHandlers updates healthy installed plugin when same version catalog sha256 changes`() = runBlocking {
        val oldSha = "A".repeat(64)
        val newSha = "B".repeat(64)
        val remote = entity("quick-notes", "0.1.0", "official", enabled = true)
        var installed = ReconciledPluginState(
            sourceId = "official",
            version = "0.1.0",
            healthy = true,
            signerSha256 = officialSigner,
            sha256 = oldSha,
            requiredCapabilities = setOf(PluginCapability.STORAGE, PluginCapability.QUERY_TODAY),
        )
        var catalogSha = oldSha
        var catalogCaps = setOf(PluginCapability.STORAGE, PluginCapability.QUERY_TODAY)
        val installCalls = mutableListOf<String>()

        val sameDigestFailures = PluginSyncBridge.reconcileWithHandlers(
            remotePlugins = listOf(remote),
            installedState = { installed },
            onApply = { },
            onUninstall = { error("Unexpected uninstall") },
            onInstall = { candidate, _, _ ->
                installCalls += candidate.entry.sha256
                PluginInstallResult.Installed(candidate.entry.manifest, File("dummy.pljs"), 1024L, candidate.entry.sha256, officialSigner)
            },
            resolveCandidates = {
                val manifest = PluginManifest("quick-notes", "每日轻单", "0.1.0", 3, "entryPoint", "official", PluginSourceType.OFFICIAL, requiredCapabilities = catalogCaps)
                listOf(ResolvedPluginCatalogCandidate(PluginCatalogEntry(manifest, "https://example.org/quick-notes.pljs", catalogSha)))
            },
        )
        assertTrue(sameDigestFailures.isEmpty())
        assertTrue(installCalls.isEmpty())

        // Expanded capabilities must be rejected during silent same-version SHA-256 refresh (P1 guard).
        catalogSha = "C".repeat(64)
        catalogCaps = setOf(PluginCapability.STORAGE, PluginCapability.QUERY_TODAY, PluginCapability.QUERY_PLAN)
        val escalatedFailures = PluginSyncBridge.reconcileWithHandlers(
            remotePlugins = listOf(remote),
            installedState = { installed },
            onApply = { },
            onUninstall = { error("Unexpected uninstall") },
            onInstall = { candidate, _, _ ->
                installCalls += candidate.entry.sha256
                PluginInstallResult.Installed(candidate.entry.manifest, File("dummy.pljs"), 1024L, candidate.entry.sha256, officialSigner)
            },
            resolveCandidates = {
                val manifest = PluginManifest("quick-notes", "每日轻单", "0.1.0", 3, "entryPoint", "official", PluginSourceType.OFFICIAL, requiredCapabilities = catalogCaps)
                listOf(ResolvedPluginCatalogCandidate(PluginCatalogEntry(manifest, "https://example.org/quick-notes.pljs", catalogSha)))
            },
        )
        assertTrue(escalatedFailures.isEmpty())
        assertTrue(installCalls.isEmpty())

        catalogSha = newSha
        catalogCaps = setOf(PluginCapability.STORAGE, PluginCapability.QUERY_TODAY)
        val updatedFailures = PluginSyncBridge.reconcileWithHandlers(
            remotePlugins = listOf(remote),
            installedState = { installed },
            onApply = { },
            onUninstall = { error("Unexpected uninstall") },
            onInstall = { candidate, _, _ ->
                installCalls += candidate.entry.sha256
                installed = installed.copy(sha256 = candidate.entry.sha256)
                PluginInstallResult.Installed(candidate.entry.manifest, File("dummy.pljs"), 1024L, candidate.entry.sha256, officialSigner)
            },
            resolveCandidates = {
                val manifest = PluginManifest("quick-notes", "每日轻单", "0.1.0", 3, "entryPoint", "official", PluginSourceType.OFFICIAL, requiredCapabilities = catalogCaps)
                listOf(ResolvedPluginCatalogCandidate(PluginCatalogEntry(manifest, "https://example.org/quick-notes.pljs", catalogSha)))
            },
        )
        assertTrue(updatedFailures.isEmpty())
        assertEquals(listOf(newSha), installCalls)
        assertEquals(newSha, installed.sha256)

        // Damaged cache repair path (!healthy) must also reject capability escalation beyond prior approval.
        val repairCalls = mutableListOf<String>()
        val damaged = installed.copy(healthy = false)
        val repairEscalationFailures = PluginSyncBridge.reconcileWithHandlers(
            remotePlugins = listOf(remote),
            installedState = { damaged },
            onApply = { },
            onUninstall = { error("Unexpected uninstall") },
            onInstall = { candidate, _, _ ->
                repairCalls += candidate.entry.sha256
                PluginInstallResult.Installed(candidate.entry.manifest, File("dummy.pljs"), 1024L, candidate.entry.sha256, officialSigner)
            },
            resolveCandidates = {
                val manifest = PluginManifest(
                    "quick-notes", "每日轻单", "0.1.0", 3, "entryPoint", "official", PluginSourceType.OFFICIAL,
                    requiredCapabilities = setOf(PluginCapability.STORAGE, PluginCapability.QUERY_TODAY, PluginCapability.QUERY_PLAN),
                )
                listOf(ResolvedPluginCatalogCandidate(PluginCatalogEntry(manifest, "https://example.org/escalated.pljs", "D".repeat(64))))
            },
        )
        assertTrue(repairCalls.isEmpty())
        assertTrue(repairEscalationFailures.containsKey("quick-notes"))
    }
}
