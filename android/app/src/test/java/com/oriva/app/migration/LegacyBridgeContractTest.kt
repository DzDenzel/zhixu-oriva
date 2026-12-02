package com.oriva.app.migration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LegacyBridgeContractTest {
    @Test
    fun roundTripsSnapshotPayloadPreservingNullableAndCountFields() {
        val original = LegacyBridgeSnapshot(
            schemaVersion = LegacyBridgeContract.SCHEMA_VERSION,
            sourcePackage = LegacyBridgeContract.LEGACY_PACKAGE,
            versionName = "2.6.0-bridge",
            versionCode = 9L,
            exportedAtMs = 1796198400000L,
            instanceLabel = "我的知序",
            apiBaseUrl = "http://127.0.0.1:18080/api/v1/",
            pluginsCatalogUrl = "http://127.0.0.1:18080/api/v1/plugins/catalog/",
            lanAllowed = true,
            token = "jwt-sample-token",
            userId = 42L,
            deviceId = 7L,
            guestUserId = null,
            signedIn = true,
            pendingRecordCount = 2,
            planCount = 5,
            journalCount = 8,
            pluginCount = 1,
        )
        val decoded = LegacyBridgeSnapshot.decodeOrNull(original.encode())
        assertNotNull(decoded)
        assertEquals(original, decoded)
    }

    @Test
    fun rejectsBlankAndUnsupportedVersions() {
        assertNull(LegacyBridgeSnapshot.decodeOrNull(null))
        assertNull(LegacyBridgeSnapshot.decodeOrNull("  "))
        assertNull(LegacyBridgeSnapshot.decodeOrNull("{}"))
        assertNull(LegacyBridgeSnapshot.decodeOrNull("""{"schemaVersion":0}"""))
    }

    @Test
    fun producesConsistentSha256HexDigest() {
        val digest = LegacyBridgeContract.sha256Hex("oriva".toByteArray(Charsets.UTF_8))
        assertEquals(64, digest.length)
        assertEquals(digest, LegacyBridgeContract.sha256Hex("oriva".toByteArray(Charsets.UTF_8)))
    }
}
