package com.oriva.app.setup;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;

/**
 * 单例部署实例的密码学身份与安全迁移证明服务（ECDSA P-256 / SHA256withECDSA）。
 * <p>
 * 仅依赖 {@link JdbcTemplate}，绝不引用 {@code AuthService}，保持 Spring Bean 依赖图单向无环。
 */
@Service
public class InstanceIdentityService {

    public static final int PROTOCOL_VERSION = 1;
    private static final Duration PROOF_TTL = Duration.ofMinutes(15);
    private static final Duration CLOCK_SKEW_TOLERANCE = Duration.ofSeconds(60);
    private static final BigInteger P256_P = new BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16);
    private static final BigInteger P256_A = new BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFC", 16);
    private static final BigInteger P256_B = new BigInteger("5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B", 16);
    private static final BigInteger P256_GX = new BigInteger("6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296", 16);
    private static final BigInteger P256_GY = new BigInteger("4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5", 16);
    private static final BigInteger P256_N = new BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);

    private final JdbcTemplate jdbc;
    private final SecureRandom secureRandom = new SecureRandom();

    public InstanceIdentityService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record InstanceIdentity(
            String instanceId,
            String relocationPublicKey,
            boolean initialized,
            String instanceLabel,
            Long ownerUserId
    ) {}

    public record RelocationProofPayload(
            int protocolVersion,
            String instanceId,
            String canonicalOrigin,
            String nonce,
            String issuedAt,
            String expiresAt
    ) {}

    public record RelocationProofResult(
            String proof,
            RelocationProofPayload payload
    ) {}

    public record IdentityChallengeResult(
            InstanceIdentity identity,
            String challengeNonce,
            String challengeSignature
    ) {}

    public record VerificationResult(
            boolean valid,
            String reason
    ) {}

    private static final java.util.regex.Pattern CHALLENGE_NONCE_PATTERN =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_-]{16,128}$");

    /**
     * 读取并在缺失时惰性生成 ECDSA P-256 密钥对，兼容从旧版本升级而来的数据库。
     * 仅当公钥与私钥列均为 SQL NULL 时生成新密钥对；任何部分缺失/空串/损坏状态均 fail-closed。
     */
    public synchronized InstanceIdentity ensureIdentity() {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT instance_id, initialized, instance_label, owner_user_id, relocation_public_key, relocation_private_key "
                        + "FROM deployment_instance WHERE id = 1");
        String instanceId = asNonBlankString(row.get("instance_id"));
        if (instanceId == null) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "实例标识不可用");
        }
        Object rawPublicObj = row.get("relocation_public_key");
        Object rawPrivateObj = row.get("relocation_private_key");
        String publicKey;
        if (rawPublicObj == null && rawPrivateObj == null) {
            KeyPair pair = generateP256KeyPair();
            String generatedPub = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
            String generatedPriv = Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded());
            jdbc.update(
                    "UPDATE deployment_instance SET relocation_public_key = ?, relocation_private_key = ? "
                            + "WHERE id = 1 AND relocation_public_key IS NULL AND relocation_private_key IS NULL",
                    generatedPub, generatedPriv);
            Map<String, Object> refreshed = jdbc.queryForMap(
                    "SELECT relocation_public_key, relocation_private_key FROM deployment_instance WHERE id = 1");
            String persistedPub = asNonBlankString(refreshed.get("relocation_public_key"));
            String persistedPriv = asNonBlankString(refreshed.get("relocation_private_key"));
            if (!isValidKeyPair(persistedPub, persistedPriv)) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "实例迁移密钥对持久化失败或状态异常");
            }
            publicKey = persistedPub;
        } else {
            String rawPublicKey = asNonBlankString(rawPublicObj);
            String rawPrivateKey = asNonBlankString(rawPrivateObj);
            if (!isValidKeyPair(rawPublicKey, rawPrivateKey)) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "实例迁移密钥对已损坏或不匹配");
            }
            publicKey = rawPublicKey;
        }
        boolean initialized = toBoolean(row.get("initialized"));
        String label = initialized ? asNonBlankString(row.get("instance_label")) : null;
        Long ownerUserId = row.get("owner_user_id") instanceof Number number ? number.longValue() : null;
        return new InstanceIdentity(instanceId, publicKey, initialized, label, ownerUserId);
    }

    /**
     * 仅实例所有者可为经过严格规范化与 TLS/LAN 校验的目标 origin 签发短期迁移证明。
     */
    public RelocationProofResult issueRelocationProof(Long callerUserId, String rawTargetOrigin) {
        return issueRelocationProof(callerUserId, rawTargetOrigin, Instant.now());
    }

    RelocationProofResult issueRelocationProof(Long callerUserId, String rawTargetOrigin, Instant now) {
        if (callerUserId == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未认证");
        }
        InstanceIdentity identity = ensureIdentity();
        if (!identity.initialized() || identity.ownerUserId() == null || !identity.ownerUserId().equals(callerUserId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅实例所有者可签发迁移证明");
        }
        String canonicalOrigin = parseCanonicalOrigin(rawTargetOrigin);
        Map<String, Object> keyRow = jdbc.queryForMap(
                "SELECT relocation_private_key FROM deployment_instance WHERE id = 1");
        String privateKeyB64 = asNonBlankString(keyRow.get("relocation_private_key"));
        PrivateKey privateKey = decodePrivateKey(privateKeyB64);

        byte[] nonceBytes = new byte[16];
        secureRandom.nextBytes(nonceBytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
        Instant issued = now.truncatedTo(ChronoUnit.SECONDS);
        Instant expires = issued.plus(PROOF_TTL);

        RelocationProofPayload payload = new RelocationProofPayload(
                PROTOCOL_VERSION,
                identity.instanceId(),
                canonicalOrigin,
                nonce,
                issued.toString(),
                expires.toString()
        );
        String proof = signCanonicalPayload(privateKey, payload);
        return new RelocationProofResult(proof, payload);
    }

    public VerificationResult verifyRelocationProof(String proofBase64, RelocationProofPayload payload) {
        return verifyRelocationProof(proofBase64, payload, Instant.now());
    }

    VerificationResult verifyRelocationProof(String proofBase64, RelocationProofPayload payload, Instant now) {
        if (proofBase64 == null || proofBase64.isBlank() || payload == null) {
            return new VerificationResult(false, "迁移证明缺少必要字段");
        }
        if (payload.protocolVersion() != PROTOCOL_VERSION) {
            return new VerificationResult(false, "不支持的迁移协议版本");
        }
        InstanceIdentity identity = ensureIdentity();
        if (!identity.instanceId().equals(payload.instanceId())) {
            return new VerificationResult(false, "实例标识不匹配");
        }
        if (payload.nonce() == null || payload.nonce().isBlank() || payload.nonce().contains("\n") || payload.nonce().contains("\r")) {
            return new VerificationResult(false, "无效的迁移随机数");
        }
        String parsedOrigin;
        try {
            parsedOrigin = parseCanonicalOrigin(payload.canonicalOrigin());
        } catch (ResponseStatusException e) {
            return new VerificationResult(false, "目标地址不符合安全策略");
        }
        if (!parsedOrigin.equals(payload.canonicalOrigin())) {
            return new VerificationResult(false, "目标地址未规范化");
        }
        Instant issuedAt;
        Instant expiresAt;
        try {
            issuedAt = Instant.parse(payload.issuedAt());
            expiresAt = Instant.parse(payload.expiresAt());
        } catch (Exception e) {
            return new VerificationResult(false, "迁移证明时间戳无效");
        }
        if (!expiresAt.isAfter(issuedAt) || now.isAfter(expiresAt) || issuedAt.isAfter(now.plus(CLOCK_SKEW_TOLERANCE))) {
            return new VerificationResult(false, "迁移证明已过期或时间无效");
        }
        try {
            PublicKey publicKey = decodePublicKey(identity.relocationPublicKey());
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initVerify(publicKey);
            sig.update(canonicalSigningMessage(payload));
            byte[] signatureBytes = Base64.getDecoder().decode(proofBase64);
            boolean ok = sig.verify(signatureBytes);
            return new VerificationResult(ok, ok ? "ok" : "签名校验失败");
        } catch (Exception e) {
            return new VerificationResult(false, "签名校验失败");
        }
    }

    /**
     * 按 {@link SetupService} 同等级边界校验并规范化目标 origin；绝不读取 HTTP {@code Host} 头。
     */
    public static String parseCanonicalOrigin(String raw) {
        try {
            if (raw == null || raw.isBlank() || raw.length() > 2048
                    || raw.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c) || c == '\\')) {
                throw new IllegalArgumentException();
            }
            URI uri = new URI(raw);
            if (uri.getScheme() == null || uri.getHost() == null || uri.getHost().contains("%")
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || uri.getPort() == 0 || uri.getPort() > 65535) {
                throw new IllegalArgumentException();
            }
            String rawPath = uri.getRawPath();
            if (rawPath != null && !rawPath.isEmpty() && !"/".equals(rawPath)) {
                throw new IllegalArgumentException();
            }
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (!"https".equals(scheme) && !("http".equals(scheme) && SetupService.isLanHost(host))) {
                throw new IllegalArgumentException();
            }
            int port = uri.getPort();
            if (("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80)) {
                port = -1;
            }
            return scheme + "://" + host + (port == -1 ? "" : ":" + port);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "目标地址无效：公网需 HTTPS，私网可使用 HTTP；不能包含凭据、路径、查询或片段");
        }
    }

    public synchronized IdentityChallengeResult ensureIdentityWithChallenge(String nonce) {
        if (nonce != null && !CHALLENGE_NONCE_PATTERN.matcher(nonce).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "身份校验随机数无效");
        }
        InstanceIdentity identity = ensureIdentity();
        if (nonce == null) {
            return new IdentityChallengeResult(identity, null, null);
        }
        Map<String, Object> keyRow = jdbc.queryForMap(
                "SELECT relocation_private_key FROM deployment_instance WHERE id = 1");
        String privateKeyB64 = asNonBlankString(keyRow.get("relocation_private_key"));
        PrivateKey privateKey = decodePrivateKey(privateKeyB64);
        String signature = signMessage(
                privateKey,
                canonicalIdentityChallengeMessage(identity.instanceId(), nonce, identity.relocationPublicKey()),
                "无法签发身份质询签名"
        );
        return new IdentityChallengeResult(identity, nonce, signature);
    }

    public static byte[] canonicalIdentityChallengeMessage(String instanceId, String nonce, String relocationPublicKey) {
        String canonical = "oriva-identity-challenge-v1\n" + instanceId + "\n" + nonce + "\n" + relocationPublicKey;
        return canonical.getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] canonicalSigningMessage(RelocationProofPayload payload) {
        String canonical = "oriva-relocation-v1\n"
                + payload.protocolVersion() + "\n"
                + payload.instanceId() + "\n"
                + payload.canonicalOrigin() + "\n"
                + payload.nonce() + "\n"
                + payload.issuedAt() + "\n"
                + payload.expiresAt() + "\n";
        return canonical.getBytes(StandardCharsets.UTF_8);
    }

    private static String signCanonicalPayload(PrivateKey privateKey, RelocationProofPayload payload) {
        return signMessage(privateKey, canonicalSigningMessage(payload), "无法签发迁移证明");
    }

    private static String signMessage(PrivateKey privateKey, byte[] message, String errorMessage) {
        try {
            Signature signature = Signature.getInstance("SHA256withECDSA");
            signature.initSign(privateKey);
            signature.update(message);
            return Base64.getEncoder().encodeToString(signature.sign());
        } catch (Exception e) {
            throw new IllegalStateException(errorMessage, e);
        }
    }

    private KeyPair generateP256KeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"), secureRandom);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException("无法生成 ECDSA P-256 密钥对", e);
        }
    }

    private boolean isValidKeyPair(String publicKeyB64, String privateKeyB64) {
        if (publicKeyB64 == null || privateKeyB64 == null) {
            return false;
        }
        try {
            PublicKey pub = decodePublicKey(publicKeyB64);
            PrivateKey priv = decodePrivateKey(privateKeyB64);
            if (!(priv instanceof ECPrivateKey ecPriv) || !isSecp256r1Params(ecPriv.getParams())) {
                return false;
            }
            byte[] challenge = new byte[32];
            secureRandom.nextBytes(challenge);
            Signature signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(priv, secureRandom);
            signer.update(challenge);
            byte[] sig = signer.sign();

            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(pub);
            verifier.update(challenge);
            return verifier.verify(sig);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isSecp256r1Params(ECParameterSpec params) {
        if (params == null || !(params.getCurve().getField() instanceof ECFieldFp field)) {
            return false;
        }
        return field.getP().equals(P256_P)
                && params.getCurve().getA().equals(P256_A)
                && params.getCurve().getB().equals(P256_B)
                && params.getGenerator().getAffineX().equals(P256_GX)
                && params.getGenerator().getAffineY().equals(P256_GY)
                && params.getOrder().equals(P256_N)
                && params.getCofactor() == 1;
    }

    private static PublicKey decodePublicKey(String b64) throws Exception {
        byte[] bytes = Base64.getDecoder().decode(b64);
        PublicKey key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(bytes));
        if (!(key instanceof ECPublicKey ecKey) || !isSecp256r1Params(ecKey.getParams())) {
            throw new IllegalArgumentException("Expected EC secp256r1 (P-256) public key");
        }
        ECPoint point = ecKey.getW();
        if (ECPoint.POINT_INFINITY.equals(point)) {
            throw new IllegalArgumentException("Invalid infinity EC point");
        }
        BigInteger x = point.getAffineX();
        BigInteger y = point.getAffineY();
        if (x.signum() < 0 || x.compareTo(P256_P) >= 0 || y.signum() < 0 || y.compareTo(P256_P) >= 0) {
            throw new IllegalArgumentException("EC point out of range");
        }
        BigInteger lhs = y.modPow(BigInteger.TWO, P256_P);
        BigInteger rhs = x.modPow(BigInteger.valueOf(3), P256_P).add(P256_A.multiply(x)).add(P256_B).mod(P256_P);
        if (!lhs.equals(rhs)) {
            throw new IllegalArgumentException("EC point not on secp256r1 curve");
        }
        return key;
    }

    private static PrivateKey decodePrivateKey(String b64) {
        try {
            byte[] bytes = Base64.getDecoder().decode(b64);
            return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("实例迁移私钥不可用", e);
        }
    }

    private static String asNonBlankString(Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    private static boolean toBoolean(Object value) {
        return Boolean.TRUE.equals(value) || (value instanceof Number number && number.intValue() != 0);
    }
}
