package dev.sdg.server.storage;

import dev.sdg.core.generator.QualityReport;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.server.ApiDtos;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Clean domain state for a single Generation or Copy &amp; Mask execution run,
 * decoupled from SSE emitters and storage implementation details.
 */
public final class RunRecord {

    private final String runId;
    private final String workspace;
    private final Instant startedAt;
    private final List<ExportFormat> formats;
    private final Path outputDir;
    private final AtomicLong rowsEmitted = new AtomicLong();
    private volatile long estimatedTargetRows;
    private final AtomicInteger completedTables = new AtomicInteger();
    private volatile int totalTables;
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);

    private volatile String triggeredBy = "local-user";
    private volatile String status = "PENDING";
    private volatile Instant finishedAt;
    private volatile String currentTable;
    private volatile QualityReport qualityReport;
    private volatile Map<String, Long> postLoadCounts = Map.of();
    private volatile ApiDtos.CopyMaskAudit copyMaskAudit;
    private volatile BulkLoadReport bulkLoadReport;
    private volatile Map<String, Path> manifestsByDataSource = Map.of();
    private volatile List<String> exportedFiles = List.of();
    private volatile List<ApiDtos.ExportedFileInfo> fileDetails = List.of();
    private volatile String error;
    private volatile boolean approvalRequired;
    private volatile String approvalReason;
    private volatile String requestedByUserId;
    private volatile String approvedBy;
    private volatile Instant approvedAt;
    private volatile String rejectionReason;
    private volatile String deferredRequestJson;
    private volatile boolean artifactsExpired;

    public RunRecord(String runId, String workspace, List<ExportFormat> formats, Path outputDir) {
        this(runId, workspace, formats, outputDir, Instant.now());
    }

    public RunRecord(String runId, String workspace, List<ExportFormat> formats, Path outputDir, Instant startedAt) {
        this.runId = runId;
        this.workspace = workspace;
        this.formats = formats;
        this.outputDir = outputDir;
        this.startedAt = startedAt;
    }

    public String runId() { return runId; }
    public String workspace() { return workspace; }
    public Instant startedAt() { return startedAt; }
    public List<ExportFormat> formats() { return formats; }
    public Path outputDir() { return outputDir; }
    public AtomicLong rowsEmitted() { return rowsEmitted; }
    public boolean isCancelRequested() { return cancelRequested.get(); }
    public void requestCancel() { cancelRequested.set(true); }

    public String triggeredBy() { return triggeredBy; }
    public void setTriggeredBy(String triggeredBy) {
        if (triggeredBy == null || triggeredBy.isBlank()) {
            this.triggeredBy = "local-user";
        } else {
            String trimmed = triggeredBy.trim();
            this.triggeredBy = trimmed.length() > 128 ? trimmed.substring(0, 128) : trimmed;
        }
    }

    public String status() { return status; }
    public void setStatus(String status) { this.status = status; }

    public Instant finishedAt() { return finishedAt; }
    public void setFinishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }

    public String currentTable() { return currentTable; }
    public void setCurrentTable(String currentTable) { this.currentTable = currentTable; }

    public QualityReport qualityReport() { return qualityReport; }
    public void setQualityReport(QualityReport qualityReport) { this.qualityReport = qualityReport; }

    public Map<String, Long> postLoadCounts() { return postLoadCounts; }
    public void setPostLoadCounts(Map<String, Long> postLoadCounts) { this.postLoadCounts = postLoadCounts; }

    public ApiDtos.CopyMaskAudit copyMaskAudit() { return copyMaskAudit; }
    public void setCopyMaskAudit(ApiDtos.CopyMaskAudit copyMaskAudit) { this.copyMaskAudit = copyMaskAudit; }

    public BulkLoadReport bulkLoadReport() { return bulkLoadReport; }
    public void setBulkLoadReport(BulkLoadReport bulkLoadReport) { this.bulkLoadReport = bulkLoadReport; }

    public Map<String, Path> manifestsByDataSource() { return manifestsByDataSource; }
    public void setManifestsByDataSource(Map<String, Path> manifestsByDataSource) {
        this.manifestsByDataSource = manifestsByDataSource;
    }

    public List<String> exportedFiles() { return exportedFiles; }
    public void setExportedFiles(List<String> exportedFiles) { this.exportedFiles = exportedFiles; }

    public List<ApiDtos.ExportedFileInfo> fileDetails() { return fileDetails; }
    public void setFileDetails(List<ApiDtos.ExportedFileInfo> fileDetails) { this.fileDetails = fileDetails; }

    public String error() { return error; }
    public void setError(String error) { this.error = error; }

    public long estimatedTargetRows() { return estimatedTargetRows; }
    public void setEstimatedTargetRows(long v) { this.estimatedTargetRows = Math.max(0L, v); }
    public int completedTables() { return completedTables.get(); }
    public void setCompletedTables(int v) { completedTables.set(Math.max(0, v)); }
    public int incrementCompletedTables() { return completedTables.incrementAndGet(); }
    public int totalTables() { return totalTables; }
    public void setTotalTables(int v) { this.totalTables = Math.max(0, v); }

    public boolean approvalRequired() { return approvalRequired; }
    public void setApprovalRequired(boolean approvalRequired) { this.approvalRequired = approvalRequired; }
    public String approvalReason() { return approvalReason; }
    public void setApprovalReason(String approvalReason) { this.approvalReason = approvalReason; }
    public String requestedByUserId() { return requestedByUserId; }
    public void setRequestedByUserId(String requestedByUserId) { this.requestedByUserId = requestedByUserId; }
    public String approvedBy() { return approvedBy; }
    public void setApprovedBy(String approvedBy) { this.approvedBy = approvedBy; }
    public Instant approvedAt() { return approvedAt; }
    public void setApprovedAt(Instant approvedAt) { this.approvedAt = approvedAt; }
    public String rejectionReason() { return rejectionReason; }
    public void setRejectionReason(String rejectionReason) { this.rejectionReason = rejectionReason; }
    public String deferredRequestJson() { return deferredRequestJson; }
    public void setDeferredRequestJson(String deferredRequestJson) { this.deferredRequestJson = deferredRequestJson; }
    public boolean artifactsExpired() { return artifactsExpired; }
    public void setArtifactsExpired(boolean artifactsExpired) { this.artifactsExpired = artifactsExpired; }

    public boolean isTerminal() {
        return !"RUNNING".equals(status)
                && !"PENDING".equals(status)
                && !"APPROVAL_PENDING".equals(status)
                && !"CANCELLING".equals(status);
    }

    public ApiDtos.RunStatusResponse toResponse() {
        List<String> manifestSources = List.copyOf(manifestsByDataSource.keySet());
        return new ApiDtos.RunStatusResponse(
                runId, workspace, triggeredBy, status, startedAt, finishedAt, formats,
                currentTable, rowsEmitted.get(), !manifestSources.isEmpty(), manifestSources,
                exportedFiles, fileDetails, qualityReport, postLoadCounts, copyMaskAudit, bulkLoadReport, error,
                estimatedTargetRows, completedTables.get(), totalTables,
                qualityReport != null ? qualityReport.chaosManifest() : null,
                approvalRequired, approvalReason, requestedByUserId, approvedBy, approvedAt,
                rejectionReason, artifactsExpired
        );
    }
}
