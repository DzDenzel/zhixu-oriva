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
import com.oriva.app.record.UserPluginPendingUpsert
import com.oriva.app.sync.AppSync
import com.oriva.app.sync.SyncClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class UserPluginOutboxInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun oldDisableReceiptRebasesAndSendsTheNewEnable() = pushDuringLocalWrite(uninstall = false)

    @Test fun oldUninstallReceiptRebasesAndSendsTheReinstall() = pushDuringLocalWrite(uninstall = true)

    @Test fun matchingConflictDuringASecondToggleKeepsAAndAnIndependentFailureKeepsB() =
        pushDuringLocalWrite(uninstall = false, matchingConflict = true)

    private fun pushDuringLocalWrite(uninstall: Boolean, matchingConflict: Boolean = false) = runBlocking<Unit> {
        withTimeout(15_000) {
            val name = "user-plugin-${UUID.randomUUID()}.db"
            val db = Room.databaseBuilder(context, OrivaDatabase::class.java, name).build()
            val store = RecordStore(db, { "instance\n147" })
            val receiptBlocked = CompletableDeferred<Unit>()
            val releaseReceipt = CompletableDeferred<Unit>()
            val nextSent = CompletableDeferred<SyncUserPluginItem>()
            val releaseNext = CompletableDeferred<Unit>()
            val requests = mutableListOf<SyncUserPluginItem>()
            try {
                store.saveSnapshots(emptyList(), emptyList(), userPlugins = listOf(
                    SyncUserPluginView("plugin-a", "1.0", "official", syncVersion = 7, configJson = """{"old":true}"""),
                ))
                store.saveUserPlugin("plugin-a", "1.0", "official", enabled = false, deleted = uninstall)
                if (matchingConflict) store.saveUserPlugin("plugin-b", "1.0", "official", enabled = true)
                val originallyQueued = store.pending().first()
                val api = object : OrivaApi by MockApi() {
                    override suspend fun syncPush(req: SyncPushRequest): ApiResponse<SyncPushResponse> {
                        val item = checkNotNull(req.userPlugins).single()
                        requests += item
                        return when {
                            item.pluginId == "plugin-b" -> ApiResponse(code = 1700)
                            requests.first() === item -> {
                                receiptBlocked.complete(Unit)
                                releaseReceipt.await()
                                if (matchingConflict) ApiResponse(code = 1409) else success(item, 8)
                            }
                            else -> {
                                nextSent.complete(item)
                                releaseNext.await()
                                success(item, 9)
                            }
                        }
                    }

                    override suspend fun syncPull() = ApiResponse(data = SyncPullResponse(
                        emptyList(), emptyList(), emptyList(), userPlugins = listOf(
                            SyncUserPluginView("plugin-a", "1.0", "official", enabled = false,
                                syncVersion = 8, configJson = """{"old":true}"""),
                        ),
                    ))
                }
                val client = SyncClient(api, store, owner = { 147 })
                val upload = async { runCatching { client.pushPendingRecords() } }
                receiptBlocked.await()
                store.saveUserPlugin("plugin-a", if (uninstall) "2.0" else "1.0", "official",
                    enabled = true, configJson = """{"latest":true}""")
                val successor = store.pending().first()
                assertEquals(originallyQueued.id, successor.id)
                assertTrue(decode(successor.payload).mutationSeq > decode(originallyQueued.payload).mutationSeq)
                releaseReceipt.complete(Unit)
                val transmitted = nextSent.await()
                assertEquals(8L, transmitted.baseVersion)
                assertTrue(transmitted.enabled)
                assertFalse(transmitted.deleted)
                assertEquals("""{"latest":true}""", transmitted.configJson)
                assertEquals(successor.id, store.pending().first { decode(it.payload).item.pluginId == "plugin-a" }.id)
                val during = checkNotNull(store.userPlugin("plugin-a"))
                assertEquals(8L, during.syncVersion)
                assertTrue(during.enabled && during.synced)
                releaseNext.complete(Unit)
                assertEquals(matchingConflict, upload.await().isFailure)
                db.close()
                val reopened = Room.databaseBuilder(context, OrivaDatabase::class.java, name).build()
                try {
                    val reader = RecordStore(reopened, { "instance\n147" })
                    val final = checkNotNull(reader.userPlugin("plugin-a"))
                    assertEquals(9L, final.syncVersion)
                    assertEquals(if (uninstall) "2.0" else "1.0", final.pluginVersion)
                    assertTrue(final.enabled && !final.deleted)
                    assertEquals(if (matchingConflict) listOf("plugin-b") else emptyList<String>(),
                        reader.pending().map { decode(it.payload).item.pluginId })
                } finally {
                    reopened.close()
                }
                assertEquals(if (matchingConflict) listOf("plugin-a", "plugin-b", "plugin-a")
                    else listOf("plugin-a", "plugin-a"), requests.map { it.pluginId })
            } finally {
                db.close()
                context.deleteDatabase(name)
            }
        }
    }

    @Test
    fun intentQueuedDuringSessionChangeDoesNotWriteTheNewAccountOrConnection() = runBlocking<Unit> {
        withTimeout(20_000) {
            val sync = AppSync.get(context)
            val preferences = context.orivaPreferences
            val original = preferences.data.first()
            val records = RecordStore(context)
            val pluginId = "scope-fixture-${UUID.randomUUID()}"
            val first = ConnectionConfig(
                instanceLabel = "Test instance",
                apiBaseUrl = "http://10.0.2.2:1/api/v1/",
                pluginsCatalogUrl = "http://10.0.2.2:1/api/v1/plugins/catalog/",
                lanAllowed = true,
            )
            fun account(user: Long) = AuthSession("fixture-token-$user", user, 1, signedIn = true)
            try {
                sync.withSessionChange {
                    TokenStore.changeConnection(preferences, first)
                    TokenStore.save(preferences, account(8_014_701))
                }
                val old = sync.captureUserPluginWriteIdentity()
                suspend fun queueAcross(change: suspend () -> Unit) {
                    val transitionStarted = CompletableDeferred<Unit>()
                    val proceed = CompletableDeferred<Unit>()
                    val transition = async {
                        sync.withSessionChange {
                            transitionStarted.complete(Unit)
                            proceed.await()
                            change()
                        }
                    }
                    transitionStarted.await()
                    val pending = sync.recordUserPluginChangePersistent(
                        pluginId, "1.0", "official", enabled = true, configJson = """{"private":true}""",
                    )
                    proceed.complete(Unit)
                    transition.await()
                    assertTrue(runCatching { pending.await() }.exceptionOrNull() is IllegalStateException)
                    assertNull(records.userPlugin(pluginId))
                    assertFalse(records.effectiveUserPluginsSnapshot().pendingIds.contains(pluginId))
                }

                queueAcross { TokenStore.save(preferences, account(8_014_702)) }
                assertNotEquals(old.scope, sync.currentDataScope())
                val accountScope = sync.currentDataScope()
                queueAcross { TokenStore.changeConnection(preferences, first.copy(instanceLabel = "Renamed instance")) }
                assertEquals(accountScope, sync.currentDataScope())
                assertNull(records.forScope(old.scope).userPlugin(pluginId))
                assertFalse(records.forScope(old.scope).effectiveUserPluginsSnapshot().pendingIds.contains(pluginId))
            } finally {
                sync.withSessionChange {
                    preferences.updateData { original }
                    TokenStore.restore(preferences)
                }
            }
        }
    }

    private fun success(item: SyncUserPluginItem, version: Long) =
        ApiResponse(data = SyncPushResponse(listOf(
            SyncItemResult(key = "userPlugin:${item.pluginId}", ok = true, id = 1, version = version),
        )))

    private fun decode(payload: String?) = Json.decodeFromString<UserPluginPendingUpsert>(checkNotNull(payload))
}
