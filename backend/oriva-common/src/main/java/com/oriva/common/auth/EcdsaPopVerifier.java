package com.oriva.common.auth;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;

/**
 * ECDSA P-256 (secp256r1 / OID 1.2.840.10045.3.1.7) 设备公钥规范化校验与 PoP 验签器。
 * 兼容 Android ASN.1 DER 与 WebCrypto 64 字节 IEEE P1363 {@code r||s} 签名格式。
 */
public final class EcdsaPopVerifier {

    private static final BigInteger P256_P = new BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16);
    private static final BigInteger P256_A = new BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFC", 16);
    private static final BigInteger P256_B = new BigInteger("5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B", 16);
    private static final BigInteger P256_N = new BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);
    private static final BigInteger P256_GX = new BigInteger("6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296", 16);
    private static final BigInteger P256_GY = new BigInteger("4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5", 16);

    private static final byte[] P256_SPKI_PREFIX = new byte[] {
            0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x02, 0x01,
            0x06, 0x08, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x03, 0x01, 0x07,
            0x03, 0x42, 0x00, 0x04
    };

    private EcdsaPopVerifier() {
    }

    /**
     * 解析并严格校验 ECDSA P-256 X.509 SPKI DER 公钥，返回规范标准 Base64 编码。非法输入返回 {@code null}。
     */
    public static String normalizeAndValidatePublicKey(String rawBase64Spki) {
        if (rawBase64Spki == null) {
            return null;
        }
        String trimmed = rawBase64Spki.trim();
        if (trimmed.isEmpty() || trimmed.length() > 256) {
            return null;
        }
        byte[] der = decodeFlexibleBase64(trimmed);
        if (der == null || der.length != 91) {
            return null;
        }
        for (int i = 0; i < P256_SPKI_PREFIX.length; i++) {
            if (der[i] != P256_SPKI_PREFIX[i]) {
                return null;
            }
        }
        ECPublicKey ecKey = parseP256PublicKey(der);
        if (ecKey == null) {
            return null;
        }
        return Base64.getEncoder().encodeToString(der);
    }

    public static boolean verify(String rawBase64Spki, String canonicalPayload, String rawSignature) {
        if (rawBase64Spki == null || canonicalPayload == null || rawSignature == null) {
            return false;
        }
        String normalizedKey = normalizeAndValidatePublicKey(rawBase64Spki);
        if (normalizedKey == null) {
            return false;
        }
        String trimmedSig = rawSignature.trim();
        if (trimmedSig.isEmpty() || trimmedSig.length() > 192) {
            return false;
        }
        byte[] derKey = Base64.getDecoder().decode(normalizedKey);
        ECPublicKey ecKey = parseP256PublicKey(derKey);
        if (ecKey == null) {
            return false;
        }
        byte[] sigBytes = decodeFlexibleBase64(trimmedSig);
        if (sigBytes == null || sigBytes.length == 0) {
            return false;
        }
        byte[] derSig;
        if (sigBytes.length == 64) {
            derSig = p1363ToDer(sigBytes);
            if (derSig == null) {
                return false;
            }
        } else if (sigBytes.length >= 8 && sigBytes.length <= 72 && sigBytes[0] == 0x30) {
            derSig = sigBytes;
        } else {
            return false;
        }
        try {
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initVerify(ecKey);
            sig.update(canonicalPayload.getBytes(StandardCharsets.UTF_8));
            return sig.verify(derSig);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static ECPublicKey parseP256PublicKey(byte[] der) {
        try {
            PublicKey pk = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(der));
            if (!(pk instanceof ECPublicKey ecKey)) {
                return null;
            }
            ECParameterSpec spec = ecKey.getParams();
            if (spec == null || spec.getCofactor() != 1 || !P256_N.equals(spec.getOrder())) {
                return null;
            }
            if (!(spec.getCurve().getField() instanceof ECFieldFp fp) || !P256_P.equals(fp.getP())) {
                return null;
            }
            if (!P256_A.equals(spec.getCurve().getA()) || !P256_B.equals(spec.getCurve().getB())) {
                return null;
            }
            if (!P256_GX.equals(spec.getGenerator().getAffineX()) || !P256_GY.equals(spec.getGenerator().getAffineY())) {
                return null;
            }
            ECPoint w = ecKey.getW();
            if (w == null || ECPoint.POINT_INFINITY.equals(w)) {
                return null;
            }
            BigInteger x = w.getAffineX();
            BigInteger y = w.getAffineY();
            if (x.signum() < 0 || x.compareTo(P256_P) >= 0 || y.signum() < 0 || y.compareTo(P256_P) >= 0) {
                return null;
            }
            BigInteger lhs = y.multiply(y).mod(P256_P);
            BigInteger rhs = x.pow(3).add(P256_A.multiply(x)).add(P256_B).mod(P256_P);
            if (!lhs.equals(rhs)) {
                return null;
            }
            return ecKey;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static byte[] decodeFlexibleBase64(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x20 || c >= 0x7F) {
                return null;
            }
        }
        try {
            if (value.indexOf('-') >= 0 || value.indexOf('_') >= 0) {
                return Base64.getUrlDecoder().decode(value);
            }
            return Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException ignored) {
            try {
                return Base64.getUrlDecoder().decode(value);
            } catch (IllegalArgumentException ignored2) {
                return null;
            }
        }
    }

    private static byte[] p1363ToDer(byte[] p1363) {
        if (p1363.length != 64) {
            return null;
        }
        BigInteger r = new BigInteger(1, Arrays.copyOfRange(p1363, 0, 32));
        BigInteger s = new BigInteger(1, Arrays.copyOfRange(p1363, 32, 64));
        if (r.signum() <= 0 || s.signum() <= 0 || r.compareTo(P256_N) >= 0 || s.compareTo(P256_N) >= 0) {
            return null;
        }
        byte[] rBytes = r.toByteArray();
        byte[] sBytes = s.toByteArray();
        int totalLen = 2 + rBytes.length + 2 + sBytes.length;
        if (totalLen > 127) {
            return null;
        }
        byte[] der = new byte[2 + totalLen];
        int idx = 0;
        der[idx++] = 0x30;
        der[idx++] = (byte) totalLen;
        der[idx++] = 0x02;
        der[idx++] = (byte) rBytes.length;
        System.arraycopy(rBytes, 0, der, idx, rBytes.length);
        idx += rBytes.length;
        der[idx++] = 0x02;
        der[idx++] = (byte) sBytes.length;
        System.arraycopy(sBytes, 0, der, idx, sBytes.length);
        return der;
    }
}
