package dev.sdg.server.storage;

import dev.sdg.server.ApiDtos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Package-private JDBC helper encapsulating v0.10.0 approval, concurrency-quota,
 * and artifact-retention persistence operations for {@link JdbcRunStore}.
 */
final class JdbcRunApprovalHelper {

    private static final Logger log = LoggerFactory.getLogger(JdbcRunApprovalHelper.class);

    static final String SELECT_COLS = """
            run_id, project_name, run_kind, run_status, triggered_by, started_at, finished_at, formats_json,
            rows_emitted, output_dir, manifests_json, quality_report_json, post_load_json,
            copy_mask_audit_json, bulk_load_report_json, exported_files_json, error_message,
            approval_required, approval_reason, requested_by_user_id, approved_by, approved_at,
            rejection_reason, deferred_request_json, artifacts_expired
            """;

    private final JdbcClient jdbc;
    private final boolean useAnsiFetch;
    private final JsonMapper mapper;

    JdbcRunApprovalHelper(JdbcClient jdbc, boolean useAnsiFetch, JsonMapper mapper) {
        this.jdbc = jdbc;
        this.useAnsiFetch = useAnsiFetch;
        this.mapper = mapper;
    }

    void upsertRow(RunRecord record, String instanceId) {
        try {
            String runKind = record.runId().startsWith("mask-") || record.copyMaskAudit() != null
                    ? "COPY_MASK" : (record.runId().startsWith("vend-") ? "VENDING" : "GENERATE");
            long now = Instant.now().toEpochMilli();
            Long finished = record.finishedAt() != null ? record.finishedAt().toEpochMilli() : null;
            Long approvedAtMs = record.approvedAt() != null ? record.approvedAt().toEpochMilli() : null;
            String formatsJson = mapper.writeValueAsString(record.formats());
            Map<String, String> manifestStrings = new LinkedHashMap<>();
            record.manifestsByDataSource().forEach((k, p) -> manifestStrings.put(k, p.toAbsolutePath().toString()));
            String manifestsJson = manifestStrings.isEmpty() ? null : mapper.writeValueAsString(manifestStrings);
            String qualityJson = record.qualityReport() == null ? null : mapper.writeValueAsString(record.qualityReport());
            String postLoadJson = (record.postLoadCounts() == null || record.postLoadCounts().isEmpty())
                    ? null : mapper.writeValueAsString(record.postLoadCounts());
            String copyMaskJson = record.copyMaskAudit() == null ? null : mapper.writeValueAsString(record.copyMaskAudit());
            String bulkLoadJson = record.bulkLoadReport() == null ? null : mapper.writeValueAsString(record.bulkLoadReport());
            List<ApiDtos.ExportedFileInfo> fileDetails = record.fileDetails();
            String exportedFilesJson = (fileDetails != null && !fileDetails.isEmpty())
                    ? mapper.writeValueAsString(fileDetails)
                    : (record.isTerminal() ? "[]" : null);
            String outDir = record.outputDir() != null ? record.outputDir().toAbsolutePath().toString() : null;

            int updated = jdbc.sql("""
                    UPDATE sdg_runs
                    SET run_kind = :kind, run_status = :status, finished_at = :finishedAt,
                        heartbeat_at = :heartbeatAt, claimed_by = :claimedBy, formats_json = :formatsJson,
                        rows_emitted = :rowsEmitted, output_dir = :outputDir, manifests_json = :manifestsJson,
                        quality_report_json = :qualityJson, post_load_json = :postLoadJson,
                        copy_mask_audit_json = :copyMaskJson, bulk_load_report_json = :bulkLoadJson,
                        exported_files_json = :exportedFilesJson, error_message = :errorMessage,
                        approval_required = :approvalRequired, approval_reason = :approvalReason,
                        requested_by_user_id = :requestedByUserId, approved_by = :approvedBy,
                        approved_at = :approvedAt, rejection_reason = :rejectionReason,
                        deferred_request_json = :deferredJson, artifacts_expired = :artifactsExpired
                    WHERE run_id = :runId
                    """)
                    .param("kind", runKind).param("status", record.status()).param("finishedAt", finished)
                    .param("heartbeatAt", now).param("claimedBy", instanceId).param("formatsJson", formatsJson)
                    .param("rowsEmitted", record.rowsEmitted().get()).param("outputDir", outDir)
                    .param("manifestsJson", manifestsJson).param("qualityJson", qualityJson)
                    .param("postLoadJson", postLoadJson).param("copyMaskJson", copyMaskJson)
                    .param("bulkLoadJson", bulkLoadJson).param("exportedFilesJson", exportedFilesJson)
                    .param("errorMessage", record.error()).param("approvalRequired", record.approvalRequired())
                    .param("approvalReason", record.approvalReason()).param("requestedByUserId", record.requestedByUserId())
                    .param("approvedBy", record.approvedBy()).param("approvedAt", approvedAtMs)
                    .param("rejectionReason", record.rejectionReason()).param("deferredJson", record.deferredRequestJson())
                    .param("artifactsExpired", record.artifactsExpired()).param("runId", record.runId())
                    .update();
            if (updated == 0) {
                jdbc.sql("""
                        INSERT INTO sdg_runs
                          (run_id, project_name, run_kind, run_status, started_at, finished_at, heartbeat_at,
                           claimed_by, triggered_by, formats_json, rows_emitted, output_dir, manifests_json,
                           quality_report_json, post_load_json, copy_mask_audit_json, bulk_load_report_json,
                           exported_files_json, error_message, approval_required, approval_reason,
                           requested_by_user_id, approved_by, approved_at, rejection_reason,
                           deferred_request_json, artifacts_expired)
                        VALUES
                          (:runId, :projectName, :kind, :status, :startedAt, :finishedAt, :heartbeatAt,
                           :claimedBy, :triggeredBy, :formatsJson, :rowsEmitted, :outputDir, :manifestsJson,
                           :qualityJson, :postLoadJson, :copyMaskJson, :bulkLoadJson,
                           :exportedFilesJson, :errorMessage, :approvalRequired, :approvalReason,
                           :requestedByUserId, :approvedBy, :approvedAt, :rejectionReason,
                           :deferredJson, :artifactsExpired)
                        """)
                        .param("runId", record.runId()).param("projectName", record.workspace())
                        .param("kind", runKind).param("status", record.status())
                        .param("startedAt", record.startedAt().toEpochMilli()).param("finishedAt", finished)
                        .param("heartbeatAt", now).param("claimedBy", instanceId)
                        .param("triggeredBy", record.triggeredBy()).param("formatsJson", formatsJson)
                        .param("rowsEmitted", record.rowsEmitted().get()).param("outputDir", outDir)
                        .param("manifestsJson", manifestsJson).param("qualityJson", qualityJson)
                        .param("postLoadJson", postLoadJson).param("copyMaskJson", copyMaskJson)
                        .param("bulkLoadJson", bulkLoadJson).param("exportedFilesJson", exportedFilesJson)
                        .param("errorMessage", record.error()).param("approvalRequired", record.approvalRequired())
                        .param("approvalReason", record.approvalReason()).param("requestedByUserId", record.requestedByUserId())
                        .param("approvedBy", record.approvedBy()).param("approvedAt", approvedAtMs)
                        .param("rejectionReason", record.rejectionReason()).param("deferredJson", record.deferredRequestJson())
                        .param("artifactsExpired", record.artifactsExpired())
                        .update();
            }
        } catch (Exception e) {
            log.warn("Could not persist run {} to sdg_runs: {}", record.runId(), e.getMessage());
        }
    }

    static void applyApprovalAndRetentionColumns(ResultSet rs, RunRecord rec) throws SQLException {
        rec.setApprovalRequired(rs.getBoolean("approval_required"));
        rec.setApprovalReason(rs.getString("approval_reason"));
        rec.setRequestedByUserId(rs.getString("requested_by_user_id"));
        rec.setApprovedBy(rs.getString("approved_by"));
        long appAt = rs.getLong("approved_at");
        rec.setApprovedAt(rs.wasNull() ? null : Instant.ofEpochMilli(appAt));
        rec.setRejectionReason(rs.getString("rejection_reason"));
        rec.setDeferredRequestJson(rs.getString("deferred_request_json"));
        rec.setArtifactsExpired(rs.getBoolean("artifacts_expired"));
    }

    int countActiveRuns(String projectNameOrNull) {
        Long cnt;
        if (projectNameOrNull != null && !projectNameOrNull.isBlank()) {
            cnt = jdbc.sql("""
                    SELECT COUNT(*) FROM sdg_runs
                    WHERE project_name = :project AND run_status IN ('PENDING', 'RUNNING', 'CANCELLING')
                    """)
                    .param("project", projectNameOrNull)
                    .query(Long.class)
                    .single();
        } else {
            cnt = jdbc.sql("""
                    SELECT COUNT(*) FROM sdg_runs
                    WHERE run_status IN ('PENDING', 'RUNNING', 'CANCELLING')
                    """)
                    .query(Long.class)
                    .single();
        }
        return cnt != null ? (int) Math.min(Integer.MAX_VALUE, Math.max(0L, cnt)) : 0;
    }

    Map<String, Integer> countActiveRunsByWorkspace() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        jdbc.sql("""
                SELECT project_name, COUNT(*) AS cnt FROM sdg_runs
                WHERE run_status IN ('PENDING', 'RUNNING', 'CANCELLING')
                GROUP BY project_name
                """)
                .query(rs -> {
                    String proj = rs.getString("project_name");
                    int cnt = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, rs.getLong("cnt")));
                    if (proj != null) counts.put(proj, cnt);
                });
        return counts;
    }

    List<RunRecord> findPendingApprovals(String projectFilter, RowMapperFn mapper) {
        String pagination = PageResponse.sqlLimitOffsetClause(useAnsiFetch);
        if (projectFilter != null && !projectFilter.isBlank()) {
            return jdbc.sql("SELECT " + SELECT_COLS
                            + " FROM sdg_runs WHERE run_status = 'APPROVAL_PENDING' AND project_name = :project"
                            + " ORDER BY started_at DESC, run_id DESC" + pagination)
                    .param("project", projectFilter)
                    .param("limit", 200)
                    .param("offset", 0)
                    .query((rs, _) -> mapper.map(rs))
                    .list();
        }
        return jdbc.sql("SELECT " + SELECT_COLS
                        + " FROM sdg_runs WHERE run_status = 'APPROVAL_PENDING'"
                        + " ORDER BY started_at DESC, run_id DESC" + pagination)
                .param("limit", 200)
                .param("offset", 0)
                .query((rs, _) -> mapper.map(rs))
                .list();
    }

    boolean tryTransitionStatus(
            RunRecord current,
            String expectedStatus,
            String targetStatus,
            Consumer<RunRecord> mutator,
            Map<String, RunRecord> activeRuns
    ) {
        if (current == null || !expectedStatus.equals(current.status())) {
            return false;
        }
        synchronized (current) {
            if (!expectedStatus.equals(current.status())) {
                return false;
            }
            if (mutator != null) {
                mutator.accept(current);
            }
            Long finishedMs = current.finishedAt() != null ? current.finishedAt().toEpochMilli() : null;
            Long approvedAtMs = current.approvedAt() != null ? current.approvedAt().toEpochMilli() : null;
            long now = Instant.now().toEpochMilli();
            int updated = jdbc.sql("""
                    UPDATE sdg_runs
                    SET run_status = :targetStatus,
                        finished_at = :finishedAt,
                        heartbeat_at = :now,
                        approval_reason = :approvalReason,
                        approved_by = :approvedBy,
                        approved_at = :approvedAt,
                        rejection_reason = :rejectionReason,
                        deferred_request_json = :deferredJson
                    WHERE run_id = :runId AND run_status = :expectedStatus
                    """)
                    .param("targetStatus", targetStatus)
                    .param("finishedAt", finishedMs)
                    .param("now", now)
                    .param("approvalReason", current.approvalReason())
                    .param("approvedBy", current.approvedBy())
                    .param("approvedAt", approvedAtMs)
                    .param("rejectionReason", current.rejectionReason())
                    .param("deferredJson", current.deferredRequestJson())
                    .param("runId", current.runId())
                    .param("expectedStatus", expectedStatus)
                    .update();
            if (updated == 0) {
                activeRuns.remove(current.runId());
                return false;
            }
            current.setStatus(targetStatus);
            if (current.isTerminal()) {
                activeRuns.remove(current.runId());
            } else {
                activeRuns.put(current.runId(), current);
            }
            return true;
        }
    }

    int expirePendingApprovals(Instant createdBefore, Map<String, RunRecord> activeRuns) {
        long now = Instant.now().toEpochMilli();
        long cutoff = createdBefore.toEpochMilli();
        int updated = jdbc.sql("""
                UPDATE sdg_runs
                SET run_status = 'REJECTED',
                    finished_at = :now,
                    rejection_reason = 'Approval request expired (TTL exceeded)'
                WHERE run_status = 'APPROVAL_PENDING' AND started_at < :cutoff
                """)
                .param("now", now)
                .param("cutoff", cutoff)
                .update();
        if (updated > 0) {
            activeRuns.entrySet().removeIf(e ->
                    "APPROVAL_PENDING".equals(e.getValue().status())
                            && e.getValue().startedAt().toEpochMilli() < cutoff);
        }
        return updated;
    }

    List<RunRecord> findTerminalRunsForRetention(String projectFilter, RowMapperFn mapper) {
        String base = "SELECT " + SELECT_COLS + " FROM sdg_runs WHERE run_status IN "
                + "('COMPLETED', 'ROLLED_BACK', 'FAILED', 'CANCELLED', 'INTERRUPTED', 'REJECTED') "
                + "AND (artifacts_expired IS NULL OR artifacts_expired = FALSE)";
        if (projectFilter != null && !projectFilter.isBlank()) {
            return jdbc.sql(base + " AND project_name = :project ORDER BY started_at ASC, run_id ASC")
                    .param("project", projectFilter)
                    .query((rs, _) -> mapper.map(rs))
                    .list();
        }
        return jdbc.sql(base + " ORDER BY started_at ASC, run_id ASC")
                .query((rs, _) -> mapper.map(rs))
                .list();
    }

    void markArtifactsExpired(String runId, Map<String, RunRecord> activeRuns) {
        jdbc.sql("UPDATE sdg_runs SET artifacts_expired = TRUE WHERE run_id = :runId")
                .param("runId", runId)
                .update();
        RunRecord cached = activeRuns.get(runId);
        if (cached != null) {
            cached.setArtifactsExpired(true);
        }
    }

    @FunctionalInterface
    interface RowMapperFn {
        RunRecord map(ResultSet rs) throws SQLException;
    }
}
