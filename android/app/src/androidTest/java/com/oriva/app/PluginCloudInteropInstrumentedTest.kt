package com.oriva.app

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.oriva.app.api.AuthSession
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.api.OrivaApi
import com.oriva.app.api.TokenStore
import com.oriva.app.api.dto.*
import com.oriva.app.api.mock.MockApi
import com.oriva.app.api.orivaPreferences
import com.oriva.app.record.OrivaDatabase
import com.oriva.app.record.RecordStore
import com.oriva.app.sync.AppSync
import com.oriva.app.sync.SyncClient
import com.oriva.feature.settings.confirmLocalPluginSettings
import com.oriva.feature.settings.dismissPendingCloudPlugin
import com.oriva.feature.settings.installAccountPlugin
import com.oriva.plugin.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test

class PluginCloudInteropInstrumentedTest {
    @Test fun differentDevicesKeepTheirOwnCustomSignerAuthorization() = checkCustomPull(hasPin = true)

    @Test fun explicitlyInstallingAfterAnUnprovedCloudPullDoesNotInheritConfiguration() = checkCustomPull(hasPin = false)

    private fun checkCustomPull(hasPin: Boolean) = onAccount("signer-isolation-fixture") { fixture ->
        val (records, scope, sync, platform) = fixture
        val context = fixture.context
        val id = "signer-isolation-fixture"
        val source = CustomPluginSource("signer-isolation-source", "Signer test", "https://example.com/test/catalog.json",
            trustedFingerprints = setOf(SIGNER_ONE, SIGNER_TWO))
        val manifest = PluginManifest(id, "Signer isolation", "1", 3, "main", source.id, PluginSourceType.THIRD_PARTY,
            setOf(PluginCapability.STORAGE), type = PluginType.JS)
        val entry = PluginCatalogEntry(manifest, "https://example.com/test/signer-two.pljs", "")
        val artifact = PluginArtifactIdentity(id, source.id, "1", SIGNER_TWO)
        val archive = InstrumentationRegistry.getInstrumentation().context.assets
            .open("signing/signer-two.pljs").use { it.readBytes() }
        PluginPublicTransport.get = { url -> check(url == entry.downloadUrl); archive }
        platform.setSafeMode(false)
        platform.setGlobalEnabled(true)
        platform.addCustomSource(source)
        val dbA = Room.inMemoryDatabaseBuilder(context, OrivaDatabase::class.java).build()
        try {
            val recordsA = RecordStore(dbA, { scope })
            val cloud = FixtureCloud()
            val deviceA = SyncClient(cloud, recordsA)
            val deviceB = SyncClient(cloud, records)
            val identity = sync.captureUserPluginWriteIdentity()
            val configB = """{"owner":"B"}"""
            if (hasPin) {
                assertTrue(platform.install(entry, source, enableAfterInstall = true, configJson = configB,
                    expectedSignerSha256 = SIGNER_TWO) is PluginInstallResult.Installed)
                records.saveUserPlugin(id, "1", source.id, true, configB, signerSha256 = SIGNER_TWO)
                awaitPlugin(artifact)
                deviceB.pushPendingRecords()
                assertTrue(records.effectiveUserPluginsSnapshot().pendingIds.isEmpty())
            }
            val enabledA = !hasPin
            recordsA.saveUserPlugin(id, "2", source.id, enabledA, """{"owner":"A"}""", signerSha256 = SIGNER_ONE)
            deviceA.pushPendingRecords()
            assertEquals("""{"owner":"A"}""", cloud.plugin?.configJson)
            assertEquals(enabledA, cloud.plugin!!.enabled)
            deviceB.pull()
            val pulled = checkNotNull(records.userPlugin(id))
            assertTrue(pulled.cloudUpdateNeedsApproval)
            assertEquals(cloud.plugin!!.syncVersion, pulled.syncVersion)
            checkNotNull(sync.onUserPluginsPulled).invoke(scope, records.effectiveUserPluginsSnapshot().plugins)
            if (hasPin) {
                awaitPlugin(artifact)
                assertEquals(SIGNER_TWO, pulled.signerSha256)
                assertEquals("1", pulled.pluginVersion)
                assertTrue(pulled.enabled)
                assertEquals(configB, PluginHostConfiguration.readInstallConfig(artifact))
                assertEquals("""{"config":$configB}""", records.getPluginRecord(artifact.dataNamespace, "signer-two"))
                assertTrue(checkNotNull(platform.installedPlugin(id)).cloudUpdateNeedsApproval)
                assertTrue(sync.confirmLocalPluginSettings(platform, artifact, identity))
                assertFalse(checkNotNull(platform.installedPlugin(id)).cloudUpdateNeedsApproval)
                assertFalse(checkNotNull(sync.userPlugin(id, identity)).cloudUpdateNeedsApproval)
                deviceB.pushPendingRecords()
                assertEquals("1", cloud.plugin?.pluginVersion)
                assertTrue(cloud.plugin!!.enabled)
                assertEquals(configB, cloud.plugin?.configJson)
                deviceB.pull()
                assertFalse(checkNotNull(records.userPlugin(id)).cloudUpdateNeedsApproval)
            } else {
                assertNull(pulled.signerSha256)
                assertFalse(pulled.enabled)
                assertNull(pulled.configJson)
                assertNull(PluginHostConfiguration.readInstallConfig(artifact))
                assertTrue(PluginRuntimeRegistry.plugins.value.none { it.manifest.id == id })
                assertTrue(platform.snapshot().pendingCloudApprovals.any {
                    it.pluginId == id && it.sourceId == source.id && it.version == "2"
                })
                assertTrue(sync.installAccountPlugin(platform, entry, source, identity) is PluginInstallResult.Installed)
                awaitPlugin(artifact)
                assertNull(PluginHostConfiguration.readInstallConfig(artifact))
                assertEquals("""{"config":null}""", records.getPluginRecord(artifact.dataNamespace, "signer-two"))
                assertEquals(SIGNER_TWO, sync.userPlugin(id, identity)?.signerSha256)
                assertFalse(checkNotNull(platform.installedPlugin(id)).cloudUpdateNeedsApproval)
                assertFalse(checkNotNull(sync.userPlugin(id, identity)).cloudUpdateNeedsApproval)
                assertTrue(platform.snapshot().pendingCloudApprovals.none { it.pluginId == id })
            }
            deviceB.pushPendingRecords()
            cloud.plugin = SyncUserPluginView(id, "2", source.id, configJson = """{"owner":"A"}""",
                deleted = true, syncVersion = cloud.plugin!!.syncVersion + 1)
            deviceB.pull()
            checkNotNull(sync.onUserPluginsPulled).invoke(scope, records.effectiveUserPluginsSnapshot().plugins)
            val tombstone = checkNotNull(records.userPlugin(id))
            assertTrue(tombstone.deleted)
            assertNull(tombstone.signerSha256)
            assertNull(tombstone.configJson)
            assertNull(PluginHostConfiguration.readInstallConfig(artifact))
        } finally {
            dbA.close()
            platform.removeCustomSource(source.id)
        }
    }

    @Test fun dismissingUnprovedCloudPluginRemovesPendingNoticeWithoutLoading() = onAccount("signer-isolation-fixture") { fixture ->
        val (records, scope, sync, platform) = fixture
        val id = "signer-isolation-fixture"
        val cloud = FixtureCloud().apply {
            plugin = SyncUserPluginView(id, "2", "custom-cloud-only", enabled = true,
                configJson = """{"owner":"A"}""", syncVersion = 4L)
        }
        SyncClient(cloud, records).pull()
        checkNotNull(sync.onUserPluginsPulled).invoke(scope, records.effectiveUserPluginsSnapshot().plugins)
        assertTrue(platform.snapshot().pendingCloudApprovals.any {
            it.pluginId == id && it.sourceId == "custom-cloud-only" && it.version == "2"
        })
        val identity = sync.captureUserPluginWriteIdentity()
        assertTrue(sync.dismissPendingCloudPlugin(platform, id, "2", "custom-cloud-only", identity))
        assertTrue(platform.snapshot().pendingCloudApprovals.none { it.pluginId == id })
        assertTrue(checkNotNull(sync.userPlugin(id, identity)).deleted)
    }

    @Test fun signedBuiltInUsesWebRecordsAndHistoricalPlanValuesWhileCustomDataStaysSeparate() =
        onAccount("late-load-fixture") { fixture ->
            val (records, scope, _, platform) = fixture
            val id = "late-load-fixture"
            val manifest = PluginManifest(id, "Late load", "1", 2, "main", "official", PluginSourceType.OFFICIAL,
                setOf(PluginCapability.QUERY_PLAN), type = PluginType.JS)
            val artifact = PluginArtifactIdentity(id, "official", "1", PluginTrustAnchors.fingerprintsBySource.getValue("official").single())
            val thirdPartyBuiltIn = PluginArtifactIdentity(id, "third-party", "1",
                PluginTrustAnchors.fingerprintsBySource.getValue("third-party").single())
            val communityBuiltIn = PluginArtifactIdentity(id, "oriva-community-examples", "1",
                PluginTrustAnchors.fingerprintsBySource.getValue("oriva-community-examples").single())
            val mismatchedOfficial = artifact.copy(signerSha256 = SIGNER_TWO)
            val customArtifact = artifact.copy(sourceId = "custom-test", signerSha256 = SIGNER_TWO)
            assertEquals(id, thirdPartyBuiltIn.dataNamespace)
            assertEquals(id, communityBuiltIn.dataNamespace)
            assertTrue(mismatchedOfficial.dataNamespace.startsWith("artifact-v1-"))
            assertTrue(customArtifact.dataNamespace.startsWith("artifact-v1-"))
            val archive = InstrumentationRegistry.getInstrumentation().context.assets
                .open("late-load-fixture.pljs").use { it.readBytes() }
            PluginPublicTransport.get = { archive }
            platform.setGlobalEnabled(false)
            records.setPluginRecord(id, "legacy-local", """{"writer":"old-android"}""")
            assertTrue(platform.install(PluginCatalogEntry(manifest, "https://example.com/test/official.pljs", ""),
                enableAfterInstall = true) is PluginInstallResult.Installed)
            val official = RoomPluginStorageProvider(fixture.context, scope, artifact) {
                platform.hasMatchingArtifact(scope, artifact)
            }
            // Exercise the host namespace independently of package loading with a distinct approved identity.
            val custom = RoomPluginStorageProvider(fixture.context, scope, customArtifact) { true }
            val cloud = FixtureCloud().apply {
                kv[id to "web"] = SyncPluginRecordView(id, "web", """{"writer":"web"}""", version = 1)
            }
            val client = SyncClient(cloud, records)
            client.pull()
            assertEquals(id, artifact.dataNamespace)
            assertEquals("""{"writer":"old-android"}""", official.get(id, "legacy-local"))
            assertEquals("""{"writer":"web"}""", official.get(id, "web"))
            assertNull(custom.get(id, "legacy-local"))
            assertNull(custom.get(id, "web"))
            custom.set(id, "web", """{"writer":"custom"}""")
            official.set(id, "android", """{"writer":"android"}""")
            client.pushPendingRecords()
            assertEquals("""{"writer":"web"}""", cloud.kv[id to "web"]?.payloadJson)
            assertEquals("""{"writer":"android"}""", cloud.kv[id to "android"]?.payloadJson)
            assertEquals("""{"writer":"custom"}""", cloud.kv[customArtifact.dataNamespace to "web"]?.payloadJson)
            assertEquals(setOf("legacy-local", "web", "android"), official.list(id, null).map { it.first }.toSet())
            assertNull(custom.get(id, "android"))
            assertEquals("""{"writer":"web"}""", official.get(id, "web"))
            official.remove(id, "web")
            client.pushPendingRecords()
            assertTrue(cloud.kv[id to "web"]?.deleted == true)

            val plans = PluginConfigurationStore(fixture.context)
            val field = PluginFormField("field", "text", "Fixture", JsonPrimitive("default"), "change")
            plans.save(scope, 3, id, field, "historical")
            assertEquals("historical", plans.values(scope, 3, artifact, listOf(field))["field"])
            assertEquals("default", plans.values(scope, 3, customArtifact, listOf(field))["field"])
            plans.save(scope, 3, customArtifact, field, "custom")
            assertEquals("historical", plans.values(scope, 3, artifact, listOf(field))["field"])
        }

    @Test fun staleApprovalConfirmAndDismissRejectWhenCloudProjectionChangesSourceOrVersion() =
        onAccount("signer-isolation-fixture") { fixture ->
            val (records, scope, sync, platform) = fixture
            val id = "signer-isolation-fixture"
            val source = CustomPluginSource(
                "signer-isolation-source",
                "Signer test",
                "https://example.com/test/catalog.json",
                trustedFingerprints = setOf(SIGNER_ONE, SIGNER_TWO),
            )
            val manifest = PluginManifest(
                id, "Signer isolation", "1", 3, "main", source.id, PluginSourceType.THIRD_PARTY,
                setOf(PluginCapability.STORAGE), type = PluginType.JS,
            )
            val entry = PluginCatalogEntry(manifest, "https://example.com/test/signer-two.pljs", "")
            val artifact = PluginArtifactIdentity(id, source.id, "1", SIGNER_TWO)
            val archive = InstrumentationRegistry.getInstrumentation().context.assets
                .open("signing/signer-two.pljs").use { it.readBytes() }
            PluginPublicTransport.get = { url -> check(url == entry.downloadUrl); archive }
            platform.setSafeMode(false)
            platform.setGlobalEnabled(false)
            platform.addCustomSource(source)
            try {
                // 1. Pending cloud row without installed artifact: dismiss must reject if source/version drifted.
                val cloud = FixtureCloud().apply {
                    plugin = SyncUserPluginView(id, "2", "custom-a", enabled = true, configJson = """{"v":2}""", syncVersion = 4L)
                }
                val client = SyncClient(cloud, records)
                client.pull()
                checkNotNull(sync.onUserPluginsPulled).invoke(scope, records.effectiveUserPluginsSnapshot().plugins)
                val staleIdentity = sync.captureUserPluginWriteIdentity()

                cloud.plugin = SyncUserPluginView(id, "3", "custom-b", enabled = true, configJson = """{"v":3}""", syncVersion = 5L)
                client.pull()
                // Even before platform catches up, Room check prevents stale dismissal; and after projection, both reject.
                assertFalse(sync.dismissPendingCloudPlugin(platform, id, "2", "custom-a", staleIdentity))
                checkNotNull(sync.onUserPluginsPulled).invoke(scope, records.effectiveUserPluginsSnapshot().plugins)
                assertFalse(sync.dismissPendingCloudPlugin(platform, id, "2", "custom-a", staleIdentity))
                val currentPending = checkNotNull(records.userPlugin(id))
                assertFalse(currentPending.deleted)
                assertEquals("custom-b", currentPending.sourceId)
                assertEquals("3", currentPending.pluginVersion)
                assertTrue(currentPending.cloudUpdateNeedsApproval)
                assertTrue(sync.dismissPendingCloudPlugin(platform, id, "3", "custom-b", staleIdentity))

                // 2. Installed pinned artifact: confirm must reject drifted identity and repeated confirmation.
                assertTrue(platform.install(entry, source, enableAfterInstall = true, configJson = """{"owner":"B"}""",
                    expectedSignerSha256 = SIGNER_TWO) is PluginInstallResult.Installed)
                records.saveUserPlugin(id, "1", source.id, true, """{"owner":"B"}""", signerSha256 = SIGNER_TWO)
                SyncClient(FixtureCloud(), records).pushPendingRecords()
                cloud.plugin = SyncUserPluginView(id, "2", source.id, enabled = false, configJson = """{"owner":"A"}""", syncVersion = 9L)
                client.pull()
                checkNotNull(sync.onUserPluginsPulled).invoke(scope, records.effectiveUserPluginsSnapshot().plugins)
                val approvalIdentity = sync.captureUserPluginWriteIdentity()
                assertFalse(sync.confirmLocalPluginSettings(platform, artifact.copy(version = "2"), approvalIdentity))
                assertFalse(sync.confirmLocalPluginSettings(platform, artifact.copy(sourceId = "other"), approvalIdentity))
                assertTrue(checkNotNull(records.userPlugin(id)).cloudUpdateNeedsApproval)
                assertTrue(sync.confirmLocalPluginSettings(platform, artifact, approvalIdentity))
                assertFalse(checkNotNull(sync.userPlugin(id, approvalIdentity)).cloudUpdateNeedsApproval)
                // Second confirmation after approval cleared must be rejected cleanly.
                assertFalse(sync.confirmLocalPluginSettings(platform, artifact, approvalIdentity))
            } finally {
                platform.removeCustomSource(source.id)
            }
        }

    @Test fun concurrentInboundMergeBetweenApprovalCheckAndRoomCommitRejectsDismissAndConfirmWithoutStaleOutbox() =
        onAccount("signer-isolation-fixture") { fixture ->
            val (records, scope, sync, platform) = fixture
            val id = "signer-isolation-fixture"
            val source = CustomPluginSource(
                "signer-isolation-source",
                "Signer test",
                "https://example.com/test/catalog.json",
                trustedFingerprints = setOf(SIGNER_ONE, SIGNER_TWO),
            )
            val manifest = PluginManifest(
                id, "Signer isolation", "1", 3, "main", source.id, PluginSourceType.THIRD_PARTY,
                setOf(PluginCapability.STORAGE), type = PluginType.JS,
            )
            val entry = PluginCatalogEntry(manifest, "https://example.com/test/signer-two.pljs", "")
            val archive = InstrumentationRegistry.getInstrumentation().context.assets
                .open("signing/signer-two.pljs").use { it.readBytes() }
            PluginPublicTransport.get = { url -> check(url == entry.downloadUrl); archive }
            platform.setSafeMode(false)
            platform.setGlobalEnabled(false)
            platform.addCustomSource(source)
            try {
                // 1. Dismiss race: saveSnapshots commits newer unproved cloud row after approval check, before Room CAS.
                val cloud = FixtureCloud().apply {
                    plugin = SyncUserPluginView(id, "2", "custom-a", enabled = true, configJson = """{"v":2}""", syncVersion = 4L)
                }
                val client = SyncClient(cloud, records)
                client.pull()
                checkNotNull(sync.onUserPluginsPulled).invoke(scope, records.effectiveUserPluginsSnapshot().plugins)
                val dismissIdentity = sync.captureUserPluginWriteIdentity()
                val seenPending = platform.snapshot().pendingCloudApprovals.single { it.pluginId == id }
                assertEquals("custom-a", seenPending.sourceId)
                assertEquals("2", seenPending.version)
                assertEquals(4L, seenPending.syncVersion)

                sync.beforeApprovalRoomWrite = {
                    sync.beforeApprovalRoomWrite = null
                    cloud.plugin = SyncUserPluginView(id, "3", "custom-b", enabled = true, configJson = """{"v":3}""", syncVersion = 5L)
                    client.pull()
                }
                assertFalse(
                    sync.dismissPendingCloudPlugin(
                        platform = platform,
                        pluginId = seenPending.pluginId,
                        version = seenPending.version,
                        sourceId = seenPending.sourceId,
                        identity = dismissIdentity,
                        expectedSignerSha256 = seenPending.signerSha256,
                        expectedSyncVersion = seenPending.syncVersion,
                    ),
                )
                assertTrue(records.pending().none { it.type == "user_plugin_upsert" })
                val preservedPendingRow = checkNotNull(records.userPlugin(id))
                assertFalse(preservedPendingRow.deleted)
                assertEquals("custom-b", preservedPendingRow.sourceId)
                assertEquals("3", preservedPendingRow.pluginVersion)
                assertEquals(5L, preservedPendingRow.syncVersion)
                assertTrue(preservedPendingRow.cloudUpdateNeedsApproval)
                val refreshedPending = platform.snapshot().pendingCloudApprovals.single { it.pluginId == id }
                assertEquals("custom-b", refreshedPending.sourceId)
                assertEquals("3", refreshedPending.version)
                assertEquals(5L, refreshedPending.syncVersion)
                assertTrue(
                    sync.dismissPendingCloudPlugin(
                        platform = platform,
                        pluginId = refreshedPending.pluginId,
                        version = refreshedPending.version,
                        sourceId = refreshedPending.sourceId,
                        identity = dismissIdentity,
                        expectedSignerSha256 = refreshedPending.signerSha256,
                        expectedSyncVersion = refreshedPending.syncVersion,
                    ),
                )
                SyncClient(FixtureCloud(), records).pushPendingRecords()
                assertTrue(records.pending().none { it.type == "user_plugin_upsert" })

                // 2. Confirm race (newer revision + inbound tombstone): saveSnapshots commits before Room CAS.
                assertTrue(
                    platform.install(
                        entry,
                        source,
                        enableAfterInstall = true,
                        configJson = """{"owner":"B"}""",
                        expectedSignerSha256 = SIGNER_TWO,
                    ) is PluginInstallResult.Installed,
                )
                records.saveUserPlugin(id, "1", source.id, true, """{"owner":"B"}""", signerSha256 = SIGNER_TWO)
                SyncClient(FixtureCloud(), records).pushPendingRecords()
                assertTrue(records.pending().none { it.type == "user_plugin_upsert" })

                cloud.plugin = SyncUserPluginView(id, "2", source.id, enabled = false, configJson = """{"owner":"A1"}""", syncVersion = 8L)
                client.pull()
                checkNotNull(sync.onUserPluginsPulled).invoke(scope, records.effectiveUserPluginsSnapshot().plugins)
                val confirmIdentity = sync.captureUserPluginWriteIdentity()
                val seenInstalled = checkNotNull(platform.installedPlugin(id))
                assertTrue(seenInstalled.cloudUpdateNeedsApproval)
                assertEquals(8L, seenInstalled.syncVersion)

                sync.beforeApprovalRoomWrite = {
                    sync.beforeApprovalRoomWrite = null
                    cloud.plugin = SyncUserPluginView(id, "3", source.id, enabled = false, configJson = """{"owner":"A2"}""", syncVersion = 9L)
                    client.pull()
                }
                assertFalse(
                    sync.confirmLocalPluginSettings(
                        platform = platform,
                        artifact = seenInstalled.identity,
                        identity = confirmIdentity,
                        expectedSyncVersion = seenInstalled.syncVersion,
                    ),
                )
                assertTrue(records.pending().none { it.type == "user_plugin_upsert" })
                val afterRevisionPull = checkNotNull(records.userPlugin(id))
                assertEquals(9L, afterRevisionPull.syncVersion)
                assertTrue(afterRevisionPull.cloudUpdateNeedsApproval)
                val refreshedInstalled = checkNotNull(platform.installedPlugin(id))
                assertTrue(refreshedInstalled.cloudUpdateNeedsApproval)
                assertEquals(9L, refreshedInstalled.syncVersion)

                // 2b. Confirm race when inbound tombstone arrives right before Room CAS.
                sync.beforeApprovalRoomWrite = {
                    sync.beforeApprovalRoomWrite = null
                    cloud.plugin = SyncUserPluginView(id, "3", source.id, deleted = true, syncVersion = 10L)
                    client.pull()
                }
                assertFalse(
                    sync.confirmLocalPluginSettings(
                        platform = platform,
                        artifact = refreshedInstalled.identity,
                        identity = confirmIdentity,
                        expectedSyncVersion = refreshedInstalled.syncVersion,
                    ),
                )
                assertTrue(records.pending().none { it.type == "user_plugin_upsert" })
                val tombstone = checkNotNull(records.userPlugin(id))
                assertTrue(tombstone.deleted)
                assertEquals(10L, tombstone.syncVersion)
                assertNull(tombstone.signerSha256)
                assertFalse(tombstone.cloudUpdateNeedsApproval)
                val afterTombstoneInstalled = checkNotNull(platform.installedPlugin(id))
                assertFalse(afterTombstoneInstalled.signerAuthorized)
                assertFalse(afterTombstoneInstalled.enabled)
                assertFalse(afterTombstoneInstalled.cloudUpdateNeedsApproval)
            } finally {
                sync.beforeApprovalRoomWrite = null
                platform.removeCustomSource(source.id)
            }
        }

    @Test fun autoRepairPreservesProjectedSyncVersionSoFirstConfirmSucceedsWithoutRefresh() =
        onAccount("signer-isolation-fixture") { fixture ->
            val (records, scope, sync, platform) = fixture
            val id = "signer-isolation-fixture"
            val source = CustomPluginSource(
                "signer-isolation-source",
                "Signer test",
                "https://example.com/test/catalog.json",
                trustedFingerprints = setOf(SIGNER_ONE, SIGNER_TWO),
            )
            val manifest = PluginManifest(
                id, "Signer isolation", "1", 3, "main", source.id, PluginSourceType.THIRD_PARTY,
                setOf(PluginCapability.STORAGE), type = PluginType.JS,
            )
            val entry = PluginCatalogEntry(manifest, "https://example.com/test/signer-two.pljs", "")
            val artifact = PluginArtifactIdentity(id, source.id, "1", SIGNER_TWO)
            val archive = InstrumentationRegistry.getInstrumentation().context.assets
                .open("signing/signer-two.pljs").use { it.readBytes() }
            PluginPublicTransport.get = { url ->
                when (url) {
                    entry.downloadUrl -> archive
                    source.catalogUrl -> """{"sourceId":"${source.id}","sourceType":"THIRD_PARTY","plugins":[
                        {"id":"$id","name":"Signer isolation","version":"1","contractVersion":3,
                         "type":"js","entryPoint":"main","downloadUrl":"${entry.downloadUrl}","requiredCapabilities":["STORAGE"]}
                    ]}""".toByteArray()
                    else -> error("unexpected $url")
                }
            }
            platform.setSafeMode(false)
            platform.setGlobalEnabled(true)
            platform.addCustomSource(source)
            try {
                val configB = """{"owner":"B"}"""
                assertTrue(
                    platform.install(
                        entry,
                        source,
                        enableAfterInstall = true,
                        configJson = configB,
                        expectedSignerSha256 = SIGNER_TWO,
                    ) is PluginInstallResult.Installed,
                )
                awaitPlugin(artifact)
                records.saveUserPlugin(id, "1", source.id, true, configB, signerSha256 = SIGNER_TWO)
                val cloud = FixtureCloud()
                val client = SyncClient(cloud, records)
                client.pushPendingRecords()
                assertTrue(records.pending().none { it.type == "user_plugin_upsert" })

                // Remote update flags cloudUpdateNeedsApproval=true with non-zero syncVersion=8.
                cloud.plugin = SyncUserPluginView(id, "2", source.id, enabled = false, configJson = """{"owner":"A"}""", syncVersion = 8L)
                client.pull()
                assertTrue(java.io.File(checkNotNull(platform.installedPlugin(id)).path).delete())

                // Reconciliation triggers auto-repair (!localInstall) and must retain syncVersion=8L.
                checkNotNull(sync.onUserPluginsPulled).invoke(scope, records.effectiveUserPluginsSnapshot().plugins)
                awaitPlugin(artifact)
                val repaired = checkNotNull(platform.installedPlugin(id))
                assertTrue(repaired.cloudUpdateNeedsApproval)
                assertEquals(8L, repaired.syncVersion)

                val identity = sync.captureUserPluginWriteIdentity()
                assertTrue(
                    sync.confirmLocalPluginSettings(
                        platform = platform,
                        artifact = repaired.identity,
                        identity = identity,
                        expectedSyncVersion = repaired.syncVersion,
                    ),
                )
                assertFalse(checkNotNull(platform.installedPlugin(id)).cloudUpdateNeedsApproval)
                assertFalse(checkNotNull(records.userPlugin(id)).cloudUpdateNeedsApproval)
                assertTrue(records.pending().any { it.type == "user_plugin_upsert" })
            } finally {
                platform.removeCustomSource(source.id)
            }
        }

    @Test fun concurrentRemoveCustomSourceAfterApprovalPrecheckStillCommitsRoomAndNotifiesUploadWithoutTrustingPlugin() =
        onAccount("signer-isolation-fixture") { fixture ->
            val (records, scope, sync, platform) = fixture
            val id = "signer-isolation-fixture"
            val source = CustomPluginSource(
                "signer-isolation-source",
                "Signer test",
                "https://example.com/test/catalog.json",
                trustedFingerprints = setOf(SIGNER_ONE, SIGNER_TWO),
            )
            val manifest = PluginManifest(
                id, "Signer isolation", "1", 3, "main", source.id, PluginSourceType.THIRD_PARTY,
                setOf(PluginCapability.STORAGE), type = PluginType.JS,
            )
            val entry = PluginCatalogEntry(manifest, "https://example.com/test/signer-two.pljs", "")
            val artifact = PluginArtifactIdentity(id, source.id, "1", SIGNER_TWO)
            val archive = InstrumentationRegistry.getInstrumentation().context.assets
                .open("signing/signer-two.pljs").use { it.readBytes() }
            PluginPublicTransport.get = { url -> check(url == entry.downloadUrl); archive }
            platform.setSafeMode(false)
            platform.setGlobalEnabled(true)
            platform.addCustomSource(source)
            try {
                val configB = """{"owner":"B"}"""
                assertTrue(
                    platform.install(
                        entry,
                        source,
                        enableAfterInstall = true,
                        configJson = configB,
                        expectedSignerSha256 = SIGNER_TWO,
                    ) is PluginInstallResult.Installed,
                )
                awaitPlugin(artifact)
                records.saveUserPlugin(id, "1", source.id, true, configB, signerSha256 = SIGNER_TWO)
                val cloud = FixtureCloud()
                val client = SyncClient(cloud, records)
                client.pushPendingRecords()

                cloud.plugin = SyncUserPluginView(id, "2", source.id, enabled = false, configJson = """{"owner":"A"}""", syncVersion = 8L)
                client.pull()
                checkNotNull(sync.onUserPluginsPulled).invoke(scope, records.effectiveUserPluginsSnapshot().plugins)
                val seen = checkNotNull(platform.installedPlugin(id))
                assertTrue(seen.cloudUpdateNeedsApproval)
                assertEquals(8L, seen.syncVersion)

                val identity = sync.captureUserPluginWriteIdentity()
                sync.coordinator.clearError()
                sync.beforeApprovalRoomWrite = {
                    sync.beforeApprovalRoomWrite = null
                    platform.removeCustomSource(source.id)
                }

                assertTrue(
                    sync.confirmLocalPluginSettings(
                        platform = platform,
                        artifact = seen.identity,
                        identity = identity,
                        expectedSyncVersion = seen.syncVersion,
                    ),
                )
                assertFalse(checkNotNull(records.userPlugin(id)).cloudUpdateNeedsApproval)
                assertTrue(records.pending().any { it.type == "user_plugin_upsert" })
                assertTrue(sync.coordinator.state.value.error?.startsWith("未同步，已保留本机数据") == true)

                val refreshed = checkNotNull(platform.installedPlugin(id))
                assertFalse(refreshed.cloudUpdateNeedsApproval)
                kotlinx.coroutines.delay(250)
                assertTrue(PluginRuntimeRegistry.plugins.value.none { it.manifest.id == id })
                assertNull(platform.readInstallConfig(scope, seen.identity))
                assertFalse(platform.hasMatchingArtifact(scope, seen.identity))
            } finally {
                sync.beforeApprovalRoomWrite = null
                platform.removeCustomSource(source.id)
            }
        }

    @Test fun migratingPoisonedV14CustomRowBlocksOfflineProjectionAndSameValuePull() =
        onAccount("signer-isolation-fixture") { fixture ->
            val (_, baseScope, _, platform) = fixture
            val context = fixture.context
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val id = "signer-isolation-fixture"
            val source = CustomPluginSource(
                "signer-isolation-source",
                "Signer test",
                "https://example.com/test/catalog.json",
                trustedFingerprints = setOf(SIGNER_ONE, SIGNER_TWO),
            )
            val manifest = PluginManifest(
                id, "Signer isolation", "1", 3, "main", source.id, PluginSourceType.THIRD_PARTY,
                setOf(PluginCapability.STORAGE), type = PluginType.JS,
            )
            val entry = PluginCatalogEntry(manifest, "https://example.com/test/signer-two.pljs", "")
            val artifact = PluginArtifactIdentity(id, source.id, "1", SIGNER_TWO)
            val archive = instrumentation.context.assets.open("signing/signer-two.pljs").use { it.readBytes() }
            PluginPublicTransport.get = { url -> check(url == entry.downloadUrl); archive }
            platform.setSafeMode(false)
            platform.setGlobalEnabled(true)
            platform.addCustomSource(source)
            assertTrue(
                platform.install(entry, source, enableAfterInstall = false, configJson = null, expectedSignerSha256 = SIGNER_TWO)
                    is PluginInstallResult.Installed,
            )

            val v14Scope = "$baseScope#v14-poisoned"
            val dbName = "v14-poisoned-migration-${java.util.UUID.randomUUID()}.db"
            val poisonedConfig = """{"poisonedFrom":"C1"}"""
            val legacy = context.openOrCreateDatabase(dbName, 0, null)
            try {
                val entities = instrumentation.context.assets
                    .open("com.oriva.app.record.OrivaDatabase/14.json")
                    .bufferedReader().use { org.json.JSONObject(it.readText()) }
                    .getJSONObject("database").getJSONArray("entities")
                for (i in 0 until entities.length()) {
                    val entity = entities.getJSONObject(i)
                    val table = entity.getString("tableName")
                    legacy.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                    val indices = entity.getJSONArray("indices")
                    for (j in 0 until indices.length()) {
                        legacy.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                }
                legacy.execSQL(
                    "INSERT INTO user_plugins (scope, pluginId, pluginVersion, sourceId, enabled, configJson, syncVersion, deleted, synced, signerSha256) VALUES (?, ?, '1', ?, 1, ?, 6, 0, 1, ?)",
                    arrayOf(v14Scope, id, source.id, poisonedConfig, SIGNER_TWO),
                )
                legacy.version = 14
            } finally {
                legacy.close()
            }

            val migratedDb = Room.databaseBuilder(context, OrivaDatabase::class.java, dbName).build()
            try {
                val migratedRecords = RecordStore(migratedDb, { v14Scope })
                val migratedRow = checkNotNull(migratedRecords.userPlugin(id))
                assertFalse(migratedRow.enabled)
                assertNull(migratedRow.configJson)
                assertNull(migratedRow.signerSha256)
                assertTrue(migratedRow.cloudUpdateNeedsApproval)
                assertEquals(6L, migratedRow.syncVersion)

                // First offline projection: must neither load C2 nor expose poisoned configJson.
                PluginPublicTransport.get = { error("offline") }
                platform.setActiveScope(v14Scope)
                val epoch = checkNotNull(platform.accountProjectionEpoch(v14Scope))
                val offlineSnapshot = migratedRecords.effectiveUserPluginsSnapshot()
                platform.projectAccount(v14Scope, epoch, offlineSnapshot.plugins.associate { it.pluginId to it.toPluginAccountState() })
                platform.snapshots.first { it.activeScope == v14Scope && it.accountReady }
                val offlineFailures = PluginSyncBridge.reconcilePulledUserPlugins(
                    context = context,
                    effectivePlugins = offlineSnapshot.plugins,
                    connectionProvider = { null },
                    commitIfCurrent = { _, write -> write() },
                )
                kotlinx.coroutines.delay(200)
                assertTrue(offlineFailures.containsKey(id))
                assertTrue(PluginRuntimeRegistry.plugins.value.none { it.manifest.id == id })
                assertNull(platform.readInstallConfig(v14Scope, artifact))
                assertNull(PluginHostConfiguration.readInstallConfig(artifact))
                assertNull(migratedRecords.getPluginRecord(artifact.dataNamespace, "signer-two"))
                val offlineInstalled = checkNotNull(platform.installedPlugin(id))
                assertFalse(offlineInstalled.enabled)
                assertNull(offlineInstalled.configJson)
                assertTrue(offlineInstalled.cloudUpdateNeedsApproval)
                assertFalse(offlineInstalled.signerAuthorized)

                // Subsequent same-value remote pull must remain unapproved and inactive.
                val sameValueCloud = FixtureCloud().apply {
                    plugin = SyncUserPluginView(id, "1", source.id, enabled = true, configJson = poisonedConfig, syncVersion = 6L, deleted = false)
                }
                SyncClient(sameValueCloud, migratedRecords).pull()
                val afterPullRow = checkNotNull(migratedRecords.userPlugin(id))
                assertFalse(afterPullRow.enabled)
                assertNull(afterPullRow.configJson)
                assertNull(afterPullRow.signerSha256)
                assertTrue(afterPullRow.cloudUpdateNeedsApproval)

                val pullFailures = PluginSyncBridge.reconcilePulledUserPlugins(
                    context = context,
                    effectivePlugins = migratedRecords.effectiveUserPluginsSnapshot().plugins,
                    connectionProvider = { null },
                    commitIfCurrent = { _, write -> write() },
                )
                assertTrue(pullFailures.containsKey(id))
                assertTrue(PluginRuntimeRegistry.plugins.value.none { it.manifest.id == id })
                assertNull(platform.readInstallConfig(v14Scope, artifact))
                assertNull(migratedRecords.getPluginRecord(artifact.dataNamespace, "signer-two"))
                val pullInstalled = checkNotNull(platform.installedPlugin(id))
                assertFalse(pullInstalled.enabled)
                assertNull(pullInstalled.configJson)
                assertTrue(pullInstalled.cloudUpdateNeedsApproval)
                assertFalse(pullInstalled.signerAuthorized)
            } finally {
                platform.removeCustomSource(source.id)
                migratedDb.close()
                context.deleteDatabase(dbName)
            }
        }

    private data class DeviceFixture(
        val records: RecordStore, val scope: String, val sync: AppSync, val platform: PluginPlatform,
        val context: android.content.Context,
    )

    private fun onAccount(pluginId: String, verify: suspend (DeviceFixture) -> Unit) = runBlocking<Unit> {
        assumeFalse(com.oriva.core.api.BuildConfig.USE_MOCK)
        withTimeout(30_000) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val preferences = context.orivaPreferences
            val original = preferences.data.first()
            val platform = PluginPlatform.get(context)
            val oldPlatform = platform.snapshot()
            val oldTransport = PluginPublicTransport.get
            val sync = AppSync.get(context)
            val account = AuthSession("interop-fixture", 28_000_000_000L + (System.nanoTime() and 0xfffffff), 1, signedIn = true)
            val connection = ConnectionConfig(
                instanceLabel = "Fixture",
                apiBaseUrl = "http://10.0.2.2:1/api/v1/",
                pluginsCatalogUrl = "http://10.0.2.2:1/api/v1/plugins/catalog/",
                lanAllowed = true,
            )
            val scope = "${connection.instanceId}\n${account.userId}"
            try {
                sync.withSessionChange {
                    TokenStore.changeConnection(preferences, connection)
                    TokenStore.save(preferences, account)
                }
                platform.snapshots.first { it.activeScope == scope && it.accountReady }
                verify(DeviceFixture(RecordStore(context).forScope(scope), scope, sync, platform, context))
            } finally {
                platform.uninstall(pluginId)
                platform.setGlobalEnabled(oldPlatform.globalEnabled)
                platform.setSafeMode(oldPlatform.safeMode)
                PluginPublicTransport.get = oldTransport
                sync.withSessionChange {
                    preferences.updateData { original }
                    TokenStore.restore(preferences)
                }
            }
        }
    }

    private suspend fun awaitPlugin(artifact: PluginArtifactIdentity) {
        PluginRuntimeRegistry.plugins.first { it.any { loaded -> loaded.artifactIdentity == artifact } }
    }

    private class FixtureCloud : OrivaApi by MockApi() {
        var plugin: SyncUserPluginView? = null
        val kv = mutableMapOf<Pair<String, String>, SyncPluginRecordView>()

        override suspend fun syncPush(req: SyncPushRequest): ApiResponse<SyncPushResponse> {
            val results = req.userPlugins.orEmpty().map { sent ->
                val version = (plugin?.syncVersion ?: 0) + 1
                plugin = SyncUserPluginView(sent.pluginId, sent.pluginVersion, sent.sourceId, sent.enabled,
                    sent.configJson, version, sent.deleted)
                SyncItemResult("userPlugin:${sent.pluginId}", ok = true, id = 1, version = version)
            } + req.pluginRecords.orEmpty().map { sent ->
                val key = sent.pluginId to sent.recordKey
                val version = (kv[key]?.version ?: 0) + 1
                kv[key] = SyncPluginRecordView(sent.pluginId, sent.recordKey, sent.payloadJson, version, sent.deleted)
                SyncItemResult("pluginRecord:${sent.pluginId}:${sent.recordKey}", ok = true, id = 1, version = version)
            }
            return ApiResponse(data = SyncPushResponse(results))
        }

        override suspend fun syncPull() = ApiResponse(data = SyncPullResponse(
            plans = emptyList(), strategies = emptyList(), schedules = emptyList(),
            userPlugins = listOfNotNull(plugin), pluginRecords = kv.values.toList(),
        ))
    }

    companion object {
        private const val SIGNER_ONE = "10:BE:EA:48:DF:83:B6:F2:4B:60:04:84:FB:76:B6:11:05:DE:15:16:19:EF:04:14:41:19:7B:D7:0D:BD:B1:B9"
        private const val SIGNER_TWO = "9E:F2:5D:86:1C:6F:56:A7:3D:49:49:10:66:28:7C:72:CA:8C:01:52:36:20:AC:33:CE:81:C4:5B:24:E4:1D:4B"
    }
}
