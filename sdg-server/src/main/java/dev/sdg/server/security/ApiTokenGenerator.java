package dev.sdg.server.security;

import dev.sdg.server.storage.ContentHashing;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Cryptographic generator and constant-time verifier for Scoped API Tokens ({@code sdg_pat_...}).
 * Tokens are generated using a 256-bit CSPRNG secret and stored exclusively as SHA-256 digests.
 */
public final class ApiTokenGenerator {

    public static final String PREFIX = "sdg_pat_";
    private static final SecureRandom CSPRNG = new SecureRandom();

    private ApiTokenGenerator() {}

    public static String generatePlaintextToken() {
        byte[] bytes = new byte[32];
        CSPRNG.nextBytes(bytes);
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String hashToken(String rawToken) {
        return ContentHashing.sha256Hex(rawToken);
    }

    public static boolean constantTimeHashEquals(String expectedHex, String actualHex) {
        if (expectedHex == null || actualHex == null) return false;
        return MessageDigest.isEqual(
                expectedHex.getBytes(StandardCharsets.UTF_8),
                actualHex.getBytes(StandardCharsets.UTF_8)
        );
    }
}
