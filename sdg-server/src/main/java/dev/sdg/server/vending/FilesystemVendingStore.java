package dev.sdg.server.vending;

import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.vending.VendingModels.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Local-filesystem implementation of {@link VendingStore}, persisting scenarios and lease pool state
 * under {@code <runsDir>/_vending/state.json} with a {@link ReentrantLock} guaranteeing atomic,
 * collision-free checkout across concurrent threads.
 */
public class FilesystemVendingStore implements VendingStore {

    private static final Logger log = LoggerFactory.getLogger(FilesystemVendingStore.class);

    private final Path stateFile;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, VendingScenario> scenarios = new LinkedHashMap<>();
    private final Map<String, StoredLease> leases = new LinkedHashMap<>();
    private final JsonMapper mapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    private record PersistedState(
            List<VendingScenario> scenarios,
            List<StoredLease> leases
    ) {}

    public FilesystemVendingStore(FilesystemArtifactStore artifactStore) {
        this.stateFile = artifactStore.runsRoot().resolve("_vending").resolve("state.json");
        load();
    }

    @Override
    public List<VendingScenario> listScenarios(String projectName) {
        lock.lock();
        try {
            return scenarios.values().stream()
                    .filter(s -> s.projectName().equalsIgnoreCase(projectName))
                    .sorted(Comparator.comparing(VendingScenario::slug))
                    .toList();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<VendingScenario> findScenarioBySlug(String projectName, String slug) {
        lock.lock();
        try {
            return scenarios.values().stream()
                    .filter(s -> s.projectName().equalsIgnoreCase(projectName) && s.slug().equalsIgnoreCase(slug))
                    .findFirst();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<VendingScenario> findScenarioById(String scenarioId) {
        lock.lock();
        try {
            return Optional.ofNullable(scenarios.get(scenarioId));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public VendingScenario saveScenario(VendingScenario scenario) {
        lock.lock();
        try {
            boolean clash = scenarios.values().stream()
                    .anyMatch(s -> !s.scenarioId().equals(scenario.scenarioId())
                            && s.projectName().equalsIgnoreCase(scenario.projectName())
                            && s.slug().equalsIgnoreCase(scenario.slug()));
            if (clash) {
                throw new IllegalArgumentException("A vending scenario with slug '" + scenario.slug() + "' already exists");
            }
            scenarios.put(scenario.scenarioId(), scenario);
            flush();
            return scenario;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean deleteScenario(String scenarioId) {
        lock.lock();
        try {
            VendingScenario removed = scenarios.remove(scenarioId);
            if (removed == null) return false;
            leases.values().removeIf(l -> l.scenarioId().equals(scenarioId));
            flush();
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void deleteForProject(String projectName) {
        if (projectName == null) return;
        lock.lock();
        try {
            boolean changed = scenarios.values().removeIf(s -> s.projectName().equalsIgnoreCase(projectName));
            changed |= leases.values().removeIf(l -> l.projectName().equalsIgnoreCase(projectName));
            if (changed) flush();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void renameProject(String oldName, String newName) {
        if (oldName == null || newName == null) return;
        lock.lock();
        try {
            boolean changed = false;
            for (VendingScenario s : new ArrayList<>(scenarios.values())) {
                if (s.projectName().equalsIgnoreCase(oldName)) {
                    scenarios.put(s.scenarioId(), new VendingScenario(
                            s.scenarioId(), newName, s.slug(), s.displayName(), s.description(),
                            s.subsetTables(), s.includeChildren(), s.rowsPerTable(), s.outputFormat(),
                            s.seedMode(), s.fixedSeed(), s.nextSeedSeq(), s.defaultTtlSeconds(),
                            s.burnAfterUse(), s.poolTargetSize(), s.autoReplenish(),
                            s.createdBy(), s.createdAt(), s.updatedAt()));
                    changed = true;
                }
            }
            for (StoredLease l : new ArrayList<>(leases.values())) {
                if (l.projectName().equalsIgnoreCase(oldName)) {
                    leases.put(l.leaseId(), new StoredLease(
                            l.leaseId(), l.scenarioId(), newName, l.status(), l.seed(),
                            l.payloadJson(), l.rowCounts(), l.holder(), l.idempotencyKey(),
                            l.manifestRunId(), l.createdAt(), l.checkedOutAt(), l.expiresAt()));
                    changed = true;
                }
            }
            if (changed) flush();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public long allocateSeedSequence(String scenarioId, int count) {
        int delta = Math.max(1, count);
        lock.lock();
        try {
            VendingScenario s = scenarios.get(scenarioId);
            if (s == null) throw new NoSuchElementException("Vending scenario not found: " + scenarioId);
            long first = s.nextSeedSeq();
            scenarios.put(scenarioId, new VendingScenario(
                    s.scenarioId(), s.projectName(), s.slug(), s.displayName(), s.description(),
                    s.subsetTables(), s.includeChildren(), s.rowsPerTable(), s.outputFormat(),
                    s.seedMode(), s.fixedSeed(), first + delta, s.defaultTtlSeconds(),
                    s.burnAfterUse(), s.poolTargetSize(), s.autoReplenish(),
                    s.createdBy(), s.createdAt(), s.updatedAt()));
            flush();
            return first;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void insertLease(StoredLease lease) {
        lock.lock();
        try {
            leases.put(lease.leaseId(), lease);
            flush();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<StoredLease> claimNextAvailable(
            String scenarioId, String holder, Instant checkedOutAt, Instant expiresAt, String idempotencyKey
    ) {
        lock.lock();
        try {
            Optional<StoredLease> candidate = leases.values().stream()
                    .filter(l -> l.scenarioId().equals(scenarioId) && l.status() == LeaseStatus.AVAILABLE)
                    .min(Comparator.comparing(StoredLease::createdAt));
            if (candidate.isEmpty()) return Optional.empty();
            StoredLease c = candidate.get();
            StoredLease claimed = new StoredLease(
                    c.leaseId(), c.scenarioId(), c.projectName(), LeaseStatus.CHECKED_OUT,
                    c.seed(), c.payloadJson(), c.rowCounts(), holder, idempotencyKey,
                    c.manifestRunId(), c.createdAt(), checkedOutAt, expiresAt);
            leases.put(claimed.leaseId(), claimed);
            flush();
            return Optional.of(claimed);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<StoredLease> findActiveByIdempotencyKey(String scenarioId, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) return Optional.empty();
        lock.lock();
        try {
            return leases.values().stream()
                    .filter(l -> l.scenarioId().equals(scenarioId)
                            && l.status() == LeaseStatus.CHECKED_OUT
                            && idempotencyKey.equals(l.idempotencyKey()))
                    .findFirst();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<StoredLease> findLease(String leaseId) {
        lock.lock();
        try {
            return Optional.ofNullable(leases.get(leaseId));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<StoredLease> listLeases(String projectName, String scenarioIdOrNull, int limit) {
        int cap = Math.clamp(limit <= 0 ? 100 : limit, 1, 500);
        lock.lock();
        try {
            return leases.values().stream()
                    .filter(l -> l.projectName().equalsIgnoreCase(projectName))
                    .filter(l -> scenarioIdOrNull == null || l.scenarioId().equals(scenarioIdOrNull))
                    .sorted(Comparator.comparing(
                            (StoredLease l) -> l.checkedOutAt() != null ? l.checkedOutAt() : l.createdAt()
                    ).reversed())
                    .limit(cap)
                    .toList();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void updateLease(StoredLease lease) {
        lock.lock();
        try {
            leases.put(lease.leaseId(), lease);
            flush();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean deleteLease(String leaseId) {
        lock.lock();
        try {
            boolean removed = leases.remove(leaseId) != null;
            if (removed) flush();
            return removed;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public PoolCounts countByStatus(String scenarioId) {
        lock.lock();
        try {
            int avail = 0, out = 0, consumed = 0, exp = 0;
            for (StoredLease l : leases.values()) {
                if (!l.scenarioId().equals(scenarioId)) continue;
                switch (l.status()) {
                    case AVAILABLE -> avail++;
                    case CHECKED_OUT -> out++;
                    case CONSUMED -> consumed++;
                    case EXPIRED_PENDING_ROLLBACK -> exp++;
                }
            }
            return new PoolCounts(avail, out, consumed, exp);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int expireOverdueLeases(Instant now) {
        lock.lock();
        try {
            int transitioned = 0;
            for (StoredLease l : new ArrayList<>(leases.values())) {
                if (l.status() != LeaseStatus.CHECKED_OUT || l.expiresAt() == null || l.expiresAt().isAfter(now)) {
                    continue;
                }
                VendingScenario s = scenarios.get(l.scenarioId());
                boolean burn = s != null && s.burnAfterUse();
                StoredLease next;
                if (l.manifestRunId() != null) {
                    next = new StoredLease(l.leaseId(), l.scenarioId(), l.projectName(),
                            LeaseStatus.EXPIRED_PENDING_ROLLBACK, l.seed(), l.payloadJson(), l.rowCounts(),
                            l.holder(), null, l.manifestRunId(), l.createdAt(), l.checkedOutAt(), l.expiresAt());
                } else if (burn) {
                    next = new StoredLease(l.leaseId(), l.scenarioId(), l.projectName(),
                            LeaseStatus.CONSUMED, l.seed(), l.payloadJson(), l.rowCounts(),
                            l.holder(), null, null, l.createdAt(), l.checkedOutAt(), l.expiresAt());
                } else {
                    next = new StoredLease(l.leaseId(), l.scenarioId(), l.projectName(),
                            LeaseStatus.AVAILABLE, l.seed(), l.payloadJson(), l.rowCounts(),
                            null, null, null, l.createdAt(), null, null);
                }
                leases.put(next.leaseId(), next);
                transitioned++;
            }
            if (transitioned > 0) flush();
            return transitioned;
        } finally {
            lock.unlock();
        }
    }

    private void load() {
        if (!Files.isRegularFile(stateFile)) return;
        try {
            PersistedState st = mapper.readValue(Files.readString(stateFile, StandardCharsets.UTF_8), PersistedState.class);
            if (st != null && st.scenarios() != null) {
                for (VendingScenario s : st.scenarios()) scenarios.put(s.scenarioId(), s);
            }
            if (st != null && st.leases() != null) {
                for (StoredLease l : st.leases()) leases.put(l.leaseId(), l);
            }
        } catch (Exception e) {
            log.warn("Could not load vending state from {}: {}", stateFile, e.getMessage());
        }
    }

    private void flush() {
        try {
            Files.createDirectories(Objects.requireNonNull(stateFile.getParent()));
            Path tmp = stateFile.resolveSibling("state.json.tmp");
            String json = mapper.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(new PersistedState(new ArrayList<>(scenarios.values()), new ArrayList<>(leases.values())));
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.warn("Could not persist vending state to {}: {}", stateFile, e.getMessage());
        }
    }
}
