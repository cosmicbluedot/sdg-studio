package dev.sdg.server;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.server.jobs.RunEventBroadcaster;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.storage.ArtifactStore;
import dev.sdg.server.storage.IdempotencyStore;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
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
import java.util.HexFormat;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/**
 * Package-private helper encapsulating run lookup, run artifact permission checks,
 * metadata stat, range streaming, idempotency replay, and run-slot guards.
 */
final class RunArtifactAccessHelper {

    private static final DateTimeFormatter RUN_ID_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private static final Duration RUN_IDEMPOTENCY_TTL = Duration.ofHours(24);

    private final RunStore runStore;
    private final AuthorizationService authz;
    private final IdempotencyStore idempotencyStore;
    private final SdgProperties props;
    private final JsonMapper mapper;
    private final Semaphore runSlots;

    RunArtifactAccessHelper(
            RunStore runStore,
            AuthorizationService authz,
            IdempotencyStore idempotencyStore,
            SdgProperties props,
            JsonMapper mapper,
            Semaphore runSlots
    ) {
        this.runStore = runStore;
        this.authz = authz;
        this.idempotencyStore = idempotencyStore;
        this.props = props;
        this.mapper = mapper;
        this.runSlots = runSlots;
    }

    RunRecord requireRun(String runId) {
        return runStore.findById(runId)
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
    }

    Path resolveArtifact(String runId, String relativeFile) {
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_READ);
        return runStore.resolveArtifact(runId, relativeFile);
    }

    ArtifactStore.ArtifactMetadata statArtifact(String runId, String relativeFile) throws IOException {
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_READ);
        return runStore.statArtifact(runId, relativeFile);
    }

    ArtifactStore.ArtifactStream openArtifact(String runId, String relativeFile) throws IOException {
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_READ);
        return runStore.openArtifact(runId, relativeFile);
    }

    ArtifactStore.ArtifactStream openArtifactRange(
            String runId, String relativeFile, long startInclusive, long endInclusive
    ) throws IOException {
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_READ);
        return runStore.openArtifactRange(runId, relativeFile, startInclusive, endInclusive);
    }

    void streamRunZip(String runId, OutputStream out) throws IOException {
        RunRecord record = requireRun(runId);
        authz.requirePermission(record.workspace(), Permission.RUN_READ);
        runStore.streamRunZip(runId, out);
    }

    void acquireRunSlot() {
        if (!runSlots.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Maximum concurrent runs (" + props.effectiveMaxConcurrentRuns() + ") reached. Retry once an active run finishes.");
        }
    }

    Optional<ApiDtos.RunStatusResponse> lookupIdempotentRun(String scope, String key, String reqHash) {
        Optional<IdempotencyStore.StoredResponse> found = idempotencyStore.find(scope, key);
        if (found.isEmpty()) return Optional.empty();
        IdempotencyStore.StoredResponse stored = found.get();
        if (!MessageDigest.isEqual(stored.requestHash().getBytes(StandardCharsets.UTF_8), reqHash.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Idempotency-Key '" + key + "' was already used with a different request payload.");
        }
        try {
            ApiDtos.RunStatusResponse cached = mapper.readValue(stored.responseJson(), ApiDtos.RunStatusResponse.class);
            return Optional.of(runStore.findById(cached.runId()).map(RunRecord::toResponse).orElse(cached));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    void saveIdempotentRun(String scope, String cleanKey, String reqHash, ApiDtos.RunStatusResponse initial) {
        if (cleanKey != null) {
            idempotencyStore.save(scope, cleanKey, reqHash, 200, mapper.writeValueAsString(initial), RUN_IDEMPOTENCY_TTL);
        }
    }

    String hashRequest(Object req) {
        String raw;
        try {
            raw = mapper.writeValueAsString(req);
        } catch (Exception e) {
            raw = String.valueOf(req);
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static List<ExportFormat> effectiveFormats(List<ExportFormat> formats) {
        return (formats == null || formats.isEmpty()) ? List.of(ExportFormat.SQL) : List.copyOf(formats);
    }

    static List<ExportFormat> effectiveFormats(List<ExportFormat> formats, List<String> pluginFormats) {
        if ((formats == null || formats.isEmpty())
                && pluginFormats != null
                && pluginFormats.stream().anyMatch(s -> s != null && !s.isBlank())) {
            return List.of();
        }
        return effectiveFormats(formats);
    }

    static String generateReadableRunId(String prefix) {
        return prefix + "-" + RUN_ID_TIME.format(Instant.now()) + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    static void runWithRequestId(String reqId, Runnable task) {
        if (reqId != null && !reqId.isBlank()) {
            MDC.put(RequestIdFilter.MDC_KEY, reqId);
        }
        try {
            task.run();
        } finally {
            MDC.remove(RequestIdFilter.MDC_KEY);
        }
    }

    RunRecord newRunRecord(String prefix, String safeWs, List<ExportFormat> formats, SdgPrincipal caller)
            throws IOException {
        String runId = generateReadableRunId(prefix);
        RunRecord record = new RunRecord(runId, safeWs, formats, runStore.allocateOutputDir(safeWs, runId));
        record.setTriggeredBy(caller.actorLabel());
        record.setRequestedByUserId(caller.userId());
        return record;
    }

    ApiDtos.RunStatusResponse registerPendingApprovalRun(
            String prefix, String safeWs, List<ExportFormat> formats, SdgPrincipal caller, String approvalReason,
            java.util.function.Function<String, String> encoder, String idemScope, String cleanKey, String reqHash,
            dev.sdg.server.storage.AuditStore auditStore, RunEventBroadcaster broadcaster
    ) throws IOException {
        RunRecord record = newRunRecord(prefix, safeWs, formats, caller);
        record.setStatus("APPROVAL_PENDING");
        record.setApprovalRequired(true);
        record.setApprovalReason(approvalReason != null && !approvalReason.isBlank()
                ? approvalReason.trim() : "Four-eyes approval required");
        record.setDeferredRequestJson(encoder.apply(record.runId()));
        runStore.register(record);
        ApiDtos.RunStatusResponse initial = record.toResponse();
        saveIdempotentRun(idemScope, cleanKey, reqHash, initial);
        auditStore.record(caller.userId(), caller.email(), "RUN_APPROVAL_REQUESTED", safeWs, null,
                java.util.Map.of("runId", record.runId(), "formats", formats.toString()));
        broadcaster.broadcast(record);
        return initial;
    }

    static ProjectConfig applyGenerationOverrides(ProjectConfig cfg, ApiDtos.GenerateRequest effectiveReq) {
        if (effectiveReq.seedOverride() != null) cfg.setSeed(effectiveReq.seedOverride());
        if (effectiveReq.workers() != null) cfg.setWorkers(effectiveReq.workers());
        if (effectiveReq.subsetTables() != null && !effectiveReq.subsetTables().isEmpty()) {
            cfg.setSubsetTables(List.copyOf(effectiveReq.subsetTables()));
            if (effectiveReq.includeChildTables() != null) cfg.setIncludeChildTables(effectiveReq.includeChildTables());
        }
        if (effectiveReq.chaosConfig() != null) cfg.setChaos(effectiveReq.chaosConfig());
        return cfg;
    }

    void markDispatchFailed(RunRecord record, Throwable t, RunEventBroadcaster broadcaster) {
        record.setStatus("FAILED");
        record.setFinishedAt(Instant.now());
        record.setError(JdbcSecurityValidator.sanitizeErrorMessage(
                t.getMessage() != null ? t.getMessage() : "Run dispatch failed"));
        runStore.persist(record);
        broadcaster.complete(record);
    }

    CursorPage<ApiDtos.RunStatusResponse> listRunsPage(String workspaceFilter, String cursor, Integer limit) {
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
        java.util.Map<String, Boolean> readCache = new java.util.HashMap<>();
        long totalLong = 0L;
        long allRunsCount = 0L;
        for (java.util.Map.Entry<String, Integer> e : runStore.countRunsByWorkspace().entrySet()) {
            int wsCount = Math.max(0, e.getValue());
            allRunsCount += wsCount;
            if (readCache.computeIfAbsent(e.getKey(), ws -> authz.hasPermission(ws, Permission.RUN_READ))) {
                totalLong += wsCount;
            }
        }
        int total = (int) Math.min(Integer.MAX_VALUE, totalLong);
        if (total == 0 || dbOffset >= allRunsCount) return new CursorPage<>(List.of(), null, false, total);
        java.util.List<ApiDtos.RunStatusResponse> collected = new java.util.ArrayList<>(effLimit + 1);
        int batchSize = Math.clamp(effLimit * 2, 100, CursorPage.MAX_LIMIT);
        long scanOffset = dbOffset;
        long nextDbOffset = dbOffset;
        while (collected.size() <= effLimit && scanOffset < Integer.MAX_VALUE) {
            int effBatch = (int) Math.min(batchSize, (long) Integer.MAX_VALUE - scanOffset);
            java.util.List<RunRecord> batch = runStore.findPage(null, (int) scanOffset, effBatch);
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
}
