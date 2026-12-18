package dev.sdg.server;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcCopyAndMaskRunner;
import dev.sdg.exporters.JdbcRunRollback;
import dev.sdg.server.jobs.CopyMaskOrchestrator;
import dev.sdg.server.jobs.GenerationOrchestrator;
import dev.sdg.server.jobs.RunEventBroadcaster;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import org.slf4j.MDC;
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
    private final AuthorizationService authz;
    private final RunEventBroadcaster broadcaster;
    private final GenerationOrchestrator generationOrchestrator;
    private final CopyMaskOrchestrator copyMaskOrchestrator;
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public GenerationJobService(
            WorkspaceService workspaceService,
            RunStore runStore,
            AuditStore auditStore,
            AuthorizationService authz,
            RunEventBroadcaster broadcaster,
            GenerationOrchestrator generationOrchestrator,
            CopyMaskOrchestrator copyMaskOrchestrator
    ) {
        this.workspaceService = workspaceService;
        this.runStore = runStore;
        this.auditStore = auditStore;
        this.authz = authz;
        this.broadcaster = broadcaster;
        this.generationOrchestrator = generationOrchestrator;
        this.copyMaskOrchestrator = copyMaskOrchestrator;
    }

    public ApiDtos.RunStatusResponse startGeneration(String workspaceName, ApiDtos.GenerateRequest req) throws IOException {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        authz.requirePermission(safeWs, Permission.RUN_EXECUTE);
        generationOrchestrator.validateRequest(req);
        SdgPrincipal caller = authz.currentPrincipal();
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
        record.setTriggeredBy(caller.actorLabel());
        runStore.register(record);
        auditStore.record(caller.userId(), caller.email(), "RUN_GENERATE_START", safeWs, null,
                Map.of("runId", runId, "formats", formats.toString()));

        String reqId = MDC.get(RequestIdFilter.MDC_KEY);
        virtualExecutor.submit(() -> runWithRequestId(reqId, () -> {
            generationOrchestrator.execute(record, cfg, req);
            auditStore.record(caller.userId(), caller.email(), "RUN_GENERATE_" + record.status(), safeWs, null, Map.of(
                    "runId", runId,
                    "rowsEmitted", record.rowsEmitted().get()
            ));
        }));
        return record.toResponse();
    }

    public List<ApiDtos.RunStatusResponse> listRuns(String workspaceFilter) {
        if (workspaceFilter != null && !workspaceFilter.isBlank()) {
            String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceFilter);
            authz.requirePermission(safeWs, Permission.RUN_READ);
            return runStore.findAll(safeWs).stream()
                    .map(RunRecord::toResponse)
                    .toList();
        }
        return runStore.findAll(null).stream()
                .filter(r -> authz.hasPermission(r.workspace(), Permission.RUN_READ))
                .map(RunRecord::toResponse)
                .toList();
    }

    public void removeRunsForWorkspace(String workspaceName) {
        runStore.deleteForWorkspace(workspaceName);
    }

    public ApiDtos.RunStatusResponse getRun(String runId) {
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_READ);
        return record.toResponse();
    }

    public SseEmitter subscribe(String runId) {
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_READ);
        return broadcaster.subscribe(record);
    }

    public Path resolveArtifact(String runId, String relativeFile) {
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_READ);
        return runStore.resolveArtifact(runId, relativeFile);
    }

    public void streamRunZip(String runId, OutputStream out) throws IOException {
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_READ);
        runStore.streamRunZip(runId, out);
    }

    public JdbcRunRollback.RollbackResult rollbackRun(String runId, ApiDtos.RollbackRequest req) throws Exception {
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_ROLLBACK);
        SdgPrincipal caller = authz.currentPrincipal();
        JdbcRunRollback.RollbackResult result = generationOrchestrator.rollback(record, req);
        auditStore.record(caller.userId(), caller.email(), "RUN_ROLLBACK", record.workspace(), null, Map.of(
                "runId", runId,
                "deletedRows", result.totalDeleted()
        ));
        return result;
    }

    public JdbcCopyAndMaskRunner.DryRunPreview previewCopyAndMask(
            String workspaceName,
            ApiDtos.CopyMaskPreviewRequest req
    ) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        authz.enforcePiiSeparationOfDuties(safeWs, cfg, req.masksByTable());
        return copyMaskOrchestrator.preview(workspaceName, req);
    }

    public ApiDtos.RunStatusResponse startCopyAndMaskAsync(
            String workspaceName,
            ApiDtos.CopyMaskRequest req
    ) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        authz.enforcePiiSeparationOfDuties(safeWs, cfg, req.masksByTable());
        SdgPrincipal caller = authz.currentPrincipal();
        copyMaskOrchestrator.validateRequest(req);

        List<ExportFormat> formats = (req.formats() == null || req.formats().isEmpty())
                ? List.of(ExportFormat.SQL)
                : List.copyOf(req.formats());

        String runId = generateReadableRunId("mask");
        Path runOutDir = runStore.allocateOutputDir(safeWs, runId);

        RunRecord record = new RunRecord(runId, safeWs, formats, runOutDir);
        record.setTriggeredBy(caller.actorLabel());
        runStore.register(record);
        auditStore.record(caller.userId(), caller.email(), "RUN_COPY_MASK_START", safeWs, null, Map.of(
                "runId", runId,
                "fkMode", req.fkMode() != null ? req.fkMode().name() : "FK_COHERENT"
        ));

        String reqId = MDC.get(RequestIdFilter.MDC_KEY);
        virtualExecutor.submit(() -> runWithRequestId(reqId, () -> {
            try {
                JdbcCopyAndMaskRunner.CopyMaskSummary summary = copyMaskOrchestrator.execute(record, cfg, req);
                auditStore.record(caller.userId(), caller.email(), "RUN_COPY_MASK_COMPLETED", safeWs, null, Map.of(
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
                auditStore.record(caller.userId(), caller.email(), "RUN_COPY_MASK_FAILED", safeWs, null,
                        Map.of("runId", runId));
            }
        }));

        return record.toResponse();
    }

    public ApiDtos.CopyMaskResponse runCopyAndMask(String workspaceName, ApiDtos.CopyMaskRequest req) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        authz.enforcePiiSeparationOfDuties(safeWs, cfg, req.masksByTable());
        SdgPrincipal caller = authz.currentPrincipal();
        copyMaskOrchestrator.validateRequest(req);

        List<ExportFormat> formats = (req.formats() == null || req.formats().isEmpty())
                ? List.of(ExportFormat.SQL)
                : List.copyOf(req.formats());

        String runId = generateReadableRunId("mask");
        Path runOutDir = runStore.allocateOutputDir(safeWs, runId);

        RunRecord record = new RunRecord(runId, safeWs, formats, runOutDir);
        record.setTriggeredBy(caller.actorLabel());
        runStore.register(record);

        JdbcCopyAndMaskRunner.CopyMaskSummary summary = copyMaskOrchestrator.execute(record, cfg, req);
        auditStore.record(caller.userId(), caller.email(), "RUN_COPY_MASK_COMPLETED", safeWs, null, Map.of(
                "runId", runId,
                "rowsCopied", summary.totalRowsCopied(),
                "valuesMasked", summary.totalValuesMasked(),
                "piiLeaksFailed", summary.piiLeakChecksFailed()
        ));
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
                record.exportedFiles(),
                record.bulkLoadReport()
        );
    }

    private static String generateReadableRunId(String prefix) {
        return prefix + "-" + RUN_ID_TIME.format(Instant.now()) + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    private static void runWithRequestId(String reqId, Runnable task) {
        if (reqId != null && !reqId.isBlank()) {
            MDC.put(RequestIdFilter.MDC_KEY, reqId);
        }
        try {
            task.run();
        } finally {
            MDC.remove(RequestIdFilter.MDC_KEY);
        }
    }

    private RunRecord requireRun(String runId) {
        return runStore.findById(runId)
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
    }
}
