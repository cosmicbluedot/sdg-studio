package dev.sdg.server;

import dev.sdg.core.config.ChaosConfig;
import dev.sdg.core.config.DataSourceConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaDiff;
import dev.sdg.core.schema.TableDef;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcBatchExporter;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * REST request and response DTOs for {@code sdg-server}.
 */
public final class ApiDtos {

    private ApiDtos() {}

    public record WorkspaceSummary(
            String name,
            DialectType dialect,
            long seed,
            int ddlFileCount,
            int tableCount,
            int dataSourceCount,
            List<String> ddlFiles,
            List<DataSourceConfig> dataSources,
            boolean sample,
            int version,
            String myRole,
            List<String> myPermissions
    ) {}

    public record CreateWorkspaceRequest(
            String name,
            DialectType dialect,
            Long seed,
            Integer defaultRows
    ) {}

    public record AddDataSourceRequest(
            String id,
            String name,
            DialectType dialect
    ) {}

    public record SchemaResponse(
            String workspace,
            DialectType dialect,
            List<DataSourceConfig> dataSources,
            List<TableDef> tables,
            GenerationPlan plan,
            List<String> validationIssues,
            List<ValidationIssue> detailedValidationIssues,
            SchemaDiff diff
    ) {
        public SchemaResponse(
                String workspace,
                DialectType dialect,
                List<DataSourceConfig> dataSources,
                List<TableDef> tables,
                GenerationPlan plan,
                List<String> validationIssues,
                SchemaDiff diff
        ) {
            this(workspace, dialect, dataSources, tables, plan, validationIssues, List.of(), diff);
        }
    }

    public record DbConnectionRequest(
            String jdbcUrl,
            String username,
            String password,
            DialectType dialect,
            List<String> schemas,
            String dataSourceId,
            List<String> includeTables
    ) {}

    public record DbDiscoverResponse(
            List<String> items,
            String error
    ) {}

    public record ResolveDependenciesRequest(
            String jdbcUrl,
            String username,
            String password,
            DialectType dialect,
            List<String> schemas,
            List<String> selectedTables,
            Boolean includeParents,
            Boolean includeChildren,
            Integer childDepth
    ) {}

    public record ResolveDependenciesResponse(
            List<String> selectedTables,
            List<String> addedParents,
            List<String> addedChildren,
            Map<String, String> reasons,
            List<String> allTables,
            String error
    ) {}

    public record DriverDialectStatus(
            DialectType dialect,
            String displayName,
            boolean available,
            String driverClass,
            String sampleJarHint,
            String bulkLoaderCapability
    ) {}

    public record DriversResponse(
            List<DriverDialectStatus> dialects,
            List<String> uploadedJars
    ) {}

    public record DbTestResponse(
            boolean connected,
            String productName,
            String productVersion,
            String error
    ) {}

    public record PreviewRequest(
            String table,
            Integer sampleSize,
            ProjectConfig configOverride
    ) {}

    public record PreviewResponse(
            String table,
            List<String> columns,
            List<Map<String, Object>> rows
    ) {}

    public record GraphPreviewRequest(
            Integer rowsPerTable,
            List<String> subsetTables,
            Boolean includeChildTables
    ) {}

    public record GraphPreviewResponse(
            List<PreviewResponse> tables
    ) {}

    public record CopyMaskRequest(
            String sourceDataSourceId,
            String sourceJdbcUrl,
            String sourceUsername,
            String sourcePassword,
            DialectType sourceDialect,
            String targetJdbcUrl,
            String targetUsername,
            String targetPassword,
            JdbcBatchExporter.LoadMode targetLoadMode,
            Boolean allowProdOverride,
            Boolean allowSameDatabase,
            dev.sdg.core.config.MaskingConfig.FkHandlingMode fkMode,
            Boolean revalidateConstraints,
            Boolean preserveSourceIds,
            List<ExportFormat> formats,
            Long seed,
            String maskSecret,
            Integer maxRowsPerTable,
            Integer batchCommitSize,
            Integer parallelism,
            List<String> includedTables,
            Map<String, String> tableWhereClauses,
            Map<String, Integer> tableRowLimits,
            Map<String, Map<String, dev.sdg.core.generator.DataMasker.MaskStrategy>> masksByTable,
            dev.sdg.core.config.SubsetConfig subset,
            Map<String, Map<String, dev.sdg.core.config.FpeColumnConfig>> fpeOptions,
            BulkLoadMode bulkLoadMode,
            Boolean allowLocalInfile,
            Boolean generateBulkScripts,
            dev.sdg.core.config.SubsetConfig.SubsetExecutionMode executionMode,
            Boolean resume,
            String resumeRunId,
            String incrementalColumn,
            String since,
            Boolean requireApproval,
            String approvalReason,
            Integer queryTimeoutSeconds
    ) {
        public CopyMaskRequest(
                String sourceDataSourceId, String sourceJdbcUrl, String sourceUsername, String sourcePassword,
                DialectType sourceDialect, String targetJdbcUrl, String targetUsername, String targetPassword,
                JdbcBatchExporter.LoadMode targetLoadMode, Boolean allowProdOverride, Boolean allowSameDatabase,
                dev.sdg.core.config.MaskingConfig.FkHandlingMode fkMode, Boolean revalidateConstraints,
                Boolean preserveSourceIds, List<ExportFormat> formats, Long seed, String maskSecret,
                Integer maxRowsPerTable, Integer batchCommitSize, Integer parallelism,
                List<String> includedTables, Map<String, String> tableWhereClauses,
                Map<String, Integer> tableRowLimits,
                Map<String, Map<String, dev.sdg.core.generator.DataMasker.MaskStrategy>> masksByTable,
                dev.sdg.core.config.SubsetConfig subset,
                Map<String, Map<String, dev.sdg.core.config.FpeColumnConfig>> fpeOptions,
                BulkLoadMode bulkLoadMode, Boolean allowLocalInfile, Boolean generateBulkScripts
        ) {
            this(sourceDataSourceId, sourceJdbcUrl, sourceUsername, sourcePassword, sourceDialect,
                    targetJdbcUrl, targetUsername, targetPassword, targetLoadMode, allowProdOverride,
                    allowSameDatabase, fkMode, revalidateConstraints, preserveSourceIds, formats, seed,
                    maskSecret, maxRowsPerTable, batchCommitSize, parallelism, includedTables,
                    tableWhereClauses, tableRowLimits, masksByTable, subset, fpeOptions, bulkLoadMode,
                    allowLocalInfile, generateBulkScripts, null, null, null, null, null, null, null, null);
        }
    }

    public record CopyMaskPreviewRequest(
            String sourceDataSourceId,
            String sourceJdbcUrl,
            String sourceUsername,
            String sourcePassword,
            DialectType sourceDialect,
            String targetJdbcUrl,
            String targetUsername,
            String targetPassword,
            dev.sdg.core.config.MaskingConfig.FkHandlingMode fkMode,
            Long seed,
            String maskSecret,
            Integer sampleRows,
            List<String> includedTables,
            Map<String, String> tableWhereClauses,
            Map<String, Map<String, dev.sdg.core.generator.DataMasker.MaskStrategy>> masksByTable,
            dev.sdg.core.config.SubsetConfig subset,
            Map<String, Map<String, dev.sdg.core.config.FpeColumnConfig>> fpeOptions
    ) {}

    public record CopyMaskPolicyReportRequest(
            List<String> includedTables,
            Map<String, Map<String, dev.sdg.core.generator.DataMasker.MaskStrategy>> masksByTable,
            Map<String, Map<String, String>> exemptions
    ) {}

    public record PiiPolicyReportResponse(
            int totalTablesEvaluated,
            int detectedPiiColumns,
            int maskedColumns,
            int exemptedColumns,
            int unmaskedBlockers,
            int fkDriftWarnings,
            boolean passed,
            boolean passedStrict,
            List<dev.sdg.core.masking.PiiPolicyGateEvaluator.PiiColumnFinding> findings
    ) {
        public PiiPolicyReportResponse {
            findings = findings == null ? List.of() : List.copyOf(findings);
        }

        public static PiiPolicyReportResponse from(dev.sdg.core.masking.PiiPolicyGateEvaluator.PiiPolicyReport report) {
            return new PiiPolicyReportResponse(
                    report.totalTablesEvaluated(),
                    report.detectedPiiColumns(),
                    report.maskedColumns(),
                    report.exemptedColumns(),
                    report.unmaskedBlockers(),
                    report.fkDriftWarnings(),
                    report.passed(),
                    report.passedStrict(),
                    report.findings()
            );
        }
    }

    public record CopyMaskAudit(
            long totalRowsCopied,
            long totalValuesMasked,
            long piiLeakChecksFailed,
            long durationMs,
            double rowsPerSecond,
            int parallelismUsed,
            dev.sdg.core.config.MaskingConfig.FkHandlingMode fkMode,
            Map<String, Long> rowsByTable,
            List<String> maskedColumns,
            List<String> warnings,
            BulkLoadReport bulkLoadReport
    ) {}

    public record CopyMaskResponse(
            String runId,
            long totalRowsCopied,
            long totalValuesMasked,
            long piiLeakChecksFailed,
            long durationMs,
            double rowsPerSecond,
            int parallelismUsed,
            dev.sdg.core.config.MaskingConfig.FkHandlingMode fkMode,
            Map<String, Long> rowsByTable,
            List<String> maskedColumns,
            List<String> warnings,
            List<String> exportedFiles,
            BulkLoadReport bulkLoadReport
    ) {}

    public record JdbcTargetSpec(
            String jdbcUrl,
            String username,
            String password,
            JdbcBatchExporter.LoadMode loadMode,
            Boolean allowProdOverride,
            BulkLoadMode bulkLoadMode,
            Boolean allowLocalInfile,
            Boolean provisionMissingTables
    ) {
        public JdbcTargetSpec(
                String jdbcUrl,
                String username,
                String password,
                JdbcBatchExporter.LoadMode loadMode,
                Boolean allowProdOverride,
                BulkLoadMode bulkLoadMode,
                Boolean allowLocalInfile
        ) {
            this(jdbcUrl, username, password, loadMode, allowProdOverride, bulkLoadMode, allowLocalInfile, null);
        }
    }

    public record GenerateRequest(
            List<ExportFormat> formats,
            Long seedOverride,
            String jdbcUrl,
            String username,
            String password,
            JdbcBatchExporter.LoadMode loadMode,
            Boolean allowProdOverride,
            Boolean introspectLive,
            List<String> schemas,
            Map<String, JdbcTargetSpec> jdbcTargets,
            List<String> subsetTables,
            Boolean includeChildTables,
            BulkLoadMode bulkLoadMode,
            Boolean allowLocalInfile,
            Boolean generateBulkScripts,
            Boolean provisionMissingTables,
            Integer workers,
            String parquetCompression,
            Boolean parquetLogicalTypes,
            Boolean noManifest,
            ChaosConfig chaosConfig,
            Boolean requireApproval,
            String approvalReason
    ) {
        public static GenerateRequest empty() {
            return new GenerateRequest(
                    null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null, null, null);
        }

        public GenerateRequest(
                List<ExportFormat> formats, Long seedOverride, String jdbcUrl, String username, String password,
                JdbcBatchExporter.LoadMode loadMode, Boolean allowProdOverride, Boolean introspectLive,
                List<String> schemas, Map<String, JdbcTargetSpec> jdbcTargets, List<String> subsetTables,
                Boolean includeChildTables, BulkLoadMode bulkLoadMode, Boolean allowLocalInfile,
                Boolean generateBulkScripts, Boolean provisionMissingTables, Integer workers,
                String parquetCompression, Boolean parquetLogicalTypes, Boolean noManifest, ChaosConfig chaosConfig
        ) {
            this(formats, seedOverride, jdbcUrl, username, password, loadMode, allowProdOverride,
                    introspectLive, schemas, jdbcTargets, subsetTables, includeChildTables,
                    bulkLoadMode, allowLocalInfile, generateBulkScripts, provisionMissingTables,
                    workers, parquetCompression, parquetLogicalTypes, noManifest, chaosConfig, null, null);
        }

        public GenerateRequest(
                List<ExportFormat> formats, Long seedOverride, String jdbcUrl, String username, String password,
                JdbcBatchExporter.LoadMode loadMode, Boolean allowProdOverride, Boolean introspectLive,
                List<String> schemas, Map<String, JdbcTargetSpec> jdbcTargets, List<String> subsetTables,
                Boolean includeChildTables, BulkLoadMode bulkLoadMode, Boolean allowLocalInfile,
                Boolean generateBulkScripts
        ) {
            this(formats, seedOverride, jdbcUrl, username, password, loadMode, allowProdOverride,
                    introspectLive, schemas, jdbcTargets, subsetTables, includeChildTables,
                    bulkLoadMode, allowLocalInfile, generateBulkScripts, null, null, null, null, null, null, null, null);
        }

        public GenerateRequest(
                List<ExportFormat> formats, Long seedOverride, String jdbcUrl, String username, String password,
                JdbcBatchExporter.LoadMode loadMode, Boolean allowProdOverride, Boolean introspectLive,
                List<String> schemas, Map<String, JdbcTargetSpec> jdbcTargets, List<String> subsetTables,
                Boolean includeChildTables, BulkLoadMode bulkLoadMode, Boolean allowLocalInfile,
                Boolean generateBulkScripts, Boolean provisionMissingTables
        ) {
            this(formats, seedOverride, jdbcUrl, username, password, loadMode, allowProdOverride,
                    introspectLive, schemas, jdbcTargets, subsetTables, includeChildTables,
                    bulkLoadMode, allowLocalInfile, generateBulkScripts, provisionMissingTables,
                    null, null, null, null, null, null, null);
        }

        public GenerateRequest(
                List<ExportFormat> formats, Long seedOverride, String jdbcUrl, String username, String password,
                JdbcBatchExporter.LoadMode loadMode, Boolean allowProdOverride, Boolean introspectLive,
                List<String> schemas, Map<String, JdbcTargetSpec> jdbcTargets, List<String> subsetTables,
                Boolean includeChildTables, BulkLoadMode bulkLoadMode, Boolean allowLocalInfile,
                Boolean generateBulkScripts, Boolean provisionMissingTables, Integer workers,
                String parquetCompression, Boolean parquetLogicalTypes, Boolean noManifest
        ) {
            this(formats, seedOverride, jdbcUrl, username, password, loadMode, allowProdOverride,
                    introspectLive, schemas, jdbcTargets, subsetTables, includeChildTables,
                    bulkLoadMode, allowLocalInfile, generateBulkScripts, provisionMissingTables,
                    workers, parquetCompression, parquetLogicalTypes, noManifest, null, null, null);
        }
    }

    public record RollbackRequest(
            String jdbcUrl,
            String username,
            String password,
            Integer chunkSize,
            Map<String, JdbcTargetSpec> jdbcTargets
    ) {}

    public record ExportedFileInfo(
            String path,
            String category,
            long sizeBytes
    ) {}

    public record RunStatusResponse(
            String runId,
            String workspace,
            String triggeredBy,
            String status,
            Instant startedAt,
            Instant finishedAt,
            List<ExportFormat> formats,
            String currentTable,
            long rowsEmitted,
            boolean hasManifest,
            List<String> manifestDataSources,
            List<String> exportedFiles,
            List<ExportedFileInfo> fileDetails,
            QualityReport qualityReport,
            Map<String, Long> postLoadCounts,
            CopyMaskAudit copyMaskAudit,
            BulkLoadReport bulkLoadReport,
            String error,
            long estimatedTargetRows,
            int completedTables,
            int totalTables,
            QualityReport.ChaosManifest chaosManifest,
            boolean approvalRequired,
            String approvalReason,
            String requestedByUserId,
            String approvedBy,
            Instant approvedAt,
            String rejectionReason,
            boolean artifactsExpired
    ) {
        public RunStatusResponse(
                String runId, String workspace, String triggeredBy, String status, Instant startedAt, Instant finishedAt,
                List<ExportFormat> formats, String currentTable, long rowsEmitted, boolean hasManifest,
                List<String> manifestDataSources, List<String> exportedFiles, List<ExportedFileInfo> fileDetails,
                QualityReport qualityReport, Map<String, Long> postLoadCounts, CopyMaskAudit copyMaskAudit,
                BulkLoadReport bulkLoadReport, String error
        ) {
            this(runId, workspace, triggeredBy, status, startedAt, finishedAt, formats,
                    currentTable, rowsEmitted, hasManifest, manifestDataSources,
                    exportedFiles, fileDetails, qualityReport, postLoadCounts, copyMaskAudit,
                    bulkLoadReport, error, 0L, 0, 0,
                    qualityReport != null ? qualityReport.chaosManifest() : null,
                    false, null, null, null, null, null, false);
        }

        public RunStatusResponse(
                String runId, String workspace, String triggeredBy, String status, Instant startedAt, Instant finishedAt,
                List<ExportFormat> formats, String currentTable, long rowsEmitted, boolean hasManifest,
                List<String> manifestDataSources, List<String> exportedFiles, List<ExportedFileInfo> fileDetails,
                QualityReport qualityReport, Map<String, Long> postLoadCounts, CopyMaskAudit copyMaskAudit,
                BulkLoadReport bulkLoadReport, String error, long estimatedTargetRows, int completedTables, int totalTables
        ) {
            this(runId, workspace, triggeredBy, status, startedAt, finishedAt, formats,
                    currentTable, rowsEmitted, hasManifest, manifestDataSources,
                    exportedFiles, fileDetails, qualityReport, postLoadCounts, copyMaskAudit,
                    bulkLoadReport, error, estimatedTargetRows, completedTables, totalTables,
                    qualityReport != null ? qualityReport.chaosManifest() : null,
                    false, null, null, null, null, null, false);
        }

        public RunStatusResponse(
                String runId, String workspace, String triggeredBy, String status, Instant startedAt, Instant finishedAt,
                List<ExportFormat> formats, String currentTable, long rowsEmitted, boolean hasManifest,
                List<String> manifestDataSources, List<String> exportedFiles, List<ExportedFileInfo> fileDetails,
                QualityReport qualityReport, Map<String, Long> postLoadCounts, CopyMaskAudit copyMaskAudit,
                BulkLoadReport bulkLoadReport, String error, long estimatedTargetRows, int completedTables,
                int totalTables, QualityReport.ChaosManifest chaosManifest
        ) {
            this(runId, workspace, triggeredBy, status, startedAt, finishedAt, formats,
                    currentTable, rowsEmitted, hasManifest, manifestDataSources,
                    exportedFiles, fileDetails, qualityReport, postLoadCounts, copyMaskAudit,
                    bulkLoadReport, error, estimatedTargetRows, completedTables, totalTables, chaosManifest,
                    false, null, null, null, null, null, false);
        }
    }

    public record ParquetColumnSchema(String name, String type, boolean nullable) {}

    public record ParquetPreviewResponse(
            String runId,
            String file,
            long totalRows,
            int rowGroupCount,
            String codec,
            List<ParquetColumnSchema> schema,
            List<Map<String, Object>> rows
    ) {}
}
