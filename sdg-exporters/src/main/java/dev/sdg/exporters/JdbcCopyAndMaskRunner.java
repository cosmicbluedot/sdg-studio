package dev.sdg.exporters;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.RunCancelledException;
import dev.sdg.core.planner.CompositeKey;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.SubsetGraphPlanner;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.security.SqlSafetyGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/**
 * High-speed, enterprise Copy-and-Mask (Source DB → Mask PII → Target DB / Files) streaming runner.
 * Supports 3 FK handling modes, unlimited full-table streaming, wave-parallel Virtual Thread
 * execution, and Dry-Run masked preview via {@link CopyMaskPreflightInspector}.
 */
public final class JdbcCopyAndMaskRunner {

    private static final Logger log = LoggerFactory.getLogger(JdbcCopyAndMaskRunner.class);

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
            Map<String, Map<String, FpeColumnConfig>> fpeOptions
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
                    includedTables, tableWhereClauses, tableRowLimits, null, Map.of());
        }

        public CopyMaskOptions(
                String sourceDataSourceId,
                MaskingConfig.FkHandlingMode fkMode,
                boolean revalidateConstraints,
                int defaultMaxRowsPerTable,
                int parallelism,
                List<String> includedTables,
                Map<String, String> tableWhereClauses,
                Map<String, Integer> tableRowLimits
        ) {
            this(sourceDataSourceId, fkMode, revalidateConstraints, defaultMaxRowsPerTable, parallelism,
                    includedTables, tableWhereClauses, tableRowLimits, null, Map.of());
        }

        public CopyMaskOptions {
            fkMode = fkMode == null ? MaskingConfig.FkHandlingMode.FK_COHERENT : fkMode;
            defaultMaxRowsPerTable = Math.max(0, defaultMaxRowsPerTable); // 0 = unlimited
            parallelism = Math.clamp(parallelism <= 0 ? 1 : parallelism, 1, 8);
            includedTables = includedTables == null ? List.of() : List.copyOf(includedTables);
            tableWhereClauses = tableWhereClauses == null ? Map.of() : Map.copyOf(tableWhereClauses);
            tableRowLimits = tableRowLimits == null ? Map.of() : Map.copyOf(tableRowLimits);
            fpeOptions = fpeOptions == null ? Map.of() : fpeOptions;
        }

        public boolean hasActiveSubset() {
            return subsetConfig != null && subsetConfig.isEnabled()
                    && subsetConfig.getAnchorTable() != null && !subsetConfig.getAnchorTable().isBlank();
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

        if (opts.hasActiveSubset()) {
            SchemaModel tempSchema = new SchemaModel(DialectType.GENERIC, candidates);
            SubsetGraphPlanner.StaticSubsetPlan sp = SubsetGraphPlanner.plan(tempSchema, null, opts.subsetConfig(), dsFilter);
            List<TableDef> ordered = new ArrayList<>();
            for (SubsetGraphPlanner.PlannedTable pt : sp.tables()) {
                TableDef found = SubsetGraphPlanner.findTable(candidates, pt.table());
                if (found != null) ordered.add(found);
            }
            return ordered;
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
        return execute(sourceConnection, sourceDialectType, plan, opts, masksByTableAndCol,
                masker, sink, progressCallback, () -> false);
    }

    public CopyMaskSummary execute(
            Connection sourceConnection,
            DialectType sourceDialectType,
            GenerationPlan plan,
            CopyMaskOptions opts,
            Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker,
            RowSink sink,
            BiConsumer<String, Long> progressCallback,
            BooleanSupplier cancelled
    ) throws SQLException {
        BooleanSupplier isCancelled = cancelled != null ? cancelled : () -> false;
        long startNanos = System.nanoTime();
        CopyMaskSqlSupport.enforceReadOnlyBestEffort(sourceConnection);
        DatabaseDialect dialect = DialectRegistry.get(sourceDialectType);
        List<TableDef> scopedTables = resolveTargetTables(plan, opts);
        RelationalSubsetResolver.ResolvedSubset resolvedSubset = opts.hasActiveSubset()
                ? resolveSubsetForPlan(sourceConnection, sourceDialectType, plan, opts)
                : null;

        AtomicLong totalRows = new AtomicLong();
        AtomicLong totalMasked = new AtomicLong();
        AtomicLong piiLeaks = new AtomicLong();
        Map<String, Long> rowsByTable = new LinkedHashMap<>();
        Set<String> maskedCols = ConcurrentHashMap.newKeySet();
        Map<TableId, Map<String, Set<Object>>> copiedKeyValues = new ConcurrentHashMap<>();

        for (TableDef table : scopedTables) {
            if (isCancelled.getAsBoolean()) throw new RunCancelledException();
            long count = migrateSingleTable(
                    sourceConnection, dialect, table, scopedTables, opts, masksByTableAndCol, masker,
                    resolvedSubset, copiedKeyValues, sink, null, totalRows, totalMasked, piiLeaks, maskedCols,
                    progressCallback, isCancelled
            );
            rowsByTable.put(table.id().qualifiedName(), count);
        }

        return buildSummary(startNanos, 1, opts.fkMode(), totalRows.get(), totalMasked.get(),
                piiLeaks.get(), rowsByTable, maskedCols, resolvedSubset != null ? resolvedSubset.warnings() : List.of());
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
        return executeParallel(sourceConnFactory, sourceDialectType, plan, opts, masksByTableAndCol,
                masker, perTableTargetSinkFactory, sharedFileSink, progressCallback, () -> false);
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
            BiConsumer<String, Long> progressCallback,
            BooleanSupplier cancelled
    ) throws Exception {
        BooleanSupplier isCancelled = cancelled != null ? cancelled : () -> false;
        long startNanos = System.nanoTime();
        DatabaseDialect dialect = DialectRegistry.get(sourceDialectType);
        List<TableDef> scopedTables = resolveTargetTables(plan, opts);
        final RelationalSubsetResolver.ResolvedSubset resolvedSubset;
        if (opts.hasActiveSubset()) {
            try (Connection initConn = sourceConnFactory.open()) {
                resolvedSubset = resolveSubsetForPlan(initConn, sourceDialectType, plan, opts);
            }
        } else {
            resolvedSubset = null;
        }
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
                if (isCancelled.getAsBoolean()) throw new RunCancelledException();
                List<Future<Void>> futures = new ArrayList<>();
                for (TableDef table : wave) {
                    futures.add(vExec.submit(() -> {
                        if (isCancelled.getAsBoolean()) throw new RunCancelledException();
                        permits.acquire();
                        RowSink perTableSink = null;
                        try (Connection srcConn = sourceConnFactory.open()) {
                            if (isCancelled.getAsBoolean()) throw new RunCancelledException();
                            CopyMaskSqlSupport.enforceReadOnlyBestEffort(srcConn);
                            if (perTableTargetSinkFactory != null) {
                                perTableSink = perTableTargetSinkFactory.openForTable(table);
                            }
                            long count = migrateSingleTable(
                                    srcConn, dialect, table, scopedTables, opts, masksByTableAndCol, masker,
                                    resolvedSubset, copiedKeyValues, perTableSink,
                                    sharedFileSink != null ? new LockedRowSink(sharedFileSink, fileSinkLock) : null,
                                    totalRows, totalMasked, piiLeaks, maskedCols, progressCallback, isCancelled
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
                        for (Future<Void> other : futures) other.cancel(true);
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
                piiLeaks.get(), orderedRows, maskedCols, resolvedSubset != null ? resolvedSubset.warnings() : List.of());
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
        RelationalSubsetResolver.ResolvedSubset resolvedSubset = opts.hasActiveSubset()
                ? resolveSubsetForPlan(sourceConnection, sourceDialectType, plan, opts)
                : null;
        return CopyMaskPreflightInspector.inspect(
                sourceConnection, sourceDialectType, optionalTargetConnection, targetDialectType,
                scopedTables, opts, masksByTableAndCol, masker, sampleRows, resolvedSubset);
    }

    private RelationalSubsetResolver.ResolvedSubset resolveSubsetForPlan(
            Connection sourceConnection,
            DialectType sourceDialectType,
            GenerationPlan plan,
            CopyMaskOptions opts
    ) throws SQLException {
        List<TableDef> allTables = plan.insertOrder().stream()
                .filter(tp -> tp.mode() != TableMode.SKIP)
                .map(TablePlan::table)
                .toList();
        SchemaModel schema = new SchemaModel(sourceDialectType != null ? sourceDialectType : DialectType.GENERIC, allTables);
        long seed = opts.subsetConfig().getSeed() != null ? opts.subsetConfig().getSeed() : 42L;
        return new RelationalSubsetResolver().resolve(
                sourceConnection, sourceDialectType, schema, null, opts.subsetConfig(), opts.sourceDataSourceId(), seed);
    }

    private long migrateSingleTable(
            Connection sourceConnection,
            DatabaseDialect dialect,
            TableDef table,
            List<TableDef> scopedTables,
            CopyMaskOptions opts,
            Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker,
            RelationalSubsetResolver.ResolvedSubset resolvedSubset,
            Map<TableId, Map<String, Set<Object>>> copiedKeyValues,
            RowSink primarySink,
            LockedRowSink lockedFileSink,
            AtomicLong totalRows,
            AtomicLong totalMasked,
            AtomicLong piiLeaks,
            Set<String> maskedCols,
            BiConsumer<String, Long> progressCallback,
            BooleanSupplier isCancelled
    ) throws SQLException {
        if (isCancelled.getAsBoolean()) throw new RunCancelledException();
        List<ColumnDef> cols = table.generatableColumns();
        if (cols.isEmpty()) return 0;

        if (progressCallback != null) {
            progressCallback.accept(table.id().qualifiedName(), totalRows.get());
        }

        Map<String, DataMasker.MaskStrategy> tableMasks = CopyMaskSqlSupport.findTableMasks(masksByTableAndCol, table);
        Map<String, FpeColumnConfig> tableFpe = CopyMaskSqlSupport.findTableFpeOptions(opts.fpeOptions(), table);
        String userWhere = SqlSafetyGuard.validateReadOnlyWhereClause(
                CopyMaskSqlSupport.findTableWhere(opts.tableWhereClauses(), table));
        boolean isSubsetFullCopy = resolvedSubset != null && resolvedSubset.fullCopyTables().contains(table.id());
        Set<CompositeKey> subsetKeys = (resolvedSubset != null && !isSubsetFullCopy)
                ? resolvedSubset.selectedKeys().get(table.id())
                : null;
        int limit = isSubsetFullCopy ? 0 : CopyMaskSqlSupport.findTableLimit(opts.tableRowLimits(), table, opts.defaultMaxRowsPerTable());
        boolean unlimited = (limit == 0);

        List<ForeignKeyDef> activeParentFks = List.of();
        if (opts.fkMode() == MaskingConfig.FkHandlingMode.FK_COHERENT && subsetKeys == null) {
            activeParentFks = table.foreignKeys().stream()
                    .filter(fk -> !fk.targetTable().equals(table.id()))
                    .filter(fk -> copiedKeyValues.containsKey(fk.targetTable()))
                    .toList();
        }

        if (primarySink != null) primarySink.onTableStart(table, TableMode.GENERATE);
        Map<String, Set<Object>> thisTableKeys = copiedKeyValues.computeIfAbsent(table.id(), _ -> new ConcurrentHashMap<>());
        Set<String> trackedKeyCols = CopyMaskSqlSupport.collectTrackedKeyColumns(table, scopedTables);
        List<GeneratedRow> fileBuffer = lockedFileSink != null ? new ArrayList<>(512) : null;

        long count = 0;
        if (subsetKeys != null) {
            if (!subsetKeys.isEmpty()) {
                List<ColumnDef> pkDefs = RelationalSubsetResolver.resolveColumnDefs(table, table.primaryKeyColumns());
                String selectPrefix = CopyMaskSqlSupport.buildSelectSql(dialect, table, cols, null);
                boolean hasSelfRef = table.foreignKeys().stream().anyMatch(ForeignKeyDef::isSelfReference);
                Map<CompositeKey, Map<String, Object>> orderedBuf = hasSelfRef ? new HashMap<>(subsetKeys.size()) : null;
                long[] countRef = {0L};

                RelationalSubsetResolver.forEachKeyBatch(
                        sourceConnection, dialect, table, pkDefs, subsetKeys, selectPrefix, null, rs -> {
                            if (isCancelled.getAsBoolean()) throw new RunCancelledException();
                            Map<String, Object> rawRow = new LinkedHashMap<>();
                            for (int i = 0; i < cols.size(); i++) {
                                ColumnDef col = cols.get(i);
                                rawRow.put(col.name(), CopyMaskSqlSupport.readColumnValue(rs, i + 1, col));
                            }
                            if (orderedBuf != null) {
                                List<Object> pkVals = new ArrayList<>(pkDefs.size());
                                for (ColumnDef pkd : pkDefs) pkVals.add(rawRow.get(pkd.name()));
                                orderedBuf.put(CompositeKey.of(pkVals), rawRow);
                            } else {
                                emitMaskedRow(table, cols, rawRow, tableMasks, tableFpe, masker,
                                        trackedKeyCols, thisTableKeys, primarySink, fileBuffer,
                                        countRef[0], totalRows, totalMasked, piiLeaks, maskedCols, progressCallback);
                                countRef[0]++;
                            }
                        });
                if (orderedBuf != null) {
                    for (CompositeKey key : subsetKeys) {
                        Map<String, Object> rawRow = orderedBuf.get(key);
                        if (rawRow == null) continue;
                        emitMaskedRow(table, cols, rawRow, tableMasks, tableFpe, masker,
                                trackedKeyCols, thisTableKeys, primarySink, fileBuffer,
                                countRef[0], totalRows, totalMasked, piiLeaks, maskedCols, progressCallback);
                        countRef[0]++;
                    }
                }
                count = countRef[0];
            }
        } else {
            String selectSql = CopyMaskSqlSupport.buildSelectSql(dialect, table, cols, userWhere);
            try (Statement st = sourceConnection.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                st.setQueryTimeout(300);
                try {
                    st.setFetchSize(1000);
                } catch (SQLException e) {
                    log.debug("JDBC driver rejected fetch size hint: {}", e.getMessage());
                }
                if (!unlimited) {
                    st.setMaxRows(activeParentFks.isEmpty() ? limit : Math.min(limit * 20, 500_000));
                }
                try (ResultSet rs = st.executeQuery(selectSql)) {
                    while (rs.next() && (unlimited || count < limit)) {
                        if (isCancelled.getAsBoolean()) throw new RunCancelledException();
                        Map<String, Object> rawRow = new LinkedHashMap<>();
                        for (int i = 0; i < cols.size(); i++) {
                            ColumnDef col = cols.get(i);
                            rawRow.put(col.name(), CopyMaskSqlSupport.readColumnValue(rs, i + 1, col));
                        }
                        if (!activeParentFks.isEmpty() && !CopyMaskSqlSupport.satisfiesCopiedParents(rawRow, activeParentFks, copiedKeyValues)) {
                            continue;
                        }
                        emitMaskedRow(table, cols, rawRow, tableMasks, tableFpe, masker,
                                trackedKeyCols, thisTableKeys, primarySink, fileBuffer,
                                count, totalRows, totalMasked, piiLeaks, maskedCols, progressCallback);
                        count++;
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

    private static void emitMaskedRow(
            TableDef table,
            List<ColumnDef> cols,
            Map<String, Object> rawRow,
            Map<String, DataMasker.MaskStrategy> tableMasks,
            Map<String, FpeColumnConfig> tableFpe,
            DataMasker masker,
            Set<String> trackedKeyCols,
            Map<String, Set<Object>> thisTableKeys,
            RowSink primarySink,
            List<GeneratedRow> fileBuffer,
            long rowIndex,
            AtomicLong totalRows,
            AtomicLong totalMasked,
            AtomicLong piiLeaks,
            Set<String> maskedCols,
            BiConsumer<String, Long> progressCallback
    ) {
        Map<String, Object> maskedRow = new LinkedHashMap<>();
        for (ColumnDef col : cols) {
            Object orig = rawRow.get(col.name());
            Object outVal = orig;
            DataMasker.MaskStrategy strategy = CopyMaskSqlSupport.findColMask(tableMasks, col.name());
            if (strategy != null && orig != null) {
                FpeColumnConfig fpeCfg = DataMasker.isFpe(strategy)
                        ? CopyMaskSqlSupport.findColFpe(tableFpe, col.name())
                        : null;
                outVal = masker.maskValue(orig, col, strategy, fpeCfg);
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

        GeneratedRow genRow = new GeneratedRow(table.id(), rowIndex, maskedRow, "COPY_MASK");
        if (primarySink != null) primarySink.onRow(genRow);
        if (fileBuffer != null) fileBuffer.add(genRow);

        long globalCount = totalRows.incrementAndGet();
        if (progressCallback != null && globalCount % 250 == 0) {
            progressCallback.accept(table.id().qualifiedName(), globalCount);
        }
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
            Set<String> maskedCols,
            List<String> extraWarnings
    ) {
        long durationMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        double rps = (totalRows * 1000.0) / durationMs;
        List<String> warnings = new ArrayList<>();
        if (extraWarnings != null) warnings.addAll(extraWarnings);
        if (piiLeaks > 0) {
            warnings.add(piiLeaks + " masked value(s) matched their original value (e.g. very short strings or numeric rounding).");
        }
        return new CopyMaskSummary(totalRows, totalMasked, piiLeaks, durationMs, rps, parallelism,
                fkMode, rowsByTable, maskedCols.stream().sorted().toList(), warnings);
    }
}
