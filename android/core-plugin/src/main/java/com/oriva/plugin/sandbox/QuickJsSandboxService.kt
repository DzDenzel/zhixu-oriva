package com.oriva.plugin.sandbox

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import com.oriva.plugin.EmptyPluginCapabilities
import com.oriva.plugin.EmptyPluginQueryProvider
import com.oriva.plugin.EmptyPluginStorageProvider
import com.oriva.plugin.JsPluginBridge
import com.oriva.plugin.JsRuntimeLimits
import com.oriva.plugin.PluginCapability
import com.oriva.plugin.QuickJsEngine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Isolated QuickJS execution worker running inside `android:isolatedProcess="true"` (§5.2).
 * Pins host UID from `applicationInfo.uid`, verifies `.pljs` artifacts using a single sequential
 * memory read from `ParcelFileDescriptor` (zero TOCTOU), and enforces pre-wire Binder caps.
 */
open class QuickJsSandboxService : Service() {
    class Slot0 : QuickJsSandboxService()
    class Slot1 : QuickJsSandboxService()

    internal data class BoundArtifact(
        val dataScopeDigest: String,
        val pluginId: String,
        val artifactSha256: String,
        val source: String,
    )

    private val workerLock = Any()
    private val shutdownScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "pljs-sandbox-shutdown").apply { isDaemon = true }
    }

    @Volatile private var pinnedHostUid: Int = -1
    @Volatile private var handshakeCompleted: Boolean = false
    @Volatile private var boundArtifact: BoundArtifact? = null
    @Volatile private var shuttingDown: Boolean = false

    private val binder = object : IPluginSandboxWorker.Stub() {
        override fun handshakeHost(
            slotAuthNonce: ByteArray?,
            callback: IPluginSlotHandshakeCallback?,
        ) {
            verifyHostCallerUid()
            if (shuttingDown) throw SecurityException("Sandbox worker is shutting down")
            require(slotAuthNonce != null && slotAuthNonce.size == NONCE_BYTES) {
                "Invalid slotAuthNonce length"
            }
            requireNotNull(callback) { "Handshake callback is required" }
            callback.confirmSlotIdentity(slotAuthNonce)
            synchronized(workerLock) {
                handshakeCompleted = true
            }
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
            try {
                verifyHostCallerUid()
                if (shuttingDown || !handshakeCompleted) {
                    throw SecurityException("Sandbox worker is not authorized")
                }
                val safePluginId = pluginId?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("Missing pluginId")
                val safeSha256 = artifactSha256?.takeIf { it.length == 64 }
                    ?: throw IllegalArgumentException("Invalid artifactSha256")
                val safeScopeDigest = dataScopeDigest?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("Missing dataScopeDigest")
                val safeEntryPoint = entryPoint?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("Missing entryPoint")
                val safeEventBytes = eventJsonUtf8
                    ?: throw IllegalArgumentException("Missing event payload")
                val hostCallback = callback
                    ?: throw IllegalArgumentException("Missing host callback")

                val budget = InvocationBudgetTracker()
                if (!budget.tryConsumeEvent(safeEventBytes.size)) {
                    return InvocationBudgetTracker.compactPayloadTooLargeJson()
                }
                val limits = JsRuntimeLimits(memoryBytes, stackBytes, timeoutMillis)
                val eventJson = SandboxArtifactVerifier.decodeStrictUtf8(safeEventBytes)

                return synchronized(workerLock) {
                    if (shuttingDown) throw SecurityException("Sandbox worker is shutting down")
                    val cached = boundArtifact
                    val artifact = if (cached == null) {
                        val pfd = artifactPfd
                            ?: throw IllegalArgumentException("Initial evaluate requires artifactPfd")
                        SandboxArtifactVerifier.readAndVerifyZipScript(
                            artifactPfd = pfd,
                            expectedSha256Hex = safeSha256,
                            dataScopeDigest = safeScopeDigest,
                            pluginId = safePluginId,
                        ).also { verified ->
                            boundArtifact = verified
                        }
                    } else {
                        if (cached.dataScopeDigest != safeScopeDigest ||
                            cached.pluginId != safePluginId ||
                            !cached.artifactSha256.equals(safeSha256, ignoreCase = true)
                        ) {
                            scheduleKillSelf()
                            throw SecurityException("Sandbox slot tuple mismatch")
                        }
                        cached
                    }

                    val bridge = JsPluginBridge(
                        declared = PluginCapability.entries.toSet(),
                        capabilities = EmptyPluginCapabilities,
                        queries = EmptyPluginQueryProvider,
                        pluginId = safePluginId,
                        storage = EmptyPluginStorageProvider,
                        isCurrent = { !shuttingDown },
                        wireOverride = { reqBytes ->
                            if (shuttingDown) {
                                error("Sandbox worker is shutting down")
                            }
                            if (!budget.tryConsumeRequest(reqBytes.size)) {
                                InvocationBudgetTracker.compactPayloadTooLargeJson()
                            } else {
                                val respBytes = hostCallback.postHostMessage(
                                    invocationId,
                                    slotGenerationEpoch,
                                    reqBytes,
                                )
                                if (respBytes == null || !budget.tryConsumeResponse(respBytes.size)) {
                                    InvocationBudgetTracker.compactPayloadTooLargeJson()
                                } else {
                                    respBytes
                                }
                            }
                        },
                    )

                    val envelope = try {
                        val rawResult = QuickJsEngine.execute(
                            source = artifact.source,
                            entryPoint = safeEntryPoint,
                            event = eventJson,
                            bridge = bridge,
                            limits = limits,
                        )
                        encodeResultEnvelope(rawResult)
                    } catch (err: Throwable) {
                        val message = err.message ?: err::class.java.simpleName
                        val isTimeout = message.contains("timeout", ignoreCase = true)
                        if (isTimeout) {
                            scheduleKillSelf()
                        }
                        encodeErrorEnvelope(
                            code = if (isTimeout) "TIMEOUT" else "JS_ERROR",
                            error = message,
                        )
                    }

                    if (!budget.tryConsumeResult(envelope.size)) {
                        InvocationBudgetTracker.compactPayloadTooLargeJson()
                    } else {
                        envelope
                    }
                }
            } finally {
                runCatching { artifactPfd?.close() }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        pinnedHostUid = applicationInfo?.uid ?: -1
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onUnbind(intent: Intent?): Boolean {
        scheduleKillSelf(delayMs = 15L)
        return false
    }

    override fun onDestroy() {
        scheduleKillSelf(delayMs = 0L)
        super.onDestroy()
    }

    private fun verifyHostCallerUid() {
        val expected = pinnedHostUid.takeIf { it > 0 }
            ?: (applicationInfo?.uid ?: -1).also { pinnedHostUid = it }
        val callerUid = Binder.getCallingUid()
        if (expected <= 0 || callerUid != expected) {
            scheduleKillSelf(delayMs = 0L)
            throw SecurityException("Unauthorized Binder caller UID: $callerUid (expected $expected)")
        }
    }

    private fun scheduleKillSelf(delayMs: Long = 10L) {
        shuttingDown = true
        if (delayMs <= 0L) {
            Process.killProcess(Process.myPid())
            return
        }
        runCatching {
            shutdownScheduler.schedule(
                { Process.killProcess(Process.myPid()) },
                delayMs,
                TimeUnit.MILLISECONDS,
            )
        }.onFailure {
            Process.killProcess(Process.myPid())
        }
    }

    companion object {
        const val NONCE_BYTES = 16
        const val MAX_ARTIFACT_BYTES = 2 * 1024 * 1024 // 2 MiB
        const val MAX_SCRIPT_BYTES = 1 * 1024 * 1024 // 1 MiB
        const val MAX_ZIP_ENTRIES = 32

        internal fun encodeResultEnvelope(rawResult: String): ByteArray =
            buildJsonObject {
                put("ok", true)
                put("result", rawResult)
            }.toString().toByteArray(Charsets.UTF_8)

        internal fun encodeErrorEnvelope(code: String, error: String): ByteArray =
            buildJsonObject {
                put("ok", false)
                put("code", code)
                put("error", error.take(500))
            }.toString().toByteArray(Charsets.UTF_8)

        internal fun parseResultEnvelope(bytes: ByteArray): Pair<Boolean, JsonObject> {
            val obj = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as JsonObject
            val ok = (obj["ok"] as? JsonPrimitive)?.content == "true"
            return ok to obj
        }
    }
}

/**
 * Pure single-read FD SHA-256 verifier and in-memory `.pljs` ZIP extractor.
 * Factored for direct unit testing without Android Binder IPC.
 */
internal object SandboxArtifactVerifier {
    fun readAndVerifyZipScript(
        artifactPfd: ParcelFileDescriptor,
        expectedSha256Hex: String,
        dataScopeDigest: String,
        pluginId: String,
    ): QuickJsSandboxService.BoundArtifact {
        val rawZipBytes = ParcelFileDescriptor.AutoCloseInputStream(artifactPfd).use { input ->
            val out = ByteArrayOutputStream(minOf(65_536, QuickJsSandboxService.MAX_ARTIFACT_BYTES))
            val buffer = ByteArray(8_192)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                total += read
                if (total > QuickJsSandboxService.MAX_ARTIFACT_BYTES) {
                    throw SecurityException("Artifact exceeds 2 MiB limit")
                }
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
        return verifyAndExtractFromBytes(rawZipBytes, expectedSha256Hex, dataScopeDigest, pluginId)
    }

    internal fun verifyAndExtractFromBytes(
        rawZipBytes: ByteArray,
        expectedSha256Hex: String,
        dataScopeDigest: String,
        pluginId: String,
    ): QuickJsSandboxService.BoundArtifact {
        try {
            val expectedDigest = decodeHexSha256(expectedSha256Hex)
            val actualDigest = MessageDigest.getInstance("SHA-256").digest(rawZipBytes)
            if (!MessageDigest.isEqual(actualDigest, expectedDigest)) {
                throw SecurityException("Artifact SHA-256 verification failed")
            }

            var entryCount = 0
            var scriptSource: String? = null
            ZipInputStream(ByteArrayInputStream(rawZipBytes)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entryCount++
                    if (entryCount > QuickJsSandboxService.MAX_ZIP_ENTRIES) {
                        throw SecurityException("Artifact exceeds max ZIP entry count")
                    }
                    val name = entry.name
                    if (name.contains("..") || name.startsWith("/") || name.contains("\\") || '\u0000' in name) {
                        throw SecurityException("Unsafe ZIP entry path: $name")
                    }
                    if (!entry.isDirectory && name == "index.js") {
                        val scriptOut = ByteArrayOutputStream()
                        val buf = ByteArray(8_192)
                        var scriptLen = 0
                        while (true) {
                            val n = zip.read(buf)
                            if (n <= 0) break
                            scriptLen += n
                            if (scriptLen > QuickJsSandboxService.MAX_SCRIPT_BYTES) {
                                throw SecurityException("index.js exceeds 1 MiB limit")
                            }
                            scriptOut.write(buf, 0, n)
                        }
                        if (scriptLen == 0) {
                            throw SecurityException("index.js is empty")
                        }
                        scriptSource = decodeStrictUtf8(scriptOut.toByteArray())
                    }
                    zip.closeEntry()
                }
            }
            val source = scriptSource ?: throw SecurityException("Missing index.js in .pljs artifact")
            return QuickJsSandboxService.BoundArtifact(
                dataScopeDigest = dataScopeDigest,
                pluginId = pluginId,
                artifactSha256 = expectedSha256Hex.lowercase(),
                source = source,
            )
        } finally {
            rawZipBytes.fill(0)
        }
    }

    internal fun decodeStrictUtf8(bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }

    private fun decodeHexSha256(hex: String): ByteArray {
        val normalized = hex.trim()
        require(normalized.length == 64) { "Invalid SHA-256 hex length" }
        return ByteArray(32) { i ->
            val hi = normalized[i * 2].digitToInt(16)
            val lo = normalized[i * 2 + 1].digitToInt(16)
            ((hi shl 4) or lo).toByte()
        }
    }
}
