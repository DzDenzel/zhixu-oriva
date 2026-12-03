package com.oriva.app.api

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class RelocationVerifierTest {

    private val verifier = RelocationVerifier()

    private fun generateP256KeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        return gen.generateKeyPair()
    }

    private fun signProof(
        pair: KeyPair,
        instanceId: String,
        canonicalOrigin: String,
        nonce: String = "nonce-123",
        issuedAt: String = "2026-12-04T04:00:00Z",
        expiresAt: String = "2026-12-04T04:15:00Z",
        protocolVersion: Int = 1,
    ): RelocationProofDocument {
        val payload = RelocationProofPayload(
            protocolVersion = protocolVersion,
            instanceId = instanceId,
            canonicalOrigin = canonicalOrigin,
            nonce = nonce,
            issuedAt = issuedAt,
            expiresAt = expiresAt,
        )
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(pair.private)
        sig.update(RelocationVerifier.canonicalSigningMessage(payload))
        val proof = Base64.getEncoder().encodeToString(sig.sign())
        return RelocationProofDocument(proof = proof, payload = payload)
    }

    private fun withTempStore(block: suspend (DataStore<Preferences>) -> Unit) = runBlocking {
        val testRoot = File("build/relocation-tests").apply { mkdirs() }
        val directory = Files.createTempDirectory(testRoot.toPath(), "oriva-reloc").toFile()
        val file = File(directory, "test.preferences_pb")
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer, producePath = { file.absolutePath.toPath() }),
            scope = CoroutineScope(Dispatchers.IO + job),
        )
        try {
            block(store)
        } finally {
            job.cancelAndJoin()
            directory.deleteRecursively()
        }
    }

    @Test
    fun verifiesValidEcdsaP256ProofAndRejectsTamperedOrReplayedProofs() {
        val pair = generateP256KeyPair()
        val otherPair = generateP256KeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(pair.public.encoded)
        val otherPubB64 = Base64.getEncoder().encodeToString(otherPair.public.encoded)
        val instanceUuid = "2c6f9664-1c46-4b9f-9710-cac1de5e389d"
        val newConfig = ConnectionConfig(
            instanceLabel = "新地址",
            apiBaseUrl = "https://new.example.com/api/v1/",
            pluginsCatalogUrl = "https://new.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        val nowMs = RelocationVerifier.parseUtcTimestampMillis("2026-12-04T04:05:00Z")!!
        val proof = signProof(pair, instanceUuid, "https://new.example.com")

        val valid = verifier.verify(newConfig, proof, instanceUuid, pubB64, emptySet(), nowMs)
        assertTrue(valid is RelocationVerificationResult.Valid)

        // Replay nonce rejected
        assertTrue(verifier.verify(newConfig, proof, instanceUuid, pubB64, setOf("nonce-123"), nowMs) is RelocationVerificationResult.Invalid)
        // Wrong key rejected
        assertTrue(verifier.verify(newConfig, proof, instanceUuid, otherPubB64, emptySet(), nowMs) is RelocationVerificationResult.Invalid)
        // Spoofed instanceId rejected
        assertTrue(verifier.verify(newConfig, proof, "different-uuid", pubB64, emptySet(), nowMs) is RelocationVerificationResult.Invalid)
        // Origin mismatch rejected
        val otherUrlConfig = newConfig.copy(
            apiBaseUrl = "https://evil.example.com/api/v1/",
            pluginsCatalogUrl = "https://evil.example.com/api/v1/plugins/catalog/",
        )
        assertTrue(verifier.verify(otherUrlConfig, proof, instanceUuid, pubB64, emptySet(), nowMs) is RelocationVerificationResult.Invalid)
        // Expired rejected
        val expiredMs = RelocationVerifier.parseUtcTimestampMillis("2026-12-04T04:16:00Z")!!
        assertTrue(verifier.verify(newConfig, proof, instanceUuid, pubB64, emptySet(), expiredMs) is RelocationVerificationResult.Invalid)
        // Missing proof rejected
        assertTrue(verifier.verify(newConfig, null, instanceUuid, pubB64, emptySet(), nowMs) is RelocationVerificationResult.Invalid)
    }

    @Test
    fun enrollRelocateAndRejectSpoofedChangeConnectionInTokenStore() = withTempStore { store ->
        val pair = generateP256KeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(pair.public.encoded)
        val instanceUuid = "2c6f9664-1c46-4b9f-9710-cac1de5e389d"
        val oldConfig = ConnectionConfig(
            instanceLabel = "旧地址",
            apiBaseUrl = "https://old.example.com/api/v1/",
            pluginsCatalogUrl = "https://old.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        TokenStore.restore(store)
        TokenStore.changeConnection(store, oldConfig)
        TokenStore.save(store, AuthSession("tok-1", 42L, 8L, signedIn = true))
        assertEquals("https://old.example.com/api/v1/\n42", TokenStore.state.value.dataScope)

        val migratedOnEnroll = mutableListOf<Pair<String, String>>()
        val enrolled = TokenStore.enrollInstanceIdentity(
            store = store,
            expectedConnection = ConnectionStore.state.value,
            instanceUuid = instanceUuid,
            publicKey = pubB64,
        ) { src, dst -> migratedOnEnroll += src to dst }

        assertEquals(TokenStore.EnrollmentResult.ENROLLED, enrolled)
        assertEquals(listOf("https://old.example.com/api/v1/\n42" to "instance:$instanceUuid\n42"), migratedOnEnroll)
        assertEquals("instance:$instanceUuid\n42", TokenStore.state.value.dataScope)
        assertEquals(instanceUuid, ConnectionStore.state.value.boundInstanceId)

        // Astra gate: raw changeConnection with spoofed boundInstanceId MUST reset auth & strip binding!
        val spoofedConfig = ConnectionConfig(
            instanceLabel = "伪装节点",
            apiBaseUrl = "https://spoof.example.com/api/v1/",
            pluginsCatalogUrl = "https://spoof.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
            boundInstanceId = instanceUuid,
            relocationPublicKey = pubB64,
        )
        TokenStore.changeConnection(store, spoofedConfig)
        assertFalse(TokenStore.hasSession)
        assertTrue(TokenStore.state.value.signedOut)
        assertNull(ConnectionStore.state.value.boundInstanceId)
        assertEquals("local\nlocal", TokenStore.state.value.dataScope)

        // Restore old pinned connection + login for verified relocation test
        TokenStore.changeConnection(store, oldConfig)
        TokenStore.save(store, AuthSession("tok-2", 42L, 8L, signedIn = true))
        TokenStore.enrollInstanceIdentity(store, ConnectionStore.state.value, instanceUuid, pubB64)

        val newConfig = ConnectionConfig(
            instanceLabel = "新地址",
            apiBaseUrl = "https://new.example.com/api/v1/",
            pluginsCatalogUrl = "https://new.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        val nowMs = RelocationVerifier.parseUtcTimestampMillis("2026-12-04T04:05:00Z")!!
        val proof = signProof(pair, instanceUuid, "https://new.example.com", nonce = "reloc-nonce-1")

        val consumedCalls = mutableListOf<Triple<String?, String?, String>>()
        val relocated = TokenStore.relocateConnection(
            store = store,
            nextConfig = newConfig,
            proofDoc = proof,
            verifier = verifier,
            nowMs = nowMs,
        ) { src, dst, _, nonce -> consumedCalls += Triple(src, dst, nonce) }

        assertTrue(relocated.isSuccess)
        assertEquals(listOf(Triple("https://old.example.com/api/v1/\n42", "instance:$instanceUuid\n42", "reloc-nonce-1")), consumedCalls)
        // Fresh destination login is strictly required after relocation
        assertFalse(TokenStore.hasSession)
        assertTrue(TokenStore.state.value.signedOut)
        assertEquals(instanceUuid, ConnectionStore.state.value.boundInstanceId)
        assertEquals("https://new.example.com/api/v1/", ConnectionStore.state.value.instanceId)

        // Fresh login on new endpoint restores access to instance-scoped data
        TokenStore.save(store, AuthSession("tok-3", 42L, 9L, signedIn = true))
        assertEquals("instance:$instanceUuid\n42", TokenStore.state.value.dataScope)

        // Replaying the same proof nonce fails and clears auth/session
        val replay = TokenStore.relocateConnection(
            store = store,
            nextConfig = newConfig,
            proofDoc = proof,
            verifier = verifier,
            nowMs = nowMs,
        )
        assertTrue(replay.isFailure)
        assertFalse(TokenStore.hasSession)
        assertTrue(TokenStore.state.value.signedOut)
        assertNull(ConnectionStore.state.value.boundInstanceId)
    }
}
