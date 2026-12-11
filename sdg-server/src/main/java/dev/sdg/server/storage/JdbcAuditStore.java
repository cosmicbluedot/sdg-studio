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
 * Exposes no update or delete operations by design for compliance auditability, and uses
 * native SQL pagination ({@code LIMIT/OFFSET} or ANSI {@code OFFSET/FETCH}) for enterprise scale.
 */
public class JdbcAuditStore implements AuditStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcAuditStore.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final boolean useAnsiFetch;
    private final JsonMapper json = JsonMapper.builder().build();

    public JdbcAuditStore(JdbcClient jdbc) {
        this(jdbc, false);
    }

    public JdbcAuditStore(JdbcClient jdbc, boolean useAnsiFetch) {
        this.jdbc = jdbc;
        this.useAnsiFetch = useAnsiFetch;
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
        String pageSql = PageResponse.sqlLimitOffsetClause(useAnsiFetch);
        if (projectName != null && !projectName.isBlank()) {
            return jdbc.sql("""
                    SELECT event_id, occurred_at, actor_id, actor_email, action, project_name, target_env, metadata_json
                    FROM sdg_audit_log
                    WHERE project_name = :projectName
                    ORDER BY occurred_at DESC
                    """ + pageSql)
                    .param("projectName", projectName)
                    .param("limit", cap)
                    .param("offset", 0)
                    .query((rs, _) -> mapRow(rs))
                    .list();
        }
        return jdbc.sql("""
                SELECT event_id, occurred_at, actor_id, actor_email, action, project_name, target_env, metadata_json
                FROM sdg_audit_log
                ORDER BY occurred_at DESC
                """ + pageSql)
                .param("limit", cap)
                .param("offset", 0)
                .query((rs, _) -> mapRow(rs))
                .list();
    }

    @Override
    public PageResponse<AuditEvent> searchPage(
            Set<String> allowedProjectsOrNullForAll,
            String query,
            String category,
            int page,
            int size
    ) {
        if (allowedProjectsOrNullForAll != null && allowedProjectsOrNullForAll.isEmpty()) {
            return PageResponse.of(List.of(), 0, size, 0);
        }
        int safeSize = Math.max(1, Math.min(size, 100));
        int safePage = Math.max(0, page);

        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        Map<String, Object> params = new LinkedHashMap<>();

        if (allowedProjectsOrNullForAll != null) {
            List<String> placeholders = new ArrayList<>();
            int i = 0;
            for (String p : allowedProjectsOrNullForAll) {
                String k = "p" + (i++);
                placeholders.add(":" + k);
                params.put(k, p);
            }
            where.append(" AND project_name IN (").append(String.join(", ", placeholders)).append(')');
        }

        if (query != null && !query.isBlank()) {
            where.append(" AND (LOWER(action) LIKE :q OR LOWER(COALESCE(project_name, '')) LIKE :q"
                    + " OR LOWER(COALESCE(actor_email, '')) LIKE :q OR LOWER(COALESCE(actor_id, '')) LIKE :q)");
            params.put("q", "%" + query.trim().toLowerCase(Locale.ROOT) + "%");
        }

        String cat = category == null ? "ALL" : category.trim().toUpperCase(Locale.ROOT);
        switch (cat) {
            case "SECURITY" -> where.append(" AND (UPPER(action) LIKE '%DENIED%' OR UPPER(action) LIKE '%VIOLATION%' OR UPPER(action) LIKE '%TOKEN%')") ;
            case "RBAC" -> where.append(" AND (UPPER(action) LIKE '%MEMBER%' OR UPPER(action) LIKE '%TEAM%' OR UPPER(action) LIKE '%APP_ADMIN%')") ;
            case "PROJECT" -> where.append(" AND (UPPER(action) LIKE 'PROJECT_%' OR UPPER(action) LIKE '%RUN%' OR UPPER(action) LIKE '%MASK%')") ;
            default -> {}
        }

        JdbcClient.StatementSpec countSpec = jdbc.sql("SELECT COUNT(*) FROM sdg_audit_log" + where);
        for (var e : params.entrySet()) countSpec = countSpec.param(e.getKey(), e.getValue());
        Long totalObj = countSpec.query(Long.class).single();
        long total = totalObj != null ? totalObj : 0L;
        if (total == 0) {
            return PageResponse.of(List.of(), 0, safeSize, 0);
        }

        int totalPages = (int) Math.ceil((double) total / safeSize);
        int clampedPage = Math.min(safePage, Math.max(0, totalPages - 1));
        int offset = clampedPage * safeSize;

        String dataSql = "SELECT event_id, occurred_at, actor_id, actor_email, action, project_name, target_env, metadata_json"
                + " FROM sdg_audit_log" + where + " ORDER BY occurred_at DESC"
                + PageResponse.sqlLimitOffsetClause(useAnsiFetch);

        JdbcClient.StatementSpec dataSpec = jdbc.sql(dataSql);
        for (var e : params.entrySet()) dataSpec = dataSpec.param(e.getKey(), e.getValue());
        dataSpec = dataSpec.param("limit", safeSize).param("offset", offset);

        List<AuditEvent> rows = dataSpec.query((rs, _) -> mapRow(rs)).list();
        return PageResponse.of(rows, clampedPage, safeSize, total);
    }

    @Override
    public long countEvents(Set<String> allowedProjectsOrNullForAll) {
        if (allowedProjectsOrNullForAll == null) {
            Long cnt = jdbc.sql("SELECT COUNT(*) FROM sdg_audit_log").query(Long.class).single();
            return cnt != null ? cnt : 0L;
        }
        if (allowedProjectsOrNullForAll.isEmpty()) return 0L;
        List<String> placeholders = new ArrayList<>();
        Map<String, Object> params = new LinkedHashMap<>();
        int i = 0;
        for (String p : allowedProjectsOrNullForAll) {
            String k = "p" + (i++);
            placeholders.add(":" + k);
            params.put(k, p);
        }
        JdbcClient.StatementSpec spec = jdbc.sql(
                "SELECT COUNT(*) FROM sdg_audit_log WHERE project_name IN (" + String.join(", ", placeholders) + ")");
        for (var e : params.entrySet()) spec = spec.param(e.getKey(), e.getValue());
        Long cnt = spec.query(Long.class).single();
        return cnt != null ? cnt : 0L;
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
