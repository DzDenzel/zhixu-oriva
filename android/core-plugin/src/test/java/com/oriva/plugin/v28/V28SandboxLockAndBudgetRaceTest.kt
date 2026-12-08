package com.oriva.plugin.v28

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.oriva.app.api.BuiltInPluginSigners
import com.oriva.plugin.EmptyPluginCapabilities
import com.oriva.plugin.EmptyPluginQueryProvider
import com.oriva.plugin.InstalledPluginRecord
import com.oriva.plugin.JsRuntimeLimits
import com.oriva.plugin.PluginAccountState
import com.oriva.plugin.PluginArtifactIdentity
import com.oriva.plugin.PluginCapability
import com.oriva.plugin.PluginManifest
import com.oriva.plugin.PluginPlatform
import com.oriva.plugin.PluginSourceStore
import com.oriva.plugin.PluginSourceType
import com.oriva.plugin.PluginStateStore
import com.oriva.plugin.PluginStorageProvider
import com.oriva.plugin.PluginType
import com.oriva.plugin.sandbox.IPluginHostCallback
import com.oriva.plugin.sandbox.IPluginSandboxWorker
import com.oriva.plugin.sandbox.IPluginSlotHandshakeCallback
import com.oriva.plugin.sandbox.IsolatedJsSandboxPool
import com.oriva.plugin.sandbox.PluginCrashCircuitBreaker
import com.oriva.plugin.sandbox.ProcessBinderBudget
import com.oriva.plugin.sandbox.QuickJsSandboxService
import com.oriva.plugin.sandbox.SandboxEvalResult
import com.oriva.plugin.sandbox.SandboxPlatformEpochState
import com.oriva.plugin.sandbox.SandboxSlotConnector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression tests against real [IsolatedJsSandboxPool] for Astra Findings #7
 * (PluginStateStore monitor NEVER acquired inside slotLock / commitGate) and #8
 * (binderDied vs evaluate finally single-release guarantee for 192 KiB Binder budget).
 */
class V28SandboxLockAndBudgetRaceTest {

    private val thirdPartySigner = BuiltInPluginSigners.bySource.getValue("third-party")

    @Test
    fun commitGateNeverAcquiresPluginStateStoreMonitorUnderSlotLockAndHasZeroDeadlock() {
        val stateStore = PluginStateStore(inMemoryPrefs())
        val scope = "inst\n10"
        val identity = PluginArtifactIdentity("demo-js", "third-party", "1.0.0", thirdPartySigner)
        val manifest = PluginManifest(
            id = "demo-js",
            name = "Demo JS",
            version = "1.0.0",
            contractVersion = 3,
            entryPoint = "index.js",
            sourceId = "third-party",
            sourceType = PluginSourceType.THIRD_PARTY,
            requiredCapabilities = setOf(PluginCapability.STORAGE),
            type = PluginType.JS,
        )
        val sha = "a".repeat(64)
        stateStore.switchScope(scope)
        stateStore.projectAccount(scope, emptyMap())
        stateStore.setGlobalEnabled(true)
        stateStore.setSafeMode(false)
        stateStore.save(
            InstalledPluginRecord(
                manifest = manifest,
                path = "/data/local/tmp/demo.pljs",
                sha256 = sha,
                signerFingerprint = thirdPartySigner,
                enabled = true,
            ),
        )

        val budget = ProcessBinderBudget()
        val isolatedUid = 99_101
        val hostUid = 10_101
        val isCurrentCallsInsideCommitLock = AtomicInteger(0)
        val stateStoreLockObservedInsideCommitLock = AtomicBoolean(false)
        val insideCommitLock = ThreadLocal.withInitial { false }

        val runtimeCurrent: () -> Boolean = {
            if (insideCommitLock.get() == true) {
                isCurrentCallsInsideCommitLock.incrementAndGet()
            }
            stateStore.isActiveScope(scope) && stateStore.isEnabledForScope(scope, identity)
        }

        val workerRef = AtomicReference<IPluginSandboxWorker>()
        val binderProxy = Proxy.newProxyInstance(
            IBinder::class.java.classLoader,
            arrayOf(IBinder::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "linkToDeath", "unlinkToDeath" -> Unit
                "isBinderAlive", "pingBinder" -> true
                else -> null
            }
        } as IBinder

        val connector = object : SandboxSlotConnector {
            override fun bindSlot(serviceClass: Class<out QuickJsSandboxService>, connection: ServiceConnection): Boolean {
                connection.onServiceConnected(null, binderProxy)
                return true
            }
            override fun unbindSlot(connection: ServiceConnection) = Unit
            override fun openReadOnlyPfd(file: File): ParcelFileDescriptor? = null
        }

        lateinit var pool: IsolatedJsSandboxPool
        val storageWrites = AtomicInteger(0)
        val storage = object : PluginStorageProvider {
            override fun get(pluginId: String, key: String): String? = null
            override fun set(pluginId: String, key: String, valueJson: String) = Unit
            override fun remove(pluginId: String, key: String) = Unit
            override fun list(pluginId: String, prefix: String?): List<Pair<String, String>> = emptyList()
            override fun setWithCommitGate(
                pluginId: String,
                key: String,
                valueJson: String,
                withCommitLock: (() -> Unit) -> Unit,
                commitGate: () -> Unit,
            ) {
                withCommitLock {
                    insideCommitLock.set(true)
                    try {
                        if (Thread.holdsLock(stateStore)) {
                            stateStoreLockObservedInsideCommitLock.set(true)
                        }
                        commitGate()
                        storageWrites.incrementAndGet()
                    } finally {
                        insideCommitLock.set(false)
                    }
                }
            }
        }

        val executor = Executors.newSingleThreadExecutor()
        val concurrentLatch = CountDownLatch(1)
        val concurrentErrors = AtomicInteger(0)
        try {
            val worker = object : IPluginSandboxWorker {
                override fun asBinder(): IBinder = binderProxy
                override fun handshakeHost(slotAuthNonce: ByteArray?, callback: IPluginSlotHandshakeCallback?) {
                    callback?.confirmSlotIdentity(slotAuthNonce)
                }
                override fun evaluate(
                    invocationId: Long,
                    slotGenerationEpoch: Long,
                    pluginId: String?,
                    artifactSha256: String?,
                    dataScopeDigest: String?,
                    entryPoint: String?,
                    artifactPfd: ParcelFileDescriptor?,
                    eventJsonUtf8: ByteArray?,
                    memoryBytes: Long,
                    stackBytes: Long,
                    timeoutMillis: Long,
                    callback: IPluginHostCallback?,
                ): ByteArray {
                    // Concurrently hammer publishAndReconcileAuthState while holding PluginStateStore monitor
                    val future = executor.submit {
                        try {
                            repeat(200) {
                                val next = SandboxPlatformEpochState.fromSnapshot(stateStore.snapshot()) { true }
                                pool.publishAndReconcileAuthState(next)
                            }
                        } catch (_: Throwable) {
                            concurrentErrors.incrementAndGet()
                        } finally {
                            concurrentLatch.countDown()
                        }
                    }
                    repeat(50) { idx ->
                        val resp = callback!!.postHostMessage(
                            invocationId,
                            slotGenerationEpoch,
                            """{"op":"storage.set","args":{"key":"k$idx","value":{"n":$idx}}}""".toByteArray(StandardCharsets.UTF_8),
                        )
                        val text = String(resp, StandardCharsets.UTF_8)
                        assertTrue("Expected ok response but got: $text", text.contains("\"ok\":true"))
                    }
                    future.get(5, TimeUnit.SECONDS)
                    return """{"ok":true,"result":"done"}""".toByteArray(StandardCharsets.UTF_8)
                }
            }
            workerRef.set(worker)

            pool = IsolatedJsSandboxPool(
                binderBudget = budget,
                circuitBreaker = PluginCrashCircuitBreaker(monotonicMs = System::currentTimeMillis),
                monotonicNanos = System::nanoTime,
                hostUidProvider = { hostUid },
                callerUidProvider = { isolatedUid },
                connector = connector,
                workerFromBinder = { workerRef.get() },
                handshakeCallbackFactory = { handler ->
                    object : IPluginSlotHandshakeCallback {
                        override fun asBinder(): IBinder = binderProxy
                        override fun confirmSlotIdentity(slotAuthNonce: ByteArray?) = handler(slotAuthNonce)
                    }
                },
                hostCallbackFactory = { handler ->
                    object : IPluginHostCallback {
                        override fun asBinder(): IBinder = binderProxy
                        override fun postHostMessage(
                            invocationId: Long,
                            slotGenerationEpoch: Long,
                            requestUtf8: ByteArray?,
                        ): ByteArray = handler(invocationId, slotGenerationEpoch, requestUtf8)
                    }
                },
            )
            pool.publishAndReconcileAuthState(SandboxPlatformEpochState.fromSnapshot(stateStore.snapshot()) { true })

            val res = pool.evaluate(
                boundDataScope = scope,
                identity = identity,
                artifactFile = File("demo.pljs"),
                entryPoint = "index.js",
                eventJson = "{}",
                limits = JsRuntimeLimits(),
                declaredCapabilities = setOf(PluginCapability.STORAGE),
                capabilities = EmptyPluginCapabilities,
                queries = EmptyPluginQueryProvider,
                storage = storage,
                isCurrent = runtimeCurrent,
            )

            assertTrue(concurrentLatch.await(5, TimeUnit.SECONDS))
            assertEquals(SandboxEvalResult.Success("done"), res)
            assertEquals(50, storageWrites.get())
            assertEquals(0, concurrentErrors.get())
            assertEquals(
                "commitGate under slotLock MUST NEVER call isCurrent() / acquire PluginStateStore monitor",
                0,
                isCurrentCallsInsideCommitLock.get(),
            )
            assertFalse(stateStoreLockObservedInsideCommitLock.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun handleSlotBinderDiedBeforeEvaluateFinallyReleasesBudgetAtMostOnceAndNeverExceeds384KiB() {
        val budget = ProcessBinderBudget()
        // Reserve Slot 1's 192 KiB independently to prove a double-release on Slot 0 would corrupt Slot 1's budget!
        assertTrue(budget.tryReserveSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES))
        assertEquals(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES, budget.availableBytes())

        val isolatedUid = 99_202
        val hostUid = 10_202
        val identity = PluginArtifactIdentity("crash-js", "third-party", "1.0.0", thirdPartySigner)
        val sha = "b".repeat(64)
        val scope = "inst\n20"

        val linkedDeathRecipient = AtomicReference<IBinder.DeathRecipient?>()
        val binderProxy = Proxy.newProxyInstance(
            IBinder::class.java.classLoader,
            arrayOf(IBinder::class.java),
        ) { _, method, args ->
            when (method.name) {
                "linkToDeath" -> {
                    linkedDeathRecipient.set(args[0] as IBinder.DeathRecipient)
                    Unit
                }
                "unlinkToDeath" -> Unit
                "isBinderAlive", "pingBinder" -> true
                else -> null
            }
        } as IBinder

        val connector = object : SandboxSlotConnector {
            override fun bindSlot(serviceClass: Class<out QuickJsSandboxService>, connection: ServiceConnection): Boolean {
                connection.onServiceConnected(null, binderProxy)
                return true
            }
            override fun unbindSlot(connection: ServiceConnection) = Unit
            override fun openReadOnlyPfd(file: File): ParcelFileDescriptor? = null
        }

        val worker = object : IPluginSandboxWorker {
            override fun asBinder(): IBinder = binderProxy
            override fun handshakeHost(slotAuthNonce: ByteArray?, callback: IPluginSlotHandshakeCallback?) {
                callback?.confirmSlotIdentity(slotAuthNonce)
            }
            override fun evaluate(
                invocationId: Long,
                slotGenerationEpoch: Long,
                pluginId: String?,
                artifactSha256: String?,
                dataScopeDigest: String?,
                entryPoint: String?,
                artifactPfd: ParcelFileDescriptor?,
                eventJsonUtf8: ByteArray?,
                memoryBytes: Long,
                stackBytes: Long,
                timeoutMillis: Long,
                callback: IPluginHostCallback?,
            ): ByteArray {
                // Simulate kernel binderDied firing concurrently BEFORE evaluate()'s finally unwinds
                linkedDeathRecipient.get()!!.binderDied()
                return """{"ok":false,"code":"INVOCATION_REVOKED","error":"died"}""".toByteArray(StandardCharsets.UTF_8)
            }
        }

        val pool = IsolatedJsSandboxPool(
            binderBudget = budget,
            circuitBreaker = PluginCrashCircuitBreaker(monotonicMs = System::currentTimeMillis),
            monotonicNanos = System::nanoTime,
            hostUidProvider = { hostUid },
            callerUidProvider = { isolatedUid },
            connector = connector,
            workerFromBinder = { worker },
            handshakeCallbackFactory = { handler ->
                object : IPluginSlotHandshakeCallback {
                    override fun asBinder(): IBinder = binderProxy
                    override fun confirmSlotIdentity(slotAuthNonce: ByteArray?) = handler(slotAuthNonce)
                }
            },
            hostCallbackFactory = { handler ->
                object : IPluginHostCallback {
                    override fun asBinder(): IBinder = binderProxy
                    override fun postHostMessage(
                        invocationId: Long,
                        slotGenerationEpoch: Long,
                        requestUtf8: ByteArray?,
                    ): ByteArray = handler(invocationId, slotGenerationEpoch, requestUtf8)
                }
            },
        )
        pool.publishAndReconcileAuthState(
            SandboxPlatformEpochState(
                activeScope = scope,
                accountReady = true,
                globalEnabled = true,
                safeMode = false,
                authorizedArtifacts = mapOf(
                    identity to SandboxPlatformEpochState.AuthorizedPluginSpec(
                        declaredCapabilities = emptySet(),
                        signerTrusted = true,
                        sourceType = PluginSourceType.THIRD_PARTY,
                        sha256 = sha,
                    ),
                ),
            ),
        )

        val result = pool.evaluate(
            boundDataScope = scope,
            identity = identity,
            artifactFile = File("crash.pljs"),
            entryPoint = "index.js",
            eventJson = "{}",
            limits = JsRuntimeLimits(),
            declaredCapabilities = emptySet(),
            capabilities = EmptyPluginCapabilities,
            queries = EmptyPluginQueryProvider,
            storage = com.oriva.plugin.EmptyPluginStorageProvider,
            isCurrent = { true },
        )

        assertTrue(result is SandboxEvalResult.FailedOpen)
        // Slot 0 MUST have released AT MOST ONCE, leaving Slot 1's 192 KiB intact!
        assertEquals(
            "Slot 0 release after binderDied must NOT double-release Slot 1's 192 KiB reservation",
            ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES,
            budget.currentReservedBytes(),
        )
        assertEquals(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES, budget.availableBytes())

        // Even a spurious duplicate binderDied callback MUST NOT release again
        linkedDeathRecipient.get()!!.binderDied()
        assertEquals(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES, budget.currentReservedBytes())

        // Release Slot 1 -> total available MUST equal exact 384 KiB
        budget.releaseSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES)
        assertEquals(0, budget.currentReservedBytes())
        assertEquals(ProcessBinderBudget.MAX_TOTAL_WIRE_BYTES, budget.availableBytes())
    }

    @Test
    fun pluginPlatformPublishesRevokedAuthEvenWhenOnCommittedThrowsOnDisableAndUninstall() {
        val tempRoot = Files.createTempDirectory("oriva-plugin-platform-test").toFile()
        val connector = object : SandboxSlotConnector {
            override fun bindSlot(serviceClass: Class<out QuickJsSandboxService>, connection: ServiceConnection): Boolean = false
            override fun unbindSlot(connection: ServiceConnection) = Unit
            override fun openReadOnlyPfd(file: File): ParcelFileDescriptor? = null
        }

        try {
            val stateStore = PluginStateStore(inMemoryPrefs())
            val sourceStore = PluginSourceStore(inMemoryPrefs())
            val sandboxPool = IsolatedJsSandboxPool(connector = connector)
            val platform = PluginPlatform(stateStore, sourceStore, sandboxPool)
            val scope = "inst\n30"
            val pluginId = "auth-pub-js"
            val identity = PluginArtifactIdentity(pluginId, "third-party", "1.0.0", thirdPartySigner)
            val manifest = PluginManifest(
                id = pluginId,
                name = "Auth Pub JS",
                version = "1.0.0",
                contractVersion = 3,
                entryPoint = "index.js",
                sourceId = "third-party",
                sourceType = PluginSourceType.THIRD_PARTY,
                requiredCapabilities = emptySet(),
                type = PluginType.JS,
            )
            val sha = "c".repeat(64)

            platform.setActiveScope(scope)
            val epoch = platform.accountProjectionEpoch(scope)!!
            platform.projectAccount(
                scope,
                epoch,
                mapOf(
                    pluginId to PluginAccountState(
                        sourceId = "third-party",
                        version = "1.0.0",
                        enabled = true,
                        signerSha256 = thirdPartySigner,
                    ),
                ),
            )
            platform.stateStore.save(
                InstalledPluginRecord(
                    manifest = manifest,
                    path = File(tempRoot, "auth.pljs").absolutePath,
                    sha256 = sha,
                    signerFingerprint = thirdPartySigner,
                    enabled = true,
                ),
            )
            platform.setGlobalEnabled(true)
            platform.setSafeMode(false)
            assertTrue(
                "Plugin must initially be authorized in publishedAuthSnapshot",
                platform.sandboxPool.publishedAuthSnapshot.get().isAuthorizedForOperation(scope, identity, null),
            )

            // 1) Disable with throwing onCommitted -> publishedAuthSnapshot MUST revoke immediately (even inside onCommitted) and stay revoked
            val seenAuthorizedDuringDisableCommit = AtomicBoolean(true)
            try {
                platform.setPluginEnabled(identity, enabled = false) {
                    seenAuthorizedDuringDisableCommit.set(
                        platform.sandboxPool.publishedAuthSnapshot.get().isAuthorizedForOperation(scope, identity, null),
                    )
                    throw IllegalStateException("Simulated SQLite outbox failure on disable")
                }
                org.junit.Assert.fail("Expected onCommitted exception to propagate")
            } catch (_: IllegalStateException) {
                // Expected
            }
            assertFalse(seenAuthorizedDuringDisableCommit.get())
            assertFalse(
                "publishedAuthSnapshot MUST reflect disabled plugin even if onCommitted threw",
                platform.sandboxPool.publishedAuthSnapshot.get().isAuthorizedForOperation(scope, identity, null),
            )

            // Re-enable cleanly, then test uninstall with throwing onCommitted
            assertTrue(platform.setPluginEnabled(identity, enabled = true))
            assertTrue(platform.sandboxPool.publishedAuthSnapshot.get().isAuthorizedForOperation(scope, identity, null))

            val seenAuthorizedDuringUninstallCommit = AtomicBoolean(true)
            try {
                platform.uninstall(pluginId) {
                    seenAuthorizedDuringUninstallCommit.set(
                        platform.sandboxPool.publishedAuthSnapshot.get().isAuthorizedForOperation(scope, identity, null),
                    )
                    throw IllegalStateException("Simulated SQLite outbox failure on uninstall")
                }
                org.junit.Assert.fail("Expected onCommitted exception to propagate")
            } catch (_: IllegalStateException) {
                // Expected
            }
            assertFalse(seenAuthorizedDuringUninstallCommit.get())
            assertFalse(
                "publishedAuthSnapshot MUST reflect uninstalled plugin even if onCommitted threw",
                platform.sandboxPool.publishedAuthSnapshot.get().isAuthorizedForOperation(scope, identity, null),
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun createHostCallbackStubFailureReleasesBinderBudgetAtMostOnceEvenAfterBinderDied() {
        val budget = ProcessBinderBudget()
        // Reserve Slot 1's 192 KiB independently so any double-release on Slot 0 would corrupt Slot 1's budget
        assertTrue(budget.tryReserveSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES))
        assertEquals(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES, budget.availableBytes())

        val isolatedUid = 99_303
        val hostUid = 10_303
        val identity = PluginArtifactIdentity("stub-fail-js", "third-party", "1.0.0", thirdPartySigner)
        val sha = "d".repeat(64)
        val scope = "inst\n40"

        val linkedDeathRecipient = AtomicReference<IBinder.DeathRecipient?>()
        val binderProxy = Proxy.newProxyInstance(
            IBinder::class.java.classLoader,
            arrayOf(IBinder::class.java),
        ) { _, method, args ->
            when (method.name) {
                "linkToDeath" -> {
                    linkedDeathRecipient.set(args[0] as IBinder.DeathRecipient)
                    Unit
                }
                "unlinkToDeath" -> Unit
                "isBinderAlive", "pingBinder" -> true
                else -> null
            }
        } as IBinder

        val connector = object : SandboxSlotConnector {
            override fun bindSlot(serviceClass: Class<out QuickJsSandboxService>, connection: ServiceConnection): Boolean {
                connection.onServiceConnected(null, binderProxy)
                return true
            }
            override fun unbindSlot(connection: ServiceConnection) = Unit
            override fun openReadOnlyPfd(file: File): ParcelFileDescriptor? = null
        }

        val worker = object : IPluginSandboxWorker {
            override fun asBinder(): IBinder = binderProxy
            override fun handshakeHost(slotAuthNonce: ByteArray?, callback: IPluginSlotHandshakeCallback?) {
                callback?.confirmSlotIdentity(slotAuthNonce)
            }
            override fun evaluate(
                invocationId: Long,
                slotGenerationEpoch: Long,
                pluginId: String?,
                artifactSha256: String?,
                dataScopeDigest: String?,
                entryPoint: String?,
                artifactPfd: ParcelFileDescriptor?,
                eventJsonUtf8: ByteArray?,
                memoryBytes: Long,
                stackBytes: Long,
                timeoutMillis: Long,
                callback: IPluginHostCallback?,
            ): ByteArray = error("evaluate must not be invoked when createHostCallbackStub fails")
        }

        val pool = IsolatedJsSandboxPool(
            binderBudget = budget,
            circuitBreaker = PluginCrashCircuitBreaker(monotonicMs = System::currentTimeMillis),
            monotonicNanos = System::nanoTime,
            hostUidProvider = { hostUid },
            callerUidProvider = { isolatedUid },
            connector = connector,
            workerFromBinder = { worker },
            handshakeCallbackFactory = { handler ->
                object : IPluginSlotHandshakeCallback {
                    override fun asBinder(): IBinder = binderProxy
                    override fun confirmSlotIdentity(slotAuthNonce: ByteArray?) = handler(slotAuthNonce)
                }
            },
            hostCallbackFactory = { _ ->
                throw IllegalStateException("Simulated createHostCallbackStub failure")
            },
        )
        pool.publishAndReconcileAuthState(
            SandboxPlatformEpochState(
                activeScope = scope,
                accountReady = true,
                globalEnabled = true,
                safeMode = false,
                authorizedArtifacts = mapOf(
                    identity to SandboxPlatformEpochState.AuthorizedPluginSpec(
                        declaredCapabilities = emptySet(),
                        signerTrusted = true,
                        sourceType = PluginSourceType.THIRD_PARTY,
                        sha256 = sha,
                    ),
                ),
            ),
        )

        try {
            pool.evaluate(
                boundDataScope = scope,
                identity = identity,
                artifactFile = File("stub-fail.pljs"),
                entryPoint = "index.js",
                eventJson = "{}",
                limits = JsRuntimeLimits(),
                declaredCapabilities = emptySet(),
                capabilities = EmptyPluginCapabilities,
                queries = EmptyPluginQueryProvider,
                storage = com.oriva.plugin.EmptyPluginStorageProvider,
                isCurrent = { true },
            )
            org.junit.Assert.fail("Expected createHostCallbackStub failure to propagate")
        } catch (_: IllegalStateException) {
            // Expected
        }

        // finally released Slot 0's 192 KiB once; Slot 1's 192 KiB remains intact
        assertEquals(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES, budget.currentReservedBytes())
        assertEquals(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES, budget.availableBytes())

        // Subsequent binderDied on Slot 0 MUST NOT release budget a second time!
        linkedDeathRecipient.get()!!.binderDied()
        assertEquals(
            "binderDied after createHostCallbackStub failure must NOT double-release Slot 1's 192 KiB",
            ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES,
            budget.currentReservedBytes(),
        )

        budget.releaseSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES)
        assertEquals(0, budget.currentReservedBytes())
        assertEquals(ProcessBinderBudget.MAX_TOTAL_WIRE_BYTES, budget.availableBytes())
    }

    private fun inMemoryPrefs(): SharedPreferences {
        val values = linkedMapOf<String, Any?>()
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
        return Proxy.newProxyInstance(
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
    }
}
