package dev.sdg.exporters;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.RunCancelledException;
import dev.sdg.core.planner.CompositeKey;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.SubsetGraphPlanner;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.*;
import dev.sdg.core.security.SqlSafetyGuard;
import dev.sdg.exporters.JdbcCopyAndMaskRunner.CopyMaskOptions;
import dev.sdg.exporters.JdbcCopyAndMaskRunner.CopyMaskSummary;
import dev.sdg.exporters.copymask.CopyMaskCheckpointStore;
import dev.sdg.exporters.copymask.CopyMaskPreflightPlanner;
import dev.sdg.exporters.copymask.WatermarkDeltaPlanner;
import dev.sdg.exporters.subset.SpillableKeySet;
import dev.sdg.exporters.subset.SubsetSqlSupport;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/**
 * Per-table copy/mask execution, resume cursor tracking, and plan resolution helpers extracted
 * from {@link JdbcCopyAndMaskRunner}.
 */
final class CopyMaskTableCopier {

    private CopyMaskTableCopier() {}

    static List<TableDef> resolveTargetTables(GenerationPlan plan, CopyMaskOptions opts) {
        String dsFilter = (opts.sourceDataSourceId() != null && !opts.sourceDataSourceId().isBlank())
                ? opts.sourceDataSourceId().trim() : null;
        List<TableDef> candidates = new ArrayList<>();
        Map<TableId, TableDef> byId = new LinkedHashMap<>();
        for (TablePlan tp : plan.insertOrder()) {
            if (tp.mode() == TableMode.SKIP) continue;
            TableDef t = tp.table();
            if (dsFilter != null && t.id().dataSource() != null && !t.id().dataSource().equalsIgnoreCase(dsFilter)) continue;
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
        if (opts.includedTables().isEmpty()) return candidates;

        Set<TableId> selected = new LinkedHashSet<>();
        for (TableDef t : candidates) {
            if (CopyMaskSqlSupport.matchesAny(t, opts.includedTables())) selected.add(t.id());
        }
        if (opts.fkMode() == MaskingConfig.FkHandlingMode.FK_COHERENT) {
            Deque<TableId> queue = new ArrayDeque<>(selected);
            while (!queue.isEmpty()) {
                TableDef def = byId.get(queue.poll());
                if (def == null) continue;
                for (ForeignKeyDef fk : def.foreignKeys()) {
                    TableId parentId = fk.targetTable();
                    if (byId.containsKey(parentId) && selected.add(parentId)) queue.add(parentId);
                }
            }
        }
        List<TableDef> ordered = new ArrayList<>();
        for (TableDef t : candidates) {
            if (selected.contains(t.id())) ordered.add(t);
        }
        return ordered;
    }

    static List<List<TableDef>> computeParallelWaves(List<TableDef> scopedTables, MaskingConfig.FkHandlingMode fkMode) {
        if (scopedTables.isEmpty()) return List.of();
        if (fkMode != MaskingConfig.FkHandlingMode.FK_COHERENT) return List.of(List.copyOf(scopedTables));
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
        for (TableDef t : scopedTables) waves.get(depthMap.getOrDefault(t.id(), 0)).add(t);
        return waves.stream().filter(w -> !w.isEmpty()).map(List::copyOf).toList();
    }

    static long migrateSingleTable(
            Connection sourceConnection, DatabaseDialect dialect, TableDef table, List<TableDef> scopedTables,
            CopyMaskOptions opts, Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker, RelationalSubsetResolver.ResolvedSubset resolvedSubset, boolean trackParents,
            Map<TableId, Map<String, SpillableKeySet>> copiedKeyValues, RowSink sink,
            AtomicLong totalRows, AtomicLong totalMasked, AtomicLong piiLeaks, Set<String> maskedCols,
            BiConsumer<String, Long> progressCallback, BooleanSupplier isCancelled
    ) throws SQLException {
        if (isCancelled.getAsBoolean()) throw new RunCancelledException();
        List<ColumnDef> cols = table.generatableColumns();
        if (cols.isEmpty()) return 0;

        CopyMaskCheckpointStore cpStore = opts.checkpointStore();
        String activeRunId = opts.runId() != null && !opts.runId().isBlank() ? opts.runId()
                : (opts.resumeRunId() != null ? opts.resumeRunId() : "cm-run");
        String schemaFp = cpStore != null ? CopyMaskCheckpointStore.computeSchemaFingerprint(table) : null;
        var resumePlan = CopyMaskPreflightPlanner.planResumeForTable(
                cpStore, opts.resumeRunId(), table, opts.resumeRecreateNoPk());
        if (resumePlan.action() == CopyMaskPreflightPlanner.ResumeAction.SKIP_COMPLETED) {
            totalRows.addAndGet(resumePlan.priorRowsCopied());
            return resumePlan.priorRowsCopied();
        }
        if (progressCallback != null) progressCallback.accept(table.id().qualifiedName(), totalRows.get());

        Map<String, DataMasker.MaskStrategy> tableMasks = CopyMaskSqlSupport.findTableMasks(masksByTableAndCol, table);
        Map<String, FpeColumnConfig> tableFpe = CopyMaskSqlSupport.findTableFpeOptions(opts.fpeOptions(), table);
        String userWhere = SqlSafetyGuard.validateReadOnlyWhereClause(
                CopyMaskSqlSupport.findTableWhere(opts.tableWhereClauses(), table));
        boolean isSubsetFullCopy = resolvedSubset != null && resolvedSubset.fullCopyTables().contains(table.id());
        Set<CompositeKey> subsetKeys = (resolvedSubset != null && !isSubsetFullCopy)
                ? resolvedSubset.selectedKeys().get(table.id()) : null;
        int limit = isSubsetFullCopy ? 0 : CopyMaskSqlSupport.findTableLimit(opts.tableRowLimits(), table, opts.defaultMaxRowsPerTable());
        boolean unlimited = (limit == 0);

        List<ForeignKeyDef> activeParentFks = (opts.fkMode() == MaskingConfig.FkHandlingMode.FK_COHERENT && subsetKeys == null)
                ? table.foreignKeys().stream().filter(fk -> !fk.targetTable().equals(table.id()) && copiedKeyValues.containsKey(fk.targetTable())).toList()
                : List.of();
        Map<String, SpillableKeySet> thisTableKeys = trackParents ? createTrackedKeySets(table, scopedTables, opts) : null;
        if (thisTableKeys != null) copiedKeyValues.put(table.id(), thisTableKeys);
        Set<String> trackedKeyCols = thisTableKeys != null ? thisTableKeys.keySet() : Set.of();

        WatermarkDeltaPlanner.WatermarkSpec wmSpec = CopyMaskSqlSupport.findTableWatermark(
                opts.tableWatermarks(), table, opts.incrementalColumn(), opts.incrementalSince(), opts.incrementalUntil());
        List<ColumnDef> pkDefs = table.primaryKeyColumns().isEmpty() ? List.of()
                : SubsetSqlSupport.resolveColumnDefs(table, table.primaryKeyColumns());
        Optional<WatermarkDeltaPlanner.PlannedDeltaPredicate> deltaOpt = wmSpec != null
                ? WatermarkDeltaPlanner.plan(dialect, table, wmSpec, cpStore, pkDefs, List.of())
                : Optional.empty();
        boolean useUpsert = resumePlan.action() == CopyMaskPreflightPlanner.ResumeAction.RESUME_CURSOR || deltaOpt.isPresent();
        List<Map.Entry<JdbcBatchExporter, Boolean>> prevUpserts = setUpsertOnBatchExporters(sink, useUpsert);

        if (sink != null) sink.onTableStart(table, TableMode.GENERATE);
        long count = resumePlan.priorRowsCopied();
        String lastPkCursorJson = null;
        String lastWatermarkVal = resumePlan.priorWatermark();
        try {
            if (subsetKeys != null) {
                if (!subsetKeys.isEmpty()) {
                    count = copySubsetTable(sourceConnection, dialect, table, cols, pkDefs, subsetKeys,
                            tableMasks, tableFpe, masker, trackedKeyCols, thisTableKeys, sink,
                            totalRows, totalMasked, piiLeaks, maskedCols, progressCallback, isCancelled);
                }
            } else {
                boolean orderByPk = (cpStore != null || resumePlan.action() == CopyMaskPreflightPlanner.ResumeAction.RESUME_CURSOR)
                        && !pkDefs.isEmpty();
                int maxRows = unlimited ? 0 : (activeParentFks.isEmpty() ? limit : Math.min(limit * 20, 500_000));
                long tableCopiedThisPass = 0L;
                try (PreparedStatement ps = CopyMaskSqlSupport.prepareSelectStatement(
                        sourceConnection, dialect, table, cols, userWhere, deltaOpt, pkDefs,
                        resumePlan.pkCursor(), orderByPk, opts.queryTimeoutSeconds(), maxRows);
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next() && (unlimited || tableCopiedThisPass < limit)) {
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
                                trackedKeyCols, thisTableKeys, sink, count, totalRows, totalMasked, piiLeaks, maskedCols, progressCallback);
                        count++;
                        tableCopiedThisPass++;
                        if (!pkDefs.isEmpty()) {
                            List<Object> pkVals = new ArrayList<>(pkDefs.size());
                            for (ColumnDef pk : pkDefs) pkVals.add(rawRow.get(pk.name()));
                            lastPkCursorJson = CopyMaskPreflightPlanner.encodePkCursorJson(pkVals);
                        }
                        if (wmSpec != null) {
                            Object wmObj = rawRow.get(wmSpec.column());
                            if (wmObj != null) lastWatermarkVal = WatermarkDeltaPlanner.formatWatermarkValue(wmObj);
                        }
                        if (cpStore != null && tableCopiedThisPass % opts.checkpointIntervalRows() == 0) {
                            cpStore.save(new CopyMaskCheckpointStore.TableCheckpoint(
                                    activeRunId, table.id().qualifiedName(), CopyMaskCheckpointStore.TableStatus.IN_PROGRESS,
                                    lastPkCursorJson, lastWatermarkVal, count, schemaFp, Instant.now()));
                        }
                    }
                }
            }
            if (sink != null) sink.onTableEnd(table, count);
            if (cpStore != null) {
                cpStore.save(new CopyMaskCheckpointStore.TableCheckpoint(
                        activeRunId, table.id().qualifiedName(), CopyMaskCheckpointStore.TableStatus.COMPLETED,
                        lastPkCursorJson, lastWatermarkVal, count, schemaFp, Instant.now()));
            }
            return count;
        } finally {
            for (var entry : prevUpserts) entry.getKey().setUpsertMode(entry.getValue());
        }
    }

    private static long copySubsetTable(
            Connection sourceConnection, DatabaseDialect dialect, TableDef table, List<ColumnDef> cols,
            List<ColumnDef> pkDefs, Set<CompositeKey> subsetKeys,
            Map<String, DataMasker.MaskStrategy> tableMasks, Map<String, FpeColumnConfig> tableFpe, DataMasker masker,
            Set<String> trackedKeyCols, Map<String, SpillableKeySet> thisTableKeys, RowSink sink,
            AtomicLong totalRows, AtomicLong totalMasked, AtomicLong piiLeaks, Set<String> maskedCols,
            BiConsumer<String, Long> progressCallback, BooleanSupplier isCancelled
    ) throws SQLException {
        String selectPrefix = CopyMaskSqlSupport.buildSelectSql(dialect, table, cols, null);
        boolean hasSelfRef = table.foreignKeys().stream().anyMatch(ForeignKeyDef::isSelfReference);
        Map<CompositeKey, Map<String, Object>> orderedBuf = hasSelfRef ? new HashMap<>(subsetKeys.size()) : null;
        long[] countRef = {0L};
        RelationalSubsetResolver.forEachKeyBatch(sourceConnection, dialect, table, pkDefs, subsetKeys, selectPrefix, null, rs -> {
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
                        trackedKeyCols, thisTableKeys, sink, countRef[0], totalRows, totalMasked, piiLeaks, maskedCols, progressCallback);
                countRef[0]++;
            }
        });
        if (orderedBuf != null) {
            for (CompositeKey key : subsetKeys) {
                Map<String, Object> rawRow = orderedBuf.get(key);
                if (rawRow == null) continue;
                emitMaskedRow(table, cols, rawRow, tableMasks, tableFpe, masker,
                        trackedKeyCols, thisTableKeys, sink, countRef[0], totalRows, totalMasked, piiLeaks, maskedCols, progressCallback);
                countRef[0]++;
            }
        }
        return countRef[0];
    }

    private static Map<String, SpillableKeySet> createTrackedKeySets(
            TableDef table, List<TableDef> scopedTables, CopyMaskOptions opts
    ) {
        Set<String> cols = CopyMaskSqlSupport.collectTrackedKeyColumns(table, scopedTables);
        int spill = opts.hasActiveSubset() ? opts.subsetConfig().effectiveSpillThresholdKeys()
                : SpillableKeySet.DEFAULT_SPILL_THRESHOLD;
        Map<String, SpillableKeySet> map = new ConcurrentHashMap<>();
        for (String upper : cols) {
            List<ColumnDef> colDef = table.findColumn(upper).map(List::of).orElse(List.of());
            map.put(upper, new SpillableKeySet(colDef, spill, false));
        }
        return map;
    }

    private static void emitMaskedRow(
            TableDef table, List<ColumnDef> cols, Map<String, Object> rawRow,
            Map<String, DataMasker.MaskStrategy> tableMasks, Map<String, FpeColumnConfig> tableFpe, DataMasker masker,
            Set<String> trackedKeyCols, Map<String, SpillableKeySet> thisTableKeys, RowSink sink,
            long rowIndex, AtomicLong totalRows, AtomicLong totalMasked, AtomicLong piiLeaks,
            Set<String> maskedCols, BiConsumer<String, Long> progressCallback
    ) {
        Map<String, Object> maskedRow = new LinkedHashMap<>();
        for (ColumnDef col : cols) {
            Object orig = rawRow.get(col.name());
            Object outVal = orig;
            DataMasker.MaskStrategy strategy = CopyMaskSqlSupport.findColMask(tableMasks, col.name());
            if (strategy != null && orig != null) {
                FpeColumnConfig fpeCfg = DataMasker.isFpe(strategy) ? CopyMaskSqlSupport.findColFpe(tableFpe, col.name()) : null;
                outVal = masker.maskValue(orig, col, strategy, fpeCfg);
                totalMasked.incrementAndGet();
                maskedCols.add(table.id().qualifiedName() + "." + col.name() + " (" + strategy + ")");
                if (CopyMaskSqlSupport.isPiiLeak(orig, outVal, strategy)) piiLeaks.incrementAndGet();
            }
            maskedRow.put(col.name(), outVal);
            String upperCol = col.name().toUpperCase(Locale.ROOT);
            if (thisTableKeys != null && trackedKeyCols.contains(upperCol) && orig != null) {
                SpillableKeySet ks = thisTableKeys.get(upperCol);
                if (ks != null) ks.add(CompositeKey.ofSingle(orig));
            }
        }
        if (sink != null) sink.onRow(new GeneratedRow(table.id(), rowIndex, maskedRow, "COPY_MASK"));
        long globalCount = totalRows.incrementAndGet();
        if (progressCallback != null && globalCount % 250 == 0) {
            progressCallback.accept(table.id().qualifiedName(), globalCount);
        }
    }

    private static List<Map.Entry<JdbcBatchExporter, Boolean>> setUpsertOnBatchExporters(RowSink sink, boolean upsert) {
        if (sink == null) return List.of();
        List<Map.Entry<JdbcBatchExporter, Boolean>> prev = new ArrayList<>();
        collectAndSetUpsert(sink, upsert, prev);
        return prev;
    }

    private static void collectAndSetUpsert(
            RowSink sink, boolean upsert, List<Map.Entry<JdbcBatchExporter, Boolean>> prev
    ) {
        if (sink instanceof JdbcBatchExporter jbe) {
            prev.add(Map.entry(jbe, jbe.isUpsertMode()));
            jbe.setUpsertMode(upsert);
        } else if (sink instanceof CompositeRowSink crs) {
            for (RowSink delegate : crs.delegates()) collectAndSetUpsert(delegate, upsert, prev);
        }
    }

    static CopyMaskSummary buildSummary(
            long startNanos, int parallelism, MaskingConfig.FkHandlingMode fkMode,
            long totalRows, long totalMasked, long piiLeaks, Map<String, Long> rowsByTable,
            Set<String> maskedCols, List<String> extraWarnings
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
