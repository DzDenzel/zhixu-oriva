package com.oriva.app

import androidx.test.platform.app.InstrumentationRegistry
import com.oriva.app.api.AuthSession
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.api.OrivaApi
import com.oriva.app.api.TokenStore
import com.oriva.app.api.dto.*
import com.oriva.app.api.mock.MockApi
import com.oriva.app.api.orivaPreferences
import com.oriva.app.record.RecordStore
import com.oriva.app.record.UserPluginPendingUpsert
import com.oriva.app.sync.AppSync
import com.oriva.app.sync.SyncClient
import com.oriva.app.sync.SyncOverview
import com.oriva.feature.settings.changeInstalledPluginEnabled
import com.oriva.feature.settings.installAccountPlugin
import com.oriva.plugin.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class PluginAccountIsolationInstrumentedTest {
    @Test fun sameIdAndVersionFromOtherSourceCannotInitializeUntilExpectedSourceRecovers() = checkPackageReplacement(sameSource = false)

    @Test fun otherSignerIsBlockedPendingOfflineAndDuringMirrorRecovery() = checkPackageReplacement(sameSource = true)

    private fun checkPackageReplacement(sameSource: Boolean) = runBlocking<Unit> {
        assumeFalse("Build with -PORIVA_USE_MOCK=false to exercise offline persistence", com.oriva.core.api.BuildConfig.USE_MOCK)
        withTimeout(30_000) {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = instrumentation.targetContext
            val preferences = context.orivaPreferences
            val original = preferences.data.first()
            val sync = AppSync.get(context)
            val platform = PluginPlatform.get(context)
            val originalPlatform = platform.snapshot()
            val originalTransport = PluginPublicTransport.get
            val records = RecordStore(context)
            val connection = ConnectionConfig(
                instanceLabel = "Cross-source fixture",
                apiBaseUrl = "http://10.0.2.2:1/api/v1/",
                pluginsCatalogUrl = "http://10.0.2.2:1/api/v1/plugins/catalog/",
                lanAllowed = true,
            )
            val nonce = System.nanoTime() and 0xfffffff
            val accountA = AuthSession("source-fixture-A", 19_900_000_000L + nonce, 1, signedIn = true)
            val accountB = AuthSession("source-fixture-B", 19_100_000_000L + nonce, 1, signedIn = true)
            val scopeA = "${connection.instanceId}\n${accountA.userId}"
            val scopeB = "${connection.instanceId}\n${accountB.userId}"
            val recordsA = records.forScope(scopeA)
            val recordsB = records.forScope(scopeB)
            val id = if (sameSource) "signer-isolation-fixture" else "dual-source-fixture"
            val markerA = if (sameSource) "signer-one" else "source-one-fixture"
            val markerB = if (sameSource) "signer-two" else "source-two-fixture"
            val sourceOne = CustomPluginSource(if (sameSource) "signer-isolation-source" else markerA, "S1",
                "https://example.com/s1/catalog.json", trustedFingerprints = setOf(if (sameSource)
                    "10:BE:EA:48:DF:83:B6:F2:4B:60:04:84:FB:76:B6:11:05:DE:15:16:19:EF:04:14:41:19:7B:D7:0D:BD:B1:B9"
                else "EB:5F:46:CE:CC:4A:0B:DC:BB:0B:40:19:DC:50:F9:E9:6D:E0:D6:B9:AE:F8:A4:F4:7F:23:A9:5F:84:42:CB:C5"))
            val sourceTwo = CustomPluginSource(if (sameSource) sourceOne.id else markerB, "S2",
                "https://example.com/s2/catalog.json", trustedFingerprints = setOf(if (sameSource)
                    "9E:F2:5D:86:1C:6F:56:A7:3D:49:49:10:66:28:7C:72:CA:8C:01:52:36:20:AC:33:CE:81:C4:5B:24:E4:1D:4B"
                else "79:BC:40:F9:A0:85:BC:6F:E4:FE:0A:7C:AD:03:33:B6:6C:C0:45:80:DF:12:00:40:61:B0:89:73:68:42:D4:A4"))
            // Both certificates may legitimately sign packages for this source. The account still pins one.
            val registeredOne = if (sameSource) sourceOne.copy(trustedFingerprints = sourceOne.trustedFingerprints + sourceTwo.trustedFingerprints)
                else sourceOne
            val registeredTwo = if (sameSource) registeredOne else sourceTwo
            fun entry(source: CustomPluginSource) = PluginCatalogEntry(
                PluginManifest(id, source.id, "1", 3, "main", source.id, PluginSourceType.THIRD_PARTY,
                    requiredCapabilities = setOf(PluginCapability.STORAGE), type = PluginType.JS),
                source.catalogUrl.substringBeforeLast('/') + "/plugin.pljs", "",
            )
            val one = entry(sourceOne)
            val two = entry(sourceTwo)
            val oneArtifact = PluginArtifactIdentity(id, sourceOne.id, "1", sourceOne.trustedFingerprints.single())
            val twoArtifact = PluginArtifactIdentity(id, sourceTwo.id, "1", sourceTwo.trustedFingerprints.single())
            val configA = """{"owner":"A-$nonce"}"""
            val configB = """{"owner":"B-$nonce"}"""
            val online = AtomicBoolean(false)
            val rejectMirror = AtomicBoolean(false)
            val mirrorDownloads = java.util.concurrent.atomic.AtomicInteger()
            val archives = mapOf(one.downloadUrl to markerA, two.downloadUrl to markerB).mapValues { (_, marker) ->
                instrumentation.context.assets.open("signing/$marker.pljs").use { it.readBytes() }
            }
            PluginPublicTransport.get = { url ->
                if (url == two.downloadUrl && rejectMirror.get()) mirrorDownloads.incrementAndGet()
                archives[url] ?: run {
                    val badMirror = rejectMirror.get() && url == connection.catalogUrl("third-party")
                    check(online.get() && (badMirror || !rejectMirror.get() && url == sourceOne.catalogUrl)) { "Catalog offline" }
                    val download = if (badMirror) two.downloadUrl else one.downloadUrl
                    """{"sourceId":"${sourceOne.id}","sourceType":"THIRD_PARTY","plugins":[
                        {"id":"$id","name":"${sourceOne.id}","version":"1","contractVersion":3,
                         "type":"js","entryPoint":"main","downloadUrl":"$download","requiredCapabilities":["STORAGE"]}
                    ]}""".toByteArray()
                }
            }

            suspend fun switchTo(account: AuthSession, scope: String) {
                sync.withSessionChange { TokenStore.save(preferences, account) }
                platform.snapshots.first { it.activeScope == scope && it.accountReady }
            }
            suspend fun awaitLoaded(identity: PluginArtifactIdentity) {
                PluginRuntimeRegistry.plugins.first { plugins -> plugins.any { it.artifactIdentity == identity } }
            }
            suspend fun assertSourceTwoBlocked() {
                val artifact = checkNotNull(platform.installedPlugin(id))
                assertEquals(twoArtifact, artifact.identity)
                assertFalse(artifact.enabled)
                assertNull(artifact.configJson)
                assertNull(PluginHostConfiguration.readInstallConfig(twoArtifact))
                assertNull(PluginHostConfiguration.readInstallConfig(oneArtifact))
                assertTrue(PluginRuntimeRegistry.plugins.value.none { it.manifest.id == id })
                assertNull(recordsA.getPluginRecord(twoArtifact.dataNamespace, markerB))
            }
            val api = object : OrivaApi by MockApi() {
                override suspend fun syncPush(req: SyncPushRequest): ApiResponse<SyncPushResponse> {
                    val plugin = req.userPlugins?.singleOrNull()
                    val key = if (plugin != null) {
                        assertEquals(sourceOne.id, plugin.sourceId)
                        "userPlugin:${plugin.pluginId}"
                    } else {
                        val marker = checkNotNull(req.pluginRecords).single()
                        "pluginRecord:${marker.pluginId}:${marker.recordKey}"
                    }
                    return ApiResponse(data = SyncPushResponse(listOf(
                        SyncItemResult(key = key, ok = true, id = 1, version = 1),
                    )))
                }

                override suspend fun syncPull(): ApiResponse<SyncPullResponse> {
                    check(online.get())
                    return ApiResponse(data = SyncPullResponse(
                        plans = emptyList(), schedules = emptyList(), strategies = emptyList(),
                        userPlugins = listOf(SyncUserPluginView(id, "1", sourceOne.id, configJson = configA, syncVersion = 1)),
                    ))
                }
            }
            val client = SyncClient(api, recordsA, owner = { accountA.userId })

            try {
                platform.setSafeMode(false)
                platform.addCustomSource(registeredOne)
                if (!sameSource) platform.addCustomSource(registeredTwo)
                recordsA.saveUserPlugin(id, "1", sourceOne.id, enabled = true, configJson = configA, signerSha256 = oneArtifact.signerSha256)
                recordsB.saveUserPlugin(id, "1", sourceTwo.id, enabled = true, configJson = configB, signerSha256 = twoArtifact.signerSha256)
                sync.withSessionChange { TokenStore.changeConnection(preferences, connection) }
                switchTo(accountA, scopeA)
                platform.setGlobalEnabled(true)
                assertTrue(platform.install(one, registeredOne, enableAfterInstall = true, configJson = configA) is PluginInstallResult.Installed)
                awaitLoaded(oneArtifact)
                assertEquals("""{"config":$configA}""", recordsA.getPluginRecord(oneArtifact.dataNamespace, markerA))
                recordsA.setPluginRecord(id, "legacy", """{"old":"unbound"}""")
                val boundStorage = RoomPluginStorageProvider(context, scopeA, oneArtifact) {
                    platform.hasMatchingArtifact(scopeA, oneArtifact)
                }
                assertNull(boundStorage.get(id, "legacy"))
                assertEquals("""{"config":$configA}""", boundStorage.get(id, markerA))
                recordsA.removePluginRecord(oneArtifact.dataNamespace, markerA)
                val field = PluginFormField("field", "text", "Fixture", kotlinx.serialization.json.JsonPrimitive("default"), "change")
                val plans = PluginConfigurationStore(context)
                plans.save(scopeA, 1, oneArtifact, field, "A value")
                assertEquals("A value", plans.values(scopeA, 1, oneArtifact.copy(version = "2"), listOf(field))["field"])
                assertEquals("default", plans.values(scopeA, 1, twoArtifact, listOf(field))["field"])

                switchTo(accountB, scopeB)
                if (sameSource) {
                    platform.removeCustomSource(sourceOne.id)
                    assertThrows(IllegalArgumentException::class.java) { platform.addCustomSource(sourceTwo) }
                    assertThrows(IllegalArgumentException::class.java) { platform.addCustomSource(sourceTwo.copy(id = sourceTwo.id.uppercase())) }
                    platform.addCustomSource(registeredOne)
                }
                assertTrue(sync.installAccountPlugin(platform, two, registeredTwo, sync.captureUserPluginWriteIdentity()) is PluginInstallResult.Installed)
                awaitLoaded(twoArtifact)
                assertEquals("""{"config":$configB}""", recordsB.getPluginRecord(twoArtifact.dataNamespace, markerB))
                assertFalse(sync.changeInstalledPluginEnabled(platform, oneArtifact, false, sync.captureUserPluginWriteIdentity()))
                assertTrue(checkNotNull(platform.installedPlugin(id)).enabled)
                sync.cache.save(accountA.userId, SyncOverview(stats = StatsResponse(period = "week", continuousDays = 11)))
                sync.cache.save(accountB.userId, SyncOverview(stats = StatsResponse(period = "week", continuousDays = 22)))
                assertEquals(11, loadAssistantSnapshot(recordsA, sync, requestedDate = "", scope = scopeA).continuousDays)
                assertEquals(22, loadAssistantSnapshot(records, sync).continuousDays)
                assertThrows(IllegalStateException::class.java) {
                    CachedPluginQueries(context, boundScope = scopeA).queryToday("")
                }

                switchTo(accountA, scopeA)
                assertTrue(id in recordsA.effectiveUserPluginsSnapshot().pendingIds)
                assertSourceTwoBlocked()
                assertFalse(sync.changeInstalledPluginEnabled(platform, twoArtifact, true, sync.captureUserPluginWriteIdentity()))

                client.pushPendingRecords()
                val snapshot = recordsA.effectiveUserPluginsSnapshot()
                assertFalse(id in snapshot.pendingIds)
                // A successful push can precede a catalog outage. Use the same commit gate as pulled rows.
                val identity = sync.captureUserPluginWriteIdentity()
                suspend fun reconcile() = PluginSyncBridge.reconcilePulledUserPlugins(context, snapshot.plugins,
                    connectionProvider = { null },
                    commitIfCurrent = { row, write -> sync.withUserPluginReconciliation(row, identity, write) },
                )
                assertTrue(reconcile().containsKey(id))
                assertSourceTwoBlocked()

                online.set(true)
                client.pull()
                if (sameSource) {
                    rejectMirror.set(true)
                    checkNotNull(sync.onUserPluginsPulled).invoke(scopeA, recordsA.effectiveUserPluginsSnapshot().plugins)
                    assertEquals(1, mirrorDownloads.get())
                    assertSourceTwoBlocked()
                    rejectMirror.set(false)
                }
                checkNotNull(sync.onUserPluginsPulled).invoke(scopeA, recordsA.effectiveUserPluginsSnapshot().plugins)
                awaitLoaded(oneArtifact)
                assertEquals(oneArtifact.signerSha256, recordsA.userPlugin(id)?.signerSha256)
                assertEquals(configA, PluginHostConfiguration.readInstallConfig(oneArtifact))
                assertNull(PluginHostConfiguration.readInstallConfig(twoArtifact))
                assertEquals("""{"config":$configA}""", recordsA.getPluginRecord(oneArtifact.dataNamespace, markerA))
                assertNull(recordsA.getPluginRecord(twoArtifact.dataNamespace, markerB))
            } finally {
                platform.uninstall(id)
                platform.removeCustomSource(sourceOne.id)
                platform.removeCustomSource(sourceTwo.id)
                platform.setSafeMode(originalPlatform.safeMode)
                platform.setGlobalEnabled(originalPlatform.globalEnabled)
                PluginPublicTransport.get = originalTransport
                sync.withSessionChange {
                    preferences.updateData { original }
                    TokenStore.restore(preferences)
                }
            }
        }
    }

    @Test fun newAccountCanToggleAndReinstallWithoutUploadingPreviousAccountConfig() = runBlocking<Unit> {
        // Debug's demo transport acknowledges pushes even in airplane mode.
        assumeFalse("Build with -PORIVA_USE_MOCK=false to exercise offline persistence", com.oriva.core.api.BuildConfig.USE_MOCK)
        withTimeout(30_000) {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = instrumentation.targetContext
            val preferences = context.orivaPreferences
            val original = preferences.data.first()
            val sync = AppSync.get(context)
            val records = RecordStore(context)
            val platform = PluginPlatform.get(context)
            val originalGlobal = platform.snapshot().globalEnabled
            val originalTransport = PluginPublicTransport.get
            val connection = ConnectionConfig(
                instanceLabel = "Offline fixture",
                apiBaseUrl = "http://10.0.2.2:1/api/v1/",
                pluginsCatalogUrl = "http://10.0.2.2:1/api/v1/plugins/catalog/",
                lanAllowed = true,
            )
            val id = "late-load-fixture"
            val secret = "private-A-${UUID.randomUUID()}"
            val privateConfig = """{"accountSpecific":"$secret"}"""
            val manifest = PluginManifest(id, "Late load", "1", 2, "main", "official", PluginSourceType.OFFICIAL,
                requiredCapabilities = setOf(PluginCapability.QUERY_PLAN), type = PluginType.JS)
            val artifactIdentity = PluginArtifactIdentity(id, "official", "1", PluginTrustAnchors.fingerprintsBySource.getValue("official").single())
            val entry = PluginCatalogEntry(manifest, "https://example.com/late.pljs", "")
            val archive = instrumentation.context.assets.open("late-load-fixture.pljs").use { it.readBytes() }
            PluginPublicTransport.get = { archive }
            val nonce = System.nanoTime() and 0xfffffff
            val accountA = AuthSession("fixture-A", 18_900_000_000L + nonce, 1, signedIn = true)
            val accountB = AuthSession("fixture-B", 18_100_000_000L + nonce, 1, signedIn = true)
            val scopeA = "${connection.instanceId}\n${accountA.userId}"
            val scopeB = "${connection.instanceId}\n${accountB.userId}"
            val recordsA = records.forScope(scopeA)
            val recordsB = records.forScope(scopeB)

            suspend fun awaitProjection(scope: String) {
                platform.snapshots.first { it.activeScope == scope && it.accountReady }
            }

            try {
                recordsA.saveUserPlugin(id, "1", "official", enabled = true, configJson = privateConfig)
                sync.withSessionChange {
                    TokenStore.changeConnection(preferences, connection)
                    TokenStore.save(preferences, accountA)
                }
                awaitProjection(scopeA)
                platform.setGlobalEnabled(false)
                assertTrue(platform.install(entry, enableAfterInstall = true, configJson = privateConfig) is PluginInstallResult.Installed)
                assertEquals(privateConfig, PluginHostConfiguration.readInstallConfig(artifactIdentity))
                val devicePrefs = context.getSharedPreferences("oriva_plugins", android.content.Context.MODE_PRIVATE)
                val artifact = checkNotNull(devicePrefs.getString("plugin.$id", null))
                assertFalse(artifact.contains(secret))
                assertFalse(artifact.contains("configJson"))
                val oldStorage = RoomPluginStorageProvider(context, scopeA, artifactIdentity) { platform.hasMatchingArtifact(scopeA, artifactIdentity) }
                val aIdentity = sync.captureUserPluginWriteIdentity()
                sync.withUserPluginWriteIdentity(aIdentity) {
                    platform.setPluginConfigJson(artifactIdentity, "invalid-config") {
                        sync.recordUserPluginChangePersistent(id, "1", "official", enabled = true,
                            configJson = "invalid-config", identity = aIdentity)
                    }
                }
                assertEquals(privateConfig, sync.userPlugin(id, aIdentity)?.configJson)
                assertNotNull(sync.pluginWriteError.value)

                sync.withSessionChange { TokenStore.save(preferences, accountB) }
                assertNull(platform.readInstallConfig(scopeA, artifactIdentity))
                assertNull(PluginHostConfiguration.readInstallConfig(artifactIdentity))
                awaitProjection(scopeB)
                assertTrue(runCatching { oldStorage.set(id, "stale", privateConfig) }.isFailure)
                assertNull(recordsB.getPluginRecord(id, "stale"))
                assertNull(sync.pluginWriteError.value)
                assertNull(recordsB.userPlugin(id))
                assertFalse(checkNotNull(platform.installedPlugin(id)).enabled)
                assertNull(platform.installedPlugin(id)?.configJson)
                assertFalse(platform.setPluginConfigJson(artifactIdentity, privateConfig, expectedScope = scopeA))

                val identity = sync.captureUserPluginWriteIdentity()
                assertTrue(sync.changeInstalledPluginEnabled(platform, artifactIdentity, true, identity))
                assertNull(sync.userPlugin(id, identity)?.configJson)
                assertTrue(sync.changeInstalledPluginEnabled(platform, artifactIdentity, false, identity))
                assertNull(sync.userPlugin(id, identity)?.configJson)
                assertTrue(sync.installAccountPlugin(platform, entry, null, identity) is PluginInstallResult.Installed)
                assertTrue(checkNotNull(sync.userPlugin(id, identity)).enabled)
                assertNull(recordsB.userPlugin(id)?.configJson)
                assertNull(platform.installedPlugin(id)?.configJson)
                assertNull(PluginHostConfiguration.readInstallConfig(artifactIdentity))
                val pending = recordsB.pending().single { it.type == "user_plugin_upsert" }
                assertFalse(pending.payload.orEmpty().contains(secret))
                assertNull(Json.decodeFromString<UserPluginPendingUpsert>(checkNotNull(pending.payload)).item.configJson)

                val uploaded = mutableListOf<SyncUserPluginItem>()
                var connected = false
                val api = object : OrivaApi by MockApi() {
                    override suspend fun syncPush(req: SyncPushRequest): ApiResponse<SyncPushResponse> {
                        if (!connected) throw java.io.IOException("offline fixture")
                        val item = checkNotNull(req.userPlugins).single()
                        uploaded += item
                        return ApiResponse(data = SyncPushResponse(listOf(
                            SyncItemResult(key = "userPlugin:$id", ok = true, id = 1, version = 1),
                        )))
                    }
                }
                val client = SyncClient(api, recordsB, owner = { accountB.userId })
                assertTrue(runCatching { client.pushPendingRecords() }.isFailure)
                assertEquals(pending.id, recordsB.pending().single { it.type == "user_plugin_upsert" }.id)
                connected = true
                client.pushPendingRecords()
                assertNull(uploaded.single().configJson)
                assertTrue(recordsB.pending().isEmpty())
                assertEquals(privateConfig, recordsA.userPlugin(id)?.configJson)
                sync.withSessionChange { TokenStore.save(preferences, accountA) }
                awaitProjection(scopeA)
                assertEquals(privateConfig, platform.readInstallConfig(scopeA, artifactIdentity))
            } finally {
                platform.uninstall(id)
                platform.setGlobalEnabled(originalGlobal)
                PluginPublicTransport.get = originalTransport
                sync.withSessionChange {
                    preferences.updateData { original }
                    TokenStore.restore(preferences)
                }
            }
        }
    }
}
