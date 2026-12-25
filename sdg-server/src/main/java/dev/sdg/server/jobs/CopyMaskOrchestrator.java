package dev.sdg.server.jobs;

import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.RunCancelledException;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.BulkLoadScriptGenerator;
import dev.sdg.exporters.CompositeRowSink;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JdbcCopyAndMaskRunner;
import dev.sdg.exporters.TargetFkManager;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Orchestrates Copy &amp; Mask dry-run previews and high-speed parallel/sequential masked migrations.
 */
@Component
public class CopyMaskOrchestrator {

    private final WorkspaceService workspaceService;
    private final RunStore runStore;
    private final RunEventBroadcaster broadcaster;
    private final SdgProperties props;
    private final ServerSecretService secrets;

    public CopyMaskOrchestrator(
            WorkspaceService workspaceService,
            RunStore runStore,
            RunEventBroadcaster broadcaster,
            SdgProperties props,
            ServerSecretService secrets
    ) {
        this.workspaceService = workspaceService;
        this.runStore = runStore;
        this.broadcaster = broadcaster;
        this.props = props;
        this.secrets = secrets;
    }

    public void validateRequest(ApiDtos.CopyMaskRequest req) {
        JdbcSecurityValidator.validateJdbcUrl(req.sourceJdbcUrl());
        if (Boolean.TRUE.equals(req.allowLocalInfile()) && !props.isMysqlLocalInfileAllowed()) {
            throw new SecurityException(
                    "MySQL LOAD DATA LOCAL INFILE is disabled by server policy (set SDG_ALLOW_MYSQL_LOCAL_INFILE=true to enable).");
        }
        if (req.formats() != null && req.formats().contains(ExportFormat.JDBC)) {
            if (req.targetJdbcUrl() == null || req.targetJdbcUrl().isBlank()) {
                throw new IllegalArgumentException("targetJdbcUrl is required when Direct DB (JDBC) output is selected");
            }
            JdbcSecurityValidator.validateJdbcUrl(req.targetJdbcUrl());
            JdbcSecurityValidator.assertDistinctSourceAndTarget(
                    req.sourceJdbcUrl(), req.targetJdbcUrl(), Boolean.TRUE.equals(req.allowSameDatabase()));
        }
    }

    public JdbcCopyAndMaskRunner.DryRunPreview preview(
            String workspaceName,
            ApiDtos.CopyMaskPreviewRequest req
    ) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        SchemaModel schema = workspaceService.resolveSchema(safeWs, cfg);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);

        JdbcSecurityValidator.validateJdbcUrl(req.sourceJdbcUrl());
        if (req.targetJdbcUrl() != null && !req.targetJdbcUrl().isBlank()) {
            JdbcSecurityValidator.validateJdbcUrl(req.targetJdbcUrl());
        }

        CopyMaskOptionResolver.ResolvedPreviewOptions resolved =
                CopyMaskOptionResolver.resolvePreviewOptions(cfg, schema, req, secrets);

        Connection targetConn = null;
        DialectType tgtDialect = resolved.srcDialect();
        try (Connection sourceConn = DriverManager.getConnection(
                secrets.resolve(req.sourceJdbcUrl()),
                secrets.resolve(req.sourceUsername()),
                secrets.resolve(req.sourcePassword()))) {
            if (req.targetJdbcUrl() != null && !req.targetJdbcUrl().isBlank()) {
                String resolvedTargetUrl = secrets.resolve(req.targetJdbcUrl());
                tgtDialect = DialectRegistry.detectFromJdbcUrl(resolvedTargetUrl);
                targetConn = DriverManager.getConnection(
                        resolvedTargetUrl,
                        secrets.resolve(req.targetUsername()),
                        secrets.resolve(req.targetPassword()));
            }
            return new JdbcCopyAndMaskRunner().previewAndPreflight(
                    sourceConn, resolved.srcDialect(), targetConn, tgtDialect, plan,
                    resolved.opts(), resolved.masks(), resolved.masker(),
                    req.sampleRows() != null ? req.sampleRows() : 5
            );
        } finally {
            if (targetConn != null) {
                try { targetConn.close(); } catch (Exception ignored) {}
            }
        }
    }

    public JdbcCopyAndMaskRunner.CopyMaskSummary execute(
            RunRecord record,
            ProjectConfig cfg,
            ApiDtos.CopyMaskRequest req
    ) throws Exception {
        record.setStatus("RUNNING");
        broadcaster.broadcast(record);

        SchemaModel schema = workspaceService.resolveSchema(record.workspace(), cfg);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        CopyMaskOptionResolver.ResolvedExecutionOptions resolved =
                CopyMaskOptionResolver.resolveExecutionOptions(cfg, schema, req, secrets);
        cfg.setChunkCommitSize(resolved.effectiveBatchSize());

        JdbcCopyAndMaskRunner runner = new JdbcCopyAndMaskRunner();
        List<TableDef> scopedTables = runner.resolveTargetTables(plan, resolved.opts());
        List<TableId> scopedDeleteOrder = new ArrayList<>(scopedTables.stream().map(TableDef::id).toList());
        Collections.reverse(scopedDeleteOrder);

        boolean hasTargetJdbc = record.formats().contains(ExportFormat.JDBC);
        DialectType tgtDialect = hasTargetJdbc ? DialectRegistry.detectFromJdbcUrl(req.targetJdbcUrl()) : resolved.srcDialect();
        boolean allowLocalInfile = Boolean.TRUE.equals(req.allowLocalInfile());
        if (allowLocalInfile && !props.isMysqlLocalInfileAllowed()) {
            throw new SecurityException(
                    "MySQL LOAD DATA LOCAL INFILE is disabled by server policy (set SDG_ALLOW_MYSQL_LOCAL_INFILE=true to enable).");
        }
        BulkLoadOptions bulkOpts = BulkLoadOptions.of(
                req.bulkLoadMode(), resolved.effectiveBatchSize(), resolved.preserveIds(), allowLocalInfile);
        String optimizedTargetUrl = hasTargetJdbc
                ? BulkLoadOptions.optimizeJdbcUrl(req.targetJdbcUrl(), tgtDialect, bulkOpts) : null;

        List<RowSink> fileSinks = CopyMaskOptionResolver.buildFileSinks(
                record, resolved.srcDialect(), schema, resolved.effectiveBatchSize());

        Connection coordTargetConn = null;
        TargetFkManager coordFkManager = null;
        Path manifestPathForRun = null;
        BulkLoadReport bulkLoadReport = null;

        try {
            if (hasTargetJdbc) {
                coordTargetConn = DriverManager.getConnection(
                        optimizedTargetUrl,
                        secrets.resolve(req.targetUsername()),
                        secrets.resolve(req.targetPassword()));
                if (resolved.fkMode() == MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS) {
                    coordFkManager = new TargetFkManager(coordTargetConn, tgtDialect, scopedTables, resolved.revalidate());
                    coordFkManager.suspendForeignKeys();
                }
            }

            boolean useParallel = resolved.parallelism() > 1 && scopedTables.size() > 1;
            JdbcCopyAndMaskRunner.CopyMaskSummary summary;

            if (useParallel) {
                Path manifestTarget = runStore.resolveRunsDir(record.workspace())
                        .resolve(record.runId() + ".manifest.jsonl.gz");
                List<BulkLoadReport.TableLoadStats> parallelStats = new CopyOnWriteArrayList<>();
                long wallStart = System.nanoTime();
                summary = CopyMaskParallelExecutor.execute(
                        secrets, broadcaster, record, cfg, req, plan, resolved.opts(),
                        resolved.masks(), resolved.masker(), runner,
                        resolved.srcDialect(), tgtDialect, optimizedTargetUrl, hasTargetJdbc,
                        resolved.fkMode(), resolved.revalidate(), resolved.preserveIds(), bulkOpts,
                        parallelStats, scopedDeleteOrder, fileSinks, coordTargetConn, manifestTarget);
                if (hasTargetJdbc) {
                    manifestPathForRun = manifestTarget;
                    bulkLoadReport = BulkLoadReport.fromEntries(
                            bulkOpts.mode(), parallelStats, (System.nanoTime() - wallStart) / 1_000_000L);
                }
            } else {
                List<RowSink> allSinks = new ArrayList<>(fileSinks);
                JdbcBatchExporter singleJdbcExporter = null;
                if (hasTargetJdbc) {
                    JdbcBatchExporter.LoadMode mode = req.targetLoadMode() != null
                            ? req.targetLoadMode() : JdbcBatchExporter.LoadMode.APPEND;
                    singleJdbcExporter = new JdbcBatchExporter(
                            coordTargetConn, optimizedTargetUrl, cfg, tgtDialect, plan, mode,
                            Boolean.TRUE.equals(req.allowProdOverride()),
                            runStore.resolveRunsDir(record.workspace()),
                            req.sourceDataSourceId(),
                            resolved.preserveIds(),
                            scopedDeleteOrder
                    );
                    singleJdbcExporter.setBulkLoadOptions(bulkOpts);
                    allSinks.add(singleJdbcExporter);
                    manifestPathForRun = singleJdbcExporter.manifestPath();
                }
                try (Connection sourceConn = DriverManager.getConnection(
                        secrets.resolve(req.sourceJdbcUrl()),
                        secrets.resolve(req.sourceUsername()),
                        secrets.resolve(req.sourcePassword()));
                     CompositeRowSink composite = new CompositeRowSink(allSinks)) {
                    summary = runner.execute(
                            sourceConn, resolved.srcDialect(), plan, resolved.opts(),
                            resolved.masks(), resolved.masker(), composite,
                            (tbl, rowsSoFar) -> {
                                record.setCurrentTable(tbl);
                                record.rowsEmitted().set(rowsSoFar);
                                broadcaster.broadcast(record);
                            },
                            record::isCancelRequested
                    );
                }
                if (singleJdbcExporter != null) {
                    bulkLoadReport = singleJdbcExporter.bulkLoadReport();
                }
            }

            if (Boolean.TRUE.equals(req.generateBulkScripts()) && record.formats().contains(ExportFormat.CSV)) {
                BulkLoadScriptGenerator.writeScripts(
                        record.outputDir().resolve("bulk-loaders"),
                        record.outputDir().resolve("csv"),
                        plan,
                        tgtDialect,
                        schema.dataSourceDialects(),
                        scopedTables
                );
            }

            if (coordTargetConn != null) {
                record.setPostLoadCounts(collectTargetRowCounts(coordTargetConn, tgtDialect, scopedTables));
            }
            if (manifestPathForRun != null) {
                String dsKey = (req.sourceDataSourceId() != null && !req.sourceDataSourceId().isBlank())
                        ? req.sourceDataSourceId() : "default";
                record.setManifestsByDataSource(Map.of(dsKey, manifestPathForRun));
            }

            List<String> allWarnings = new ArrayList<>(summary.warnings());
            if (coordFkManager != null) {
                coordFkManager.close();
                allWarnings.addAll(coordFkManager.warnings());
                coordFkManager = null;
            }

            List<ApiDtos.ExportedFileInfo> details = runStore.collectFileDetails(record.outputDir());
            runStore.publishRunArtifacts(record);
            record.setStatus("COMPLETED");
            record.setFinishedAt(Instant.now());
            record.setCurrentTable(null);
            record.rowsEmitted().set(summary.totalRowsCopied());
            record.setFileDetails(details);
            record.setExportedFiles(details.stream().map(ApiDtos.ExportedFileInfo::path).toList());
            record.setBulkLoadReport(bulkLoadReport);
            record.setCopyMaskAudit(new ApiDtos.CopyMaskAudit(
                    summary.totalRowsCopied(),
                    summary.totalValuesMasked(),
                    summary.piiLeakChecksFailed(),
                    summary.durationMs(),
                    summary.rowsPerSecond(),
                    summary.parallelismUsed(),
                    summary.fkMode(),
                    summary.rowsByTable(),
                    summary.maskedColumns(),
                    List.copyOf(allWarnings),
                    bulkLoadReport
            ));
            runStore.persist(record);
            broadcaster.complete(record);

            return new JdbcCopyAndMaskRunner.CopyMaskSummary(
                    summary.totalRowsCopied(),
                    summary.totalValuesMasked(),
                    summary.piiLeakChecksFailed(),
                    summary.durationMs(),
                    summary.rowsPerSecond(),
                    summary.parallelismUsed(),
                    summary.fkMode(),
                    summary.rowsByTable(),
                    summary.maskedColumns(),
                    List.copyOf(allWarnings)
            );
        } catch (RunCancelledException cancelled) {
            record.setStatus("CANCELLED");
            record.setError(null);
            record.setCurrentTable(null);
            record.setFinishedAt(Instant.now());
            runStore.persist(record);
            broadcaster.complete(record);
            throw cancelled;
        } finally {
            if (coordFkManager != null) {
                try { coordFkManager.close(); } catch (Exception ignored) {}
            }
            if (coordTargetConn != null) {
                try { coordTargetConn.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static Map<String, Long> collectTargetRowCounts(
            Connection targetConn, DialectType tgtDialect, List<TableDef> scopedTables
    ) {
        Map<String, Long> liveCounts = new LinkedHashMap<>();
        var d = DialectRegistry.get(tgtDialect);
        for (TableDef t : scopedTables) {
            try (Statement st = targetConn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + d.formatTableName(t.id()))) {
                if (rs.next()) liveCounts.put(t.id().qualifiedName(), rs.getLong(1));
            } catch (Exception ignored) {}
        }
        return liveCounts;
    }
}
