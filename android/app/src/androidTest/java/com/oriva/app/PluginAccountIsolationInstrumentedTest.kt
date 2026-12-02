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

class PluginAccountIsolationInstrumentedTest {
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
                assertEquals(privateConfig, PluginHostConfiguration.readInstallConfig(manifest))
                val devicePrefs = context.getSharedPreferences("oriva_plugins", android.content.Context.MODE_PRIVATE)
                val artifact = checkNotNull(devicePrefs.getString("plugin.$id", null))
                assertFalse(artifact.contains(secret))
                assertFalse(artifact.contains("configJson"))
                val oldStorage = RoomPluginStorageProvider(context, scopeA)
                val aIdentity = sync.captureUserPluginWriteIdentity()
                sync.withUserPluginWriteIdentity(aIdentity) {
                    platform.setPluginConfigJson(id, "invalid-config") {
                        sync.recordUserPluginChangePersistent(id, "1", "official", enabled = true,
                            configJson = "invalid-config", identity = aIdentity)
                    }
                }
                assertEquals(privateConfig, sync.userPlugin(id, aIdentity)?.configJson)
                assertNotNull(sync.pluginWriteError.value)

                sync.withSessionChange { TokenStore.save(preferences, accountB) }
                assertNull(platform.readInstallConfig(scopeA, id))
                assertNull(PluginHostConfiguration.readInstallConfig(manifest))
                awaitProjection(scopeB)
                assertTrue(runCatching { oldStorage.set(id, "stale", privateConfig) }.isFailure)
                assertNull(recordsB.getPluginRecord(id, "stale"))
                assertNull(sync.pluginWriteError.value)
                assertNull(recordsB.userPlugin(id))
                assertFalse(checkNotNull(platform.installedPlugin(id)).enabled)
                assertNull(platform.installedPlugin(id)?.configJson)
                assertFalse(platform.setPluginConfigJson(id, privateConfig, expectedScope = scopeA))

                val identity = sync.captureUserPluginWriteIdentity()
                assertTrue(sync.changeInstalledPluginEnabled(platform, id, true, identity))
                assertNull(sync.userPlugin(id, identity)?.configJson)
                assertTrue(sync.changeInstalledPluginEnabled(platform, id, false, identity))
                assertNull(sync.userPlugin(id, identity)?.configJson)
                assertTrue(sync.installAccountPlugin(platform, entry, null, identity) is PluginInstallResult.Installed)
                assertTrue(checkNotNull(sync.userPlugin(id, identity)).enabled)
                assertNull(recordsB.userPlugin(id)?.configJson)
                assertNull(platform.installedPlugin(id)?.configJson)
                assertNull(PluginHostConfiguration.readInstallConfig(manifest))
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
                assertEquals(privateConfig, platform.readInstallConfig(scopeA, id))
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
