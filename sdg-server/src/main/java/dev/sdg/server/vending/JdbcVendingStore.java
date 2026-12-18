package dev.sdg.server.vending;

import dev.sdg.server.vending.VendingModels.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

/**
 * Enterprise JDBC implementation of {@link VendingStore} backed by {@code sdg_vend_scenarios} and
 * {@code sdg_vend_leases}. Uses {@code FOR UPDATE SKIP LOCKED} on PostgreSQL / MySQL 8+ and a
 * portable optimistic CAS {@code UPDATE ... WHERE item_status = 'AVAILABLE'} loop on H2 / SQL Server
 * / DB2 / Oracle so concurrent workers can never double-checkout the same slice.
 */
public class JdbcVendingStore implements VendingStore {

    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final TypeReference<Map<String, Integer>> INT_MAP = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final boolean supportsSkipLockedLimit;
    private final boolean useAnsiFetch;
    private final JsonMapper mapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    public JdbcVendingStore(JdbcClient jdbc, TransactionTemplate tx, String engineLabel, boolean useAnsiFetch) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.useAnsiFetch = useAnsiFetch;
        String lower = engineLabel == null ? "" : engineLabel.toLowerCase(Locale.ROOT);
        this.supportsSkipLockedLimit = lower.contains("postgresql") || lower.contains("mysql");
    }

    @Override
    public List<VendingScenario> listScenarios(String projectName) {
        return jdbc.sql("""
                SELECT scenario_id, project_name, slug, display_name, description, subset_tables_json,
                       include_children, rows_per_table, output_format, seed_mode, fixed_seed, next_seed_seq,
                       default_ttl_sec, burn_after_use, pool_target_size, auto_replenish,
                       created_by, created_at, updated_at
                FROM sdg_vend_scenarios
                WHERE project_name = :project
                ORDER BY slug ASC
                """)
                .param("project", projectName)
                .query((rs, _) -> mapScenario(rs))
                .list();
    }

    @Override
    public Optional<VendingScenario> findScenarioBySlug(String projectName, String slug) {
        return jdbc.sql("""
                SELECT scenario_id, project_name, slug, display_name, description, subset_tables_json,
                       include_children, rows_per_table, output_format, seed_mode, fixed_seed, next_seed_seq,
                       default_ttl_sec, burn_after_use, pool_target_size, auto_replenish,
                       created_by, created_at, updated_at
                FROM sdg_vend_scenarios
                WHERE project_name = :project AND slug = :slug
                """)
                .param("project", projectName)
                .param("slug", slug)
                .query((rs, _) -> mapScenario(rs))
                .optional();
    }

    @Override
    public Optional<VendingScenario> findScenarioById(String scenarioId) {
        return jdbc.sql("""
                SELECT scenario_id, project_name, slug, display_name, description, subset_tables_json,
                       include_children, rows_per_table, output_format, seed_mode, fixed_seed, next_seed_seq,
                       default_ttl_sec, burn_after_use, pool_target_size, auto_replenish,
                       created_by, created_at, updated_at
                FROM sdg_vend_scenarios
                WHERE scenario_id = :id
                """)
                .param("id", scenarioId)
                .query((rs, _) -> mapScenario(rs))
                .optional();
    }

    @Override
    public VendingScenario saveScenario(VendingScenario s) {
        return tx.execute(_ -> {
            Optional<VendingScenario> clash = findScenarioBySlug(s.projectName(), s.slug());
            if (clash.isPresent() && !clash.get().scenarioId().equals(s.scenarioId())) {
                throw new IllegalArgumentException("A vending scenario with slug '" + s.slug() + "' already exists");
            }
            String subsetJson = writeJson(s.subsetTables());
            int updated = jdbc.sql("""
                    UPDATE sdg_vend_scenarios
                    SET slug = :slug, display_name = :displayName, description = :description,
                        subset_tables_json = :subsetJson, include_children = :includeChildren,
                        rows_per_table = :rowsPerTable, output_format = :outputFormat,
                        seed_mode = :seedMode, fixed_seed = :fixedSeed, next_seed_seq = :nextSeedSeq,
                        default_ttl_sec = :defaultTtlSec, burn_after_use = :burnAfterUse,
                        pool_target_size = :poolTargetSize, auto_replenish = :autoReplenish,
                        updated_at = :updatedAt
                    WHERE scenario_id = :id
                    """)
                    .param("slug", s.slug())
                    .param("displayName", s.displayName())
                    .param("description", s.description())
                    .param("subsetJson", subsetJson)
                    .param("includeChildren", s.includeChildren())
                    .param("rowsPerTable", s.rowsPerTable())
                    .param("outputFormat", s.outputFormat().name())
                    .param("seedMode", s.seedMode().name())
                    .param("fixedSeed", s.fixedSeed())
                    .param("nextSeedSeq", s.nextSeedSeq())
                    .param("defaultTtlSec", s.defaultTtlSeconds())
                    .param("burnAfterUse", s.burnAfterUse())
                    .param("poolTargetSize", s.poolTargetSize())
                    .param("autoReplenish", s.autoReplenish())
                    .param("updatedAt", s.updatedAt().toEpochMilli())
                    .param("id", s.scenarioId())
                    .update();

            if (updated == 0) {
                jdbc.sql("""
                        INSERT INTO sdg_vend_scenarios
                          (scenario_id, project_name, slug, display_name, description, subset_tables_json,
                           include_children, rows_per_table, output_format, seed_mode, fixed_seed, next_seed_seq,
                           default_ttl_sec, burn_after_use, pool_target_size, auto_replenish,
                           created_by, created_at, updated_at)
                        VALUES
                          (:id, :project, :slug, :displayName, :description, :subsetJson,
                           :includeChildren, :rowsPerTable, :outputFormat, :seedMode, :fixedSeed, :nextSeedSeq,
                           :defaultTtlSec, :burnAfterUse, :poolTargetSize, :autoReplenish,
                           :createdBy, :createdAt, :updatedAt)
                        """)
                        .param("id", s.scenarioId())
                        .param("project", s.projectName())
                        .param("slug", s.slug())
                        .param("displayName", s.displayName())
                        .param("description", s.description())
                        .param("subsetJson", subsetJson)
                        .param("includeChildren", s.includeChildren())
                        .param("rowsPerTable", s.rowsPerTable())
                        .param("outputFormat", s.outputFormat().name())
                        .param("seedMode", s.seedMode().name())
                        .param("fixedSeed", s.fixedSeed())
                        .param("nextSeedSeq", s.nextSeedSeq())
                        .param("defaultTtlSec", s.defaultTtlSeconds())
                        .param("burnAfterUse", s.burnAfterUse())
                        .param("poolTargetSize", s.poolTargetSize())
                        .param("autoReplenish", s.autoReplenish())
                        .param("createdBy", s.createdBy())
                        .param("createdAt", s.createdAt().toEpochMilli())
                        .param("updatedAt", s.updatedAt().toEpochMilli())
                        .update();
            }
            return s;
        });
    }

    @Override
    public boolean deleteScenario(String scenarioId) {
        return tx.execute(_ -> {
            jdbc.sql("DELETE FROM sdg_vend_leases WHERE scenario_id = :id").param("id", scenarioId).update();
            return jdbc.sql("DELETE FROM sdg_vend_scenarios WHERE scenario_id = :id").param("id", scenarioId).update() > 0;
        });
    }

    @Override
    public void deleteForProject(String projectName) {
        if (projectName == null) return;
        tx.executeWithoutResult(_ -> {
            jdbc.sql("DELETE FROM sdg_vend_leases WHERE project_name = :p").param("p", projectName).update();
            jdbc.sql("DELETE FROM sdg_vend_scenarios WHERE project_name = :p").param("p", projectName).update();
        });
    }

    @Override
    public void renameProject(String oldName, String newName) {
        if (oldName == null || newName == null) return;
        tx.executeWithoutResult(_ -> {
            jdbc.sql("UPDATE sdg_vend_scenarios SET project_name = :n WHERE project_name = :o")
                    .param("n", newName).param("o", oldName).update();
            jdbc.sql("UPDATE sdg_vend_leases SET project_name = :n WHERE project_name = :o")
                    .param("n", newName).param("o", oldName).update();
        });
    }

    @Override
    public long allocateSeedSequence(String scenarioId, int count) {
        int delta = Math.max(1, count);
        Long first = tx.execute(_ -> {
            int updated = jdbc.sql("""
                    UPDATE sdg_vend_scenarios
                    SET next_seed_seq = next_seed_seq + :delta
                    WHERE scenario_id = :id
                    """)
                    .param("delta", delta)
                    .param("id", scenarioId)
                    .update();
            if (updated == 0) throw new NoSuchElementException("Vending scenario not found: " + scenarioId);
            long after = jdbc.sql("SELECT next_seed_seq FROM sdg_vend_scenarios WHERE scenario_id = :id")
                    .param("id", scenarioId)
                    .query(Long.class)
                    .single();
            return after - delta;
        });
        return first != null ? first : 1L;
    }

    @Override
    public void insertLease(StoredLease l) {
        jdbc.sql("""
                INSERT INTO sdg_vend_leases
                  (lease_id, scenario_id, project_name, item_status, seed_value, payload_json, row_counts_json,
                   holder, idempotency_key, manifest_run_id, created_at, checked_out_at, expires_at)
                VALUES
                  (:id, :sid, :project, :status, :seed, :payload, :counts,
                   :holder, :idem, :manifest, :createdAt, :checkedOutAt, :expiresAt)
                """)
                .param("id", l.leaseId())
                .param("sid", l.scenarioId())
                .param("project", l.projectName())
                .param("status", l.status().name())
                .param("seed", l.seed())
                .param("payload", l.payloadJson())
                .param("counts", writeJson(l.rowCounts()))
                .param("holder", l.holder())
                .param("idem", l.idempotencyKey())
                .param("manifest", l.manifestRunId())
                .param("createdAt", l.createdAt().toEpochMilli())
                .param("checkedOutAt", l.checkedOutAt() != null ? l.checkedOutAt().toEpochMilli() : null)
                .param("expiresAt", l.expiresAt() != null ? l.expiresAt().toEpochMilli() : null)
                .update();
    }

    @Override
    public Optional<StoredLease> claimNextAvailable(
            String scenarioId, String holder, Instant checkedOutAt, Instant expiresAt, String idempotencyKey
    ) {
        return tx.execute(_ -> {
            if (supportsSkipLockedLimit) {
                Optional<StoredLease> locked = jdbc.sql("""
                        SELECT lease_id, scenario_id, project_name, item_status, seed_value, payload_json, row_counts_json,
                               holder, idempotency_key, manifest_run_id, created_at, checked_out_at, expires_at
                        FROM sdg_vend_leases
                        WHERE scenario_id = :sid AND item_status = 'AVAILABLE'
                        ORDER BY created_at ASC
                        LIMIT 1 FOR UPDATE SKIP LOCKED
                        """)
                        .param("sid", scenarioId)
                        .query((rs, _) -> mapLease(rs))
                        .optional();
                if (locked.isEmpty()) return Optional.empty();
                return tryMarkCheckedOut(locked.get(), holder, checkedOutAt, expiresAt, idempotencyKey);
            }

            // Portable optimistic CAS loop for H2, SQL Server, DB2, Oracle
            String limitClause = useAnsiFetch ? "FETCH FIRST 10 ROWS ONLY" : "LIMIT 10";
            for (int attempt = 0; attempt < 5; attempt++) {
                List<String> candidateIds = jdbc.sql(
                        "SELECT lease_id FROM sdg_vend_leases WHERE scenario_id = :sid AND item_status = 'AVAILABLE' ORDER BY created_at ASC " + limitClause)
                        .param("sid", scenarioId)
                        .query(String.class)
                        .list();
                if (candidateIds.isEmpty()) return Optional.empty();
                for (String cid : candidateIds) {
                    int updated = jdbc.sql("""
                            UPDATE sdg_vend_leases
                            SET item_status = 'CHECKED_OUT', holder = :holder, idempotency_key = :idem,
                                checked_out_at = :co, expires_at = :exp
                            WHERE lease_id = :id AND item_status = 'AVAILABLE'
                            """)
                            .param("holder", holder)
                            .param("idem", idempotencyKey)
                            .param("co", checkedOutAt.toEpochMilli())
                            .param("exp", expiresAt != null ? expiresAt.toEpochMilli() : null)
                            .param("id", cid)
                            .update();
                    if (updated == 1) {
                        return findLease(cid);
                    }
                }
            }
            return Optional.empty();
        });
    }

    private Optional<StoredLease> tryMarkCheckedOut(
            StoredLease c, String holder, Instant checkedOutAt, Instant expiresAt, String idempotencyKey
    ) {
        int updated = jdbc.sql("""
                UPDATE sdg_vend_leases
                SET item_status = 'CHECKED_OUT', holder = :holder, idempotency_key = :idem,
                    checked_out_at = :co, expires_at = :exp
                WHERE lease_id = :id AND item_status = 'AVAILABLE'
                """)
                .param("holder", holder)
                .param("idem", idempotencyKey)
                .param("co", checkedOutAt.toEpochMilli())
                .param("exp", expiresAt != null ? expiresAt.toEpochMilli() : null)
                .param("id", c.leaseId())
                .update();
        if (updated != 1) return Optional.empty();
        return Optional.of(new StoredLease(
                c.leaseId(), c.scenarioId(), c.projectName(), LeaseStatus.CHECKED_OUT,
                c.seed(), c.payloadJson(), c.rowCounts(), holder, idempotencyKey,
                c.manifestRunId(), c.createdAt(), checkedOutAt, expiresAt));
    }

    @Override
    public Optional<StoredLease> findActiveByIdempotencyKey(String scenarioId, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) return Optional.empty();
        return jdbc.sql("""
                SELECT lease_id, scenario_id, project_name, item_status, seed_value, payload_json, row_counts_json,
                       holder, idempotency_key, manifest_run_id, created_at, checked_out_at, expires_at
                FROM sdg_vend_leases
                WHERE scenario_id = :sid AND item_status = 'CHECKED_OUT' AND idempotency_key = :idem
                """)
                .param("sid", scenarioId)
                .param("idem", idempotencyKey)
                .query((rs, _) -> mapLease(rs))
                .optional();
    }

    @Override
    public Optional<StoredLease> findLease(String leaseId) {
        return jdbc.sql("""
                SELECT lease_id, scenario_id, project_name, item_status, seed_value, payload_json, row_counts_json,
                       holder, idempotency_key, manifest_run_id, created_at, checked_out_at, expires_at
                FROM sdg_vend_leases
                WHERE lease_id = :id
                """)
                .param("id", leaseId)
                .query((rs, _) -> mapLease(rs))
                .optional();
    }

    @Override
    public List<StoredLease> listLeases(String projectName, String scenarioIdOrNull, int limit) {
        int cap = Math.clamp(limit <= 0 ? 100 : limit, 1, 500);
        String limitClause = useAnsiFetch ? ("FETCH FIRST " + cap + " ROWS ONLY") : ("LIMIT " + cap);
        if (scenarioIdOrNull != null && !scenarioIdOrNull.isBlank()) {
            return jdbc.sql("""
                    SELECT lease_id, scenario_id, project_name, item_status, seed_value, payload_json, row_counts_json,
                           holder, idempotency_key, manifest_run_id, created_at, checked_out_at, expires_at
                    FROM sdg_vend_leases
                    WHERE project_name = :project AND scenario_id = :sid
                    ORDER BY COALESCE(checked_out_at, created_at) DESC\s""" + limitClause)
                    .param("project", projectName)
                    .param("sid", scenarioIdOrNull)
                    .query((rs, _) -> mapLease(rs))
                    .list();
        }
        return jdbc.sql("""
                SELECT lease_id, scenario_id, project_name, item_status, seed_value, payload_json, row_counts_json,
                       holder, idempotency_key, manifest_run_id, created_at, checked_out_at, expires_at
                FROM sdg_vend_leases
                WHERE project_name = :project
                ORDER BY COALESCE(checked_out_at, created_at) DESC\s""" + limitClause)
                .param("project", projectName)
                .query((rs, _) -> mapLease(rs))
                .list();
    }

    @Override
    public void updateLease(StoredLease l) {
        jdbc.sql("""
                UPDATE sdg_vend_leases
                SET item_status = :status, holder = :holder, idempotency_key = :idem,
                    manifest_run_id = :manifest, checked_out_at = :co, expires_at = :exp
                WHERE lease_id = :id
                """)
                .param("status", l.status().name())
                .param("holder", l.holder())
                .param("idem", l.idempotencyKey())
                .param("manifest", l.manifestRunId())
                .param("co", l.checkedOutAt() != null ? l.checkedOutAt().toEpochMilli() : null)
                .param("exp", l.expiresAt() != null ? l.expiresAt().toEpochMilli() : null)
                .param("id", l.leaseId())
                .update();
    }

    @Override
    public boolean deleteLease(String leaseId) {
        return jdbc.sql("DELETE FROM sdg_vend_leases WHERE lease_id = :id").param("id", leaseId).update() > 0;
    }

    @Override
    public PoolCounts countByStatus(String scenarioId) {
        Map<String, Integer> counts = new HashMap<>();
        jdbc.sql("SELECT item_status, COUNT(*) AS cnt FROM sdg_vend_leases WHERE scenario_id = :sid GROUP BY item_status")
                .param("sid", scenarioId)
                .query((rs, _) -> {
                    counts.put(rs.getString("item_status"), rs.getInt("cnt"));
                    return null;
                })
                .list();
        return new PoolCounts(
                counts.getOrDefault(LeaseStatus.AVAILABLE.name(), 0),
                counts.getOrDefault(LeaseStatus.CHECKED_OUT.name(), 0),
                counts.getOrDefault(LeaseStatus.CONSUMED.name(), 0),
                counts.getOrDefault(LeaseStatus.EXPIRED_PENDING_ROLLBACK.name(), 0)
        );
    }

    @Override
    public int expireOverdueLeases(Instant now) {
        Integer count = tx.execute(_ -> {
            long nowMs = now.toEpochMilli();
            int pendingRb = jdbc.sql("""
                    UPDATE sdg_vend_leases
                    SET item_status = 'EXPIRED_PENDING_ROLLBACK', idempotency_key = NULL
                    WHERE item_status = 'CHECKED_OUT' AND expires_at IS NOT NULL AND expires_at <= :now
                      AND manifest_run_id IS NOT NULL
                    """)
                    .param("now", nowMs)
                    .update();

            record OverdueRow(String leaseId, String scenarioId) {}
            List<OverdueRow> remaining = jdbc.sql("""
                    SELECT lease_id, scenario_id
                    FROM sdg_vend_leases
                    WHERE item_status = 'CHECKED_OUT' AND expires_at IS NOT NULL AND expires_at <= :now
                      AND manifest_run_id IS NULL
                    """)
                    .param("now", nowMs)
                    .query((rs, _) -> new OverdueRow(rs.getString("lease_id"), rs.getString("scenario_id")))
                    .list();

            int other = 0;
            Map<String, Boolean> burnCache = new HashMap<>();
            for (OverdueRow row : remaining) {
                boolean burn = burnCache.computeIfAbsent(row.scenarioId(), sid ->
                        findScenarioById(sid).map(VendingScenario::burnAfterUse).orElse(false));
                if (burn) {
                    other += jdbc.sql("""
                            UPDATE sdg_vend_leases
                            SET item_status = 'CONSUMED', idempotency_key = NULL
                            WHERE lease_id = :id AND item_status = 'CHECKED_OUT'
                            """).param("id", row.leaseId()).update();
                } else {
                    other += jdbc.sql("""
                            UPDATE sdg_vend_leases
                            SET item_status = 'AVAILABLE', holder = NULL, idempotency_key = NULL,
                                checked_out_at = NULL, expires_at = NULL
                            WHERE lease_id = :id AND item_status = 'CHECKED_OUT'
                            """).param("id", row.leaseId()).update();
                }
            }
            return pendingRb + other;
        });
        return count != null ? count : 0;
    }

    private VendingScenario mapScenario(ResultSet rs) throws SQLException {
        long fixed = rs.getLong("fixed_seed");
        Long fixedSeed = rs.wasNull() ? null : fixed;
        return new VendingScenario(
                rs.getString("scenario_id"),
                rs.getString("project_name"),
                rs.getString("slug"),
                rs.getString("display_name"),
                rs.getString("description"),
                readStringList(rs.getString("subset_tables_json")),
                rs.getBoolean("include_children"),
                rs.getInt("rows_per_table"),
                OutputFormat.parseOrDefault(rs.getString("output_format"), OutputFormat.JSON),
                SeedMode.parseOrDefault(rs.getString("seed_mode"), SeedMode.SEQUENTIAL),
                fixedSeed,
                rs.getLong("next_seed_seq"),
                rs.getInt("default_ttl_sec"),
                rs.getBoolean("burn_after_use"),
                rs.getInt("pool_target_size"),
                rs.getBoolean("auto_replenish"),
                rs.getString("created_by"),
                Instant.ofEpochMilli(rs.getLong("created_at")),
                Instant.ofEpochMilli(rs.getLong("updated_at"))
        );
    }

    private StoredLease mapLease(ResultSet rs) throws SQLException {
        long co = rs.getLong("checked_out_at");
        Instant checkedOutAt = rs.wasNull() ? null : Instant.ofEpochMilli(co);
        long exp = rs.getLong("expires_at");
        Instant expiresAt = rs.wasNull() ? null : Instant.ofEpochMilli(exp);
        return new StoredLease(
                rs.getString("lease_id"),
                rs.getString("scenario_id"),
                rs.getString("project_name"),
                LeaseStatus.valueOf(rs.getString("item_status")),
                rs.getLong("seed_value"),
                rs.getString("payload_json"),
                readIntMap(rs.getString("row_counts_json")),
                rs.getString("holder"),
                rs.getString("idempotency_key"),
                rs.getString("manifest_run_id"),
                Instant.ofEpochMilli(rs.getLong("created_at")),
                checkedOutAt,
                expiresAt
        );
    }

    private String writeJson(Object obj) {
        if (obj == null) return null;
        return mapper.writeValueAsString(obj);
    }

    private List<String> readStringList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try { return mapper.readValue(raw, STRING_LIST); } catch (Exception e) { return List.of(); }
    }

    private Map<String, Integer> readIntMap(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        try { return mapper.readValue(raw, INT_MAP); } catch (Exception e) { return Map.of(); }
    }
}
