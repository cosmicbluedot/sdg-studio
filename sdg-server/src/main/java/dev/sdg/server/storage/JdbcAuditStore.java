package dev.sdg.server.storage;

import dev.sdg.core.security.KeyProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Fail-closed, hash-chained, append-only JDBC implementation of {@link AuditStore} backed by
 * {@code sdg_audit_log}. Computes contiguous {@code seq_no = MAX(seq_no) + 1} across replicas
 * via {@link DistributedLockStore} + unique constraint retry, chains SHA-256 hashes, assigns
 * OCSF v1.1 classes/severities, and signs periodic {@link KeyProvider} checkpoints.
 */
public class JdbcAuditStore implements AuditStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcAuditStore.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final String LOCK_KEY = "audit_chain_append";
    private static final Duration LOCK_TTL = Duration.ofSeconds(10);
    private static final int MAX_APPEND_RETRIES = 6;

    private final JdbcClient jdbc;
    private final TransactionTemplate txTemplate;
    private final DistributedLockStore lockStore;
    private final boolean useAnsiFetch;
    private final boolean failClosed;
    private final int checkpointInterval;
    private final ReentrantLock localLock = new ReentrantLock();
    private final JsonMapper json = JsonMapper.builder().build();
    private volatile KeyProvider keyProvider;

    public JdbcAuditStore(JdbcClient jdbc) {
        this(jdbc, false);
    }

    public JdbcAuditStore(JdbcClient jdbc, boolean useAnsiFetch) {
        this(jdbc, null, null, useAnsiFetch, true, 100);
    }

    public JdbcAuditStore(
            JdbcClient jdbc,
            TransactionTemplate txTemplate,
            DistributedLockStore lockStore,
            boolean useAnsiFetch,
            boolean failClosed,
            int checkpointInterval
    ) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
        this.txTemplate = txTemplate;
        this.lockStore = lockStore;
        this.useAnsiFetch = useAnsiFetch;
        this.failClosed = failClosed;
        this.checkpointInterval = Math.max(0, checkpointInterval);
    }

    @Override
    public void attachKeyProvider(KeyProvider keyProvider) {
        this.keyProvider = keyProvider;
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
        String eventId = UUID.randomUUID().toString();
        long occurredAtMs = Instant.now().toEpochMilli();
        String safeActorId = truncate(actorId, 128);
        String safeActorEmail = truncate(actorEmail, 255);
        String safeAction = truncate(action, 64);
        String safeProject = truncate(projectName, 128);
        String safeEnv = truncate(targetEnv, 32);
        String metaJson = (metadata == null || metadata.isEmpty()) ? null : json.writeValueAsString(metadata);
        int ocsfClassUid = AuditSiemFormatter.ocsfClassUid(safeAction);
        int severityId = AuditSiemFormatter.severityId(safeAction);

        String ownerId = "audit-" + UUID.randomUUID();
        boolean distLockHeld = false;
        localLock.lock();
        try {
            distLockHeld = acquireDistributedLock(ownerId);
            RuntimeException lastErr = null;
            for (int attempt = 0; attempt < MAX_APPEND_RETRIES; attempt++) {
                try {
                    if (txTemplate != null) {
                        txTemplate.executeWithoutResult(_ -> appendOnce(
                                eventId, occurredAtMs, safeActorId, safeActorEmail, safeAction,
                                safeProject, safeEnv, metaJson, ocsfClassUid, severityId));
                    } else {
                        appendOnce(
                                eventId, occurredAtMs, safeActorId, safeActorEmail, safeAction,
                                safeProject, safeEnv, metaJson, ocsfClassUid, severityId);
                    }
                    return;
                } catch (DataIntegrityViolationException contention) {
                    lastErr = contention;
                    pauseBriefly(attempt);
                } catch (RuntimeException ex) {
                    lastErr = ex;
                    break;
                }
            }
            if (failClosed) {
                throw new AuditPersistenceException("Failed to persist audit log entry '" + safeAction + "'", lastErr);
            }
            log.warn("Could not write audit log entry {}: {}", safeAction,
                    lastErr != null ? lastErr.getMessage() : "unknown error");
        } finally {
            try {
                if (distLockHeld && lockStore != null) {
                    try {
                        lockStore.release(LOCK_KEY, ownerId);
                    } catch (RuntimeException releaseEx) {
                        log.debug("Failed releasing distributed lock {}: {}", LOCK_KEY, releaseEx.getMessage());
                    }
                }
            } finally {
                localLock.unlock();
            }
        }
    }

    private void appendOnce(
            String eventId,
            long occurredAtMs,
            String actorId,
            String actorEmail,
            String action,
            String projectName,
            String targetEnv,
            String metaJson,
            int ocsfClassUid,
            int severityId
    ) {
        String latestSql = "SELECT seq_no, entry_hash FROM sdg_audit_log WHERE seq_no IS NOT NULL ORDER BY seq_no DESC"
                + PageResponse.sqlLimitOffsetClause(useAnsiFetch);
        ChainHead head = jdbc.sql(latestSql)
                .param("limit", 1)
                .param("offset", 0)
                .query((rs, _) -> new ChainHead(rs.getLong("seq_no"), rs.getString("entry_hash")))
                .optional()
                .orElse(null);

        long nextSeq = head == null ? 1L : head.seqNo() + 1L;
        String prevHash = (head == null || head.entryHash() == null || head.entryHash().isBlank())
                ? AuditChainHasher.GENESIS_PREV_HASH
                : head.entryHash();
        String entryHash = AuditChainHasher.computeEntryHash(
                nextSeq, occurredAtMs, actorId, actorEmail, action, projectName, targetEnv, metaJson, prevHash);

        String checkpointSig = null;
        KeyProvider kp = this.keyProvider;
        if (kp != null && checkpointInterval > 0 && nextSeq % checkpointInterval == 0) {
            checkpointSig = AuditChainHasher.signCheckpoint(kp, nextSeq, entryHash);
        }

        jdbc.sql("""
                INSERT INTO sdg_audit_log
                  (event_id, occurred_at, actor_id, actor_email, action, project_name, target_env, metadata_json,
                   seq_no, prev_hash, entry_hash, ocsf_class_uid, severity_id, checkpoint_sig)
                VALUES
                  (:eventId, :occurredAt, :actorId, :actorEmail, :action, :projectName, :targetEnv, :metadataJson,
                   :seqNo, :prevHash, :entryHash, :ocsfClassUid, :severityId, :checkpointSig)
                """)
                .param("eventId", eventId)
                .param("occurredAt", occurredAtMs)
                .param("actorId", actorId)
                .param("actorEmail", actorEmail)
                .param("action", action)
                .param("projectName", projectName)
                .param("targetEnv", targetEnv)
                .param("metadataJson", metaJson)
                .param("seqNo", nextSeq)
                .param("prevHash", prevHash)
                .param("entryHash", entryHash)
                .param("ocsfClassUid", ocsfClassUid)
                .param("severityId", severityId)
                .param("checkpointSig", checkpointSig)
                .update();
    }

    @Override
    public AuditVerificationResult verifyChain() {
        List<AuditChainEntry> entries = jdbc.sql("""
                SELECT seq_no, event_id, occurred_at, actor_id, actor_email, action, project_name, target_env,
                       metadata_json, prev_hash, entry_hash, ocsf_class_uid, severity_id, checkpoint_sig
                FROM sdg_audit_log
                WHERE seq_no IS NOT NULL
                ORDER BY seq_no ASC
                """)
                .query((rs, _) -> mapChainRow(rs))
                .list();
        return AuditChainHasher.verifyEntries(entries, keyProvider);
    }

    @Override
    public List<AuditChainEntry> listChainEntries(Instant since, int limit) {
        int cap = Math.max(1, Math.min(limit, 10_000));
        String pageSql = PageResponse.sqlLimitOffsetClause(useAnsiFetch);
        if (since != null) {
            return jdbc.sql("""
                    SELECT seq_no, event_id, occurred_at, actor_id, actor_email, action, project_name, target_env,
                           metadata_json, prev_hash, entry_hash, ocsf_class_uid, severity_id, checkpoint_sig
                    FROM sdg_audit_log
                    WHERE seq_no IS NOT NULL AND occurred_at >= :since
                    ORDER BY seq_no ASC
                    """ + pageSql)
                    .param("since", since.toEpochMilli())
                    .param("limit", cap)
                    .param("offset", 0)
                    .query((rs, _) -> mapChainRow(rs))
                    .list();
        }
        return jdbc.sql("""
                SELECT seq_no, event_id, occurred_at, actor_id, actor_email, action, project_name, target_env,
                       metadata_json, prev_hash, entry_hash, ocsf_class_uid, severity_id, checkpoint_sig
                FROM sdg_audit_log
                WHERE seq_no IS NOT NULL
                ORDER BY seq_no ASC
                """ + pageSql)
                .param("limit", cap)
                .param("offset", 0)
                .query((rs, _) -> mapChainRow(rs))
                .list();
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

    private boolean acquireDistributedLock(String ownerId) {
        if (lockStore == null) return false;
        for (int i = 0; i < 40; i++) {
            if (lockStore.tryAcquire(LOCK_KEY, ownerId, LOCK_TTL)) {
                return true;
            }
            pauseBriefly(i);
        }
        return false;
    }

    private static void pauseBriefly(int attempt) {
        try {
            Thread.sleep(Math.min(50L, 10L * (attempt + 1)));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private AuditEvent mapRow(ResultSet rs) throws SQLException {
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

    private static AuditChainEntry mapChainRow(ResultSet rs) throws SQLException {
        return new AuditChainEntry(
                rs.getLong("seq_no"),
                rs.getString("event_id"),
                Instant.ofEpochMilli(rs.getLong("occurred_at")),
                rs.getString("actor_id"),
                rs.getString("actor_email"),
                rs.getString("action"),
                rs.getString("project_name"),
                rs.getString("target_env"),
                rs.getString("metadata_json"),
                rs.getString("prev_hash"),
                rs.getString("entry_hash"),
                rs.getInt("ocsf_class_uid"),
                rs.getInt("severity_id"),
                rs.getString("checkpoint_sig")
        );
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    private record ChainHead(long seqNo, String entryHash) {}
}
