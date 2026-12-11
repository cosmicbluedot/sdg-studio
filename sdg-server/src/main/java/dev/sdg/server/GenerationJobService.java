package dev.sdg.server;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcCopyAndMaskRunner;
import dev.sdg.exporters.JdbcRunRollback;
import dev.sdg.server.jobs.CopyMaskOrchestrator;
import dev.sdg.server.jobs.GenerationOrchestrator;
import dev.sdg.server.jobs.RunEventBroadcaster;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Facade coordinating asynchronous generation, Copy &amp; Mask migrations, rollbacks,
 * run history queries, and live SSE subscriptions via Java 25 Virtual Threads.
 */
@Service
public class GenerationJobService {

    private static final DateTimeFormatter RUN_ID_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private final WorkspaceService workspaceService;
    private final RunStore runStore;
    private final AuditStore auditStore;
    private final RunEventBroadcaster broadcaster;
    private final GenerationOrchestrator generationOrchestrator;
    private final CopyMaskOrchestrator copyMaskOrchestrator;
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public GenerationJobService(
            WorkspaceService workspaceService,
            RunStore runStore,
            AuditStore auditStore,
            RunEventBroadcaster broadcaster,
            GenerationOrchestrator generationOrchestrator,
            CopyMaskOrchestrator copyMaskOrchestrator
    ) {
        this.workspaceService = workspaceService;
        this.runStore = runStore;
        this.auditStore = auditStore;
        this.broadcaster = broadcaster;
        this.generationOrchestrator = generationOrchestrator;
        this.copyMaskOrchestrator = copyMaskOrchestrator;
    }

    public ApiDtos.RunStatusResponse startGeneration(String workspaceName, ApiDtos.GenerateRequest req) throws IOException {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        if (req.seedOverride() != null) cfg.setSeed(req.seedOverride());
        if (req.subsetTables() != null && !req.subsetTables().isEmpty()) {
            cfg.setSubsetTables(List.copyOf(req.subsetTables()));
            if (req.includeChildTables() != null) {
                cfg.setIncludeChildTables(req.includeChildTables());
            }
        }

        List<ExportFormat> formats = (req.formats() == null || req.formats().isEmpty())
                ? List.of(ExportFormat.SQL)
                : List.copyOf(req.formats());

        String runId = generateReadableRunId("run");
        Path runOutDir = runStore.allocateOutputDir(safeWs, runId);

        RunRecord record = new RunRecord(runId, safeWs, formats, runOutDir);
        runStore.register(record);
        auditStore.record("RUN_GENERATE_START", safeWs, Map.of("runId", runId, "formats", formats.toString()));

        virtualExecutor.submit(() -> {
            generationOrchestrator.execute(record, cfg, req);
            auditStore.record("RUN_GENERATE_" + record.status(), safeWs, Map.of(
                    "runId", runId,
                    "rowsEmitted", record.rowsEmitted().get()
            ));
        });
        return record.toResponse();
    }

    public List<ApiDtos.RunStatusResponse> listRuns(String workspaceFilter) {
        return runStore.findAll(workspaceFilter).stream()
                .map(RunRecord::toResponse)
                .toList();
    }

    public void removeRunsForWorkspace(String workspaceName) {
        runStore.deleteForWorkspace(workspaceName);
    }

    public ApiDtos.RunStatusResponse getRun(String runId) {
        return requireRun(runId).toResponse();
    }

    public SseEmitter subscribe(String runId) {
        return broadcaster.subscribe(requireRun(runId));
    }

    public Path resolveArtifact(String runId, String relativeFile) {
        return runStore.resolveArtifact(runId, relativeFile);
    }

    public void streamRunZip(String runId, OutputStream out) throws IOException {
        runStore.streamRunZip(runId, out);
    }

    public JdbcRunRollback.RollbackResult rollbackRun(String runId, ApiDtos.RollbackRequest req) throws Exception {
        RunRecord record = requireRun(runId);
        JdbcRunRollback.RollbackResult result = generationOrchestrator.rollback(record, req);
        auditStore.record("RUN_ROLLBACK", record.workspace(), Map.of(
                "runId", runId,
                "deletedRows", result.totalDeleted()
        ));
        return result;
    }

    public JdbcCopyAndMaskRunner.DryRunPreview previewCopyAndMask(
            String workspaceName,
            ApiDtos.CopyMaskPreviewRequest req
    ) throws Exception {
        return copyMaskOrchestrator.preview(workspaceName, req);
    }

    public ApiDtos.RunStatusResponse startCopyAndMaskAsync(
            String workspaceName,
            ApiDtos.CopyMaskRequest req
    ) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        copyMaskOrchestrator.validateRequest(req);

        List<ExportFormat> formats = (req.formats() == null || req.formats().isEmpty())
                ? List.of(ExportFormat.SQL)
                : List.copyOf(req.formats());

        String runId = generateReadableRunId("mask");
        Path runOutDir = runStore.allocateOutputDir(safeWs, runId);

        RunRecord record = new RunRecord(runId, safeWs, formats, runOutDir);
        runStore.register(record);
        auditStore.record("RUN_COPY_MASK_START", safeWs, Map.of(
                "runId", runId,
                "fkMode", req.fkMode() != null ? req.fkMode().name() : "FK_COHERENT"
        ));

        virtualExecutor.submit(() -> {
            try {
                JdbcCopyAndMaskRunner.CopyMaskSummary summary = copyMaskOrchestrator.execute(record, cfg, req);
                auditStore.record("RUN_COPY_MASK_COMPLETED", safeWs, Map.of(
                        "runId", runId,
                        "rowsCopied", summary.totalRowsCopied(),
                        "valuesMasked", summary.totalValuesMasked(),
                        "piiLeaksFailed", summary.piiLeakChecksFailed()
                ));
            } catch (Throwable t) {
                record.setStatus("FAILED");
                record.setFinishedAt(Instant.now());
                record.setError(JdbcSecurityValidator.sanitizeErrorMessage(t.getMessage()));
                runStore.persist(record);
                broadcaster.complete(record);
                auditStore.record("RUN_COPY_MASK_FAILED", safeWs, Map.of("runId", runId));
            }
        });

        return record.toResponse();
    }

    public ApiDtos.CopyMaskResponse runCopyAndMask(String workspaceName, ApiDtos.CopyMaskRequest req) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        copyMaskOrchestrator.validateRequest(req);

        List<ExportFormat> formats = (req.formats() == null || req.formats().isEmpty())
                ? List.of(ExportFormat.SQL)
                : List.copyOf(req.formats());

        String runId = generateReadableRunId("mask");
        Path runOutDir = runStore.allocateOutputDir(safeWs, runId);

        RunRecord record = new RunRecord(runId, safeWs, formats, runOutDir);
        runStore.register(record);

        JdbcCopyAndMaskRunner.CopyMaskSummary summary = copyMaskOrchestrator.execute(record, cfg, req);
        return new ApiDtos.CopyMaskResponse(
                runId,
                summary.totalRowsCopied(),
                summary.totalValuesMasked(),
                summary.piiLeakChecksFailed(),
                summary.durationMs(),
                summary.rowsPerSecond(),
                summary.parallelismUsed(),
                summary.fkMode(),
                summary.rowsByTable(),
                summary.maskedColumns(),
                summary.warnings(),
                record.exportedFiles()
        );
    }

    private static String generateReadableRunId(String prefix) {
        return prefix + "-" + RUN_ID_TIME.format(Instant.now()) + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    private RunRecord requireRun(String runId) {
        return runStore.findById(runId)
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
    }
}
