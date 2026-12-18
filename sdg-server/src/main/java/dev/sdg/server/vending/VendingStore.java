package dev.sdg.server.vending;

import dev.sdg.server.vending.VendingModels.*;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persistence contract for saved Test Data Vending scenarios and atomic exclusive pool leases,
 * implemented by both {@link FilesystemVendingStore} and {@link JdbcVendingStore}.
 */
public interface VendingStore {

    List<VendingScenario> listScenarios(String projectName);

    Optional<VendingScenario> findScenarioBySlug(String projectName, String slug);

    Optional<VendingScenario> findScenarioById(String scenarioId);

    VendingScenario saveScenario(VendingScenario scenario);

    boolean deleteScenario(String scenarioId);

    void deleteForProject(String projectName);

    void renameProject(String oldName, String newName);

    /**
     * Atomically reserves {@code count} sequential seed indices for a scenario and returns the
     * first reserved index.
     */
    long allocateSeedSequence(String scenarioId, int count);

    void insertLease(StoredLease lease);

    /**
     * Atomically claims the oldest {@code AVAILABLE} pool item for the scenario and transitions it
     * to {@code CHECKED_OUT}, or returns empty if the pool is currently empty.
     */
    Optional<StoredLease> claimNextAvailable(
            String scenarioId,
            String holder,
            Instant checkedOutAt,
            Instant expiresAt,
            String idempotencyKey
    );

    Optional<StoredLease> findActiveByIdempotencyKey(String scenarioId, String idempotencyKey);

    Optional<StoredLease> findLease(String leaseId);

    List<StoredLease> listLeases(String projectName, String scenarioIdOrNull, int limit);

    void updateLease(StoredLease lease);

    boolean deleteLease(String leaseId);

    PoolCounts countByStatus(String scenarioId);

    /**
     * Transitions all overdue {@code CHECKED_OUT} leases across all projects:
     * <ul>
     *   <li>If {@code manifestRunId != null}: marks {@code EXPIRED_PENDING_ROLLBACK}</li>
     *   <li>Else if parent scenario has {@code burnAfterUse}: marks {@code CONSUMED}</li>
     *   <li>Otherwise: returns to {@code AVAILABLE} and clears holder/expiry</li>
     * </ul>
     *
     * @return number of leases transitioned
     */
    int expireOverdueLeases(Instant now);
}
