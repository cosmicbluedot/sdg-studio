package dev.sdg.server.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * JDBC implementation of {@link IdempotencyStore} backed by {@code sdg_idempotency_keys}.
 */
public class JdbcIdempotencyStore implements IdempotencyStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcIdempotencyStore.class);
    private final JdbcClient jdbc;

    public JdbcIdempotencyStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<StoredResponse> find(String scope, String key) {
        String s = IdempotencyStore.normalizeScope(scope);
        String k = IdempotencyStore.normalizeKey(key);
        if (k == null) return Optional.empty();
        long now = Instant.now().toEpochMilli();
        return jdbc.sql("""
                SELECT idem_scope, idem_key, request_hash, status_code, response_json, created_at, expires_at
                FROM sdg_idempotency_keys
                WHERE idem_scope = :scope AND idem_key = :key AND expires_at > :now
                """)
                .param("scope", s)
                .param("key", k)
                .param("now", now)
                .query((rs, _) -> new StoredResponse(
                        rs.getString("idem_scope"),
                        rs.getString("idem_key"),
                        rs.getString("request_hash"),
                        rs.getInt("status_code"),
                        rs.getString("response_json"),
                        Instant.ofEpochMilli(rs.getLong("created_at")),
                        Instant.ofEpochMilli(rs.getLong("expires_at"))
                ))
                .optional();
    }

    @Override
    public void save(String scope, String key, String requestHash, int statusCode, String responseJson, Duration ttl) {
        String s = IdempotencyStore.normalizeScope(scope);
        String k = IdempotencyStore.normalizeKey(key);
        if (k == null) return;
        long now = Instant.now().toEpochMilli();
        long expires = now + Math.max(1_000L, ttl.toMillis());
        try {
            jdbc.sql("DELETE FROM sdg_idempotency_keys WHERE idem_scope = :scope AND idem_key = :key AND expires_at <= :now")
                    .param("scope", s)
                    .param("key", k)
                    .param("now", now)
                    .update();
            jdbc.sql("""
                    INSERT INTO sdg_idempotency_keys
                      (idem_scope, idem_key, request_hash, status_code, response_json, created_at, expires_at)
                    VALUES
                      (:scope, :key, :hash, :status, :body, :createdAt, :expiresAt)
                    """)
                    .param("scope", s)
                    .param("key", k)
                    .param("hash", requestHash)
                    .param("status", statusCode)
                    .param("body", responseJson)
                    .param("createdAt", now)
                    .param("expiresAt", expires)
                    .update();
        } catch (DataIntegrityViolationException ignored) {
            // Concurrent winner already inserted this active key
        } catch (Exception e) {
            String safeScope = s == null ? "" : s.replace('\r', '_').replace('\n', '_');
            String safeKey = k == null ? "" : k.replace('\r', '_').replace('\n', '_');
            log.warn("Could not persist idempotency key {}/{}: {}", safeScope, safeKey, e.getMessage());
        }
    }

    @Override
    public int purgeExpired(Instant now) {
        return jdbc.sql("DELETE FROM sdg_idempotency_keys WHERE expires_at <= :now")
                .param("now", now.toEpochMilli())
                .update();
    }
}
