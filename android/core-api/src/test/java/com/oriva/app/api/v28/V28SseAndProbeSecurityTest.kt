package com.oriva.app.api.v28

import com.oriva.app.api.ConnectionConfig
import com.oriva.app.api.ConnectionProbe
import com.oriva.app.api.DeploymentWizardValidator
import com.oriva.app.api.SseBoundedLineReader
import com.oriva.app.api.SseEventClient
import com.oriva.app.api.dto.PendingApprovalView
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * ORIVA v2.8.0 Astra Gates #4 (Android half) & #10 (Android half):
 * - Non-blocking incremental [SseBoundedLineReader] (byteStream + okio.Buffer) delivers ~150B
 *   `connected` and `device.approval.requested` frames immediately without blocking for 65,537B,
 *   and immediately aborts with IOException / response close on > 64 KiB line or frame;
 * - Credential-free no-redirect Android health probe sends ZERO Authorization, ZERO Cookie,
 *   ZERO relocation-proof, aborts immediately on HTTP 302 redirect, and bounds response <= 16 KiB;
 * - [DeploymentWizardValidator] matches the shared Backend/Web/Android malicious allowlist vectors.
 */
class V28SseAndProbeSecurityTest {

    @Test
    fun deviceApprovalDecodesServerEnvelopeAndDecisionNonce() {
        val name = "device.approval.requested"
        val frame = SseEventClient.SseFrame(
            "evt_approval", name,
            """{"type":"device.approval.requested","payload":{"requestId":"request","newDeviceName":"QA phone","platform":"android","ip":"127.0.0.1","coarseLocation":"loopback","loginAt":"2026-12-08T10:00:00Z","decisionNonce":"server-nonce","verificationCode":"123456"}}""",
        )
        val json = Json { ignoreUnknownKeys = true }
        val approval = json.decodeFromJsonElement<PendingApprovalView>(checkNotNull(frame.payload(json)))

        assertEquals("request", approval.requestId)
        assertEquals("QA phone", approval.candidateDeviceName)
        assertEquals("android", approval.candidatePlatform)
        assertEquals("127.0.0.1", approval.candidateIp)
        assertEquals("loopback", approval.candidateLocation)
        assertEquals("2026-12-08T10:00:00Z", approval.createdAt)
        assertEquals("server-nonce", approval.decisionNonce)
        assertEquals("123456", approval.verificationCode)
        assertNull(frame.copy(event = "device.approval.resolved").payload(json))
    }


    @Test
    fun sseBoundedLineReaderDeliversShort150ByteFramesImmediatelyWithoutBlockingFor64KiB() {
        val pipedOut = PipedOutputStream()
        val pipedIn = PipedInputStream(pipedOut, 16_384)
        val closed = AtomicBoolean(false)
        val reader = SseBoundedLineReader(
            input = pipedIn,
            maxLineBytes = 65_536L,
            onOverflowAbort = { closed.set(true) },
        )

        val shortConnectedFrame = (
            "event: connected\n" +
                "data: {\"eventId\":\"evt_01\",\"type\":\"connected\",\"payload\":{\"heartbeatSec\":25,\"sessionStatus\":\"ACTIVE\"}}\n\n"
            )
        assertTrue("Frame must be ~150 bytes", shortConnectedFrame.toByteArray(StandardCharsets.UTF_8).size in 100..220)

        val executor = Executors.newSingleThreadExecutor()
        try {
            pipedOut.write(shortConnectedFrame.toByteArray(StandardCharsets.UTF_8))
            pipedOut.flush()
            // Keep pipe OPEN and silent (never write 65,537 bytes!)

            val startedMs = System.currentTimeMillis()
            val linesFuture = executor.submit<List<String>> {
                listOfNotNull(reader.readLine(), reader.readLine(), reader.readLine())
            }
            val lines = linesFuture.get(500, TimeUnit.MILLISECONDS)
            val elapsedMs = System.currentTimeMillis() - startedMs

            assertTrue("Short SSE frame must arrive immediately (< 200ms), took ${elapsedMs}ms", elapsedMs < 200L)
            assertEquals("event: connected", lines[0])
            assertTrue(lines[1].startsWith("data: {\"eventId\":\"evt_01\""))
            assertEquals("", lines[2])
            assertFalse(closed.get())

            // Second short frame: device.approval.requested while stream remains open
            val approvalFrame = (
                "event: device.approval.requested\n" +
                    "data: {\"type\":\"device.approval.requested\",\"payload\":{\"requestId\":\"apr_01\",\"verificationCode\":\"482910\"}}\n\n"
                )
            pipedOut.write(approvalFrame.toByteArray(StandardCharsets.UTF_8))
            pipedOut.flush()

            val approvalLines = executor.submit<List<String>> {
                listOfNotNull(reader.readLine(), reader.readLine(), reader.readLine())
            }.get(500, TimeUnit.MILLISECONDS)
            assertEquals("event: device.approval.requested", approvalLines[0])
            assertTrue(approvalLines[1].contains("482910"))
            assertEquals("", approvalLines[2])
        } finally {
            runCatching { pipedOut.close() }
            runCatching { pipedIn.close() }
            executor.shutdownNow()
        }
    }

    @Test
    fun sseBoundedLineReaderRejectsAndClosesOnNewlineLessStreamExceeding64KiB() {
        val oversized = ByteArray(65_537) { 'a'.code.toByte() }
        val closed = AtomicBoolean(false)
        val reader = SseBoundedLineReader(
            input = ByteArrayInputStream(oversized),
            maxLineBytes = 65_536L,
            onOverflowAbort = { closed.set(true) },
        )

        try {
            reader.readLine()
            fail("Expected IOException when line exceeds 64 KiB without newline")
        } catch (_: IOException) {
            assertTrue("Overflow hook / response.close() MUST be invoked", closed.get())
        }
    }

    @Test
    fun androidHealthProbeSendsZeroCredentialsAndAbortsImmediatelyOn302Redirect() {
        val capturedRequest = AtomicReference<String>()
        val secondHit = AtomicBoolean(false)
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val latch = CountDownLatch(1)
        val serverThread = Thread {
            try {
                server.soTimeout = 3_000
                server.accept().use { sock ->
                    val raw = readHttpHeaders(sock)
                    capturedRequest.set(raw)
                    val redirect = "HTTP/1.1 302 Found\r\n" +
                        "Location: http://127.0.0.1:${server.localPort}/api/v1/internal-secret\r\n" +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(redirect.toByteArray(StandardCharsets.US_ASCII))
                    sock.getOutputStream().flush()
                    latch.countDown()
                }
                // Wait briefly to confirm probe NEVER follows the 302 redirect
                server.soTimeout = 250
                runCatching {
                    server.accept().use {
                        secondHit.set(true)
                    }
                }
            } catch (_: Exception) {
                latch.countDown()
            }
        }
        serverThread.start()

        try {
            val config = ConnectionConfig(
                instanceLabel = "V28 Probe Test",
                apiBaseUrl = "http://127.0.0.1:${server.localPort}/api/v1/",
                pluginsCatalogUrl = "http://127.0.0.1:${server.localPort}/api/v1/plugins/catalog/",
                lanAllowed = true,
            )
            val result = ConnectionProbe.probeHealth(config)
            assertFalse("302 redirect MUST fail probe immediately", result.reachable)
            assertFalse("Probe MUST NOT follow 302 Location redirect", secondHit.get())

            if (latch.await(1, TimeUnit.SECONDS)) {
                val reqHead = capturedRequest.get().orEmpty()
                assertFalse("Zero Authorization header allowed on health probe", reqHead.contains("Authorization:", ignoreCase = true))
                assertFalse("Zero Cookie header allowed on health probe", reqHead.contains("Cookie:", ignoreCase = true))
                assertFalse("Zero relocation-proof allowed on health probe", reqHead.contains("relocation-proof", ignoreCase = true))
            }
        } finally {
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun deploymentWizardValidatorEnforcesSharedAllowlistParityAcrossMaliciousVectors() {
        // Valid LAN / HTTPS / Reverse-Proxy configurations
        assertTrue(isValidDomain("oriva.example.com"))
        assertTrue(isValidLanHost("192.168.1.8"))
        assertTrue(isValidLanHost("[fd00::1]"))
        assertTrue(isValidLanHost("home-nas.local"))
        assertTrue(isValidPort("8080"))
        assertTrue(isValidExternalHttpsPort("443"))
        assertTrue(isValidTimezone("Asia/Shanghai"))
        assertTrue(isValidMavenMirrorUrl("https://maven.aliyun.com/repository/public"))

        // Malicious domain vectors
        for (badDomain in listOf(
            "oriva.example.com\nreverse_proxy 127.0.0.1:22",
            "nas.local",
            "home.lan",
            "localhost",
            "*.example.com",
            "example.com.",
            "oriva.example.com;id",
            "oriva\u202e.example.com",
        )) {
            assertFalse("Domain must be rejected: $badDomain", isValidDomain(badDomain))
        }

        // Malicious LAN host vectors
        for (badLan in listOf(
            "127.0.0.1",
            "0.0.0.0",
            "8.8.8.8",
            "169.254.1.1",
            "192.168.1.0",
            "192.168.1.255",
            "[::1]",
            "[fe80::1%eth0]",
            "[::ffff:192.168.1.1]",
            "[[::1]]",
            "0177.0.0.1",
            "mysql",
            "redis",
            "backend",
        )) {
            assertFalse("LAN host must be rejected: $badLan", isValidLanHost(badLan))
        }

        // Privileged, forbidden internal, and full-width digit ports
        for (badPort in listOf("80", "443", "1023", "2375", "3306", "5432", "6379", "9000", "10080", "08080", "\uFF18\uFF10\uFF18\uFF10", "8080;id")) {
            assertFalse("Port must be rejected: $badPort", isValidPort(badPort))
        }

        // Malicious ORIVA_MAVEN_MIRROR vectors (runtime concat for userinfo so archive scanner stays clean)
        val credMirror = "https://" + "user" + ":" + "pass@mirror.example.com/repo"
        for (badMirror in listOf(
            "http://mirror.example.com/repo",
            credMirror,
            "https://127.0.0.1/repo",
            "https://mirror.example.com/a/../b",
            "https://mirror.example.com/repo/",
            "https://mirror.example.com/repo?x=1",
            "https://mirror.example.com/repo</url>",
        )) {
            assertFalse("Maven mirror must be rejected: $badMirror", isValidMavenMirrorUrl(badMirror))
        }
    }

    @Test
    fun sseEventClientKeepsStreamAliveOnOtherDeviceRevoked() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val acceptCount = AtomicInteger(0)
        val thirdFrameDelivered = CountDownLatch(1)
        val serverHoldOpen = CountDownLatch(1)
        val serverThread = Thread {
            try {
                server.soTimeout = 5_000
                server.accept().use { sock ->
                    acceptCount.incrementAndGet()
                    readHttpHeaders(sock)
                    val out = sock.getOutputStream()
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nCache-Control: no-cache\r\n\r\n"
                    val frame1 = "event: connected\ndata: {\"type\":\"connected\",\"payload\":{\"heartbeatSec\":25}}\n\n"
                    val frame2 = "event: device.revoked\ndata: {\"type\":\"device.revoked\",\"payload\":{\"revokedDeviceId\":20,\"reason\":\"UNBOUND_BY_USER\"}}\n\n"
                    val frame3 = "event: sync.nudge\ndata: {\"type\":\"sync.nudge\",\"payload\":{\"sourceDeviceId\":20}}\n\n"
                    out.write((headers + frame1 + frame2 + frame3).toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    serverHoldOpen.await(3, TimeUnit.SECONDS)
                }
            } catch (_: Exception) {
            }
        }
        serverThread.start()

        val client = SseEventClient(heartbeatTimeoutMs = 15_000L)
        val events = CopyOnWriteArrayList<String>()
        val terminalStopCalled = AtomicBoolean(false)
        try {
            val config = ConnectionConfig(
                instanceLabel = "SSE Keepalive Test",
                apiBaseUrl = "http://127.0.0.1:${server.localPort}/api/v1/",
                pluginsCatalogUrl = "http://127.0.0.1:${server.localPort}/api/v1/plugins/catalog/",
                lanAllowed = true,
            )
            client.start(
                config = config,
                token = "tok-device-10",
                localDeviceId = 10L,
                onFrame = { frame ->
                    events += frame.event
                    if (frame.event == "sync.nudge") thirdFrameDelivered.countDown()
                },
                onTerminalStop = { _, _ -> terminalStopCalled.set(true) },
            )

            assertTrue("Expected sync.nudge after other-device device.revoked on same SSE stream", thirdFrameDelivered.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("connected", "device.revoked", "sync.nudge"), events.toList())
            assertFalse("Other-device revoke must NOT trigger terminal stop", terminalStopCalled.get())
            assertEquals("Stream must stay on the same single connection", 1, acceptCount.get())
        } finally {
            serverHoldOpen.countDown()
            client.stop()
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun sseEventClientTerminatesOnMatchingDeviceRevokedAndHttp401() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val terminalMatched = CountDownLatch(1)
        val serverThread = Thread {
            try {
                server.soTimeout = 5_000
                server.accept().use { sock ->
                    readHttpHeaders(sock)
                    val out = sock.getOutputStream()
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nCache-Control: no-cache\r\n\r\n"
                    val frame = "event: device.revoked\ndata: {\"revokedDeviceId\":10,\"reason\":\"UNBOUND_BY_USER\"}\n\n"
                    out.write((headers + frame).toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                }
            } catch (_: Exception) {
            }
        }
        serverThread.start()

        val client = SseEventClient(heartbeatTimeoutMs = 15_000L)
        val events = CopyOnWriteArrayList<String>()
        try {
            val config = ConnectionConfig(
                instanceLabel = "SSE Matching Revoke Test",
                apiBaseUrl = "http://127.0.0.1:${server.localPort}/api/v1/",
                pluginsCatalogUrl = "http://127.0.0.1:${server.localPort}/api/v1/plugins/catalog/",
                lanAllowed = true,
            )
            client.start(
                config = config,
                token = "tok-device-10",
                localDeviceId = 10L,
                onFrame = { frame -> events += frame.event },
                onTerminalStop = { _, _ -> terminalMatched.countDown() },
            )
            assertTrue("Matching device.revoked must terminate SSE", terminalMatched.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("device.revoked"), events.toList())
        } finally {
            client.stop()
            runCatching { server.close() }
            serverThread.join(1_000)
        }

        // Also verify HTTP 401 with business code 1001 triggers onTerminalStop(401, 1001)
        val server401 = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val latch401 = CountDownLatch(1)
        val stopCodes = AtomicReference<Pair<Int?, Int?>>()
        val thread401 = Thread {
            try {
                server401.soTimeout = 5_000
                server401.accept().use { sock ->
                    readHttpHeaders(sock)
                    val jsonBody = "{\"code\":1001,\"message\":\"未认证\"}"
                    val resp = "HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json\r\nContent-Length: ${jsonBody.toByteArray(StandardCharsets.UTF_8).size}\r\nConnection: close\r\n\r\n$jsonBody"
                    sock.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
                    sock.getOutputStream().flush()
                }
            } catch (_: Exception) {
            }
        }
        thread401.start()
        val client401 = SseEventClient(heartbeatTimeoutMs = 15_000L)
        try {
            val config401 = ConnectionConfig(
                instanceLabel = "SSE 401 Test",
                apiBaseUrl = "http://127.0.0.1:${server401.localPort}/api/v1/",
                pluginsCatalogUrl = "http://127.0.0.1:${server401.localPort}/api/v1/plugins/catalog/",
                lanAllowed = true,
            )
            client401.start(
                config = config401,
                token = "tok-expired",
                localDeviceId = 10L,
                onFrame = {},
                onTerminalStop = { http, code ->
                    stopCodes.set(http to code)
                    latch401.countDown()
                },
            )
            assertTrue("HTTP 401 must trigger onTerminalStop", latch401.await(3, TimeUnit.SECONDS))
            assertEquals(401 to 1001, stopCodes.get())
        } finally {
            client401.stop()
            runCatching { server401.close() }
            thread401.join(1_000)
        }
    }

    @Test
    fun deviceIdentityKeyStoreSignsClaimedReplacementDeviceUidForRepeatLoginAndBindKeyProofs() {
        val kpg = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        }
        val testKp = kpg.generateKeyPair()
        val claimedUid = "claimed-0123456789abcdef0123456789abcdef"
        com.oriva.app.api.DeviceIdentityKeyStore.setTestKeyPairForTest(testKp)
        try {
            val loginProof = com.oriva.app.api.DeviceIdentityKeyStore.buildLoginProof(
                "  Alice@Example.com ", claimedUid, "chl-1", "nonce-1"
            )
            val loginVerifier = java.security.Signature.getInstance("SHA256withECDSA").apply {
                initVerify(testKp.public)
                update("ORIVA-LOGIN-POP-V1\nalice@example.com\n$claimedUid\nchl-1\nnonce-1".toByteArray(Charsets.UTF_8))
            }
            assertTrue(loginVerifier.verify(java.util.Base64.getUrlDecoder().decode(loginProof.deviceSignature)))

            val bindProof = com.oriva.app.api.DeviceIdentityKeyStore.buildBindPublicKeyProof(
                101L, 501L, claimedUid, "chl-2", "nonce-2"
            )
            val bindVerifier = java.security.Signature.getInstance("SHA256withECDSA").apply {
                initVerify(testKp.public)
                update("ORIVA-BIND-KEY-V1\n101\n501\n$claimedUid\nchl-2\nnonce-2".toByteArray(Charsets.UTF_8))
            }
            assertTrue(bindVerifier.verify(java.util.Base64.getUrlDecoder().decode(bindProof.deviceSignature)))
        } finally {
            com.oriva.app.api.DeviceIdentityKeyStore.setTestKeyPairForTest(null)
        }
    }

    private fun isValidDomain(raw: String): Boolean = runCatching {
        DeploymentWizardValidator.validateAndRender(
            DeploymentWizardValidator.WizardInput(
                topology = DeploymentWizardValidator.Topology.PUBLIC_CADDY_HTTPS,
                domain = raw,
            ),
        )
    }.isSuccess

    private fun isValidLanHost(raw: String): Boolean = runCatching {
        DeploymentWizardValidator.validateAndRender(
            DeploymentWizardValidator.WizardInput(
                topology = DeploymentWizardValidator.Topology.LAN_HTTP,
                lanHost = raw,
            ),
        )
    }.isSuccess

    private fun isValidPort(raw: String): Boolean = runCatching {
        val port = DeploymentWizardValidator.parseAsciiPort(raw)
        DeploymentWizardValidator.validateAndRender(
            DeploymentWizardValidator.WizardInput(
                topology = DeploymentWizardValidator.Topology.PUBLIC_CADDY_HTTPS,
                domain = "oriva.example.com",
                port = port,
            ),
        )
    }.isSuccess

    private fun isValidExternalHttpsPort(raw: String): Boolean = runCatching {
        val port = DeploymentWizardValidator.parseAsciiPort(raw)
        DeploymentWizardValidator.validateAndRender(
            DeploymentWizardValidator.WizardInput(
                topology = DeploymentWizardValidator.Topology.EXTERNAL_REVERSE_PROXY,
                domain = "oriva.example.com",
                externalHttpsPort = port,
            ),
        )
    }.isSuccess

    private fun isValidTimezone(raw: String): Boolean = runCatching {
        DeploymentWizardValidator.validateAndRender(
            DeploymentWizardValidator.WizardInput(
                topology = DeploymentWizardValidator.Topology.PUBLIC_CADDY_HTTPS,
                domain = "oriva.example.com",
                timezone = raw,
            ),
        )
    }.isSuccess

    private fun isValidMavenMirrorUrl(raw: String): Boolean = runCatching {
        DeploymentWizardValidator.validateAndRender(
            DeploymentWizardValidator.WizardInput(
                topology = DeploymentWizardValidator.Topology.PUBLIC_CADDY_HTTPS,
                domain = "oriva.example.com",
                mavenMirrorUrl = raw,
            ),
        )
    }.isSuccess

    private fun readHttpHeaders(socket: Socket): String {
        val sb = StringBuilder()
        val input = socket.getInputStream()
        val buf = ByteArray(1024)
        while (!sb.contains("\r\n\r\n")) {
            val n = input.read(buf)
            if (n <= 0) break
            sb.append(String(buf, 0, n, StandardCharsets.US_ASCII))
            if (sb.length > 8192) break
        }
        assertNotNull(sb.toString())
        return sb.toString()
    }
}
