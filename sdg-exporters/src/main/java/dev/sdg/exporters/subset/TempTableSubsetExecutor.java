package dev.sdg.exporters.subset;

import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectType;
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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Mode A ({@code TEMP_TABLE}) subset resolver using database session temporary tables and
 * SQL semi-joins ({@code WHERE NOT EXISTS}) to resolve downward and upward FK closures without
 * holding large intermediate key maps in JVM heap.
 */
public final class TempTableSubsetExecutor {

    private static final int SMALL_ANCHOR_DETERMINISTIC_LIMIT = 50_000;
    private static final int MAX_FIXPOINT_ITERATIONS = 30;
    private static final AtomicInteger RUN_SEQ = new AtomicInteger();

    public static final class TempTableFallbackException extends RuntimeException {
        public TempTableFallbackException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public record TempExecutionResult(
            Map<TableId, Set<CompositeKey>> selectedKeys,
            Set<TableId> noPkTables,
            Set<String> truncatedTables,
            boolean zeroOrphanGuaranteed
    ) {}

    private final List<String> createdTempTables = new ArrayList<>();
    private final String runTag;
    private final AtomicInteger tableCounter = new AtomicInteger();

    public TempTableSubsetExecutor() {
        this.runTag = Long.toUnsignedString(System.nanoTime() & 0xFFFF_FFFFL, 36)
                + "_" + Integer.toUnsignedString(RUN_SEQ.incrementAndGet(), 36);
    }

    public TempExecutionResult execute(
            Connection conn, DatabaseDialect dialect, StaticSubsetPlan staticPlan,
            Map<TableId, TableDef> byId, TableDef anchor, Set<TableId> excluded, Set<TableId> fullCopy,
            Map<TableId, List<ForeignKeyDef>> incoming, SubsetConfig subset, long seed, List<String> warnings
    ) throws SQLException {
        int spillThreshold = subset.effectiveSpillThresholdKeys();
        int maxPerTable = subset.effectiveMaxRowsPerTable();
        Set<String> truncated = new LinkedHashSet<>();
        Set<TableId> noPkTables = new LinkedHashSet<>();
        boolean zeroOrphan = subset.isIncludeUpward()
                && warnings.stream().noneMatch(w -> w.contains("referencing excluded table"));

        Map<TableId, String> tempByTable = new LinkedHashMap<>();
        Map<TableId, List<ColumnDef>> pkColsByTable = new LinkedHashMap<>();
        for (PlannedTable pt : staticPlan.tables()) {
            TableDef t = SubsetGraphPlanner.findTable(byId.values(), pt.table());
            if (t != null && !fullCopy.contains(t.id())) {
                if (t.primaryKeyColumns().isEmpty()) noPkTables.add(t.id());
                else pkColsByTable.put(t.id(), SubsetSqlSupport.resolveColumnDefs(t, t.primaryKeyColumns()));
            }
        }

        boolean failed = false;
        try {
            String anchorTemp = ensureTempTable(conn, dialect, anchor, tempByTable, pkColsByTable);
            long anchorCount = seedAnchor(conn, dialect, anchor, anchorTemp,
                    pkColsByTable.get(anchor.id()), subset, seed, warnings, truncated);

            if (subset.isIncludeDownward() && anchorCount > 0) {
                runDownwardWaves(conn, dialect, byId, anchor, anchorTemp, excluded, fullCopy, incoming,
                        subset, tempByTable, pkColsByTable, noPkTables, maxPerTable, truncated);
            }
            if (subset.isIncludeUpward() || subset.isIncludeSelfRefAncestors()) {
                zeroOrphan = runUpwardFixpoint(conn, dialect, byId, excluded, fullCopy, subset,
                        tempByTable, pkColsByTable, maxPerTable, truncated, warnings, zeroOrphan);
            }

            Map<TableId, Set<CompositeKey>> selectedKeys = new LinkedHashMap<>();
            for (PlannedTable pt : staticPlan.tables()) {
                TableDef t = SubsetGraphPlanner.findTable(byId.values(), pt.table());
                if (t == null || fullCopy.contains(t.id()) || noPkTables.contains(t.id())) continue;
                List<ColumnDef> pkCols = pkColsByTable.get(t.id());
                SpillableKeySet keySet = new SpillableKeySet(pkCols, spillThreshold, false);
                String tempName = tempByTable.get(t.id());
                if (tempName != null) TempTableSqlHelper.readTempKeys(conn, dialect, tempName, pkCols, keySet);
                selectedKeys.put(t.id(), keySet);
            }
            return new TempExecutionResult(selectedKeys, noPkTables, truncated, zeroOrphan);
        } catch (SQLException e) {
            failed = true;
            if (StandbyReplicaDetector.isTempTablePermissionOrStandbyError(e)) {
                throw new TempTableFallbackException("Temp-table execution failed: " + e.getMessage(), e);
            }
            throw e;
        } finally {
            TempTableSqlHelper.cleanupTempTables(conn, dialect, createdTempTables, failed);
        }
    }

    private void runDownwardWaves(
            Connection conn, DatabaseDialect dialect, Map<TableId, TableDef> byId, TableDef anchor,
            String anchorTemp, Set<TableId> excluded, Set<TableId> fullCopy,
            Map<TableId, List<ForeignKeyDef>> incoming, SubsetConfig subset,
            Map<TableId, String> tempByTable, Map<TableId, List<ColumnDef>> pkColsByTable,
            Set<TableId> noPkTables, int maxPerTable, Set<String> truncated
    ) throws SQLException {
        Integer maxDepth = subset.getMaxDownwardDepth();
        Integer maxChildren = subset.getMaxChildrenPerParent();
        record WaveItem(TableId tableId, int depth, String waveTemp) {}
        Deque<WaveItem> queue = new ArrayDeque<>();
        queue.add(new WaveItem(anchor.id(), 0, anchorTemp));

        while (!queue.isEmpty()) {
            WaveItem item = queue.poll();
            if (maxDepth != null && item.depth() >= maxDepth) continue;
            TableDef parent = byId.get(item.tableId());
            if (parent == null) continue;
            for (ForeignKeyDef fk : incoming.getOrDefault(parent.id(), List.of())) {
                TableDef child = byId.get(fk.sourceTable());
                if (child == null || excluded.contains(child.id()) || fullCopy.contains(child.id())) continue;
                if (child.id().equals(anchor.id())) continue;
                if (child.primaryKeyColumns().isEmpty()) {
                    noPkTables.add(child.id());
                    continue;
                }
                String childTemp = ensureTempTable(conn, dialect, child, tempByTable, pkColsByTable);
                String deltaTemp = TempTableSqlHelper.createTempTable(
                        conn, dialect, runTag, tableCounter.incrementAndGet(), pkColsByTable.get(child.id()), createdTempTables);
                long added = insertDownwardChildren(conn, dialect, parent, item.waveTemp(), child, childTemp,
                        deltaTemp, fk, pkColsByTable.get(child.id()), maxChildren, maxPerTable, truncated);
                if (added > 0 && (maxDepth == null || item.depth() + 1 < maxDepth)) {
                    queue.add(new WaveItem(child.id(), item.depth() + 1, deltaTemp));
                }
            }
        }
    }

    private boolean runUpwardFixpoint(
            Connection conn, DatabaseDialect dialect, Map<TableId, TableDef> byId,
            Set<TableId> excluded, Set<TableId> fullCopy, SubsetConfig subset,
            Map<TableId, String> tempByTable, Map<TableId, List<ColumnDef>> pkColsByTable,
            int maxPerTable, Set<String> truncated, List<String> warnings, boolean zeroOrphan
    ) throws SQLException {
        Map<TableId, String> dirtyWaves = new LinkedHashMap<>();
        for (Map.Entry<TableId, String> e : tempByTable.entrySet()) {
            if (TempTableSqlHelper.countTempRows(conn, e.getValue()) > 0) dirtyWaves.put(e.getKey(), e.getValue());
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
                    String parentTemp = ensureTempTable(conn, dialect, parent, tempByTable, pkColsByTable);
                    String deltaTemp = TempTableSqlHelper.createTempTable(
                            conn, dialect, runTag, tableCounter.incrementAndGet(), pkColsByTable.get(parent.id()), createdTempTables);
                    if (insertUpwardParentsFromFullTable(conn, dialect, fc, parent, parentTemp, deltaTemp,
                            fk, pkColsByTable.get(parent.id()), maxPerTable, truncated)) {
                        zeroOrphan = false;
                    }
                    if (TempTableSqlHelper.countTempRows(conn, deltaTemp) > 0) {
                        mergeWaveIntoDirty(conn, dialect, parent, deltaTemp, dirtyWaves, pkColsByTable.get(parent.id()));
                    }
                }
            }
        }
        int iter = 0;
        while (!dirtyWaves.isEmpty() && iter < MAX_FIXPOINT_ITERATIONS) {
            iter++;
            Map<TableId, String> wave = dirtyWaves;
            dirtyWaves = new LinkedHashMap<>();
            for (Map.Entry<TableId, String> entry : wave.entrySet()) {
                TableDef child = byId.get(entry.getKey());
                if (child == null || child.primaryKeyColumns().isEmpty()) continue;
                for (ForeignKeyDef fk : child.foreignKeys()) {
                    boolean selfRef = fk.isSelfReference();
                    if (selfRef && !subset.isIncludeSelfRefAncestors()) continue;
                    if (!selfRef && !subset.isIncludeUpward()) continue;
                    TableDef parent = byId.get(fk.targetTable());
                    if (parent == null || fullCopy.contains(parent.id()) || excluded.contains(parent.id())) continue;
                    if (parent.primaryKeyColumns().isEmpty()) continue;
                    String parentTemp = ensureTempTable(conn, dialect, parent, tempByTable, pkColsByTable);
                    String deltaTemp = TempTableSqlHelper.createTempTable(
                            conn, dialect, runTag, tableCounter.incrementAndGet(), pkColsByTable.get(parent.id()), createdTempTables);
                    if (insertUpwardParents(conn, dialect, child, entry.getValue(), parent, parentTemp,
                            deltaTemp, fk, pkColsByTable.get(parent.id()), maxPerTable, truncated)) {
                        zeroOrphan = false;
                    }
                    if (TempTableSqlHelper.countTempRows(conn, deltaTemp) > 0) {
                        mergeWaveIntoDirty(conn, dialect, parent, deltaTemp, dirtyWaves, pkColsByTable.get(parent.id()));
                    }
                }
            }
        }
        if (!dirtyWaves.isEmpty()) {
            zeroOrphan = false;
            warnings.add("Upward FK/cycle fixpoint reached max iterations (" + MAX_FIXPOINT_ITERATIONS
                    + "); some deep cyclic parent references may be incomplete.");
        }
        return zeroOrphan;
    }

    private long seedAnchor(
            Connection conn, DatabaseDialect dialect, TableDef anchor, String anchorTemp, List<ColumnDef> pkCols,
            SubsetConfig subset, long seed, List<String> warnings, Set<String> truncated
    ) throws SQLException {
        String where = SqlSafetyGuard.validateReadOnlyWhereClause(subset.getWhereClause());
        String fq = dialect.formatTableName(anchor.id());
        long totalMatching = (where == null && subset.isUseCatalogRowEstimates()
                && subset.getMode() != SubsetConfig.SampleMode.WHERE_ONLY)
                ? SubsetSqlSupport.estimateTableRows(conn, dialect, anchor, true)
                : SubsetSqlSupport.queryExactCount(conn, "SELECT COUNT(*) FROM " + fq + (where != null ? " WHERE " + where : ""));
        if (totalMatching <= 0L) {
            if (where == null && subset.isUseCatalogRowEstimates()) {
                totalMatching = SubsetSqlSupport.queryExactCount(conn, "SELECT COUNT(*) FROM " + fq);
            }
            if (totalMatching <= 0L) {
                warnings.add("Anchor table " + anchor.id().qualifiedName() + " matched 0 rows"
                        + (where != null ? " for WHERE " + where : "") + ".");
                return 0L;
            }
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

        String pkList = SubsetSqlSupport.quoteColumns(dialect, anchor.primaryKeyColumns());
        if (desired >= totalMatching || totalMatching > SMALL_ANCHOR_DETERMINISTIC_LIMIT) {
            StringBuilder rawSql = new StringBuilder("SELECT ").append(pkList).append(" FROM ").append(fq);
            if (where != null) rawSql.append(" WHERE ").append(where);
            String selectSql = (desired < totalMatching)
                    ? SubsetSqlSupport.applyLimit(dialect, rawSql.toString(), (int) Math.min(desired, Integer.MAX_VALUE))
                    : rawSql.toString();
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(300);
                return st.executeUpdate("INSERT INTO " + anchorTemp + " " + selectSql);
            }
        }

        int target = (int) desired;
        SplittableRandom rng = new SplittableRandom(seed ^ (anchor.id().qualifiedName().hashCode() * 0x9E3779B97F4A7C15L));
        List<CompositeKey> reservoir = new ArrayList<>(Math.min(target, 16_384));
        long[] seen = {0L};
        SubsetSqlSupport.streamTableKeyset(conn, dialect, anchor, pkCols, pkCols, where,
                SubsetSqlSupport.KEYSET_PAGE_SIZE, 300, rs -> {
                    CompositeKey key = SubsetSqlSupport.readKey(rs, 1, pkCols);
                    if (key.hasAnyNull()) return;
                    seen[0]++;
                    if (reservoir.size() < target) reservoir.add(key);
                    else {
                        long pick = rng.nextLong(seen[0]);
                        if (pick < target) reservoir.set((int) pick, key);
                    }
                });
        TempTableSqlHelper.batchInsertTempKeys(conn, dialect, anchorTemp, pkCols, reservoir);
        return reservoir.size();
    }

    private long insertDownwardChildren(
            Connection conn, DatabaseDialect dialect, TableDef parent, String parentWaveTemp,
            TableDef child, String childTemp, String deltaTemp, ForeignKeyDef fk, List<ColumnDef> childPkCols,
            Integer maxChildrenPerParent, int maxPerTable, Set<String> truncated
    ) throws SQLException {
        long currentCount = TempTableSqlHelper.countTempRows(conn, childTemp);
        if (maxPerTable > 0 && currentCount >= maxPerTable) {
            truncated.add(child.id().qualifiedName());
            return 0L;
        }
        int remaining = maxPerTable > 0 ? (int) Math.min(Integer.MAX_VALUE - 1, maxPerTable - currentCount) : -1;
        List<ColumnDef> parentPkCols = SubsetSqlSupport.resolveColumnDefs(parent, parent.primaryKeyColumns());
        String childPkSelect = TempTableSqlHelper.prefixColumns(dialect, "c", child.primaryKeyColumns());
        String fkSelect = TempTableSqlHelper.prefixColumns(dialect, "c", fk.sourceColumns());
        String childNotNull = TempTableSqlHelper.notNullPredicate(dialect, "c", child.primaryKeyColumns());
        String notInTarget = TempTableSqlHelper.notExistsPredicate(dialect, "c", childTemp, "x", child.primaryKeyColumns());
        String joinSource = buildParentJoinSource(dialect, parent, parentWaveTemp, parentPkCols,
                fk.targetColumns(), "c", fk.sourceColumns());

        String selectSql;
        if (maxChildrenPerParent != null && maxChildrenPerParent > 0) {
            String inner = "SELECT DISTINCT " + childPkSelect + ", " + fkSelect
                    + " FROM " + dialect.formatTableName(child.id()) + " c " + joinSource
                    + " AND " + childNotNull + (dialect.type() == DialectType.MYSQL ? "" : " AND " + notInTarget);
            String rankedCols = TempTableSqlHelper.prefixColumns(dialect, "r", child.primaryKeyColumns());
            String outerCols = TempTableSqlHelper.prefixColumns(dialect, "q", child.primaryKeyColumns());
            String partCols = TempTableSqlHelper.prefixColumns(dialect, "r", fk.sourceColumns());
            selectSql = "SELECT " + outerCols + " FROM (SELECT " + rankedCols + ", ROW_NUMBER() OVER (PARTITION BY "
                    + partCols + " ORDER BY " + rankedCols + ") AS sdg_rn FROM (" + inner + ") r) q WHERE q.sdg_rn <= "
                    + maxChildrenPerParent;
        } else {
            selectSql = "SELECT DISTINCT " + childPkSelect
                    + " FROM " + dialect.formatTableName(child.id()) + " c " + joinSource
                    + " AND " + childNotNull + (dialect.type() == DialectType.MYSQL ? "" : " AND " + notInTarget);
        }
        return executeCappedDeltaInsert(conn, dialect, selectSql, child, childTemp, deltaTemp, childPkCols, remaining, truncated);
    }

    private boolean insertUpwardParentsFromFullTable(
            Connection conn, DatabaseDialect dialect, TableDef fullChild, TableDef parent,
            String parentTemp, String deltaTemp, ForeignKeyDef fk, List<ColumnDef> parentPkCols,
            int maxPerTable, Set<String> truncated
    ) throws SQLException {
        long currentCount = TempTableSqlHelper.countTempRows(conn, parentTemp);
        if (maxPerTable > 0 && currentCount >= maxPerTable) {
            truncated.add(parent.id().qualifiedName());
            return true;
        }
        int remaining = maxPerTable > 0 ? (int) Math.min(Integer.MAX_VALUE - 1, maxPerTable - currentCount) : -1;
        String joinCond = TempTableSqlHelper.joinEquality(dialect, "c", fk.sourceColumns(), "p", fk.targetColumns());
        String notInTarget = TempTableSqlHelper.notExistsPredicate(dialect, "p", parentTemp, "x", parent.primaryKeyColumns());
        String selectSql = "SELECT DISTINCT " + TempTableSqlHelper.prefixColumns(dialect, "p", parent.primaryKeyColumns())
                + " FROM " + dialect.formatTableName(parent.id()) + " p"
                + " JOIN " + dialect.formatTableName(fullChild.id()) + " c ON " + joinCond
                + " WHERE " + TempTableSqlHelper.notNullPredicate(dialect, "p", parent.primaryKeyColumns())
                + (dialect.type() == DialectType.MYSQL ? "" : " AND " + notInTarget);
        executeCappedDeltaInsert(conn, dialect, selectSql, parent, parentTemp, deltaTemp, parentPkCols, remaining, truncated);
        return truncated.contains(parent.id().qualifiedName());
    }

    private boolean insertUpwardParents(
            Connection conn, DatabaseDialect dialect, TableDef child, String childWaveTemp,
            TableDef parent, String parentTemp, String deltaTemp, ForeignKeyDef fk, List<ColumnDef> parentPkCols,
            int maxPerTable, Set<String> truncated
    ) throws SQLException {
        long currentCount = TempTableSqlHelper.countTempRows(conn, parentTemp);
        if (maxPerTable > 0 && currentCount >= maxPerTable) {
            truncated.add(parent.id().qualifiedName());
            return true;
        }
        int remaining = maxPerTable > 0 ? (int) Math.min(Integer.MAX_VALUE - 1, maxPerTable - currentCount) : -1;
        List<ColumnDef> childPkCols = SubsetSqlSupport.resolveColumnDefs(child, child.primaryKeyColumns());
        String childJoin = "JOIN " + childWaveTemp + " cw ON "
                + TempTableSqlHelper.joinEquality(dialect, "c", child.primaryKeyColumns(), "cw", TempTableSqlHelper.colNames(childPkCols));
        String parentJoin = "JOIN " + dialect.formatTableName(child.id()) + " c ON "
                + TempTableSqlHelper.joinEquality(dialect, "p", fk.targetColumns(), "c", fk.sourceColumns());
        String notInTarget = TempTableSqlHelper.notExistsPredicate(dialect, "p", parentTemp, "x", parent.primaryKeyColumns());
        String selectSql = "SELECT DISTINCT " + TempTableSqlHelper.prefixColumns(dialect, "p", parent.primaryKeyColumns())
                + " FROM " + dialect.formatTableName(parent.id()) + " p " + parentJoin + " " + childJoin
                + " WHERE " + TempTableSqlHelper.notNullPredicate(dialect, "p", parent.primaryKeyColumns())
                + (dialect.type() == DialectType.MYSQL ? "" : " AND " + notInTarget);
        executeCappedDeltaInsert(conn, dialect, selectSql, parent, parentTemp, deltaTemp, parentPkCols, remaining, truncated);
        return truncated.contains(parent.id().qualifiedName());
    }

    private long executeCappedDeltaInsert(
            Connection conn, DatabaseDialect dialect, String selectSql, TableDef target,
            String targetTemp, String deltaTemp, List<ColumnDef> pkCols, int remaining, Set<String> truncated
    ) throws SQLException {
        String cappedSelect = (remaining >= 0 && dialect.type() != DialectType.MYSQL)
                ? SubsetSqlSupport.applyLimit(dialect, selectSql, remaining + 1)
                : selectSql;
        long stagedCount;
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(300);
            if (dialect.type() == DialectType.MYSQL) {
                st.executeUpdate("INSERT IGNORE INTO " + deltaTemp + " " + cappedSelect);
                st.executeUpdate("DELETE d FROM " + deltaTemp + " d INNER JOIN " + targetTemp + " t ON "
                        + TempTableSqlHelper.joinEquality(dialect, "d", TempTableSqlHelper.colNames(pkCols),
                                "t", TempTableSqlHelper.colNames(pkCols)));
                stagedCount = TempTableSqlHelper.countTempRows(conn, deltaTemp);
            } else {
                stagedCount = st.executeUpdate("INSERT INTO " + deltaTemp + " " + cappedSelect);
            }
        }
        if (remaining >= 0 && stagedCount > remaining) {
            truncated.add(target.id().qualifiedName());
            trimTempTableToLimit(conn, dialect, deltaTemp, pkCols, remaining);
            stagedCount = remaining;
        }
        if (stagedCount > 0) {
            String insertPrefix = dialect.type() == DialectType.MYSQL ? "INSERT IGNORE INTO " : "INSERT INTO ";
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(300);
                st.executeUpdate(insertPrefix + targetTemp + " SELECT * FROM " + deltaTemp);
            }
        }
        return stagedCount;
    }

    private void trimTempTableToLimit(
            Connection conn, DatabaseDialect dialect, String tempName, List<ColumnDef> pkCols, int limit
    ) throws SQLException {
        List<CompositeKey> kept = new ArrayList<>(limit);
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM " + tempName)) {
            while (rs.next() && kept.size() < limit) kept.add(SubsetSqlSupport.readKey(rs, 1, pkCols));
        }
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("DELETE FROM " + tempName);
        }
        TempTableSqlHelper.batchInsertTempKeys(conn, dialect, tempName, pkCols, kept);
    }

    private String buildParentJoinSource(
            DatabaseDialect dialect, TableDef parent, String parentWaveTemp,
            List<ColumnDef> parentPkCols, List<String> targetCols, String childAlias, List<String> fkCols
    ) {
        if (SubsetSqlSupport.pkPermutation(parent.primaryKeyColumns(), targetCols) != null) {
            return "JOIN " + parentWaveTemp + " p ON "
                    + TempTableSqlHelper.joinEquality(dialect, childAlias, fkCols, "p", targetCols);
        }
        return "JOIN " + dialect.formatTableName(parent.id()) + " pr ON "
                + TempTableSqlHelper.joinEquality(dialect, childAlias, fkCols, "pr", targetCols)
                + " JOIN " + parentWaveTemp + " pw ON "
                + TempTableSqlHelper.joinEquality(dialect, "pr", parent.primaryKeyColumns(),
                        "pw", TempTableSqlHelper.colNames(parentPkCols));
    }

    private void mergeWaveIntoDirty(
            Connection conn, DatabaseDialect dialect, TableDef table, String deltaTemp,
            Map<TableId, String> dirtyWaves, List<ColumnDef> pkCols
    ) throws SQLException {
        String existing = dirtyWaves.get(table.id());
        if (existing == null) {
            dirtyWaves.put(table.id(), deltaTemp);
            return;
        }
        String insertPrefix = dialect.type() == DialectType.MYSQL ? "INSERT IGNORE INTO " : "INSERT INTO ";
        String notIn = dialect.type() == DialectType.MYSQL ? ""
                : " WHERE " + TempTableSqlHelper.notExistsPredicate(dialect, "d", existing, "e", TempTableSqlHelper.colNames(pkCols));
        try (Statement st = conn.createStatement()) {
            st.executeUpdate(insertPrefix + existing + " SELECT * FROM " + deltaTemp + " d" + notIn);
        }
    }

    private String ensureTempTable(
            Connection conn, DatabaseDialect dialect, TableDef table,
            Map<TableId, String> tempByTable, Map<TableId, List<ColumnDef>> pkColsByTable
    ) throws SQLException {
        String existing = tempByTable.get(table.id());
        if (existing != null) return existing;
        String name = TempTableSqlHelper.createTempTable(
                conn, dialect, runTag, tableCounter.incrementAndGet(), pkColsByTable.get(table.id()), createdTempTables);
        tempByTable.put(table.id(), name);
        return name;
    }
}
