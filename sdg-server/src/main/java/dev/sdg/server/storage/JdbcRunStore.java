package dev.sdg.server.storage;

import dev.sdg.core.generator.QualityReport;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.WorkspaceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Enterprise JDBC implementation of {@link RunStore} backed by {@code sdg_runs} and delegating
 * output files / rollback manifests to {@link ArtifactStore}.
 *
 * <p>Survives server restarts, transitions stale in-flight runs from crashed JVMs to
 * {@code INTERRUPTED}, and keeps run history horizontally shareable across multiple instances.</p>
 */
public class JdbcRunStore implements RunStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcRunStore.class);
    private static final int DEFAULT_FIND_ALL_LIMIT = 500;
    private static final String SELECT_COLS = """
            run_id, project_name, run_kind, run_status, triggered_by, started_at, finished_at, formats_json,
            rows_emitted, output_dir, manifests_json, quality_report_json, post_load_json,
            copy_mask_audit_json, bulk_load_report_json, exported_files_json, error_message
            """;
    private static final TypeReference<List<ExportFormat>> FORMATS_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, String>> STRING_MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Long>> LONG_MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<ApiDtos.ExportedFileInfo>> FILE_DETAILS_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final ArtifactStore artifactStore;
    private final String instanceId;
    private final int staleTimeoutSeconds;
    private final boolean useAnsiFetch;
    private final Map<String, RunRecord> activeRuns = new ConcurrentHashMap<>();
    private final JsonMapper mapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    public JdbcRunStore(JdbcClient jdbc, ArtifactStore artifactStore) {
        this(jdbc, artifactStore, 120, false);
    }

    public JdbcRunStore(JdbcClient jdbc, ArtifactStore artifactStore, int staleTimeoutSeconds) {
        this(jdbc, artifactStore, staleTimeoutSeconds, false);
    }

    public JdbcRunStore(JdbcClient jdbc, ArtifactStore artifactStore, int staleTimeoutSeconds, boolean useAnsiFetch) {
        this.jdbc = jdbc;
        this.artifactStore = artifactStore;
        this.staleTimeoutSeconds = Math.max(15, staleTimeoutSeconds);
        this.useAnsiFetch = useAnsiFetch;
        this.instanceId = resolveInstanceId();
        markInterruptedRunsOnStartup();
    }

    @Override
    public void register(RunRecord record) {
        activeRuns.put(record.runId(), record);
        upsertRow(record);
    }

    @Override
    public void persist(RunRecord record) {
        if (record.isTerminal()) {
            activeRuns.remove(record.runId());
        } else {
            activeRuns.put(record.runId(), record);
        }
        upsertRow(record);
    }

    @Override
    public Optional<RunRecord> findById(String runId) {
        RunRecord active = activeRuns.get(runId);
        if (active != null) return Optional.of(active);
        return jdbc.sql("SELECT " + SELECT_COLS + " FROM sdg_runs WHERE run_id = :runId")
                .param("runId", runId)
                .query((rs, _) -> mapRow(rs, true))
                .optional();
    }

    @Override
    public List<RunRecord> findAll(String workspaceFilter) {
        return findPage(workspaceFilter, 0, DEFAULT_FIND_ALL_LIMIT);
    }

    @Override
    public List<RunRecord> findPage(String workspaceFilter, int offset, int limit) {
        if (limit <= 0) return List.of();
        int safeOffset = Math.max(0, offset);
        String pagination = PageResponse.sqlLimitOffsetClause(useAnsiFetch);
        List<RunRecord> rows;
        if (workspaceFilter != null && !workspaceFilter.isBlank()) {
            rows = jdbc.sql("SELECT " + SELECT_COLS
                            + " FROM sdg_runs WHERE project_name = :project ORDER BY started_at DESC, run_id DESC"
                            + pagination)
                    .param("project", workspaceFilter)
                    .param("limit", limit)
                    .param("offset", safeOffset)
                    .query((rs, _) -> mapRow(rs, false))
                    .list();
        } else {
            rows = jdbc.sql("SELECT " + SELECT_COLS
                            + " FROM sdg_runs ORDER BY started_at DESC, run_id DESC" + pagination)
                    .param("limit", limit)
                    .param("offset", safeOffset)
                    .query((rs, _) -> mapRow(rs, false))
                    .list();
        }

        // Overlay live active run records (which have real-time rowsEmitted & currentTable)
        List<RunRecord> merged = new ArrayList<>(rows.size());
        for (RunRecord r : rows) {
            RunRecord live = activeRuns.get(r.runId());
            merged.add(live != null ? live : r);
        }
        return merged;
    }

    @Override
    public int countRuns(String workspaceFilter) {
        long cnt;
        if (workspaceFilter != null && !workspaceFilter.isBlank()) {
            cnt = jdbc.sql("SELECT COUNT(*) FROM sdg_runs WHERE project_name = :project")
                    .param("project", workspaceFilter)
                    .query(Long.class)
                    .single();
        } else {
            cnt = jdbc.sql("SELECT COUNT(*) FROM sdg_runs").query(Long.class).single();
        }
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, cnt));
    }

    @Override
    public Map<String, Integer> countRunsByWorkspace() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        jdbc.sql("SELECT project_name, COUNT(*) AS cnt FROM sdg_runs GROUP BY project_name")
                .query(rs -> {
                    String proj = rs.getString("project_name");
                    int cnt = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, rs.getLong("cnt")));
                    if (proj != null) counts.put(proj, cnt);
                });
        return counts;
    }

    @Override
    public void deleteForWorkspace(String workspaceName) {
        if (workspaceName == null) return;
        activeRuns.entrySet().removeIf(e -> workspaceName.equalsIgnoreCase(e.getValue().workspace()));
        jdbc.sql("DELETE FROM sdg_runs WHERE project_name = :project")
                .param("project", workspaceName)
                .update();
        artifactStore.deleteWorkspaceOutputs(WorkspaceService.sanitizeWorkspaceName(workspaceName));
    }

    @Override
    public Path allocateOutputDir(String safeWorkspace, String runId) throws IOException {
        return artifactStore.allocateOutputDir(safeWorkspace, runId);
    }

    @Override
    public Path resolveRunsDir(String safeWorkspace) {
        return artifactStore.resolveRunsDir(safeWorkspace);
    }

    @Override
    public Path resolveArtifact(String runId, String relativeFile) {
        RunRecord record = findById(runId)
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
        return artifactStore.resolveArtifact(record.outputDir(), relativeFile);
    }

    @Override
    public ArtifactStore.ArtifactMetadata statArtifact(String runId, String relativeFile) throws IOException {
        RunRecord record = findById(runId)
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
        return artifactStore.statArtifact(
                WorkspaceService.sanitizeWorkspaceName(record.workspace()),
                record.runId(),
                record.outputDir(),
                relativeFile
        );
    }

    @Override
    public ArtifactStore.ArtifactStream openArtifact(String runId, String relativeFile) throws IOException {
        RunRecord record = findById(runId)
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
        return artifactStore.openArtifact(
                WorkspaceService.sanitizeWorkspaceName(record.workspace()),
                record.runId(),
                record.outputDir(),
                relativeFile
        );
    }

    @Override
    public ArtifactStore.ArtifactStream openArtifactRange(
            String runId, String relativeFile, long startInclusive, long endInclusive
    ) throws IOException {
        ArtifactStore.validateByteRange(startInclusive, endInclusive);
        RunRecord record = findById(runId)
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
        return artifactStore.openArtifactRange(
                WorkspaceService.sanitizeWorkspaceName(record.workspace()),
                record.runId(),
                record.outputDir(),
                relativeFile,
                startInclusive,
                endInclusive
        );
    }

    @Override
    public void publishRunArtifacts(RunRecord record) throws IOException {
        if (record == null) return;
        artifactStore.publishRunArtifacts(
                WorkspaceService.sanitizeWorkspaceName(record.workspace()),
                record.runId(),
                record.outputDir()
        );
    }

    @Override
    public void streamRunZip(String runId, OutputStream out) throws IOException {
        RunRecord record = findById(runId)
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
        artifactStore.streamRunZip(
                WorkspaceService.sanitizeWorkspaceName(record.workspace()),
                record.runId(),
                record.outputDir(),
                out
        );
    }

    @Override
    public List<ApiDtos.ExportedFileInfo> collectFileDetails(Path root) throws IOException {
        return artifactStore.collectFileDetails(root);
    }

    @Override
    public void touchHeartbeat(String runId, long rowsEmitted) {
        try {
            jdbc.sql("""
                    UPDATE sdg_runs
                    SET heartbeat_at = :now, rows_emitted = :rows
                    WHERE run_id = :runId AND run_status IN ('PENDING', 'RUNNING')
                    """)
                    .param("now", Instant.now().toEpochMilli())
                    .param("rows", rowsEmitted)
                    .param("runId", runId)
                    .update();
        } catch (Exception e) {
            log.debug("Heartbeat update skipped for {}: {}", runId, e.getMessage());
        }
    }

    @Override
    public int reclaimStaleRuns(Instant staleBefore) {
        try {
            long now = Instant.now().toEpochMilli();
            int updated = jdbc.sql("""
                    UPDATE sdg_runs
                    SET run_status = 'INTERRUPTED',
                        finished_at = :now,
                        error_message = 'Run heartbeat expired (worker replica became unavailable)'
                    WHERE run_status IN ('PENDING', 'RUNNING')
                      AND heartbeat_at IS NOT NULL
                      AND heartbeat_at < :cutoff
                    """)
                    .param("now", now)
                    .param("cutoff", staleBefore.toEpochMilli())
                    .update();
            if (updated > 0) {
                log.warn("Reclaimed {} stale in-flight run(s) with expired heartbeats", updated);
            }
            return updated;
        } catch (Exception e) {
            log.warn("Could not reclaim stale runs: {}", e.getMessage());
            return 0;
        }
    }

    @Override
    public void markCancelling(String runId) {
        try {
            jdbc.sql("""
                    UPDATE sdg_runs
                    SET run_status = CASE WHEN run_status = 'PENDING' THEN 'CANCELLED' ELSE 'CANCELLING' END,
                        heartbeat_at = :now
                    WHERE run_id = :runId AND run_status IN ('PENDING', 'RUNNING')
                    """)
                    .param("now", Instant.now().toEpochMilli())
                    .param("runId", runId)
                    .update();
        } catch (Exception e) {
            String safeRunId = runId == null ? "" : runId.replace('\r', '_').replace('\n', '_');
            log.debug("Could not mark run {} cancelling: {}", safeRunId, e.getMessage());
        }
    }

    @Override
    public boolean isCancelledExternally(String runId) {
        try {
            return jdbc.sql("SELECT run_status FROM sdg_runs WHERE run_id = :runId")
                    .param("runId", runId)
                    .query(String.class)
                    .optional()
                    .map(s -> "CANCELLING".equals(s) || "CANCELLED".equals(s))
                    .orElse(false);
        } catch (Exception e) {
            return false;
        }
    }

    private void markInterruptedRunsOnStartup() {
        try {
            long now = Instant.now().toEpochMilli();
            long cutoff = now - (staleTimeoutSeconds * 1_000L);
            int updated = jdbc.sql("""
                    UPDATE sdg_runs
                    SET run_status = 'INTERRUPTED',
                        finished_at = :now,
                        error_message = 'Server restarted while run was in progress'
                    WHERE run_status IN ('PENDING', 'RUNNING', 'CANCELLING')
                      AND (claimed_by = :instanceId OR heartbeat_at IS NULL OR heartbeat_at < :cutoff)
                    """)
                    .param("now", now)
                    .param("instanceId", instanceId)
                    .param("cutoff", cutoff)
                    .update();
            if (updated > 0) {
                log.info("Marked {} stale in-flight run(s) as INTERRUPTED on startup", updated);
            }
        } catch (Exception e) {
            log.warn("Could not reconcile stale runs on startup: {}", e.getMessage());
        }
    }

    private void upsertRow(RunRecord record) {
        try {
            String runKind = record.runId().startsWith("mask-") || record.copyMaskAudit() != null
                    ? "COPY_MASK"
                    : (record.runId().startsWith("vend-") ? "VENDING" : "GENERATE");
            long now = Instant.now().toEpochMilli();
            Long finished = record.finishedAt() != null ? record.finishedAt().toEpochMilli() : null;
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
            String exportedFilesJson;
            if (fileDetails != null && !fileDetails.isEmpty()) {
                exportedFilesJson = mapper.writeValueAsString(fileDetails);
            } else if (record.isTerminal()) {
                exportedFilesJson = "[]";
            } else {
                exportedFilesJson = null;
            }
            String outDir = record.outputDir() != null ? record.outputDir().toAbsolutePath().toString() : null;

            int updated = jdbc.sql("""
                    UPDATE sdg_runs
                    SET run_kind = :kind,
                        run_status = :status,
                        finished_at = :finishedAt,
                        heartbeat_at = :heartbeatAt,
                        claimed_by = :claimedBy,
                        formats_json = :formatsJson,
                        rows_emitted = :rowsEmitted,
                        output_dir = :outputDir,
                        manifests_json = :manifestsJson,
                        quality_report_json = :qualityJson,
                        post_load_json = :postLoadJson,
                        copy_mask_audit_json = :copyMaskJson,
                        bulk_load_report_json = :bulkLoadJson,
                        exported_files_json = :exportedFilesJson,
                        error_message = :errorMessage
                    WHERE run_id = :runId
                    """)
                    .param("kind", runKind)
                    .param("status", record.status())
                    .param("finishedAt", finished)
                    .param("heartbeatAt", now)
                    .param("claimedBy", instanceId)
                    .param("formatsJson", formatsJson)
                    .param("rowsEmitted", record.rowsEmitted().get())
                    .param("outputDir", outDir)
                    .param("manifestsJson", manifestsJson)
                    .param("qualityJson", qualityJson)
                    .param("postLoadJson", postLoadJson)
                    .param("copyMaskJson", copyMaskJson)
                    .param("bulkLoadJson", bulkLoadJson)
                    .param("exportedFilesJson", exportedFilesJson)
                    .param("errorMessage", record.error())
                    .param("runId", record.runId())
                    .update();

            if (updated == 0) {
                jdbc.sql("""
                        INSERT INTO sdg_runs
                          (run_id, project_name, run_kind, run_status, started_at, finished_at, heartbeat_at,
                           claimed_by, triggered_by, formats_json, rows_emitted, output_dir, manifests_json,
                           quality_report_json, post_load_json, copy_mask_audit_json, bulk_load_report_json,
                           exported_files_json, error_message)
                        VALUES
                          (:runId, :projectName, :kind, :status, :startedAt, :finishedAt, :heartbeatAt,
                           :claimedBy, :triggeredBy, :formatsJson, :rowsEmitted, :outputDir, :manifestsJson,
                           :qualityJson, :postLoadJson, :copyMaskJson, :bulkLoadJson,
                           :exportedFilesJson, :errorMessage)
                        """)
                        .param("runId", record.runId())
                        .param("projectName", record.workspace())
                        .param("kind", runKind)
                        .param("status", record.status())
                        .param("startedAt", record.startedAt().toEpochMilli())
                        .param("finishedAt", finished)
                        .param("heartbeatAt", now)
                        .param("claimedBy", instanceId)
                        .param("triggeredBy", record.triggeredBy())
                        .param("formatsJson", formatsJson)
                        .param("rowsEmitted", record.rowsEmitted().get())
                        .param("outputDir", outDir)
                        .param("manifestsJson", manifestsJson)
                        .param("qualityJson", qualityJson)
                        .param("postLoadJson", postLoadJson)
                        .param("copyMaskJson", copyMaskJson)
                        .param("bulkLoadJson", bulkLoadJson)
                        .param("exportedFilesJson", exportedFilesJson)
                        .param("errorMessage", record.error())
                        .update();
            }
        } catch (Exception e) {
            log.warn("Could not persist run {} to sdg_runs: {}", record.runId(), e.getMessage());
        }
    }

    private RunRecord mapRow(ResultSet rs, boolean backfillIfMissing) throws SQLException {
        String runId = rs.getString("run_id");
        String projectName = rs.getString("project_name");
        String status = rs.getString("run_status");
        Instant startedAt = Instant.ofEpochMilli(rs.getLong("started_at"));
        long finVal = rs.getLong("finished_at");
        Instant finishedAt = rs.wasNull() ? null : Instant.ofEpochMilli(finVal);
        String formatsStr = rs.getString("formats_json");
        long rowsEmitted = rs.getLong("rows_emitted");
        String outDirStr = rs.getString("output_dir");
        Path outDir = (outDirStr != null && !outDirStr.isBlank()) ? Path.of(outDirStr) : null;

        List<ExportFormat> formats = readJson(formatsStr, FORMATS_TYPE);
        RunRecord rec = new RunRecord(runId, projectName, formats != null ? formats : List.of(ExportFormat.SQL), outDir, startedAt);
        rec.setTriggeredBy(rs.getString("triggered_by"));
        rec.setStatus(status);
        rec.setFinishedAt(finishedAt);
        rec.rowsEmitted().set(rowsEmitted);
        rec.setError(rs.getString("error_message"));

        Map<String, String> rawManifests = readJson(rs.getString("manifests_json"), STRING_MAP_TYPE);
        if (rawManifests != null) {
            Map<String, Path> resolved = new LinkedHashMap<>();
            rawManifests.forEach((dsId, pStr) -> {
                Path mp = Path.of(pStr);
                if (Files.isRegularFile(mp)) resolved.put(dsId, mp);
            });
            rec.setManifestsByDataSource(resolved);
        }

        QualityReport qr = readJson(rs.getString("quality_report_json"), QualityReport.class);
        if (qr != null) rec.setQualityReport(qr);
        Map<String, Long> pl = readJson(rs.getString("post_load_json"), LONG_MAP_TYPE);
        if (pl != null) rec.setPostLoadCounts(pl);
        ApiDtos.CopyMaskAudit cm = readJson(rs.getString("copy_mask_audit_json"), ApiDtos.CopyMaskAudit.class);
        if (cm != null) rec.setCopyMaskAudit(cm);
        BulkLoadReport bl = readJson(rs.getString("bulk_load_report_json"), BulkLoadReport.class);
        if (bl != null) rec.setBulkLoadReport(bl);

        String exportedStr = rs.getString("exported_files_json");
        if (exportedStr != null && !exportedStr.isBlank()) {
            List<ApiDtos.ExportedFileInfo> details = readJson(exportedStr, FILE_DETAILS_TYPE);
            if (details != null) {
                rec.setFileDetails(details);
                rec.setExportedFiles(details.stream().map(ApiDtos.ExportedFileInfo::path).toList());
            }
        } else if (!backfillIfMissing) {
            if (outDir != null && Files.isDirectory(outDir)) {
                try {
                    List<ApiDtos.ExportedFileInfo> local = artifactStore.collectFileDetails(outDir);
                    rec.setFileDetails(local);
                    rec.setExportedFiles(local.stream().map(ApiDtos.ExportedFileInfo::path).toList());
                } catch (IOException ignored) {}
            }
        } else if (rec.isTerminal()) {
            try {
                List<ApiDtos.ExportedFileInfo> details = artifactStore.listRunArtifacts(
                        WorkspaceService.sanitizeWorkspaceName(projectName), runId, outDir);
                List<ApiDtos.ExportedFileInfo> safeDetails = details != null ? details : List.of();
                rec.setFileDetails(safeDetails);
                rec.setExportedFiles(safeDetails.stream().map(ApiDtos.ExportedFileInfo::path).toList());
                jdbc.sql("UPDATE sdg_runs SET exported_files_json = :json WHERE run_id = :runId AND exported_files_json IS NULL")
                        .param("json", mapper.writeValueAsString(safeDetails))
                        .param("runId", runId)
                        .update();
            } catch (Exception ignored) {}
        }

        return rec;
    }

    private <T> T readJson(String raw, TypeReference<T> type) {
        if (raw == null || raw.isBlank()) return null;
        try { return mapper.readValue(raw, type); } catch (Exception ignored) { return null; }
    }

    private <T> T readJson(String raw, Class<T> type) {
        if (raw == null || raw.isBlank()) return null;
        try { return mapper.readValue(raw, type); } catch (Exception ignored) { return null; }
    }

    private static String resolveInstanceId() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "sdg-server";
        }
    }
}
