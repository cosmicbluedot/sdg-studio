package dev.sdg.exporters.subset;

import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.planner.CompositeKey;
import dev.sdg.core.planner.SubsetGraphPlanner;
import dev.sdg.core.planner.SubsetGraphPlanner.PlannedTable;
import dev.sdg.core.planner.SubsetGraphPlanner.StaticSubsetPlan;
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

/**
 * Mode B ({@code OUT_OF_CORE}) subset resolver using keyset cursor pagination
 * ({@code WHERE pk > ? ORDER BY pk}) backed by {@link Roaring64Bitmap} and disk-spillable
 * {@link SpillableKeySet}s. Safe for read-only standby replicas and restricted DB permissions.
 */
public final class OutOfCoreSubsetExecutor {

    private static final int MAX_FIXPOINT_ITERATIONS = 30;

    public TempTableSubsetExecutor.TempExecutionResult execute(
            Connection connection,
            DatabaseDialect dialect,
            StaticSubsetPlan staticPlan,
            Map<TableId, TableDef> byId,
            TableDef anchor,
            Set<TableId> excluded,
            Set<TableId> fullCopy,
            Map<TableId, List<ForeignKeyDef>> incoming,
            SubsetConfig subset,
            long seed,
            List<String> warnings
    ) throws SQLException {
        int maxPerTable = subset.effectiveMaxRowsPerTable();
        int spillThreshold = subset.effectiveSpillThresholdKeys();
        Set<String> truncated = new LinkedHashSet<>();
        Set<TableId> noPkTables = new LinkedHashSet<>();
        boolean zeroOrphan = subset.isIncludeUpward()
                && warnings.stream().noneMatch(w -> w.contains("referencing excluded table"));

        Map<TableId, Set<CompositeKey>> selectedKeys = new LinkedHashMap<>();
        for (PlannedTable pt : staticPlan.tables()) {
            TableDef t = SubsetGraphPlanner.findTable(byId.values(), pt.table());
            if (t != null && !fullCopy.contains(t.id())) {
                if (t.primaryKeyColumns().isEmpty()) {
                    noPkTables.add(t.id());
                } else {
                    List<ColumnDef> pkDefs = SubsetSqlSupport.resolveColumnDefs(t, t.primaryKeyColumns());
                    selectedKeys.put(t.id(), new SpillableKeySet(pkDefs, spillThreshold, false));
                }
            }
        }

        Set<CompositeKey> anchorSelected = selectedKeys.computeIfAbsent(anchor.id(),
                _ -> new SpillableKeySet(SubsetSqlSupport.resolveColumnDefs(anchor, anchor.primaryKeyColumns()),
                        spillThreshold, false));
        try (SpillableKeySet anchorKeys = sampleAnchorKeys(
                connection, dialect, anchor, subset, seed, spillThreshold, warnings, truncated)) {
            anchorSelected.addAll(anchorKeys);
        }

        if (subset.isIncludeDownward() && !anchorSelected.isEmpty()) {
            runDownward(connection, dialect, byId, anchor, anchorSelected, excluded, fullCopy,
                    incoming, subset, selectedKeys, noPkTables, maxPerTable, spillThreshold, truncated);
        }
        if (subset.isIncludeUpward() || subset.isIncludeSelfRefAncestors()) {
            zeroOrphan = runUpward(connection, dialect, byId, excluded, fullCopy, subset,
                    selectedKeys, maxPerTable, spillThreshold, truncated, warnings, zeroOrphan);
        }
        return new TempTableSubsetExecutor.TempExecutionResult(selectedKeys, noPkTables, truncated, zeroOrphan);
    }

    private void runDownward(
            Connection connection, DatabaseDialect dialect, Map<TableId, TableDef> byId,
            TableDef anchor, Set<CompositeKey> anchorKeys, Set<TableId> excluded, Set<TableId> fullCopy,
            Map<TableId, List<ForeignKeyDef>> incoming, SubsetConfig subset,
            Map<TableId, Set<CompositeKey>> selectedKeys, Set<TableId> noPkTables,
            int maxPerTable, int spillThreshold, Set<String> truncated
    ) throws SQLException {
        record DownItem(TableId tableId, int depth, Set<CompositeKey> keys) {}
        Deque<DownItem> queue = new ArrayDeque<>();
        queue.add(new DownItem(anchor.id(), 0, anchorKeys));
        Integer maxDepth = subset.getMaxDownwardDepth();
        Integer maxChildren = subset.getMaxChildrenPerParent();
        Map<String, Map<CompositeKey, Integer>> childCountPerFkParent = maxChildren != null ? new HashMap<>() : null;

        while (!queue.isEmpty()) {
            DownItem item = queue.poll();
            if (maxDepth != null && item.depth() >= maxDepth) continue;
            TableDef parent = byId.get(item.tableId());
            if (parent == null || item.keys().isEmpty()) continue;
            for (ForeignKeyDef fk : incoming.getOrDefault(parent.id(), List.of())) {
                TableDef child = byId.get(fk.sourceTable());
                if (child == null || excluded.contains(child.id()) || fullCopy.contains(child.id())) continue;
                if (child.id().equals(anchor.id())) continue;
                if (child.primaryKeyColumns().isEmpty()) {
                    noPkTables.add(child.id());
                    continue;
                }
                List<ColumnDef> fkTargetCols = SubsetSqlSupport.resolveColumnDefs(parent, fk.targetColumns());
                try (SpillableKeySet parentLookupVals = projectTargetKeys(
                        connection, dialect, parent, fk.targetColumns(), fkTargetCols, item.keys(), spillThreshold)) {
                    if (parentLookupVals.isEmpty()) continue;
                    List<ColumnDef> childPkCols = SubsetSqlSupport.resolveColumnDefs(child, child.primaryKeyColumns());
                    Set<CompositeKey> existing = selectedKeys.computeIfAbsent(child.id(),
                            _ -> new SpillableKeySet(childPkCols, spillThreshold, false));
                    SpillableKeySet newlyAdded = new SpillableKeySet(childPkCols, spillThreshold, false);
                    Map<CompositeKey, Integer> perParent = childCountPerFkParent != null
                            ? childCountPerFkParent.computeIfAbsent(fk.sourceTable() + "::" + fk.name(), _ -> new HashMap<>())
                            : null;
                    fetchChildKeys(connection, dialect, child, fk.sourceColumns(), parentLookupVals,
                            existing, newlyAdded, perParent, maxChildren, maxPerTable, truncated);
                    if (!newlyAdded.isEmpty() && (maxDepth == null || item.depth() + 1 < maxDepth)) {
                        queue.add(new DownItem(child.id(), item.depth() + 1, newlyAdded));
                    } else {
                        newlyAdded.close();
                    }
                }
            }
            if (item.depth() > 0 && item.keys() instanceof AutoCloseable ac) {
                try { ac.close(); } catch (Exception ignored) {}
            }
        }
    }

    private boolean runUpward(
            Connection connection, DatabaseDialect dialect, Map<TableId, TableDef> byId,
            Set<TableId> excluded, Set<TableId> fullCopy, SubsetConfig subset,
            Map<TableId, Set<CompositeKey>> selectedKeys, int maxPerTable, int spillThreshold,
            Set<String> truncated, List<String> warnings, boolean zeroOrphan
    ) throws SQLException {
        Map<TableId, SpillableKeySet> dirty = new LinkedHashMap<>();
        for (Map.Entry<TableId, Set<CompositeKey>> e : selectedKeys.entrySet()) {
            if (!e.getValue().isEmpty()) {
                TableDef t = byId.get(e.getKey());
                SpillableKeySet copy = new SpillableKeySet(
                        t != null ? SubsetSqlSupport.resolveColumnDefs(t, t.primaryKeyColumns()) : List.of(),
                        spillThreshold, false);
                copy.addAll(e.getValue());
                dirty.put(e.getKey(), copy);
            }
        }
        if (subset.isIncludeUpward()) {
            for (TableId fcId : fullCopy) {
                TableDef fc = byId.get(fcId);
                if (fc == null) continue;
                for (ForeignKeyDef fk : fc.foreignKeys()) {
                    if (fk.isSelfReference()) continue;
                    TableDef parent = byId.get(fk.targetTable());
                    if (parent == null || fullCopy.contains(parent.id()) || excluded.contains(parent.id())) continue;
                    if (parent.primaryKeyColumns().isEmpty()) continue;
                    try (SpillableKeySet refs = fetchAllDistinctFkValues(
                            connection, dialect, fc, fk.sourceColumns(), spillThreshold)) {
                        if (!refs.isEmpty() && addResolvedParents(connection, dialect, parent, fk.targetColumns(),
                                refs, selectedKeys, dirty, maxPerTable, spillThreshold, truncated)) {
                            zeroOrphan = false;
                        }
                    }
                }
            }
        }
        int iter = 0;
        while (!dirty.isEmpty() && iter < MAX_FIXPOINT_ITERATIONS) {
            iter++;
            Map<TableId, SpillableKeySet> wave = dirty;
            dirty = new LinkedHashMap<>();
            try {
                for (Map.Entry<TableId, SpillableKeySet> entry : wave.entrySet()) {
                    TableDef child = byId.get(entry.getKey());
                    SpillableKeySet childPks = entry.getValue();
                    if (child == null || childPks.isEmpty() || child.primaryKeyColumns().isEmpty()) continue;
                    for (ForeignKeyDef fk : child.foreignKeys()) {
                        boolean selfRef = fk.isSelfReference();
                        if (selfRef && !subset.isIncludeSelfRefAncestors()) continue;
                        if (!selfRef && !subset.isIncludeUpward()) continue;
                        TableDef parent = byId.get(fk.targetTable());
                        if (parent == null || fullCopy.contains(parent.id()) || excluded.contains(parent.id())) continue;
                        if (parent.primaryKeyColumns().isEmpty()) continue;
                        try (SpillableKeySet refs = fetchDistinctFkValuesForPks(
                                connection, dialect, child, fk.sourceColumns(), childPks, spillThreshold)) {
                            if (!refs.isEmpty() && addResolvedParents(connection, dialect, parent, fk.targetColumns(),
                                    refs, selectedKeys, dirty, maxPerTable, spillThreshold, truncated)) {
                                zeroOrphan = false;
                            }
                        }
                    }
                }
            } finally {
                for (SpillableKeySet ks : wave.values()) ks.close();
            }
        }
        if (!dirty.isEmpty()) {
            zeroOrphan = false;
            for (SpillableKeySet ks : dirty.values()) ks.close();
            warnings.add("Upward FK/cycle fixpoint reached max iterations (" + MAX_FIXPOINT_ITERATIONS
                    + "); some deep cyclic parent references may be incomplete.");
        }
        return zeroOrphan;
    }

    private SpillableKeySet sampleAnchorKeys(
            Connection conn, DatabaseDialect dialect, TableDef anchor, SubsetConfig subset,
            long seed, int spillThreshold, List<String> warnings, Set<String> truncated
    ) throws SQLException {
        String where = SqlSafetyGuard.validateReadOnlyWhereClause(subset.getWhereClause());
        String fq = dialect.formatTableName(anchor.id());
        long totalMatching = (where == null && subset.isUseCatalogRowEstimates()
                && subset.getMode() != SubsetConfig.SampleMode.WHERE_ONLY)
                ? SubsetSqlSupport.estimateTableRows(conn, dialect, anchor, true)
                : SubsetSqlSupport.queryExactCount(conn, "SELECT COUNT(*) FROM " + fq + (where != null ? " WHERE " + where : ""));
        if (totalMatching == 0L && where == null && subset.isUseCatalogRowEstimates()) {
            totalMatching = SubsetSqlSupport.queryExactCount(conn, "SELECT COUNT(*) FROM " + fq);
        }
        List<ColumnDef> pkDefs = SubsetSqlSupport.resolveColumnDefs(anchor, anchor.primaryKeyColumns());
        SpillableKeySet out = new SpillableKeySet(pkDefs, spillThreshold, false);
        if (totalMatching <= 0L) {
            warnings.add("Anchor table " + anchor.id().qualifiedName() + " matched 0 rows"
                    + (where != null ? " for WHERE " + where : "") + ".");
            return out;
        }
        int cap = subset.effectiveMaxAnchorRows();
        long desired = switch (subset.getMode()) {
            case PERCENT -> Math.max(1L, (long) Math.ceil(totalMatching * subset.effectivePercent() / 100.0));
            case ROW_COUNT -> Math.min(totalMatching, subset.effectiveRowCount());
            case WHERE_ONLY -> totalMatching;
        };
        if (cap > 0 && desired > cap) {
            desired = cap;
            truncated.add(anchor.id().qualifiedName());
        }
        boolean takeAll = desired >= totalMatching;
        if (takeAll || desired > spillThreshold) {
            long[] added = {0L};
            long limit = desired;
            SubsetSqlSupport.streamTableKeyset(conn, dialect, anchor, pkDefs, pkDefs, where,
                    SubsetSqlSupport.KEYSET_PAGE_SIZE, 300, rs -> {
                        if (!takeAll && added[0] >= limit) return;
                        CompositeKey key = SubsetSqlSupport.readKey(rs, 1, pkDefs);
                        if (!key.hasAnyNull() && out.add(key)) added[0]++;
                    });
            return out;
        }
        int target = (int) desired;
        SplittableRandom rng = new SplittableRandom(seed ^ (anchor.id().qualifiedName().hashCode() * 0x9E3779B97F4A7C15L));
        List<CompositeKey> reservoir = new ArrayList<>(Math.min(target, 16_384));
        long[] seen = {0L};
        SubsetSqlSupport.streamTableKeyset(conn, dialect, anchor, pkDefs, pkDefs, where,
                SubsetSqlSupport.KEYSET_PAGE_SIZE, 300, rs -> {
                    CompositeKey key = SubsetSqlSupport.readKey(rs, 1, pkDefs);
                    if (key.hasAnyNull()) return;
                    seen[0]++;
                    if (reservoir.size() < target) reservoir.add(key);
                    else {
                        long pick = rng.nextLong(seen[0]);
                        if (pick < target) reservoir.set((int) pick, key);
                    }
                });
        out.addAll(reservoir);
        return out;
    }

    private SpillableKeySet projectTargetKeys(
            Connection conn, DatabaseDialect dialect, TableDef parent, List<String> targetCols,
            List<ColumnDef> tgtDefs, Set<CompositeKey> parentPks, int spillThreshold
    ) throws SQLException {
        SpillableKeySet out = new SpillableKeySet(tgtDefs, spillThreshold, false);
        int[] perm = SubsetSqlSupport.pkPermutation(parent.primaryKeyColumns(), targetCols);
        if (perm != null) {
            if (SubsetSqlSupport.isIdentity(perm)) {
                out.addAll(parentPks);
                return out;
            }
            for (CompositeKey pk : parentPks) {
                List<Object> vals = new ArrayList<>(perm.length);
                for (int idx : perm) vals.add(pk.rawValues().get(idx));
                out.add(CompositeKey.of(vals));
            }
            return out;
        }
        List<ColumnDef> pkDefs = SubsetSqlSupport.resolveColumnDefs(parent, parent.primaryKeyColumns());
        SubsetSqlSupport.forEachKeyBatch(conn, dialect, parent, pkDefs, parentPks,
                "SELECT DISTINCT " + SubsetSqlSupport.quoteColumns(dialect, targetCols) + " FROM " + dialect.formatTableName(parent.id()),
                null, rs -> {
                    CompositeKey k = SubsetSqlSupport.readKey(rs, 1, tgtDefs);
                    if (!k.hasAnyNull()) out.add(k);
                });
        return out;
    }

    private void fetchChildKeys(
            Connection conn, DatabaseDialect dialect, TableDef child, List<String> fkCols,
            Set<CompositeKey> parentLookupVals, Set<CompositeKey> existing, Set<CompositeKey> newlyAdded,
            Map<CompositeKey, Integer> perParent, Integer maxChildrenPerParent, int maxPerTable, Set<String> truncated
    ) throws SQLException {
        List<ColumnDef> pkDefs = SubsetSqlSupport.resolveColumnDefs(child, child.primaryKeyColumns());
        List<ColumnDef> fkDefs = SubsetSqlSupport.resolveColumnDefs(child, fkCols);
        int pkCount = pkDefs.size();
        String pkSql = SubsetSqlSupport.quoteColumns(dialect, child.primaryKeyColumns());
        String fkSql = SubsetSqlSupport.quoteColumns(dialect, fkCols);
        String prefix = "SELECT " + pkSql + ", " + fkSql + " FROM " + dialect.formatTableName(child.id());
        SubsetSqlSupport.forEachKeyBatch(conn, dialect, child, fkDefs, parentLookupVals, prefix, " ORDER BY " + pkSql, rs -> {
            if (maxPerTable > 0 && existing.size() >= maxPerTable) {
                truncated.add(child.id().qualifiedName());
                return;
            }
            CompositeKey childPk = SubsetSqlSupport.readKey(rs, 1, pkDefs);
            if (childPk.hasAnyNull() || existing.contains(childPk)) return;
            if (maxChildrenPerParent != null && perParent != null) {
                CompositeKey fkVal = SubsetSqlSupport.readKey(rs, 1 + pkCount, fkDefs);
                int cur = perParent.getOrDefault(fkVal, 0);
                if (cur >= maxChildrenPerParent) return;
                perParent.put(fkVal, cur + 1);
            }
            existing.add(childPk);
            newlyAdded.add(childPk);
        });
    }

    private SpillableKeySet fetchDistinctFkValuesForPks(
            Connection conn, DatabaseDialect dialect, TableDef child, List<String> fkCols,
            Set<CompositeKey> childPks, int spillThreshold
    ) throws SQLException {
        List<ColumnDef> pkDefs = SubsetSqlSupport.resolveColumnDefs(child, child.primaryKeyColumns());
        List<ColumnDef> fkDefs = SubsetSqlSupport.resolveColumnDefs(child, fkCols);
        String prefix = "SELECT DISTINCT " + SubsetSqlSupport.quoteColumns(dialect, fkCols) + " FROM " + dialect.formatTableName(child.id());
        SpillableKeySet out = new SpillableKeySet(fkDefs, spillThreshold, false);
        SubsetSqlSupport.forEachKeyBatch(conn, dialect, child, pkDefs, childPks, prefix, null, rs -> {
            CompositeKey k = SubsetSqlSupport.readKey(rs, 1, fkDefs);
            if (!k.hasAnyNull()) out.add(k);
        });
        return out;
    }

    private SpillableKeySet fetchAllDistinctFkValues(
            Connection conn, DatabaseDialect dialect, TableDef table, List<String> fkCols, int spillThreshold
    ) throws SQLException {
        List<ColumnDef> fkDefs = SubsetSqlSupport.resolveColumnDefs(table, fkCols);
        StringBuilder notNull = new StringBuilder();
        for (int i = 0; i < fkCols.size(); i++) {
            if (i > 0) notNull.append(" AND ");
            notNull.append(dialect.quoteIdentifier(fkCols.get(i))).append(" IS NOT NULL");
        }
        String sql = "SELECT DISTINCT " + SubsetSqlSupport.quoteColumns(dialect, fkCols)
                + " FROM " + dialect.formatTableName(table.id()) + " WHERE " + notNull;
        SpillableKeySet out = new SpillableKeySet(fkDefs, spillThreshold, false);
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                CompositeKey k = SubsetSqlSupport.readKey(rs, 1, fkDefs);
                if (!k.hasAnyNull()) out.add(k);
            }
        }
        return out;
    }

    private boolean addResolvedParents(
            Connection conn, DatabaseDialect dialect, TableDef parent, List<String> targetCols,
            Set<CompositeKey> refTuples, Map<TableId, Set<CompositeKey>> selectedKeys,
            Map<TableId, SpillableKeySet> dirty, int maxPerTable, int spillThreshold, Set<String> truncated
    ) throws SQLException {
        List<ColumnDef> pkDefs = SubsetSqlSupport.resolveColumnDefs(parent, parent.primaryKeyColumns());
        Set<CompositeKey> existing = selectedKeys.computeIfAbsent(parent.id(),
                _ -> new SpillableKeySet(pkDefs, spillThreshold, false));
        int[] perm = SubsetSqlSupport.pkPermutation(parent.primaryKeyColumns(), targetCols);
        List<ColumnDef> tgtDefs = SubsetSqlSupport.resolveColumnDefs(parent, targetCols);
        Set<CompositeKey> missing;
        SpillableKeySet ownedMissing = null;
        if (perm != null && SubsetSqlSupport.isIdentity(perm)) {
            ownedMissing = new SpillableKeySet(tgtDefs, spillThreshold, false);
            for (CompositeKey ref : refTuples) if (!existing.contains(ref)) ownedMissing.add(ref);
            if (ownedMissing.isEmpty()) {
                ownedMissing.close();
                return false;
            }
            missing = ownedMissing;
        } else {
            missing = refTuples;
        }
        try {
            String prefix = "SELECT " + SubsetSqlSupport.quoteColumns(dialect, parent.primaryKeyColumns())
                    + " FROM " + dialect.formatTableName(parent.id());
            boolean[] hitCap = {false};
            SubsetSqlSupport.forEachKeyBatch(conn, dialect, parent, tgtDefs, missing, prefix, null, rs -> {
                CompositeKey pk = SubsetSqlSupport.readKey(rs, 1, pkDefs);
                if (pk.hasAnyNull() || existing.contains(pk)) return;
                if (maxPerTable > 0 && existing.size() >= maxPerTable) {
                    truncated.add(parent.id().qualifiedName());
                    hitCap[0] = true;
                    return;
                }
                existing.add(pk);
                dirty.computeIfAbsent(parent.id(), _ -> new SpillableKeySet(pkDefs, spillThreshold, false)).add(pk);
            });
            return hitCap[0];
        } finally {
            if (ownedMissing != null) ownedMissing.close();
        }
    }
}
