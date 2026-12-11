package dev.sdg.exporters;

import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.security.SqlSafetyGuard;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * High-speed, enterprise Copy-and-Mask (Source DB → Mask PII → Target DB / Files) streaming runner.
 * Supports 3 FK handling modes, unlimited full-table streaming, wave-parallel Virtual Thread
 * execution, and Dry-Run masked preview via {@link CopyMaskPreflightInspector}.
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
            Map<String, Integer> tableRowLimits
    ) {
        public CopyMaskOptions(
                String sourceDataSourceId,
                MaskingConfig.FkHandlingMode fkMode,
                boolean revalidateConstraints,
                int defaultMaxRowsPerTable,
                List<String> includedTables,
                Map<String, String> tableWhereClauses,
                Map<String, Integer> tableRowLimits
        ) {
            this(sourceDataSourceId, fkMode, revalidateConstraints, defaultMaxRowsPerTable, 1,
                    includedTables, tableWhereClauses, tableRowLimits);
        }

        public CopyMaskOptions {
            fkMode = fkMode == null ? MaskingConfig.FkHandlingMode.FK_COHERENT : fkMode;
            defaultMaxRowsPerTable = Math.max(0, defaultMaxRowsPerTable); // 0 = unlimited
            parallelism = Math.clamp(parallelism <= 0 ? 1 : parallelism, 1, 8);
            includedTables = includedTables == null ? List.of() : List.copyOf(includedTables);
            tableWhereClauses = tableWhereClauses == null ? Map.of() : Map.copyOf(tableWhereClauses);
            tableRowLimits = tableRowLimits == null ? Map.of() : Map.copyOf(tableRowLimits);
        }
    }

    public record CopyMaskSummary(
            long totalRowsCopied,
            long totalValuesMasked,
            long piiLeakChecksFailed,
            long durationMs,
            double rowsPerSecond,
            int parallelismUsed,
            MaskingConfig.FkHandlingMode fkMode,
            Map<String, Long> rowsByTable,
            List<String> maskedColumns,
            List<String> warnings
    ) {}

    public record TablePreview(
            String table,
            List<String> columns,
            List<String> maskedColumns,
            List<Map<String, Object>> maskedRows,
            long sourcePreviewed,
            long piiLeaksDetected,
            boolean targetTableExists,
            List<String> targetWarnings
    ) {}

    public record DryRunPreview(
            MaskingConfig.FkHandlingMode fkMode,
            boolean targetChecked,
            boolean zeroPiiLeakVerified,
            List<String> plannedFkStatements,
            List<TablePreview> tables
    ) {}

    public CopyMaskSummary execute(
            Connection sourceConnection,
            DialectType sourceDialectType,
            GenerationPlan plan,
            Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker,
            int maxRowsPerTable,
            RowSink sink
    ) throws SQLException {
        return execute(sourceConnection, sourceDialectType, null, plan, masksByTableAndCol, masker, maxRowsPerTable, sink);
    }

    public CopyMaskSummary execute(
            Connection sourceConnection,
            DialectType sourceDialectType,
            String sourceDataSourceId,
            GenerationPlan plan,
            Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker,
            int maxRowsPerTable,
            RowSink sink
    ) throws SQLException {
        CopyMaskOptions opts = new CopyMaskOptions(
                sourceDataSourceId, MaskingConfig.FkHandlingMode.FK_COHERENT, false,
                maxRowsPerTable, 1, List.of(), Map.of(), Map.of());
        return execute(sourceConnection, sourceDialectType, plan, opts, masksByTableAndCol, masker, sink, null);
    }

    /**
     * Resolves the ordered list of tables to migrate based on datasource filter, included tables, and FK mode.
     */
    public List<TableDef> resolveTargetTables(GenerationPlan plan, CopyMaskOptions opts) {
        String dsFilter = (opts.sourceDataSourceId() != null && !opts.sourceDataSourceId().isBlank())
                ? opts.sourceDataSourceId().trim() : null;

        List<TableDef> candidates = new ArrayList<>();
        Map<TableId, TableDef> byId = new LinkedHashMap<>();
        for (TablePlan tp : plan.insertOrder()) {
            if (tp.mode() == TableMode.SKIP) continue;
            TableDef t = tp.table();
            if (dsFilter != null && t.id().dataSource() != null && !t.id().dataSource().equalsIgnoreCase(dsFilter)) {
                continue;
            }
            candidates.add(t);
            byId.put(t.id(), t);
        }

        if (opts.includedTables().isEmpty()) {
            return candidates;
        }

        Set<TableId> selected = new LinkedHashSet<>();
        for (TableDef t : candidates) {
            if (CopyMaskSqlSupport.matchesAny(t, opts.includedTables())) {
                selected.add(t.id());
            }
        }

        if (opts.fkMode() == MaskingConfig.FkHandlingMode.FK_COHERENT) {
            Deque<TableId> queue = new ArrayDeque<>(selected);
            while (!queue.isEmpty()) {
                TableDef def = byId.get(queue.poll());
                if (def == null) continue;
                for (ForeignKeyDef fk : def.foreignKeys()) {
                    TableId parentId = fk.targetTable();
                    if (byId.containsKey(parentId) && selected.add(parentId)) {
                        queue.add(parentId);
                    }
                }
            }
        }

        List<TableDef> ordered = new ArrayList<>();
        for (TableDef t : candidates) {
            if (selected.contains(t.id())) ordered.add(t);
        }
        return ordered;
    }

    /**
     * Groups scoped tables into concurrent execution waves.
     */
    public static List<List<TableDef>> computeParallelWaves(
            List<TableDef> scopedTables,
            MaskingConfig.FkHandlingMode fkMode
    ) {
        if (scopedTables.isEmpty()) return List.of();
        if (fkMode != MaskingConfig.FkHandlingMode.FK_COHERENT) {
            return List.of(List.copyOf(scopedTables));
        }
        Set<TableId> inScope = new HashSet<>();
        for (TableDef t : scopedTables) inScope.add(t.id());

        Map<TableId, Integer> depthMap = new HashMap<>();
        int maxDepth = 0;
        for (TableDef t : scopedTables) {
            int depth = 0;
            for (ForeignKeyDef fk : t.foreignKeys()) {
                TableId parent = fk.targetTable();
                if (!parent.equals(t.id()) && inScope.contains(parent)) {
                    depth = Math.max(depth, depthMap.getOrDefault(parent, 0) + 1);
                }
            }
            depthMap.put(t.id(), depth);
            maxDepth = Math.max(maxDepth, depth);
        }

        List<List<TableDef>> waves = new ArrayList<>();
        for (int i = 0; i <= maxDepth; i++) waves.add(new ArrayList<>());
        for (TableDef t : scopedTables) {
            waves.get(depthMap.getOrDefault(t.id(), 0)).add(t);
        }
        return waves.stream().filter(w -> !w.isEmpty()).map(List::copyOf).toList();
    }

    public CopyMaskSummary execute(
            Connection sourceConnection,
            DialectType sourceDialectType,
            GenerationPlan plan,
            CopyMaskOptions opts,
            Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker,
            RowSink sink,
            BiConsumer<String, Long> progressCallback
    ) throws SQLException {
        long startNanos = System.nanoTime();
        CopyMaskSqlSupport.enforceReadOnlyBestEffort(sourceConnection);
        DatabaseDialect dialect = DialectRegistry.get(sourceDialectType);
        List<TableDef> scopedTables = resolveTargetTables(plan, opts);

        AtomicLong totalRows = new AtomicLong();
        AtomicLong totalMasked = new AtomicLong();
        AtomicLong piiLeaks = new AtomicLong();
        Map<String, Long> rowsByTable = new LinkedHashMap<>();
        Set<String> maskedCols = ConcurrentHashMap.newKeySet();
        Map<TableId, Map<String, Set<Object>>> copiedKeyValues = new ConcurrentHashMap<>();

        for (TableDef table : scopedTables) {
            long count = migrateSingleTable(
                    sourceConnection, dialect, table, scopedTables, opts, masksByTableAndCol, masker,
                    copiedKeyValues, sink, null, totalRows, totalMasked, piiLeaks, maskedCols, progressCallback
            );
            rowsByTable.put(table.id().qualifiedName(), count);
        }

        return buildSummary(startNanos, 1, opts.fkMode(), totalRows.get(), totalMasked.get(),
                piiLeaks.get(), rowsByTable, maskedCols);
    }

    public CopyMaskSummary executeParallel(
            ConnectionSupplier sourceConnFactory,
            DialectType sourceDialectType,
            GenerationPlan plan,
            CopyMaskOptions opts,
            Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker,
            TableSinkSupplier perTableTargetSinkFactory,
            RowSink sharedFileSink,
            BiConsumer<String, Long> progressCallback
    ) throws Exception {
        long startNanos = System.nanoTime();
        DatabaseDialect dialect = DialectRegistry.get(sourceDialectType);
        List<TableDef> scopedTables = resolveTargetTables(plan, opts);
        List<List<TableDef>> waves = computeParallelWaves(scopedTables, opts.fkMode());
        int effectiveParallelism = Math.min(opts.parallelism(), Math.max(1, scopedTables.size()));

        AtomicLong totalRows = new AtomicLong();
        AtomicLong totalMasked = new AtomicLong();
        AtomicLong piiLeaks = new AtomicLong();
        Map<String, Long> rowsByTable = new ConcurrentHashMap<>();
        Set<String> maskedCols = ConcurrentHashMap.newKeySet();
        Map<TableId, Map<String, Set<Object>>> copiedKeyValues = new ConcurrentHashMap<>();
        Object fileSinkLock = new Object();
        Semaphore permits = new Semaphore(effectiveParallelism);

        try (ExecutorService vExec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (List<TableDef> wave : waves) {
                List<Future<Void>> futures = new ArrayList<>();
                for (TableDef table : wave) {
                    futures.add(vExec.submit(() -> {
                        permits.acquire();
                        RowSink perTableSink = null;
                        try (Connection srcConn = sourceConnFactory.open()) {
                            CopyMaskSqlSupport.enforceReadOnlyBestEffort(srcConn);
                            if (perTableTargetSinkFactory != null) {
                                perTableSink = perTableTargetSinkFactory.openForTable(table);
                            }
                            long count = migrateSingleTable(
                                    srcConn, dialect, table, scopedTables, opts, masksByTableAndCol, masker,
                                    copiedKeyValues, perTableSink,
                                    sharedFileSink != null ? new LockedRowSink(sharedFileSink, fileSinkLock) : null,
                                    totalRows, totalMasked, piiLeaks, maskedCols, progressCallback
                            );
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
                for (Future<Void> f : futures) {
                    try {
                        f.get();
                    } catch (ExecutionException ee) {
                        Throwable cause = ee.getCause();
                        if (cause instanceof Exception ex) throw ex;
                        if (cause instanceof Error err) throw err;
                        throw new RuntimeException(cause);
                    }
                }
            }
        }

        Map<String, Long> orderedRows = new LinkedHashMap<>();
        for (TableDef t : scopedTables) {
            orderedRows.put(t.id().qualifiedName(), rowsByTable.getOrDefault(t.id().qualifiedName(), 0L));
        }

        return buildSummary(startNanos, effectiveParallelism, opts.fkMode(), totalRows.get(), totalMasked.get(),
                piiLeaks.get(), orderedRows, maskedCols);
    }

    public DryRunPreview previewAndPreflight(
            Connection sourceConnection,
            DialectType sourceDialectType,
            Connection optionalTargetConnection,
            DialectType targetDialectType,
            GenerationPlan plan,
            CopyMaskOptions opts,
            Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker,
            int sampleRows
    ) throws SQLException {
        List<TableDef> scopedTables = resolveTargetTables(plan, opts);
        return CopyMaskPreflightInspector.inspect(
                sourceConnection, sourceDialectType, optionalTargetConnection, targetDialectType,
                scopedTables, opts, masksByTableAndCol, masker, sampleRows);
    }

    private long migrateSingleTable(
            Connection sourceConnection,
            DatabaseDialect dialect,
            TableDef table,
            List<TableDef> scopedTables,
            CopyMaskOptions opts,
            Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker,
            Map<TableId, Map<String, Set<Object>>> copiedKeyValues,
            RowSink primarySink,
            LockedRowSink lockedFileSink,
            AtomicLong totalRows,
            AtomicLong totalMasked,
            AtomicLong piiLeaks,
            Set<String> maskedCols,
            BiConsumer<String, Long> progressCallback
    ) throws SQLException {
        List<ColumnDef> cols = table.generatableColumns();
        if (cols.isEmpty()) return 0;

        if (progressCallback != null) {
            progressCallback.accept(table.id().qualifiedName(), totalRows.get());
        }

        Map<String, DataMasker.MaskStrategy> tableMasks = CopyMaskSqlSupport.findTableMasks(masksByTableAndCol, table);
        String userWhere = SqlSafetyGuard.validateReadOnlyWhereClause(
                CopyMaskSqlSupport.findTableWhere(opts.tableWhereClauses(), table));
        int limit = CopyMaskSqlSupport.findTableLimit(opts.tableRowLimits(), table, opts.defaultMaxRowsPerTable());
        boolean unlimited = (limit == 0);

        List<ForeignKeyDef> activeParentFks = List.of();
        if (opts.fkMode() == MaskingConfig.FkHandlingMode.FK_COHERENT) {
            activeParentFks = table.foreignKeys().stream()
                    .filter(fk -> !fk.targetTable().equals(table.id()))
                    .filter(fk -> copiedKeyValues.containsKey(fk.targetTable()))
                    .toList();
        }

        if (primarySink != null) primarySink.onTableStart(table, TableMode.GENERATE);
        String selectSql = CopyMaskSqlSupport.buildSelectSql(dialect, table, cols, userWhere);
        Map<String, Set<Object>> thisTableKeys = copiedKeyValues.computeIfAbsent(table.id(), _ -> new ConcurrentHashMap<>());
        Set<String> trackedKeyCols = CopyMaskSqlSupport.collectTrackedKeyColumns(table, scopedTables);
        List<GeneratedRow> fileBuffer = lockedFileSink != null ? new ArrayList<>(512) : null;

        long count = 0;
        try (Statement st = sourceConnection.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
            st.setQueryTimeout(300);
            try { st.setFetchSize(1000); } catch (SQLException ignored) {}
            if (!unlimited) {
                st.setMaxRows(activeParentFks.isEmpty() ? limit : Math.min(limit * 20, 500_000));
            }
            try (ResultSet rs = st.executeQuery(selectSql)) {
                while (rs.next() && (unlimited || count < limit)) {
                    Map<String, Object> rawRow = new LinkedHashMap<>();
                    for (int i = 0; i < cols.size(); i++) {
                        ColumnDef col = cols.get(i);
                        rawRow.put(col.name(), CopyMaskSqlSupport.readColumnValue(rs, i + 1, col));
                    }

                    if (!activeParentFks.isEmpty() && !CopyMaskSqlSupport.satisfiesCopiedParents(rawRow, activeParentFks, copiedKeyValues)) {
                        continue;
                    }

                    Map<String, Object> maskedRow = new LinkedHashMap<>();
                    for (ColumnDef col : cols) {
                        Object orig = rawRow.get(col.name());
                        Object outVal = orig;
                        DataMasker.MaskStrategy strategy = CopyMaskSqlSupport.findColMask(tableMasks, col.name());
                        if (strategy != null && orig != null) {
                            outVal = masker.maskValue(orig, col, strategy);
                            totalMasked.incrementAndGet();
                            maskedCols.add(table.id().qualifiedName() + "." + col.name() + " (" + strategy + ")");
                            if (CopyMaskSqlSupport.isPiiLeak(orig, outVal, strategy)) {
                                piiLeaks.incrementAndGet();
                            }
                        }
                        maskedRow.put(col.name(), outVal);

                        String upperCol = col.name().toUpperCase(Locale.ROOT);
                        if (trackedKeyCols.contains(upperCol) && orig != null) {
                            thisTableKeys.computeIfAbsent(upperCol, _ -> ConcurrentHashMap.newKeySet())
                                    .add(CopyMaskSqlSupport.normalizeKey(orig));
                        }
                    }

                    GeneratedRow genRow = new GeneratedRow(table.id(), count, maskedRow, "COPY_MASK");
                    if (primarySink != null) primarySink.onRow(genRow);
                    if (fileBuffer != null) fileBuffer.add(genRow);

                    count++;
                    long globalCount = totalRows.incrementAndGet();
                    if (progressCallback != null && globalCount % 250 == 0) {
                        progressCallback.accept(table.id().qualifiedName(), globalCount);
                    }
                }
            }
        }
        if (primarySink != null) primarySink.onTableEnd(table, count);
        if (lockedFileSink != null && fileBuffer != null) {
            lockedFileSink.writeWholeTable(table, fileBuffer, count);
        }
        return count;
    }

    private static final class LockedRowSink {
        private final RowSink delegate;
        private final Object lock;

        LockedRowSink(RowSink delegate, Object lock) {
            this.delegate = delegate;
            this.lock = lock;
        }

        void writeWholeTable(TableDef table, List<GeneratedRow> rows, long count) {
            synchronized (lock) {
                delegate.onTableStart(table, TableMode.GENERATE);
                for (GeneratedRow r : rows) delegate.onRow(r);
                delegate.onTableEnd(table, count);
            }
        }
    }

    private static CopyMaskSummary buildSummary(
            long startNanos,
            int parallelism,
            MaskingConfig.FkHandlingMode fkMode,
            long totalRows,
            long totalMasked,
            long piiLeaks,
            Map<String, Long> rowsByTable,
            Set<String> maskedCols
    ) {
        long durationMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        double rps = (totalRows * 1000.0) / durationMs;
        List<String> warnings = new ArrayList<>();
        if (piiLeaks > 0) {
            warnings.add(piiLeaks + " masked value(s) matched their original value (e.g. very short strings or numeric rounding).");
        }
        return new CopyMaskSummary(totalRows, totalMasked, piiLeaks, durationMs, rps, parallelism,
                fkMode, rowsByTable, maskedCols.stream().sorted().toList(), warnings);
    }
}
