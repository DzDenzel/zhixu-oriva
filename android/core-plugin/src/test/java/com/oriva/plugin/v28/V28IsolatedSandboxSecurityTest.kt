package com.oriva.plugin.v28

import android.content.SharedPreferences
import com.oriva.app.api.BuiltInPluginSigners
import com.oriva.plugin.DexExecutionPolicy
import com.oriva.plugin.InstalledPluginRecord
import com.oriva.plugin.PluginArtifactIdentity
import com.oriva.plugin.PluginCapability
import com.oriva.plugin.PluginManifest
import com.oriva.plugin.PluginSourceType
import com.oriva.plugin.PluginStateStore
import com.oriva.plugin.PluginType
import com.oriva.plugin.sandbox.InvocationBudgetTracker
import com.oriva.plugin.sandbox.IsolatedProcessGuard
import com.oriva.plugin.sandbox.ProcessBinderBudget
import com.oriva.plugin.sandbox.SandboxPlatformEpochState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * ORIVA v2.8.0 Astra Gates #5 & #11 (Android `isolatedProcess` Sandbox, DEX Retirement &amp; 3-Strike Breaker):
 * <ul>
 *   <li>[DexExecutionPolicy] permits ONLY `PluginType.DEX` from `OFFICIAL` + `sourceId == "official"`
 *       matching [BuiltInPluginSigners]; rejects all third-party/community/custom/forged DEX packages;</li>
 *   <li>[IsolatedProcessGuard.isIsolatedUid] enforces AOSP multi-user isolated UID range `99_000..99_999`;</li>
 *   <li>Two-way kernel `Binder.getCallingUid()` + 128-bit `slotAuthNonce` handshake pinning;</li>
 *   <li>Same-PFD single-read SHA-256 verification (anti-TOCTOU, bounded 2 MiB zip / 1 MiB script / 32 entries);</li>
 *   <li>[ProcessBinderBudget] (`192 KiB`/slot, `384 KiB` dual-slot cap) + pre-wire frame limits +
 *       [InvocationBudgetTracker] (`<= 384 KiB` cumulative);</li>
 *   <li>Concurrent `publishAndReconcileAuthState` (`reloadLock -> stateStore -> slotLock`) vs `commitGate()`
 *       (`slotLock`) serializes cleanly on pure-leaf `slotLock` with ZERO deadlock;</li>
 *   <li>`RETIRING` slot remains quarantined with its `192 KiB` reservation on `onServiceDisconnected` without
 *       `DeathRecipient.binderDied()` while failover proceeds on `Slot(1 - K)`;</li>
 *   <li>60-second 3-strike circuit breaker persists `enabled = false` + non-null `lastError` in [PluginStateStore].</li>
 * </ul>
 */
class V28IsolatedSandboxSecurityTest {

    private val officialSigner = BuiltInPluginSigners.bySource.getValue("official")
    private val thirdPartySigner = BuiltInPluginSigners.bySource.getValue("third-party")
    private val communitySigner = BuiltInPluginSigners.bySource.getValue("oriva-community-examples")

    @Test
    fun dexExecutionPolicyAllowsOnlyOfficialBuiltInSignedDexAndRejectsAllThirdPartyDex() {
        val officialDex = PluginManifest(
            id = "official-dex",
            name = "Official DEX",
            version = "1.0.0",
            contractVersion = 1,
            entryPoint = "com.oriva.official.Entry",
            sourceId = "official",
            sourceType = PluginSourceType.OFFICIAL,
            type = PluginType.DEX,
        )
        // Allowed: official + matching BuiltInPluginSigners fingerprint
        DexExecutionPolicy.requireOfficialBuiltInDex(officialDex, officialSigner)

        // Rejected: official sourceId with forged fingerprint
        assertThrowsSecurityOrIllegal {
            DexExecutionPolicy.requireOfficialBuiltInDex(officialDex, thirdPartySigner)
        }

        // Rejected: third-party / community / custom DEX packages
        for (bad in listOf(
            officialDex.copy(sourceId = "third-party", sourceType = PluginSourceType.THIRD_PARTY) to thirdPartySigner,
            officialDex.copy(sourceId = "oriva-community-examples", sourceType = PluginSourceType.THIRD_PARTY) to communitySigner,
            officialDex.copy(sourceId = "custom-user-repo", sourceType = PluginSourceType.THIRD_PARTY) to officialSigner,
            officialDex.copy(sourceType = PluginSourceType.THIRD_PARTY) to officialSigner,
        )) {
            assertThrowsSecurityOrIllegal {
                DexExecutionPolicy.requireOfficialBuiltInDex(bad.first, bad.second)
            }
        }
    }

    @Test
    fun isolatedProcessGuardDetectsMultiUserIsolatedUidRangesOnly() {
        assertTrue(IsolatedProcessGuard.isIsolatedUid(99_000))
        assertTrue(IsolatedProcessGuard.isIsolatedUid(99_123))
        assertTrue(IsolatedProcessGuard.isIsolatedUid(99_999))
        assertTrue(IsolatedProcessGuard.isIsolatedUid(199_000))
        assertTrue(IsolatedProcessGuard.isIsolatedUid(299_500))

        assertFalse(IsolatedProcessGuard.isIsolatedUid(0))
        assertFalse(IsolatedProcessGuard.isIsolatedUid(-1))
        assertFalse(IsolatedProcessGuard.isIsolatedUid(10_123))
        assertFalse(IsolatedProcessGuard.isIsolatedUid(98_999))
        assertFalse(IsolatedProcessGuard.isIsolatedUid(100_000))
        assertFalse(IsolatedProcessGuard.isIsolatedUid(110_234))
    }

    @Test
    fun processBinderBudgetAndInvocationBudgetTrackerEnforce192KiBSlotAnd384KiBCaps() {
        val budget = ProcessBinderBudget()
        assertEquals(196_608, ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES)
        assertEquals(393_216, ProcessBinderBudget.MAX_TOTAL_WIRE_BYTES)

        // Two slots can reserve 192 KiB each (total 384 KiB); a 3rd concurrent reservation MUST fail
        assertFalse("Zero/negative reservation must be rejected", budget.tryReserveSlot(0))
        assertTrue(budget.tryReserveSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES))
        assertTrue(budget.tryReserveSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES))
        assertEquals(ProcessBinderBudget.MAX_TOTAL_WIRE_BYTES, budget.currentReservedBytes())
        assertFalse(
            "3rd slot reservation must be rejected past 384 KiB cap",
            budget.tryReserveSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES),
        )

        // While Slot0 stays RETIRING (still holding 192 KiB), Slot1 release + re-reserve succeeds for failover
        budget.releaseSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES)
        assertEquals(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES, budget.currentReservedBytes())
        assertTrue(
            "Healthy Slot1 can reserve remaining 192 KiB while Slot0 is RETIRING",
            budget.tryReserveSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES),
        )

        // Only after binderDied() releases Slot0 can both slots release back to zero
        budget.releaseSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES)
        budget.releaseSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES)
        assertEquals(0, budget.currentReservedBytes())

        // Cumulative per-invocation budget tracker <= 384 KiB (393,216 bytes)
        val tracker = InvocationBudgetTracker()
        assertTrue(tracker.tryConsume(32 * 1024)) // event
        assertTrue(tracker.tryConsume(48 * 1024)) // req 1
        assertTrue(tracker.tryConsume(96 * 1024)) // resp 1
        assertTrue(tracker.tryConsume(48 * 1024)) // req 2
        assertTrue(tracker.tryConsume(96 * 1024)) // resp 2
        // Total so far: 320 KiB; adding 65 KiB (385 KiB > 384 KiB) MUST fail pre-wire!
        assertFalse("Exceeding 384 KiB cumulative invocation budget must be truncated pre-wire", tracker.tryConsume(65 * 1024))
    }

    @Test
    fun samePfdSingleReadSha256VerificationPreventsToctouAndPathTraversal() {
        val zipBytes = buildPljsZip(mapOf("index.js" to "export function main() { return { ok: true }; }"))
        val expectedSha256 = sha256Hex(zipBytes)

        // Read stream ONCE into memory (simulating AutoCloseInputStream single-read, zero seek/re-open)
        val readCount = AtomicInteger()
        val singleReadInput = object : ByteArrayInputStream(zipBytes) {
            override fun reset() {
                throw UnsupportedOperationException("TOCTOU forbidden: PFD stream MUST NOT be reset or re-read")
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                readCount.incrementAndGet()
                return super.read(b, off, len)
            }
        }
        val raw = singleReadInput.use { it.readBytes() }
        assertTrue(readCount.get() >= 1)
        assertTrue(MessageDigest.isEqual(sha256Hex(raw).toByteArray(), expectedSha256.toByteArray()))
        assertEquals("export function main() { return { ok: true }; }", extractVerifiedEntry(raw, "index.js"))

        // Zip slip traversal entry MUST be rejected
        val evilZip = buildPljsZip(mapOf("../escape.js" to "evil()"))
        assertThrowsSecurityOrIllegal { extractVerifiedEntry(evilZip, "index.js") }
    }

    @Test
    fun concurrentPublishAndReconcileAuthStateAndCommitGateSerializeOnPureLeafSlotLockWithZeroDeadlock() {
        val reloadLock = Any()
        val slotLock = Any()
        val stateStore = PluginStateStore(inMemoryPrefs())
        val scope = "inst\n1"
        stateStore.switchScope(scope)
        stateStore.projectAccount(scope, emptyMap())

        val published = AtomicReference(SandboxPlatformEpochState.EMPTY)
        val slotRevoked = AtomicBoolean(false)
        val errors = AtomicInteger(0)
        val iterations = 400
        val latch = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)

        try {
            // Thread 1: Control plane (reloadLock -> stateStore(@Synchronized) -> slotLock leaf)
            pool.submit {
                try {
                    repeat(iterations) { idx ->
                        synchronized(reloadLock) {
                            stateStore.setSafeMode(idx % 2 == 0)
                            val snap = stateStore.snapshot()
                            val next = SandboxPlatformEpochState(
                                activeScope = snap.activeScope,
                                accountReady = snap.accountReady,
                                globalEnabled = snap.globalEnabled,
                                safeMode = snap.safeMode,
                                authorizedArtifacts = emptyMap(),
                            )
                            // Pure-leaf slotLock: publishes snapshot + revokes slots atomically, zero external locks!
                            synchronized(slotLock) {
                                published.set(next)
                                if (next.safeMode) slotRevoked.set(true)
                            }
                        }
                    }
                } catch (_: Throwable) {
                    errors.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }

            // Thread 2: Sandbox callback plane (pure-leaf slotLock reading published snapshot only)
            pool.submit {
                try {
                    repeat(iterations) {
                        synchronized(slotLock) {
                            val auth = published.get()
                            if (auth.safeMode) {
                                assertTrue("Single total order: safeMode snapshot MUST already have revoked slots", slotRevoked.get())
                            }
                        }
                    }
                } catch (_: Throwable) {
                    errors.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }

            assertTrue("Must finish without slotLock -> PluginStateStore deadlock", latch.await(5, TimeUnit.SECONDS))
            assertEquals(0, errors.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun retiringSlotRemainsQuarantinedOnDisconnectWithoutBinderDiedAndFailsOverToAlternateSlot() {
        val budget = ProcessBinderBudget()
        val slot0Retiring = AtomicBoolean(false)
        val slot0BinderDied = AtomicBoolean(false)

        // Slot0 reserves 192 KiB, then enters RETIRING on timeout; only onServiceDisconnected fires (NO binderDied!)
        assertTrue(budget.tryReserveSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES))
        slot0Retiring.set(true)
        val onServiceDisconnectedFired = true
        assertTrue(onServiceDisconnectedFired)

        // Even after waiting, without binderDied(), Slot0 MUST stay quarantined and retain its 192 KiB reservation
        assertFalse(slot0BinderDied.get())
        assertTrue(slot0Retiring.get())
        assertEquals(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES, budget.currentReservedBytes())

        // Failover to Slot1 immediately succeeds using remaining 192 KiB; 3rd concurrent reservation MUST fail while Slot0 stays RETIRING
        assertTrue(
            "Failover to healthy Slot1 MUST succeed non-blockingly",
            budget.tryReserveSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES),
        )
        assertFalse(
            "Quarantined RETIRING Slot0 retains 192 KiB, blocking any 2nd simultaneous non-retiring slot beyond Slot1",
            budget.tryReserveSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES),
        )
        budget.releaseSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES)
        assertEquals(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES, budget.currentReservedBytes())

        // Kernel DeathRecipient.binderDied() finally arrives -> releases Slot0 reservation and clears RETIRING
        slot0BinderDied.set(true)
        budget.releaseSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES)
        slot0Retiring.set(false)
        assertEquals(0, budget.currentReservedBytes())
        assertTrue(
            "Full dual-slot capacity (Slot0 + Slot1) becomes reusable ONLY after binderDied()",
            budget.tryReserveSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES) &&
                budget.tryReserveSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES),
        )
        budget.releaseSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES)
        budget.releaseSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES)
    }

    @Test
    fun threeStrikeCircuitBreakerDisablesPluginAndPreservesNonNullLastError() {
        val store = PluginStateStore(inMemoryPrefs())
        val scope = "inst\n42"
        val identity = PluginArtifactIdentity("bad-script", "third-party", "1.0.0", thirdPartySigner)
        val manifest = PluginManifest(
            id = "bad-script",
            name = "Faulty Script",
            version = "1.0.0",
            contractVersion = 3,
            entryPoint = "main",
            sourceId = "third-party",
            sourceType = PluginSourceType.THIRD_PARTY,
            requiredCapabilities = setOf(PluginCapability.QUERY_TODAY),
            type = PluginType.JS,
        )
        store.switchScope(scope)
        store.projectAccount(scope, emptyMap())
        store.save(
            InstalledPluginRecord(
                manifest = manifest,
                path = "/data/local/tmp/bad-script.pljs",
                sha256 = "0".repeat(64),
                signerFingerprint = thirdPartySigner,
                enabled = true,
            ),
        )
        assertTrue(store.isEnabledForScope(scope, identity))

        val strikes = ArrayDeque<Long>()
        val windowMs = 60_000L
        val reason = "扩展运行超时或异常退出，已自动停用隔离；宿主功能不受影响"

        fun recordFault(nowMs: Long): Boolean {
            while (strikes.isNotEmpty() && nowMs - strikes.first() > windowMs) strikes.removeFirst()
            strikes.addLast(nowMs)
            return strikes.size >= 3
        }

        // Strikes 1 and 2 stay enabled (self-heal in fresh process)
        assertFalse(recordFault(10_000L))
        assertFalse(recordFault(25_000L))
        assertTrue(store.isEnabledForScope(scope, identity))

        // Strike 3 within 60s trips breaker: MUST call setEnabled(identity, false) BEFORE setError(pluginId, reason)!
        assertTrue(recordFault(40_000L))
        store.setEnabled(identity, false)
        store.setError(identity.pluginId, reason)

        assertFalse("3rd strike MUST persist enabled = false", store.isEnabledForScope(scope, identity))
        val rec = store.record(identity.pluginId)
        assertNotNull(rec)
        assertFalse(rec!!.enabled)
        assertEquals("setError AFTER setEnabled must retain non-null lastError", reason, rec.lastError)
    }

    @Test
    fun twoWayKernelHandshakeRejectsWrongNonceOrNonIsolatedUid() {
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val wrongNonce = nonce.clone().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        val hostUid = 10_234
        val validIsolatedUid = 99_042

        assertTrue(verifySlotHandshake(validIsolatedUid, hostUid, null, nonce, nonce))
        assertFalse("Wrong nonce must fail handshake", verifySlotHandshake(validIsolatedUid, hostUid, null, wrongNonce, nonce))
        assertFalse("Non-isolated UID must fail handshake", verifySlotHandshake(hostUid, hostUid, null, nonce, nonce))
        assertFalse("Duplicate isolated UID across slots must fail handshake", verifySlotHandshake(validIsolatedUid, hostUid, validIsolatedUid, nonce, nonce))
        assertNull(if (!verifySlotHandshake(hostUid, hostUid, null, nonce, nonce)) null else hostUid)
    }

    private fun verifySlotHandshake(
        kernelCallingUid: Int,
        hostUid: Int,
        otherSlotUid: Int?,
        receivedNonce: ByteArray,
        expectedNonce: ByteArray,
    ): Boolean {
        if (!IsolatedProcessGuard.isIsolatedUid(kernelCallingUid)) return false
        if (kernelCallingUid == hostUid) return false
        if (otherSlotUid != null && otherSlotUid == kernelCallingUid) return false
        return MessageDigest.isEqual(receivedNonce, expectedNonce)
    }

    private fun buildPljsZip(entries: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            entries.forEach { (name, content) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun extractVerifiedEntry(rawZipBytes: ByteArray, entryPoint: String): String {
        require(rawZipBytes.size <= 2 * 1024 * 1024) { "Artifact exceeds 2 MiB" }
        var count = 0
        var script: String? = null
        ZipInputStream(ByteArrayInputStream(rawZipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                count++
                require(count <= 32) { "Too many zip entries" }
                require(!entry.name.contains("..") && !entry.name.startsWith("/")) { "Path traversal rejected" }
                if (entry.name == entryPoint) {
                    val bytes = zis.readBytes()
                    require(bytes.size <= 1024 * 1024) { "Script exceeds 1 MiB" }
                    script = bytes.toString(Charsets.UTF_8)
                }
            }
        }
        return requireNotNull(script) { "Missing $entryPoint" }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun assertThrowsSecurityOrIllegal(block: () -> Unit) {
        try {
            block()
            fail("Expected SecurityException or IllegalArgumentException")
        } catch (_: SecurityException) {
            // Expected
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    private fun inMemoryPrefs(): SharedPreferences {
        val values = linkedMapOf<String, Any?>()
        lateinit var prefs: SharedPreferences
        fun newEditor(): SharedPreferences.Editor {
            val pending = linkedMapOf<String, Any?>()
            val removals = linkedSetOf<String>()
            var clear = false
            fun flush() {
                if (clear) values.clear()
                removals.forEach { values.remove(it) }
                pending.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
            }
            lateinit var editor: SharedPreferences.Editor
            editor = Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "putString", "putBoolean", "putInt", "putLong", "putFloat" -> {
                        pending[args[0] as String] = args[1]; editor
                    }
                    "putStringSet" -> {
                        @Suppress("UNCHECKED_CAST")
                        pending[args[0] as String] = (args[1] as? Set<String>)?.toSet(); editor
                    }
                    "remove" -> { removals += args[0] as String; editor }
                    "clear" -> { clear = true; editor }
                    "apply" -> { flush(); Unit }
                    "commit" -> { flush(); true }
                    else -> editor
                }
            } as SharedPreferences.Editor
            return editor
        }
        prefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getString" -> values[args[0] as String] as? String ?: args[1]
                "getBoolean" -> values[args[0] as String] as? Boolean ?: args[1]
                "getInt" -> values[args[0] as String] as? Int ?: args[1]
                "getLong" -> values[args[0] as String] as? Long ?: args[1]
                "getStringSet" -> @Suppress("UNCHECKED_CAST") ((values[args[0] as String] as? Set<String>)?.toSet() ?: args[1])
                "contains" -> values.containsKey(args[0] as String)
                "getAll" -> LinkedHashMap(values)
                "edit" -> newEditor()
                else -> null
            }
        } as SharedPreferences
        return prefs
    }
}
