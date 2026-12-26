package dev.sdg.server;

import dev.sdg.exporters.ExportFormat;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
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
}
