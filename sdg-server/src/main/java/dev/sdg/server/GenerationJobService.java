package dev.sdg.server;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.generator.RunCancelledException;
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
import dev.sdg.server.storage.*;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;

/**
 * Facade coordinating asynchronous generation, Copy &amp; Mask migrations, cooperative cancellation,
 * bounded concurrency, persistent {@code Idempotency-Key} replay, heartbeats/stale-run recovery,
 * rollbacks, Micrometer telemetry, and live SSE subscriptions via Java 25 Virtual Threads.
 */
@Service
public class GenerationJobService {

    private static final DateTimeFormatter RUN_ID_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private static final Duration RUN_IDEMPOTENCY_TTL = Duration.ofHours(24);

    private final WorkspaceService workspaceService;
    private final RunStore runStore;
    private final AuditStore auditStore;
    private final IdempotencyStore idempotencyStore;
    private final AuthorizationService authz;
    private final RunEventBroadcaster broadcaster;
    private final GenerationOrchestrator generationOrchestrator;
    private final CopyMaskOrchestrator copyMaskOrchestrator;
    private final SdgProperties props;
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
            WorkspaceService workspaceService,
            RunStore runStore,
            AuditStore auditStore,
            IdempotencyStore idempotencyStore,
            AuthorizationService authz,
            RunEventBroadcaster broadcaster,
            GenerationOrchestrator generationOrchestrator,
            CopyMaskOrchestrator copyMaskOrchestrator,
            SdgProperties props,
            MeterRegistry meters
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
        this.runSlots = new Semaphore(props.effectiveMaxConcurrentRuns());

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
        String reqHash = cleanKey != null ? hashRequest(effectiveReq) : null;
        if (cleanKey != null) {
            Optional<ApiDtos.RunStatusResponse> replay = lookupIdempotentRun(idemScope, cleanKey, reqHash);
            if (replay.isPresent()) return replay.get();
        }

        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        if (effectiveReq.seedOverride() != null) cfg.setSeed(effectiveReq.seedOverride());
        if (effectiveReq.workers() != null) cfg.setWorkers(effectiveReq.workers());
        if (effectiveReq.subsetTables() != null && !effectiveReq.subsetTables().isEmpty()) {
            cfg.setSubsetTables(List.copyOf(effectiveReq.subsetTables()));
            if (effectiveReq.includeChildTables() != null) cfg.setIncludeChildTables(effectiveReq.includeChildTables());
        }
        List<ExportFormat> formats = effectiveFormats(effectiveReq.formats());

        acquireRunSlot();
        String registeredRunId = null;
        try {
            RunRecord record = registerRun("run", safeWs, formats, caller);
            registeredRunId = record.runId();
            ApiDtos.RunStatusResponse initial = record.toResponse();
            saveIdempotentRun(idemScope, cleanKey, reqHash, initial);
            auditStore.record(caller.userId(), caller.email(), "RUN_GENERATE_START", safeWs, null,
                    Map.of("runId", registeredRunId, "formats", formats.toString()));

            String reqId = MDC.get(RequestIdFilter.MDC_KEY);
            virtualExecutor.submit(() -> runWithRequestId(reqId, () -> {
                try {
                    generationOrchestrator.execute(record, cfg, effectiveReq);
                    recordTerminalMetrics(record);
                    auditStore.record(caller.userId(), caller.email(), "RUN_GENERATE_" + record.status(), safeWs, null,
                            Map.of("runId", record.runId(), "rowsEmitted", record.rowsEmitted().get()));
                } finally {
                    activeLocalRuns.remove(record.runId());
                    runSlots.release();
                }
            }));
            return initial;
        } catch (Throwable t) {
            if (registeredRunId != null) activeLocalRuns.remove(registeredRunId);
            runSlots.release();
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
        if ("PENDING".equals(record.status())) {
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
        int effLimit = limit == null ? CursorPage.DEFAULT_LIMIT : Math.clamp(limit, 1, CursorPage.MAX_LIMIT);
        int dbOffset = CursorPage.decodeOffset(cursor);
        if (workspaceFilter != null && !workspaceFilter.isBlank()) {
            String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceFilter);
            authz.requirePermission(safeWs, Permission.RUN_READ);
            return buildSimpleRunsPage(safeWs, dbOffset, effLimit);
        }
        SdgPrincipal caller = authz.currentPrincipalOptional().orElse(null);
        boolean unfilteredAdmin = props.auth().isNone()
                || (caller != null && caller.authMethod() != SdgPrincipal.AuthMethod.API_TOKEN && caller.appAdmin());
        if (unfilteredAdmin) {
            return buildSimpleRunsPage(null, dbOffset, effLimit);
        }
        Map<String, Boolean> readCache = new HashMap<>();
        long totalLong = 0L;
        long allRunsCount = 0L;
        for (Map.Entry<String, Integer> e : runStore.countRunsByWorkspace().entrySet()) {
            int wsCount = Math.max(0, e.getValue());
            allRunsCount += wsCount;
            if (readCache.computeIfAbsent(e.getKey(), ws -> authz.hasPermission(ws, Permission.RUN_READ))) {
                totalLong += wsCount;
            }
        }
        int total = (int) Math.min(Integer.MAX_VALUE, totalLong);
        if (total == 0 || dbOffset >= allRunsCount) return new CursorPage<>(List.of(), null, false, total);
        List<ApiDtos.RunStatusResponse> collected = new ArrayList<>(effLimit + 1);
        int batchSize = Math.clamp(effLimit * 2, 100, CursorPage.MAX_LIMIT);
        long scanOffset = dbOffset;
        long nextDbOffset = dbOffset;
        while (collected.size() <= effLimit && scanOffset < Integer.MAX_VALUE) {
            int effBatch = (int) Math.min(batchSize, (long) Integer.MAX_VALUE - scanOffset);
            List<RunRecord> batch = runStore.findPage(null, (int) scanOffset, effBatch);
            if (batch.isEmpty()) break;
            for (int i = 0; i < batch.size(); i++) {
                RunRecord r = batch.get(i);
                if (readCache.computeIfAbsent(r.workspace(), ws -> authz.hasPermission(ws, Permission.RUN_READ))) {
                    collected.add(r.toResponse());
                    if (collected.size() == effLimit) nextDbOffset = scanOffset + i + 1L;
                    else if (collected.size() > effLimit) break;
                }
            }
            if (batch.size() < effBatch) break;
            scanOffset += batch.size();
        }
        boolean hasMore = collected.size() > effLimit && nextDbOffset <= Integer.MAX_VALUE;
        List<ApiDtos.RunStatusResponse> page = hasMore ? List.copyOf(collected.subList(0, effLimit)) : List.copyOf(collected);
        int safeNextOffset = (int) Math.clamp(nextDbOffset, 0L, Integer.MAX_VALUE);
        return new CursorPage<>(page, hasMore ? CursorPage.encodeOffset(safeNextOffset) : null, hasMore, total);
    }

    private CursorPage<ApiDtos.RunStatusResponse> buildSimpleRunsPage(String safeWs, int offset, int limit) {
        int total = runStore.countRuns(safeWs);
        if (offset >= total) return new CursorPage<>(List.of(), null, false, total);
        List<ApiDtos.RunStatusResponse> page = runStore.findPage(safeWs, offset, limit).stream()
                .map(RunRecord::toResponse).toList();
        int nextOffset = (int) Math.min(total, (long) offset + page.size());
        boolean hasMore = nextOffset < total && !page.isEmpty();
        return new CursorPage<>(page, hasMore ? CursorPage.encodeOffset(nextOffset) : null, hasMore, total);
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
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_READ);
        return runStore.resolveArtifact(runId, relativeFile);
    }

    public ArtifactStore.ArtifactStream openArtifact(String runId, String relativeFile) throws IOException {
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_READ);
        return runStore.openArtifact(runId, relativeFile);
    }

    public ArtifactStore.ArtifactStream openArtifactRange(
            String runId, String relativeFile, long startInclusive, long endInclusive
    ) throws IOException {
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_READ);
        return runStore.openArtifactRange(runId, relativeFile, startInclusive, endInclusive);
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
        String reqHash = cleanKey != null ? hashRequest(req) : null;
        if (cleanKey != null) {
            Optional<ApiDtos.RunStatusResponse> replay = lookupIdempotentRun(idemScope, cleanKey, reqHash);
            if (replay.isPresent()) return replay.get();
        }

        List<ExportFormat> formats = effectiveFormats(req.formats());
        acquireRunSlot();
        String registeredRunId = null;
        try {
            RunRecord record = registerRun("mask", safeWs, formats, caller);
            registeredRunId = record.runId();
            ApiDtos.RunStatusResponse initial = record.toResponse();
            saveIdempotentRun(idemScope, cleanKey, reqHash, initial);
            auditStore.record(caller.userId(), caller.email(), "RUN_COPY_MASK_START", safeWs, null, Map.of(
                    "runId", registeredRunId,
                    "fkMode", req.fkMode() != null ? req.fkMode().name() : "FK_COHERENT"));

            String reqId = MDC.get(RequestIdFilter.MDC_KEY);
            virtualExecutor.submit(() -> runWithRequestId(reqId, () -> {
                try {
                    JdbcCopyAndMaskRunner.CopyMaskSummary summary = copyMaskOrchestrator.execute(record, cfg, req);
                    recordTerminalMetrics(record);
                    auditCopyMaskCompleted(caller, safeWs, record.runId(), summary);
                } catch (RunCancelledException cancelled) {
                    if (!"CANCELLED".equals(record.status())) {
                        record.setStatus("CANCELLED");
                        record.setError(null);
                        record.setFinishedAt(Instant.now());
                        runStore.persist(record);
                        broadcaster.complete(record);
                    }
                    recordTerminalMetrics(record);
                    auditStore.record(caller.userId(), caller.email(), "RUN_COPY_MASK_CANCELLED", safeWs, null,
                            Map.of("runId", record.runId()));
                } catch (Throwable t) {
                    record.setStatus("FAILED");
                    record.setFinishedAt(Instant.now());
                    record.setError(JdbcSecurityValidator.sanitizeErrorMessage(t.getMessage()));
                    runStore.persist(record);
                    broadcaster.complete(record);
                    recordTerminalMetrics(record);
                    auditStore.record(caller.userId(), caller.email(), "RUN_COPY_MASK_FAILED", safeWs, null,
                            Map.of("runId", record.runId()));
                } finally {
                    activeLocalRuns.remove(record.runId());
                    runSlots.release();
                }
            }));
            return initial;
        } catch (Throwable t) {
            if (registeredRunId != null) activeLocalRuns.remove(registeredRunId);
            runSlots.release();
            throw t;
        }
    }

    public ApiDtos.CopyMaskResponse runCopyAndMask(String workspaceName, ApiDtos.CopyMaskRequest req) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        authz.enforcePiiSeparationOfDuties(safeWs, cfg, req.masksByTable());
        SdgPrincipal caller = authz.currentPrincipal();
        copyMaskOrchestrator.validateRequest(req);

        List<ExportFormat> formats = effectiveFormats(req.formats());
        acquireRunSlot();
        RunRecord record = null;
        try {
            record = registerRun("mask", safeWs, formats, caller);
            JdbcCopyAndMaskRunner.CopyMaskSummary summary = copyMaskOrchestrator.execute(record, cfg, req);
            recordTerminalMetrics(record);
            auditCopyMaskCompleted(caller, safeWs, record.runId(), summary);
            return new ApiDtos.CopyMaskResponse(
                    record.runId(), summary.totalRowsCopied(), summary.totalValuesMasked(),
                    summary.piiLeakChecksFailed(), summary.durationMs(), summary.rowsPerSecond(),
                    summary.parallelismUsed(), summary.fkMode(), summary.rowsByTable(),
                    summary.maskedColumns(), summary.warnings(), record.exportedFiles(), record.bulkLoadReport());
        } finally {
            if (record != null) activeLocalRuns.remove(record.runId());
            runSlots.release();
        }
    }

    private RunRecord registerRun(String prefix, String safeWs, List<ExportFormat> formats, SdgPrincipal caller) throws IOException {
        String runId = generateReadableRunId(prefix);
        RunRecord record = new RunRecord(runId, safeWs, formats, runStore.allocateOutputDir(safeWs, runId));
        record.setTriggeredBy(caller.actorLabel());
        runStore.register(record);
        activeLocalRuns.put(runId, record);
        runsStarted.increment();
        return record;
    }

    private void saveIdempotentRun(String scope, String cleanKey, String reqHash, ApiDtos.RunStatusResponse initial) {
        if (cleanKey != null) {
            idempotencyStore.save(scope, cleanKey, reqHash, 200, mapper.writeValueAsString(initial), RUN_IDEMPOTENCY_TTL);
        }
    }

    private void auditCopyMaskCompleted(SdgPrincipal caller, String safeWs, String runId, JdbcCopyAndMaskRunner.CopyMaskSummary s) {
        auditStore.record(caller.userId(), caller.email(), "RUN_COPY_MASK_COMPLETED", safeWs, null, Map.of(
                "runId", runId, "rowsCopied", s.totalRowsCopied(),
                "valuesMasked", s.totalValuesMasked(), "piiLeaksFailed", s.piiLeakChecksFailed()));
    }

    private static List<ExportFormat> effectiveFormats(List<ExportFormat> formats) {
        return (formats == null || formats.isEmpty()) ? List.of(ExportFormat.SQL) : List.copyOf(formats);
    }

    private void acquireRunSlot() {
        if (!runSlots.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Maximum concurrent runs (" + props.effectiveMaxConcurrentRuns() + ") reached. Retry once an active run finishes.");
        }
    }

    private Optional<ApiDtos.RunStatusResponse> lookupIdempotentRun(String scope, String key, String reqHash) {
        Optional<IdempotencyStore.StoredResponse> found = idempotencyStore.find(scope, key);
        if (found.isEmpty()) return Optional.empty();
        IdempotencyStore.StoredResponse stored = found.get();
        if (!MessageDigest.isEqual(stored.requestHash().getBytes(StandardCharsets.UTF_8), reqHash.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Idempotency-Key '" + key + "' was already used with a different request payload.");
        }
        try {
            ApiDtos.RunStatusResponse cached = mapper.readValue(stored.responseJson(), ApiDtos.RunStatusResponse.class);
            // Return latest authoritative run record if it still exists in the store
            return Optional.of(runStore.findById(cached.runId()).map(RunRecord::toResponse).orElse(cached));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private String hashRequest(Object req) {
        try {
            return ContentHashing.sha256Hex(mapper.writeValueAsString(req));
        } catch (Exception e) {
            return ContentHashing.sha256Hex(String.valueOf(req));
        }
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

    private static String generateReadableRunId(String prefix) {
        return prefix + "-" + RUN_ID_TIME.format(Instant.now()) + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    private static void runWithRequestId(String reqId, Runnable task) {
        if (reqId != null && !reqId.isBlank()) MDC.put(RequestIdFilter.MDC_KEY, reqId);
        try { task.run(); } finally { MDC.remove(RequestIdFilter.MDC_KEY); }
    }

    private RunRecord requireRun(String runId) {
        return runStore.findById(runId)
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
    }
}
