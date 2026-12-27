package dev.sdg.exporters;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.RunCancelledException;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.exporters.copymask.CopyMaskCheckpointStore;
import dev.sdg.exporters.copymask.CopyMaskPreflightPlanner;
import dev.sdg.exporters.copymask.StreamingRowSink;
import dev.sdg.exporters.copymask.WatermarkDeltaPlanner;
import dev.sdg.exporters.subset.SpillableKeySet;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/**
 * High-speed, enterprise Copy-and-Mask (Source DB -> Mask PII -> Target DB / Files) streaming runner.
 * Supports 3 FK handling modes, unbounded full-table streaming with spillable parent-key tracking,
 * checkpointed {@code --resume}, incremental watermark deltas, and wave-parallel Virtual Threads.
 */
public final class JdbcCopyAndMaskRunner {

    @FunctionalInterface
    public interface ConnectionSupplier {
        Connection open() throws Exception;
    }

    @FunctionalInterface
    public interface TableSinkSupplier {
        RowSink openForTable(TableDef table) throws Exception;
    }

    public record CopyMaskOptions(
            String sourceDataSourceId,
            MaskingConfig.FkHandlingMode fkMode,
            boolean revalidateConstraints,
            int defaultMaxRowsPerTable,
            int parallelism,
            List<String> includedTables,
            Map<String, String> tableWhereClauses,
            Map<String, Integer> tableRowLimits,
            SubsetConfig subsetConfig,
            Map<String, Map<String, FpeColumnConfig>> fpeOptions,
            CopyMaskCheckpointStore checkpointStore,
            String runId,
            String resumeRunId,
            boolean resumeRecreateNoPk,
            String incrementalColumn,
            String incrementalSince,
            String incrementalUntil,
            Map<String, WatermarkDeltaPlanner.WatermarkSpec> tableWatermarks,
            int checkpointIntervalRows,
            int queryTimeoutSeconds
    ) {
        public CopyMaskOptions(
                String sourceDataSourceId, MaskingConfig.FkHandlingMode fkMode, boolean revalidateConstraints,
                int defaultMaxRowsPerTable, List<String> includedTables,
                Map<String, String> tableWhereClauses, Map<String, Integer> tableRowLimits
        ) {
            this(sourceDataSourceId, fkMode, revalidateConstraints, defaultMaxRowsPerTable, 1,
                    includedTables, tableWhereClauses, tableRowLimits, null, Map.of());
        }

        public CopyMaskOptions(
                String sourceDataSourceId, MaskingConfig.FkHandlingMode fkMode, boolean revalidateConstraints,
                int defaultMaxRowsPerTable, int parallelism, List<String> includedTables,
                Map<String, String> tableWhereClauses, Map<String, Integer> tableRowLimits
        ) {
            this(sourceDataSourceId, fkMode, revalidateConstraints, defaultMaxRowsPerTable, parallelism,
                    includedTables, tableWhereClauses, tableRowLimits, null, Map.of());
        }

        public CopyMaskOptions(
                String sourceDataSourceId, MaskingConfig.FkHandlingMode fkMode, boolean revalidateConstraints,
                int defaultMaxRowsPerTable, int parallelism, List<String> includedTables,
                Map<String, String> tableWhereClauses, Map<String, Integer> tableRowLimits,
                SubsetConfig subsetConfig, Map<String, Map<String, FpeColumnConfig>> fpeOptions
        ) {
            this(sourceDataSourceId, fkMode, revalidateConstraints, defaultMaxRowsPerTable, parallelism,
                    includedTables, tableWhereClauses, tableRowLimits, subsetConfig, fpeOptions,
                    null, null, null, false, null, null, null, Map.of(), 50_000, 0);
        }

        public CopyMaskOptions {
            fkMode = fkMode == null ? MaskingConfig.FkHandlingMode.FK_COHERENT : fkMode;
            defaultMaxRowsPerTable = Math.max(0, defaultMaxRowsPerTable);
            parallelism = Math.clamp(parallelism <= 0 ? 1 : parallelism, 1, 8);
            includedTables = includedTables == null ? List.of() : List.copyOf(includedTables);
            tableWhereClauses = tableWhereClauses == null ? Map.of() : Map.copyOf(tableWhereClauses);
            tableRowLimits = tableRowLimits == null ? Map.of() : Map.copyOf(tableRowLimits);
            fpeOptions = fpeOptions == null ? Map.of() : fpeOptions;
            tableWatermarks = tableWatermarks == null ? Map.of() : Map.copyOf(tableWatermarks);
            checkpointIntervalRows = checkpointIntervalRows <= 0 ? 50_000 : checkpointIntervalRows;
            queryTimeoutSeconds = Math.max(0, queryTimeoutSeconds);
        }

        public CopyMaskOptions withResumeAndDelta(
                CopyMaskCheckpointStore store, String runId, String resumeRunId, boolean recreateNoPk,
                String incCol, String since, String until,
                Map<String, WatermarkDeltaPlanner.WatermarkSpec> watermarks,
                int checkpointIntervalRows, int queryTimeoutSeconds
        ) {
            return new CopyMaskOptions(sourceDataSourceId, fkMode, revalidateConstraints, defaultMaxRowsPerTable,
                    parallelism, includedTables, tableWhereClauses, tableRowLimits, subsetConfig, fpeOptions,
                    store, runId, resumeRunId, recreateNoPk, incCol, since, until, watermarks,
                    checkpointIntervalRows, queryTimeoutSeconds);
        }

        public boolean hasActiveSubset() {
            return subsetConfig != null && subsetConfig.isEnabled()
                    && subsetConfig.getAnchorTable() != null && !subsetConfig.getAnchorTable().isBlank();
        }
    }

    public record CopyMaskSummary(
            long totalRowsCopied, long totalValuesMasked, long piiLeakChecksFailed,
            long durationMs, double rowsPerSecond, int parallelismUsed,
            MaskingConfig.FkHandlingMode fkMode, Map<String, Long> rowsByTable,
            List<String> maskedColumns, List<String> warnings
    ) {}

    public record TablePreview(
            String table, List<String> columns, List<String> maskedColumns,
            List<Map<String, Object>> maskedRows, long sourcePreviewed,
            long piiLeaksDetected, boolean targetTableExists, List<String> targetWarnings
    ) {}

    public record DryRunPreview(
            MaskingConfig.FkHandlingMode fkMode, boolean targetChecked, boolean zeroPiiLeakVerified,
            List<String> plannedFkStatements, List<TablePreview> tables
    ) {}

    public CopyMaskSummary execute(
            Connection sourceConnection, DialectType sourceDialectType, GenerationPlan plan,
            Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker, int maxRowsPerTable, RowSink sink
    ) throws SQLException {
        return execute(sourceConnection, sourceDialectType, null, plan, masksByTableAndCol, masker, maxRowsPerTable, sink);
    }

    public CopyMaskSummary execute(
            Connection sourceConnection, DialectType sourceDialectType, String sourceDataSourceId,
            GenerationPlan plan, Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker, int maxRowsPerTable, RowSink sink
    ) throws SQLException {
        CopyMaskOptions opts = new CopyMaskOptions(
                sourceDataSourceId, MaskingConfig.FkHandlingMode.FK_COHERENT, false,
                maxRowsPerTable, 1, List.of(), Map.of(), Map.of());
        return execute(sourceConnection, sourceDialectType, plan, opts, masksByTableAndCol, masker, sink, null);
    }

    public List<TableDef> resolveTargetTables(GenerationPlan plan, CopyMaskOptions opts) {
        return CopyMaskTableCopier.resolveTargetTables(plan, opts);
    }

    public static List<List<TableDef>> computeParallelWaves(
            List<TableDef> scopedTables, MaskingConfig.FkHandlingMode fkMode
    ) {
        return CopyMaskTableCopier.computeParallelWaves(scopedTables, fkMode);
    }

    public CopyMaskSummary execute(
            Connection sourceConnection, DialectType sourceDialectType, GenerationPlan plan,
            CopyMaskOptions opts, Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker, RowSink sink, BiConsumer<String, Long> progressCallback
    ) throws SQLException {
        return execute(sourceConnection, DialectId.from(sourceDialectType), plan, opts, masksByTableAndCol,
                masker, sink, progressCallback, () -> false);
    }

    public CopyMaskSummary execute(
            Connection sourceConnection, DialectId sourceDialectId, GenerationPlan plan,
            CopyMaskOptions opts, Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker, RowSink sink, BiConsumer<String, Long> progressCallback
    ) throws SQLException {
        return execute(sourceConnection, sourceDialectId, plan, opts, masksByTableAndCol,
                masker, sink, progressCallback, () -> false);
    }

    public CopyMaskSummary execute(
            Connection sourceConnection, DialectType sourceDialectType, GenerationPlan plan,
            CopyMaskOptions opts, Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker, RowSink sink, BiConsumer<String, Long> progressCallback,
            BooleanSupplier cancelled
    ) throws SQLException {
        return execute(sourceConnection, DialectId.from(sourceDialectType), plan, opts,
                masksByTableAndCol, masker, sink, progressCallback, cancelled);
    }

    public CopyMaskSummary execute(
            Connection sourceConnection, DialectId sourceDialectId, GenerationPlan plan,
            CopyMaskOptions opts, Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker, RowSink sink, BiConsumer<String, Long> progressCallback,
            BooleanSupplier cancelled
    ) throws SQLException {
        BooleanSupplier isCancelled = cancelled != null ? cancelled : () -> false;
        long startNanos = System.nanoTime();
        DatabaseDialect dialect = DialectRegistry.get(sourceDialectId);
        List<TableDef> scopedTables = resolveTargetTables(plan, opts);
        boolean trackParents = CopyMaskPreflightPlanner.requiresParentKeyTracking(
                scopedTables, opts, opts.hasActiveSubset(), false, false);

        AtomicLong totalRows = new AtomicLong();
        AtomicLong totalMasked = new AtomicLong();
        AtomicLong piiLeaks = new AtomicLong();
        Map<String, Long> rowsByTable = new LinkedHashMap<>();
        Set<String> maskedCols = ConcurrentHashMap.newKeySet();
        Map<TableId, Map<String, SpillableKeySet>> copiedKeyValues = new ConcurrentHashMap<>();

        try (RelationalSubsetResolver.ResolvedSubset resolvedSubset = opts.hasActiveSubset()
                ? resolveSubsetForPlan(sourceConnection, sourceDialectId, plan, opts) : null) {
            if (!opts.hasActiveSubset()) {
                CopyMaskSqlSupport.enforceReadOnlyBestEffort(sourceConnection);
            }
            for (TableDef table : scopedTables) {
                if (isCancelled.getAsBoolean()) throw new RunCancelledException();
                long count = CopyMaskTableCopier.migrateSingleTable(
                        sourceConnection, dialect, table, scopedTables, opts, masksByTableAndCol, masker,
                        resolvedSubset, trackParents, copiedKeyValues, sink,
                        totalRows, totalMasked, piiLeaks, maskedCols, progressCallback, isCancelled);
                rowsByTable.put(table.id().qualifiedName(), count);
            }
            return CopyMaskTableCopier.buildSummary(startNanos, 1, opts.fkMode(), totalRows.get(), totalMasked.get(),
                    piiLeaks.get(), rowsByTable, maskedCols,
                    resolvedSubset != null ? resolvedSubset.warnings() : List.of());
        } finally {
            CopyMaskSqlSupport.closeCopiedKeySets(copiedKeyValues);
        }
    }

    public CopyMaskSummary executeParallel(
            ConnectionSupplier sourceConnFactory, DialectType sourceDialectType, GenerationPlan plan,
            CopyMaskOptions opts, Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker, TableSinkSupplier perTableTargetSinkFactory, RowSink sharedFileSink,
            BiConsumer<String, Long> progressCallback
    ) throws Exception {
        return executeParallel(sourceConnFactory, sourceDialectType, plan, opts, masksByTableAndCol,
                masker, perTableTargetSinkFactory, sharedFileSink, progressCallback, () -> false);
    }

    public CopyMaskSummary executeParallel(
            ConnectionSupplier sourceConnFactory, DialectType sourceDialectType, GenerationPlan plan,
            CopyMaskOptions opts, Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker, TableSinkSupplier perTableTargetSinkFactory, RowSink sharedFileSink,
            BiConsumer<String, Long> progressCallback, BooleanSupplier cancelled
    ) throws Exception {
        BooleanSupplier isCancelled = cancelled != null ? cancelled : () -> false;
        long startNanos = System.nanoTime();
        DatabaseDialect dialect = DialectRegistry.get(sourceDialectType);
        List<TableDef> scopedTables = resolveTargetTables(plan, opts);
        boolean trackParents = CopyMaskPreflightPlanner.requiresParentKeyTracking(
                scopedTables, opts, opts.hasActiveSubset(), false, false);
        List<List<TableDef>> waves = computeParallelWaves(scopedTables, opts.fkMode());
        int effectiveParallelism = Math.min(opts.parallelism(), Math.max(1, scopedTables.size()));

        AtomicLong totalRows = new AtomicLong();
        AtomicLong totalMasked = new AtomicLong();
        AtomicLong piiLeaks = new AtomicLong();
        Map<String, Long> rowsByTable = new ConcurrentHashMap<>();
        Set<String> maskedCols = ConcurrentHashMap.newKeySet();
        Map<TableId, Map<String, SpillableKeySet>> copiedKeyValues = new ConcurrentHashMap<>();
        Object fileSinkLock = new Object();
        Semaphore permits = new Semaphore(effectiveParallelism);
        AtomicInteger componentSeq = new AtomicInteger();

        try (RelationalSubsetResolver.ResolvedSubset resolvedSubset = opts.hasActiveSubset()
                ? resolveSubsetWithFactory(sourceConnFactory, sourceDialectType, plan, opts) : null;
             ExecutorService vExec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (List<TableDef> wave : waves) {
                if (isCancelled.getAsBoolean()) throw new RunCancelledException();
                List<Future<Void>> futures = new ArrayList<>();
                for (TableDef table : wave) {
                    int compIdx = componentSeq.getAndIncrement();
                    futures.add(vExec.submit(() -> {
                        if (isCancelled.getAsBoolean()) throw new RunCancelledException();
                        permits.acquire();
                        RowSink perTableSink = null;
                        try (Connection srcConn = sourceConnFactory.open();
                             StreamingRowSink isolatedFileSink = StreamingRowSink.forParallelTable(sharedFileSink, fileSinkLock, compIdx)) {
                            if (isCancelled.getAsBoolean()) throw new RunCancelledException();
                            CopyMaskSqlSupport.enforceReadOnlyBestEffort(srcConn);
                            if (perTableTargetSinkFactory != null) perTableSink = perTableTargetSinkFactory.openForTable(table);
                            RowSink combinedSink = combineTableSinks(perTableSink, isolatedFileSink);
                            long count = CopyMaskTableCopier.migrateSingleTable(
                                    srcConn, dialect, table, scopedTables, opts, masksByTableAndCol, masker,
                                    resolvedSubset, trackParents, copiedKeyValues, combinedSink,
                                    totalRows, totalMasked, piiLeaks, maskedCols, progressCallback, isCancelled);
                            rowsByTable.put(table.id().qualifiedName(), count);
                            return null;
                        } finally {
                            if (perTableSink instanceof AutoCloseable ac) {
                                try { ac.close(); } catch (Exception ignored) {}
                            }
                            permits.release();
                        }
                    }));
                }
                awaitWaveFutures(futures);
            }
            Map<String, Long> orderedRows = new LinkedHashMap<>();
            for (TableDef t : scopedTables) orderedRows.put(t.id().qualifiedName(), rowsByTable.getOrDefault(t.id().qualifiedName(), 0L));
            return CopyMaskTableCopier.buildSummary(startNanos, effectiveParallelism, opts.fkMode(),
                    totalRows.get(), totalMasked.get(), piiLeaks.get(), orderedRows, maskedCols,
                    resolvedSubset != null ? resolvedSubset.warnings() : List.of());
        } finally {
            CopyMaskSqlSupport.closeCopiedKeySets(copiedKeyValues);
        }
    }

    public DryRunPreview previewAndPreflight(
            Connection sourceConnection, DialectType sourceDialectType,
            Connection optionalTargetConnection, DialectType targetDialectType,
            GenerationPlan plan, CopyMaskOptions opts,
            Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker, int sampleRows
    ) throws SQLException {
        List<TableDef> scopedTables = resolveTargetTables(plan, opts);
        try (RelationalSubsetResolver.ResolvedSubset resolvedSubset = opts.hasActiveSubset()
                ? resolveSubsetForPlan(sourceConnection, DialectId.from(sourceDialectType), plan, opts) : null) {
            return CopyMaskPreflightInspector.inspect(
                    sourceConnection, sourceDialectType, optionalTargetConnection, targetDialectType,
                    scopedTables, opts, masksByTableAndCol, masker, sampleRows, resolvedSubset);
        }
    }

    private RelationalSubsetResolver.ResolvedSubset resolveSubsetWithFactory(
            ConnectionSupplier factory, DialectType srcDialect, GenerationPlan plan, CopyMaskOptions opts
    ) throws Exception {
        try (Connection initConn = factory.open()) {
            return resolveSubsetForPlan(initConn, DialectId.from(srcDialect), plan, opts);
        }
    }

    private RelationalSubsetResolver.ResolvedSubset resolveSubsetForPlan(
            Connection sourceConnection, DialectId sourceDialectId, GenerationPlan plan, CopyMaskOptions opts
    ) throws SQLException {
        List<TableDef> allTables = plan.insertOrder().stream()
                .filter(tp -> tp.mode() != TableMode.SKIP).map(TablePlan::table).toList();
        SchemaModel schema = new SchemaModel(sourceDialectId != null ? sourceDialectId : DialectId.GENERIC, allTables);
        long seed = opts.subsetConfig().getSeed() != null ? opts.subsetConfig().getSeed() : 42L;
        return new RelationalSubsetResolver().resolveForDialect(
                sourceConnection, sourceDialectId, schema, null, opts.subsetConfig(), opts.sourceDataSourceId(), seed);
    }

    private static RowSink combineTableSinks(RowSink a, RowSink b) {
        if (a == null) return b;
        if (b == null) return a;
        return new CompositeRowSink(List.of(a, b));
    }

    private static void awaitWaveFutures(List<Future<Void>> futures) throws Exception {
        for (Future<Void> f : futures) {
            try {
                f.get();
            } catch (ExecutionException ee) {
                for (Future<Void> other : futures) other.cancel(true);
                Throwable cause = ee.getCause();
                if (cause instanceof Exception ex) throw ex;
                if (cause instanceof Error err) throw err;
                throw new RuntimeException(cause);
            }
        }
    }
}
