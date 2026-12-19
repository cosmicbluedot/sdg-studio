package dev.sdg.server.storage;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Persistent storage contract for HTTP {@code Idempotency-Key} replay caches shared across
 * server restarts and horizontally scaled replicas.
 */
public interface IdempotencyStore {

    record StoredResponse(
            String scope,
            String key,
            String requestHash,
            int statusCode,
            String responseJson,
            Instant createdAt,
            Instant expiresAt
    ) {}

    Optional<StoredResponse> find(String scope, String key);

    void save(String scope, String key, String requestHash, int statusCode, String responseJson, Duration ttl);

    int purgeExpired(Instant now);

    static String normalizeKey(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        return trimmed.length() > 128 ? trimmed.substring(0, 128) : trimmed;
    }

    static String normalizeScope(String scope) {
        if (scope == null || scope.isBlank()) return "default";
        String trimmed = scope.trim();
        return trimmed.length() > 160 ? trimmed.substring(0, 160) : trimmed;
    }
}
