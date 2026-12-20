package dev.sdg.server.vending;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.*;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.safety.ProductionGuard;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.*;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.ContentHashing;
import dev.sdg.server.storage.DistributedLockStore;
import dev.sdg.server.storage.IdempotencyStore;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import dev.sdg.server.vending.VendingModels.*;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Core service powering the Phase 4 Test Data Vending API:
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
    private static final long SEED_PRIME_STRIDE = 1_000_003L;
    private static final int MAX_ROWS_PER_TABLE = 1_000;
    private static final int MAX_TOTAL_PAYLOAD_ROWS = 10_000;
    private static final int MAX_POOL_TARGET = 200;
    private static final int MIN_TTL_SECONDS = 30;
    private static final int MAX_TTL_SECONDS = 86_400;
    private static final int SNAPSHOT_CACHE_MAX = 128;
    private static final Duration IDEMPOTENCY_TTL = Duration.ofMinutes(5);
    private static final Duration REFILL_LOCK_TTL = Duration.ofSeconds(60);
    private static final DateTimeFormatter RUN_ID_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private record FormattedOutput(String text, Map<String, String> files) {}

    private record ProjectSnapshot(
            int version,
            long schemaEpoch,
            String rawYaml,
            long defaultSeed,
            SchemaModel schema,
            GenerationPlan defaultPlan
    ) {}

    private final WorkspaceService workspaceService;
    private final VendingStore vendingStore;
    private final RunStore runStore;
    private final AuditStore auditStore;
    private final IdempotencyStore idempotencyStore;
    private final DistributedLockStore lockStore;
    private final AuthorizationService authz;
    private final SdgProperties props;
    private final dev.sdg.server.security.ServerSecretService secrets;
    private final MeterRegistry meters;
    private final org.springframework.context.ApplicationEventPublisher eventPublisher;
    private final String instanceId = "node-" + UUID.randomUUID().toString().substring(0, 12);
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();
    private final DependencyPlanner planner = new DependencyPlanner();
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();
    private final JsonMapper mapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();
    private final AtomicLong statelessSeedCounter = new AtomicLong(1L);
    private final ConcurrentHashMap<String, ProjectSnapshot> snapshotCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> poolDepthGauges = new ConcurrentHashMap<>();
    private final ExecutorService refillExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final Counter vendRequestsCounter;
    private final Counter vendCheckoutsCounter;

    public VendingService(
            WorkspaceService workspaceService,
            VendingStore vendingStore,
            RunStore runStore,
            AuditStore auditStore,
            IdempotencyStore idempotencyStore,
            DistributedLockStore lockStore,
            AuthorizationService authz,
            SdgProperties props,
            dev.sdg.server.security.ServerSecretService secrets,
            MeterRegistry meters,
            org.springframework.context.ApplicationEventPublisher eventPublisher
    ) {
        this.workspaceService = workspaceService;
        this.vendingStore = vendingStore;
        this.runStore = runStore;
        this.auditStore = auditStore;
        this.idempotencyStore = idempotencyStore;
        this.lockStore = lockStore;
        this.authz = authz;
        this.props = props;
        this.secrets = secrets;
        this.meters = meters;
        this.eventPublisher = eventPublisher;
        this.vendRequestsCounter = Counter.builder("sdg.vend.requests")
                .description("Total stateless data vending requests served").register(meters);
        this.vendCheckoutsCounter = Counter.builder("sdg.vend.checkouts")
                .description("Total scenario pool checkouts served").register(meters);
    }

    @PreDestroy
    void shutdown() {
        refillExecutor.close();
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
                if (!stored.requestHash().equals(reqHash)) {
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

        ProjectSnapshot snap = resolveSnapshot(safeWs);
        long seed = req.seed() != null
                ? req.seed()
                : snap.defaultSeed() + statelessSeedCounter.getAndIncrement() * SEED_PRIME_STRIDE;
        int rowsPerTable = Math.clamp(req.rowsPerTable() != null ? req.rowsPerTable() : 1, 1, MAX_ROWS_PER_TABLE);
        boolean includeChildren = req.includeChildTables() == null || req.includeChildTables();
        OutputFormat format = req.format() != null ? req.format() : OutputFormat.JSON;
        boolean hasSubsetOverride = req.subsetTables() != null && !req.subsetTables().isEmpty();

        ProjectConfig cfg = prepareVendingConfig(snap, seed, rowsPerTable, req.subsetTables(), includeChildren);
        SchemaModel schema = snap.schema();
        GenerationPlan plan = hasSubsetOverride ? planner.plan(schema, cfg) : snap.defaultPlan();
        VendPayload payload = generatePayload(safeWs, schema, cfg, seed);
        FormattedOutput formatted = formatPayload(schema, cfg, plan, payload, format);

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

        VendingScenario existing = requireScenario(safeWs, slug);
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
        VendingScenario existing = requireScenario(safeWs, slug);
        vendingStore.deleteScenario(existing.scenarioId());
        auditStore.record(caller.userId(), caller.email(), "VEND_SCENARIO_DELETE", safeWs, null,
                Map.of("slug", existing.slug()));
    }

    public RefillResponse refillPool(String workspace, String slug, Integer requestedCount) throws IOException {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
        authz.requirePermission(safeWs, Permission.RUN_EXECUTE);
        vendingStore.expireOverdueLeases(Instant.now());
        VendingScenario scenario = requireScenario(safeWs, slug);
        PoolCounts before = vendingStore.countByStatus(scenario.scenarioId());
        int needed = requestedCount != null
                ? Math.clamp(requestedCount, 1, MAX_POOL_TARGET)
                : Math.max(0, scenario.poolTargetSize() - before.available());
        int maxAdd = Math.max(0, MAX_POOL_TARGET - before.available());
        int toAdd = Math.min(needed, maxAdd);
        int added = generateIntoPool(scenario, toAdd);
        return new RefillResponse(scenario.slug(), added, vendingStore.countByStatus(scenario.scenarioId()));
    }

    /**
     * Atomically reserves one exclusive slice from a scenario's pool (or generates on demand when
     * {@code autoReplenish} is enabled). If {@code req.targetJdbc()} is supplied, seeds the rows into
     * that database and attaches a surgical rollback manifest ID without storing any credentials.
     */
    public CheckoutResponse checkout(
            String workspace, String slug, CheckoutRequest rawReq, String idempotencyKey
    ) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
        authz.requirePermission(safeWs, Permission.RUN_EXECUTE);
        SdgPrincipal caller = authz.currentPrincipal();
        CheckoutRequest req = rawReq != null ? rawReq : new CheckoutRequest(null, null, null, null);
        vendingStore.expireOverdueLeases(Instant.now());
        VendingScenario scenario = requireScenario(safeWs, slug);

        OutputFormat format = req.format() != null ? req.format() : scenario.outputFormat();
        String cleanKey = normalizeIdempotencyKey(idempotencyKey);
        if (cleanKey != null) {
            Optional<StoredLease> existing = vendingStore.findActiveByIdempotencyKey(scenario.scenarioId(), cleanKey);
            if (existing.isPresent()) {
                StoredLease lease = existing.get();
                VendPayload payload = mapper.readValue(lease.payloadJson(), VendPayload.class);
                ProjectSnapshot snap = resolveSnapshot(safeWs);
                ProjectConfig cfg = configLoader.parseYaml(snap.rawYaml());
                FormattedOutput formatted = formatPayload(snap.schema(), cfg, snap.defaultPlan(), payload, format);
                vendCheckoutsCounter.increment();
                return toCheckoutResponse(lease, scenario.slug(), true, true, format, payload, formatted);
            }
        }

        String holder = (req.holder() != null && !req.holder().isBlank())
                ? req.holder().trim().substring(0, Math.min(req.holder().trim().length(), 120))
                : caller.actorLabel();
        int ttlSec = Math.clamp(
                req.ttlSeconds() != null ? req.ttlSeconds() : scenario.defaultTtlSeconds(),
                MIN_TTL_SECONDS, MAX_TTL_SECONDS);
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(ttlSec);

        // Validate ephemeral target JDBC before claiming from pool so invalid URLs don't consume items
        EphemeralJdbcTarget targetJdbc = req.targetJdbc();
        boolean seedToDb = targetJdbc != null && targetJdbc.jdbcUrl() != null && !targetJdbc.jdbcUrl().isBlank();
        if (seedToDb) {
            JdbcSecurityValidator.validateJdbcUrl(targetJdbc.jdbcUrl());
            if (Boolean.TRUE.equals(targetJdbc.allowLocalInfile()) && !props.isMysqlLocalInfileAllowed()) {
                throw new SecurityException(
                        "MySQL LOAD DATA LOCAL INFILE is disabled by server policy (set SDG_ALLOW_MYSQL_LOCAL_INFILE=true to enable).");
            }
        }

        Optional<StoredLease> claimedOpt = vendingStore.claimNextAvailable(
                scenario.scenarioId(), holder, now, expiresAt, cleanKey);

        ProjectSnapshot snap = resolveSnapshot(safeWs);
        SchemaModel schema = snap.schema();
        boolean hasSubsetOverride = scenario.subsetTables() != null && !scenario.subsetTables().isEmpty();
        ProjectConfig cfg;
        StoredLease lease;
        VendPayload payload;
        boolean fromPool;

        if (claimedOpt.isPresent()) {
            lease = claimedOpt.get();
            payload = mapper.readValue(lease.payloadJson(), VendPayload.class);
            cfg = prepareVendingConfig(snap, lease.seed(), scenario.rowsPerTable(),
                    scenario.subsetTables(), scenario.includeChildren());
            fromPool = true;
        } else {
            if (!scenario.autoReplenish()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Vending pool for scenario '" + scenario.slug() + "' is empty and auto-replenish is disabled");
            }
            long seed = nextSeedForScenario(scenario, snap.defaultSeed());
            cfg = prepareVendingConfig(snap, seed, scenario.rowsPerTable(),
                    scenario.subsetTables(), scenario.includeChildren());
            payload = generatePayload(safeWs, schema, cfg, seed);
            lease = new StoredLease(
                    "lse-" + UUID.randomUUID().toString().substring(0, 12),
                    scenario.scenarioId(), safeWs, LeaseStatus.CHECKED_OUT,
                    seed, mapper.writeValueAsString(payload), payload.rowCounts(),
                    holder, cleanKey, null, now, now, expiresAt);
            vendingStore.insertLease(lease);
            fromPool = false;
        }

        if (seedToDb) {
            try {
                String manifestRunId = seedPayloadToTargetDb(safeWs, schema, cfg, payload, targetJdbc, caller.actorLabel());
                lease = new StoredLease(
                        lease.leaseId(), lease.scenarioId(), lease.projectName(), lease.status(),
                        lease.seed(), lease.payloadJson(), lease.rowCounts(), lease.holder(),
                        lease.idempotencyKey(), manifestRunId, lease.createdAt(),
                        lease.checkedOutAt(), lease.expiresAt());
                vendingStore.updateLease(lease);
            } catch (Exception e) {
                if (fromPool) {
                    vendingStore.updateLease(new StoredLease(
                            lease.leaseId(), lease.scenarioId(), lease.projectName(), LeaseStatus.AVAILABLE,
                            lease.seed(), lease.payloadJson(), lease.rowCounts(), null, null, null,
                            lease.createdAt(), null, null));
                } else {
                    vendingStore.deleteLease(lease.leaseId());
                }
                throw e;
            }
        }

        updatePoolDepthGauge(scenario);
        vendCheckoutsCounter.increment();
        triggerAsyncReplenishIfNeeded(scenario);

        auditStore.record(caller.userId(), caller.email(), "VEND_CHECKOUT", safeWs, null, Map.of(
                "slug", scenario.slug(),
                "leaseId", lease.leaseId(),
                "holder", holder,
                "servedFromPool", fromPool,
                "seededToDb", seedToDb
        ));

        GenerationPlan plan = hasSubsetOverride ? planner.plan(schema, cfg) : snap.defaultPlan();
        FormattedOutput formatted = formatPayload(schema, cfg, plan, payload, format);
        return toCheckoutResponse(lease, scenario.slug(), false, fromPool, format, payload, formatted);
    }

    public List<LeaseView> listLeases(String workspace, String scenarioSlug, Integer limit) {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
        authz.requirePermission(safeWs, Permission.PROJECT_READ);
        vendingStore.expireOverdueLeases(Instant.now());

        String scenarioId = null;
        if (scenarioSlug != null && !scenarioSlug.isBlank()) {
            scenarioId = requireScenario(safeWs, scenarioSlug).scenarioId();
        }
        Map<String, String> slugById = new HashMap<>();
        for (VendingScenario s : vendingStore.listScenarios(safeWs)) {
            slugById.put(s.scenarioId(), s.slug());
        }
        return vendingStore.listLeases(safeWs, scenarioId, limit != null ? limit : 100).stream()
                .map(l -> l.toView(slugById.getOrDefault(l.scenarioId(), "unknown")))
                .toList();
    }

    public LeaseView renewLease(String workspace, String leaseId, Integer ttlSeconds) {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
        authz.requirePermission(safeWs, Permission.RUN_EXECUTE);
        StoredLease lease = requireLease(safeWs, leaseId);
        if (lease.status() != LeaseStatus.CHECKED_OUT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Only CHECKED_OUT leases can be renewed (current status: " + lease.status() + ")");
        }
        VendingScenario scenario = vendingStore.findScenarioById(lease.scenarioId()).orElse(null);
        int ttl = Math.clamp(
                ttlSeconds != null ? ttlSeconds : (scenario != null ? scenario.defaultTtlSeconds() : 900),
                MIN_TTL_SECONDS, MAX_TTL_SECONDS);
        StoredLease renewed = new StoredLease(
                lease.leaseId(), lease.scenarioId(), lease.projectName(), lease.status(),
                lease.seed(), lease.payloadJson(), lease.rowCounts(), lease.holder(),
                lease.idempotencyKey(), lease.manifestRunId(), lease.createdAt(),
                lease.checkedOutAt(), Instant.now().plusSeconds(ttl));
        vendingStore.updateLease(renewed);
        return renewed.toView(scenario != null ? scenario.slug() : "unknown");
    }

    public ReleaseResponse releaseLease(String workspace, String leaseId, ReleaseRequest rawReq) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
        authz.requirePermission(safeWs, Permission.RUN_EXECUTE);
        SdgPrincipal caller = authz.currentPrincipal();
        ReleaseRequest req = rawReq != null ? rawReq : new ReleaseRequest(null, null, null);

        StoredLease lease = requireLease(safeWs, leaseId);
        VendingScenario scenario = vendingStore.findScenarioById(lease.scenarioId()).orElse(null);
        String slug = scenario != null ? scenario.slug() : "unknown";

        if (lease.status() == LeaseStatus.AVAILABLE || lease.status() == LeaseStatus.CONSUMED) {
            return new ReleaseResponse(lease.toView(slug), 0L, "Lease is already " + lease.status());
        }

        long rolledBack = 0L;
        String message;
        StoredLease next;

        if (lease.manifestRunId() != null) {
            EphemeralJdbcTarget target = req.targetJdbc();
            if (target != null && target.jdbcUrl() != null && !target.jdbcUrl().isBlank()) {
                JdbcSecurityValidator.validateJdbcUrl(target.jdbcUrl());
                rolledBack = rollbackVendedRun(lease.manifestRunId(), target);
                next = new StoredLease(lease.leaseId(), lease.scenarioId(), lease.projectName(),
                        LeaseStatus.CONSUMED, lease.seed(), lease.payloadJson(), lease.rowCounts(),
                        lease.holder(), null, lease.manifestRunId(), lease.createdAt(),
                        lease.checkedOutAt(), Instant.now());
                message = "Rolled back " + rolledBack + " row(s) via surgical manifest " + lease.manifestRunId()
                        + " and marked lease CONSUMED.";
            } else if (Boolean.TRUE.equals(req.skipRollback())) {
                next = new StoredLease(lease.leaseId(), lease.scenarioId(), lease.projectName(),
                        LeaseStatus.CONSUMED, lease.seed(), lease.payloadJson(), lease.rowCounts(),
                        lease.holder(), null, lease.manifestRunId(), lease.createdAt(),
                        lease.checkedOutAt(), Instant.now());
                message = "Marked lease CONSUMED without DB rollback (manifest " + lease.manifestRunId() + " remains available).";
            } else {
                next = new StoredLease(lease.leaseId(), lease.scenarioId(), lease.projectName(),
                        LeaseStatus.EXPIRED_PENDING_ROLLBACK, lease.seed(), lease.payloadJson(), lease.rowCounts(),
                        lease.holder(), null, lease.manifestRunId(), lease.createdAt(),
                        lease.checkedOutAt(), Instant.now());
                message = "DB-seeded lease flagged EXPIRED_PENDING_ROLLBACK (supply targetJdbc to roll back, pass skipRollback=true, or roll back run "
                        + lease.manifestRunId() + " in Generate & Runs).";
            }
        } else if (Boolean.TRUE.equals(req.burn()) || (scenario != null && scenario.burnAfterUse())) {
            next = new StoredLease(lease.leaseId(), lease.scenarioId(), lease.projectName(),
                    LeaseStatus.CONSUMED, lease.seed(), lease.payloadJson(), lease.rowCounts(),
                    lease.holder(), null, null, lease.createdAt(), lease.checkedOutAt(), Instant.now());
            message = "Lease burned (CONSUMED) and will not be re-vended.";
        } else {
            next = new StoredLease(lease.leaseId(), lease.scenarioId(), lease.projectName(),
                    LeaseStatus.AVAILABLE, lease.seed(), lease.payloadJson(), lease.rowCounts(),
                    null, null, null, lease.createdAt(), null, null);
            message = "Lease returned to pool (AVAILABLE).";
        }

        vendingStore.updateLease(next);
        if (scenario != null) {
            updatePoolDepthGauge(scenario);
            triggerAsyncReplenishIfNeeded(scenario);
        }
        auditStore.record(caller.userId(), caller.email(), "VEND_RELEASE", safeWs, null, Map.of(
                "leaseId", leaseId, "status", next.status().name(), "rolledBackRows", rolledBack
        ));
        if (next.status() == LeaseStatus.EXPIRED_PENDING_ROLLBACK && eventPublisher != null) {
            eventPublisher.publishEvent(new dev.sdg.server.webhooks.SdgDomainEvent(
                    dev.sdg.server.webhooks.WebhookModels.EVENT_LEASE_EXPIRED_ROLLBACK,
                    safeWs,
                    Map.of("leaseId", leaseId, "scenarioSlug", slug != null ? slug : "",
                            "manifestRunId", lease.manifestRunId() != null ? lease.manifestRunId() : "")
            ));
        }
        return new ReleaseResponse(next.toView(slug), rolledBack, message);
    }

    public void deleteForWorkspace(String workspace) {
        if (workspace != null) {
            String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
            snapshotCache.remove(safeWs);
            vendingStore.deleteForProject(safeWs);
        }
    }

    private void triggerAsyncReplenishIfNeeded(VendingScenario scenario) {
        if (!scenario.autoReplenish() || scenario.poolTargetSize() <= 0) return;
        String lockKey = "vend-refill:" + scenario.scenarioId();
        if (!lockStore.tryAcquire(lockKey, instanceId, REFILL_LOCK_TTL)) return;
        SecurityContext callerCtx = SecurityContextHolder.getContext();
        SecurityContext detachedCtx = SecurityContextHolder.createEmptyContext();
        if (callerCtx != null) detachedCtx.setAuthentication(callerCtx.getAuthentication());
        refillExecutor.submit(() -> {
            SecurityContextHolder.setContext(detachedCtx);
            try {
                VendingScenario fresh = vendingStore.findScenarioById(scenario.scenarioId()).orElse(null);
                if (fresh == null || !fresh.autoReplenish() || fresh.poolTargetSize() <= 0) return;
                PoolCounts counts = vendingStore.countByStatus(fresh.scenarioId());
                int deficit = fresh.poolTargetSize() - counts.available();
                if (deficit > 0) {
                    generateIntoPool(fresh, deficit);
                }
                updatePoolDepthGauge(fresh);
            } catch (Exception e) {
                log.warn("Async pool refill failed for scenario {}: {}", scenario.slug(), e.getMessage());
            } finally {
                SecurityContextHolder.clearContext();
                lockStore.release(lockKey, instanceId);
            }
        });
    }

    private int generateIntoPool(VendingScenario scenario, int count) throws IOException {
        if (count <= 0) return 0;
        ProjectSnapshot snap = resolveSnapshot(scenario.projectName());
        SchemaModel schema = snap.schema();
        long firstSeq = scenario.seedMode() == SeedMode.SEQUENTIAL
                ? vendingStore.allocateSeedSequence(scenario.scenarioId(), count)
                : 0L;
        int added = 0;
        for (int i = 0; i < count; i++) {
            long seed = switch (scenario.seedMode()) {
                case SEQUENTIAL -> snap.defaultSeed() + (firstSeq + i) * SEED_PRIME_STRIDE;
                case RANDOM -> ThreadLocalRandom.current().nextLong(1L, Long.MAX_VALUE / 4);
                case FIXED -> scenario.fixedSeed() != null ? scenario.fixedSeed() : snap.defaultSeed();
            };
            ProjectConfig cfg = prepareVendingConfig(snap, seed,
                    scenario.rowsPerTable(), scenario.subsetTables(), scenario.includeChildren());
            VendPayload payload = generatePayload(scenario.projectName(), schema, cfg, seed);
            StoredLease item = new StoredLease(
                    "lse-" + UUID.randomUUID().toString().substring(0, 12),
                    scenario.scenarioId(), scenario.projectName(), LeaseStatus.AVAILABLE,
                    seed, mapper.writeValueAsString(payload), payload.rowCounts(),
                    null, null, null, Instant.now(), null, null);
            vendingStore.insertLease(item);
            added++;
        }
        updatePoolDepthGauge(scenario);
        return added;
    }

    private long nextSeedForScenario(VendingScenario scenario, long baseSeed) {
        return switch (scenario.seedMode()) {
            case SEQUENTIAL -> baseSeed + vendingStore.allocateSeedSequence(scenario.scenarioId(), 1) * SEED_PRIME_STRIDE;
            case RANDOM -> ThreadLocalRandom.current().nextLong(1L, Long.MAX_VALUE / 4);
            case FIXED -> scenario.fixedSeed() != null ? scenario.fixedSeed() : baseSeed;
        };
    }

    private ProjectSnapshot resolveSnapshot(String safeWs) throws IOException {
        int version = workspaceService.getVersion(safeWs);
        long epoch = workspaceService.getSchemaEpoch(safeWs);
        ProjectSnapshot cached = snapshotCache.get(safeWs);
        if (cached != null && cached.version() == version && cached.schemaEpoch() == epoch) {
            return cached;
        }
        String rawYaml = workspaceService.getConfigYaml(safeWs);
        ProjectConfig baseCfg = configLoader.parseYaml(rawYaml);
        SchemaModel schema = workspaceService.resolveSchema(safeWs, baseCfg);
        GenerationPlan defaultPlan = planner.plan(schema, baseCfg);
        ProjectSnapshot fresh = new ProjectSnapshot(
                version, epoch, rawYaml, baseCfg.getSeed(), schema, defaultPlan);
        if (snapshotCache.size() >= SNAPSHOT_CACHE_MAX) {
            snapshotCache.clear();
        }
        snapshotCache.put(safeWs, fresh);
        return fresh;
    }

    private ProjectConfig prepareVendingConfig(
            ProjectSnapshot snap, long seed, int rowsPerTable,
            List<String> subsetTables, boolean includeChildren
    ) throws IOException {
        ProjectConfig cfg = configLoader.parseYaml(snap.rawYaml());
        cfg.setSeed(seed);
        cfg.setDefaultRows(rowsPerTable);
        if (subsetTables != null && !subsetTables.isEmpty()) {
            cfg.setSubsetTables(List.copyOf(subsetTables));
            cfg.setIncludeChildTables(includeChildren);
        }
        for (TableDef t : snap.schema().allTables()) {
            var tc = cfg.findTableConfig(t.id()).orElse(null);
            if (tc != null && tc.getRows() != null && tc.getRows() > rowsPerTable) {
                tc.setRows(rowsPerTable);
            }
        }
        return cfg;
    }

    private void updatePoolDepthGauge(VendingScenario scenario) {
        try {
            int available = vendingStore.countByStatus(scenario.scenarioId()).available();
            String gaugeKey = scenario.projectName() + ":" + scenario.slug();
            AtomicInteger holder = poolDepthGauges.computeIfAbsent(gaugeKey, _ -> {
                AtomicInteger ref = new AtomicInteger(available);
                Gauge.builder("sdg.vend.pool.available", ref, AtomicInteger::get)
                        .description("Available pre-generated slices in a vending scenario pool")
                        .tag("project", scenario.projectName())
                        .tag("scenario", scenario.slug())
                        .register(meters);
                return ref;
            });
            holder.set(available);
        } catch (Exception ignored) {
            // telemetry must never fail a vending operation
        }
    }

    private VendPayload generatePayload(String safeWs, SchemaModel schema, ProjectConfig cfg, long seed) throws IOException {
        long start = System.nanoTime();
        Map<String, List<String>> colsByTable = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> rowsByTable = new LinkedHashMap<>();
        AtomicInteger total = new AtomicInteger();
        AtomicBoolean truncated = new AtomicBoolean();

        RowSink collector = new RowSink() {
            @Override
            public void onTableStart(TableDef table, TableMode mode) {
                if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) return;
                String key = table.id().qualifiedName();
                colsByTable.put(key, table.generatableColumns().stream().map(ColumnDef::name).toList());
                rowsByTable.put(key, new ArrayList<>());
            }

            @Override
            public void onRow(GeneratedRow row) {
                if (total.get() >= MAX_TOTAL_PAYLOAD_ROWS) {
                    truncated.set(true);
                    return;
                }
                List<Map<String, Object>> bucket = rowsByTable.get(row.tableId().qualifiedName());
                if (bucket != null) {
                    bucket.add(new LinkedHashMap<>(row.values()));
                    total.incrementAndGet();
                }
            }

            @Override
            public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> updates) {
                List<Map<String, Object>> bucket = rowsByTable.get(tableId.qualifiedName());
                if (bucket == null) return;
                for (Map<String, Object> r : bucket) {
                    boolean match = pkValues.entrySet().stream()
                            .allMatch(pk -> Objects.equals(r.get(pk.getKey()), pk.getValue()));
                    if (match) {
                        r.putAll(updates);
                        break;
                    }
                }
            }
        };

        QualityReport report = generator.generate(
                schema, cfg, collector, workspaceService.resolveWorkspaceDir(safeWs), ExistingKeyProvider.EMPTY);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        Map<String, Integer> rowCounts = new LinkedHashMap<>();
        rowsByTable.forEach((k, v) -> rowCounts.put(k, v.size()));
        return new VendPayload(seed, elapsedMs, report.allAssertionsPassed(),
                colsByTable, rowsByTable, rowCounts, truncated.get());
    }

    private FormattedOutput formatPayload(
            SchemaModel schema, ProjectConfig cfg, GenerationPlan plan, VendPayload payload, OutputFormat format
    ) throws IOException {
        if (format == OutputFormat.JSON) {
            return new FormattedOutput(null, Map.of());
        }
        GenerationPlan effectivePlan = plan != null ? plan : planner.plan(schema, cfg);
        Map<String, StringWriter> buffers = new LinkedHashMap<>();
        if (format == OutputFormat.SQL) {
            try (SqlScriptExporter exp = SqlScriptExporter.inMemory(
                    cfg.getDialect(), schema.dataSourceDialects(), cfg.getChunkCommitSize(), buffers)) {
                replayIntoSink(effectivePlan, payload, exp, false);
            }
            Map<String, String> files = new TreeMap<>();
            buffers.forEach((k, sw) -> files.put(k, sw.toString()));
            String combined = files.size() == 1
                    ? files.values().iterator().next()
                    : String.join("\n\n", files.values());
            return new FormattedOutput(combined, files);
        }
        try (CsvExporter exp = CsvExporter.inMemory(buffers)) {
            replayIntoSink(effectivePlan, payload, exp, false);
        }
        Map<String, String> files = new TreeMap<>();
        buffers.forEach((k, sw) -> files.put(k, sw.toString()));
        return new FormattedOutput(null, files);
    }

    private String seedPayloadToTargetDb(
            String safeWs, SchemaModel schema, ProjectConfig cfg, VendPayload payload, EphemeralJdbcTarget target, String triggeredBy
    ) throws Exception {
        if (Boolean.TRUE.equals(target.allowLocalInfile()) && !props.isMysqlLocalInfileAllowed()) {
            throw new SecurityException(
                    "MySQL LOAD DATA LOCAL INFILE is disabled by server policy (set SDG_ALLOW_MYSQL_LOCAL_INFILE=true to enable).");
        }
        ProductionGuard.assertSafeTarget(target.jdbcUrl(), cfg.getProtectedHostPatterns(),
                Boolean.TRUE.equals(target.allowProdOverride()));
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        DialectType tgtDialect = target.dialect() != null
                ? target.dialect()
                : (cfg.getDialect() != null ? cfg.getDialect() : DialectRegistry.detectFromJdbcUrl(target.jdbcUrl()));
        BulkLoadOptions bulkOpts = BulkLoadOptions.of(
                target.bulkLoadMode(), cfg.getChunkCommitSize(), false, Boolean.TRUE.equals(target.allowLocalInfile()));
        String optUrl = BulkLoadOptions.optimizeJdbcUrl(target.jdbcUrl(), tgtDialect, bulkOpts);

        String runId = "vend-" + RUN_ID_TIME.format(Instant.now()) + "-" + UUID.randomUUID().toString().substring(0, 4);
        Path outDir = runStore.allocateOutputDir(safeWs, runId);
        RunRecord record = new RunRecord(runId, safeWs, List.of(ExportFormat.JDBC), outDir);
        record.setTriggeredBy(triggeredBy);
        record.setStatus("RUNNING");
        runStore.register(record);

        try (Connection conn = DriverManager.getConnection(optUrl, secrets.resolve(target.username()), secrets.resolve(target.password()));
             JdbcBatchExporter exporter = new JdbcBatchExporter(
                     conn, optUrl, cfg, tgtDialect, plan, JdbcBatchExporter.LoadMode.APPEND,
                     Boolean.TRUE.equals(target.allowProdOverride()),
                     runStore.resolveRunsDir(safeWs), null)) {
            exporter.setBulkLoadOptions(bulkOpts);
            long totalRows = replayIntoSink(plan, payload, exporter, true);
            record.rowsEmitted().set(totalRows);
            record.setBulkLoadReport(exporter.bulkLoadReport());
            if (exporter.manifestPath() != null) {
                record.setManifestsByDataSource(Map.of("default", exporter.manifestPath()));
            }
            record.setStatus("COMPLETED");
            record.setFinishedAt(Instant.now());
            runStore.persist(record);
            return runId;
        } catch (Exception e) {
            record.setStatus("FAILED");
            record.setError(JdbcSecurityValidator.sanitizeErrorMessage(e.getMessage()));
            record.setFinishedAt(Instant.now());
            runStore.persist(record);
            throw e;
        }
    }

    private long rollbackVendedRun(String manifestRunId, EphemeralJdbcTarget target) throws Exception {
        JdbcSecurityValidator.validateJdbcUrl(target.jdbcUrl());
        RunRecord record = runStore.findById(manifestRunId)
                .orElseThrow(() -> new NoSuchElementException("Rollback run manifest not found: " + manifestRunId));
        Path manifest = record.manifestsByDataSource().values().stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("No manifest recorded for run: " + manifestRunId));
        try (Connection conn = DriverManager.getConnection(target.jdbcUrl(), secrets.resolve(target.username()), secrets.resolve(target.password()))) {
            JdbcRunRollback.RollbackResult res = new JdbcRunRollback().rollback(conn, manifest, 2_000);
            record.setStatus("ROLLED_BACK");
            runStore.persist(record);
            return res.totalDeleted();
        }
    }

    private static long replayIntoSink(GenerationPlan plan, VendPayload payload, RowSink sink, boolean coerceTypes) {
        long count = 0L;
        for (TablePlan tp : plan.insertOrder()) {
            if (tp.mode() == TableMode.SKIP || tp.mode() == TableMode.EXISTING_DB) continue;
            TableDef table = tp.table();
            List<Map<String, Object>> rows = payload.tables().get(table.id().qualifiedName());
            if (rows == null || rows.isEmpty()) continue;
            sink.onTableStart(table, tp.mode());
            long idx = 0L;
            for (Map<String, Object> raw : rows) {
                Map<String, Object> values = coerceTypes ? coerceRow(table, raw) : raw;
                sink.onRow(new GeneratedRow(table.id(), idx++, values, null));
                count++;
            }
            sink.onTableEnd(table, idx);
        }
        return count;
    }

    private static Map<String, Object> coerceRow(TableDef table, Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            ColumnDef col = table.findColumn(e.getKey()).orElse(null);
            out.put(e.getKey(), coerceValue(e.getValue(), col));
        }
        return out;
    }

    private static Object coerceValue(Object val, ColumnDef col) {
        if (val == null || col == null) return val;
        if (val instanceof String s) {
            try {
                return switch (col.logicalType()) {
                    case DATE -> LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s);
                    case TIME -> LocalTime.parse(s);
                    case TIMESTAMP -> LocalDateTime.parse(s.replace(' ', 'T'));
                    case DECIMAL -> new BigDecimal(s);
                    case BINARY -> Base64.getDecoder().decode(s);
                    default -> s;
                };
            } catch (Exception ignored) {
                return s;
            }
        }
        return val;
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
                Math.clamp(req.rowsPerTable() != null ? req.rowsPerTable() : 1, 1, MAX_ROWS_PER_TABLE),
                req.outputFormat() != null ? req.outputFormat() : OutputFormat.JSON,
                req.seedMode() != null ? req.seedMode() : SeedMode.SEQUENTIAL,
                req.fixedSeed(),
                Math.max(1L, nextSeedSeq),
                Math.clamp(req.defaultTtlSeconds() != null ? req.defaultTtlSeconds() : 900, MIN_TTL_SECONDS, MAX_TTL_SECONDS),
                Boolean.TRUE.equals(req.burnAfterUse()),
                Math.clamp(req.poolTargetSize() != null ? req.poolTargetSize() : 0, 0, MAX_POOL_TARGET),
                req.autoReplenish() == null || req.autoReplenish(),
                createdBy,
                createdAt,
                updatedAt
        );
    }

    private static CheckoutResponse toCheckoutResponse(
            StoredLease lease, String slug, boolean replayed, boolean fromPool,
            OutputFormat format, VendPayload payload, FormattedOutput formatted
    ) {
        return new CheckoutResponse(
                lease.toView(slug), replayed, fromPool, format,
                payload.qualityPassed(), payload.truncated(),
                format == OutputFormat.JSON ? payload.columns() : Map.of(),
                format == OutputFormat.JSON ? payload.tables() : Map.of(),
                formatted.text(), formatted.files()
        );
    }

    private VendingScenario requireScenario(String safeWs, String slug) {
        return vendingStore.findScenarioBySlug(safeWs, sanitizeSlug(slug))
                .orElseThrow(() -> new NoSuchElementException("Vending scenario not found: " + slug));
    }

    private StoredLease requireLease(String safeWs, String leaseId) {
        StoredLease lease = vendingStore.findLease(leaseId)
                .orElseThrow(() -> new NoSuchElementException("Vending lease not found: " + leaseId));
        if (!lease.projectName().equalsIgnoreCase(safeWs)) {
            throw new NoSuchElementException("Vending lease not found in workspace: " + leaseId);
        }
        return lease;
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

    private static String normalizeIdempotencyKey(String raw) {
        return IdempotencyStore.normalizeKey(raw);
    }
}
