package dev.sdg.server.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.*;

/**
 * Append-only JDBC implementation of {@link AuditStore} backed by {@code sdg_audit_log}.
 * Exposes no update or delete operations by design for compliance auditability.
 */
public class JdbcAuditStore implements AuditStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcAuditStore.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

    public JdbcAuditStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void record(
            String actorId,
            String actorEmail,
            String action,
            String projectName,
            String targetEnv,
            Map<String, Object> metadata
    ) {
        try {
            String metaJson = (metadata == null || metadata.isEmpty()) ? null : json.writeValueAsString(metadata);
            jdbc.sql("""
                    INSERT INTO sdg_audit_log
                      (event_id, occurred_at, actor_id, actor_email, action, project_name, target_env, metadata_json)
                    VALUES
                      (:eventId, :occurredAt, :actorId, :actorEmail, :action, :projectName, :targetEnv, :metadataJson)
                    """)
                    .param("eventId", UUID.randomUUID().toString())
                    .param("occurredAt", Instant.now().toEpochMilli())
                    .param("actorId", truncate(actorId, 128))
                    .param("actorEmail", truncate(actorEmail, 255))
                    .param("action", truncate(action, 64))
                    .param("projectName", truncate(projectName, 128))
                    .param("targetEnv", truncate(targetEnv, 32))
                    .param("metadataJson", metaJson)
                    .update();
        } catch (Exception e) {
            log.warn("Could not write audit log entry {}: {}", action, e.getMessage());
        }
    }

    @Override
    public List<AuditEvent> listRecent(String projectName, int limit) {
        int cap = Math.max(1, Math.min(limit, 500));
        if (projectName != null && !projectName.isBlank()) {
            return jdbc.sql("""
                    SELECT event_id, occurred_at, actor_id, actor_email, action, project_name, target_env, metadata_json
                    FROM sdg_audit_log
                    WHERE project_name = :projectName
                    ORDER BY occurred_at DESC
                    """)
                    .param("projectName", projectName)
                    .query((rs, _) -> mapRow(rs))
                    .list()
                    .stream().limit(cap).toList();
        }
        return jdbc.sql("""
                SELECT event_id, occurred_at, actor_id, actor_email, action, project_name, target_env, metadata_json
                FROM sdg_audit_log
                ORDER BY occurred_at DESC
                """)
                .query((rs, _) -> mapRow(rs))
                .list()
                .stream().limit(cap).toList();
    }

    private AuditEvent mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        String metaStr = rs.getString("metadata_json");
        Map<String, Object> meta = Map.of();
        if (metaStr != null && !metaStr.isBlank()) {
            try {
                meta = json.readValue(metaStr, MAP_TYPE);
            } catch (Exception ignored) {}
        }
        return new AuditEvent(
                rs.getString("event_id"),
                Instant.ofEpochMilli(rs.getLong("occurred_at")),
                rs.getString("actor_id"),
                rs.getString("actor_email"),
                rs.getString("action"),
                rs.getString("project_name"),
                rs.getString("target_env"),
                meta
        );
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
