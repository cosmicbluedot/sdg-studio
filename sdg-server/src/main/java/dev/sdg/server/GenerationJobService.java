package dev.sdg.server;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.generator.RunCancelledException;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcCopyAndMaskRunner;
import dev.sdg.exporters.JdbcRunRollback;
import dev.sdg.server.jobs.CopyMaskOrchestrator;
import dev.sdg.server.jobs.DeferredRunPayloadCodec;
import dev.sdg.server.jobs.GenerationOrchestrator;
import dev.sdg.server.jobs.RunEventBroadcaster;
import dev.sdg.server.jobs.RunQuotaService;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.*;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * Facade coordinating asynchronous generation, Copy &amp; Mask migrations, cooperative cancellation,
 * bounded concurrency, persistent {@code Idempotency-Key} replay, heartbeats/stale-run recovery,
 * rollbacks, Micrometer telemetry, and live SSE subscriptions via Java 25 Virtual Threads.
 */
@Service
public class GenerationJobService {

    private final WorkspaceService workspaceService;
    private final RunStore runStore;
    private final AuditStore auditStore;
    private final IdempotencyStore idempotencyStore;
    private final AuthorizationService authz;
    private final RunArtifactAccessHelper artifactAccess;
    private final RunEventBroadcaster broadcaster;
    private final GenerationOrchestrator generationOrchestrator;
    private final CopyMaskOrchestrator copyMaskOrchestrator;
    private final SdgProperties props;
    private final RunQuotaService quotaService;
    private final ServerSecretService secrets;
    private final Semaphore runSlots;
    private final ConcurrentHashMap<String, RunRecord> activeLocalRuns = new ConcurrentHashMap<>();
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final JsonMapper mapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    private final Counter runsStarted;
    private final Counter runsCompleted;
    private final Counter runsFailed;
    private final Counter runsCancelled;
    private final Counter runsRows;

    public GenerationJobService(
            WorkspaceService workspaceService, RunStore runStore, AuditStore auditStore,
            IdempotencyStore idempotencyStore, AuthorizationService authz, RunEventBroadcaster broadcaster,
            GenerationOrchestrator generationOrchestrator, CopyMaskOrchestrator copyMaskOrchestrator,
            SdgProperties props, MeterRegistry meters
    ) {
        this(workspaceService, runStore, auditStore, idempotencyStore, authz, broadcaster,
                generationOrchestrator, copyMaskOrchestrator, props, meters,
                new RunQuotaService(runStore, new InMemoryDistributedLockStore(), props),
                new ServerSecretService(props));
    }

    @Autowired
    public GenerationJobService(
            WorkspaceService workspaceService,
            RunStore runStore,
            AuditStore auditStore,
            IdempotencyStore idempotencyStore,
            AuthorizationService authz,
            RunEventBroadcaster broadcaster,
            GenerationOrchestrator generationOrchestrator,
            CopyMaskOrchestrator copyMaskOrchestrator,
            SdgProperties props,
            MeterRegistry meters,
            RunQuotaService quotaService,
            ServerSecretService secrets
    ) {
        this.workspaceService = workspaceService;
        this.runStore = runStore;
        this.auditStore = auditStore;
        this.idempotencyStore = idempotencyStore;
        this.authz = authz;
        this.broadcaster = broadcaster;
        this.generationOrchestrator = generationOrchestrator;
        this.copyMaskOrchestrator = copyMaskOrchestrator;
        this.props = props;
        this.quotaService = quotaService != null
                ? quotaService : new RunQuotaService(runStore, new InMemoryDistributedLockStore(), props);
        this.secrets = secrets != null ? secrets : new ServerSecretService(props);
        this.runSlots = new Semaphore(props.effectiveMaxConcurrentRuns());
        this.artifactAccess = new RunArtifactAccessHelper(
                runStore, authz, idempotencyStore, props, mapper, runSlots);

        this.runsStarted = Counter.builder("sdg.runs.started").description("Total generation and copy-mask runs started").register(meters);
        this.runsCompleted = Counter.builder("sdg.runs.completed").description("Total runs completed successfully").register(meters);
        this.runsFailed = Counter.builder("sdg.runs.failed").description("Total runs that ended in FAILED").register(meters);
        this.runsCancelled = Counter.builder("sdg.runs.cancelled").description("Total runs cancelled cooperatively").register(meters);
        this.runsRows = Counter.builder("sdg.runs.rows").description("Total rows emitted across completed runs").register(meters);
        Gauge.builder("sdg.runs.active", activeLocalRuns, ConcurrentHashMap::size)
                .description("Currently active generation and copy-mask runs on this replica").register(meters);
    }

    @PreDestroy
    void shutdown() {
        virtualExecutor.close();
    }

    @Scheduled(fixedDelay = 15_000)
    public void maintainRunsAndIdempotency() {
        for (RunRecord rec : activeLocalRuns.values()) {
            if (rec.isTerminal()) continue;
            runStore.touchHeartbeat(rec.runId(), rec.rowsEmitted().get());
            if (!rec.isCancelRequested() && runStore.isCancelledExternally(rec.runId())) {
                rec.requestCancel();
            }
        }
        Instant staleBefore = Instant.now().minusSeconds(props.effectiveRunStaleTimeoutSeconds());
        runStore.reclaimStaleRuns(staleBefore);
        int approvalTtlHours = props.approval().ttlHours();
        if (approvalTtlHours > 0) {
            runStore.expirePendingApprovals(Instant.now().minus(java.time.Duration.ofHours(approvalTtlHours)));
        }
        idempotencyStore.purgeExpired(Instant.now());
    }

    public ApiDtos.RunStatusResponse startGeneration(String workspaceName, ApiDtos.GenerateRequest req) throws IOException {
        return startGeneration(workspaceName, req, null);
    }

    public ApiDtos.RunStatusResponse startGeneration(
            String workspaceName, ApiDtos.GenerateRequest req, String idempotencyKey
    ) throws IOException {
        ApiDtos.GenerateRequest effectiveReq = req != null ? req : ApiDtos.GenerateRequest.empty();
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        authz.requirePermission(safeWs, Permission.RUN_EXECUTE);
        generationOrchestrator.validateRequest(effectiveReq);
        SdgPrincipal caller = authz.currentPrincipal();

        String cleanKey = IdempotencyStore.normalizeKey(idempotencyKey);
        String idemScope = "gen:" + safeWs;
        String reqHash = cleanKey != null ? artifactAccess.hashRequest(effectiveReq) : null;
        if (cleanKey != null) {
            Optional<ApiDtos.RunStatusResponse> replay = artifactAccess.lookupIdempotentRun(idemScope, cleanKey, reqHash);
            if (replay.isPresent()) return replay.get();
        }

        ProjectConfig cfg = RunArtifactAccessHelper.applyGenerationOverrides(workspaceService.getConfig(safeWs), effectiveReq);
        List<ExportFormat> formats = RunArtifactAccessHelper.effectiveFormats(
                effectiveReq.formats(), effectiveReq.pluginFormats());

        if (DeferredRunPayloadCodec.isApprovalRequiredForGeneration(props, cfg, effectiveReq)) {
            DeferredRunPayloadCodec codec = new DeferredRunPayloadCodec(secrets.secretCipher());
            return artifactAccess.registerPendingApprovalRun("run", safeWs, formats, caller,
                    effectiveReq.approvalReason(), runId -> codec.encodeGeneration(runId, effectiveReq),
                    idemScope, cleanKey, reqHash, auditStore, broadcaster);
        }

        RunRecord record = artifactAccess.newRunRecord("run", safeWs, formats, caller);
        quotaService.registerWithQuotaCheck(safeWs, record);
        boolean slotAcquired = false;
        try {
            artifactAccess.acquireRunSlot();
            slotAcquired = true;
            activeLocalRuns.put(record.runId(), record);
            runsStarted.increment();
            ApiDtos.RunStatusResponse initial = record.toResponse();
            artifactAccess.saveIdempotentRun(idemScope, cleanKey, reqHash, initial);
            auditStore.record(caller.userId(), caller.email(), "RUN_GENERATE_START", safeWs, null,
                    Map.of("runId", record.runId(), "formats", formats.toString()));
            submitGenerationTask(record, cfg, effectiveReq, caller);
            return initial;
        } catch (Throwable t) {
            activeLocalRuns.remove(record.runId());
            if (slotAcquired) runSlots.release();
            artifactAccess.markDispatchFailed(record, t, broadcaster);
            throw t;
        }
    }

    public ApiDtos.RunStatusResponse cancelRun(String runId) {
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_EXECUTE);
        if (record.isTerminal()) {
            return record.toResponse();
        }
        SdgPrincipal caller = authz.currentPrincipal();
        record.requestCancel();
        RunRecord local = activeLocalRuns.get(runId);
        if (local != null) {
            local.requestCancel();
        }
        runStore.markCancelling(runId);
        if ("PENDING".equals(record.status()) || "APPROVAL_PENDING".equals(record.status())) {
            record.setStatus("CANCELLED");
            record.setFinishedAt(Instant.now());
            runStore.persist(record);
            broadcaster.complete(record);
        } else if ("RUNNING".equals(record.status())) {
            record.setStatus("CANCELLING");
            broadcaster.broadcast(record);
        }
        auditStore.record(caller.userId(), caller.email(), "RUN_CANCEL_REQUESTED", record.workspace(), null,
                Map.of("runId", runId));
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

    public CursorPage<ApiDtos.RunStatusResponse> listRunsPage(String workspaceFilter, String cursor, Integer limit) {
        return artifactAccess.listRunsPage(workspaceFilter, cursor, limit);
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
        return subscribe(runId, null);
    }

    public SseEmitter subscribe(String runId, String lastEventId) {
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_READ);
        return broadcaster.subscribe(record, lastEventId);
    }

    public Path resolveArtifact(String runId, String relativeFile) {
        return artifactAccess.resolveArtifact(runId, relativeFile);
    }

    public ArtifactStore.ArtifactMetadata statArtifact(String runId, String relativeFile) throws IOException {
        return artifactAccess.statArtifact(runId, relativeFile);
    }

    public ArtifactStore.ArtifactStream openArtifact(String runId, String relativeFile) throws IOException {
        return artifactAccess.openArtifact(runId, relativeFile);
    }

    public ArtifactStore.ArtifactStream openArtifactRange(
            String runId, String relativeFile, long startInclusive, long endInclusive
    ) throws IOException {
        return artifactAccess.openArtifactRange(runId, relativeFile, startInclusive, endInclusive);
    }

    public void streamRunZip(String runId, OutputStream out) throws IOException {
        artifactAccess.streamRunZip(runId, out);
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

    public ApiDtos.PiiPolicyReportResponse evaluateCopyMaskPolicyReport(
            String workspaceName, ApiDtos.CopyMaskPolicyReportRequest req
    ) throws IOException {
        return copyMaskOrchestrator.evaluatePolicyReport(workspaceName, req);
    }

    public JdbcCopyAndMaskRunner.DryRunPreview previewCopyAndMask(
            String workspaceName, ApiDtos.CopyMaskPreviewRequest req
    ) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        authz.enforcePiiSeparationOfDuties(safeWs, cfg, req.masksByTable());
        return copyMaskOrchestrator.preview(workspaceName, req);
    }

    public ApiDtos.RunStatusResponse startCopyAndMaskAsync(
            String workspaceName, ApiDtos.CopyMaskRequest req
    ) throws Exception {
        return startCopyAndMaskAsync(workspaceName, req, null);
    }

    public ApiDtos.RunStatusResponse startCopyAndMaskAsync(
            String workspaceName, ApiDtos.CopyMaskRequest req, String idempotencyKey
    ) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        authz.enforcePiiSeparationOfDuties(safeWs, cfg, req.masksByTable());
        SdgPrincipal caller = authz.currentPrincipal();
        copyMaskOrchestrator.validateRequest(req);

        String cleanKey = IdempotencyStore.normalizeKey(idempotencyKey);
        String idemScope = "mask:" + safeWs;
        String reqHash = cleanKey != null ? artifactAccess.hashRequest(req) : null;
        if (cleanKey != null) {
            Optional<ApiDtos.RunStatusResponse> replay = artifactAccess.lookupIdempotentRun(idemScope, cleanKey, reqHash);
            if (replay.isPresent()) return replay.get();
        }

        List<ExportFormat> formats = RunArtifactAccessHelper.effectiveFormats(req.formats(), req.pluginFormats());
        if (DeferredRunPayloadCodec.isApprovalRequiredForCopyMask(props, cfg, req)) {
            DeferredRunPayloadCodec codec = new DeferredRunPayloadCodec(secrets.secretCipher());
            return artifactAccess.registerPendingApprovalRun("mask", safeWs, formats, caller,
                    req.approvalReason(), runId -> codec.encodeCopyMask(runId, req),
                    idemScope, cleanKey, reqHash, auditStore, broadcaster);
        }

        RunRecord record = artifactAccess.newRunRecord("mask", safeWs, formats, caller);
        quotaService.registerWithQuotaCheck(safeWs, record);
        boolean slotAcquired = false;
        try {
            artifactAccess.acquireRunSlot();
            slotAcquired = true;
            activeLocalRuns.put(record.runId(), record);
            runsStarted.increment();
            ApiDtos.RunStatusResponse initial = record.toResponse();
            artifactAccess.saveIdempotentRun(idemScope, cleanKey, reqHash, initial);
            auditStore.record(caller.userId(), caller.email(), "RUN_COPY_MASK_START", safeWs, null, Map.of(
                    "runId", record.runId(),
                    "fkMode", req.fkMode() != null ? req.fkMode().name() : "FK_COHERENT"));
            submitCopyMaskTask(record, cfg, req, caller);
            return initial;
        } catch (Throwable t) {
            activeLocalRuns.remove(record.runId());
            if (slotAcquired) runSlots.release();
            artifactAccess.markDispatchFailed(record, t, broadcaster);
            throw t;
        }
    }

    public ApiDtos.CopyMaskResponse runCopyAndMask(String workspaceName, ApiDtos.CopyMaskRequest req) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        authz.enforcePiiSeparationOfDuties(safeWs, cfg, req.masksByTable());
        SdgPrincipal caller = authz.currentPrincipal();
        copyMaskOrchestrator.validateRequest(req);

        List<ExportFormat> formats = RunArtifactAccessHelper.effectiveFormats(req.formats(), req.pluginFormats());
        RunRecord record = artifactAccess.newRunRecord("mask", safeWs, formats, caller);
        quotaService.registerWithQuotaCheck(safeWs, record);
        boolean slotAcquired = false;
        try {
            artifactAccess.acquireRunSlot();
            slotAcquired = true;
            activeLocalRuns.put(record.runId(), record);
            runsStarted.increment();
            JdbcCopyAndMaskRunner.CopyMaskSummary summary = copyMaskOrchestrator.execute(record, cfg, req);
            recordTerminalMetrics(record);
            auditCopyMaskCompleted(caller, safeWs, record.runId(), summary);
            return new ApiDtos.CopyMaskResponse(
                    record.runId(), summary.totalRowsCopied(), summary.totalValuesMasked(),
                    summary.piiLeakChecksFailed(), summary.durationMs(), summary.rowsPerSecond(),
                    summary.parallelismUsed(), summary.fkMode(), summary.rowsByTable(),
                    summary.maskedColumns(), summary.warnings(), record.exportedFiles(), record.bulkLoadReport());
        } catch (Throwable t) {
            if (!record.isTerminal()) artifactAccess.markDispatchFailed(record, t, broadcaster);
            throw t;
        } finally {
            activeLocalRuns.remove(record.runId());
            if (slotAcquired) runSlots.release();
        }
    }

    public void dispatchApprovedRun(
            RunRecord record, DeferredRunPayloadCodec.DeferredEnvelope env, SdgPrincipal approver
    ) throws IOException {
        ProjectConfig cfg = workspaceService.getConfig(record.workspace());
        boolean slotAcquired = false;
        try {
            artifactAccess.acquireRunSlot();
            slotAcquired = true;
            activeLocalRuns.put(record.runId(), record);
            runsStarted.increment();
            if ("GENERATE".equals(env.kind()) && env.generateRequest() != null) {
                ApiDtos.GenerateRequest effectiveReq = env.generateRequest();
                submitGenerationTask(record,
                        RunArtifactAccessHelper.applyGenerationOverrides(cfg, effectiveReq), effectiveReq, approver);
            } else if ("COPY_MASK".equals(env.kind()) && env.copyMaskRequest() != null) {
                submitCopyMaskTask(record, cfg, env.copyMaskRequest(), approver);
            } else {
                throw new IllegalStateException("Invalid deferred run envelope for " + record.runId());
            }
        } catch (Throwable t) {
            activeLocalRuns.remove(record.runId());
            if (slotAcquired) runSlots.release();
            artifactAccess.markDispatchFailed(record, t, broadcaster);
            throw t;
        }
    }

    private void submitGenerationTask(
            RunRecord record, ProjectConfig cfg, ApiDtos.GenerateRequest effectiveReq, SdgPrincipal actor
    ) {
        String reqId = org.slf4j.MDC.get(RequestIdFilter.MDC_KEY);
        virtualExecutor.submit(() -> RunArtifactAccessHelper.runWithRequestId(reqId, () -> {
            try {
                generationOrchestrator.execute(record, cfg, effectiveReq);
                recordTerminalMetrics(record);
                auditStore.record(actor.userId(), actor.email(), "RUN_GENERATE_" + record.status(),
                        record.workspace(), null,
                        Map.of("runId", record.runId(), "rowsEmitted", record.rowsEmitted().get()));
            } finally {
                activeLocalRuns.remove(record.runId());
                runSlots.release();
            }
        }));
    }

    private void submitCopyMaskTask(
            RunRecord record, ProjectConfig cfg, ApiDtos.CopyMaskRequest req, SdgPrincipal actor
    ) {
        String reqId = org.slf4j.MDC.get(RequestIdFilter.MDC_KEY);
        virtualExecutor.submit(() -> RunArtifactAccessHelper.runWithRequestId(reqId, () -> {
            try {
                JdbcCopyAndMaskRunner.CopyMaskSummary summary = copyMaskOrchestrator.execute(record, cfg, req);
                recordTerminalMetrics(record);
                auditCopyMaskCompleted(actor, record.workspace(), record.runId(), summary);
            } catch (RunCancelledException cancelled) {
                if (!"CANCELLED".equals(record.status())) {
                    record.setStatus("CANCELLED");
                    record.setError(null);
                    record.setFinishedAt(Instant.now());
                    runStore.persist(record);
                    broadcaster.complete(record);
                }
                recordTerminalMetrics(record);
                auditStore.record(actor.userId(), actor.email(), "RUN_COPY_MASK_CANCELLED",
                        record.workspace(), null, Map.of("runId", record.runId()));
            } catch (Throwable t) {
                record.setStatus("FAILED");
                record.setFinishedAt(Instant.now());
                record.setError(JdbcSecurityValidator.sanitizeErrorMessage(t.getMessage()));
                runStore.persist(record);
                broadcaster.complete(record);
                recordTerminalMetrics(record);
                auditStore.record(actor.userId(), actor.email(), "RUN_COPY_MASK_FAILED",
                        record.workspace(), null, Map.of("runId", record.runId()));
            } finally {
                activeLocalRuns.remove(record.runId());
                runSlots.release();
            }
        }));
    }

    private void auditCopyMaskCompleted(SdgPrincipal caller, String safeWs, String runId, JdbcCopyAndMaskRunner.CopyMaskSummary s) {
        auditStore.record(caller.userId(), caller.email(), "RUN_COPY_MASK_COMPLETED", safeWs, null, Map.of(
                "runId", runId, "rowsCopied", s.totalRowsCopied(),
                "valuesMasked", s.totalValuesMasked(), "piiLeaksFailed", s.piiLeakChecksFailed()));
    }

    private void recordTerminalMetrics(RunRecord record) {
        switch (record.status()) {
            case "COMPLETED" -> {
                runsCompleted.increment();
                runsRows.increment(Math.max(0L, record.rowsEmitted().get()));
            }
            case "CANCELLED" -> runsCancelled.increment();
            default -> runsFailed.increment();
        }
    }

    private RunRecord requireRun(String runId) {
        return artifactAccess.requireRun(runId);
    }
}
