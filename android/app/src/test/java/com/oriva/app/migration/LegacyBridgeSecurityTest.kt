package com.oriva.app.migration

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import com.oriva.app.api.ConnectionStore
import com.oriva.app.api.TokenStore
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

class LegacyBridgeSecurityTest {

    @Test
    fun verifyBridgeCallerRequiresBothExactPackageAndSignature() {
        // Matching signature from wrong package (shared UID attack) must fail.
        var rejected = false
        try {
            verifyBridgeCaller(
                callingUid = 10042,
                myUid = 10001,
                callingPackage = "com.evil.shareduid",
                callerPackages = arrayOf("com.evil.shareduid", "com.oriva.app"),
                signatureMatches = { true },
            )
        } catch (_: SecurityException) {
            rejected = true
        }
        assertTrue(rejected)

        // UID without com.oriva.app even with matching signature must fail.
        rejected = false
        try {
            verifyBridgeCaller(
                callingUid = 10042,
                myUid = 10001,
                callingPackage = null,
                callerPackages = arrayOf("com.other.signed"),
                signatureMatches = { true },
            )
        } catch (_: SecurityException) {
            rejected = true
        }
        assertTrue(rejected)

        // Exact package with mismatched signature must fail.
        rejected = false
        try {
            verifyBridgeCaller(
                callingUid = 10042,
                myUid = 10001,
                callingPackage = "com.oriva.app",
                callerPackages = arrayOf("com.oriva.app"),
                signatureMatches = { false },
            )
        } catch (_: SecurityException) {
            rejected = true
        }
        assertTrue(rejected)

        // Exact package com.oriva.app with matching signature succeeds.
        verifyBridgeCaller(
            callingUid = 10042,
            myUid = 10001,
            callingPackage = "com.oriva.app",
            callerPackages = arrayOf("com.oriva.app"),
            signatureMatches = { it == "com.oriva.app" },
        )

        // Same UID with null callingPackage or wrong package MUST NOT bypass caller verification.
        rejected = false
        try {
            verifyBridgeCaller(
                callingUid = 10001,
                myUid = 10001,
                callingPackage = null,
                callerPackages = arrayOf("com.oriva.app"),
                signatureMatches = { true },
            )
        } catch (_: SecurityException) {
            rejected = true
        }
        assertTrue(rejected)

        // Multi-package shared-UID caller is rejected even if callingPackage claims com.oriva.app.
        rejected = false
        try {
            verifyBridgeCaller(
                callingUid = 10042,
                myUid = 10001,
                callingPackage = "com.oriva.app",
                callerPackages = arrayOf("com.oriva.app", "com.evil.cohabitant"),
                signatureMatches = { true },
            )
        } catch (_: SecurityException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun bridgeImportTransfersConnectionOnlyWithoutBearerTokenAndTracksConsumptionDurably() = runBlocking {
        val testRoot = File("build/bridge-tests").apply { mkdirs() }
        val directory = Files.createTempDirectory(testRoot.toPath(), "oriva-bridge").toFile()
        val file = File(directory, "test.preferences_pb")
        val job = SupervisorJob()
        val store: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer, producePath = { file.absolutePath.toPath() }),
            scope = CoroutineScope(Dispatchers.IO + job),
        )
        try {
            TokenStore.restore(store)
            // Failed invalid import does NOT mark bridgeMigratedAtKey.
            val badSnapshot = LegacyBridgeSnapshot(
                sourcePackage = "com.planlock.app",
                apiBaseUrl = "http://public.example.com/api/v1/",
                lanAllowed = false,
                token = "stolen-bearer-token",
                userId = 7L,
                deviceId = 9L,
                signedIn = true,
            )
            val failed = LegacyMigrationManager.importFromBridge(store, badSnapshot)
            assertTrue(failed.isFailure)
            assertFalse(LegacyMigrationManager.wasBridgeImported(store))

            // Valid import imports connection config, ignores any bearer token, and commits consumption.
            val validSnapshot = LegacyBridgeSnapshot(
                sourcePackage = "com.planlock.app",
                instanceLabel = "书房节点",
                apiBaseUrl = "https://oriva.example.com/api/v1/",
                pluginsCatalogUrl = "https://oriva.example.com/api/v1/plugins/catalog/",
                lanAllowed = false,
                token = "legacy-token-should-not-transfer",
                userId = 7L,
                deviceId = 9L,
                signedIn = true,
                planCount = 3,
                journalCount = 2,
                pluginCount = 1,
            )
            val ok = LegacyMigrationManager.importFromBridge(store, validSnapshot, nowMs = { 123456L })
            assertTrue(ok.isSuccess)
            assertTrue(LegacyMigrationManager.wasBridgeImported(store))
            assertEquals("https://oriva.example.com/api/v1/", ConnectionStore.state.value.instanceId)
            assertFalse(TokenStore.hasSession)
            assertFalse(TokenStore.signedIn)

            // Re-importing after durable consumption is blocked.
            val replay = LegacyMigrationManager.importFromBridge(store, validSnapshot, nowMs = { 123457L })
            assertTrue(replay.isFailure)
        } finally {
            job.cancelAndJoin()
            directory.deleteRecursively()
        }
    }
}
