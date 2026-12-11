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
import dev.sdg.core.security.SqlSafetyGuard;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.sql.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * High-speed, enterprise Copy-and-Mask (Source DB → Mask PII → Target DB / Files) streaming runner.
 * <p>
 * Supports:
 * <ul>
 *   <li>All 3 FK handling modes ({@code FK_COHERENT}, {@code DISABLE_TARGET_FKS}, {@code IGNORE_FKS})</li>
 *   <li>Unlimited full-table streaming ({@code defaultMaxRowsPerTable == 0}) with {@code setFetchSize(1000)}</li>
 *   <li>Wave-parallel multi-table execution on Java 25 Virtual Threads ({@link #executeParallel})</li>
 *   <li>Read-only source sessions, sanitized {@code WHERE} predicates via {@link SqlSafetyGuard},
 *       keyed {@code HmacSHA256} masking, zero-PII-leak verification, and Dry-Run masked preview</li>
 * </ul>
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
            defaultMaxRowsPerTable = Math.max(0, defaultMaxRowsPerTable); // 0 = unlimited!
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

    /** Backward-compatible overload. */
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

    /** Backward-compatible overload with dataSource filter. */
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
            if (matchesAny(t, opts.includedTables())) {
                selected.add(t.id());
            }
        }

        if (opts.fkMode() == MaskingConfig.FkHandlingMode.FK_COHERENT) {
            Deque<TableId> queue = new ArrayDeque<>(selected);
            while (!queue.isEmpty()) {
                TableId cur = queue.poll();
                TableDef def = byId.get(cur);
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
            if (selected.contains(t.id())) {
                ordered.add(t);
            }
        }
        return ordered;
    }

    /**
     * Groups scoped tables into concurrent execution waves.
     * In {@code DISABLE_TARGET_FKS} / {@code IGNORE_FKS} mode, all tables run in a single parallel wave.
     * In {@code FK_COHERENT} mode, tables at the same topological depth run concurrently.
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

    /**
     * Single-connection sequential execution (used when parallelism == 1 or reusing a single caller connection).
     */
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
        enforceReadOnlyBestEffort(sourceConnection);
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

    /**
     * Wave-parallel multi-table Copy-and-Mask execution powered by Java 25 Virtual Threads.
     * Each concurrent worker opens its own dedicated read-only Source connection and per-table Target sink,
     * saturating multi-core CPU masking ({@code ThreadLocal<Mac>}) and parallel DB I/O while keeping
     * exact parent→child wave ordering in {@code FK_COHERENT} mode.
     */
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
                            enforceReadOnlyBestEffort(srcConn);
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

        // Preserve deterministic table ordering in the audit map
        Map<String, Long> orderedRows = new LinkedHashMap<>();
        for (TableDef t : scopedTables) {
            orderedRows.put(t.id().qualifiedName(), rowsByTable.getOrDefault(t.id().qualifiedName(), 0L));
        }

        return buildSummary(startNanos, effectiveParallelism, opts.fkMode(), totalRows.get(), totalMasked.get(),
                piiLeaks.get(), orderedRows, maskedCols);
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

        Map<String, DataMasker.MaskStrategy> tableMasks = findTableMasks(masksByTableAndCol, table);
        String userWhere = SqlSafetyGuard.validateReadOnlyWhereClause(findTableWhere(opts.tableWhereClauses(), table));
        int limit = findTableLimit(opts.tableRowLimits(), table, opts.defaultMaxRowsPerTable()); // 0 = unlimited!
        boolean unlimited = (limit == 0);

        List<ForeignKeyDef> activeParentFks = List.of();
        if (opts.fkMode() == MaskingConfig.FkHandlingMode.FK_COHERENT) {
            activeParentFks = table.foreignKeys().stream()
                    .filter(fk -> !fk.targetTable().equals(table.id()))
                    .filter(fk -> copiedKeyValues.containsKey(fk.targetTable()))
                    .toList();
        }

        if (primarySink != null) primarySink.onTableStart(table, TableMode.GENERATE);
        String selectSql = buildSelectSql(dialect, table, cols, userWhere);
        Map<String, Set<Object>> thisTableKeys = copiedKeyValues.computeIfAbsent(table.id(), _ -> new ConcurrentHashMap<>());
        Set<String> trackedKeyCols = collectTrackedKeyColumns(table, scopedTables);
        List<GeneratedRow> fileBuffer = lockedFileSink != null ? new ArrayList<>(512) : null;

        long count = 0;
        try (Statement st = sourceConnection.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
            st.setQueryTimeout(300);
            try { st.setFetchSize(1000); } catch (SQLException ignored) {}
            if (!unlimited) {
                if (activeParentFks.isEmpty()) {
                    st.setMaxRows(limit);
                } else {
                    st.setMaxRows(Math.min(limit * 20, 500_000));
                }
            }
            try (ResultSet rs = st.executeQuery(selectSql)) {
                while (rs.next() && (unlimited || count < limit)) {
                    Map<String, Object> rawRow = new LinkedHashMap<>();
                    for (int i = 0; i < cols.size(); i++) {
                        ColumnDef col = cols.get(i);
                        rawRow.put(col.name(), readColumnValue(rs, i + 1, col));
                    }

                    if (!activeParentFks.isEmpty() && !satisfiesCopiedParents(rawRow, activeParentFks, copiedKeyValues)) {
                        continue;
                    }

                    Map<String, Object> maskedRow = new LinkedHashMap<>();
                    for (ColumnDef col : cols) {
                        Object orig = rawRow.get(col.name());
                        Object outVal = orig;
                        DataMasker.MaskStrategy strategy = findColMask(tableMasks, col.name());
                        if (strategy != null && orig != null) {
                            outVal = masker.maskValue(orig, col, strategy);
                            totalMasked.incrementAndGet();
                            maskedCols.add(table.id().qualifiedName() + "." + col.name() + " (" + strategy + ")");
                            if (isPiiLeak(orig, outVal, strategy)) {
                                piiLeaks.incrementAndGet();
                            }
                        }
                        maskedRow.put(col.name(), outVal);

                        String upperCol = col.name().toUpperCase(Locale.ROOT);
                        if (trackedKeyCols.contains(upperCol) && orig != null) {
                            thisTableKeys.computeIfAbsent(upperCol, _ -> ConcurrentHashMap.newKeySet()).add(normalizeKey(orig));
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
        List<String> sortedMaskedCols = maskedCols.stream().sorted().toList();
        return new CopyMaskSummary(totalRows, totalMasked, piiLeaks, durationMs, rps, parallelism,
                fkMode, rowsByTable, sortedMaskedCols, warnings);
    }

    /**
     * Dry-run masked preview: reads up to {@code sampleRows} per table from Source in read-only mode,
     * applies {@link DataMasker}, verifies zero PII leakage, and optionally checks Target DB readiness
     * without writing any rows.
     */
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
        enforceReadOnlyBestEffort(sourceConnection);
        DatabaseDialect srcDialect = DialectRegistry.get(sourceDialectType);
        DatabaseDialect tgtDialect = DialectRegistry.get(targetDialectType != null ? targetDialectType : sourceDialectType);
        List<TableDef> scopedTables = resolveTargetTables(plan, opts);
        int sampleLimit = Math.max(1, Math.min(sampleRows > 0 ? sampleRows : 5, 25));

        List<String> plannedFkStmts = opts.fkMode() == MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS
                ? TargetFkManager.buildDisableStatements(
                        targetDialectType != null ? targetDialectType : sourceDialectType, tgtDialect, scopedTables)
                : List.of();

        List<TablePreview> previews = new ArrayList<>();
        long totalLeaks = 0;

        for (TableDef table : scopedTables) {
            List<ColumnDef> cols = table.generatableColumns();
            if (cols.isEmpty()) continue;

            Map<String, DataMasker.MaskStrategy> tableMasks = findTableMasks(masksByTableAndCol, table);
            String userWhere = SqlSafetyGuard.validateReadOnlyWhereClause(findTableWhere(opts.tableWhereClauses(), table));
            String selectSql = buildSelectSql(srcDialect, table, cols, userWhere);

            List<String> colNames = cols.stream().map(ColumnDef::name).toList();
            List<String> maskedColNames = cols.stream()
                    .map(ColumnDef::name)
                    .filter(c -> findColMask(tableMasks, c) != null)
                    .toList();

            List<Map<String, Object>> maskedRows = new ArrayList<>();
            long tableLeaks = 0;

            try (Statement st = sourceConnection.createStatement()) {
                st.setQueryTimeout(30);
                st.setMaxRows(sampleLimit);
                try (ResultSet rs = st.executeQuery(selectSql)) {
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 0; i < cols.size(); i++) {
                            ColumnDef col = cols.get(i);
                            Object orig = readColumnValue(rs, i + 1, col);
                            DataMasker.MaskStrategy strategy = findColMask(tableMasks, col.name());
                            Object outVal = orig;
                            if (strategy != null && orig != null) {
                                outVal = masker.maskValue(orig, col, strategy);
                                if (isPiiLeak(orig, outVal, strategy)) {
                                    tableLeaks++;
                                    totalLeaks++;
                                }
                            }
                            row.put(col.name(), outVal != null ? outVal.toString() : null);
                        }
                        maskedRows.add(row);
                    }
                }
            }

            boolean targetExists = true;
            List<String> targetWarnings = new ArrayList<>();
            if (optionalTargetConnection != null) {
                targetExists = checkTargetTableCompatibility(optionalTargetConnection, table, cols, targetWarnings);
            }

            previews.add(new TablePreview(
                    table.id().qualifiedName(),
                    colNames,
                    maskedColNames,
                    maskedRows,
                    maskedRows.size(),
                    tableLeaks,
                    targetExists,
                    targetWarnings
            ));
        }

        return new DryRunPreview(
                opts.fkMode(),
                optionalTargetConnection != null,
                totalLeaks == 0,
                plannedFkStmts,
                previews
        );
    }

    private static boolean checkTargetTableCompatibility(
            Connection targetConn,
            TableDef table,
            List<ColumnDef> cols,
            List<String> warnings
    ) {
        try {
            DatabaseMetaData md = targetConn.getMetaData();
            String schema = table.id().schema();
            String name = table.id().name();
            Set<String> targetCols = new HashSet<>();
            try (ResultSet rs = md.getColumns(targetConn.getCatalog(), schema, name, "%")) {
                while (rs.next()) targetCols.add(rs.getString("COLUMN_NAME").toUpperCase(Locale.ROOT));
            }
            if (targetCols.isEmpty() && schema != null) {
                try (ResultSet rs = md.getColumns(null, schema.toUpperCase(Locale.ROOT), name.toUpperCase(Locale.ROOT), "%")) {
                    while (rs.next()) targetCols.add(rs.getString("COLUMN_NAME").toUpperCase(Locale.ROOT));
                }
            }
            if (targetCols.isEmpty()) {
                try (ResultSet rs = md.getColumns(null, schema != null ? schema.toLowerCase(Locale.ROOT) : null, name.toLowerCase(Locale.ROOT), "%")) {
                    while (rs.next()) targetCols.add(rs.getString("COLUMN_NAME").toUpperCase(Locale.ROOT));
                }
            }
            if (targetCols.isEmpty()) {
                warnings.add("Target table '" + table.id().sqlName() + "' was not found in the target database.");
                return false;
            }
            for (ColumnDef c : cols) {
                if (!targetCols.contains(c.name().toUpperCase(Locale.ROOT))) {
                    warnings.add("Column '" + c.name() + "' missing in target table '" + table.id().sqlName() + "'.");
                }
            }
            return true;
        } catch (SQLException e) {
            warnings.add("Could not inspect target metadata: " + e.getMessage());
            return true;
        }
    }

    private static String buildSelectSql(
            DatabaseDialect dialect,
            TableDef table,
            List<ColumnDef> cols,
            String sanitizedWhere
    ) {
        StringBuilder select = new StringBuilder("SELECT ");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) select.append(", ");
            select.append(dialect.quoteIdentifier(cols.get(i).name()));
        }
        select.append(" FROM ").append(dialect.formatTableName(table.id()));
        if (sanitizedWhere != null && !sanitizedWhere.isBlank()) {
            select.append(" WHERE ").append(sanitizedWhere);
        }
        return select.toString();
    }

    private static Set<String> collectTrackedKeyColumns(TableDef parent, List<TableDef> allScoped) {
        Set<String> cols = new HashSet<>();
        for (String pk : parent.primaryKeyColumns()) cols.add(pk.toUpperCase(Locale.ROOT));
        for (TableDef other : allScoped) {
            for (ForeignKeyDef fk : other.foreignKeys()) {
                if (fk.targetTable().equals(parent.id())) {
                    for (String tc : fk.targetColumns()) cols.add(tc.toUpperCase(Locale.ROOT));
                }
            }
        }
        return cols;
    }

    private static boolean satisfiesCopiedParents(
            Map<String, Object> rawRow,
            List<ForeignKeyDef> parentFks,
            Map<TableId, Map<String, Set<Object>>> copiedKeyValues
    ) {
        for (ForeignKeyDef fk : parentFks) {
            Map<String, Set<Object>> parentCols = copiedKeyValues.get(fk.targetTable());
            if (parentCols == null) continue;
            for (int i = 0; i < fk.sourceColumns().size() && i < fk.targetColumns().size(); i++) {
                String srcCol = fk.sourceColumns().get(i);
                String tgtCol = fk.targetColumns().get(i).toUpperCase(Locale.ROOT);
                Object val = findRowValueIgnoreCase(rawRow, srcCol);
                if (val == null) continue;
                Set<Object> allowed = parentCols.get(tgtCol);
                if (allowed == null || !allowed.contains(normalizeKey(val))) return false;
            }
        }
        return true;
    }

    private static Object findRowValueIgnoreCase(Map<String, Object> row, String col) {
        Object direct = row.get(col);
        if (direct != null || row.containsKey(col)) return direct;
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey().equalsIgnoreCase(col)) return e.getValue();
        }
        return null;
    }

    private static Object normalizeKey(Object v) {
        if (v instanceof Number n) return n.longValue();
        return v.toString().trim();
    }

    private static boolean isPiiLeak(Object orig, Object masked, DataMasker.MaskStrategy strategy) {
        if (orig == null || masked == null) return false;
        if (strategy == DataMasker.MaskStrategy.NULLIFY) return false;
        String o = orig.toString().trim();
        if (o.length() < 3) return false;
        return o.equalsIgnoreCase(masked.toString().trim());
    }

    private static void enforceReadOnlyBestEffort(Connection conn) {
        try { conn.setReadOnly(true); } catch (SQLException ignored) {}
    }

    private static boolean matchesAny(TableDef table, List<String> names) {
        for (String n : names) {
            if (n == null) continue;
            String trimmed = n.trim();
            if (trimmed.equalsIgnoreCase(table.id().qualifiedName())
                    || trimmed.equalsIgnoreCase(table.id().sqlName())
                    || trimmed.equalsIgnoreCase(table.id().name())) {
                return true;
            }
        }
        return false;
    }

    private static String findTableWhere(Map<String, String> map, TableDef table) {
        if (map == null || map.isEmpty()) return null;
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(table.id().qualifiedName())
                    || e.getKey().equalsIgnoreCase(table.id().sqlName())
                    || e.getKey().equalsIgnoreCase(table.id().name())) {
                return e.getValue();
            }
        }
        return null;
    }

    private static int findTableLimit(Map<String, Integer> map, TableDef table, int fallback) {
        if (map == null || map.isEmpty()) return Math.max(0, fallback);
        for (Map.Entry<String, Integer> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(table.id().qualifiedName())
                    || e.getKey().equalsIgnoreCase(table.id().sqlName())
                    || e.getKey().equalsIgnoreCase(table.id().name())) {
                return e.getValue() != null ? Math.max(0, e.getValue()) : Math.max(0, fallback);
            }
        }
        return Math.max(0, fallback);
    }

    private static Map<String, DataMasker.MaskStrategy> findTableMasks(
            Map<String, Map<String, DataMasker.MaskStrategy>> map,
            TableDef table
    ) {
        if (map == null || map.isEmpty()) return Map.of();
        for (Map.Entry<String, Map<String, DataMasker.MaskStrategy>> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(table.id().qualifiedName())
                    || e.getKey().equalsIgnoreCase(table.id().sqlName())
                    || e.getKey().equalsIgnoreCase(table.id().name())) {
                return e.getValue() == null ? Map.of() : e.getValue();
            }
        }
        return Map.of();
    }

    private static DataMasker.MaskStrategy findColMask(Map<String, DataMasker.MaskStrategy> map, String colName) {
        if (map == null || map.isEmpty()) return null;
        for (Map.Entry<String, DataMasker.MaskStrategy> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(colName)) return e.getValue();
        }
        return null;
    }

    private static Object readColumnValue(ResultSet rs, int index, ColumnDef col) throws SQLException {
        Object val = rs.getObject(index);
        if (val == null) return null;
        return switch (col.logicalType()) {
            case DATE -> {
                java.sql.Date d = rs.getDate(index);
                yield d != null ? d.toLocalDate() : LocalDate.parse(val.toString().substring(0, 10));
            }
            case TIME -> {
                Time t = rs.getTime(index);
                yield t != null ? t.toLocalTime() : LocalTime.parse(val.toString());
            }
            case TIMESTAMP -> {
                Timestamp ts = rs.getTimestamp(index);
                yield ts != null ? ts.toLocalDateTime() : LocalDateTime.parse(val.toString().replace(' ', 'T'));
            }
            case BOOLEAN -> rs.getBoolean(index);
            case CLOB -> val instanceof Clob clob ? clob.getSubString(1, (int) Math.min(clob.length(), 32_768)) : val.toString();
            case BINARY -> rs.getBytes(index);
            default -> val;
        };
    }
}
