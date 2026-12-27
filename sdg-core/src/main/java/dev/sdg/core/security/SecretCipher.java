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
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Authenticated AES-256-GCM envelope cipher for encrypting sensitive platform secrets
 * at rest in metadata stores with zero-downtime multi-key rotation.
 *
 * <p>Versioned ciphertext format: {@code enc:v2:<kid>:<base64(12-byte-iv || ciphertext || 16-byte-gcm-tag)>}.
 * Legacy {@code enc:v1:<base64(...)>} ciphertexts remain transparently decryptable alongside
 * retired keyring entries.</p>
 */
public final class SecretCipher {

    public static final String PREFIX_V1 = "enc:v1:";
    public static final String PREFIX_V2 = "enc:v2:";
    public static final String DEFAULT_KEY_ID = "local-aes256-v1";
    public static final String ENV_SECRET_KEYRING = "SDG_SECRET_KEYRING";

    private static final Pattern VALID_KEY_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final int AES_256_BYTES = 32;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final SecureRandom RNG = new SecureRandom();
    private static final SecretCipher NOOP = new SecretCipher(null, null, Map.of());

    private final SecretKey key;
    private final String keyId;
    private final Map<String, SecretKey> keysByKid;

    private SecretCipher(SecretKey key, String keyId, Map<String, SecretKey> keysByKid) {
        this.key = key;
        this.keyId = keyId;
        this.keysByKid = keysByKid;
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
        byte[] rawKey = parseSingleKeyMaterial(keyMaterial, true);
        SecretKey active = new SecretKeySpec(rawKey, "AES");
        return new SecretCipher(active, normalizedKeyId, Map.of(normalizedKeyId, active));
    }

    /**
     * Builds a multi-key rotating {@link SecretCipher}. Encryption always uses {@code activeKid};
     * decryption resolves any key present in {@code keysByKid} (active or retired).
     */
    public static SecretCipher fromKeyring(String activeKid, Map<String, byte[]> keysByKid) {
        if (activeKid == null || activeKid.isBlank()) {
            throw new IllegalArgumentException("activeKid must not be blank.");
        }
        if (keysByKid == null || keysByKid.isEmpty()) {
            throw new IllegalArgumentException("keysByKid must not be empty.");
        }
        String normalizedActive = requireValidKeyId(activeKid.trim());
        LinkedHashMap<String, SecretKey> map = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> entry : keysByKid.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()) {
                throw new IllegalArgumentException("Keyring keyId must not be blank.");
            }
            String kid = requireValidKeyId(entry.getKey().trim());
            byte[] raw = entry.getValue();
            if (raw == null || raw.length != AES_256_BYTES) {
                throw new IllegalArgumentException(
                        "Keyring entry '" + kid + "' must be exactly 32 bytes (256 bits).");
            }
            map.put(kid, new SecretKeySpec(raw.clone(), "AES"));
        }
        SecretKey activeKey = map.get(normalizedActive);
        if (activeKey == null) {
            throw new IllegalArgumentException("Active keyId '" + normalizedActive + "' is not present in keyring.");
        }
        return new SecretCipher(activeKey, normalizedActive, Collections.unmodifiableMap(map));
    }

    /**
     * Parses a {@code SDG_SECRET_KEYRING} specification ({@code kid1=base64:...,kid2=hex:...} or
     * comma-separated {@code kid=<base64>} entries), using the first entry as active key.
     */
    public static SecretCipher fromKeyringSpec(String keyringSpec) {
        return fromKeyringSpec(null, keyringSpec);
    }

    /**
     * Parses a {@code SDG_SECRET_KEYRING} specification using {@code explicitActiveKid} if non-blank,
     * or the first entry's keyId otherwise. Returns {@link #noop()} if {@code keyringSpec} is blank.
     */
    public static SecretCipher fromKeyringSpec(String explicitActiveKid, String keyringSpec) {
        if (keyringSpec == null || keyringSpec.isBlank()) {
            return NOOP;
        }
        String[] entries = keyringSpec.split("[,;]");
        LinkedHashMap<String, byte[]> parsed = new LinkedHashMap<>();
        String firstKid = null;
        for (String rawEntry : entries) {
            String trimmed = rawEntry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq <= 0 || eq >= trimmed.length() - 1) {
                throw new IllegalArgumentException(
                        "Malformed SDG_SECRET_KEYRING entry (expected kid=keyMaterial).");
            }
            String kid = requireValidKeyId(trimmed.substring(0, eq).trim());
            String material = trimmed.substring(eq + 1).trim();
            byte[] rawKey = parseKeyringEntryMaterial(kid, material);
            if (parsed.containsKey(kid)) {
                throw new IllegalArgumentException("Duplicate keyId '" + kid + "' in SDG_SECRET_KEYRING.");
            }
            parsed.put(kid, rawKey);
            if (firstKid == null) {
                firstKid = kid;
            }
        }
        if (parsed.isEmpty()) {
            return NOOP;
        }
        String active = (explicitActiveKid != null && !explicitActiveKid.isBlank())
                ? explicitActiveKid.trim() : firstKid;
        return fromKeyring(active, parsed);
    }

    /**
     * Resolves encryption configuration preferring {@code SDG_SECRET_KEYRING} when present,
     * falling back to single {@code keyMaterial}.
     */
    public static SecretCipher fromConfigOrEnv(String keyMaterial, String keyringSpec) {
        if (keyringSpec != null && !keyringSpec.isBlank()) {
            return fromKeyringSpec(keyringSpec);
        }
        String envKeyring = System.getenv(ENV_SECRET_KEYRING);
        if (envKeyring != null && !envKeyring.isBlank()) {
            return fromKeyringSpec(envKeyring);
        }
        return fromKeyMaterial(keyMaterial);
    }

    public boolean isEnabled() {
        return key != null;
    }

    /** Returns the active envelope key ID, or {@code null} for {@link #noop()}. */
    public String keyId() {
        return keyId;
    }

    /** Returns all key IDs available for decryption (active + retired). */
    public Set<String> keyIds() {
        return keysByKid.keySet();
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
     * Decrypts a {@code enc:v2:<kid>:<b64>} or legacy {@code enc:v1:<b64>} value across active
     * and retired keyring entries; returns non-prefixed legacy plaintext values untouched.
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
            byte[] combined = decodeAndValidatePayload(payloadB64);
            SecretKey targetKey = keysByKid.get(envelopeKid);
            if (targetKey == null) {
                throw new IllegalStateException(
                        "Failed to decrypt secret value (unknown key id '" + envelopeKid + "').");
            }
            return decryptCombined(targetKey, combined, "v2:" + envelopeKid + ":", aad);
        }
        return decryptLegacyV1(stored.substring(PREFIX_V1.length()), aad);
    }

    private String decryptLegacyV1(String payloadB64, String aad) {
        byte[] combined = decodeAndValidatePayload(payloadB64);
        try {
            return decryptCombined(key, combined, null, aad);
        } catch (IllegalStateException primaryErr) {
            for (Map.Entry<String, SecretKey> entry : keysByKid.entrySet()) {
                if (entry.getKey().equals(keyId)) {
                    continue;
                }
                try {
                    return decryptCombined(entry.getValue(), combined, null, aad);
                } catch (IllegalStateException ignored) {
                    // Try next retired key in ring
                }
            }
            throw primaryErr;
        }
    }

    private static byte[] decodeAndValidatePayload(String payloadB64) {
        byte[] combined;
        try {
            combined = Base64.getDecoder().decode(payloadB64);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Malformed encrypted secret payload.", e);
        }
        if (combined.length <= GCM_IV_BYTES + 16) {
            throw new IllegalStateException("Malformed encrypted secret payload.");
        }
        return combined;
    }

    private static String decryptCombined(SecretKey decryptKey, byte[] combined, String headerAad, String callerAad) {
        byte[] iv = new byte[GCM_IV_BYTES];
        System.arraycopy(combined, 0, iv, 0, GCM_IV_BYTES);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, decryptKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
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

    private static byte[] parseSingleKeyMaterial(String keyMaterial, boolean allowPassphrase) {
        String trimmed = keyMaterial.trim();
        if (trimmed.startsWith("base64:")) {
            byte[] rawKey = Base64.getDecoder().decode(trimmed.substring("base64:".length()).trim());
            if (rawKey.length != AES_256_BYTES) {
                throw new IllegalArgumentException(
                        "SDG_ENCRYPTION_KEY with base64: prefix must decode to exactly 32 bytes (256 bits).");
            }
            return rawKey;
        }
        if (trimmed.startsWith("hex:")) {
            byte[] rawKey = HexFormat.of().parseHex(trimmed.substring("hex:".length()).trim());
            if (rawKey.length != AES_256_BYTES) {
                throw new IllegalArgumentException(
                        "Encryption key with hex: prefix must decode to exactly 32 bytes (256 bits).");
            }
            return rawKey;
        }
        if (!allowPassphrase) {
            byte[] rawKey = Base64.getDecoder().decode(trimmed);
            if (rawKey.length != AES_256_BYTES) {
                throw new IllegalArgumentException("Keyring entry must decode to exactly 32 bytes (256 bits).");
            }
            return rawKey;
        }
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update("sdg-envelope-aes256-gcm-v1::".getBytes(StandardCharsets.UTF_8));
            return sha.digest(trimmed.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable in JVM", e);
        }
    }

    private static byte[] parseKeyringEntryMaterial(String kid, String material) {
        try {
            if (material.startsWith("passphrase:")) {
                return parseSingleKeyMaterial(material.substring("passphrase:".length()), true);
            }
            return parseSingleKeyMaterial(material, false);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid key material for keyring entry '" + kid + "'.", e);
        }
    }

    private static String normalizeKeyId(String keyId) {
        if (keyId == null || keyId.isBlank()) {
            return DEFAULT_KEY_ID;
        }
        return requireValidKeyId(keyId.trim());
    }

    private static String requireValidKeyId(String trimmed) {
        if (!VALID_KEY_ID.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "SecretCipher keyId must match [A-Za-z0-9._-]{1,64}: " + trimmed);
        }
        return trimmed;
    }
}
