package dev.sdg.core.security;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Authenticated AES-256-GCM envelope cipher for encrypting sensitive platform secrets
 * (such as outbound webhook HMAC signing secrets) at rest in metadata stores.
 *
 * <p>Ciphertext format: {@code enc:v1:<base64(12-byte-iv || ciphertext || 16-byte-gcm-tag)>}.</p>
 * <p>When no encryption key is configured ({@link #noop()}), values pass through unchanged and
 * already-plaintext legacy rows remain readable even after enabling encryption, enabling smooth
 * zero-downtime key rollout.</p>
 */
public final class SecretCipher {

    public static final String PREFIX_V1 = "enc:v1:";
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final SecureRandom RNG = new SecureRandom();
    private static final SecretCipher NOOP = new SecretCipher(null);

    private final SecretKey key;

    private SecretCipher(SecretKey key) {
        this.key = key;
    }

    /** Returns a pass-through cipher (no encryption at rest configured). */
    public static SecretCipher noop() {
        return NOOP;
    }

    /**
     * Derives a 256-bit AES key from {@code keyMaterial} (accepts either a 32-byte Base64 key
     * prefixed with {@code base64:} or an arbitrary high-entropy passphrase hashed with SHA-256).
     * Returns {@link #noop()} if {@code keyMaterial} is null or blank.
     */
    public static SecretCipher fromKeyMaterial(String keyMaterial) {
        if (keyMaterial == null || keyMaterial.isBlank()) {
            return NOOP;
        }
        String trimmed = keyMaterial.trim();
        byte[] rawKey;
        if (trimmed.startsWith("base64:")) {
            rawKey = Base64.getDecoder().decode(trimmed.substring("base64:".length()).trim());
            if (rawKey.length != 32) {
                throw new IllegalArgumentException(
                        "SDG_ENCRYPTION_KEY with base64: prefix must decode to exactly 32 bytes (256 bits).");
            }
        } else {
            try {
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                sha.update("sdg-envelope-aes256-gcm-v1::".getBytes(StandardCharsets.UTF_8));
                rawKey = sha.digest(trimmed.getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("SHA-256 unavailable in JVM", e);
            }
        }
        return new SecretCipher(new SecretKeySpec(rawKey, "AES"));
    }

    public boolean isEnabled() {
        return key != null;
    }

    public static boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX_V1);
    }

    /**
     * Encrypts {@code plaintext} with a fresh random 96-bit IV and optional associated data (AAD)
     * binding ciphertext to its record scope (e.g. {@code projectName + ":" + webhookId}).
     */
    public String encrypt(String plaintext, String aad) {
        if (plaintext == null || plaintext.isEmpty() || key == null) {
            return plaintext;
        }
        if (isEncrypted(plaintext)) {
            return plaintext;
        }
        byte[] iv = new byte[GCM_IV_BYTES];
        RNG.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null && !aad.isEmpty()) {
                cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            }
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return PREFIX_V1 + Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to encrypt secret value", e);
        }
    }

    /**
     * Decrypts a {@code enc:v1:...} value; returns non-prefixed legacy plaintext values untouched.
     */
    public String decrypt(String stored, String aad) {
        if (stored == null || !isEncrypted(stored)) {
            return stored;
        }
        if (key == null) {
            throw new IllegalStateException(
                    "Stored secret is encrypted (" + PREFIX_V1 + ") but SDG_ENCRYPTION_KEY is not configured.");
        }
        byte[] combined = Base64.getDecoder().decode(stored.substring(PREFIX_V1.length()));
        if (combined.length <= GCM_IV_BYTES + 16) {
            throw new IllegalStateException("Malformed encrypted secret payload.");
        }
        byte[] iv = new byte[GCM_IV_BYTES];
        System.arraycopy(combined, 0, iv, 0, GCM_IV_BYTES);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null && !aad.isEmpty()) {
                cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            }
            byte[] plain = cipher.doFinal(combined, GCM_IV_BYTES, combined.length - GCM_IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to decrypt secret value (wrong SDG_ENCRYPTION_KEY or tampered AAD).", e);
        }
    }
}
