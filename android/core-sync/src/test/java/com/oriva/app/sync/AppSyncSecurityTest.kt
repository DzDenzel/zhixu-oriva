package com.oriva.app.sync

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import com.oriva.app.api.AuthSession
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.api.ConnectionStore
import com.oriva.app.api.RelocationVerifier
import com.oriva.app.api.TokenStore
import com.oriva.app.api.dto.ApiResponse
import com.oriva.app.api.dto.InstanceIdentityResponse
import com.oriva.app.api.dto.MergeRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class AppSyncSecurityTest {

    private fun generateEcKeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        return gen.generateKeyPair()
    }

    private fun publicKeyBase64(pair: KeyPair): String =
        Base64.getEncoder().encodeToString(pair.public.encoded)

    private fun signedIdentityResponse(
        instanceUuid: String,
        pair: KeyPair,
        nonce: String,
        overridePubB64: String = publicKeyBase64(pair),
    ): ApiResponse<InstanceIdentityResponse> {
        val pubB64 = overridePubB64
        val msg = RelocationVerifier.canonicalIdentityChallengeMessage(instanceUuid, nonce, pubB64)
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(pair.private)
            update(msg)
        }.sign().let { Base64.getEncoder().encodeToString(it) }
        return ApiResponse(
            0,
            "ok",
            InstanceIdentityResponse(
                instanceId = instanceUuid,
                relocationPublicKey = pubB64,
                challengeNonce = nonce,
                challengeSignature = sig,
            ),
        )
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
    fun verifyIdentityRequiresPrivateKeyPossessionBlocksProvisionalSyncAndClearsRestoredProvisional() = withTempStore { store ->
        val configA = ConnectionConfig(
            instanceLabel = "Server A",
            apiBaseUrl = "https://a.example.com/api/v1/",
            pluginsCatalogUrl = "https://a.example.com/api/v1/plugins/catalog/",
            lanAllowed = false,
        )
        val kpA = generateEcKeyPair()
        val kpB = generateEcKeyPair()
        val pubA = publicKeyBase64(kpA)
        val pubB = publicKeyBase64(kpB)
        val uuidA = "11111111-1111-4111-8111-111111111111"

        TokenStore.restore(store)
        TokenStore.changeConnection(store, configA)
        TokenStore.save(store, AuthSession("tok-a", 10L, 1L, signedIn = true), provisional = true)
        assertFalse(TokenStore.canSync)
        assertTrue(TokenStore.state.value.dataScope.startsWith("quarantine:"))

        // Endpoint knowing only pubA (wrong private key / invalid challenge signature) MUST fail closed!
        var rejectedMissingPossession = false
        try {
            verifyAndEnrollInstanceIdentity(
                store = store,
                expectedConnection = ConnectionStore.state.value,
                fetchIdentity = { nonce ->
                    signedIdentityResponse(uuidA, kpB, nonce, overridePubB64 = pubA)
                },
                migrateScope = { _, _ -> error("Must not migrate without private-key proof") },
            )
        } catch (_: SecurityException) {
            rejectedMissingPossession = true
        }
        assertTrue(rejectedMissingPossession)

        // Valid live challenge promotes cleanly out of quarantine
        verifyAndEnrollInstanceIdentity(
            store = store,
            expectedConnection = ConnectionStore.state.value,
            fetchIdentity = { nonce -> signedIdentityResponse(uuidA, kpA, nonce) },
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

        // Simulate process death & restore while provisional: verifyExistingSessionOrClearProvisional MUST clear provisional token on failure!
        ConnectionStore.restore(store)
        TokenStore.restore(store)
        assertTrue(TokenStore.state.value.provisional)
        assertEquals("tok-b", TokenStore.token)

        var threwOnIo = false
        try {
            verifyExistingSessionOrClearProvisional(store) {
                verifyAndEnrollInstanceIdentity(
                    store = store,
                    expectedConnection = ConnectionStore.state.value,
                    fetchIdentity = { throw IOException("timeout") },
                    migrateScope = { _, _ -> error("Must not migrate on failure") },
                )
            }
        } catch (_: IOException) {
            threwOnIo = true
        }
        assertTrue(threwOnIo)
        assertNull(TokenStore.token)
        assertFalse(TokenStore.hasSession)
        assertFalse(TokenStore.state.value.provisional)

        // Blank key / non-zero code / malformed key MUST fail closed with SecurityException!
        TokenStore.save(store, AuthSession("tok-b2", 10L, 3L, signedIn = true), provisional = true)
        for (badResp in listOf(
            ApiResponse<InstanceIdentityResponse>(500, "err", null),
            ApiResponse(0, "ok", InstanceIdentityResponse(instanceId = uuidA, relocationPublicKey = "")),
            ApiResponse(0, "ok", InstanceIdentityResponse(instanceId = uuidA, relocationPublicKey = "not-ec-p256")),
            ApiResponse(0, "ok", InstanceIdentityResponse(instanceId = uuidA, relocationPublicKey = pubB)),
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

        // Returning to configA still preserves nsA's pinned trust and detects mismatching key!
        TokenStore.changeConnection(store, configA)
        TokenStore.save(store, AuthSession("tok-a2", 10L, 1L, signedIn = true), provisional = true)
        var mismatchCleared = false
        var threwMismatch = false
        try {
            verifyAndEnrollInstanceIdentity(
                store = store,
                expectedConnection = ConnectionStore.state.value,
                fetchIdentity = { nonce -> signedIdentityResponse(uuidA, kpB, nonce) },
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

        // Finding #1 fix: login guest merge sources NEVER include URL/guest or unverified/provisional guest scopes
        val connState = ConnectionStore.state.value
        val unverifiedGuest = com.oriva.app.api.AuthState(
            session = AuthSession("g-tok", 77L, 5L, signedIn = false),
            instanceId = connState.instanceId,
            namespaceId = null,
            identityVerified = false,
            provisional = true,
        )
        assertEquals(listOf("local\nlocal"), selectLoginGuestMergeSources(unverifiedGuest, connState, guestId = 77L))

        val sameVerifiedNamespaceGuest = com.oriva.app.api.AuthState(
            session = AuthSession("g-tok-ok", 77L, 5L, signedIn = false),
            instanceId = connState.instanceId,
            namespaceId = connState.namespaceId,
            identityVerified = true,
            provisional = false,
        )
        assertEquals(
            listOf("local\nlocal", "${connState.namespaceId}\n77"),
            selectLoginGuestMergeSources(sameVerifiedNamespaceGuest, connState, guestId = 77L),
        )
        assertEquals(
            listOf("local\nlocal"),
            selectLoginGuestMergeSources(sameVerifiedNamespaceGuest, connState, guestId = 88L),
        )
    }

    @Test
    fun signedOutGuestMergeProofSurvivesSignOutWithinNamespaceAndNeverLeaksAcrossInstances() = runBlocking {
        val testRoot = File("build/sync-security-tests").apply { mkdirs() }
        val directory = Files.createTempDirectory(testRoot.toPath(), "oriva-sync-sec").toFile()
        val file = File(directory, "test.preferences_pb")
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer, producePath = { file.absolutePath.toPath() }),
            scope = CoroutineScope(Dispatchers.IO + job),
        )
        try {
            val mergeJournal = GuestMergeJournal(store)
            mergeJournal.saveGuestProof("ns-1", 7L, "tok-A")
            mergeJournal.saveProof("ns-1\n7", "tok-A")

            // After explicit sign-out before re-login on Instance A (verified ns-1), guest proof is recovered cleanly
            val resolvedOnInstanceA = resolveRetainedGuestMergeOffer(
                mergeJournal = mergeJournal,
                sources = listOf("local\nlocal"),
                guestId = 7L,
                count = 2,
                accountScope = "ns-1\n99",
                directProof = null,
                enrolledNamespaceId = "ns-1",
            )
            assertEquals("tok-A", resolvedOnInstanceA.guestToken)
            assertEquals(listOf("local\nlocal"), resolvedOnInstanceA.sourceScopes)
            assertTrue(isAllowedGuestMergeOffer(resolvedOnInstanceA))

            // P0 regression: Switching to Instance B (verified ns-2) returning same guestId = 7 NEVER retrieves tok-A!
            val resolvedOnInstanceB = resolveRetainedGuestMergeOffer(
                mergeJournal = mergeJournal,
                sources = listOf("local\nlocal"),
                guestId = 7L,
                count = 2,
                accountScope = "ns-2\n99",
                directProof = null,
                enrolledNamespaceId = "ns-2",
            )
            assertNull(resolvedOnInstanceB.guestToken)
            assertNull(mergeJournal.guestProof("ns-2", 7L))

            // Retaining prior pending offer preserves its namespace guest source & proof across re-login on ns-1
            mergeJournal.save(
                GuestMergeOffer(
                    sourceScopes = listOf("local\nlocal", "ns-1\n7"),
                    guestId = 7L,
                    count = 5,
                    accountScope = "ns-1\n99",
                    guestToken = "tok-A",
                ),
            )
            val retainedRelogin = resolveRetainedGuestMergeOffer(
                mergeJournal = mergeJournal,
                sources = listOf("local\nlocal"),
                guestId = 7L,
                count = 1,
                accountScope = "ns-1\n99",
                directProof = null,
                enrolledNamespaceId = "ns-1",
            )
            assertEquals(listOf("local\nlocal", "ns-1\n7"), retainedRelogin.sourceScopes)
            assertEquals(5, retainedRelogin.count)
            assertEquals("tok-A", retainedRelogin.guestToken)
            assertTrue(isAllowedGuestMergeOffer(retainedRelogin))

            // Clearing offer & proofs removes ALL copies (accountScope offer, proofKey, guestProofKey),
            // even if the offer's sourceScopes only contained local\nlocal
            mergeJournal.clearOfferAndProofs(retainedRelogin.copy(sourceScopes = listOf("local\nlocal")))
            assertNull(mergeJournal.read("ns-1\n99"))
            assertNull(mergeJournal.proof("ns-1\n7"))
            assertNull(mergeJournal.guestProof("ns-1", 7L))

            // Wrong-user same-namespace, URL, and quarantine source scopes are strictly rejected
            assertFalse(isAllowedGuestMergeOffer(GuestMergeOffer(listOf("local\nlocal", "ns-1\n999"), 7L, 1, "ns-1\n42", "tok")))
            assertFalse(isAllowedGuestMergeOffer(GuestMergeOffer(listOf("http://evil.example\n7"), 7L, 1, "ns-1\n99", "tok")))
            assertFalse(isAllowedGuestMergeOffer(GuestMergeOffer(listOf("https://evil.example\n7"), 7L, 1, "ns-1\n99", "tok")))
            assertFalse(isAllowedGuestMergeOffer(GuestMergeOffer(listOf("quarantine:pending\n7"), 7L, 1, "ns-1\n99", "tok")))
        } finally {
            job.cancelAndJoin()
            directory.deleteRecursively()
        }
    }

    @Test
    fun legacyEmbeddedBearerFromInstanceANeverReachesInstanceBOnDirectRecoveryOrRelogin() = runBlocking {
        val testRoot = File("build/sync-security-tests").apply { mkdirs() }
        val directory = Files.createTempDirectory(testRoot.toPath(), "oriva-sync-p0").toFile()
        val file = File(directory, "test.preferences_pb")
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer, producePath = { file.absolutePath.toPath() }),
            scope = CoroutineScope(Dispatchers.IO + job),
        )
        try {
            val kpB = generateEcKeyPair()
            val uuidB = "2c6f9664-1c46-4b9f-9710-cac1de5e389b"
            val configB = ConnectionConfig(
                instanceLabel = "InstanceB",
                apiBaseUrl = "https://b.example.com/api/v1/",
                pluginsCatalogUrl = "https://b.example.com/api/v1/plugins/catalog/",
                lanAllowed = false,
            )
            TokenStore.restore(store)
            TokenStore.changeConnection(store, configB)
            TokenStore.save(store, AuthSession("acct-b-tok", 99L, 2L, signedIn = true), provisional = true)
            verifyAndEnrollInstanceIdentity(
                store = store,
                expectedConnection = ConnectionStore.state.value,
                fetchIdentity = { nonce -> signedIdentityResponse(uuidB, kpB, nonce) },
                migrateScope = { _, _ -> },
            )
            val nsB = requireNotNull(TokenStore.state.value.namespaceId)
            val accountScopeB = "$nsB\n99"
            assertEquals(accountScopeB, TokenStore.state.value.dataScope)

            val mergeJournal = GuestMergeJournal(store)
            // Seed Instance A proof AND a pre-upgrade legacy offer on Instance B containing "tok-A"
            // with NO verified guestProof(nsB, 7L) on disk.
            mergeJournal.saveGuestProof("ns-A", 7L, "tok-A")
            val legacyTaintedOffer = GuestMergeOffer(
                sourceScopes = listOf("local\nlocal"),
                guestId = 7L,
                count = 4,
                accountScope = accountScopeB,
                guestToken = "tok-A",
            )
            mergeJournal.save(legacyTaintedOffer)

            // Path 1A: Direct recovery via read() preserves count/guestId/sourceScopes and strips tok-A
            val recoveredOffer = mergeJournal.read(accountScopeB)
            assertEquals(
                GuestMergeOffer(listOf("local\nlocal"), 7L, 4, accountScopeB, null),
                recoveredOffer,
            )

            // Path 1B: Direct merge execution (even if passed a tainted GuestMergeOffer directly) NEVER sends tok-A
            val mergeOfferState = MutableStateFlow<GuestMergeOffer?>(legacyTaintedOffer)
            val capturedRequests = mutableListOf<MergeRequest>()
            val acceptedSources = mutableListOf<List<String>>()
            executeVerifiedGuestMerge(
                offer = legacyTaintedOffer,
                authState = TokenStore.state.value,
                canSync = TokenStore.canSync,
                mergeJournal = mergeJournal,
                mergeOfferState = mergeOfferState,
                callMergeApi = { req ->
                    capturedRequests += req
                    ApiResponse(0, "ok", "merged")
                },
                onAccepted = { verifiedOffer -> acceptedSources += verifiedOffer.sourceScopes },
            )
            assertEquals(listOf(MergeRequest(7L, null)), capturedRequests)
            assertEquals(listOf(listOf("local\nlocal")), acceptedSources)
            assertNull(mergeOfferState.value)

            // Path 2: Re-login via resolveRetainedGuestMergeOffer preserves offer choice with guestToken = null
            mergeJournal.save(legacyTaintedOffer)
            val reloginOffer = resolveRetainedGuestMergeOffer(
                mergeJournal = mergeJournal,
                sources = listOf("local\nlocal"),
                guestId = 7L,
                count = 1,
                accountScope = accountScopeB,
                directProof = null,
                enrolledNamespaceId = nsB,
            )
            assertEquals(4, reloginOffer.count)
            assertEquals(7L, reloginOffer.guestId)
            assertEquals(listOf("local\nlocal"), reloginOffer.sourceScopes)
            assertNull(reloginOffer.guestToken)

            // Sanity check: verified proof under (nsB, 7) IS sent properly on same-namespace merge
            mergeJournal.saveGuestProof(nsB, 7L, "tok-B")
            val verifiedOfferB = GuestMergeOffer(listOf("local\nlocal", "$nsB\n7"), 7L, 2, accountScopeB, "tok-B")
            mergeJournal.save(verifiedOfferB)
            assertEquals(verifiedOfferB, mergeJournal.read(accountScopeB))
            capturedRequests.clear()
            executeVerifiedGuestMerge(
                offer = verifiedOfferB,
                authState = TokenStore.state.value,
                canSync = TokenStore.canSync,
                mergeJournal = mergeJournal,
                mergeOfferState = MutableStateFlow(verifiedOfferB),
                callMergeApi = { req ->
                    capturedRequests += req
                    ApiResponse(0, "ok", "merged")
                },
                onAccepted = {},
            )
            assertEquals(listOf(MergeRequest(7L, "tok-B")), capturedRequests)
            assertNull(mergeJournal.guestProof(nsB, 7L))
            // Instance A proof untouched
            assertEquals("tok-A", mergeJournal.guestProof("ns-A", 7L))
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
}
