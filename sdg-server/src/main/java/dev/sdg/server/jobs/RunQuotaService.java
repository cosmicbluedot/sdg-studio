package dev.sdg.server.jobs;

import dev.sdg.server.SdgProperties;
import dev.sdg.server.api.OpsDtos;
import dev.sdg.server.storage.DistributedLockStore;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Enforces per-project and cluster-wide active run concurrency quotas atomically under
 * {@link DistributedLockStore} ({@code run_quota_check}) across both registration and
 * four-eyes approval transitions.
 */
@Service
public class RunQuotaService {

    public static final String QUOTA_LOCK_KEY = "run_quota_check";
    private static final Duration LOCK_TTL = Duration.ofSeconds(10);

    private final RunStore runStore;
    private final DistributedLockStore lockStore;
    private final SdgProperties props;
    private final ReentrantLock localLock = new ReentrantLock();

    public RunQuotaService(RunStore runStore, DistributedLockStore lockStore, SdgProperties props) {
        this.runStore = runStore;
        this.lockStore = lockStore;
        this.props = props;
    }

    public void registerWithQuotaCheck(String projectName, RunRecord record) {
        withQuotaLock(() -> {
            assertQuotaAvailable(projectName);
            runStore.register(record);
            return true;
        });
    }

    public boolean approveWithQuotaCheck(String projectName, BooleanSupplier conditionalTransition) {
        return withQuotaLock(() -> {
            assertQuotaAvailable(projectName);
            return conditionalTransition.getAsBoolean();
        });
    }

    public boolean approveWithQuotaCheck(String projectName, String runId, BooleanSupplier conditionalTransition) {
        return withQuotaLock(() -> {
            RunRecord current = runId != null ? runStore.findById(runId).orElse(null) : null;
            if (runId != null && (current == null || !"APPROVAL_PENDING".equals(current.status()))) {
                return false;
            }
            assertQuotaAvailable(projectName);
            return conditionalTransition.getAsBoolean();
        });
    }

    public void assertQuotaAvailable(String projectName) {
        int projectLimit = props.quotas().maxActiveRunsPerProject();
        int projectActive = runStore.countActiveRuns(projectName);
        if (projectActive >= projectLimit) {
            throw new QuotaExceededException("project", projectName, projectActive, projectLimit);
        }
        int clusterLimit = props.quotas().maxClusterActiveRuns();
        int clusterActive = runStore.countActiveRuns(null);
        if (clusterActive >= clusterLimit) {
            throw new QuotaExceededException("cluster", projectName, clusterActive, clusterLimit);
        }
    }

    public OpsDtos.ConcurrencyQuotaStatus getClusterStatus() {
        int maxProj = props.quotas().maxActiveRunsPerProject();
        int maxCluster = props.quotas().maxClusterActiveRuns();
        int clusterActive = runStore.countActiveRuns(null);
        Map<String, Integer> byProject = runStore.countActiveRunsByWorkspace();
        List<OpsDtos.ProjectQuotaUsage> projects = byProject.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
                        .thenComparing(Map.Entry.comparingByKey()))
                .map(e -> new OpsDtos.ProjectQuotaUsage(e.getKey(), e.getValue(), maxProj))
                .toList();
        return new OpsDtos.ConcurrencyQuotaStatus(null, null, maxProj, clusterActive, maxCluster, projects);
    }

    public OpsDtos.ConcurrencyQuotaStatus getProjectStatus(String projectName) {
        int maxProj = props.quotas().maxActiveRunsPerProject();
        int maxCluster = props.quotas().maxClusterActiveRuns();
        int projActive = runStore.countActiveRuns(projectName);
        int clusterActive = runStore.countActiveRuns(null);
        return new OpsDtos.ConcurrencyQuotaStatus(
                projectName,
                projActive,
                maxProj,
                clusterActive,
                maxCluster,
                List.of(new OpsDtos.ProjectQuotaUsage(projectName, projActive, maxProj))
        );
    }

    private boolean withQuotaLock(BooleanSupplier action) {
        String ownerId = "quota-" + UUID.randomUUID();
        boolean acquired = false;
        localLock.lock();
        try {
            acquired = acquireDistributedLock(ownerId);
            return action.getAsBoolean();
        } finally {
            try {
                if (acquired && lockStore != null) {
                    lockStore.release(QUOTA_LOCK_KEY, ownerId);
                }
            } finally {
                localLock.unlock();
            }
        }
    }

    private boolean acquireDistributedLock(String ownerId) {
        if (lockStore == null) return false;
        for (int i = 0; i < 40; i++) {
            if (lockStore.tryAcquire(QUOTA_LOCK_KEY, ownerId, LOCK_TTL)) {
                return true;
            }
            try {
                Thread.sleep(20L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }
}
