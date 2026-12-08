package com.oriva.plugin.sandbox

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import com.oriva.app.api.InvocationRevokedException
import com.oriva.plugin.JsPluginBridge
import com.oriva.plugin.JsRuntimeLimits
import com.oriva.plugin.PluginArtifactIdentity
import com.oriva.plugin.PluginCapabilities
import com.oriva.plugin.PluginCapability
import com.oriva.plugin.PluginQueryProvider
import com.oriva.plugin.PluginStorageProvider
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

sealed class SandboxEvalResult {
    data class Success(val rawJson: String) : SandboxEvalResult()
    data class ScriptError(val message: String) : SandboxEvalResult()
    data class FailedOpen(val message: String) : SandboxEvalResult()
}

internal interface SandboxSlotConnector {
    fun bindSlot(serviceClass: Class<out QuickJsSandboxService>, connection: ServiceConnection): Boolean
    fun unbindSlot(connection: ServiceConnection)
    fun openReadOnlyPfd(file: File): ParcelFileDescriptor?
}

internal class AndroidSandboxSlotConnector(
    private val appContext: Context,
) : SandboxSlotConnector {
    override fun bindSlot(serviceClass: Class<out QuickJsSandboxService>, connection: ServiceConnection): Boolean =
        appContext.bindService(Intent(appContext, serviceClass), connection, Context.BIND_AUTO_CREATE)

    override fun unbindSlot(connection: ServiceConnection) {
        runCatching { appContext.unbindService(connection) }
    }

    override fun openReadOnlyPfd(file: File): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
}

/**
 * 2-slot isolated QuickJS worker pool (§5.2).
 *
 * Strictly maintains a single acyclic lock hierarchy where [slotLock] is a 100% pure leaf lock:
 * - Zero calls to `PluginStateStore`, `PluginPlatform`, `RecordStore`, `Context.bindService`/`unbindService`,
 *   or any external monitor inside `synchronized(slotLock)`.
 * - Releases a retiring slot's `192 KiB` [ProcessBinderBudget] reservation and transitions `RETIRING -> UNBOUND_READY`
 *   ONLY upon kernel [IBinder.DeathRecipient.binderDied].
 */
class IsolatedJsSandboxPool internal constructor(
    private val binderBudget: ProcessBinderBudget = ProcessBinderBudget.shared,
    internal val circuitBreaker: PluginCrashCircuitBreaker = PluginCrashCircuitBreaker(),
    private val monotonicNanos: () -> Long = SystemClock::elapsedRealtimeNanos,
    private val hostUidProvider: () -> Int = { Process.myUid() },
    private val callerUidProvider: () -> Int = { Binder.getCallingUid() },
    private val connector: SandboxSlotConnector,
    private val random: SecureRandom = SecureRandom(),
    private val evalTimeoutMs: Long = DEFAULT_EVAL_WATCHDOG_MS,
    private val idleUnbindMs: Long = DEFAULT_IDLE_UNBIND_MS,
    private val workerFromBinder: (IBinder) -> IPluginSandboxWorker = { IPluginSandboxWorker.Stub.asInterface(it) },
    private val handshakeCallbackFactory: ((ByteArray?) -> Unit) -> IPluginSlotHandshakeCallback = { handler ->
        object : IPluginSlotHandshakeCallback.Stub() {
            override fun confirmSlotIdentity(slotAuthNonce: ByteArray?) = handler(slotAuthNonce)
        }
    },
    private val hostCallbackFactory: ((Long, Long, ByteArray?) -> ByteArray) -> IPluginHostCallback = { handler ->
        object : IPluginHostCallback.Stub() {
            override fun postHostMessage(
                invocationId: Long,
                slotGenerationEpoch: Long,
                requestUtf8: ByteArray?,
            ): ByteArray = handler(invocationId, slotGenerationEpoch, requestUtf8)
        }
    },
) {
    constructor(context: Context) : this(
        connector = AndroidSandboxSlotConnector(context.applicationContext),
    )

    companion object {
        const val MAX_SLOTS = 2
        const val DEFAULT_EVAL_WATCHDOG_MS = 2_500L
        const val DEFAULT_BIND_TIMEOUT_MS = 3_000L
        const val DEFAULT_IDLE_UNBIND_MS = 60_000L

        private val INVOCATION_REVOKED_BYTES =
            """{"ok":false,"code":"INVOCATION_REVOKED","error":"Plugin scope or state changed"}"""
                .toByteArray(Charsets.UTF_8)
    }

    internal enum class SlotState {
        UNBOUND_READY,
        BINDING,
        READY,
        RUNNING,
        RETIRING,
    }

    internal class SlotEntry(
        val slotIndex: Int,
        val serviceClass: Class<out QuickJsSandboxService>,
    ) {
        var state: SlotState = SlotState.UNBOUND_READY
        var worker: IPluginSandboxWorker? = null
        var rawBinder: IBinder? = null
        var deathRecipient: IBinder.DeathRecipient? = null
        var connection: ServiceConnection? = null
        var pinnedIsolatedUid: Int = -1
        var lastRetiredIsolatedUid: Int = -1
        var boundDataScope: String? = null
        var boundIdentity: PluginArtifactIdentity? = null
        var artifactUploadedToProcess: Boolean = false
        var slotGenerationEpoch: Long = 0L
        var invocationActive: Boolean = false
        var activeInvocationId: Long = 0L
        var invocationDeadlineNanos: Long = 0L
        var activeCallbackStub: IPluginHostCallback? = null
        var budgetReservedForSlot: Boolean = false
        var budgetReservationEpoch: Long = 0L
        var idleUnbindTask: ScheduledFuture<*>? = null
        var pendingNonce: ByteArray? = null
        var pendingBindFuture: CompletableFuture<IBinder>? = null
    }

    private val slotLock = Any()
    internal val publishedAuthSnapshot = AtomicReference(SandboxPlatformEpochState.EMPTY)
    private var nextInvocationId: Long = 0L
    private val slots = arrayOf(
        SlotEntry(0, QuickJsSandboxService.Slot0::class.java),
        SlotEntry(1, QuickJsSandboxService.Slot1::class.java),
    )

    private val workerExecutor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "oriva-sandbox-rpc").apply { isDaemon = true }
    }
    private val timerExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "oriva-sandbox-timer").apply { isDaemon = true }
    }

    @Volatile
    var onCircuitBreakerTripped: ((scope: String, identity: PluginArtifactIdentity, reason: String) -> Unit)? = null

    /**
     * Atomically publishes the immutable authorization snapshot AND revokes any disallowed active slots
     * under a single critical section of the pure leaf lock [slotLock] (§5.2.3 R4-4b).
     */
    fun publishAndReconcileAuthState(nextState: SandboxPlatformEpochState) {
        val connectionsToUnbind = mutableListOf<ServiceConnection>()
        synchronized(slotLock) {
            publishedAuthSnapshot.set(nextState)
            for (slot in slots) {
                val scope = slot.boundDataScope ?: continue
                val identity = slot.boundIdentity ?: continue
                if (!nextState.isAuthorizedForOperation(scope, identity, null)) {
                    collectRevokeLocked(slot, connectionsToUnbind)
                }
            }
        }
        connectionsToUnbind.forEach { connector.unbindSlot(it) }
    }

    fun resetCircuitBreaker(scope: String, identity: PluginArtifactIdentity) {
        circuitBreaker.reset(scope, identity)
    }

    fun clearCircuitBreaker() {
        circuitBreaker.clearAll()
    }

    fun evaluate(
        boundDataScope: String,
        identity: PluginArtifactIdentity,
        artifactFile: File,
        entryPoint: String,
        eventJson: String,
        limits: JsRuntimeLimits,
        declaredCapabilities: Set<PluginCapability>,
        capabilities: PluginCapabilities,
        queries: PluginQueryProvider,
        storage: PluginStorageProvider,
        isCurrent: () -> Boolean,
    ): SandboxEvalResult {
        if (!isCurrent()) {
            return SandboxEvalResult.FailedOpen("插件上下文已失效")
        }
        val currentAuth = publishedAuthSnapshot.get()
        if (!currentAuth.isAuthorizedForOperation(boundDataScope, identity, null)) {
            return SandboxEvalResult.FailedOpen("插件授权状态已变更")
        }
        val expectedArtifactSha256 = currentAuth.authorizedArtifacts[identity]?.sha256
            ?.takeIf { it.length == 64 }
            ?: return SandboxEvalResult.FailedOpen("插件校验摘要缺失")

        val eventBytes = eventJson.toByteArray(Charsets.UTF_8)
        if (eventBytes.size > InvocationBudgetTracker.MAX_EVENT_BYTES) {
            return SandboxEvalResult.FailedOpen("事件负载超过沙箱传输上限")
        }

        val (slotIndex, connectionToRetire) = selectOrPrepareSlot(boundDataScope, identity)
        if (connectionToRetire != null) {
            connector.unbindSlot(connectionToRetire)
        }
        if (slotIndex < 0) {
            return SandboxEvalResult.FailedOpen(PluginCrashCircuitBreaker.TRIPPED_MESSAGE)
        }

        if (!ensureSlotConnectedAndPinned(slotIndex, boundDataScope, identity)) {
            return recordStrikeAndFailOpen(boundDataScope, identity, PluginCrashCircuitBreaker.TRIPPED_MESSAGE)
        }

        if (!binderBudget.tryReserveSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES)) {
            return SandboxEvalResult.FailedOpen("沙箱 Binder 并发预算已满，宿主功能不受影响")
        }

        var setupEpoch: Long? = null
        var watchdogFuture: ScheduledFuture<*>? = null
        var artifactPfd: ParcelFileDescriptor? = null

        try {
            val invocationBudget = InvocationBudgetTracker()
            if (!invocationBudget.tryConsumeEvent(eventBytes.size)) {
                return SandboxEvalResult.FailedOpen("事件负载超出预算")
            }

            val setup = synchronized(slotLock) {
                val slot = slots[slotIndex]
                if (slot.state != SlotState.READY ||
                    slot.pinnedIsolatedUid <= 0 ||
                    slot.boundDataScope != boundDataScope ||
                    slot.boundIdentity != identity ||
                    !publishedAuthSnapshot.get().isAuthorizedForOperation(boundDataScope, identity, null)
                ) {
                    return@synchronized null
                }
                val worker = slot.worker ?: return@synchronized null
                val epoch = slot.slotGenerationEpoch + 1
                val invId = nextInvocationId + 1
                val expectedIsoUid = slot.pinnedIsolatedUid
                val needsPfd = !slot.artifactUploadedToProcess
                val deadlineNanos = monotonicNanos() + TimeUnit.MILLISECONDS.toNanos(evalTimeoutMs)

                val callbackStub = createHostCallbackStub(
                    slot = slot,
                    expectedIsolatedUid = expectedIsoUid,
                    expectedInvocationId = invId,
                    expectedEpoch = epoch,
                    boundDataScope = boundDataScope,
                    identity = identity,
                    declaredCapabilities = declaredCapabilities,
                    capabilities = capabilities,
                    queries = queries,
                    storage = storage,
                    invocationBudget = invocationBudget,
                    isCurrent = isCurrent,
                )

                // Commit slot ownership, budget transfer, and setupEpoch atomically as non-throwing tail.
                slot.idleUnbindTask?.cancel(false)
                slot.idleUnbindTask = null
                slot.slotGenerationEpoch = epoch
                nextInvocationId = invId
                slot.state = SlotState.RUNNING
                slot.invocationActive = true
                slot.activeInvocationId = invId
                slot.invocationDeadlineNanos = deadlineNanos
                slot.activeCallbackStub = callbackStub
                slot.budgetReservedForSlot = true
                slot.budgetReservationEpoch = epoch
                setupEpoch = epoch
                ActiveInvocationSetup(invId, epoch, needsPfd, worker, callbackStub)
            } ?: return SandboxEvalResult.FailedOpen("沙箱槽位状态已变更")

            if (setup.needsPfd) {
                artifactPfd = runCatching { connector.openReadOnlyPfd(artifactFile) }.getOrElse {
                    retireAfterError(slotIndex, setup.epoch)
                    return recordStrikeAndFailOpen(boundDataScope, identity, "无法安全打开插件包")
                }
            }

            watchdogFuture = timerExecutor.schedule(
                { retireSlotOnWatchdog(slotIndex, setup.epoch) },
                evalTimeoutMs,
                TimeUnit.MILLISECONDS,
            )

            val scopeDigest = sha256Hex(boundDataScope)
            val rpcFuture = workerExecutor.submit<ByteArray> {
                setup.worker.evaluate(
                    setup.invocationId,
                    setup.epoch,
                    identity.pluginId,
                    expectedArtifactSha256,
                    scopeDigest,
                    entryPoint,
                    artifactPfd,
                    eventBytes,
                    limits.memoryBytes,
                    limits.stackBytes,
                    limits.timeoutMillis,
                    setup.callbackStub,
                )
            }

            val rawResponse = try {
                rpcFuture.get(evalTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (timeout: TimeoutException) {
                rpcFuture.cancel(true)
                retireAfterError(slotIndex, setup.epoch)
                return recordStrikeAndFailOpen(boundDataScope, identity, "扩展运行超时，已隔离终止")
            } catch (err: Throwable) {
                retireAfterError(slotIndex, setup.epoch)
                return recordStrikeAndFailOpen(
                    boundDataScope,
                    identity,
                    err.cause?.message ?: err.message ?: "扩展沙箱异常退出",
                )
            }

            watchdogFuture.cancel(false)

            if (rawResponse == null || !invocationBudget.tryConsumeResult(rawResponse.size)) {
                finishNormalInvocation(slotIndex, setup.epoch, artifactUploaded = !setup.needsPfd)
                return SandboxEvalResult.ScriptError("Plugin result payload exceeded Binder budget")
            }

            val (ok, obj) = runCatching { QuickJsSandboxService.parseResultEnvelope(rawResponse) }
                .getOrElse {
                    retireAfterError(slotIndex, setup.epoch)
                    return recordStrikeAndFailOpen(boundDataScope, identity, "无效沙箱响应")
                }

            val stillClean = synchronized(slotLock) {
                val slot = slots[slotIndex]
                slot.invocationActive && slot.slotGenerationEpoch == setup.epoch && slot.state == SlotState.RUNNING
            }
            if (!stillClean) {
                return SandboxEvalResult.FailedOpen("插件调用已撤销")
            }

            if (ok) {
                finishNormalInvocation(slotIndex, setup.epoch, artifactUploaded = true)
                val resultText = (obj["result"] as? JsonPrimitive)?.content ?: ""
                return SandboxEvalResult.Success(resultText)
            }

            val errCode = (obj["code"] as? JsonPrimitive)?.content.orEmpty()
            val errMsg = (obj["error"] as? JsonPrimitive)?.content.orEmpty()
            return when (errCode) {
                "TIMEOUT" -> {
                    retireAfterError(slotIndex, setup.epoch)
                    recordStrikeAndFailOpen(boundDataScope, identity, errMsg.ifBlank { "扩展运行超时" })
                }
                "INVOCATION_REVOKED" -> {
                    finishNormalInvocation(slotIndex, setup.epoch, artifactUploaded = true)
                    SandboxEvalResult.FailedOpen("插件授权状态已变更")
                }
                else -> {
                    finishNormalInvocation(slotIndex, setup.epoch, artifactUploaded = true)
                    SandboxEvalResult.ScriptError(errMsg.ifBlank { "JS plugin execution failed" })
                }
            }
        } finally {
            watchdogFuture?.cancel(false)
            runCatching { artifactPfd?.close() }
            val claimedEpoch = setupEpoch
            val shouldRelease = if (claimedEpoch == null) {
                true
            } else {
                synchronized(slotLock) {
                    val slot = slots[slotIndex]
                    val claim = slot.state != SlotState.RETIRING &&
                        slot.budgetReservedForSlot &&
                        slot.budgetReservationEpoch == claimedEpoch
                    if (claim) {
                        slot.budgetReservedForSlot = false
                        slot.budgetReservationEpoch = 0L
                    }
                    claim
                }
            }
            if (shouldRelease) {
                binderBudget.releaseSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES)
            }
        }
    }

    private fun createHostCallbackStub(
        slot: SlotEntry,
        expectedIsolatedUid: Int,
        expectedInvocationId: Long,
        expectedEpoch: Long,
        boundDataScope: String,
        identity: PluginArtifactIdentity,
        declaredCapabilities: Set<PluginCapability>,
        capabilities: PluginCapabilities,
        queries: PluginQueryProvider,
        storage: PluginStorageProvider,
        invocationBudget: InvocationBudgetTracker,
        isCurrent: () -> Boolean,
    ): IPluginHostCallback {
        lateinit var callbackRef: IPluginHostCallback
        callbackRef = hostCallbackFactory { invocationId, slotGenerationEpoch, requestUtf8 ->
            if (callerUidProvider() != expectedIsolatedUid) {
                throw SecurityException("Unexpected callback caller UID")
            }
            if (invocationId != expectedInvocationId || slotGenerationEpoch != expectedEpoch) {
                return@hostCallbackFactory INVOCATION_REVOKED_BYTES
            }
            val callbackActive = synchronized(slotLock) {
                isInvocationActiveAndFreshLocked(slot, expectedEpoch, callbackRef, boundDataScope, identity, null)
            }
            if (!callbackActive || !isCurrent()) {
                return@hostCallbackFactory INVOCATION_REVOKED_BYTES
            }
            val req = requestUtf8 ?: return@hostCallbackFactory INVOCATION_REVOKED_BYTES
            if (!invocationBudget.tryConsumeRequest(req.size)) {
                return@hostCallbackFactory InvocationBudgetTracker.compactPayloadTooLargeJson()
            }
            val bridge = JsPluginBridge(
                declared = declaredCapabilities,
                capabilities = capabilities,
                queries = queries,
                pluginId = identity.pluginId,
                storage = storage,
                isCurrent = {
                    synchronized(slotLock) {
                        isInvocationActiveAndFreshLocked(slot, expectedEpoch, callbackRef, boundDataScope, identity, null)
                    }
                },
                withCommitLock = { block -> synchronized(slotLock) { block() } },
                commitGate = { requiredCapability ->
                    val ok = isInvocationActiveAndFreshLocked(
                        slot = slot,
                        expectedEpoch = expectedEpoch,
                        expectedCallback = callbackRef,
                        boundDataScope = boundDataScope,
                        identity = identity,
                        requiredCapability = requiredCapability,
                    )
                    if (!ok) {
                        throw InvocationRevokedException("Plugin scope or state changed")
                    }
                },
            )
            val respBytes = try {
                bridge.postMessage(req.toString(Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
            } catch (_: InvocationRevokedException) {
                return@hostCallbackFactory INVOCATION_REVOKED_BYTES
            }
            if (!invocationBudget.tryConsumeResponse(respBytes.size)) {
                return@hostCallbackFactory InvocationBudgetTracker.compactPayloadTooLargeJson()
            }
            respBytes
        }
        return callbackRef
    }

    /**
     * Pure leaf-lock commit-gate verifier (§5.2.3).
     * MUST only touch [slot] fields, [monotonicNanos], and [publishedAuthSnapshot] — NEVER external locks.
     */
    internal fun isInvocationActiveAndFreshLocked(
        slot: SlotEntry,
        expectedEpoch: Long,
        expectedCallback: IPluginHostCallback,
        boundDataScope: String,
        identity: PluginArtifactIdentity,
        requiredCapability: PluginCapability?,
    ): Boolean {
        if (!slot.invocationActive) return false
        if (slot.slotGenerationEpoch != expectedEpoch) return false
        if (slot.activeCallbackStub !== expectedCallback) return false
        if (monotonicNanos() >= slot.invocationDeadlineNanos) return false
        if (slot.boundDataScope != boundDataScope || slot.boundIdentity != identity) return false
        return publishedAuthSnapshot.get().isAuthorizedForOperation(boundDataScope, identity, requiredCapability)
    }

    private fun selectOrPrepareSlot(
        boundDataScope: String,
        identity: PluginArtifactIdentity,
    ): Pair<Int, ServiceConnection?> = synchronized(slotLock) {
        // 1. Exact matching READY slot
        slots.firstOrNull {
            it.state == SlotState.READY &&
                it.boundDataScope == boundDataScope &&
                it.boundIdentity == identity
        }?.let { return@synchronized it.slotIndex to null }

        // 2. Clean UNBOUND_READY slot
        slots.firstOrNull { it.state == SlotState.UNBOUND_READY }?.let {
            return@synchronized it.slotIndex to null
        }

        // 3. Reclaim an idle READY slot holding a different tuple -> retire it and failover if other slot is ready?
        // Only if the other slot is UNBOUND_READY/READY; otherwise return -1 (do not block awaiting binderDied).
        val idleDifferent = slots.firstOrNull { it.state == SlotState.READY }
        if (idleDifferent != null) {
            val conn = mutableListOf<ServiceConnection>()
            collectRevokeLocked(idleDifferent, conn)
            val failover = slots.firstOrNull { it.slotIndex != idleDifferent.slotIndex && it.state == SlotState.UNBOUND_READY }
            return@synchronized (failover?.slotIndex ?: -1) to conn.firstOrNull()
        }

        -1 to null
    }

    private fun ensureSlotConnectedAndPinned(
        slotIndex: Int,
        boundDataScope: String,
        identity: PluginArtifactIdentity,
    ): Boolean {
        var needsBind = false
        var serviceClass: Class<out QuickJsSandboxService>? = null
        var nonce: ByteArray? = null
        var bindFuture: CompletableFuture<IBinder>? = null
        var connection: ServiceConnection? = null

        synchronized(slotLock) {
            val slot = slots[slotIndex]
            if (slot.state == SlotState.READY &&
                slot.pinnedIsolatedUid > 0 &&
                slot.boundDataScope == boundDataScope &&
                slot.boundIdentity == identity
            ) {
                return true
            }
            if (slot.state != SlotState.UNBOUND_READY) {
                return false
            }
            needsBind = true
            serviceClass = slot.serviceClass
            val generatedNonce = ByteArray(QuickJsSandboxService.NONCE_BYTES).also { random.nextBytes(it) }
            val future = CompletableFuture<IBinder>()
            nonce = generatedNonce
            bindFuture = future
            slot.state = SlotState.BINDING
            slot.boundDataScope = boundDataScope
            slot.boundIdentity = identity
            slot.artifactUploadedToProcess = false
            slot.pinnedIsolatedUid = -1
            slot.slotGenerationEpoch++
            slot.pendingNonce = generatedNonce
            slot.pendingBindFuture = future
            connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    if (service == null) {
                        future.completeExceptionally(IllegalStateException("Null sandbox binder"))
                    } else {
                        future.complete(service)
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    handleServiceDisconnected(slotIndex, this)
                }

                override fun onBindingDied(name: ComponentName?) {
                    handleServiceDisconnected(slotIndex, this)
                }
            }.also { slot.connection = it }
        }

        if (!needsBind) return false
        val conn = checkNotNull(connection)
        val future = checkNotNull(bindFuture)
        val expectedNonce = checkNotNull(nonce)
        val targetClass = checkNotNull(serviceClass)

        val boundOk = runCatching { connector.bindSlot(targetClass, conn) }.getOrDefault(false)
        if (!boundOk) {
            // bindService failed before any IBinder was delivered -> reset directly per §5.2.3
            synchronized(slotLock) {
                val slot = slots[slotIndex]
                if (slot.connection === conn && slot.rawBinder == null) {
                    resetUnboundBeforeBinderLocked(slot)
                }
            }
            connector.unbindSlot(conn)
            return false
        }

        val serviceBinder = try {
            future.get(DEFAULT_BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            var shouldUnbind = false
            synchronized(slotLock) {
                val slot = slots[slotIndex]
                if (slot.connection === conn) {
                    if (slot.rawBinder == null) {
                        resetUnboundBeforeBinderLocked(slot)
                    } else {
                        slot.state = SlotState.RETIRING
                    }
                    shouldUnbind = true
                }
            }
            if (shouldUnbind) connector.unbindSlot(conn)
            return false
        }

        val deathRecipient = IBinder.DeathRecipient {
            handleSlotBinderDied(slotIndex, serviceBinder)
        }
        try {
            serviceBinder.linkToDeath(deathRecipient, 0)
        } catch (_: RemoteException) {
            connector.unbindSlot(conn)
            handleSlotBinderDied(slotIndex, serviceBinder)
            return false
        }

        val worker = workerFromBinder(serviceBinder)
        synchronized(slotLock) {
            val slot = slots[slotIndex]
            if (slot.connection !== conn || slot.state != SlotState.BINDING) {
                return false
            }
            slot.rawBinder = serviceBinder
            slot.deathRecipient = deathRecipient
            slot.worker = worker
        }

        val handshakeStub = handshakeCallbackFactory { slotAuthNonce ->
            val kernelIsolatedUid = callerUidProvider()
            val myHostUid = hostUidProvider()
            synchronized(slotLock) {
                val slot = slots[slotIndex]
                val expected = slot.pendingNonce
                slot.pendingNonce = null
                if (expected == null ||
                    slotAuthNonce == null ||
                    !MessageDigest.isEqual(slotAuthNonce, expected)
                ) {
                    throw SecurityException("Sandbox slotAuthNonce mismatch")
                }
                if (!IsolatedProcessGuard.isIsolatedUid(kernelIsolatedUid) ||
                    kernelIsolatedUid == myHostUid ||
                    kernelIsolatedUid == slot.lastRetiredIsolatedUid
                ) {
                    throw SecurityException("Invalid kernel isolated UID: $kernelIsolatedUid")
                }
                val duplicateUid = slots.any {
                    it.slotIndex != slotIndex &&
                        it.pinnedIsolatedUid == kernelIsolatedUid &&
                        it.state != SlotState.UNBOUND_READY
                }
                if (duplicateUid) {
                    throw SecurityException("Duplicate isolated UID across slots")
                }
                slot.pinnedIsolatedUid = kernelIsolatedUid
            }
        }

        val handshakeOk = runCatching {
            worker.handshakeHost(expectedNonce, handshakeStub)
            synchronized(slotLock) {
                val slot = slots[slotIndex]
                slot.connection === conn &&
                    slot.state == SlotState.BINDING &&
                    slot.pinnedIsolatedUid > 0
            }
        }.getOrDefault(false)

        if (!handshakeOk) {
            retireSlotWithConnection(slotIndex, conn)
            return false
        }

        synchronized(slotLock) {
            val slot = slots[slotIndex]
            if (slot.connection === conn && slot.state == SlotState.BINDING && slot.pinnedIsolatedUid > 0) {
                slot.state = SlotState.READY
                return true
            }
        }
        return false
    }

    /**
     * ServiceConnection disconnect does NOT mark RETIRING slot ready or release its 192 KiB budget;
     * only [handleSlotBinderDied] can do that (§5.2.3).
     */
    internal fun handleServiceDisconnected(slotIndex: Int, conn: ServiceConnection) {
        var unbindConn: ServiceConnection? = null
        synchronized(slotLock) {
            val slot = slots[slotIndex]
            if (slot.connection !== conn) return
            slot.pendingBindFuture?.completeExceptionally(DeadObjectException("Sandbox disconnected"))
            slot.invocationActive = false
            slot.activeCallbackStub = null
            slot.slotGenerationEpoch++
            slot.idleUnbindTask?.cancel(false)
            slot.idleUnbindTask = null
            if (slot.rawBinder != null) {
                slot.state = SlotState.RETIRING
                unbindConn = conn
            } else {
                // Never received an IBinder -> safe to reset directly
                resetUnboundBeforeBinderLocked(slot)
                unbindConn = conn
            }
        }
        unbindConn?.let { connector.unbindSlot(it) }
    }

    /**
     * Kernel [IBinder.DeathRecipient.binderDied] handler — the SOLE allowed path to transition
     * a connected/RETIRING slot back to [SlotState.UNBOUND_READY] and release its `192 KiB` slot reservation.
     */
    internal fun handleSlotBinderDied(slotIndex: Int, deadBinder: IBinder) {
        var releaseBudget = false
        var oldRecipient: IBinder.DeathRecipient? = null
        synchronized(slotLock) {
            val slot = slots[slotIndex]
            if (slot.rawBinder != null && slot.rawBinder !== deadBinder) return
            oldRecipient = slot.deathRecipient
            releaseBudget = slot.budgetReservedForSlot
            if (slot.pinnedIsolatedUid > 0) {
                slot.lastRetiredIsolatedUid = slot.pinnedIsolatedUid
            }
            slot.pendingBindFuture?.completeExceptionally(DeadObjectException("Sandbox process died"))
            resetUnboundBeforeBinderLocked(slot)
            slot.slotGenerationEpoch++
            slot.budgetReservedForSlot = false
            slot.budgetReservationEpoch = 0L
        }
        oldRecipient?.let { runCatching { deadBinder.unlinkToDeath(it, 0) } }
        if (releaseBudget) {
            binderBudget.releaseSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES)
        }
    }

    private fun finishNormalInvocation(slotIndex: Int, expectedEpoch: Long, artifactUploaded: Boolean) {
        var releaseBudget = false
        synchronized(slotLock) {
            val slot = slots[slotIndex]
            if (slot.slotGenerationEpoch != expectedEpoch) return
            slot.invocationActive = false
            slot.activeCallbackStub = null
            if (slot.budgetReservedForSlot && slot.budgetReservationEpoch == expectedEpoch) {
                slot.budgetReservedForSlot = false
                slot.budgetReservationEpoch = 0L
                releaseBudget = true
            }
            if (artifactUploaded) {
                slot.artifactUploadedToProcess = true
            }
            if (slot.state == SlotState.RUNNING) {
                slot.state = SlotState.READY
                scheduleIdleUnbindLocked(slot, expectedEpoch)
            }
        }
        if (releaseBudget) {
            binderBudget.releaseSlot(ProcessBinderBudget.SLOT_WORST_CASE_WIRE_BYTES)
        }
    }

    private fun scheduleIdleUnbindLocked(slot: SlotEntry, expectedEpoch: Long) {
        slot.idleUnbindTask?.cancel(false)
        slot.idleUnbindTask = timerExecutor.schedule(
            {
                var connToUnbind: ServiceConnection? = null
                synchronized(slotLock) {
                    if (slot.state == SlotState.READY &&
                        !slot.invocationActive &&
                        slot.slotGenerationEpoch == expectedEpoch
                    ) {
                        val list = mutableListOf<ServiceConnection>()
                        collectRevokeLocked(slot, list)
                        connToUnbind = list.firstOrNull()
                    }
                }
                connToUnbind?.let { connector.unbindSlot(it) }
            },
            idleUnbindMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun retireSlotOnWatchdog(slotIndex: Int, expectedEpoch: Long) {
        val connToUnbind = synchronized(slotLock) {
            val slot = slots[slotIndex]
            if (!slot.invocationActive || slot.slotGenerationEpoch != expectedEpoch) return
            val list = mutableListOf<ServiceConnection>()
            collectRevokeLocked(slot, list)
            list.firstOrNull()
        }
        connToUnbind?.let { connector.unbindSlot(it) }
    }

    private fun retireAfterError(slotIndex: Int, expectedEpoch: Long) {
        val connToUnbind = synchronized(slotLock) {
            val slot = slots[slotIndex]
            if (slot.slotGenerationEpoch != expectedEpoch || slot.state != SlotState.RUNNING) return
            val list = mutableListOf<ServiceConnection>()
            collectRevokeLocked(slot, list)
            list.firstOrNull()
        }
        connToUnbind?.let { connector.unbindSlot(it) }
    }

    private fun retireSlotWithConnection(slotIndex: Int, conn: ServiceConnection) {
        val shouldUnbind = synchronized(slotLock) {
            val slot = slots[slotIndex]
            if (slot.connection !== conn) return
            val list = mutableListOf<ServiceConnection>()
            collectRevokeLocked(slot, list)
            list.firstOrNull()
        }
        shouldUnbind?.let { connector.unbindSlot(it) }
    }

    private fun collectRevokeLocked(slot: SlotEntry, outConnections: MutableList<ServiceConnection>) {
        slot.invocationActive = false
        slot.activeCallbackStub = null
        slot.slotGenerationEpoch++
        slot.idleUnbindTask?.cancel(false)
        slot.idleUnbindTask = null
        slot.pendingNonce = null
        if (slot.rawBinder != null) {
            slot.state = SlotState.RETIRING
            slot.connection?.let { outConnections += it }
        } else {
            val conn = slot.connection
            resetUnboundBeforeBinderLocked(slot)
            conn?.let { outConnections += it }
        }
    }

    private fun resetUnboundBeforeBinderLocked(slot: SlotEntry) {
        slot.state = SlotState.UNBOUND_READY
        slot.worker = null
        slot.rawBinder = null
        slot.deathRecipient = null
        slot.connection = null
        slot.pinnedIsolatedUid = -1
        slot.boundDataScope = null
        slot.boundIdentity = null
        slot.artifactUploadedToProcess = false
        slot.invocationActive = false
        slot.activeCallbackStub = null
        slot.idleUnbindTask?.cancel(false)
        slot.idleUnbindTask = null
        slot.pendingNonce = null
        slot.pendingBindFuture = null
    }

    private fun recordStrikeAndFailOpen(
        scope: String,
        identity: PluginArtifactIdentity,
        userMessage: String,
    ): SandboxEvalResult {
        val tripped = circuitBreaker.recordFailure(scope, identity)
        if (tripped) {
            onCircuitBreakerTripped?.invoke(scope, identity, PluginCrashCircuitBreaker.TRIPPED_MESSAGE)
            return SandboxEvalResult.FailedOpen(PluginCrashCircuitBreaker.TRIPPED_MESSAGE)
        }
        return SandboxEvalResult.FailedOpen(userMessage)
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private data class ActiveInvocationSetup(
        val invocationId: Long,
        val epoch: Long,
        val needsPfd: Boolean,
        val worker: IPluginSandboxWorker,
        val callbackStub: IPluginHostCallback,
    )
}
