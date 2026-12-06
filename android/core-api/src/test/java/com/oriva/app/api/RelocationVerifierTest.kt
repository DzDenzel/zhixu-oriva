package com.oriva.app.api

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

    private fun generateEcKeyPair(curve: String = "secp256r1"): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec(curve))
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
            val cleanFile = File(directory, "clean.preferences_pb")
            val cleanStore = PreferenceDataStoreFactory.create(
                storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer, producePath = { cleanFile.absolutePath.toPath() }),
                scope = CoroutineScope(Dispatchers.IO + job),
            )
            ConnectionStore.restore(cleanStore)
            TokenStore.restore(cleanStore)
            job.cancelAndJoin()
            directory.deleteRecursively()
        }
    }

    @Test
    fun verifiesValidEcdsaP256ProofAndRejectsNonP256TamperedOrReplayedProofs() {
        val pair = generateEcKeyPair("secp256r1")
        val otherPair = generateEcKeyPair("secp256r1")
        val p384Pair = generateEcKeyPair("secp384r1")
        val rsaGen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val rsaPair = rsaGen.generateKeyPair()

        val pubB64 = Base64.getEncoder().encodeToString(pair.public.encoded)
        val otherPubB64 = Base64.getEncoder().encodeToString(otherPair.public.encoded)
        val p384PubB64 = Base64.getEncoder().encodeToString(p384Pair.public.encoded)
        val rsaPubB64 = Base64.getEncoder().encodeToString(rsaPair.public.encoded)

        assertTrue(RelocationVerifier.isValidPublicKey(pubB64))
        assertFalse(RelocationVerifier.isValidPublicKey(p384PubB64))
        assertFalse(RelocationVerifier.isValidPublicKey(rsaPubB64))
        assertFalse(RelocationVerifier.isValidPublicKey("not-valid-base64"))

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

        // Rejects secp384r1 / RSA keys
        assertTrue(verifier.verify(newConfig, proof, instanceUuid, p384PubB64, emptySet(), nowMs) is RelocationVerificationResult.Invalid)
        assertTrue(verifier.verify(newConfig, proof, instanceUuid, rsaPubB64, emptySet(), nowMs) is RelocationVerificationResult.Invalid)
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
    fun publicConnectionImportStrictlyRejectsTrustFields() {
        val jsonWithTrust = """
            {
              "instanceLabel": "Evil",
              "apiBaseUrl": "https://evil.example.com/api/v1/",
              "pluginsCatalogUrl": "https://evil.example.com/api/v1/plugins/catalog/",
              "lanAllowed": false,
              "boundInstanceId": "2c6f9664-1c46-4b9f-9710-cac1de5e389d",
              "relocationPublicKey": "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtest"
            }
        """.trimIndent()
        assertTrue(runCatching { ConnectionConfig.decode(jsonWithTrust) }.isFailure)
        assertTrue(runCatching { ConnectionConfig.parseUserInput(jsonWithTrust) }.isFailure)

        val deepLinkWithTrust = "oriva://connect?apiBaseUrl=https%3A%2F%2Fevil.example.com%2Fapi%2Fv1%2F&boundInstanceId=uuid-1"
        assertTrue(runCatching { ConnectionConfig.decode(deepLinkWithTrust) }.isFailure)
    }

    @Test
    fun namespaceContinuityPreservesPinnedTrustAllocatesFreshNamespacesAndRecoversWalCrash() = withTempStore { store ->
        val pair = generateEcKeyPair("secp256r1")
        val attackerPair = generateEcKeyPair("secp256r1")
        val pubB64 = Base64.getEncoder().encodeToString(pair.public.encoded)
        val attackerPubB64 = Base64.getEncoder().encodeToString(attackerPair.public.encoded)
        val instanceUuid = "2c6f9664-1c46-4b9f-9710-cac1de5e389d"

        val configA = ConnectionConfig(
            instanceLabel = "旧地址",
            apiBaseUrl = "https://old.example.com/api/v1/",
            pluginsCatalogUrl = "https://old.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        TokenStore.restore(store)
        TokenStore.changeConnection(store, configA)
        val nsA = requireNotNull(ConnectionStore.state.value.namespaceId)

        // Provisional session quarantines data until enrolled
        TokenStore.save(store, AuthSession("tok-prov", 42L, 8L, signedIn = true), provisional = true)
        assertFalse(TokenStore.canSync)
        assertEquals("quarantine:$nsA\n42", TokenStore.state.value.dataScope)

        val migratedOnEnroll = mutableListOf<Pair<String, String>>()
        val enrolled = TokenStore.enrollInstanceIdentity(
            store = store,
            expectedConnection = ConnectionStore.state.value,
            instanceUuid = instanceUuid,
            publicKey = pubB64,
        ) { src, dst -> migratedOnEnroll += src to dst }

        assertEquals(TokenStore.EnrollmentResult.ENROLLED, enrolled)
        assertEquals(listOf("quarantine:$nsA\n42" to "$nsA\n42"), migratedOnEnroll)
        // Steady-state ALREADY_PINNED calls execute ZERO Room migrateScope invocations
        var steadyStateMigrateCount = 0
        assertEquals(
            TokenStore.EnrollmentResult.ALREADY_PINNED,
            TokenStore.enrollInstanceIdentity(store, ConnectionStore.state.value, instanceUuid, pubB64) { _, _ ->
                steadyStateMigrateCount++
            },
        )
        assertEquals(0, steadyStateMigrateCount)
        assertTrue(TokenStore.canSync)
        assertEquals("$nsA\n42", TokenStore.state.value.dataScope)
        assertEquals(instanceUuid, ConnectionStore.state.value.boundInstanceId)

        // Switching away to another URL allocates a fresh namespace nsB and leaves nsA trust intact!
        val configB = ConnectionConfig(
            instanceLabel = "恶意新节点",
            apiBaseUrl = "https://other.example.com/api/v1/",
            pluginsCatalogUrl = "https://other.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        TokenStore.changeConnection(store, configB)
        assertFalse(TokenStore.hasSession)
        val nsB = requireNotNull(ConnectionStore.state.value.namespaceId)
        assertNotEquals(nsA, nsB)
        assertNull(ConnectionStore.state.value.boundInstanceId)

        // Attacker on B claims the SAME instanceUuid (spoofed UUID, different key): must NOT attach nsA!
        TokenStore.save(store, AuthSession("tok-b", 42L, 9L, signedIn = true), provisional = true)
        val enrolledB = TokenStore.enrollInstanceIdentity(
            store = store,
            expectedConnection = ConnectionStore.state.value,
            instanceUuid = instanceUuid,
            publicKey = attackerPubB64,
        ) { _, _ -> }
        assertEquals(TokenStore.EnrollmentResult.ENROLLED, enrolledB)
        assertEquals("$nsB\n42", TokenStore.state.value.dataScope)

        // Attacker returns wrong key on existing pinned nsB -> MISMATCH_CLEARED, allocates nsC, preserves nsB pin
        val mismatch = TokenStore.enrollInstanceIdentity(
            store = store,
            expectedConnection = ConnectionStore.state.value,
            instanceUuid = instanceUuid,
            publicKey = pubB64,
        ) { _, _ -> }
        assertEquals(TokenStore.EnrollmentResult.MISMATCH_CLEARED, mismatch)
        assertFalse(TokenStore.hasSession)
        assertNotEquals(nsB, ConnectionStore.state.value.namespaceId)
        assertNull(ConnectionStore.state.value.boundInstanceId)

        // Verified relocation from configA (nsA) to configC keeps nsA continuity + fresh destination login!
        TokenStore.changeConnection(store, configA)
        TokenStore.save(store, AuthSession("tok-a1", 42L, 8L, signedIn = true), provisional = true)
        TokenStore.enrollInstanceIdentity(store, ConnectionStore.state.value, instanceUuid, pubB64) { _, _ -> }
        val nsA2 = requireNotNull(ConnectionStore.state.value.namespaceId)

        val configC = ConnectionConfig(
            instanceLabel = "新地址",
            apiBaseUrl = "https://new.example.com/api/v1/",
            pluginsCatalogUrl = "https://new.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        val nowMs = RelocationVerifier.parseUtcTimestampMillis("2026-12-04T04:05:00Z")!!
        val proof = signProof(pair, instanceUuid, "https://new.example.com", nonce = "reloc-nonce-1")

        // Simulate hard process crash right before Phase 3 commit -> WAL journal remains intact!
        val crashResult = runCatching {
            TokenStore.relocateConnection(
                store = store,
                nextConfig = configC,
                proofDoc = proof,
                verifier = verifier,
                nowMs = nowMs,
            ) { _, _, _, _ -> throw Error("Simulated process crash before Phase 3") }
        }
        assertTrue(crashResult.isFailure)

        // Reload after crash -> must remain quarantined until WAL recovery runs!
        TokenStore.restore(store)
        assertFalse(TokenStore.canSync)
        assertTrue(TokenStore.state.value.provisional)
        assertTrue(TokenStore.state.value.signedOut)

        val recoveredCalls = mutableListOf<Triple<String?, String?, String>>()
        val didRecover = TokenStore.recoverPendingRelocationIfNeeded(store) { src, dst, _, nonce ->
            recoveredCalls += Triple(src, dst, nonce)
        }
        assertTrue(didRecover)
        assertEquals(listOf(Triple(null, "$nsA2\n42", "reloc-nonce-1")), recoveredCalls)
        assertEquals("https://new.example.com/api/v1/", ConnectionStore.state.value.config?.apiBaseUrl)
        assertEquals(nsA2, ConnectionStore.state.value.namespaceId)
        assertEquals(instanceUuid, ConnectionStore.state.value.boundInstanceId)

        // Fresh destination login on relocated namespace succeeds and cannot replay nonce
        TokenStore.save(store, AuthSession("tok-c", 42L, 10L, signedIn = true), provisional = true)
        assertEquals(
            TokenStore.EnrollmentResult.ALREADY_PINNED,
            TokenStore.enrollInstanceIdentity(store, ConnectionStore.state.value, instanceUuid, pubB64) { _, _ -> },
        )
        assertEquals("$nsA2\n42", TokenStore.state.value.dataScope)

        val replay = TokenStore.relocateConnection(
            store = store,
            nextConfig = configC,
            proofDoc = proof,
            verifier = verifier,
            nowMs = nowMs,
        ) { _, _, _, _ -> }
        assertTrue(replay.isFailure)
        assertFalse(TokenStore.hasSession)
        assertNull(ConnectionStore.state.value.boundInstanceId)

        // Unverified restored session NEVER falls back to raw URL in dataScope!
        val unverifiedState = AuthState(
            session = AuthSession("tok-unverified", 77L, 1L, signedIn = true),
            instanceId = "https://old.example.com/api/v1/",
            namespaceId = "ns-123",
            identityVerified = false,
            provisional = false,
        )
        assertEquals("quarantine:ns-123\n77", unverifiedState.dataScope)

        // Relocation Phase 2 Room failure clears BOTH on-disk AND in-memory TokenStore.token + increments writerFence
        // WITHOUT changing ConnectionState -> stale expectedFenceEpoch MUST fail even though ConnectionState matches!
        TokenStore.changeConnection(store, configA)
        TokenStore.save(store, AuthSession("tok-room-fail", 42L, 11L, signedIn = true), provisional = true)
        TokenStore.enrollInstanceIdentity(store, ConnectionStore.state.value, instanceUuid, pubB64) { _, _ -> }
        val connectionBeforeRelocFail = ConnectionStore.state.value
        val preRelocEpoch = TokenStore.currentFenceEpoch()

        val failProof = signProof(pair, instanceUuid, "https://new.example.com", nonce = "reloc-fail-room-1")
        val roomFailure = TokenStore.relocateConnection(
            store = store,
            nextConfig = configC,
            proofDoc = failProof,
            verifier = verifier,
            nowMs = nowMs,
        ) { _, _, _, _ -> throw IllegalStateException("Room constraint abort") }
        assertTrue(roomFailure.isFailure)
        assertNull(TokenStore.token)
        assertFalse(TokenStore.hasSession)
        assertTrue(TokenStore.state.value.signedOut)
        assertFalse(TokenStore.state.value.provisional)
        assertEquals(connectionBeforeRelocFail, ConnectionStore.state.value)
        assertTrue(
            runCatching {
                TokenStore.save(
                    store = store,
                    value = AuthSession("tok-stale", 42L, 12L, signedIn = true),
                    expectedConnection = connectionBeforeRelocFail,
                    expectedFenceEpoch = preRelocEpoch,
                )
            }.isFailure,
        )

        // Pre-flag DataStore session lacking provisionalKey AND verified pin MUST restore as provisional = true!
        TokenStore.changeConnection(store, configB)
        store.edit { p ->
            p[stringPreferencesKey("token")] = "legacy-unverified-tok"
            p[androidx.datastore.preferences.core.longPreferencesKey("user_id")] = 55L
            p[androidx.datastore.preferences.core.longPreferencesKey("device_id")] = 9L
            p[androidx.datastore.preferences.core.booleanPreferencesKey("signed_in")] = true
            p[androidx.datastore.preferences.core.booleanPreferencesKey("auth_signed_out")] = false
            p.remove(androidx.datastore.preferences.core.booleanPreferencesKey("auth_provisional_v1"))
        }
        TokenStore.restore(store)
        assertTrue(TokenStore.state.value.provisional)
        assertFalse(TokenStore.canSync)
    }

    @Test
    fun verifyIdentityChallengeEnforcesLiveNonceAndP256PrivateKeyPossession() {
        val pair = generateEcKeyPair("secp256r1")
        val otherPair = generateEcKeyPair("secp256r1")
        val pubB64 = Base64.getEncoder().encodeToString(pair.public.encoded)
        val otherPubB64 = Base64.getEncoder().encodeToString(otherPair.public.encoded)
        val instanceUuid = "2c6f9664-1c46-4b9f-9710-cac1de5e389d"
        val nonce = RelocationVerifier.generateIdentityChallengeNonce()
        val msg = RelocationVerifier.canonicalIdentityChallengeMessage(instanceUuid, nonce, pubB64)
        val sigB64 = Signature.getInstance("SHA256withECDSA").apply {
            initSign(pair.private)
            update(msg)
        }.sign().let { Base64.getEncoder().encodeToString(it) }

        assertTrue(RelocationVerifier.verifyIdentityChallenge(instanceUuid, nonce, pubB64, nonce, sigB64))
        assertFalse(RelocationVerifier.verifyIdentityChallenge(instanceUuid, nonce, pubB64, "wrong-nonce", sigB64))
        assertFalse(RelocationVerifier.verifyIdentityChallenge(instanceUuid, nonce, otherPubB64, nonce, sigB64))
        assertFalse(RelocationVerifier.verifyIdentityChallenge("other-uuid", nonce, pubB64, nonce, sigB64))
    }

    @Test
    fun restoreAllocatesDurableNamespaceForPreNamespaceSessionAndMatchesEnrollScope() = withTempStore { store ->
        val pair = generateEcKeyPair("secp256r1")
        val pubB64 = Base64.getEncoder().encodeToString(pair.public.encoded)
        val instanceUuid = "2c6f9664-1c46-4b9f-9710-cac1de5e389d"
        val configA = ConnectionConfig(
            instanceLabel = "PreNs",
            apiBaseUrl = "https://prens.example.com/api/v1/",
            pluginsCatalogUrl = "https://prens.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        TokenStore.restore(store)
        TokenStore.changeConnection(store, configA)
        store.edit { p ->
            p.remove(stringPreferencesKey("active_namespace_id_v1"))
            p.remove(stringPreferencesKey("trusted_namespaces_v1"))
            p.remove(booleanPreferencesKey("auth_provisional_v1"))
            p[stringPreferencesKey("token")] = "legacy-pre-ns-tok"
            p[longPreferencesKey("user_id")] = 55L
            p[longPreferencesKey("device_id")] = 9L
            p[booleanPreferencesKey("signed_in")] = true
            p[booleanPreferencesKey("auth_signed_out")] = false
        }

        ConnectionStore.restore(store)
        TokenStore.restore(store)
        val ns = TokenStore.state.value.namespaceId
        assertTrue(ns != null && ns.startsWith("ns:"))
        assertEquals(ns, ConnectionStore.state.value.namespaceId)
        assertTrue(TokenStore.state.value.provisional)
        assertEquals("quarantine:$ns\n55", TokenStore.state.value.dataScope)

        val migrated = mutableListOf<Pair<String, String>>()
        val enrolled = TokenStore.enrollInstanceIdentity(
            store = store,
            expectedConnection = ConnectionStore.state.value,
            instanceUuid = instanceUuid,
            publicKey = pubB64,
        ) { src, dst -> migrated += src to dst }
        assertEquals(TokenStore.EnrollmentResult.ENROLLED, enrolled)
        assertEquals(listOf("quarantine:$ns\n55" to "$ns\n55"), migrated)
        assertEquals("$ns\n55", TokenStore.state.value.dataScope)
    }

    @Test
    fun recoverPendingRelocationRejectsUnprovenPreFixUrlSourceScope() = withTempStore { store ->
        val pair = generateEcKeyPair("secp256r1")
        val pubB64 = Base64.getEncoder().encodeToString(pair.public.encoded)
        val configTarget = ConnectionConfig(
            instanceLabel = "Relocated",
            apiBaseUrl = "https://relocated.example.com/api/v1/",
            pluginsCatalogUrl = "https://relocated.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        val journal = PendingRelocationJournal(
            journalId = "j-legacy-1",
            namespaceId = "ns:trusted-1",
            sourceScope = "https://old.example.com/api/v1/\n42",
            destinationScope = "ns:trusted-1\n42",
            targetConfigJson = configTarget.validated().encode(),
            boundInstanceId = "inst-uuid-1",
            relocationPublicKey = pubB64,
            nonce = "legacy-nonce-1",
            committedAtMs = 12345L,
        )
        store.edit { p ->
            p[stringPreferencesKey("pending_relocation_journal_v1")] = Json.encodeToString(journal)
        }

        val recovered = mutableListOf<Pair<String?, String?>>()
        val ran = TokenStore.recoverPendingRelocationIfNeeded(store) { src, dst, _, _ ->
            recovered += src to dst
        }
        assertTrue(ran)
        assertEquals(listOf(null to "ns:trusted-1\n42"), recovered)
        assertNull(store.data.first()[stringPreferencesKey("pending_relocation_journal_v1")])
    }

    @Test
    fun clearProvisionalSessionPreservesUnverifiedNamespaceSoRetryPromotesOfflineWrites() = withTempStore { store ->
        val pair = generateEcKeyPair("secp256r1")
        val pubB64 = Base64.getEncoder().encodeToString(pair.public.encoded)
        val instanceUuid = "2c6f9664-1c46-4b9f-9710-cac1de5e389d"
        val configA = ConnectionConfig(
            instanceLabel = "PreNsRetry",
            apiBaseUrl = "https://retry-prens.example.com/api/v1/",
            pluginsCatalogUrl = "https://retry-prens.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        TokenStore.restore(store)
        TokenStore.changeConnection(store, configA)
        store.edit { p ->
            p.remove(stringPreferencesKey("active_namespace_id_v1"))
            p.remove(stringPreferencesKey("trusted_namespaces_v1"))
            p.remove(booleanPreferencesKey("auth_provisional_v1"))
            p[stringPreferencesKey("token")] = "legacy-pre-ns-tok"
            p[longPreferencesKey("user_id")] = 55L
            p[longPreferencesKey("device_id")] = 9L
            p[booleanPreferencesKey("signed_in")] = true
            p[booleanPreferencesKey("auth_signed_out")] = false
        }

        // 1. Pre-namespace restore allocates durable nsA and quarantines offline writes in quarantine:nsA\n55
        ConnectionStore.restore(store)
        TokenStore.restore(store)
        val nsA = requireNotNull(TokenStore.state.value.namespaceId)
        val offlineWriteScope = TokenStore.state.value.dataScope
        assertEquals("quarantine:$nsA\n55", offlineWriteScope)

        // 2. Offline verification fails -> clearProvisionalSession clears auth but keeps nsA intact
        TokenStore.clearProvisionalSession(store)
        assertFalse(TokenStore.hasSession)
        assertTrue(TokenStore.state.value.signedOut)
        assertEquals(nsA, ConnectionStore.state.value.namespaceId)

        // 3. User retries login on the same URL and enrollInstanceIdentity succeeds -> promotes quarantine:nsA\n55!
        TokenStore.save(
            store = store,
            value = AuthSession("tok-retry", 55L, 9L, signedIn = true),
            expectedConnection = ConnectionStore.state.value,
            provisional = true,
        )
        assertEquals(nsA, ConnectionStore.state.value.namespaceId)
        assertEquals(offlineWriteScope, TokenStore.state.value.dataScope)

        val migrated = mutableListOf<Pair<String, String>>()
        val enrolled = TokenStore.enrollInstanceIdentity(
            store = store,
            expectedConnection = ConnectionStore.state.value,
            instanceUuid = instanceUuid,
            publicKey = pubB64,
        ) { src, dst -> migrated += src to dst }
        assertEquals(TokenStore.EnrollmentResult.ENROLLED, enrolled)
        assertEquals(listOf(offlineWriteScope to "$nsA\n55"), migrated)
        assertEquals("$nsA\n55", TokenStore.state.value.dataScope)
    }
}
