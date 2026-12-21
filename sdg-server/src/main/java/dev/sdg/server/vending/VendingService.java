package dev.sdg.server.vending;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.ContentHashing;
import dev.sdg.server.storage.DistributedLockStore;
import dev.sdg.server.storage.IdempotencyStore;
import dev.sdg.server.storage.RunStore;
import dev.sdg.server.vending.VendingExecutionHelper.FormattedOutput;
import dev.sdg.server.vending.VendingExecutionHelper.ProjectSnapshot;
import dev.sdg.server.vending.VendingModels.*;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Core service facade powering the Phase 4 Test Data Vending API:
 * <ul>
 *   <li>Stateless synchronous mini-graph vending (JSON / SQL / CSV) with optional idempotency keys</li>
 *   <li>Saved reusable vending scenarios with deterministic sequential/random/fixed seed allocation</li>
 *   <li>Atomic, collision-free TTL-leased checkout pools with async virtual-thread replenishment</li>
 *   <li>Optional strictly per-request ephemeral DB seeding &amp; surgical rollback (zero saved passwords)</li>
 * </ul>
 */
@Service
public class VendingService {

    private static final Logger log = LoggerFactory.getLogger(VendingService.class);
    private static final Duration IDEMPOTENCY_TTL = Duration.ofMinutes(5);

    private final WorkspaceService workspaceService;
    private final VendingStore vendingStore;
    private final AuditStore auditStore;
    private final IdempotencyStore idempotencyStore;
    private final AuthorizationService authz;

    private final JsonMapper mapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();
    private final AtomicLong statelessSeedCounter = new AtomicLong(1L);
    private final Counter vendRequestsCounter;

    private final VendingExecutionHelper executionHelper;
    private final VendingPoolLifecycleHelper poolHelper;
    private final VendingLeaseHelper leaseHelper;

    public VendingService(
            WorkspaceService workspaceService,
            VendingStore vendingStore,
            RunStore runStore,
            AuditStore auditStore,
            IdempotencyStore idempotencyStore,
            DistributedLockStore lockStore,
            AuthorizationService authz,
            SdgProperties props,
            ServerSecretService secrets,
            MeterRegistry meters,
            ApplicationEventPublisher eventPublisher
    ) {
        this.workspaceService = workspaceService;
        this.vendingStore = vendingStore;
        this.auditStore = auditStore;
        this.idempotencyStore = idempotencyStore;
        this.authz = authz;

        this.vendRequestsCounter = Counter.builder("sdg.vend.requests")
                .description("Total stateless data vending requests served").register(meters);
        Counter vendCheckoutsCounter = Counter.builder("sdg.vend.checkouts")
                .description("Total scenario pool checkouts served").register(meters);

        this.executionHelper = new VendingExecutionHelper(workspaceService, runStore, props, secrets);
        this.poolHelper = new VendingPoolLifecycleHelper(
                vendingStore, lockStore, authz, meters, mapper, executionHelper);
        this.leaseHelper = new VendingLeaseHelper(
                vendingStore, auditStore, authz, eventPublisher, mapper,
                vendCheckoutsCounter, executionHelper, poolHelper);
    }

    @PreDestroy
    void shutdown() {
        poolHelper.shutdown();
    }

    @Scheduled(fixedDelay = 30_000)
    public void reapExpiredLeases() {
        try {
            int expired = vendingStore.expireOverdueLeases(Instant.now());
            if (expired > 0) {
                log.info("Expired {} overdue vending lease(s)", expired);
            }
            idempotencyStore.purgeExpired(Instant.now());
        } catch (Exception e) {
            log.warn("Error while reaping expired vending leases: {}", e.getMessage());
        }
    }

    /**
     * Generates and returns a fresh, referentially intact mini-graph without creating a lease or run artifact.
     */
    public VendResponse vendStateless(String workspace, VendRequest rawReq, String idempotencyKey) throws IOException {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
        authz.requirePermission(safeWs, Permission.RUN_EXECUTE);
        SdgPrincipal caller = authz.currentPrincipal();
        VendRequest req = rawReq != null ? rawReq : new VendRequest(null, null, null, null, null);

        String cleanKey = IdempotencyStore.normalizeKey(idempotencyKey);
        String idemScope = "vend:" + safeWs;
        String reqHash = cleanKey != null ? ContentHashing.sha256Hex(mapper.writeValueAsString(req)) : null;
        if (cleanKey != null) {
            Optional<IdempotencyStore.StoredResponse> found = idempotencyStore.find(idemScope, cleanKey);
            if (found.isPresent()) {
                IdempotencyStore.StoredResponse stored = found.get();
                if (!MessageDigest.isEqual(
                        stored.requestHash().getBytes(StandardCharsets.UTF_8),
                        reqHash.getBytes(StandardCharsets.UTF_8))) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "Idempotency-Key '" + cleanKey + "' was already used with a different request payload.");
                }
                VendResponse r = mapper.readValue(stored.responseJson(), VendResponse.class);
                vendRequestsCounter.increment();
                return new VendResponse(
                        r.vendId(), r.workspace(), r.seed(), r.durationMs(), r.format(),
                        r.qualityPassed(), r.truncated(), true, r.rowCounts(), r.columns(),
                        r.tables(), r.formattedText(), r.formattedFiles());
            }
        }

        ProjectSnapshot snap = executionHelper.resolveSnapshot(safeWs);
        long seed = req.seed() != null
                ? req.seed()
                : snap.defaultSeed() + statelessSeedCounter.getAndIncrement() * VendingPoolLifecycleHelper.SEED_PRIME_STRIDE;
        int rowsPerTable = Math.clamp(
                req.rowsPerTable() != null ? req.rowsPerTable() : 1,
                1, VendingExecutionHelper.MAX_ROWS_PER_TABLE);
        boolean includeChildren = req.includeChildTables() == null || req.includeChildTables();
        OutputFormat format = req.format() != null ? req.format() : OutputFormat.JSON;
        boolean hasSubsetOverride = req.subsetTables() != null && !req.subsetTables().isEmpty();

        ProjectConfig cfg = executionHelper.prepareVendingConfig(
                snap, seed, rowsPerTable, req.subsetTables(), includeChildren);
        SchemaModel schema = snap.schema();
        GenerationPlan plan = executionHelper.resolvePlan(snap, cfg, hasSubsetOverride);
        VendPayload payload = executionHelper.generatePayload(safeWs, schema, cfg, seed);
        FormattedOutput formatted = executionHelper.formatPayload(schema, cfg, plan, payload, format);

        String vendId = "vnd-" + UUID.randomUUID().toString().substring(0, 12);
        VendResponse response = new VendResponse(
                vendId, safeWs, payload.seed(), payload.durationMs(), format,
                payload.qualityPassed(), payload.truncated(), false, payload.rowCounts(),
                format == OutputFormat.JSON ? payload.columns() : Map.of(),
                format == OutputFormat.JSON ? payload.tables() : Map.of(),
                formatted.text(), formatted.files()
        );

        if (cleanKey != null) {
            idempotencyStore.save(idemScope, cleanKey, reqHash, 200,
                    mapper.writeValueAsString(response), IDEMPOTENCY_TTL);
        }
        vendRequestsCounter.increment();

        auditStore.record(caller.userId(), caller.email(), "VEND_STATELESS", safeWs, null, Map.of(
                "vendId", vendId, "seed", seed, "format", format.name(), "tables", payload.rowCounts().size()
        ));
        return response;
    }

    public List<ScenarioSummary> listScenarios(String workspace) {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
        authz.requirePermission(safeWs, Permission.PROJECT_READ);
        vendingStore.expireOverdueLeases(Instant.now());
        return vendingStore.listScenarios(safeWs).stream()
                .map(s -> new ScenarioSummary(s, vendingStore.countByStatus(s.scenarioId())))
                .toList();
    }

    public ScenarioSummary createScenario(String workspace, SaveScenarioRequest req) throws IOException {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
        authz.requirePermission(safeWs, Permission.PROJECT_EDIT);
        workspaceService.getConfig(safeWs); // verifies workspace exists
        SdgPrincipal caller = authz.currentPrincipal();
        if (req == null) throw new IllegalArgumentException("Scenario payload is required");

        String slug = sanitizeSlug(req.slug() != null && !req.slug().isBlank() ? req.slug() : req.displayName());
        Instant now = Instant.now();
        VendingScenario scenario = buildScenarioRecord(
                "scn-" + UUID.randomUUID().toString().substring(0, 12),
                safeWs, slug, req, 1L, caller.email(), now, now);
        vendingStore.saveScenario(scenario);
        auditStore.record(caller.userId(), caller.email(), "VEND_SCENARIO_CREATE", safeWs, null,
                Map.of("slug", slug, "poolTargetSize", scenario.poolTargetSize()));
        return new ScenarioSummary(scenario, PoolCounts.EMPTY);
    }

    public ScenarioSummary updateScenario(String workspace, String slug, SaveScenarioRequest req) {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
        authz.requirePermission(safeWs, Permission.PROJECT_EDIT);
        SdgPrincipal caller = authz.currentPrincipal();
        if (req == null) throw new IllegalArgumentException("Scenario payload is required");

        VendingScenario existing = poolHelper.requireScenario(safeWs, slug);
        String nextSlug = (req.slug() != null && !req.slug().isBlank()) ? sanitizeSlug(req.slug()) : existing.slug();
        VendingScenario updated = buildScenarioRecord(
                existing.scenarioId(), safeWs, nextSlug, req,
                existing.nextSeedSeq(), existing.createdBy(), existing.createdAt(), Instant.now());
        vendingStore.saveScenario(updated);
        auditStore.record(caller.userId(), caller.email(), "VEND_SCENARIO_UPDATE", safeWs, null,
                Map.of("slug", updated.slug(), "poolTargetSize", updated.poolTargetSize()));
        return new ScenarioSummary(updated, vendingStore.countByStatus(updated.scenarioId()));
    }

    public void deleteScenario(String workspace, String slug) {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
        authz.requirePermission(safeWs, Permission.PROJECT_EDIT);
        SdgPrincipal caller = authz.currentPrincipal();
        VendingScenario existing = poolHelper.requireScenario(safeWs, slug);
        vendingStore.deleteScenario(existing.scenarioId());
        auditStore.record(caller.userId(), caller.email(), "VEND_SCENARIO_DELETE", safeWs, null,
                Map.of("slug", existing.slug()));
    }

    public RefillResponse refillPool(String workspace, String slug, Integer requestedCount) throws IOException {
        return poolHelper.refillPool(workspace, slug, requestedCount);
    }

    /**
     * Atomically reserves one exclusive slice from a scenario's pool (or generates on demand when
     * {@code autoReplenish} is enabled). If {@code req.targetJdbc()} is supplied, seeds the rows into
     * that database and attaches a surgical rollback manifest ID without storing any credentials.
     */
    public CheckoutResponse checkout(
            String workspace, String slug, CheckoutRequest rawReq, String idempotencyKey
    ) throws Exception {
        return leaseHelper.checkout(workspace, slug, rawReq, idempotencyKey);
    }

    public List<LeaseView> listLeases(String workspace, String scenarioSlug, Integer limit) {
        return leaseHelper.listLeases(workspace, scenarioSlug, limit);
    }

    public LeaseView renewLease(String workspace, String leaseId, Integer ttlSeconds) {
        return leaseHelper.renewLease(workspace, leaseId, ttlSeconds);
    }

    public ReleaseResponse releaseLease(String workspace, String leaseId, ReleaseRequest rawReq) throws Exception {
        return leaseHelper.releaseLease(workspace, leaseId, rawReq);
    }

    public void deleteForWorkspace(String workspace) {
        if (workspace != null) {
            String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
            executionHelper.evictSnapshot(safeWs);
            vendingStore.deleteForProject(safeWs);
        }
    }

    private static VendingScenario buildScenarioRecord(
            String id, String projectName, String slug, SaveScenarioRequest req,
            long nextSeedSeq, String createdBy, Instant createdAt, Instant updatedAt
    ) {
        String displayName = (req.displayName() != null && !req.displayName().isBlank())
                ? req.displayName().trim().substring(0, Math.min(req.displayName().trim().length(), 120))
                : slug;
        String desc = (req.description() != null && !req.description().isBlank())
                ? req.description().trim().substring(0, Math.min(req.description().trim().length(), 500))
                : null;
        return new VendingScenario(
                id,
                projectName,
                slug,
                displayName,
                desc,
                req.subsetTables() != null ? List.copyOf(req.subsetTables()) : List.of(),
                req.includeChildren() == null || req.includeChildren(),
                Math.clamp(req.rowsPerTable() != null ? req.rowsPerTable() : 1,
                        1, VendingExecutionHelper.MAX_ROWS_PER_TABLE),
                req.outputFormat() != null ? req.outputFormat() : OutputFormat.JSON,
                req.seedMode() != null ? req.seedMode() : SeedMode.SEQUENTIAL,
                req.fixedSeed(),
                Math.max(1L, nextSeedSeq),
                Math.clamp(req.defaultTtlSeconds() != null ? req.defaultTtlSeconds() : 900,
                        VendingPoolLifecycleHelper.MIN_TTL_SECONDS,
                        VendingPoolLifecycleHelper.MAX_TTL_SECONDS),
                Boolean.TRUE.equals(req.burnAfterUse()),
                Math.clamp(req.poolTargetSize() != null ? req.poolTargetSize() : 0,
                        0, VendingPoolLifecycleHelper.MAX_POOL_TARGET),
                req.autoReplenish() == null || req.autoReplenish(),
                createdBy,
                createdAt,
                updatedAt
        );
    }

    static String sanitizeSlug(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Scenario slug or name is required");
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(Math.min(lower.length(), 64));
        boolean prevDash = true;
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            boolean allowed = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (allowed) {
                if (c == '-' && prevDash) continue;
                sb.append(c);
                prevDash = (c == '-');
            } else if (!prevDash) {
                sb.append('-');
                prevDash = true;
            }
        }
        while (!sb.isEmpty() && sb.charAt(sb.length() - 1) == '-') {
            sb.setLength(sb.length() - 1);
        }
        String cleaned = sb.toString();
        if (cleaned.isEmpty()) {
            throw new IllegalArgumentException("Scenario slug must contain letters or digits");
        }
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }
}
