package com.oriva.app.api

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.math.BigInteger
import java.net.URI
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECPoint
import java.security.spec.X509EncodedKeySpec
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

@Serializable
data class RelocationProofPayload(
    val protocolVersion: Int,
    val instanceId: String,
    val canonicalOrigin: String,
    val nonce: String,
    val issuedAt: String,
    val expiresAt: String,
)

@Serializable
data class RelocationProofDocument(
    val proof: String,
    val payload: RelocationProofPayload,
)

sealed interface RelocationVerificationResult {
    data class Valid(val payload: RelocationProofPayload) : RelocationVerificationResult
    data class Invalid(val reason: String) : RelocationVerificationResult
}

/**
 * Verifies signed ECDSA P-256 (`SHA256withECDSA`) instance relocation proofs offline against the
 * previously pinned public key (compatible with Android minSdk 24+).
 */
class RelocationVerifier {

    fun verify(
        newConfig: ConnectionConfig,
        proofDoc: RelocationProofDocument?,
        pinnedInstanceId: String?,
        pinnedPublicKeyBase64: String?,
        consumedNonces: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
    ): RelocationVerificationResult {
        if (pinnedInstanceId.isNullOrBlank() || pinnedPublicKeyBase64.isNullOrBlank()) {
            return RelocationVerificationResult.Invalid("尚未绑定实例密码学身份")
        }
        if (proofDoc == null || proofDoc.proof.isBlank()) {
            return RelocationVerificationResult.Invalid("缺少实例迁移证明")
        }
        val payload = proofDoc.payload
        if (payload.protocolVersion != PROTOCOL_VERSION) {
            return RelocationVerificationResult.Invalid("不支持的迁移证明版本")
        }
        if (payload.instanceId != pinnedInstanceId) {
            return RelocationVerificationResult.Invalid("实例标识不匹配")
        }
        if (payload.nonce.isBlank() || payload.nonce.any { it.isISOControl() || it.isWhitespace() }) {
            return RelocationVerificationResult.Invalid("迁移随机数无效")
        }
        if (payload.nonce in consumedNonces) {
            return RelocationVerificationResult.Invalid("迁移证明已被使用（防重放拒绝）")
        }
        val validatedConfig = try {
            newConfig.validated()
        } catch (_: Exception) {
            return RelocationVerificationResult.Invalid("目标连接配置不符合安全策略")
        }
        val targetOrigin = try {
            canonicalOrigin(validatedConfig.apiBaseUrl)
        } catch (_: Exception) {
            return RelocationVerificationResult.Invalid("目标地址无效")
        }
        if (targetOrigin != payload.canonicalOrigin) {
            return RelocationVerificationResult.Invalid("迁移证明目标地址不匹配")
        }
        val issuedMs = parseUtcTimestampMillis(payload.issuedAt)
            ?: return RelocationVerificationResult.Invalid("迁移证明签发时间无效")
        val expiresMs = parseUtcTimestampMillis(payload.expiresAt)
            ?: return RelocationVerificationResult.Invalid("迁移证明过期时间无效")
        if (expiresMs <= issuedMs || nowMs > expiresMs || issuedMs > nowMs + CLOCK_SKEW_TOLERANCE_MS) {
            return RelocationVerificationResult.Invalid("迁移证明已过期或时间无效")
        }
        return try {
            val publicKey = decodeP256PublicKey(pinnedPublicKeyBase64)
            val signatureBytes = decodeBase64(proofDoc.proof)
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(publicKey)
            sig.update(canonicalSigningMessage(payload))
            if (sig.verify(signatureBytes)) {
                RelocationVerificationResult.Valid(payload)
            } else {
                RelocationVerificationResult.Invalid("迁移证明签名校验失败")
            }
        } catch (_: Exception) {
            RelocationVerificationResult.Invalid("迁移证明签名校验失败")
        }
    }

    companion object {
        const val PROTOCOL_VERSION = 1
        private const val CLOCK_SKEW_TOLERANCE_MS = 60_000L
        private val UTC_PATTERN = Regex(
            "^([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})(?:\\.([0-9]{1,9}))?Z$"
        )

        fun canonicalSigningMessage(payload: RelocationProofPayload): ByteArray {
            val text = "oriva-relocation-v1\n" +
                "${payload.protocolVersion}\n" +
                "${payload.instanceId}\n" +
                "${payload.canonicalOrigin}\n" +
                "${payload.nonce}\n" +
                "${payload.issuedAt}\n" +
                "${payload.expiresAt}\n"
            return text.toByteArray(Charsets.UTF_8)
        }

        fun canonicalIdentityChallengeMessage(
            instanceId: String,
            nonce: String,
            publicKeyBase64: String,
        ): ByteArray = "oriva-identity-challenge-v1\n$instanceId\n$nonce\n$publicKeyBase64".toByteArray(Charsets.UTF_8)

        fun generateIdentityChallengeNonce(): String {
            val bytes = ByteArray(24)
            java.security.SecureRandom().nextBytes(bytes)
            return okio.ByteString.of(*bytes).base64Url().trimEnd('=')
        }

        fun verifyIdentityChallenge(
            expectedInstanceId: String,
            expectedNonce: String,
            expectedPublicKeyBase64: String,
            challengeNonce: String?,
            challengeSignatureBase64: String?,
        ): Boolean {
            if (expectedInstanceId.isBlank() || expectedNonce.isBlank() || expectedPublicKeyBase64.isBlank()) return false
            if (challengeNonce != expectedNonce || challengeSignatureBase64.isNullOrBlank()) return false
            return try {
                val publicKey = decodeP256PublicKey(expectedPublicKeyBase64)
                val sigBytes = decodeBase64(challengeSignatureBase64)
                val sig = Signature.getInstance("SHA256withECDSA")
                sig.initVerify(publicKey)
                sig.update(canonicalIdentityChallengeMessage(expectedInstanceId, expectedNonce, expectedPublicKeyBase64))
                sig.verify(sigBytes)
            } catch (_: Exception) {
                false
            }
        }

        fun canonicalOrigin(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            require(trimmed.length in 1..2048 && trimmed.none { it.isWhitespace() || it.isISOControl() || it == '\\' })
            val uri = URI(trimmed)
            require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
            val url = requireNotNull(trimmed.toHttpUrlOrNull())
            require(url.username.isEmpty() && url.password.isEmpty())
            val scheme = url.scheme.lowercase(Locale.ROOT)
            require(scheme == "https" || (scheme == "http" && isLanHost(url.host)))
            val rawHost = url.host.lowercase(Locale.ROOT)
            val formattedHost = if (rawHost.contains(':') && !rawHost.startsWith("[")) "[$rawHost]" else rawHost
            val portPart = if (url.port == HttpUrl.defaultPort(scheme)) "" else ":${url.port}"
            return "$scheme://$formattedHost$portPart"
        }

        fun isValidPublicKey(publicKeyBase64: String?): Boolean {
            if (publicKeyBase64.isNullOrBlank()) return false
            return runCatching { decodeP256PublicKey(publicKeyBase64) }.isSuccess
        }

        private val P256_P = BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16)
        private val P256_A = BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFC", 16)
        private val P256_B = BigInteger("5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B", 16)
        private val P256_GX = BigInteger("6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296", 16)
        private val P256_GY = BigInteger("4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5", 16)
        private val P256_N = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)

        internal fun decodeP256PublicKey(publicKeyBase64: String): PublicKey {
            val bytes = decodeBase64(publicKeyBase64)
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes))
            val ecKey = key as? ECPublicKey ?: throw IllegalArgumentException("Not an EC public key")
            val params = ecKey.params ?: throw IllegalArgumentException("Missing EC parameters")
            val field = params.curve.field as? ECFieldFp ?: throw IllegalArgumentException("Expected prime field")
            require(
                field.p == P256_P &&
                    params.curve.a == P256_A &&
                    params.curve.b == P256_B &&
                    params.generator.affineX == P256_GX &&
                    params.generator.affineY == P256_GY &&
                    params.order == P256_N &&
                    params.cofactor == 1
            ) { "Expected EC secp256r1 (P-256) public key" }
            val point = ecKey.w
            require(point != ECPoint.POINT_INFINITY) { "Invalid infinity EC point" }
            val x = point.affineX
            val y = point.affineY
            require(x >= BigInteger.ZERO && x < P256_P && y >= BigInteger.ZERO && y < P256_P) { "EC point out of range" }
            val lhs = y.modPow(BigInteger.valueOf(2), P256_P)
            val rhs = x.modPow(BigInteger.valueOf(3), P256_P).add(P256_A.multiply(x)).add(P256_B).mod(P256_P)
            require(lhs == rhs) { "EC point not on secp256r1 curve" }
            return ecKey
        }

        internal fun parseUtcTimestampMillis(iso: String): Long? {
            val match = UTC_PATTERN.matchEntire(iso) ?: return null
            val year = match.groupValues[1].toIntOrNull() ?: return null
            val month = match.groupValues[2].toIntOrNull()?.takeIf { it in 1..12 } ?: return null
            val day = match.groupValues[3].toIntOrNull()?.takeIf { it in 1..31 } ?: return null
            val hour = match.groupValues[4].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
            val minute = match.groupValues[5].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            val second = match.groupValues[6].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            val fraction = match.groupValues[7]
            val millis = if (fraction.isEmpty()) 0 else fraction.padEnd(3, '0').take(3).toInt()
            val cal = GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.ROOT).apply {
                isLenient = false
                set(Calendar.YEAR, year)
                set(Calendar.MONTH, month - 1)
                set(Calendar.DAY_OF_MONTH, day)
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, second)
                set(Calendar.MILLISECOND, millis)
            }
            return runCatching { cal.timeInMillis }.getOrNull()
        }

        private fun decodeBase64(value: String): ByteArray {
            // Works consistently across Android API 24+ and JVM without android.util.Base64 stubs.
            val cleaned = value.trim()
            require(cleaned.isNotEmpty() && cleaned.length % 4 == 0)
            val table = IntArray(128) { -1 }
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
            for (i in alphabet.indices) table[alphabet[i].code] = i
            var padding = 0
            if (cleaned.endsWith("==")) padding = 2 else if (cleaned.endsWith("=")) padding = 1
            val out = ByteArray((cleaned.length / 4) * 3 - padding)
            var outIdx = 0
            var i = 0
            while (i < cleaned.length) {
                val c0 = cleaned[i].code
                val c1 = cleaned[i + 1].code
                val c2 = cleaned[i + 2].code
                val c3 = cleaned[i + 3].code
                require(c0 < 128 && c1 < 128 && c2 < 128 && c3 < 128)
                val v0 = table[c0]; val v1 = table[c1]
                require(v0 >= 0 && v1 >= 0)
                val v2 = if (c2 == '='.code && i + 4 == cleaned.length) 0 else table[c2].also { require(it >= 0) }
                val v3 = if (c3 == '='.code && i + 4 == cleaned.length) 0 else table[c3].also { require(it >= 0) }
                val triple = (v0 shl 18) or (v1 shl 12) or (v2 shl 6) or v3
                if (outIdx < out.size) out[outIdx++] = ((triple ushr 16) and 0xff).toByte()
                if (outIdx < out.size) out[outIdx++] = ((triple ushr 8) and 0xff).toByte()
                if (outIdx < out.size) out[outIdx++] = (triple and 0xff).toByte()
                i += 4
            }
            return out
        }
    }
}
