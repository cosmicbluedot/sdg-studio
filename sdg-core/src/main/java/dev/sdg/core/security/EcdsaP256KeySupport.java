package dev.sdg.core.security;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

/**
 * Pure-JDK JCA helper for ECDSA P-256 ({@code secp256r1} / {@code ES256}) keys, RFC 7515
 * IEEE-P1363 64-byte signatures, and RFC 7638 JWK SHA-256 thumbprints.
 */
public final class EcdsaP256KeySupport {

    public static final String KTY_EC = "EC";
    public static final String CRV_P256 = "P-256";
    public static final String ALG_ES256 = "ES256";
    public static final String USE_SIG = "sig";

    public static final String JCA_KEY_ALGORITHM = "EC";
    public static final String CURVE_NAME = "secp256r1";
    public static final String JCA_SIGNATURE_ALGORITHM = "SHA256withECDSAinP1363Format";

    private static final int COORDINATE_BYTES = 32;
    private static final int RAW_SIGNATURE_BYTES = 64;
    private static final ECParameterSpec P256_SPEC = resolveP256Spec();

    /** Base64URL-encoded affine coordinates {@code (x, y)} of a P-256 public key. */
    public record Coordinates(String x, String y) {}

    private EcdsaP256KeySupport() {}

    /** Generates a fresh ECDSA P-256 ({@code secp256r1}) keypair. */
    public static KeyPair generateKeyPair() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance(JCA_KEY_ALGORITHM);
            kpg.initialize(new ECGenParameterSpec(CURVE_NAME));
            return kpg.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("ECDSA P-256 KeyPairGenerator unavailable in JVM", e);
        }
    }

    /** Decodes a PKCS#8 private key and X.509 SPKI public key as an EC P-256 {@link KeyPair}. */
    public static KeyPair decodeKeyPair(byte[] pkcs8, byte[] x509) {
        Objects.requireNonNull(pkcs8, "pkcs8 must not be null");
        Objects.requireNonNull(x509, "x509 must not be null");
        try {
            KeyFactory kf = KeyFactory.getInstance(JCA_KEY_ALGORITHM);
            PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(x509));
            extractCoordinates(pub);
            return new KeyPair(pub, priv);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Invalid ECDSA P-256 PKCS#8 / X.509 key encoding.", e);
        }
    }

    /** Verifies that an EC P-256 private and public key form a matching pair. */
    public static void verifyKeyPairConsistency(KeyPair kp) {
        Objects.requireNonNull(kp, "kp must not be null");
        byte[] probe = "sdg-es256-keypair-check".getBytes(StandardCharsets.UTF_8);
        byte[] sig = sign(kp.getPrivate(), probe);
        if (!verify(kp.getPublic(), probe, sig)) {
            throw new IllegalArgumentException("ECDSA P-256 private and public keys do not match.");
        }
    }

    /** Extracts fixed-width 32-byte Base64URL {@code (x, y)} coordinates from an EC P-256 public key. */
    public static Coordinates extractCoordinates(PublicKey publicKey) {
        if (!(publicKey instanceof ECPublicKey ecPub)) {
            throw new IllegalArgumentException("Public key is not an EC key.");
        }
        ECParameterSpec params = ecPub.getParams();
        if (params == null || params.getCurve() == null || params.getCurve().getField().getFieldSize() != 256) {
            throw new IllegalArgumentException("EC public key must use the 256-bit P-256 curve.");
        }
        ECPoint w = ecPub.getW();
        if (w == null || w == ECPoint.POINT_INFINITY) {
            throw new IllegalArgumentException("EC public key point must not be infinity.");
        }
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String x = encoder.encodeToString(toFixed32Unsigned(w.getAffineX()));
        String y = encoder.encodeToString(toFixed32Unsigned(w.getAffineY()));
        return new Coordinates(x, y);
    }

    /** Reconstructs an ECDSA P-256 {@link PublicKey} from Base64URL-encoded {@code (x, y)} coordinates. */
    public static PublicKey publicKeyFromBase64Url(String xBase64Url, String yBase64Url) {
        if (xBase64Url == null || xBase64Url.isBlank() || yBase64Url == null || yBase64Url.isBlank()) {
            throw new IllegalArgumentException("JWK 'x' and 'y' parameters must not be null or blank.");
        }
        byte[] xBytes = Base64.getUrlDecoder().decode(xBase64Url);
        byte[] yBytes = Base64.getUrlDecoder().decode(yBase64Url);
        if (xBytes.length != COORDINATE_BYTES || yBytes.length != COORDINATE_BYTES) {
            throw new IllegalArgumentException("EC P-256 'x' and 'y' coordinates must each decode to 32 bytes.");
        }
        ECPoint point = new ECPoint(new BigInteger(1, xBytes), new BigInteger(1, yBytes));
        try {
            return KeyFactory.getInstance(JCA_KEY_ALGORITHM).generatePublic(new ECPublicKeySpec(point, P256_SPEC));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Failed to decode EC P-256 public key from JWK coordinates.", e);
        }
    }

    /**
     * Computes the deterministic RFC 7638 Base64URL SHA-256 JWK thumbprint over canonical
     * {@code {"crv":"P-256","kty":"EC","x":"...","y":"..."}}.
     */
    public static String computeJwkThumbprint(String xBase64Url, String yBase64Url) {
        if (xBase64Url == null || xBase64Url.isBlank() || yBase64Url == null || yBase64Url.isBlank()) {
            throw new IllegalArgumentException("JWK 'x' and 'y' coordinates must not be null or blank.");
        }
        String canonicalJwk = "{\"crv\":\"" + CRV_P256
                + "\",\"kty\":\"" + KTY_EC
                + "\",\"x\":\"" + xBase64Url
                + "\",\"y\":\"" + yBase64Url + "\"}";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonicalJwk.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable in JVM", e);
        }
    }

    /** Builds a {@link KeyProvider.PublicJwk} for an ECDSA P-256 public key with the given status. */
    public static KeyProvider.PublicJwk toPublicJwk(PublicKey publicKey, String status) {
        Coordinates coords = extractCoordinates(publicKey);
        String kid = computeJwkThumbprint(coords.x(), coords.y());
        String effectiveStatus = (status == null || status.isBlank()) ? KeyProvider.STATUS_ACTIVE : status;
        return new KeyProvider.PublicJwk(KTY_EC, CRV_P256, kid, USE_SIG, ALG_ES256, coords.x(), coords.y(), effectiveStatus);
    }

    /** Signs {@code canonicalBytes} using {@code SHA256withECDSAinP1363Format} (64-byte {@code r || s}). */
    public static byte[] sign(PrivateKey privateKey, byte[] canonicalBytes) {
        Objects.requireNonNull(privateKey, "privateKey must not be null");
        Objects.requireNonNull(canonicalBytes, "canonicalBytes must not be null");
        try {
            Signature sig = Signature.getInstance(JCA_SIGNATURE_ALGORITHM);
            sig.initSign(privateKey);
            sig.update(canonicalBytes);
            return sig.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("ES256 signing failed", e);
        }
    }

    /** Verifies a 64-byte IEEE-P1363 {@code r || s} ES256 signature over {@code canonicalBytes}. */
    public static boolean verify(PublicKey publicKey, byte[] canonicalBytes, byte[] signature) {
        if (publicKey == null || canonicalBytes == null || signature == null || signature.length != RAW_SIGNATURE_BYTES) {
            return false;
        }
        try {
            Signature sig = Signature.getInstance(JCA_SIGNATURE_ALGORITHM);
            sig.initVerify(publicKey);
            sig.update(canonicalBytes);
            return sig.verify(signature);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    private static byte[] toFixed32Unsigned(BigInteger coordinate) {
        if (coordinate == null || coordinate.signum() < 0) {
            throw new IllegalArgumentException("EC P-256 coordinate must be non-negative.");
        }
        byte[] raw = coordinate.toByteArray();
        if (raw.length == COORDINATE_BYTES) {
            return raw;
        }
        if (raw.length == COORDINATE_BYTES + 1 && raw[0] == 0) {
            return Arrays.copyOfRange(raw, 1, raw.length);
        }
        if (raw.length < COORDINATE_BYTES) {
            byte[] padded = new byte[COORDINATE_BYTES];
            System.arraycopy(raw, 0, padded, COORDINATE_BYTES - raw.length, raw.length);
            return padded;
        }
        throw new IllegalArgumentException("EC P-256 coordinate exceeds 32 bytes.");
    }

    private static ECParameterSpec resolveP256Spec() {
        try {
            AlgorithmParameters params = AlgorithmParameters.getInstance(JCA_KEY_ALGORITHM);
            params.init(new ECGenParameterSpec(CURVE_NAME));
            return params.getParameterSpec(ECParameterSpec.class);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("secp256r1 ECParameterSpec unavailable in JVM", e);
        }
    }
}
