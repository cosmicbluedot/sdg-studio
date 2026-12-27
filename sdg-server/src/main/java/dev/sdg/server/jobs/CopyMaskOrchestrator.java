package dev.sdg.server.jobs;

import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.RunCancelledException;
import dev.sdg.core.masking.PiiPolicyGateEvaluator;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.safety.ProductionGuard;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.core.security.SecretReferenceResolver;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.BulkLoadScriptGenerator;
import dev.sdg.exporters.CompositeRowSink;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JdbcCopyAndMaskRunner;
import dev.sdg.exporters.TargetFkManager;
import dev.sdg.exporters.copymask.CopyMaskCheckpointStore;
import dev.sdg.exporters.copymask.FileCheckpointStore;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.JdbcCopyCheckpointStore;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import dev.sdg.server.storage.StorageConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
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
    private final AuthorizationService authz;
    private final StorageConfiguration.StorageBackend storageBackend;

    public CopyMaskOrchestrator(
            WorkspaceService workspaceService,
            RunStore runStore,
            RunEventBroadcaster broadcaster,
            SdgProperties props,
            ServerSecretService secrets
    ) {
        this(workspaceService, runStore, broadcaster, props, secrets, null, null);
    }

    public CopyMaskOrchestrator(
            WorkspaceService workspaceService,
            RunStore runStore,
            RunEventBroadcaster broadcaster,
            SdgProperties props,
            ServerSecretService secrets,
            AuthorizationService authz
    ) {
        this(workspaceService, runStore, broadcaster, props, secrets, authz, null);
    }

    @Autowired
    public CopyMaskOrchestrator(
            WorkspaceService workspaceService,
            RunStore runStore,
            RunEventBroadcaster broadcaster,
            SdgProperties props,
            ServerSecretService secrets,
            AuthorizationService authz,
            StorageConfiguration.StorageBackend storageBackend
    ) {
        this.workspaceService = workspaceService;
        this.runStore = runStore;
        this.broadcaster = broadcaster;
        this.props = props;
        this.secrets = secrets;
        this.authz = authz;
        this.storageBackend = storageBackend;
    }

    public void validateRequest(ApiDtos.CopyMaskRequest req) {
        if (!isSecretReference(req.sourceJdbcUrl())) {
            JdbcSecurityValidator.validateJdbcUrl(req.sourceJdbcUrl(), allowPrivateJdbcHosts());
        }
        ServerExportSinkHelper.validatePluginFormats(req.pluginFormats());
        if (Boolean.TRUE.equals(req.allowLocalInfile()) && !props.isMysqlLocalInfileAllowed()) {
            throw new SecurityException(
                    "MySQL LOAD DATA LOCAL INFILE is disabled by server policy (set SDG_ALLOW_MYSQL_LOCAL_INFILE=true to enable).");
        }
        if (req.formats() != null && req.formats().contains(ExportFormat.JDBC)) {
            if (req.targetJdbcUrl() == null || req.targetJdbcUrl().isBlank()) {
                throw new IllegalArgumentException("targetJdbcUrl is required when Direct DB (JDBC) output is selected");
            }
            if (!isSecretReference(req.targetJdbcUrl())) {
                JdbcSecurityValidator.validateJdbcUrl(req.targetJdbcUrl(), allowPrivateJdbcHosts());
            }
            if (!isSecretReference(req.sourceJdbcUrl()) && !isSecretReference(req.targetJdbcUrl())) {
                JdbcSecurityValidator.assertDistinctSourceAndTarget(
                        req.sourceJdbcUrl(), req.targetJdbcUrl(), Boolean.TRUE.equals(req.allowSameDatabase()));
            }
        }
    }

    public ApiDtos.PiiPolicyReportResponse evaluatePolicyReport(
            String workspaceName,
            ApiDtos.CopyMaskPolicyReportRequest req
    ) throws java.io.IOException {
        WorkspaceService.WorkspaceContext ctx =
                workspaceService.loadWorkspaceContext(workspaceName, null, Permission.PROJECT_READ);
        MaskingConfig saved = ctx.savedConfig().getMasking();
        List<String> included = req != null && req.includedTables() != null
                ? req.includedTables()
                : (saved != null ? saved.getIncludedTables() : List.of());
        Map<String, Map<String, DataMasker.MaskStrategy>> masks = req != null && req.masksByTable() != null
                ? req.masksByTable()
                : (saved != null && saved.getTables() != null ? saved.getTables() : Map.of());
        Map<String, Map<String, String>> exemptions = req != null && req.exemptions() != null
                ? req.exemptions()
                : (saved != null && saved.getExemptions() != null ? saved.getExemptions() : Map.of());
        PiiPolicyGateEvaluator.PiiPolicyReport report =
                PiiPolicyGateEvaluator.evaluate(ctx.schema(), masks, exemptions, included);
        return ApiDtos.PiiPolicyReportResponse.from(report);
    }

    public JdbcCopyAndMaskRunner.DryRunPreview preview(
            String workspaceName,
            ApiDtos.CopyMaskPreviewRequest req
    ) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        if (authz != null) {
            authz.enforcePiiSeparationOfDuties(safeWs, cfg, req.masksByTable());
        }
        SchemaModel schema = workspaceService.resolveSchema(safeWs, cfg);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);

        if (!isSecretReference(req.sourceJdbcUrl())) {
            JdbcSecurityValidator.validateJdbcUrl(req.sourceJdbcUrl(), allowPrivateJdbcHosts());
        }
        if (req.targetJdbcUrl() != null && !req.targetJdbcUrl().isBlank() && !isSecretReference(req.targetJdbcUrl())) {
            JdbcSecurityValidator.validateJdbcUrl(req.targetJdbcUrl(), allowPrivateJdbcHosts());
        }

        CopyMaskOptionResolver.ResolvedPreviewOptions resolved =
                CopyMaskOptionResolver.resolvePreviewOptions(cfg, schema, req, secrets);

        JdbcCopyAndMaskRunner runner = new JdbcCopyAndMaskRunner();
        List<String> scopedTableNames = runner.resolveTargetTables(plan, resolved.opts())
                .stream().map(t -> t.id().qualifiedName()).toList();
        PiiPolicyGateEvaluator.PiiPolicyReport policyReport = PiiPolicyGateEvaluator.evaluate(
                schema, resolved.masks(), resolved.exemptions(), scopedTableNames);

        String resolvedSourceUrl = secrets.resolve(req.sourceJdbcUrl());
        JdbcSecurityValidator.validateJdbcUrl(resolvedSourceUrl, allowPrivateJdbcHosts());

        Connection targetConn = null;
        DialectId tgtDialect = resolved.srcDialect();
        try (Connection sourceConn = DriverManager.getConnection(
                resolvedSourceUrl,
                secrets.resolve(req.sourceUsername()),
                secrets.resolve(req.sourcePassword()))) {
            if (req.targetJdbcUrl() != null && !req.targetJdbcUrl().isBlank()) {
                String resolvedTargetUrl = secrets.resolve(req.targetJdbcUrl());
                JdbcSecurityValidator.validateJdbcUrl(resolvedTargetUrl, allowPrivateJdbcHosts());
                tgtDialect = DialectRegistry.detectDialectIdFromJdbcUrl(resolvedTargetUrl);
                targetConn = DriverManager.getConnection(
                        resolvedTargetUrl,
                        secrets.resolve(req.targetUsername()),
                        secrets.resolve(req.targetPassword()));
            }
            JdbcCopyAndMaskRunner.DryRunPreview rawPreview = runner.previewAndPreflight(
                    sourceConn, resolved.srcDialect().toLegacyTypeOrGeneric(),
                    targetConn, tgtDialect.toLegacyTypeOrGeneric(), plan,
                    resolved.opts(), resolved.masks(), resolved.masker(),
                    req.sampleRows() != null ? req.sampleRows() : 5
            );
            return attachPolicyWarnings(rawPreview, policyReport);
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
        boolean allowLocalInfile = Boolean.TRUE.equals(req.allowLocalInfile());
        if (allowLocalInfile && !props.isMysqlLocalInfileAllowed()) {
            throw new SecurityException(
                    "MySQL LOAD DATA LOCAL INFILE is disabled by server policy (set SDG_ALLOW_MYSQL_LOCAL_INFILE=true to enable).");
        }
        if (authz != null && authz.currentPrincipalOptional().isPresent()) {
            authz.enforcePiiSeparationOfDuties(record.workspace(), cfg, req.masksByTable());
        }

        String resolvedSourceUrl = secrets.resolve(req.sourceJdbcUrl());
        JdbcSecurityValidator.validateJdbcUrl(resolvedSourceUrl, allowPrivateJdbcHosts());
        boolean hasTargetJdbc = record.formats().contains(ExportFormat.JDBC);
        String resolvedTargetUrl = hasTargetJdbc ? secrets.resolve(req.targetJdbcUrl()) : null;
        if (hasTargetJdbc) {
            JdbcSecurityValidator.validateJdbcUrl(resolvedTargetUrl, allowPrivateJdbcHosts());
            JdbcSecurityValidator.assertDistinctSourceAndTarget(
                    resolvedSourceUrl, resolvedTargetUrl, Boolean.TRUE.equals(req.allowSameDatabase()));
            ProductionGuard.assertSafeTarget(
                    resolvedTargetUrl,
                    cfg.getProtectedHostPatterns(),
                    Boolean.TRUE.equals(req.allowProdOverride()));
        }

        record.setStatus("RUNNING");
        broadcaster.broadcast(record);

        SchemaModel schema = workspaceService.resolveSchema(record.workspace(), cfg);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        CopyMaskCheckpointStore checkpointStore = resolveCheckpointStore(record.workspace());
        CopyMaskOptionResolver.ResolvedExecutionOptions resolved =
                CopyMaskOptionResolver.resolveExecutionOptions(cfg, schema, req, secrets, checkpointStore, record.runId());
        cfg.setChunkCommitSize(resolved.effectiveBatchSize());

        JdbcCopyAndMaskRunner runner = new JdbcCopyAndMaskRunner();
        List<TableDef> scopedTables = runner.resolveTargetTables(plan, resolved.opts());

        // Fail-closed PII policy gate: ALWAYS evaluate against the full scoped schema before copying any data.
        List<String> scopedTableNames = scopedTables.stream().map(t -> t.id().qualifiedName()).toList();
        PiiPolicyGateEvaluator.PiiPolicyReport policyReport = PiiPolicyGateEvaluator.evaluate(
                schema, resolved.masks(), resolved.exemptions(), scopedTableNames);
        if (policyReport.unmaskedBlockers() > 0) {
            throw new IllegalArgumentException(formatPolicyBlockerMessage(policyReport));
        }

        List<TableId> scopedDeleteOrder = new ArrayList<>(scopedTables.stream().map(TableDef::id).toList());
        Collections.reverse(scopedDeleteOrder);

        DialectId tgtDialect = hasTargetJdbc ? DialectRegistry.detectDialectIdFromJdbcUrl(resolvedTargetUrl) : resolved.srcDialect();
        BulkLoadOptions bulkOpts = BulkLoadOptions.of(
                req.bulkLoadMode(), resolved.effectiveBatchSize(), resolved.preserveIds(), allowLocalInfile);
        String optimizedTargetUrl = hasTargetJdbc
                ? BulkLoadOptions.optimizeJdbcUrlForDialect(resolvedTargetUrl, tgtDialect, bulkOpts) : null;
        if (hasTargetJdbc) {
            JdbcSecurityValidator.validateJdbcUrl(optimizedTargetUrl, allowPrivateJdbcHosts());
        }

        List<RowSink> fileSinks = List.of();
        boolean fileSinksClosed = false;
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
                    coordFkManager = TargetFkManager.forDialect(coordTargetConn, tgtDialect, scopedTables, resolved.revalidate());
                    coordFkManager.suspendForeignKeys();
                }
            }

            fileSinks = CopyMaskOptionResolver.buildFileSinks(
                    record, resolved.srcDialect(), schema, cfg, resolved.effectiveBatchSize(), req.pluginFormats());
            boolean supportsParallelSinks = fileSinks.stream().allMatch(RowSink::supportsParallelComponents);
            boolean useParallel = resolved.parallelism() > 1 && scopedTables.size() > 1 && supportsParallelSinks;
            JdbcCopyAndMaskRunner.CopyMaskSummary summary;

            if (useParallel) {
                Path manifestTarget = runStore.resolveRunsDir(record.workspace())
                        .resolve(record.runId() + ".manifest.jsonl.gz");
                List<BulkLoadReport.TableLoadStats> parallelStats = new CopyOnWriteArrayList<>();
                long wallStart = System.nanoTime();
                fileSinksClosed = true;
                summary = CopyMaskParallelExecutor.execute(
                        secrets, broadcaster, record, cfg, req, plan, resolved.opts(),
                        resolved.masks(), resolved.masker(), runner,
                        resolved.srcDialect(), tgtDialect, resolvedSourceUrl, optimizedTargetUrl, hasTargetJdbc,
                        allowPrivateJdbcHosts(), resolved.fkMode(), resolved.revalidate(), resolved.preserveIds(),
                        bulkOpts, parallelStats, scopedDeleteOrder, fileSinks, coordTargetConn, manifestTarget);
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
                fileSinksClosed = true;
                try (Connection sourceConn = DriverManager.getConnection(
                        resolvedSourceUrl,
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
                BulkLoadScriptGenerator.writeScriptsWithIds(
                        record.outputDir().resolve("bulk-loaders"),
                        record.outputDir().resolve("csv"),
                        plan,
                        tgtDialect,
                        schema.dataSourceDialectIds(),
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
            for (PiiPolicyGateEvaluator.PiiColumnFinding drift : policyReport.fkDriftFindings()) {
                if (drift.fkCoherenceDetail() != null) {
                    allWarnings.add("[FK_DRIFT_WARNING] " + drift.fkCoherenceDetail());
                }
            }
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
            if (!fileSinksClosed) {
                for (RowSink sink : fileSinks) {
                    if (sink instanceof AutoCloseable closeable) {
                        try { closeable.close(); } catch (Exception ignored) {}
                    }
                }
            }
            if (coordFkManager != null) {
                try { coordFkManager.close(); } catch (Exception ignored) {}
            }
            if (coordTargetConn != null) {
                try { coordTargetConn.close(); } catch (Exception ignored) {}
            }
        }
    }

    private CopyMaskCheckpointStore resolveCheckpointStore(String workspace) {
        if (storageBackend != null && storageBackend.managedDataSource() != null) {
            String label = storageBackend.engineLabel() != null
                    ? storageBackend.engineLabel().toLowerCase(java.util.Locale.ROOT) : "";
            boolean ansi = label.contains("sql server") || label.contains("db2") || label.contains("oracle");
            return new JdbcCopyCheckpointStore(JdbcClient.create(storageBackend.managedDataSource()), ansi);
        }
        return new FileCheckpointStore(runStore.resolveRunsDir(workspace).resolve(".checkpoints"));
    }

    private static Map<String, Long> collectTargetRowCounts(
            Connection targetConn, DialectId tgtDialect, List<TableDef> scopedTables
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

    private static String formatPolicyBlockerMessage(PiiPolicyGateEvaluator.PiiPolicyReport report) {
        List<String> details = report.blockerFindings().stream()
                .map(f -> f.qualifiedColumn()
                        + " (detected=" + (f.detectedStrategy() != null ? f.detectedStrategy().name() : "PII") + ")")
                .toList();
        return "PII Policy Gate blocked Copy & Mask execution: " + report.unmaskedBlockers()
                + " unmasked PII column(s) detected without a masking strategy or DPO-signed exemption: "
                + String.join(", ", details)
                + ". Configure masking strategies under masking.tables or add approved exemptions under masking.exemptions.";
    }

    private static JdbcCopyAndMaskRunner.DryRunPreview attachPolicyWarnings(
            JdbcCopyAndMaskRunner.DryRunPreview raw,
            PiiPolicyGateEvaluator.PiiPolicyReport report
    ) {
        if (report.unmaskedBlockers() == 0 && report.fkDriftWarnings() == 0) {
            return raw;
        }
        Map<String, List<String>> warningsByTable = new LinkedHashMap<>();
        for (PiiPolicyGateEvaluator.PiiColumnFinding f : report.findings()) {
            if (f.status() == PiiPolicyGateEvaluator.ColumnPolicyStatus.UNMASKED_BLOCKER) {
                warningsByTable.computeIfAbsent(f.table().toUpperCase(java.util.Locale.ROOT), _ -> new ArrayList<>())
                        .add("[PII_POLICY_BLOCKER] Unmasked PII column " + f.qualifiedColumn()
                                + " (detected=" + (f.detectedStrategy() != null ? f.detectedStrategy().name() : "PII")
                                + ") will block Copy & Mask execution unless masked or exempted.");
            }
            if (f.fkCoherenceDrift() && f.fkCoherenceDetail() != null) {
                warningsByTable.computeIfAbsent(f.table().toUpperCase(java.util.Locale.ROOT), _ -> new ArrayList<>())
                        .add("[FK_DRIFT_WARNING] " + f.fkCoherenceDetail());
            }
        }
        List<JdbcCopyAndMaskRunner.TablePreview> enriched = new ArrayList<>(raw.tables().size());
        for (JdbcCopyAndMaskRunner.TablePreview tp : raw.tables()) {
            List<String> extra = warningsByTable.get(tp.table().toUpperCase(java.util.Locale.ROOT));
            if (extra == null || extra.isEmpty()) {
                enriched.add(tp);
            } else {
                List<String> merged = new ArrayList<>(tp.targetWarnings());
                merged.addAll(extra);
                enriched.add(new JdbcCopyAndMaskRunner.TablePreview(
                        tp.table(), tp.columns(), tp.maskedColumns(), tp.maskedRows(),
                        tp.sourcePreviewed(), tp.piiLeaksDetected(), tp.targetTableExists(), List.copyOf(merged)
                ));
            }
        }
        return new JdbcCopyAndMaskRunner.DryRunPreview(
                raw.fkMode(), raw.targetChecked(), raw.zeroPiiLeakVerified(), raw.plannedFkStatements(), List.copyOf(enriched)
        );
    }

    private boolean allowPrivateJdbcHosts() {
        return props == null || props.isPrivateJdbcHostsAllowed();
    }

    private static boolean isSecretReference(String raw) {
        if (raw == null || raw.isBlank()) return false;
        String lower = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith(SecretReferenceResolver.PREFIX_ENV)
                || lower.startsWith(SecretReferenceResolver.PREFIX_FILE)
                || lower.startsWith(SecretReferenceResolver.PREFIX_VAULT)
                || lower.startsWith(SecretReferenceResolver.PREFIX_AWS_SM)
                || lower.startsWith(SecretReferenceResolver.PREFIX_RDS_IAM)
                || lower.startsWith(SecretReferenceResolver.PREFIX_VAULT_DB);
    }
}
