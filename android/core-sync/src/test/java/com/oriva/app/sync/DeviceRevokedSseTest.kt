package com.oriva.app.sync

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import com.oriva.app.api.AuthSession
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.api.ConnectionStore
import com.oriva.app.api.SseEventClient
import com.oriva.app.api.TokenStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DeviceRevokedSseTest {

    private fun withTempStore(block: suspend (DataStore<Preferences>) -> Unit) = runBlocking {
        val root = File("build/device-revoked-sse-tests").apply { mkdirs() }
        val dir = Files.createTempDirectory(root.toPath(), "oriva-sse").toFile()
        val file = File(dir, "test.preferences_pb")
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer, producePath = { file.absolutePath.toPath() }),
            scope = CoroutineScope(Dispatchers.IO + job),
        )
        try {
            block(store)
        } finally {
            val cleanFile = File(dir, "clean.preferences_pb")
            val cleanStore = PreferenceDataStoreFactory.create(
                storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer, producePath = { cleanFile.absolutePath.toPath() }),
                scope = CoroutineScope(Dispatchers.IO + job),
            )
            ConnectionStore.restore(cleanStore)
            TokenStore.restore(cleanStore)
            job.cancelAndJoin()
            dir.deleteRecursively()
        }
    }

    @Test
    fun deviceRevokedForDifferentDeviceRefreshesWithoutSigningOut() = withTempStore { store ->
        val config = ConnectionConfig(
            instanceLabel = "Server",
            apiBaseUrl = "https://oriva.example.com/api/v1/",
            pluginsCatalogUrl = "https://oriva.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        TokenStore.restore(store)
        TokenStore.changeConnection(store, config)
        TokenStore.save(store, AuthSession("tok-10", userId = 1L, deviceId = 10L, signedIn = true), provisional = false)

        val sseJson = Json { ignoreUnknownKeys = true }
        val deviceRevokedState = MutableStateFlow(false)
        var signedOutTriggered = false
        var refreshed = false

        val otherRevokedFrame = SseEventClient.SseFrame(
            id = "evt_1",
            event = "device.revoked",
            data = """{"type":"device.revoked","payload":{"revokedDeviceId":20,"reason":"UNBOUND_BY_USER"}}""",
        )

        val action = processDeviceRevokedFrame(
            frame = otherRevokedFrame,
            json = sseJson,
            myDeviceId = TokenStore.deviceId,
            onSelfRevoked = {
                signedOutTriggered = true
                deviceRevokedState.value = true
            },
            onOtherDeviceRevoked = {
                refreshed = true
            },
        )

        assertEquals(DeviceRevokedAction.OTHER_DEVICE_REVOKED, action)
        assertFalse(signedOutTriggered)
        assertTrue(refreshed)
        assertFalse(deviceRevokedState.value)
        assertTrue(TokenStore.hasSession)
        assertFalse(TokenStore.state.value.signedOut)
        assertEquals(10L, TokenStore.deviceId)
    }

    @Test
    fun deviceRevokedForMatchingDeviceSignsOutAndSetsRevokedState() = withTempStore { store ->
        val config = ConnectionConfig(
            instanceLabel = "Server",
            apiBaseUrl = "https://oriva.example.com/api/v1/",
            pluginsCatalogUrl = "https://oriva.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        TokenStore.restore(store)
        TokenStore.changeConnection(store, config)
        TokenStore.save(store, AuthSession("tok-10", userId = 1L, deviceId = 10L, signedIn = true), provisional = false)

        val sseJson = Json { ignoreUnknownKeys = true }
        val deviceRevokedState = MutableStateFlow(false)
        var refreshed = false
        val epoch = TokenStore.currentFenceEpoch()

        val selfRevokedFrame = SseEventClient.SseFrame(
            id = null,
            event = "device.revoked",
            data = """{"revokedDeviceId":10,"reason":"UNBOUND_BY_USER"}""",
        )

        val action = processDeviceRevokedFrame(
            frame = selfRevokedFrame,
            json = sseJson,
            myDeviceId = TokenStore.deviceId,
            onSelfRevoked = {
                deviceRevokedState.value = runBlocking { TokenStore.signOutIfMatches(store, "tok-10", 10L, epoch) }
            },
            onOtherDeviceRevoked = {
                refreshed = true
            },
        )

        assertEquals(DeviceRevokedAction.SELF_REVOKED, action)
        assertFalse(refreshed)
        assertTrue(deviceRevokedState.value)
        assertFalse(TokenStore.hasSession)
        assertTrue(TokenStore.state.value.signedOut)
    }

    @Test
    fun delayedRevocationLeavesReplacementSessionSignedIn() = withTempStore { store ->
        val config = ConnectionConfig(
            instanceLabel = "Server",
            apiBaseUrl = "https://oriva.example.com/api/v1/",
            pluginsCatalogUrl = "https://oriva.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        TokenStore.restore(store)
        TokenStore.changeConnection(store, config)
        TokenStore.save(store, AuthSession("old-token", userId = 1L, deviceId = 10L, signedIn = true))
        val oldEpoch = TokenStore.currentFenceEpoch()
        val deliverRevocation = CompletableDeferred<Unit>()
        val result = CoroutineScope(kotlin.coroutines.coroutineContext).async {
            deliverRevocation.await()
            TokenStore.signOutIfMatches(store, "old-token", 10L, oldEpoch)
        }

        TokenStore.save(store, AuthSession("new-token", userId = 1L, deviceId = 20L, signedIn = true))
        deliverRevocation.complete(Unit)

        assertFalse(result.await())
        assertFalse(TokenStore.signOutIfMatches(store, "new-token", 10L, oldEpoch))
        assertFalse(TokenStore.signOutIfMatches(store, "new-token", 20L, oldEpoch - 1))
        TokenStore.restore(store)
        assertEquals("new-token", TokenStore.token)
        assertEquals(20L, TokenStore.deviceId)
        assertFalse(TokenStore.state.value.signedOut)
    }
}
