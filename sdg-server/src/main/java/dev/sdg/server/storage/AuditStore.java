package dev.sdg.server.storage;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Append-only compliance audit store for SDG Studio actions (project saves, restores, deletes,
 * generation runs, Copy &amp; Mask migrations, and RBAC changes).
 */
public interface AuditStore {

    record AuditEvent(
            String eventId,
            Instant occurredAt,
            String actorId,
            String actorEmail,
            String action,
            String projectName,
            String targetEnv,
            Map<String, Object> metadata
    ) {}

    void record(
            String actorId,
            String actorEmail,
            String action,
            String projectName,
            String targetEnv,
            Map<String, Object> metadata
    );

    default void record(String action, String projectName, Map<String, Object> metadata) {
        record("local-user", "local@sdg.studio", action, projectName, null, metadata);
    }

    List<AuditEvent> listRecent(String projectName, int limit);
}
