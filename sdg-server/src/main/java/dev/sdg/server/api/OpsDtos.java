package dev.sdg.server.api;

import dev.sdg.exporters.ExportFormat;

import java.time.Instant;
import java.util.List;

/**
 * REST request and response DTOs for Day-2 enterprise operations, four-eyes approvals,
 * retention garbage collection, concurrency quotas, and KMS status.
 */
public final class OpsDtos {

    private OpsDtos() {}

    public record ApprovalPending(
            String runId,
            String workspace,
            String status,
            String approvalReason,
            String requestedByUserId,
            String triggeredBy,
            Instant startedAt,
            List<ExportFormat> formats
    ) {}

    public record ApproveRunRequest(String comment) {}

    public record RejectRunRequest(String reason) {}

    public record RetentionGcReport(
            boolean dryRun,
            int runsEvaluated,
            int runsPruned,
            int filesDeleted,
            long bytesReclaimed,
            List<String> prunedRunIds,
            Instant executedAt,
            List<String> notes
    ) {}

    public record RetentionStatus(
            boolean enabled,
            int maxAgeDays,
            int maxRunsPerProject,
            long maxArtifactBytesPerProject,
            boolean dryRun,
            String cron,
            Instant lastRunAt,
            RetentionGcReport lastReport
    ) {}

    public record ProjectQuotaUsage(
            String project,
            int activeRuns,
            int limit
    ) {}

    public record ConcurrencyQuotaStatus(
            String project,
            Integer projectActiveRuns,
            int maxActiveRunsPerProject,
            int clusterActiveRuns,
            int maxClusterActiveRuns,
            List<ProjectQuotaUsage> projects
    ) {}

    public record KmsStatus(
            String provider,
            String activeKeyId,
            String signingAlgorithm,
            boolean keyringEnabled,
            String activeSecretKid,
            int totalKeys,
            int retiredVerifyKeys,
            boolean dynamicCredentialsEnabled,
            String vaultAddr,
            String awsRegion
    ) {}
}
