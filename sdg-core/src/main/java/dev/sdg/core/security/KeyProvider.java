package dev.sdg.core.security;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Cryptographic Key Management Service Provider Interface (SPI) for asymmetric attestation signing,
 * public key publication (JWKS), key rotation, and future KMS-backed data encryption key wrapping.
 *
 * <p>Private signing key material never leaves the {@code KeyProvider} boundary: callers pass
 * canonical bytes to {@link #sign(String, byte[])} and receive a raw signature, while verifiers
 * and external auditors validate signatures against published {@link PublicJwk} entries.</p>
 */
public interface KeyProvider {

    String STATUS_ACTIVE = "active";
    String STATUS_VERIFY_ONLY = "verify-only";

    /**
     * Public JSON Web Key (RFC 7517 / RFC 8037) representation exported via {@code /.well-known/jwks.json}.
     *
     * @param kty    Key type (e.g. {@code "OKP"} for Ed25519, {@code "EC"} for P-256)
     * @param crv    Curve name (e.g. {@code "Ed25519"})
     * @param kid    Deterministic key identifier (RFC 7638 JWK SHA-256 thumbprint)
     * @param use    Public key use ({@code "sig"})
     * @param alg    JWA signing algorithm ({@code "EdDSA"})
     * @param x      Base64URL-encoded public key coordinate / raw Ed25519 public key
     * @param y      Base64URL-encoded Y coordinate for EC keys; {@code null} for OKP keys
     * @param status Key lifecycle state: {@code "active"} or {@code "verify-only"}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PublicJwk(
            String kty,
            String crv,
            String kid,
            String use,
            String alg,
            String x,
            String y,
            String status
    ) {
        public PublicJwk withStatus(String newStatus) {
            return new PublicJwk(kty, crv, kid, use, alg, x, y, newStatus);
        }
    }

    /**
     * Metadata descriptor for the currently active signing key in a given scope.
     */
    record SigningKey(
            String kid,
            String alg,
            PublicJwk publicJwk
    ) {}

    /**
     * Envelope-encryption Data Encryption Key (DEK) issued by a KMS-backed provider.
     */
    record WrappedDek(
            String kid,
            String algorithm,
            byte[] encryptedDek,
            byte[] plaintextDek
    ) {
        public WrappedDek {
            encryptedDek = encryptedDek == null ? new byte[0] : encryptedDek.clone();
            plaintextDek = plaintextDek == null ? new byte[0] : plaintextDek.clone();
        }
    }

    /**
     * Returns the currently active signing key metadata for {@code scope}.
     */
    SigningKey activeSigningKey(String scope);

    /**
     * Returns all public keys authorized for signature verification (active key plus retained
     * {@code "verify-only"} rotated keys).
     */
    List<PublicJwk> verificationKeys();

    /**
     * Signs {@code canonicalBytes} inside the provider using the active key identified by {@code kid}.
     * Private key bytes never cross the SPI boundary.
     */
    byte[] sign(String kid, byte[] canonicalBytes);

    /**
     * Verifies {@code signature} over {@code canonicalBytes} using the public key identified by
     * {@code kid} (supports both {@code "active"} and {@code "verify-only"} keys).
     */
    boolean verify(String kid, byte[] canonicalBytes, byte[] signature);

    /**
     * Issues a KMS-wrapped Data Encryption Key (DEK) for envelope encryption.
     * Local in-memory providers do not implement KMS DEK wrapping and throw
     * {@link UnsupportedOperationException}; Vault Transit / AWS KMS providers override this.
     */
    default WrappedDek issueDataKey(String scope, byte[] aad) {
        throw new UnsupportedOperationException(
                "Data key wrapping requires a KMS-backed KeyProvider (e.g., Vault Transit or AWS KMS).");
    }

    /**
     * Unwraps a previously issued Data Encryption Key (DEK) using the provider key identified by
     * {@code kid} and matching {@code aad}.
     */
    default byte[] unwrapDataKey(String kid, byte[] encryptedDek, byte[] aad) {
        throw new UnsupportedOperationException("Key provider does not support unwrapDataKey");
    }
}
