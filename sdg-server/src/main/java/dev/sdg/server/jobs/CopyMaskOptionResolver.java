package dev.sdg.server.jobs;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.exporters.CsvExporter;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcCopyAndMaskRunner;
import dev.sdg.exporters.JsonExporter;
import dev.sdg.exporters.SqlScriptExporter;
import dev.sdg.exporters.parquet.ParquetExporter;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.RunRecord;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Resolves effective Copy &amp; Mask execution options, PII mask strategies, subset seeds,
 * and file export sinks by merging request overrides with workspace {@link MaskingConfig} defaults.
 */
final class CopyMaskOptionResolver {

    private CopyMaskOptionResolver() {}

    record ResolvedPreviewOptions(
            DialectType srcDialect,
            DataMasker masker,
            Map<String, Map<String, DataMasker.MaskStrategy>> masks,
            Map<String, Map<String, String>> exemptions,
            JdbcCopyAndMaskRunner.CopyMaskOptions opts
    ) {}

    record ResolvedExecutionOptions(
            DialectType srcDialect,
            DataMasker masker,
            MaskingConfig.FkHandlingMode fkMode,
            boolean revalidate,
            boolean preserveIds,
            int effectiveBatchSize,
            int parallelism,
            Map<String, Map<String, DataMasker.MaskStrategy>> masks,
            Map<String, Map<String, String>> exemptions,
            JdbcCopyAndMaskRunner.CopyMaskOptions opts
    ) {}

    static ResolvedPreviewOptions resolvePreviewOptions(
            ProjectConfig cfg,
            SchemaModel schema,
            ApiDtos.CopyMaskPreviewRequest req,
            ServerSecretService secrets
    ) {
        MaskingConfig saved = cfg.getMasking();
        DialectType srcDialect = req.sourceDialect() != null
                ? req.sourceDialect()
                : DialectRegistry.detectFromJdbcUrl(req.sourceJdbcUrl());
        long seed = req.seed() != null
                ? req.seed()
                : (saved != null && saved.getSeed() != null ? saved.getSeed() : cfg.getSeed());
        DataMasker masker = new DataMasker(seed, Locale.forLanguageTag(cfg.getLocale()), secrets.resolve(req.maskSecret()));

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
        Map<String, Map<String, String>> exemptions = saved != null ? saved.getExemptions() : Map.of();
        SubsetConfig subset = req.subset() != null ? req.subset() : (saved != null ? saved.getSubset() : null);
        Map<String, Map<String, FpeColumnConfig>> fpeOpts = req.fpeOptions() != null
                ? req.fpeOptions()
                : (saved != null ? saved.getFpeOptions() : Map.of());

        JdbcCopyAndMaskRunner.CopyMaskOptions opts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                req.sourceDataSourceId(), fkMode, false, 25, 1, included, wheres, Map.of(),
                withDefaultSeed(subset, seed), fpeOpts);
        return new ResolvedPreviewOptions(srcDialect, masker, masks, exemptions, opts);
    }

    static ResolvedExecutionOptions resolveExecutionOptions(
            ProjectConfig cfg,
            SchemaModel schema,
            ApiDtos.CopyMaskRequest req,
            ServerSecretService secrets
    ) {
        MaskingConfig saved = cfg.getMasking();
        DialectType srcDialect = req.sourceDialect() != null
                ? req.sourceDialect()
                : DialectRegistry.detectFromJdbcUrl(req.sourceJdbcUrl());
        long seed = req.seed() != null
                ? req.seed()
                : (saved != null && saved.getSeed() != null ? saved.getSeed() : cfg.getSeed());
        DataMasker masker = new DataMasker(seed, Locale.forLanguageTag(cfg.getLocale()), secrets.resolve(req.maskSecret()));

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
        Map<String, Map<String, String>> exemptions = saved != null ? saved.getExemptions() : Map.of();
        SubsetConfig subset = req.subset() != null ? req.subset() : (saved != null ? saved.getSubset() : null);
        Map<String, Map<String, FpeColumnConfig>> fpeOpts = req.fpeOptions() != null
                ? req.fpeOptions()
                : (saved != null ? saved.getFpeOptions() : Map.of());

        JdbcCopyAndMaskRunner.CopyMaskOptions opts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                req.sourceDataSourceId(), fkMode, revalidate, defaultLimit, parallelism, included, wheres, limits,
                withDefaultSeed(subset, seed), fpeOpts);
        return new ResolvedExecutionOptions(
                srcDialect, masker, fkMode, revalidate, preserveIds, effectiveBatchSize, parallelism, masks, exemptions, opts);
    }

    static List<RowSink> buildFileSinks(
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
}
