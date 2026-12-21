package dev.sdg.server.vending;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.storage.DistributedLockStore;
import dev.sdg.server.vending.VendingExecutionHelper.ProjectSnapshot;
import dev.sdg.server.vending.VendingModels.LeaseStatus;
import dev.sdg.server.vending.VendingModels.PoolCounts;
import dev.sdg.server.vending.VendingModels.RefillResponse;
import dev.sdg.server.vending.VendingModels.SeedMode;
import dev.sdg.server.vending.VendingModels.StoredLease;
import dev.sdg.server.vending.VendingModels.VendPayload;
import dev.sdg.server.vending.VendingModels.VendingScenario;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Package-private collaborator managing vending pool refills, distributed-locked async
 * virtual-thread replenishment, seed allocation, Micrometer pool depth gauges, and scenario/lease lookups.
 */
final class VendingPoolLifecycleHelper {

    private static final Logger log = LoggerFactory.getLogger(VendingPoolLifecycleHelper.class);
    static final long SEED_PRIME_STRIDE = 1_000_003L;
    static final int MAX_POOL_TARGET = 200;
    static final int MIN_TTL_SECONDS = 30;
    static final int MAX_TTL_SECONDS = 86_400;
    private static final Duration REFILL_LOCK_TTL = Duration.ofSeconds(60);

    private final VendingStore vendingStore;
    private final DistributedLockStore lockStore;
    private final AuthorizationService authz;
    private final MeterRegistry meters;
    private final JsonMapper mapper;
    private final VendingExecutionHelper executionHelper;

    private final String instanceId = "node-" + UUID.randomUUID().toString().substring(0, 12);
    private final ConcurrentHashMap<String, AtomicInteger> poolDepthGauges = new ConcurrentHashMap<>();
    private final ExecutorService refillExecutor = Executors.newVirtualThreadPerTaskExecutor();

    VendingPoolLifecycleHelper(
            VendingStore vendingStore,
            DistributedLockStore lockStore,
            AuthorizationService authz,
            MeterRegistry meters,
            JsonMapper mapper,
            VendingExecutionHelper executionHelper
    ) {
        this.vendingStore = vendingStore;
        this.lockStore = lockStore;
        this.authz = authz;
        this.meters = meters;
        this.mapper = mapper;
        this.executionHelper = executionHelper;
    }

    void shutdown() {
        refillExecutor.close();
    }

    RefillResponse refillPool(String workspace, String slug, Integer requestedCount) throws IOException {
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

    void triggerAsyncReplenishIfNeeded(VendingScenario scenario) {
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

    int generateIntoPool(VendingScenario scenario, int count) throws IOException {
        if (count <= 0) return 0;
        ProjectSnapshot snap = executionHelper.resolveSnapshot(scenario.projectName());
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
            ProjectConfig cfg = executionHelper.prepareVendingConfig(snap, seed,
                    scenario.rowsPerTable(), scenario.subsetTables(), scenario.includeChildren());
            VendPayload payload = executionHelper.generatePayload(scenario.projectName(), schema, cfg, seed);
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

    long nextSeedForScenario(VendingScenario scenario, long baseSeed) {
        return switch (scenario.seedMode()) {
            case SEQUENTIAL -> baseSeed + vendingStore.allocateSeedSequence(scenario.scenarioId(), 1) * SEED_PRIME_STRIDE;
            case RANDOM -> ThreadLocalRandom.current().nextLong(1L, Long.MAX_VALUE / 4);
            case FIXED -> scenario.fixedSeed() != null ? scenario.fixedSeed() : baseSeed;
        };
    }

    void updatePoolDepthGauge(VendingScenario scenario) {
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
        } catch (RuntimeException e) {
            // telemetry must never fail a vending operation
            log.debug("Failed to update vending pool depth gauge for {}:{}: {}",
                    scenario.projectName(), scenario.slug(), e.getMessage());
        }
    }

    VendingScenario requireScenario(String safeWs, String slug) {
        return vendingStore.findScenarioBySlug(safeWs, VendingService.sanitizeSlug(slug))
                .orElseThrow(() -> new NoSuchElementException("Vending scenario not found: " + slug));
    }

    StoredLease requireLease(String safeWs, String leaseId) {
        StoredLease lease = vendingStore.findLease(leaseId)
                .orElseThrow(() -> new NoSuchElementException("Vending lease not found: " + leaseId));
        if (!lease.projectName().equalsIgnoreCase(safeWs)) {
            throw new NoSuchElementException("Vending lease not found in workspace: " + leaseId);
        }
        return lease;
    }
}
