package dev.sdg.server.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;
import java.time.Instant;

/**
 * Portable JDBC lease-lock backed by {@code sdg_dist_locks}. Works identically on PostgreSQL,
 * MySQL, SQL Server, DB2, Oracle, and H2 without pinning pooled connections.
 */
public class JdbcDistributedLockStore implements DistributedLockStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcDistributedLockStore.class);
    private final JdbcClient jdbc;

    public JdbcDistributedLockStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean tryAcquire(String lockKey, String ownerId, Duration ttl) {
        String key = truncate(lockKey, 128);
        String owner = truncate(ownerId, 128);
        long now = Instant.now().toEpochMilli();
        long expires = now + Math.max(1_000L, ttl.toMillis());
        try {
            jdbc.sql("DELETE FROM sdg_dist_locks WHERE lock_key = :key AND expires_at <= :now")
                    .param("key", key)
                    .param("now", now)
                    .update();
            jdbc.sql("""
                    INSERT INTO sdg_dist_locks (lock_key, owner_id, expires_at)
                    VALUES (:key, :owner, :expiresAt)
                    """)
                    .param("key", key)
                    .param("owner", owner)
                    .param("expiresAt", expires)
                    .update();
            return true;
        } catch (DataIntegrityViolationException alreadyHeld) {
            return false;
        } catch (Exception e) {
            log.warn("Could not acquire distributed lock {}: {}", key, e.getMessage());
            return false;
        }
    }

    @Override
    public void release(String lockKey, String ownerId) {
        try {
            jdbc.sql("DELETE FROM sdg_dist_locks WHERE lock_key = :key AND owner_id = :owner")
                    .param("key", truncate(lockKey, 128))
                    .param("owner", truncate(ownerId, 128))
                    .update();
        } catch (Exception e) {
            log.warn("Could not release distributed lock {}: {}", lockKey, e.getMessage());
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) : s;
    }
}
