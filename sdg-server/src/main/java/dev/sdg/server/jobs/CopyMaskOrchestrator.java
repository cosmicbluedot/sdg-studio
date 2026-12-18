package dev.sdg.server.jobs;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.*;
import dev.sdg.exporters.parquet.ParquetExporter;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.*;

/**
 * Orchestrates Copy &amp; Mask dry-run previews and high-speed parallel/sequential masked migrations.
 */
@Component
public class CopyMaskOrchestrator {

    private final WorkspaceService workspaceService;
    private final RunStore runStore;
    private final RunEventBroadcaster broadcaster;

    public CopyMaskOrchestrator(
            WorkspaceService workspaceService,
            RunStore runStore,
            RunEventBroadcaster broadcaster
    ) {
        this.workspaceService = workspaceService;
        this.runStore = runStore;
        this.broadcaster = broadcaster;
    }

    public void validateRequest(ApiDtos.CopyMaskRequest req) {
        JdbcSecurityValidator.validateJdbcUrl(req.sourceJdbcUrl());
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

        MaskingConfig saved = cfg.getMasking();
        DialectType srcDialect = req.sourceDialect() != null
                ? req.sourceDialect()
                : DialectRegistry.detectFromJdbcUrl(req.sourceJdbcUrl());
        long seed = req.seed() != null ? req.seed() : (saved != null && saved.getSeed() != null ? saved.getSeed() : cfg.getSeed());
        DataMasker masker = new DataMasker(seed, Locale.forLanguageTag(cfg.getLocale()), req.maskSecret());

        MaskingConfig.FkHandlingMode fkMode = req.fkMode() != null
                ? req.fkMode()
                : (saved != null ? saved.getFkMode() : MaskingConfig.FkHandlingMode.FK_COHERENT);
        List<String> included = (req.includedTables() != null && !req.includedTables().isEmpty())
                ? req.includedTables()
                : (saved != null ? saved.getIncludedTables() : List.of());
        Map<String, String> wheres = (req.tableWhereClauses() != null && !req.tableWhereClauses().isEmpty())
                ? req.tableWhereClauses()
                : (saved != null ? saved.getTableWhereClauses() : Map.of());
        Map<String, Map<String, DataMasker.MaskStrategy>> masks = resolveMaskMap(req.masksByTable(), saved, schema);
        SubsetConfig subset = req.subset() != null ? req.subset() : (saved != null ? saved.getSubset() : null);
        Map<String, Map<String, FpeColumnConfig>> fpeOpts = req.fpeOptions() != null
                ? req.fpeOptions()
                : (saved != null ? saved.getFpeOptions() : Map.of());

        JdbcCopyAndMaskRunner.CopyMaskOptions opts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                req.sourceDataSourceId(), fkMode, false, 25, 1, included, wheres, Map.of(),
                withDefaultSeed(subset, seed), fpeOpts);

        Connection targetConn = null;
        DialectType tgtDialect = srcDialect;
        try (Connection sourceConn = DriverManager.getConnection(req.sourceJdbcUrl(), req.sourceUsername(), req.sourcePassword())) {
            if (req.targetJdbcUrl() != null && !req.targetJdbcUrl().isBlank()) {
                tgtDialect = DialectRegistry.detectFromJdbcUrl(req.targetJdbcUrl());
                targetConn = DriverManager.getConnection(req.targetJdbcUrl(), req.targetUsername(), req.targetPassword());
            }
            return new JdbcCopyAndMaskRunner().previewAndPreflight(
                    sourceConn, srcDialect, targetConn, tgtDialect, plan, opts, masks, masker,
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
        MaskingConfig saved = cfg.getMasking();

        DialectType srcDialect = req.sourceDialect() != null
                ? req.sourceDialect()
                : DialectRegistry.detectFromJdbcUrl(req.sourceJdbcUrl());
        long seed = req.seed() != null ? req.seed() : (saved != null && saved.getSeed() != null ? saved.getSeed() : cfg.getSeed());
        DataMasker masker = new DataMasker(seed, Locale.forLanguageTag(cfg.getLocale()), req.maskSecret());

        MaskingConfig.FkHandlingMode fkMode = req.fkMode() != null
                ? req.fkMode()
                : (saved != null ? saved.getFkMode() : MaskingConfig.FkHandlingMode.FK_COHERENT);
        boolean revalidate = req.revalidateConstraints() != null
                ? req.revalidateConstraints()
                : (saved != null && saved.isRevalidateConstraints());
        boolean preserveIds = req.preserveSourceIds() != null
                ? req.preserveSourceIds()
                : (saved == null || saved.isPreserveSourceIds());
        int defaultLimit = req.maxRowsPerTable() != null
                ? Math.max(0, req.maxRowsPerTable())
                : (saved != null ? saved.getDefaultMaxRowsPerTable() : 5_000);
        int effectiveBatchSize = req.batchCommitSize() != null && req.batchCommitSize() > 0
                ? req.batchCommitSize()
                : (saved != null && saved.getBatchCommitSize() != null && saved.getBatchCommitSize() > 0
                    ? saved.getBatchCommitSize()
                    : cfg.getChunkCommitSize());
        cfg.setChunkCommitSize(effectiveBatchSize);
        int parallelism = req.parallelism() != null && req.parallelism() > 0
                ? Math.clamp(req.parallelism(), 1, 8)
                : (saved != null ? saved.getParallelism() : 4);
        List<String> included = (req.includedTables() != null && !req.includedTables().isEmpty())
                ? req.includedTables()
                : (saved != null ? saved.getIncludedTables() : List.of());
        Map<String, String> wheres = (req.tableWhereClauses() != null && !req.tableWhereClauses().isEmpty())
                ? req.tableWhereClauses()
                : (saved != null ? saved.getTableWhereClauses() : Map.of());
        Map<String, Integer> limits = (req.tableRowLimits() != null && !req.tableRowLimits().isEmpty())
                ? req.tableRowLimits()
                : (saved != null ? saved.getTableRowLimits() : Map.of());
        Map<String, Map<String, DataMasker.MaskStrategy>> masks = resolveMaskMap(req.masksByTable(), saved, schema);
        SubsetConfig subset = req.subset() != null ? req.subset() : (saved != null ? saved.getSubset() : null);
        Map<String, Map<String, FpeColumnConfig>> fpeOpts = req.fpeOptions() != null
                ? req.fpeOptions()
                : (saved != null ? saved.getFpeOptions() : Map.of());

        JdbcCopyAndMaskRunner runner = new JdbcCopyAndMaskRunner();
        JdbcCopyAndMaskRunner.CopyMaskOptions opts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                req.sourceDataSourceId(), fkMode, revalidate, defaultLimit, parallelism, included, wheres, limits,
                withDefaultSeed(subset, seed), fpeOpts);
        List<TableDef> scopedTables = runner.resolveTargetTables(plan, opts);
        List<TableId> scopedDeleteOrder = new ArrayList<>(scopedTables.stream().map(TableDef::id).toList());
        Collections.reverse(scopedDeleteOrder);

        boolean hasTargetJdbc = record.formats().contains(ExportFormat.JDBC);
        DialectType tgtDialect = hasTargetJdbc ? DialectRegistry.detectFromJdbcUrl(req.targetJdbcUrl()) : srcDialect;
        String optimizedTargetUrl = hasTargetJdbc
                ? PostgresCopyBulkWriter.optimizeTargetJdbcUrl(req.targetJdbcUrl(), tgtDialect) : null;

        List<RowSink> fileSinks = buildFileSinks(record, srcDialect, schema, effectiveBatchSize);

        Connection coordTargetConn = null;
        TargetFkManager coordFkManager = null;
        Path manifestPathForRun = null;

        try {
            if (hasTargetJdbc) {
                coordTargetConn = DriverManager.getConnection(optimizedTargetUrl, req.targetUsername(), req.targetPassword());
                if (fkMode == MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS) {
                    coordFkManager = new TargetFkManager(coordTargetConn, tgtDialect, scopedTables, revalidate);
                    coordFkManager.suspendForeignKeys();
                }
            }

            boolean useParallel = parallelism > 1 && scopedTables.size() > 1;
            JdbcCopyAndMaskRunner.CopyMaskSummary summary;

            if (useParallel) {
                Path manifestTarget = runStore.resolveRunsDir(record.workspace())
                        .resolve(record.runId() + ".manifest.jsonl.gz");
                summary = runParallelMigration(
                        record, cfg, req, plan, opts, masks, masker, runner,
                        srcDialect, tgtDialect, optimizedTargetUrl, hasTargetJdbc,
                        fkMode, revalidate, preserveIds, effectiveBatchSize,
                        scopedDeleteOrder, fileSinks, coordTargetConn, manifestTarget);
                if (hasTargetJdbc) {
                    manifestPathForRun = manifestTarget;
                }
            } else {
                List<RowSink> allSinks = new ArrayList<>(fileSinks);
                if (hasTargetJdbc) {
                    JdbcBatchExporter.LoadMode mode = req.targetLoadMode() != null
                            ? req.targetLoadMode() : JdbcBatchExporter.LoadMode.APPEND;
                    JdbcBatchExporter singleJdbcExporter = new JdbcBatchExporter(
                            coordTargetConn, optimizedTargetUrl, cfg, tgtDialect, plan, mode,
                            Boolean.TRUE.equals(req.allowProdOverride()),
                            runStore.resolveRunsDir(record.workspace()),
                            req.sourceDataSourceId(),
                            preserveIds,
                            scopedDeleteOrder
                    );
                    allSinks.add(singleJdbcExporter);
                    manifestPathForRun = singleJdbcExporter.manifestPath();
                }
                try (Connection sourceConn = DriverManager.getConnection(req.sourceJdbcUrl(), req.sourceUsername(), req.sourcePassword());
                     CompositeRowSink composite = new CompositeRowSink(allSinks)) {
                    summary = runner.execute(
                            sourceConn, srcDialect, plan, opts, masks, masker, composite,
                            (tbl, rowsSoFar) -> {
                                record.setCurrentTable(tbl);
                                record.rowsEmitted().set(rowsSoFar);
                                broadcaster.broadcast(record);
                            }
                    );
                }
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
            record.setStatus("COMPLETED");
            record.setFinishedAt(Instant.now());
            record.setCurrentTable(null);
            record.rowsEmitted().set(summary.totalRowsCopied());
            record.setFileDetails(details);
            record.setExportedFiles(details.stream().map(ApiDtos.ExportedFileInfo::path).toList());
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
                    List.copyOf(allWarnings)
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
        } finally {
            if (coordFkManager != null) {
                try { coordFkManager.close(); } catch (Exception ignored) {}
            }
            if (coordTargetConn != null) {
                try { coordTargetConn.close(); } catch (Exception ignored) {}
            }
        }
    }

    private JdbcCopyAndMaskRunner.CopyMaskSummary runParallelMigration(
            RunRecord record, ProjectConfig cfg, ApiDtos.CopyMaskRequest req,
            GenerationPlan plan, JdbcCopyAndMaskRunner.CopyMaskOptions opts,
            Map<String, Map<String, DataMasker.MaskStrategy>> masks, DataMasker masker,
            JdbcCopyAndMaskRunner runner,
            DialectType srcDialect, DialectType tgtDialect, String optimizedTargetUrl,
            boolean hasTargetJdbc, MaskingConfig.FkHandlingMode fkMode, boolean revalidate,
            boolean preserveIds, int effectiveBatchSize,
            List<TableId> scopedDeleteOrder, List<RowSink> fileSinks,
            Connection coordTargetConn, Path manifestTarget
    ) throws Exception {
        if (hasTargetJdbc && req.targetLoadMode() == JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD) {
            try (JdbcBatchExporter ignored = new JdbcBatchExporter(
                    coordTargetConn, optimizedTargetUrl, cfg, tgtDialect, plan,
                    JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD,
                    Boolean.TRUE.equals(req.allowProdOverride()),
                    null, req.sourceDataSourceId(), preserveIds, scopedDeleteOrder)) {
                // constructor performs cleanTargetTables
            }
        }

        boolean sessionFkSuspend = hasTargetJdbc
                && fkMode == MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS
                && (tgtDialect == DialectType.MYSQL || tgtDialect == DialectType.POSTGRESQL);

        RunManifest.Writer sharedManifest = hasTargetJdbc
                ? RunManifest.createWriter(manifestTarget, record.runId(), tgtDialect, scopedDeleteOrder)
                : null;

        JdbcCopyAndMaskRunner.TableSinkSupplier targetFactory = hasTargetJdbc ? (table -> {
            Connection workerTgt = DriverManager.getConnection(optimizedTargetUrl, req.targetUsername(), req.targetPassword());
            TargetFkManager workerFk = null;
            if (sessionFkSuspend) {
                workerFk = new TargetFkManager(workerTgt, tgtDialect, List.of(table), revalidate);
                workerFk.suspendForeignKeys();
            }
            RowSink writer = null;
            if (tgtDialect == DialectType.POSTGRESQL && preserveIds) {
                writer = PostgresCopyBulkWriter.tryCreate(workerTgt, effectiveBatchSize, null);
            }
            if (writer == null) {
                writer = new JdbcBatchExporter(
                        workerTgt, optimizedTargetUrl, cfg, tgtDialect, plan,
                        JdbcBatchExporter.LoadMode.APPEND,
                        Boolean.TRUE.equals(req.allowProdOverride()),
                        null, req.sourceDataSourceId(), preserveIds, List.of(table.id()));
            }
            final RowSink delegate = writer;
            final TargetFkManager fkRef = workerFk;
            return new DelegatingCloseableRowSink(delegate, table, sharedManifest, () -> {
                if (delegate instanceof AutoCloseable ac) try { ac.close(); } catch (Exception ignored) {}
                if (fkRef != null) try { fkRef.close(); } catch (Exception ignored) {}
                try { workerTgt.close(); } catch (Exception ignored) {}
            });
        }) : null;

        try (CompositeRowSink sharedFiles = fileSinks.isEmpty() ? null : new CompositeRowSink(fileSinks)) {
            return runner.executeParallel(
                    () -> DriverManager.getConnection(req.sourceJdbcUrl(), req.sourceUsername(), req.sourcePassword()),
                    srcDialect, plan, opts, masks, masker, targetFactory, sharedFiles,
                    (tbl, rowsSoFar) -> {
                        record.setCurrentTable(tbl);
                        record.rowsEmitted().set(rowsSoFar);
                        broadcaster.broadcast(record);
                    }
            );
        } finally {
            if (sharedManifest != null) {
                try { sharedManifest.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static List<RowSink> buildFileSinks(
            RunRecord record, DialectType srcDialect, SchemaModel schema, int batchSize
    ) throws Exception {
        List<RowSink> fileSinks = new ArrayList<>();
        for (ExportFormat fmt : record.formats()) {
            switch (fmt) {
                case JDBC -> {}
                case SQL -> fileSinks.add(new SqlScriptExporter(
                        record.outputDir().resolve("sql"), srcDialect, schema.dataSourceDialects(), true, batchSize));
                case CSV -> fileSinks.add(new CsvExporter(record.outputDir().resolve("csv")));
                case JSON -> fileSinks.add(new JsonExporter(record.outputDir().resolve("json"), false));
                case NDJSON -> fileSinks.add(new JsonExporter(record.outputDir().resolve("ndjson"), true));
                case PARQUET -> fileSinks.add(new ParquetExporter(record.outputDir().resolve("parquet")));
            }
        }
        return fileSinks;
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

    private static Map<String, Map<String, DataMasker.MaskStrategy>> resolveMaskMap(
            Map<String, Map<String, DataMasker.MaskStrategy>> requestMasks,
            MaskingConfig saved,
            SchemaModel schema
    ) {
        if (requestMasks != null) {
            return requestMasks;
        }
        if (saved != null && saved.getTables() != null && !saved.getTables().isEmpty()) {
            return saved.getTables();
        }
        Map<String, Map<String, DataMasker.MaskStrategy>> auto = new LinkedHashMap<>();
        for (DataMasker.DetectedPiiColumn pii : DataMasker.detectPiiColumns(schema.allTables())) {
            auto.computeIfAbsent(pii.table(), _ -> new LinkedHashMap<>()).put(pii.column(), pii.strategy());
        }
        return auto;
    }

    private static SubsetConfig withDefaultSeed(SubsetConfig src, long fallbackSeed) {
        if (src == null || src.getSeed() != null) return src;
        SubsetConfig copy = new SubsetConfig();
        copy.setEnabled(src.isEnabled());
        copy.setAnchorTable(src.getAnchorTable());
        copy.setMode(src.getMode());
        copy.setPercent(src.getPercent());
        copy.setRowCount(src.getRowCount());
        copy.setWhereClause(src.getWhereClause());
        copy.setMaxAnchorRows(src.getMaxAnchorRows());
        copy.setIncludeDownward(src.isIncludeDownward());
        copy.setIncludeUpward(src.isIncludeUpward());
        copy.setIncludeSelfRefAncestors(src.isIncludeSelfRefAncestors());
        copy.setMaxDownwardDepth(src.getMaxDownwardDepth());
        copy.setMaxChildrenPerParent(src.getMaxChildrenPerParent());
        copy.setMaxRowsPerTable(src.getMaxRowsPerTable());
        copy.setFullCopyTables(src.getFullCopyTables());
        copy.setExcludedTables(src.getExcludedTables());
        copy.setSeed(fallbackSeed);
        return copy;
    }

    private static final class DelegatingCloseableRowSink implements RowSink, AutoCloseable {
        private final RowSink delegate;
        private final TableDef table;
        private final RunManifest.Writer manifestWriter;
        private final Runnable onClose;

        DelegatingCloseableRowSink(RowSink delegate, TableDef table, RunManifest.Writer manifestWriter, Runnable onClose) {
            this.delegate = delegate;
            this.table = table;
            this.manifestWriter = manifestWriter;
            this.onClose = onClose;
        }

        @Override public void onTableStart(TableDef t, TableMode mode) { delegate.onTableStart(t, mode); }

        @Override
        public void onRow(GeneratedRow row) {
            delegate.onRow(row);
            if (manifestWriter != null && table != null && !table.primaryKeyColumns().isEmpty()) {
                try {
                    Map<String, Object> pk = new LinkedHashMap<>();
                    for (String pkCol : table.primaryKeyColumns()) {
                        pk.put(pkCol, row.get(pkCol));
                    }
                    manifestWriter.recordInsertedPk(table.id(), pk);
                } catch (IOException ignored) {}
            }
        }

        @Override public void onTableEnd(TableDef t, long rowsEmitted) { delegate.onTableEnd(t, rowsEmitted); }
        @Override public void close() { onClose.run(); }
    }
}
