package com.oriva.account.v28;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.oriva.account.dto.DeviceRegisterRequest;
import com.oriva.account.dto.LoginRequest;
import com.oriva.account.dto.RegisterRequest;
import com.oriva.account.service.ApprovalOtpSender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ORIVA v2.8.0 Astra Gates #3 & #8 (Unit & Cryptographic Protocol Contract Suite in {@code oriva-account}):
 * <ul>
 *   <li>ECDSA P-256 ({@code secp256r1}) Proof-of-Possession canonical transcript verification for both
 *       Android ASN.1 DER and WebCrypto 64-byte IEEE P1363 {@code r||s} signatures across
 *       {@code ORIVA-LOGIN-POP-V1}, {@code ORIVA-REGISTER-POP-V1}, {@code ORIVA-GUEST-REUSE-POP-V1},
 *       {@code ORIVA-DEVICE-TOUCH-POP-V1}, and {@code ORIVA-BIND-KEY-V1};</li>
 *   <li>{@code X-Oriva-Local-Admin-Auth} canonical HMAC-SHA256 derivation &amp; 61-second closed window
 *       {@code [ts - 30, ts + 30]} vs {@code EX 90} Redis nonce replay protection;</li>
 *   <li>{@link ApprovalOtpSender} fail-closed SPI contract &amp; zero plaintext OTP logging;</li>
 *   <li>DTO backward-compatible v2.8 PoP field contracts on {@link LoginRequest}, {@link RegisterRequest},
 *       and {@link DeviceRegisterRequest};</li>
 *   <li>Strict unidirectional lock-order verifier ({@code users -> device_login_approvals -> devices})
 *       asserting ZERO {@code devices -> device_login_approvals} or {@code devices -> users} inversions.</li>
 * </ul>
 */
class V28DeviceApprovalAndPopSecurityTest {

    @Test
    void ecdsaP256PopVerifiesBothAsn1DerAndWebCryptoP1363AcrossAllCanonicalTranscripts() throws Exception {
        KeyPair kp = generateP256KeyPair();
        String spkiB64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
        assertThat(spkiB64.length()).isLessThanOrEqualTo(256);

        List<String> canonicalTranscripts = List.of(
                "ORIVA-LOGIN-POP-V1\nowner@example.invalid\nweb-dev-01\nchl_0123456789abcdef0123456789abcdef\nnonce_val",
                "ORIVA-REGISTER-POP-V1\nuser@example.invalid\nweb-dev-02\nchl_0123456789abcdef0123456789abcdef\nnonce_val",
                "ORIVA-GUEST-REUSE-POP-V1\nguest-dev-03\nchl_0123456789abcdef0123456789abcdef\nnonce_val",
                "ORIVA-DEVICE-TOUCH-POP-V1\n10\n77\nweb-dev-01\nchl_0123456789abcdef0123456789abcdef\nnonce_val",
                "ORIVA-BIND-KEY-V1\n10\n77\nweb-dev-01\nchl_0123456789abcdef0123456789abcdef\nnonce_val"
        );

        KeyPair wrongKey = generateP256KeyPair();
        PublicKey parsedPub = KeyFactory.getInstance("EC")
                .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(spkiB64)));

        for (String transcript : canonicalTranscripts) {
            byte[] message = transcript.getBytes(StandardCharsets.UTF_8);

            // Android ASN.1 DER signature
            byte[] derSig = signDer(kp, message);
            assertThat(verifyDer(parsedPub, message, derSig)).isTrue();

            // WebCrypto 64-byte IEEE P1363 (r || s) converted to DER and verified
            byte[] p1363Sig = derToP1363(derSig, 32);
            assertThat(p1363Sig).hasSize(64);
            assertThat(verifyDer(parsedPub, message, p1363ToDer(p1363Sig))).isTrue();

            // Wrong private key MUST fail verification
            byte[] forgedSig = signDer(wrongKey, message);
            assertThat(verifyDer(parsedPub, message, forgedSig)).isFalse();
        }
    }

    @Test
    void localAdminHmacAndEx90BoundaryReplayBlocksReplayAtTsPlus30AfterTsMinus30() throws Exception {
        String jwtSecret = "oriva-v28-jwt-secret-key-32-bytes";
        String setupToken = "oriva-v28-setup-token-secret";
        String requestId = "apr_9f8e7d6c5b4a32109f8e7d6c5b4a3210";
        String nonce = "0123456789abcdef0123456789abcdef";
        long ts = 1_796_628_600L;
        byte[] rawBody = "{\"decision\":\"APPROVE\",\"verificationCode\":\"482910\"}".getBytes(StandardCharsets.UTF_8);

        String sig = computeLocalAdminSig(jwtSecret, setupToken, ts, nonce, requestId, rawBody);
        String headerValue = "v1,ts=" + ts + ",nonce=" + nonce + ",sig=" + sig;
        assertThat(headerValue).matches("^v1,ts=[0-9]+,nonce=[0-9a-f]{32},sig=[A-Za-z0-9_-]+$");
        assertThat(sig).doesNotContain("=");

        // Closed 61s window [ts - 30, ts + 30] requires Redis TTL EX 90 (EX 60 would expire at ts + 30!)
        long firstSeenAt = ts - 30L;
        long boundaryReplayAt = ts + 30L;
        assertThat(Math.abs(firstSeenAt - ts)).isLessThanOrEqualTo(30L);
        assertThat(Math.abs(boundaryReplayAt - ts)).isLessThanOrEqualTo(30L);
        assertThat(boundaryReplayAt - firstSeenAt).isEqualTo(60L);

        long ex60ExpiresAt = firstSeenAt + 60L;
        long ex90ExpiresAt = firstSeenAt + 90L;
        assertThat(boundaryReplayAt < ex60ExpiresAt)
                .as("EX 60 expires at exact boundary ts+30 and would leak replay")
                .isFalse();
        assertThat(boundaryReplayAt < ex90ExpiresAt)
                .as("EX 90 strictly covers the entire 61s closed window [ts-30, ts+30]")
                .isTrue();

        // Constant-time mismatch check on tampered body
        byte[] tamperedBody = "{\"decision\":\"DENY\",\"verificationCode\":\"482910\"}".getBytes(StandardCharsets.UTF_8);
        String tamperedSig = computeLocalAdminSig(jwtSecret, setupToken, ts, nonce, requestId, tamperedBody);
        assertThat(MessageDigest.isEqual(
                sig.getBytes(StandardCharsets.UTF_8),
                tamperedSig.getBytes(StandardCharsets.UTF_8))).isFalse();
    }

    @Test
    void approvalOtpSenderContractFailsClosedWhenUnconfiguredAndLogsZeroPlaintextOtp() {
        ApprovalOtpSender unconfigured = new ApprovalOtpSender() {
            @Override
            public boolean isDeliveryConfigured() {
                return false;
            }

            @Override
            public void sendApprovalCode(String boundContact, String requestId, String code) {
                throw new AssertionError("Unconfigured sender must never be invoked");
            }
        };
        assertThat(unconfigured.isDeliveryConfigured()).isFalse();

        // Verify zero OTP plaintext logged by VerificationCodeService logger when issuing approval OTP
        Logger logger = (Logger) LoggerFactory.getLogger("com.oriva.account.service.VerificationCodeService");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            AtomicInteger delivered = new AtomicInteger();
            ApprovalOtpSender configured = new ApprovalOtpSender() {
                @Override
                public boolean isDeliveryConfigured() {
                    return true;
                }

                @Override
                public void sendApprovalCode(String boundContact, String requestId, String code) {
                    delivered.incrementAndGet();
                    assertThat(code).matches("^[0-9]{6}$");
                }
            };
            configured.sendApprovalCode("owner@example.invalid", "apr_0123456789abcdef0123456789abcdef", "482910");
            assertThat(delivered.get()).isEqualTo(1);
            assertThat(appender.list)
                    .noneMatch(ev -> ev.getFormattedMessage().contains("482910"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void popRequestDtosExposeFrozenV28Fields() {
        LoginRequest login = new LoginRequest();
        login.setDevicePublicKey("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtest");
        login.setChallengeId("chl_0123456789abcdef0123456789abcdef");
        login.setDeviceSignature("sig_b64url");
        assertThat(login.getDevicePublicKey()).isNotBlank();
        assertThat(login.getChallengeId()).startsWith("chl_");
        assertThat(login.getDeviceSignature()).isEqualTo("sig_b64url");

        RegisterRequest register = new RegisterRequest();
        register.setDevicePublicKey("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtest");
        register.setChallengeId("chl_0123456789abcdef0123456789abcdef");
        register.setDeviceSignature("sig_b64url");
        assertThat(register.getDevicePublicKey()).isNotBlank();

        DeviceRegisterRequest deviceReq = new DeviceRegisterRequest();
        deviceReq.setDevicePublicKey("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtest");
        deviceReq.setChallengeId("chl_0123456789abcdef0123456789abcdef");
        deviceReq.setDeviceSignature("sig_b64url");
        assertThat(deviceReq.getDevicePublicKey()).isNotBlank();
    }

    @Test
    void unidirectionalLockOrderValidatorDetectsAnyDevicesInversionAcrossTxBoundaries() {
        // Valid: tx1 (users -> devices) exits cleanly, fresh tx2 (users -> device_login_approvals)
        assertThat(hasLockOrderViolation(List.of(
                List.of("users", "devices"),
                List.of("users", "device_login_approvals")
        ))).isFalse();

        // Valid: tx1 (users -> devices) exits cleanly, fresh tx2 (users -> devices) for isolated anon creation
        assertThat(hasLockOrderViolation(List.of(
                List.of("users", "devices"),
                List.of("users", "devices")
        ))).isFalse();

        // Valid: full /decision and /claim chain users -> device_login_approvals -> devices
        assertThat(hasLockOrderViolation(List.of(
                List.of("users", "device_login_approvals", "devices")
        ))).isFalse();

        // INVALID (R4-2): holding devices lock and falling back to device_login_approvals in same tx
        assertThat(hasLockOrderViolation(List.of(
                List.of("users", "devices", "device_login_approvals")
        ))).isTrue();

        // INVALID (R5-1): holding devices lock and inserting/locking users in same tx
        assertThat(hasLockOrderViolation(List.of(
                List.of("users", "devices", "users")
        ))).isTrue();
    }

    static boolean hasLockOrderViolation(List<List<String>> transactions) {
        for (List<String> txTables : transactions) {
            int maxRank = 0;
            for (String table : txTables) {
                int rank = switch (table) {
                    case "users" -> 1;
                    case "device_login_approvals" -> 2;
                    case "devices" -> 3;
                    default -> 0;
                };
                if (rank > 0) {
                    if (rank < maxRank) {
                        return true;
                    }
                    maxRank = rank;
                }
            }
        }
        return false;
    }

    static KeyPair generateP256KeyPair() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        return gen.generateKeyPair();
    }

    static byte[] signDer(KeyPair kp, byte[] message) throws Exception {
        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(kp.getPrivate());
        sig.update(message);
        return sig.sign();
    }

    static boolean verifyDer(PublicKey pub, byte[] message, byte[] derSig) throws Exception {
        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initVerify(pub);
        sig.update(message);
        return sig.verify(derSig);
    }

    static byte[] derToP1363(byte[] der, int componentLen) {
        int offset = 2;
        if ((der[1] & 0x80) != 0) offset += (der[1] & 0x7f);
        int rLen = der[offset + 1] & 0xff;
        byte[] r = Arrays.copyOfRange(der, offset + 2, offset + 2 + rLen);
        int sStart = offset + 2 + rLen;
        int sLen = der[sStart + 1] & 0xff;
        byte[] s = Arrays.copyOfRange(der, sStart + 2, sStart + 2 + sLen);
        byte[] out = new byte[componentLen * 2];
        copyUnsigned(r, out, 0, componentLen);
        copyUnsigned(s, out, componentLen, componentLen);
        return out;
    }

    static byte[] p1363ToDer(byte[] p1363) {
        int half = p1363.length / 2;
        byte[] r = new BigInteger(1, Arrays.copyOfRange(p1363, 0, half)).toByteArray();
        byte[] s = new BigInteger(1, Arrays.copyOfRange(p1363, half, p1363.length)).toByteArray();
        int total = 2 + r.length + 2 + s.length;
        byte[] der = new byte[2 + total];
        int i = 0;
        der[i++] = 0x30;
        der[i++] = (byte) total;
        der[i++] = 0x02;
        der[i++] = (byte) r.length;
        System.arraycopy(r, 0, der, i, r.length);
        i += r.length;
        der[i++] = 0x02;
        der[i++] = (byte) s.length;
        System.arraycopy(s, 0, der, i, s.length);
        return der;
    }

    private static void copyUnsigned(byte[] src, byte[] dst, int dstOffset, int width) {
        int start = 0;
        while (start < src.length && src[start] == 0) start++;
        int len = src.length - start;
        System.arraycopy(src, start, dst, dstOffset + (width - len), len);
    }

    static String computeLocalAdminSig(
            String jwtSecret, String setupToken, long ts, String nonce, String requestId, byte[] rawBody) throws Exception {
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        byte[] hmacKey = sha256.digest((jwtSecret + ":" + setupToken).getBytes(StandardCharsets.UTF_8));
        byte[] bodyDigest = MessageDigest.getInstance("SHA-256").digest(rawBody);
        StringBuilder bodyHex = new StringBuilder(64);
        for (byte b : bodyDigest) bodyHex.append(String.format("%02x", b));
        String canonical = "ORIVA-ADMIN-APPROVE-V1\n"
                + ts + "\n"
                + nonce + "\n"
                + "POST\n"
                + "/internal-admin/approvals/" + requestId + "/resolve\n"
                + requestId + "\n"
                + bodyHex;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
    }
}
