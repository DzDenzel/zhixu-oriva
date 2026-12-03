package com.oriva.app.sync

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import com.oriva.app.api.AuthSession
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.api.ConnectionStore
import com.oriva.app.api.TokenStore
import com.oriva.app.api.dto.ApiResponse
import com.oriva.app.api.dto.InstanceIdentityResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class AppSyncSecurityTest {

    private fun generateP256PublicKeyBase64(): String {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        return Base64.getEncoder().encodeToString(gen.generateKeyPair().public.encoded)
    }

    private fun withTempStore(block: suspend (DataStore<Preferences>) -> Unit) = runBlocking {
        val root = File("build/appsync-security-tests").apply { mkdirs() }
        val dir = Files.createTempDirectory(root.toPath(), "oriva-sync-sec").toFile()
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
    fun verifyIdentityFailsClosedOnNetworkErrorOrInvalidKeyAndPreservesPriorPinnedNamespace() = withTempStore { store ->
        val configA = ConnectionConfig(
            instanceLabel = "Server A",
            apiBaseUrl = "https://a.example.com/api/v1/",
            pluginsCatalogUrl = "https://a.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        val pubA = generateP256PublicKeyBase64()
        val pubB = generateP256PublicKeyBase64()
        val uuidA = "11111111-1111-4111-8111-111111111111"

        TokenStore.restore(store)
        TokenStore.changeConnection(store, configA)
        TokenStore.save(store, AuthSession("tok-a", 10L, 1L, signedIn = true), provisional = true)
        verifyAndEnrollInstanceIdentity(
            store = store,
            expectedConnection = ConnectionStore.state.value,
            fetchIdentity = { ApiResponse(0, "ok", InstanceIdentityResponse(uuidA, pubA)) },
            migrateScope = { _, _ -> },
        )
        val nsA = requireNotNull(ConnectionStore.state.value.namespaceId)
        assertTrue(TokenStore.canSync)
        assertEquals("$nsA\n10", TokenStore.state.value.dataScope)

        // Switch to connection B in provisional quarantine; transient identity fetch failure MUST fail closed!
        val configB = ConnectionConfig(
            instanceLabel = "Server B",
            apiBaseUrl = "https://b.example.com/api/v1/",
            pluginsCatalogUrl = "https://b.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        TokenStore.changeConnection(store, configB)
        TokenStore.save(store, AuthSession("tok-b", 10L, 2L, signedIn = true), provisional = true)
        assertFalse(TokenStore.canSync)
        assertTrue(TokenStore.state.value.dataScope.startsWith("quarantine:"))

        var threwOnIo = false
        try {
            verifyAndEnrollInstanceIdentity(
                store = store,
                expectedConnection = ConnectionStore.state.value,
                fetchIdentity = { throw java.io.IOException("timeout") },
                migrateScope = { _, _ -> error("Must not migrate on failure") },
            )
        } catch (_: java.io.IOException) {
            threwOnIo = true
        }
        assertTrue(threwOnIo)
        assertFalse(TokenStore.canSync)

        // Blank key / non-zero code / malformed key MUST fail closed with SecurityException!
        for (badResp in listOf(
            ApiResponse<InstanceIdentityResponse>(500, "err", null),
            ApiResponse(0, "ok", InstanceIdentityResponse(instanceId = uuidA, relocationPublicKey = "")),
            ApiResponse(0, "ok", InstanceIdentityResponse(instanceId = uuidA, relocationPublicKey = "not-ec-p256")),
        )) {
            var secEx = false
            try {
                verifyAndEnrollInstanceIdentity(
                    store = store,
                    expectedConnection = ConnectionStore.state.value,
                    fetchIdentity = { badResp },
                    migrateScope = { _, _ -> error("Must not migrate on bad identity") },
                )
            } catch (_: SecurityException) {
                secEx = true
            }
            assertTrue(secEx)
        }

        TokenStore.clearProvisionalSession(store)
        assertFalse(TokenStore.hasSession)

        // Returning to configA still preserves nsA's pinned trust and detects mismatching key!
        TokenStore.changeConnection(store, configA)
        TokenStore.save(store, AuthSession("tok-a2", 10L, 1L, signedIn = true), provisional = true)
        var mismatchCleared = false
        var threwMismatch = false
        try {
            verifyAndEnrollInstanceIdentity(
                store = store,
                expectedConnection = ConnectionStore.state.value,
                fetchIdentity = { ApiResponse(0, "ok", InstanceIdentityResponse(uuidA, pubB)) },
                migrateScope = { _, _ -> error("Must not migrate on mismatch") },
                onMismatchCleared = { mismatchCleared = true },
            )
        } catch (_: SecurityException) {
            threwMismatch = true
        }
        assertTrue(threwMismatch)
        assertTrue(mismatchCleared)
        assertFalse(TokenStore.hasSession)
        assertFalse(TokenStore.canSync)
    }
}
