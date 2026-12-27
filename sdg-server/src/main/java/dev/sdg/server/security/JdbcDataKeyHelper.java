package dev.sdg.server.security;

import dev.sdg.core.security.KeyProvider;
import dev.sdg.core.security.SecretCipher;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Wraps and unwraps 256-bit Data Encryption Keys (DEKs) via {@link SecretCipher} for
 * {@link JdbcKeyProvider}, failing closed whenever encryption-at-rest is not configured.
 */
final class JdbcDataKeyHelper {

    private static final int DEK_BYTES = 32;
    private static final SecureRandom RNG = new SecureRandom();

    private JdbcDataKeyHelper() {}

    static KeyProvider.WrappedDek issueDataKey(SecretCipher secretCipher, String scope, byte[] aad) {
        if (secretCipher == null || !secretCipher.isEnabled()) {
            throw new IllegalStateException(
                    "JdbcKeyProvider.issueDataKey requires SDG_ENCRYPTION_KEY / SDG_SECRET_KEYRING (SecretCipher disabled).");
        }
        byte[] plaintextDek = new byte[DEK_BYTES];
        RNG.nextBytes(plaintextDek);
        String dekB64 = Base64.getEncoder().encodeToString(plaintextDek);
        String wrapped = secretCipher.encrypt(dekB64, buildAad(aad));
        return new KeyProvider.WrappedDek(
                secretCipher.keyId(),
                "AES-256-GCM",
                wrapped.getBytes(StandardCharsets.UTF_8),
                plaintextDek
        );
    }

    static byte[] unwrapDataKey(SecretCipher secretCipher, String kid, byte[] encryptedDek, byte[] aad) {
        if (secretCipher == null || !secretCipher.isEnabled()) {
            throw new IllegalStateException(
                    "JdbcKeyProvider.unwrapDataKey requires SDG_ENCRYPTION_KEY / SDG_SECRET_KEYRING (SecretCipher disabled).");
        }
        if (encryptedDek == null || encryptedDek.length == 0) {
            throw new IllegalArgumentException("encryptedDek must not be null or empty.");
        }
        String wrapped = new String(encryptedDek, StandardCharsets.UTF_8);
        if (!SecretCipher.isEncrypted(wrapped)) {
            throw new IllegalArgumentException("Malformed wrapped DEK envelope.");
        }
        String envelopeKid = SecretCipher.extractKeyId(wrapped);
        if (kid != null && !kid.isBlank() && envelopeKid != null && !kid.equals(envelopeKid)) {
            throw new IllegalArgumentException(
                    "Wrapped DEK keyId mismatch: expected '" + kid + "', got '" + envelopeKid + "'.");
        }
        String dekB64 = secretCipher.decrypt(wrapped, buildAad(aad));
        byte[] dek = Base64.getDecoder().decode(dekB64);
        if (dek.length != DEK_BYTES) {
            throw new IllegalStateException("Unwrapped DEK has unexpected length: " + dek.length);
        }
        return dek;
    }

    private static String buildAad(byte[] aad) {
        if (aad == null || aad.length == 0) {
            return "jdbc-dek";
        }
        return "jdbc-dek:" + Base64.getEncoder().encodeToString(aad);
    }
}
