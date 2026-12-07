package com.oriva.app.api

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import okio.ByteString.Companion.toByteString
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Hardware-backed ECDSA P-256 device identity key manager using `AndroidKeyStore` (`oriva_device_pop_v1`)
 * for proof-of-possession (PoP) login, registration, guest reuse, and device key binding (§2.3).
 */
object DeviceIdentityKeyStore {

    const val ALIAS = "oriva_device_pop_v1"

    private val lock = Any()
    @Volatile private var testKeyPairOverride: KeyPair? = null

    data class PopProof(
        val devicePublicKey: String,
        val challengeId: String,
        val deviceSignature: String,
    )

    internal fun setTestKeyPairForTest(pair: KeyPair?) {
        testKeyPairOverride = pair
    }

    fun getOrCreatePublicKeyBase64(): String = synchronized(lock) {
        testKeyPairOverride?.let {
            return@synchronized it.public.encoded.toByteString().base64()
        }
        val (_, pubEncoded) = ensureKeyStoreEntry()
        pubEncoded.toByteString().base64()
    }

    fun signPayload(payloadUtf8: String): String = synchronized(lock) {
        val privateKey: PrivateKey = testKeyPairOverride?.private ?: ensureKeyStoreEntry().first
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey)
        sig.update(payloadUtf8.toByteArray(Charsets.UTF_8))
        sig.sign().toByteString().base64Url().trimEnd('=')
    }

    fun buildLoginProof(
        account: String,
        deviceUid: String,
        challengeId: String,
        challengeNonce: String,
    ): PopProof {
        val payload = "ORIVA-LOGIN-POP-V1\n${account.trim().lowercase()}\n$deviceUid\n$challengeId\n$challengeNonce"
        return PopProof(
            devicePublicKey = getOrCreatePublicKeyBase64(),
            challengeId = challengeId,
            deviceSignature = signPayload(payload),
        )
    }

    fun buildRegisterProof(
        account: String,
        deviceUid: String,
        challengeId: String,
        challengeNonce: String,
    ): PopProof {
        val payload = "ORIVA-REGISTER-POP-V1\n${account.trim().lowercase()}\n$deviceUid\n$challengeId\n$challengeNonce"
        return PopProof(
            devicePublicKey = getOrCreatePublicKeyBase64(),
            challengeId = challengeId,
            deviceSignature = signPayload(payload),
        )
    }

    fun buildGuestReuseProof(
        deviceUid: String,
        challengeId: String,
        challengeNonce: String,
    ): PopProof {
        val payload = "ORIVA-GUEST-REUSE-POP-V1\n$deviceUid\n$challengeId\n$challengeNonce"
        return PopProof(
            devicePublicKey = getOrCreatePublicKeyBase64(),
            challengeId = challengeId,
            deviceSignature = signPayload(payload),
        )
    }

    fun buildDeviceTouchProof(
        userId: Long,
        deviceId: Long,
        deviceUid: String,
        challengeId: String,
        challengeNonce: String,
    ): PopProof {
        val payload = "ORIVA-DEVICE-TOUCH-POP-V1\n$userId\n$deviceId\n$deviceUid\n$challengeId\n$challengeNonce"
        return PopProof(
            devicePublicKey = getOrCreatePublicKeyBase64(),
            challengeId = challengeId,
            deviceSignature = signPayload(payload),
        )
    }

    fun buildBindPublicKeyProof(
        userId: Long,
        deviceId: Long,
        deviceUid: String,
        challengeId: String,
        challengeNonce: String,
    ): PopProof {
        val payload = "ORIVA-BIND-KEY-V1\n$userId\n$deviceId\n$deviceUid\n$challengeId\n$challengeNonce"
        return PopProof(
            devicePublicKey = getOrCreatePublicKeyBase64(),
            challengeId = challengeId,
            deviceSignature = signPayload(payload),
        )
    }

    private fun ensureKeyStoreEntry(): Pair<PrivateKey, ByteArray> {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry
        val pubEncoded = existing?.certificate?.publicKey?.encoded
        if (existing != null && pubEncoded != null && existing.certificate.publicKey.algorithm == "EC") {
            return existing.privateKey to pubEncoded
        }
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        kpg.initialize(spec)
        val kp = kpg.generateKeyPair()
        return kp.private to kp.public.encoded
    }
}
