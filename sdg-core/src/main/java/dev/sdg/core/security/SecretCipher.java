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
import java.util.regex.Pattern;

/**
 * Authenticated AES-256-GCM envelope cipher for encrypting sensitive platform secrets
 * (such as outbound webhook HMAC signing secrets) at rest in metadata stores.
 *
 * <p>Versioned ciphertext format: {@code enc:v2:<kid>:<base64(12-byte-iv || ciphertext || 16-byte-gcm-tag)>}.
 * Legacy {@code enc:v1:<base64(...)>} ciphertexts remain 100% transparently decryptable alongside
 * unencrypted legacy plaintext rows, enabling zero-downtime key rollout and rotation.</p>
 */
public final class SecretCipher {

    public static final String PREFIX_V1 = "enc:v1:";
    public static final String PREFIX_V2 = "enc:v2:";
    public static final String DEFAULT_KEY_ID = "local-aes256-v1";

    private static final Pattern VALID_KEY_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final SecureRandom RNG = new SecureRandom();
    private static final SecretCipher NOOP = new SecretCipher(null, null);

    private final SecretKey key;
    private final String keyId;

    private SecretCipher(SecretKey key, String keyId) {
        this.key = key;
        this.keyId = keyId;
    }

    /** Returns a pass-through cipher (no encryption at rest configured). */
    public static SecretCipher noop() {
        return NOOP;
    }

    /**
     * Derives a 256-bit AES key from {@code keyMaterial} using {@link #DEFAULT_KEY_ID}.
     * Accepts either a 32-byte Base64 key prefixed with {@code base64:} or an arbitrary
     * high-entropy passphrase hashed with SHA-256. Returns {@link #noop()} if blank.
     */
    public static SecretCipher fromKeyMaterial(String keyMaterial) {
        return fromKeyMaterial(keyMaterial, DEFAULT_KEY_ID);
    }

    /**
     * Derives a 256-bit AES key from {@code keyMaterial} tagged with the specified envelope {@code keyId}.
     * Returns {@link #noop()} if {@code keyMaterial} is null or blank.
     */
    public static SecretCipher fromKeyMaterial(String keyMaterial, String keyId) {
        if (keyMaterial == null || keyMaterial.isBlank()) {
            return NOOP;
        }
        String normalizedKeyId = normalizeKeyId(keyId);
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
        return new SecretCipher(new SecretKeySpec(rawKey, "AES"), normalizedKeyId);
    }

    public boolean isEnabled() {
        return key != null;
    }

    /** Returns the active envelope key ID, or {@code null} for {@link #noop()}. */
    public String keyId() {
        return keyId;
    }

    public static boolean isEncrypted(String value) {
        return value != null && (value.startsWith(PREFIX_V2) || value.startsWith(PREFIX_V1));
    }

    /**
     * Extracts the envelope {@code kid} from a {@code enc:v2:<kid>:<b64>} ciphertext, or returns
     * {@code null} for legacy {@code enc:v1:...} or plaintext values.
     */
    public static String extractKeyId(String stored) {
        if (stored == null || !stored.startsWith(PREFIX_V2)) {
            return null;
        }
        String rest = stored.substring(PREFIX_V2.length());
        int colon = rest.indexOf(':');
        return colon > 0 ? rest.substring(0, colon) : null;
    }

    /**
     * Encrypts {@code plaintext} into the versioned {@code enc:v2:<kid>:<b64>} envelope using a
     * fresh random 96-bit IV and AAD binding both the envelope header and caller-supplied {@code aad}.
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
            cipher.updateAAD(("v2:" + keyId + ":").getBytes(StandardCharsets.UTF_8));
            if (aad != null && !aad.isEmpty()) {
                cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            }
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return PREFIX_V2 + keyId + ":" + Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to encrypt secret value", e);
        }
    }

    /**
     * Decrypts a {@code enc:v2:<kid>:<b64>} or legacy {@code enc:v1:<b64>} value; returns
     * non-prefixed legacy plaintext values untouched.
     */
    public String decrypt(String stored, String aad) {
        if (stored == null || !isEncrypted(stored)) {
            return stored;
        }
        if (key == null) {
            String prefix = stored.startsWith(PREFIX_V2) ? PREFIX_V2 : PREFIX_V1;
            throw new IllegalStateException(
                    "Stored secret is encrypted (" + prefix + ") but SDG_ENCRYPTION_KEY is not configured.");
        }

        if (stored.startsWith(PREFIX_V2)) {
            String rest = stored.substring(PREFIX_V2.length());
            int colon = rest.indexOf(':');
            if (colon <= 0 || colon >= rest.length() - 1) {
                throw new IllegalStateException("Malformed encrypted secret payload.");
            }
            String envelopeKid = rest.substring(0, colon);
            String payloadB64 = rest.substring(colon + 1);
            return decryptPayload(payloadB64, "v2:" + envelopeKid + ":", aad);
        }
        return decryptPayload(stored.substring(PREFIX_V1.length()), null, aad);
    }

    private String decryptPayload(String payloadB64, String headerAad, String callerAad) {
        byte[] combined;
        try {
            combined = Base64.getDecoder().decode(payloadB64);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Malformed encrypted secret payload.", e);
        }
        if (combined.length <= GCM_IV_BYTES + 16) {
            throw new IllegalStateException("Malformed encrypted secret payload.");
        }
        byte[] iv = new byte[GCM_IV_BYTES];
        System.arraycopy(combined, 0, iv, 0, GCM_IV_BYTES);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (headerAad != null) {
                cipher.updateAAD(headerAad.getBytes(StandardCharsets.UTF_8));
            }
            if (callerAad != null && !callerAad.isEmpty()) {
                cipher.updateAAD(callerAad.getBytes(StandardCharsets.UTF_8));
            }
            byte[] plain = cipher.doFinal(combined, GCM_IV_BYTES, combined.length - GCM_IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(
                    "Failed to decrypt secret value (wrong SDG_ENCRYPTION_KEY or tampered AAD).", e);
        }
    }

    private static String normalizeKeyId(String keyId) {
        if (keyId == null || keyId.isBlank()) {
            return DEFAULT_KEY_ID;
        }
        String trimmed = keyId.trim();
        if (!VALID_KEY_ID.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "SecretCipher keyId must match [A-Za-z0-9._-]{1,64}: " + trimmed);
        }
        return trimmed;
    }
}
