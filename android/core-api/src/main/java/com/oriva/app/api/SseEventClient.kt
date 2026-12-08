package com.oriva.app.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.random.Random

/**
 * Bounded streaming SSE client (`GET /api/v1/events`) for both foreground sync/approvals and
 * transient `PENDING_APPROVAL` waiting modal (§1.3.3).
 */
class SseEventClient(
    private val json: Json = ApiClient.wireJson,
    private val heartbeatTimeoutMs: Long = DEFAULT_HEARTBEAT_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_HEARTBEAT_TIMEOUT_MS: Long = 65_000L
        const val MAX_LINE_BYTES: Long = SseBoundedLineReader.DEFAULT_MAX_LINE_BYTES
        const val MAX_FRAME_DATA_BYTES: Int = 65_536
        private val TERMINAL_ERROR_CODES = setOf(1001, 1002, 1004, 1005)
        private val TERMINAL_HTTP_CODES = setOf(400, 401, 403)
    }

    data class SseFrame(
        val id: String?,
        val event: String,
        val data: String,
    ) {
        fun payload(json: Json): JsonObject? = runCatching {
            val body = json.parseToJsonElement(data).jsonObject
            if ("type" !in body) body else {
                check(body["type"]?.jsonPrimitive?.content == event)
                body["payload"]?.jsonObject
            }
        }.getOrNull()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val generation = AtomicLong(0L)
    private val lock = Any()
    private var activeJob: Job? = null
    @Volatile private var activeCall: Call? = null
    @Volatile private var activeResponse: Response? = null

    fun stop() {
        generation.incrementAndGet()
        val jobToCancel: Job?
        val callToCancel: Call?
        val responseToClose: Response?
        synchronized(lock) {
            jobToCancel = activeJob
            activeJob = null
            callToCancel = activeCall
            activeCall = null
            responseToClose = activeResponse
            activeResponse = null
        }
        runCatching { callToCancel?.cancel() }
        runCatching { responseToClose?.close() }
        jobToCancel?.cancel()
    }

    /**
     * Starts an authenticated SSE loop for `config` and `token`.
     * Replaces any existing active stream atomically via generation bump.
     */
    fun start(
        config: ConnectionConfig,
        token: String,
        isPendingApprovalStream: Boolean = false,
        localDeviceId: Long? = null,
        isTerminalFrame: (SseFrame) -> Boolean = { frame ->
            defaultIsTerminalFrame(frame, isPendingApprovalStream, localDeviceId)
        },
        onFrame: suspend (SseFrame) -> Unit,
        onTerminalStop: suspend (httpCode: Int?, businessCode: Int?) -> Unit = { _, _ -> },
    ): Long {
        stop()
        val myGen = generation.incrementAndGet()
        val job = scope.launch {
            var attempt = 0
            while (isActive && generation.get() == myGen) {
                var stopNow = false
                var stopHttp: Int? = null
                var stopCode: Int? = null
                try {
                    val outcome = runSingleConnection(
                        myGen = myGen,
                        config = config,
                        token = token,
                        isTerminalFrame = isTerminalFrame,
                        onFrame = { frame ->
                            if (frame.event == "connected") {
                                attempt = 0
                            }
                            onFrame(frame)
                        },
                    )
                    if (outcome.terminal) {
                        stopNow = true
                        stopHttp = outcome.httpCode
                        stopCode = outcome.businessCode
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Exponential backoff with full jitter on recoverable disconnect.
                }
                if (stopNow || generation.get() != myGen) {
                    if (stopNow && generation.get() == myGen) {
                        runCatching { onTerminalStop(stopHttp, stopCode) }
                    }
                    break
                }
                val baseMs = min(30_000L, 1_000L * (1L shl min(attempt, 5)))
                val jitterFactor = 0.5 + Random.nextDouble() * 0.5
                val delayMs = (baseMs * jitterFactor).toLong().coerceAtLeast(250L)
                attempt = (attempt + 1).coerceAtMost(10)
                delay(delayMs)
            }
        }
        synchronized(lock) {
            if (generation.get() == myGen) {
                activeJob = job
            } else {
                job.cancel()
            }
        }
        return myGen
    }

    private data class StreamOutcome(
        val terminal: Boolean,
        val httpCode: Int? = null,
        val businessCode: Int? = null,
    )

    private suspend fun runSingleConnection(
        myGen: Long,
        config: ConnectionConfig,
        token: String,
        isTerminalFrame: (SseFrame) -> Boolean,
        onFrame: suspend (SseFrame) -> Unit,
    ): StreamOutcome = withContext(Dispatchers.IO) {
        val baseUrl = config.apiBaseUrl.trimEnd('/')
        val request = Request.Builder()
            .url("$baseUrl/events")
            .header("Authorization", "Bearer $token")
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-cache")
            .build()

        val client: OkHttpClient = ConnectionHttp.client(config, publicOnly = false).newBuilder()
            .readTimeout(heartbeatTimeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(0L, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()

        val call = client.newCall(request)
        synchronized(lock) {
            if (generation.get() != myGen) return@withContext StreamOutcome(terminal = true)
            activeCall = call
        }

        val lastActivityMs = AtomicLong(System.currentTimeMillis())
        val watchdog = scope.launch {
            while (isActive && generation.get() == myGen) {
                delay(5_000L)
                if (System.currentTimeMillis() - lastActivityMs.get() > heartbeatTimeoutMs) {
                    runCatching { call.cancel() }
                    runCatching { activeResponse?.close() }
                    break
                }
            }
        }

        try {
            call.execute().use { response ->
                synchronized(lock) { activeResponse = response }
                val httpCode = response.code
                val contentType = response.header("Content-Type").orEmpty()
                if (!response.isSuccessful || !contentType.startsWith("text/event-stream", ignoreCase = true)) {
                    val peek = runCatching { response.peekBody(4096).string() }.getOrNull()
                    val code = peek?.let { parseBusinessCode(it) }
                    val isTerminal = httpCode in TERMINAL_HTTP_CODES || (code != null && code in TERMINAL_ERROR_CODES)
                    return@withContext StreamOutcome(terminal = isTerminal, httpCode = httpCode, businessCode = code)
                }

                val bodyStream = response.body?.byteStream() ?: throw IOException("Empty SSE response body")
                val reader = SseBoundedLineReader(
                    input = bodyStream,
                    maxLineBytes = MAX_LINE_BYTES,
                    onOverflowAbort = {
                        runCatching { call.cancel() }
                        runCatching { response.close() }
                    },
                )
                reader.use {
                    var currentEvent: String? = null
                    var currentId: String? = null
                    val dataParts = mutableListOf<String>()
                    var dataBytes = AtomicInteger(0)

                    while (generation.get() == myGen) {
                        val line = it.readLine() ?: break
                        lastActivityMs.set(System.currentTimeMillis())

                        if (line.isEmpty()) {
                            if (dataParts.isNotEmpty()) {
                                val data = dataParts.joinToString("\n")
                                val ev = currentEvent ?: "message"
                                val frame = SseFrame(id = currentId, event = ev, data = data)
                                currentEvent = null
                                currentId = null
                                dataParts.clear()
                                dataBytes.set(0)
                                onFrame(frame)
                                if (isTerminalFrame(frame)) {
                                    return@withContext StreamOutcome(terminal = true)
                                }
                            } else {
                                currentEvent = null
                                currentId = null
                            }
                            continue
                        }
                        if (line.startsWith(":")) {
                            // Heartbeat or comment resets watchdog via lastActivityMs
                            continue
                        }
                        val colon = line.indexOf(':')
                        val field = if (colon >= 0) line.substring(0, colon) else line
                        val rawVal = if (colon >= 0) {
                            val after = line.substring(colon + 1)
                            if (after.startsWith(' ')) after.substring(1) else after
                        } else ""

                        when (field) {
                            "event" -> currentEvent = rawVal
                            "id" -> if ('\u0000' !in rawVal) currentId = rawVal
                            "data" -> {
                                val added = rawVal.toByteArray(Charsets.UTF_8).size + if (dataParts.isNotEmpty()) 1 else 0
                                if (dataBytes.addAndGet(added) > MAX_FRAME_DATA_BYTES) {
                                    runCatching { call.cancel() }
                                    runCatching { response.close() }
                                    throw IOException("SSE frame data exceeded $MAX_FRAME_DATA_BYTES bytes")
                                }
                                dataParts += rawVal
                            }
                        }
                    }
                }
            }
            StreamOutcome(terminal = false)
        } finally {
            watchdog.cancel()
            synchronized(lock) {
                if (activeCall === call) activeCall = null
                activeResponse = null
            }
        }
    }

    private fun defaultIsTerminalFrame(
        frame: SseFrame,
        isPendingApprovalStream: Boolean,
        localDeviceId: Long?,
    ): Boolean {
        if (isPendingApprovalStream && frame.event == "device.approval.resolved") return true
        if (frame.event == "device.revoked") {
            if (localDeviceId == null) return true
            val revokedId = frame.payload(json)?.get("revokedDeviceId")?.jsonPrimitive?.longOrNull
            return revokedId != null && revokedId == localDeviceId
        }
        return false
    }

    private fun parseBusinessCode(raw: String): Int? = try {
        val obj: JsonObject = json.parseToJsonElement(raw).jsonObject
        obj["code"]?.jsonPrimitive?.intOrNull
    } catch (_: Exception) {
        null
    }
}
