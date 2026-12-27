package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.parser.DriverLoader;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.*;
import dev.sdg.exporters.copymask.CopyMaskCheckpointStore;
import dev.sdg.exporters.copymask.FileCheckpointStore;
import dev.sdg.exporters.copymask.WatermarkDeltaPlanner;
import dev.sdg.exporters.parquet.ParquetExporter;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.Callable;

@Command(name = "copy-mask", description = "Copy data from a Source DB, deterministically mask PII columns, and write to a Target DB and/or files.")
public final class CopyMaskCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;
    @Option(names = {"-p", "--project"}, required = true) Path projectFile;
    @Option(names = "--source-url", required = true) String sourceUrl;
    @Option(names = "--source-user") String sourceUser;
    @Option(names = "--source-password", description = "Source password (or env:/file:/vault:/aws-sm:/rds-iam:/vault-db:)") String sourcePassword;
    @Option(names = "--source-password-env") String sourcePasswordEnv;
    @Option(names = "--source-ds") String sourceDataSourceId;
    @Option(names = "--target-url") String targetUrl;
    @Option(names = "--target-user") String targetUser;
    @Option(names = "--target-password", description = "Target password (or env:/file:/vault:/aws-sm:/rds-iam:/vault-db:)") String targetPassword;
    @Option(names = "--target-password-env") String targetPasswordEnv;
    @Option(names = "--load-mode", defaultValue = "APPEND") JdbcBatchExporter.LoadMode loadMode;
    @Option(names = "--bulk-mode", defaultValue = "AUTO") BulkLoadMode bulkMode;
    @Option(names = "--allow-local-infile", defaultValue = "false") boolean allowLocalInfile;
    @Option(names = "--bulk-scripts", defaultValue = "false") boolean generateBulkScripts;
    @Option(names = "--fk-mode") MaskingConfig.FkHandlingMode fkMode;
    @Option(names = "--revalidate-fks", defaultValue = "false") boolean revalidateFks;
    @Option(names = "--preserve-ids", defaultValue = "true") boolean preserveIds;
    @Option(names = "--allow-prod-override", defaultValue = "false") boolean allowProdOverride;
    @Option(names = "--allow-same-db", defaultValue = "false") boolean allowSameDb;
    @Option(names = {"-f", "--format"}, split = ",", defaultValue = "SQL") List<ExportFormat> formats;
    @Option(names = {"-o", "--output"}, defaultValue = "./output/copy-mask") Path outputDir;
    @Option(names = "--seed") Long seedOverride;
    @Option(names = "--mask-secret", description = "Masking secret (or env:VAR)") String maskSecret;
    @Option(names = "--mask-secret-env") String maskSecretEnv;
    @Option(names = "--max-rows") Integer maxRows;
    @Option(names = "--batch-size") Integer batchSize;
    @Option(names = "--parallelism") Integer parallelism;
    @Option(names = "--tables", split = ",") List<String> tables;
    @Option(names = "--anchor-table") String anchorTable;
    @Option(names = "--subset-mode") SubsetConfig.SampleMode subsetMode;
    @Option(names = "--subset-percent") Double subsetPercent;
    @Option(names = "--subset-rows") Integer subsetRows;
    @Option(names = "--subset-where") String subsetWhere;
    @Option(names = "--full-copy-tables", split = ",") List<String> fullCopyTables;
    @Option(names = "--exclude-tables", split = ",") List<String> excludeTables;
    @Option(names = "--max-depth") Integer maxDepth;
    @Option(names = "--max-children-per-parent") Integer maxChildrenPerParent;
    @Option(names = "--no-downward") boolean noDownward;
    @Option(names = "--no-upward") boolean noUpward;
    @Option(names = "--subset-dry-run") boolean subsetDryRun;
    @Option(names = "--execution-mode", description = "Subset execution mode: AUTO, TEMP_TABLE, OUT_OF_CORE") SubsetConfig.SubsetExecutionMode executionMode;
    @Option(names = "--resume", defaultValue = "false", description = "Resume an interrupted copy-mask run from checkpoint") boolean resume;
    @Option(names = "--resume-run-id", description = "Explicit checkpoint runId to resume") String resumeRunId;
    @Option(names = "--checkpoint-dir", description = "Directory storing .sdg-checkpoint-<runId>.json files") Path checkpointDir;
    @Option(names = "--incremental-column", description = "Watermark column for incremental delta copy") String incrementalColumn;
    @Option(names = "--since", description = "Lower watermark bound (timestamp/date/id or AUTO)") String since;
    @Option(names = "--query-timeout-seconds", description = "Source SQL query timeout in seconds (0 = unlimited)") Integer queryTimeoutSeconds;
    @Option(names = "--drivers-dir") Path driversDir;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        if (driversDir != null) DriverLoader.loadDriversFromDirectory(driversDir);
        JdbcSecurityValidator.validateJdbcUrl(sourceUrl);
        if (formats.contains(ExportFormat.JDBC)) {
            JdbcSecurityValidator.validateJdbcUrl(targetUrl);
            JdbcSecurityValidator.assertDistinctSourceAndTarget(sourceUrl, targetUrl, allowSameDb);
        }

        Path projectDir = projectFile.toAbsolutePath().getParent();
        SecretResolver.ResolvedDbAuth srcAuth = SecretResolver.resolveDbAuth(
                sourceUser, sourcePassword, sourcePasswordEnv, projectDir);
        SecretResolver.ResolvedDbAuth tgtAuth = SecretResolver.resolveDbAuth(
                targetUser, targetPassword, targetPasswordEnv, projectDir);
        String resolvedMaskSecret = SecretResolver.resolve(maskSecret, maskSecretEnv, false, projectDir);

        ProjectConfig cfg = new ProjectConfigLoader().load(projectFile);
        DialectType srcDialect = DialectRegistry.detectFromJdbcUrl(sourceUrl);
        SchemaModel schema = CliContext.loadSchema(projectFile, null, srcDialect, null, null, null, null, driversDir);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        MaskingConfig saved = cfg.getMasking();
        long seed = seedOverride != null ? seedOverride : (saved != null && saved.getSeed() != null ? saved.getSeed() : cfg.getSeed());
        DataMasker masker = new DataMasker(seed, Locale.forLanguageTag(cfg.getLocale()), resolvedMaskSecret);
        MaskingConfig.FkHandlingMode effectiveFkMode = fkMode != null ? fkMode
                : (saved != null ? saved.getFkMode() : MaskingConfig.FkHandlingMode.FK_COHERENT);
        int effectiveLimit = maxRows != null ? Math.max(0, maxRows)
                : (saved != null ? saved.getDefaultMaxRowsPerTable() : 5_000);
        int effectiveBatch = batchSize != null && batchSize > 0 ? batchSize
                : (saved != null && saved.getBatchCommitSize() != null ? saved.getBatchCommitSize() : cfg.getChunkCommitSize());
        cfg.setChunkCommitSize(effectiveBatch);
        int effectiveParallelism = parallelism != null && parallelism > 0 ? Math.clamp(parallelism, 1, 8)
                : (saved != null ? saved.getParallelism() : 4);
        List<String> included = (tables != null && !tables.isEmpty()) ? tables
                : (saved != null && !saved.getIncludedTables().isEmpty() ? saved.getIncludedTables() : cfg.getProjectTables());
        Map<String, Map<String, DataMasker.MaskStrategy>> masks = (saved != null && saved.getTables() != null && !saved.getTables().isEmpty())
                ? saved.getTables() : autoDetectMasks(schema);

        SubsetConfig subset = resolveSubsetConfig(saved, seed);
        Map<String, Map<String, FpeColumnConfig>> fpeOptions = saved != null ? saved.getFpeOptions() : Map.of();

        if (subsetDryRun) {
            if (subset == null || !subset.isEnabled() || subset.getAnchorTable() == null) {
                throw new IllegalArgumentException("--subset-dry-run requires --anchor-table (or masking.subset enabled in YAML).");
            }
            try (Connection srcConn = DriverManager.getConnection(sourceUrl, srcAuth.username(), srcAuth.password());
                 RelationalSubsetResolver.ResolvedSubset resolved = new RelationalSubsetResolver()
                         .resolve(srcConn, srcDialect, schema, cfg, subset, sourceDataSourceId, seed)) {
                printSubsetEstimate(ctx, resolved.toEstimate());
            }
            return 0;
        }

        JdbcCopyAndMaskRunner runner = new JdbcCopyAndMaskRunner();
        JdbcCopyAndMaskRunner.CopyMaskOptions opts = buildOptions(
                saved, effectiveFkMode, effectiveLimit, effectiveParallelism, included, subset, fpeOptions);
        List<TableDef> scopedTables = runner.resolveTargetTables(plan, opts);
        List<TableId> deleteOrder = new ArrayList<>(scopedTables.stream().map(TableDef::id).toList());
        Collections.reverse(deleteOrder);

        Files.createDirectories(outputDir);
        List<RowSink> sinks = new ArrayList<>();
        Connection targetConn = null;
        TargetFkManager fkManager = null;
        JdbcBatchExporter jdbcExporter = null;
        DialectType tgtDialect = srcDialect;
        try (Connection srcConn = DriverManager.getConnection(sourceUrl, srcAuth.username(), srcAuth.password())) {
            if (formats.contains(ExportFormat.JDBC)) {
                tgtDialect = DialectRegistry.detectFromJdbcUrl(targetUrl);
                BulkLoadOptions bulkOpts = BulkLoadOptions.of(bulkMode, effectiveBatch, preserveIds, allowLocalInfile);
                String optimizedTargetUrl = BulkLoadOptions.optimizeJdbcUrl(targetUrl, tgtDialect, bulkOpts);
                targetConn = DriverManager.getConnection(optimizedTargetUrl, tgtAuth.username(), tgtAuth.password());
                if (effectiveFkMode == MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS) {
                    fkManager = new TargetFkManager(targetConn, tgtDialect, scopedTables, revalidateFks);
                    fkManager.suspendForeignKeys();
                }
                jdbcExporter = new JdbcBatchExporter(
                        targetConn, optimizedTargetUrl, cfg, tgtDialect, plan, loadMode, allowProdOverride,
                        outputDir.resolve("manifests"), sourceDataSourceId, preserveIds, deleteOrder
                );
                jdbcExporter.setBulkLoadOptions(bulkOpts);
                sinks.add(jdbcExporter);
            }
            addFileSinks(sinks, srcDialect, schema, cfg.getChunkCommitSize());
            JdbcCopyAndMaskRunner.CopyMaskSummary summary;
            try (CompositeRowSink composite = new CompositeRowSink(sinks)) {
                summary = runner.execute(srcConn, srcDialect, plan, opts, masks, masker, composite, null);
            }
            if (generateBulkScripts && formats.contains(ExportFormat.CSV)) {
                List<Path> scripts = BulkLoadScriptGenerator.writeScripts(
                        outputDir.resolve("bulk-loaders"), outputDir.resolve("csv"),
                        plan, tgtDialect, schema.dataSourceDialects(), scopedTables);
                ctx.info(String.format("Wrote %d offline bulk-loader script(s) to %s",
                        scripts.size(), outputDir.resolve("bulk-loaders")));
            }
            if (jdbcExporter != null) ctx.printBulkLoadSummary(jdbcExporter.bulkLoadReport());
            printRunSummary(ctx, summary);
            return summary.piiLeakChecksFailed() > 0 ? 2 : 0;
        } finally {
            if (fkManager != null) fkManager.close();
            if (targetConn != null) targetConn.close();
        }
    }

    private JdbcCopyAndMaskRunner.CopyMaskOptions buildOptions(
            MaskingConfig saved, MaskingConfig.FkHandlingMode fkMode, int limit, int parallelism,
            List<String> included, SubsetConfig subset, Map<String, Map<String, FpeColumnConfig>> fpeOptions
    ) {
        MaskingConfig.CopyMaskExecutionConfig execCfg = saved != null ? saved.getExecution() : null;
        Path effectiveCpDir = checkpointDir != null ? checkpointDir
                : (execCfg != null && execCfg.getCheckpointDir() != null ? Path.of(execCfg.getCheckpointDir())
                : (resume || resumeRunId != null || "AUTO".equalsIgnoreCase(since) ? outputDir.resolve("checkpoints") : null));
        CopyMaskCheckpointStore store = effectiveCpDir != null ? new FileCheckpointStore(effectiveCpDir) : null;
        String effectiveResumeId = null;
        if (resumeRunId != null && !resumeRunId.isBlank()) {
            effectiveResumeId = resumeRunId.trim();
        } else if (resume) {
            effectiveResumeId = FileCheckpointStore.resolveLatestRunId(effectiveCpDir);
        }
        String runId = effectiveResumeId != null ? effectiveResumeId : "cm-" + System.currentTimeMillis();
        String incCol = incrementalColumn != null ? incrementalColumn : (execCfg != null ? execCfg.getIncrementalColumn() : null);
        String effSince = since != null ? since : (execCfg != null ? execCfg.getSince() : null);
        String effUntil = execCfg != null ? execCfg.getUntil() : null;
        int interval = execCfg != null ? execCfg.effectiveCheckpointIntervalRows() : 50_000;
        int timeout = queryTimeoutSeconds != null ? Math.max(0, queryTimeoutSeconds)
                : (execCfg != null ? execCfg.effectiveQueryTimeoutSeconds() : 0);
        boolean recreateNoPk = execCfg != null && execCfg.isResumeRecreateNoPk();

        Map<String, WatermarkDeltaPlanner.WatermarkSpec> tableWms = new LinkedHashMap<>();
        if (execCfg != null && execCfg.getTableWatermarks() != null) {
            execCfg.getTableWatermarks().forEach((k, v) -> {
                if (v != null && v.getColumn() != null) {
                    tableWms.put(k, new WatermarkDeltaPlanner.WatermarkSpec(v.getColumn(), v.getSince(), v.getUntil()));
                }
            });
        }
        return new JdbcCopyAndMaskRunner.CopyMaskOptions(
                sourceDataSourceId, fkMode, revalidateFks, limit, parallelism, included,
                saved != null ? saved.getTableWhereClauses() : Map.of(),
                saved != null ? saved.getTableRowLimits() : Map.of(),
                subset, fpeOptions
        ).withResumeAndDelta(store, runId, effectiveResumeId, recreateNoPk, incCol, effSince, effUntil,
                tableWms, interval, timeout);
    }

    private void addFileSinks(List<RowSink> sinks, DialectType srcDialect, SchemaModel schema, int commitSize) throws Exception {
        for (ExportFormat fmt : formats) {
            switch (fmt) {
                case JDBC -> {}
                case SQL -> sinks.add(new SqlScriptExporter(outputDir.resolve("sql"), srcDialect, schema.dataSourceDialects(), true, commitSize));
                case CSV -> sinks.add(new CsvExporter(outputDir.resolve("csv")));
                case JSON -> sinks.add(new JsonExporter(outputDir.resolve("json"), false));
                case NDJSON -> sinks.add(new JsonExporter(outputDir.resolve("ndjson"), true));
                case PARQUET -> sinks.add(new ParquetExporter(outputDir.resolve("parquet")));
            }
        }
    }

    private static void printSubsetEstimate(CliContext ctx, RelationalSubsetResolver.SubsetEstimate est) {
        if (ctx.json) {
            ctx.printJson(est);
        } else {
            ctx.info(String.format("Smart Subset Estimate (anchor=%s, mode=%s, zeroOrphan=%s): %d / %d rows (%.1f%% reduction)",
                    est.anchorTable(), est.mode(), est.zeroOrphanGuaranteed(),
                    est.totalSelectedRows(), est.totalSourceRows(), est.reductionPct()));
            for (var pt : est.tables()) {
                long src = est.sourceRowCounts().getOrDefault(pt.table(), 0L);
                long sel = est.selectedRowCounts().getOrDefault(pt.table(), -1L);
                ctx.info(String.format("  - %-36s [%-18s] %s / %d",
                        pt.table(), pt.role(), sel >= 0 ? Long.toString(sel) : "FK-filtered", src));
            }
            for (String w : est.warnings()) ctx.info("  [WARN] " + w);
        }
    }

    private static void printRunSummary(CliContext ctx, JdbcCopyAndMaskRunner.CopyMaskSummary summary) {
        if (ctx.json) {
            ctx.printJson(summary);
        } else {
            ctx.info(String.format("%s [%s]: copied %d rows, masked %d PII values (leaks=%d) -> %s",
                    ctx.okTag("Copy & Mask complete"), summary.fkMode(), summary.totalRowsCopied(),
                    summary.totalValuesMasked(), summary.piiLeakChecksFailed(), summary.rowsByTable()));
        }
    }

    private SubsetConfig resolveSubsetConfig(MaskingConfig saved, long seed) {
        boolean cliOverride = (anchorTable != null && !anchorTable.isBlank())
                || subsetMode != null || subsetPercent != null || subsetRows != null || subsetWhere != null
                || (fullCopyTables != null && !fullCopyTables.isEmpty())
                || (excludeTables != null && !excludeTables.isEmpty())
                || maxDepth != null || maxChildrenPerParent != null || noDownward || noUpward
                || executionMode != null;
        SubsetConfig base = saved != null ? saved.getSubset() : null;
        if (!cliOverride) {
            if (base == null || base.getSeed() != null) return base;
            SubsetConfig seeded = copySubset(base);
            seeded.setSeed(seed);
            return seeded;
        }
        SubsetConfig cfg = base != null ? copySubset(base) : new SubsetConfig();
        if (anchorTable != null && !anchorTable.isBlank()) {
            cfg.setEnabled(true);
            cfg.setAnchorTable(anchorTable);
        }
        if (subsetMode != null) cfg.setMode(subsetMode);
        if (subsetPercent != null) cfg.setPercent(subsetPercent);
        if (subsetRows != null) cfg.setRowCount(subsetRows);
        if (subsetWhere != null) cfg.setWhereClause(subsetWhere);
        if (fullCopyTables != null && !fullCopyTables.isEmpty()) cfg.setFullCopyTables(fullCopyTables);
        if (excludeTables != null && !excludeTables.isEmpty()) cfg.setExcludedTables(excludeTables);
        if (maxDepth != null) cfg.setMaxDownwardDepth(maxDepth);
        if (maxChildrenPerParent != null) cfg.setMaxChildrenPerParent(maxChildrenPerParent);
        if (noDownward) cfg.setIncludeDownward(false);
        if (noUpward) cfg.setIncludeUpward(false);
        if (executionMode != null) cfg.setExecutionMode(executionMode);
        if (cfg.getSeed() == null) cfg.setSeed(seed);
        return cfg;
    }

    private static SubsetConfig copySubset(SubsetConfig base) {
        SubsetConfig cfg = new SubsetConfig();
        cfg.setEnabled(base.isEnabled());
        cfg.setAnchorTable(base.getAnchorTable());
        cfg.setMode(base.getMode());
        cfg.setPercent(base.getPercent());
        cfg.setRowCount(base.getRowCount());
        cfg.setWhereClause(base.getWhereClause());
        cfg.setMaxAnchorRows(base.getMaxAnchorRows());
        cfg.setIncludeDownward(base.isIncludeDownward());
        cfg.setIncludeUpward(base.isIncludeUpward());
        cfg.setIncludeSelfRefAncestors(base.isIncludeSelfRefAncestors());
        cfg.setMaxDownwardDepth(base.getMaxDownwardDepth());
        cfg.setMaxChildrenPerParent(base.getMaxChildrenPerParent());
        cfg.setMaxRowsPerTable(base.getMaxRowsPerTable());
        cfg.setFullCopyTables(base.getFullCopyTables());
        cfg.setExcludedTables(base.getExcludedTables());
        cfg.setSeed(base.getSeed());
        cfg.setExecutionMode(base.getExecutionMode());
        cfg.setSpillThresholdKeys(base.getSpillThresholdKeys());
        cfg.setUseCatalogRowEstimates(base.getUseCatalogRowEstimates());
        return cfg;
    }

    private static Map<String, Map<String, DataMasker.MaskStrategy>> autoDetectMasks(SchemaModel schema) {
        Map<String, Map<String, DataMasker.MaskStrategy>> m = new LinkedHashMap<>();
        for (DataMasker.DetectedPiiColumn pii : DataMasker.detectPiiColumns(schema.allTables())) {
            m.computeIfAbsent(pii.table(), _ -> new LinkedHashMap<>()).put(pii.column(), pii.strategy());
        }
        return m;
    }
}
