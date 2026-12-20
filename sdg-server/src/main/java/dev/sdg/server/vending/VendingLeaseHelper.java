package dev.sdg.server.vending;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.IdempotencyStore;
import dev.sdg.server.vending.VendingExecutionHelper.FormattedOutput;
import dev.sdg.server.vending.VendingExecutionHelper.ProjectSnapshot;
import dev.sdg.server.vending.VendingModels.CheckoutRequest;
import dev.sdg.server.vending.VendingModels.CheckoutResponse;
import dev.sdg.server.vending.VendingModels.EphemeralJdbcTarget;
import dev.sdg.server.vending.VendingModels.LeaseStatus;
import dev.sdg.server.vending.VendingModels.LeaseView;
import dev.sdg.server.vending.VendingModels.OutputFormat;
import dev.sdg.server.vending.VendingModels.ReleaseRequest;
import dev.sdg.server.vending.VendingModels.ReleaseResponse;
import dev.sdg.server.vending.VendingModels.StoredLease;
import dev.sdg.server.vending.VendingModels.VendPayload;
import dev.sdg.server.vending.VendingModels.VendingScenario;
import dev.sdg.server.webhooks.SdgDomainEvent;
import dev.sdg.server.webhooks.WebhookModels;
import io.micrometer.core.instrument.Counter;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Package-private collaborator managing atomic scenario pool checkouts, lease listing,
 * TTL renewal, and lease release (including burn, return-to-pool, surgical DB rollback,
 * and expired-rollback webhook emission).
 */
final class VendingLeaseHelper {

    private final VendingStore vendingStore;
    private final AuditStore auditStore;
    private final AuthorizationService authz;
    private final ApplicationEventPublisher eventPublisher;
    private final JsonMapper mapper;
    private final Counter vendCheckoutsCounter;
    private final VendingExecutionHelper executionHelper;
    private final VendingPoolLifecycleHelper poolHelper;

    VendingLeaseHelper(
            VendingStore vendingStore,
            AuditStore auditStore,
            AuthorizationService authz,
            ApplicationEventPublisher eventPublisher,
            JsonMapper mapper,
            Counter vendCheckoutsCounter,
            VendingExecutionHelper executionHelper,
            VendingPoolLifecycleHelper poolHelper
    ) {
        this.vendingStore = vendingStore;
        this.auditStore = auditStore;
        this.authz = authz;
        this.eventPublisher = eventPublisher;
        this.mapper = mapper;
        this.vendCheckoutsCounter = vendCheckoutsCounter;
        this.executionHelper = executionHelper;
        this.poolHelper = poolHelper;
    }

    CheckoutResponse checkout(
            String workspace, String slug, CheckoutRequest rawReq, String idempotencyKey
    ) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
        authz.requirePermission(safeWs, Permission.RUN_EXECUTE);
        SdgPrincipal caller = authz.currentPrincipal();
        CheckoutRequest req = rawReq != null ? rawReq : new CheckoutRequest(null, null, null, null);
        vendingStore.expireOverdueLeases(Instant.now());
        VendingScenario scenario = poolHelper.requireScenario(safeWs, slug);

        OutputFormat format = req.format() != null ? req.format() : scenario.outputFormat();
        String cleanKey = IdempotencyStore.normalizeKey(idempotencyKey);
        if (cleanKey != null) {
            Optional<StoredLease> existing = vendingStore.findActiveByIdempotencyKey(scenario.scenarioId(), cleanKey);
            if (existing.isPresent()) {
                StoredLease lease = existing.get();
                VendPayload payload = mapper.readValue(lease.payloadJson(), VendPayload.class);
                ProjectSnapshot snap = executionHelper.resolveSnapshot(safeWs);
                ProjectConfig cfg = executionHelper.parseConfig(snap.rawYaml());
                FormattedOutput formatted = executionHelper.formatPayload(
                        snap.schema(), cfg, snap.defaultPlan(), payload, format);
                vendCheckoutsCounter.increment();
                return toCheckoutResponse(lease, scenario.slug(), true, true, format, payload, formatted);
            }
        }

        String holder = (req.holder() != null && !req.holder().isBlank())
                ? req.holder().trim().substring(0, Math.min(req.holder().trim().length(), 120))
                : caller.actorLabel();
        int ttlSec = Math.clamp(
                req.ttlSeconds() != null ? req.ttlSeconds() : scenario.defaultTtlSeconds(),
                VendingPoolLifecycleHelper.MIN_TTL_SECONDS,
                VendingPoolLifecycleHelper.MAX_TTL_SECONDS);
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(ttlSec);

        // Validate ephemeral target JDBC before claiming from pool so invalid URLs don't consume items
        EphemeralJdbcTarget targetJdbc = req.targetJdbc();
        boolean seedToDb = targetJdbc != null && targetJdbc.jdbcUrl() != null && !targetJdbc.jdbcUrl().isBlank();
        if (seedToDb) {
            executionHelper.validateEphemeralTarget(targetJdbc);
        }

        Optional<StoredLease> claimedOpt = vendingStore.claimNextAvailable(
                scenario.scenarioId(), holder, now, expiresAt, cleanKey);

        ProjectSnapshot snap = executionHelper.resolveSnapshot(safeWs);
        SchemaModel schema = snap.schema();
        boolean hasSubsetOverride = scenario.subsetTables() != null && !scenario.subsetTables().isEmpty();
        ProjectConfig cfg;
        StoredLease lease;
        VendPayload payload;
        boolean fromPool;

        if (claimedOpt.isPresent()) {
            lease = claimedOpt.get();
            payload = mapper.readValue(lease.payloadJson(), VendPayload.class);
            cfg = executionHelper.prepareVendingConfig(snap, lease.seed(), scenario.rowsPerTable(),
                    scenario.subsetTables(), scenario.includeChildren());
            fromPool = true;
        } else {
            if (!scenario.autoReplenish()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Vending pool for scenario '" + scenario.slug() + "' is empty and auto-replenish is disabled");
            }
            long seed = poolHelper.nextSeedForScenario(scenario, snap.defaultSeed());
            cfg = executionHelper.prepareVendingConfig(snap, seed, scenario.rowsPerTable(),
                    scenario.subsetTables(), scenario.includeChildren());
            payload = executionHelper.generatePayload(safeWs, schema, cfg, seed);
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
                String manifestRunId = executionHelper.seedPayloadToTargetDb(
                        safeWs, schema, cfg, payload, targetJdbc, caller.actorLabel());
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

        poolHelper.updatePoolDepthGauge(scenario);
        vendCheckoutsCounter.increment();
        poolHelper.triggerAsyncReplenishIfNeeded(scenario);

        auditStore.record(caller.userId(), caller.email(), "VEND_CHECKOUT", safeWs, null, Map.of(
                "slug", scenario.slug(),
                "leaseId", lease.leaseId(),
                "holder", holder,
                "servedFromPool", fromPool,
                "seededToDb", seedToDb
        ));

        GenerationPlan plan = executionHelper.resolvePlan(snap, cfg, hasSubsetOverride);
        FormattedOutput formatted = executionHelper.formatPayload(schema, cfg, plan, payload, format);
        return toCheckoutResponse(lease, scenario.slug(), false, fromPool, format, payload, formatted);
    }

    List<LeaseView> listLeases(String workspace, String scenarioSlug, Integer limit) {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
        authz.requirePermission(safeWs, Permission.PROJECT_READ);
        vendingStore.expireOverdueLeases(Instant.now());

        String scenarioId = null;
        if (scenarioSlug != null && !scenarioSlug.isBlank()) {
            scenarioId = poolHelper.requireScenario(safeWs, scenarioSlug).scenarioId();
        }
        Map<String, String> slugById = new HashMap<>();
        for (VendingScenario s : vendingStore.listScenarios(safeWs)) {
            slugById.put(s.scenarioId(), s.slug());
        }
        return vendingStore.listLeases(safeWs, scenarioId, limit != null ? limit : 100).stream()
                .map(l -> l.toView(slugById.getOrDefault(l.scenarioId(), "unknown")))
                .toList();
    }

    LeaseView renewLease(String workspace, String leaseId, Integer ttlSeconds) {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
        authz.requirePermission(safeWs, Permission.RUN_EXECUTE);
        StoredLease lease = poolHelper.requireLease(safeWs, leaseId);
        if (lease.status() != LeaseStatus.CHECKED_OUT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Only CHECKED_OUT leases can be renewed (current status: " + lease.status() + ")");
        }
        VendingScenario scenario = vendingStore.findScenarioById(lease.scenarioId()).orElse(null);
        int ttl = Math.clamp(
                ttlSeconds != null ? ttlSeconds : (scenario != null ? scenario.defaultTtlSeconds() : 900),
                VendingPoolLifecycleHelper.MIN_TTL_SECONDS,
                VendingPoolLifecycleHelper.MAX_TTL_SECONDS);
        StoredLease renewed = new StoredLease(
                lease.leaseId(), lease.scenarioId(), lease.projectName(), lease.status(),
                lease.seed(), lease.payloadJson(), lease.rowCounts(), lease.holder(),
                lease.idempotencyKey(), lease.manifestRunId(), lease.createdAt(),
                lease.checkedOutAt(), Instant.now().plusSeconds(ttl));
        vendingStore.updateLease(renewed);
        return renewed.toView(scenario != null ? scenario.slug() : "unknown");
    }

    ReleaseResponse releaseLease(String workspace, String leaseId, ReleaseRequest rawReq) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspace);
        authz.requirePermission(safeWs, Permission.RUN_EXECUTE);
        SdgPrincipal caller = authz.currentPrincipal();
        ReleaseRequest req = rawReq != null ? rawReq : new ReleaseRequest(null, null, null);

        StoredLease lease = poolHelper.requireLease(safeWs, leaseId);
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
                rolledBack = executionHelper.rollbackVendedRun(lease.manifestRunId(), target);
                next = transitionLease(lease, LeaseStatus.CONSUMED, lease.holder(), lease.manifestRunId(),
                        lease.checkedOutAt(), Instant.now());
                message = "Rolled back " + rolledBack + " row(s) via surgical manifest " + lease.manifestRunId()
                        + " and marked lease CONSUMED.";
            } else if (Boolean.TRUE.equals(req.skipRollback())) {
                next = transitionLease(lease, LeaseStatus.CONSUMED, lease.holder(), lease.manifestRunId(),
                        lease.checkedOutAt(), Instant.now());
                message = "Marked lease CONSUMED without DB rollback (manifest "
                        + lease.manifestRunId() + " remains available).";
            } else {
                next = transitionLease(lease, LeaseStatus.EXPIRED_PENDING_ROLLBACK, lease.holder(),
                        lease.manifestRunId(), lease.checkedOutAt(), Instant.now());
                message = "DB-seeded lease flagged EXPIRED_PENDING_ROLLBACK (supply targetJdbc to roll back, pass skipRollback=true, or roll back run "
                        + lease.manifestRunId() + " in Generate & Runs).";
            }
        } else if (Boolean.TRUE.equals(req.burn()) || (scenario != null && scenario.burnAfterUse())) {
            next = transitionLease(lease, LeaseStatus.CONSUMED, lease.holder(), null,
                    lease.checkedOutAt(), Instant.now());
            message = "Lease burned (CONSUMED) and will not be re-vended.";
        } else {
            next = transitionLease(lease, LeaseStatus.AVAILABLE, null, null, null, null);
            message = "Lease returned to pool (AVAILABLE).";
        }

        vendingStore.updateLease(next);
        if (scenario != null) {
            poolHelper.updatePoolDepthGauge(scenario);
            poolHelper.triggerAsyncReplenishIfNeeded(scenario);
        }
        auditStore.record(caller.userId(), caller.email(), "VEND_RELEASE", safeWs, null, Map.of(
                "leaseId", leaseId, "status", next.status().name(), "rolledBackRows", rolledBack
        ));
        if (next.status() == LeaseStatus.EXPIRED_PENDING_ROLLBACK && eventPublisher != null) {
            eventPublisher.publishEvent(new SdgDomainEvent(
                    WebhookModels.EVENT_LEASE_EXPIRED_ROLLBACK,
                    safeWs,
                    Map.of("leaseId", leaseId, "scenarioSlug", slug != null ? slug : "",
                            "manifestRunId", lease.manifestRunId() != null ? lease.manifestRunId() : "")
            ));
        }
        return new ReleaseResponse(next.toView(slug), rolledBack, message);
    }

    private static StoredLease transitionLease(
            StoredLease lease, LeaseStatus status, String holder,
            String manifestRunId, Instant checkedOutAt, Instant expiresAt
    ) {
        return new StoredLease(
                lease.leaseId(), lease.scenarioId(), lease.projectName(), status,
                lease.seed(), lease.payloadJson(), lease.rowCounts(), holder,
                null, manifestRunId, lease.createdAt(), checkedOutAt, expiresAt);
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
}
