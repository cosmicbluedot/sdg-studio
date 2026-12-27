package dev.sdg.server.storage;

import dev.sdg.server.ApiDtos;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.api.OpsDtos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Automated and on-demand Artifact Retention Garbage Collector across both
 * {@link FilesystemArtifactStore} and {@link S3ArtifactStore}. Protects active and
 * {@code APPROVAL_PENDING} runs and preserves run/audit metadata history by setting
 * {@code artifacts_expired = true}.
 */
@Service
public class ArtifactRetentionService {

    private static final Logger log = LoggerFactory.getLogger(ArtifactRetentionService.class);
    private static final String LOCK_KEY = "retention_gc_run";
    private static final Duration LOCK_TTL = Duration.ofMinutes(5);

    private final RunStore runStore;
    private final ArtifactStore artifactStore;
    private final AuditStore auditStore;
    private final DistributedLockStore lockStore;
    private final SdgProperties props;
    private volatile Instant lastRunAt;
    private volatile OpsDtos.RetentionGcReport lastReport;

    public ArtifactRetentionService(
            RunStore runStore,
            ArtifactStore artifactStore,
            AuditStore auditStore,
            DistributedLockStore lockStore,
            SdgProperties props
    ) {
        this.runStore = runStore;
        this.artifactStore = artifactStore;
        this.auditStore = auditStore;
        this.lockStore = lockStore;
        this.props = props;
    }

    @Scheduled(cron = "${sdg.retention.cron:0 0 3 * * *}")
    public void scheduledRetentionGc() {
        if (!props.retention().isEnabled()) {
            return;
        }
        runGc(props.retention().isDryRun());
    }

    public OpsDtos.RetentionStatus getStatus() {
        SdgProperties.RetentionProperties r = props.retention();
        return new OpsDtos.RetentionStatus(
                r.isEnabled(),
                r.maxAgeDays(),
                r.maxRunsPerProject(),
                r.maxArtifactBytesPerProject(),
                r.isDryRun(),
                r.cron(),
                lastRunAt,
                lastReport
        );
    }

    public OpsDtos.RetentionGcReport runGc(boolean dryRun) {
        String ownerId = "retention-" + UUID.randomUUID();
        boolean acquired = lockStore == null || lockStore.tryAcquire(LOCK_KEY, ownerId, LOCK_TTL);
        if (!acquired) {
            return new OpsDtos.RetentionGcReport(
                    dryRun, 0, 0, 0, 0L, List.of(), Instant.now(),
                    List.of("Retention GC skipped: another replica currently holds retention_gc_run lock."));
        }
        try {
            OpsDtos.RetentionGcReport report = executeGc(dryRun);
            lastRunAt = report.executedAt();
            lastReport = report;
            return report;
        } finally {
            if (lockStore != null) {
                lockStore.release(LOCK_KEY, ownerId);
            }
        }
    }

    private OpsDtos.RetentionGcReport executeGc(boolean dryRun) {
        SdgProperties.RetentionProperties cfg = props.retention();
        Instant now = Instant.now();
        Instant ageCutoff = cfg.maxAgeDays() > 0 ? now.minus(Duration.ofDays(cfg.maxAgeDays())) : null;
        int maxRunsPerProject = cfg.maxRunsPerProject();
        long maxBytesPerProject = cfg.maxArtifactBytesPerProject();

        // Only terminal, non-expired runs (never PENDING, APPROVAL_PENDING, RUNNING, CANCELLING)
        List<RunRecord> allTerminal = runStore.findTerminalRunsForRetention(null).stream()
                .filter(RunRecord::isTerminal)
                .filter(r -> !r.artifactsExpired())
                .sorted(Comparator.comparing(RunRecord::startedAt).thenComparing(RunRecord::runId))
                .toList();

        Map<String, List<RunRecord>> byProject = new LinkedHashMap<>();
        for (RunRecord r : allTerminal) {
            byProject.computeIfAbsent(r.workspace(), _ -> new ArrayList<>()).add(r);
        }

        Set<String> pruneIds = new LinkedHashSet<>();
        Map<String, List<ApiDtos.ExportedFileInfo>> detailsCache = new HashMap<>();

        for (Map.Entry<String, List<RunRecord>> entry : byProject.entrySet()) {
            List<RunRecord> projRuns = entry.getValue(); // oldest-first
            List<RunRecord> surviving = new ArrayList<>();

            for (RunRecord r : projRuns) {
                Instant refTime = r.finishedAt() != null ? r.finishedAt() : r.startedAt();
                if (ageCutoff != null && refTime != null && refTime.isBefore(ageCutoff)) {
                    pruneIds.add(r.runId());
                } else {
                    surviving.add(r);
                }
            }

            if (maxRunsPerProject > 0 && surviving.size() > maxRunsPerProject) {
                int excess = surviving.size() - maxRunsPerProject;
                for (int i = 0; i < excess; i++) {
                    pruneIds.add(surviving.get(i).runId());
                }
                surviving = new ArrayList<>(surviving.subList(excess, surviving.size()));
            }

            if (maxBytesPerProject > 0 && !surviving.isEmpty()) {
                long totalBytes = 0L;
                Map<String, Long> bytesByRun = new HashMap<>();
                for (RunRecord r : surviving) {
                    long b = computeRunBytes(r, detailsCache);
                    bytesByRun.put(r.runId(), b);
                    totalBytes += b;
                }
                for (RunRecord r : surviving) {
                    if (totalBytes <= maxBytesPerProject) break;
                    pruneIds.add(r.runId());
                    totalBytes -= bytesByRun.getOrDefault(r.runId(), 0L);
                }
            }
        }

        List<String> prunedRunIds = new ArrayList<>();
        int totalFiles = 0;
        long totalBytes = 0L;
        List<String> notes = new ArrayList<>();

        for (RunRecord r : allTerminal) {
            if (!pruneIds.contains(r.runId())) continue;
            String safeWs = WorkspaceService.sanitizeWorkspaceName(r.workspace());
            if (dryRun) {
                List<ApiDtos.ExportedFileInfo> files = resolveRunDetails(r, safeWs, detailsCache);
                totalFiles += files.size();
                totalBytes += files.stream().mapToLong(ApiDtos.ExportedFileInfo::sizeBytes).sum();
                prunedRunIds.add(r.runId());
            } else {
                try {
                    ArtifactStore.DeletedArtifactsResult del =
                            artifactStore.deleteRunArtifacts(safeWs, r.runId(), r.outputDir());
                    runStore.markArtifactsExpired(r.runId());
                    totalFiles += del.filesDeleted();
                    totalBytes += del.bytesReclaimed();
                    prunedRunIds.add(r.runId());
                    auditStore.record("system-retention", "retention@sdg.studio",
                            "ARTIFACTS_PRUNED", r.workspace(), null,
                            Map.of("runId", r.runId(),
                                    "filesDeleted", del.filesDeleted(),
                                    "bytesReclaimed", del.bytesReclaimed()));
                } catch (Exception e) {
                    log.warn("Retention GC failed deleting artifacts for run {}: {}", r.runId(), e.getMessage());
                    notes.add("Failed pruning " + r.runId() + ": " + e.getMessage());
                }
            }
        }

        return new OpsDtos.RetentionGcReport(
                dryRun,
                allTerminal.size(),
                prunedRunIds.size(),
                totalFiles,
                totalBytes,
                List.copyOf(prunedRunIds),
                now,
                List.copyOf(notes)
        );
    }

    private long computeRunBytes(RunRecord r, Map<String, List<ApiDtos.ExportedFileInfo>> cache) {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(r.workspace());
        return resolveRunDetails(r, safeWs, cache).stream()
                .mapToLong(ApiDtos.ExportedFileInfo::sizeBytes)
                .sum();
    }

    private List<ApiDtos.ExportedFileInfo> resolveRunDetails(
            RunRecord r, String safeWs, Map<String, List<ApiDtos.ExportedFileInfo>> cache
    ) {
        return cache.computeIfAbsent(r.runId(), _ -> {
            if (r.fileDetails() != null && !r.fileDetails().isEmpty()) {
                return r.fileDetails();
            }
            try {
                List<ApiDtos.ExportedFileInfo> listed = artifactStore.listRunArtifacts(safeWs, r.runId(), r.outputDir());
                return listed != null ? listed : List.of();
            } catch (Exception e) {
                return List.of();
            }
        });
    }
}
