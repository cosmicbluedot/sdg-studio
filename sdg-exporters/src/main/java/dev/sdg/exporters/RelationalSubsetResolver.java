package dev.sdg.exporters;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.planner.CompositeKey;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.SubsetGraphPlanner;
import dev.sdg.core.planner.SubsetGraphPlanner.PlannedTable;
import dev.sdg.core.planner.SubsetGraphPlanner.StaticSubsetPlan;
import dev.sdg.core.schema.*;
import dev.sdg.core.security.SqlSafetyGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.util.*;

/**
 * Live read-only JDBC implementation of two-phase Smart Relational Subsetting:
 * <ol>
 *   <li><b>Anchor seeding</b>: deterministic Algorithm-R reservoir sampling (or {@code WHERE_ONLY})
 *       over the anchor table's primary keys (works identically across all 7 SQL dialects).</li>
 *   <li><b>Downward BFS</b>: pulls child/descendant PKs strictly along outgoing child edges from
 *       the anchor, enforcing {@code maxDownwardDepth}, {@code maxChildrenPerParent}, and {@code maxRowsPerTable}.</li>
 *   <li><b>Upward fixpoint worklist</b>: pulls parent PKs, self-referencing ancestors, and multi-table
 *       cycle partners for every selected row (and every full-copy reference table) until fixpoint —
 *       never reversing back down into unrelated sibling rows.</li>
 *   <li><b>Self-reference ordering</b>: orders keys of self-referencing tables root-first so target
 *       {@code INSERT}s succeed without orphan self-FK violations.</li>
 * </ol>
 * Uses batched {@code IN (?)} (single-column) and {@code (c1 = ? AND c2 = ?) OR ...} (composite)
 * {@link PreparedStatement} predicates so it stays safe on Oracle, SQL Server, DB2, Postgres, MySQL, and H2.
 */
public final class RelationalSubsetResolver {

    private static final Logger log = LoggerFactory.getLogger(RelationalSubsetResolver.class);

    static final int SINGLE_KEY_BATCH = 400;
    private static final int COMPOSITE_PARAM_BUDGET = 200;
    private static final int MAX_FIXPOINT_ITERATIONS = 30;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SubsetEstimate(
            String anchorTable,
            SubsetConfig.SampleMode mode,
            List<PlannedTable> tables,
            Map<String, Long> sourceRowCounts,
            Map<String, Long> selectedRowCounts,
            long totalSourceRows,
            long totalSelectedRows,
            double reductionPct,
            List<String> truncatedTables,
            List<String> warnings,
            boolean hasCycles,
            boolean hasSelfReferences,
            boolean zeroOrphanGuaranteed
    ) {}

    public record ResolvedSubset(
            StaticSubsetPlan staticPlan,
            Map<TableId, Set<CompositeKey>> selectedKeys,
            Set<TableId> fullCopyTables,
            Set<TableId> noPkTables,
            Map<String, Long> sourceRowCounts,
            Map<String, Long> selectedRowCounts,
            long totalSourceRows,
            long totalSelectedRows,
            double reductionPct,
            List<String> truncatedTables,
            List<String> warnings,
            boolean zeroOrphanGuaranteed
    ) {
        /** Returns a JSON-safe summary containing zero raw primary-key values. */
        public SubsetEstimate toEstimate() {
            return new SubsetEstimate(
                    staticPlan.anchorTable(),
                    staticPlan.mode(),
                    staticPlan.tables(),
                    sourceRowCounts,
                    selectedRowCounts,
                    totalSourceRows,
                    totalSelectedRows,
                    reductionPct,
                    truncatedTables,
                    warnings,
                    staticPlan.hasCycles(),
                    staticPlan.hasSelfReferences(),
                    zeroOrphanGuaranteed
            );
        }
    }

    public ResolvedSubset resolve(
            Connection connection,
            DialectType dialectType,
            SchemaModel rawSchema,
            ProjectConfig config,
            SubsetConfig subset,
            String dataSourceFilter,
            long defaultSeed
    ) throws SQLException {
        Objects.requireNonNull(connection, "connection must not be null");
        Objects.requireNonNull(rawSchema, "schema must not be null");
        Objects.requireNonNull(subset, "subset must not be null");

        CopyMaskSqlSupport.enforceReadOnlyBestEffort(connection);
        DatabaseDialect dialect = DialectRegistry.get(dialectType != null ? dialectType : rawSchema.dialect());
        SchemaModel schema = DependencyPlanner.enrichWithLogicalForeignKeys(rawSchema, config);
        StaticSubsetPlan staticPlan = SubsetGraphPlanner.plan(schema, config, subset, dataSourceFilter);

        Map<TableId, TableDef> byId = new LinkedHashMap<>();
        String dsFilter = (dataSourceFilter != null && !dataSourceFilter.isBlank()) ? dataSourceFilter.trim() : null;
        for (TableDef t : schema.allTables()) {
            if (dsFilter != null && t.id().dataSource() != null && !t.id().dataSource().equalsIgnoreCase(dsFilter)) {
                continue;
            }
            byId.put(t.id(), t);
        }

        TableDef anchor = SubsetGraphPlanner.findTable(byId.values(), staticPlan.anchorTable());
        if (anchor == null) {
            throw new IllegalArgumentException("Anchor table not found: " + staticPlan.anchorTable());
        }
        if (anchor.primaryKeyColumns().isEmpty()) {
            throw new IllegalArgumentException(
                    "Anchor table " + anchor.id().qualifiedName() + " must declare a PRIMARY KEY for smart relational subsetting.");
        }

        Set<TableId> excluded = new HashSet<>();
        for (String name : subset.getExcludedTables()) {
            TableDef t = SubsetGraphPlanner.findTable(byId.values(), name);
            if (t != null && !t.id().equals(anchor.id())) excluded.add(t.id());
        }
        Set<TableId> fullCopy = new LinkedHashSet<>();
        for (String name : subset.getFullCopyTables()) {
            TableDef t = SubsetGraphPlanner.findTable(byId.values(), name);
            if (t != null && !excluded.contains(t.id()) && !t.id().equals(anchor.id())) fullCopy.add(t.id());
        }

        // Incoming FKs (parent -> child FKs)
        Map<TableId, List<ForeignKeyDef>> incoming = new HashMap<>();
        for (TableDef t : byId.values()) {
            for (ForeignKeyDef fk : t.foreignKeys()) {
                if (!fk.isSelfReference() && byId.containsKey(fk.targetTable())) {
                    incoming.computeIfAbsent(fk.targetTable(), _ -> new ArrayList<>()).add(fk);
                }
            }
        }

        long seed = subset.getSeed() != null ? subset.getSeed() : defaultSeed;
        int maxPerTable = subset.effectiveMaxRowsPerTable();
        List<String> warnings = new ArrayList<>(staticPlan.warnings());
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
                    selectedKeys.put(t.id(), new LinkedHashSet<>());
                }
            }
        }

        // Phase A: Anchor seeding
        Set<CompositeKey> anchorKeys = sampleAnchorKeys(connection, dialect, anchor, subset, seed, warnings, truncated);
        selectedKeys.computeIfAbsent(anchor.id(), _ -> new LinkedHashSet<>()).addAll(anchorKeys);

        // Phase B: Downward BFS from anchor (never reversing down from upward-only parents)
        if (subset.isIncludeDownward() && !anchorKeys.isEmpty()) {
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
                    Set<CompositeKey> parentLookupVals = projectTargetKeys(connection, dialect, parent, fk.targetColumns(), item.keys());
                    if (parentLookupVals.isEmpty()) continue;

                    Set<CompositeKey> existing = selectedKeys.computeIfAbsent(child.id(), _ -> new LinkedHashSet<>());
                    Set<CompositeKey> newlyAdded = new LinkedHashSet<>();
                    Map<CompositeKey, Integer> perParent = childCountPerFkParent != null
                            ? childCountPerFkParent.computeIfAbsent(fk.sourceTable() + "::" + fk.name(), _ -> new HashMap<>())
                            : null;

                    fetchChildKeys(connection, dialect, child, fk.sourceColumns(), parentLookupVals,
                            existing, newlyAdded, perParent, maxChildren, maxPerTable, truncated);

                    if (!newlyAdded.isEmpty() && (maxDepth == null || item.depth() + 1 < maxDepth)) {
                        queue.add(new DownItem(child.id(), item.depth() + 1, newlyAdded));
                    }
                }
            }
        }

        // Phase C: Upward fixpoint worklist (parents + self-ref ancestors + multi-table cycles)
        if (subset.isIncludeUpward() || subset.isIncludeSelfRefAncestors()) {
            Map<TableId, Set<CompositeKey>> dirty = new LinkedHashMap<>();
            for (Map.Entry<TableId, Set<CompositeKey>> e : selectedKeys.entrySet()) {
                if (!e.getValue().isEmpty()) {
                    dirty.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
                }
            }

            // Full-copy tables referencing non-full-copy parents must also pull their parent rows
            if (subset.isIncludeUpward()) {
                for (TableId fcId : fullCopy) {
                    TableDef fc = byId.get(fcId);
                    if (fc == null) continue;
                    for (ForeignKeyDef fk : fc.foreignKeys()) {
                        if (fk.isSelfReference()) continue;
                        TableDef parent = byId.get(fk.targetTable());
                        if (parent == null || fullCopy.contains(parent.id()) || excluded.contains(parent.id())) continue;
                        if (parent.primaryKeyColumns().isEmpty()) continue;
                        Set<CompositeKey> refs = fetchAllDistinctFkValues(connection, dialect, fc, fk.sourceColumns());
                        if (refs.isEmpty()) continue;
                        boolean hitCap = addResolvedParents(connection, dialect, parent, fk.targetColumns(),
                                refs, selectedKeys, dirty, maxPerTable, truncated);
                        if (hitCap) zeroOrphan = false;
                    }
                }
            }

            int iter = 0;
            while (!dirty.isEmpty() && iter < MAX_FIXPOINT_ITERATIONS) {
                iter++;
                Map<TableId, Set<CompositeKey>> wave = dirty;
                dirty = new LinkedHashMap<>();

                for (Map.Entry<TableId, Set<CompositeKey>> entry : wave.entrySet()) {
                    TableDef child = byId.get(entry.getKey());
                    Set<CompositeKey> childPks = entry.getValue();
                    if (child == null || childPks.isEmpty() || child.primaryKeyColumns().isEmpty()) continue;

                    for (ForeignKeyDef fk : child.foreignKeys()) {
                        boolean selfRef = fk.isSelfReference();
                        if (selfRef && !subset.isIncludeSelfRefAncestors()) continue;
                        if (!selfRef && !subset.isIncludeUpward()) continue;
                        TableDef parent = byId.get(fk.targetTable());
                        if (parent == null || fullCopy.contains(parent.id()) || excluded.contains(parent.id())) continue;
                        if (parent.primaryKeyColumns().isEmpty()) continue;

                        Set<CompositeKey> refs = fetchDistinctFkValuesForPks(connection, dialect, child, fk.sourceColumns(), childPks);
                        if (refs.isEmpty()) continue;
                        boolean hitCap = addResolvedParents(connection, dialect, parent, fk.targetColumns(),
                                refs, selectedKeys, dirty, maxPerTable, truncated);
                        if (hitCap) zeroOrphan = false;
                    }
                }
            }
            if (!dirty.isEmpty()) {
                zeroOrphan = false;
                warnings.add("Upward FK/cycle fixpoint reached max iterations (" + MAX_FIXPOINT_ITERATIONS
                        + "); some deep cyclic parent references may be incomplete.");
            }
        }

        // Order self-referencing table keys root-first so inserts respect parent-before-child
        for (Map.Entry<TableId, Set<CompositeKey>> entry : selectedKeys.entrySet()) {
            TableDef table = byId.get(entry.getKey());
            if (table == null || entry.getValue().size() <= 1) continue;
            Optional<ForeignKeyDef> selfFk = table.foreignKeys().stream().filter(ForeignKeyDef::isSelfReference).findFirst();
            if (selfFk.isPresent()) {
                LinkedHashSet<CompositeKey> ordered = orderSelfReferencingRootFirst(
                        connection, dialect, table, selfFk.get(), entry.getValue(), warnings);
                entry.setValue(ordered);
            }
        }

        // Compute source & selected row counts for reporting
        Map<String, Long> sourceCounts = new LinkedHashMap<>();
        Map<String, Long> selectedCounts = new LinkedHashMap<>();
        long totalSrc = 0L;
        long totalSel = 0L;
        for (PlannedTable pt : staticPlan.tables()) {
            TableDef t = SubsetGraphPlanner.findTable(byId.values(), pt.table());
            if (t == null) continue;
            long src = queryCount(connection, "SELECT COUNT(*) FROM " + dialect.formatTableName(t.id()));
            long sel;
            if (fullCopy.contains(t.id())) {
                sel = src;
            } else if (selectedKeys.containsKey(t.id())) {
                sel = selectedKeys.get(t.id()).size();
            } else {
                sel = -1L; // no-PK table resolved dynamically during copy via FK filter
            }
            sourceCounts.put(pt.table(), src);
            selectedCounts.put(pt.table(), sel);
            totalSrc += src;
            if (sel >= 0) totalSel += sel;
        }
        double reduction = totalSrc > 0 ? Math.round((1.0 - (double) totalSel / totalSrc) * 1000.0) / 10.0 : 0.0;

        if (!truncated.isEmpty()) {
            warnings.add("Hit maxRowsPerTable (" + maxPerTable + ") cap on: " + String.join(", ", truncated));
        }

        return new ResolvedSubset(
                staticPlan,
                selectedKeys,
                fullCopy,
                noPkTables,
                sourceCounts,
                selectedCounts,
                totalSrc,
                totalSel,
                Math.clamp(reduction, 0.0, 100.0),
                List.copyOf(truncated),
                List.copyOf(warnings),
                zeroOrphan
        );
    }

    private Set<CompositeKey> sampleAnchorKeys(
            Connection conn,
            DatabaseDialect dialect,
            TableDef anchor,
            SubsetConfig subset,
            long seed,
            List<String> warnings,
            Set<String> truncated
    ) throws SQLException {
        String where = SqlSafetyGuard.validateReadOnlyWhereClause(subset.getWhereClause());
        String fq = dialect.formatTableName(anchor.id());
        String countSql = "SELECT COUNT(*) FROM " + fq + (where != null ? " WHERE " + where : "");
        long totalMatching = queryCount(conn, countSql);
        if (totalMatching == 0) {
            warnings.add("Anchor table " + anchor.id().qualifiedName() + " matched 0 rows"
                    + (where != null ? " for WHERE " + where : "") + ".");
            return Set.of();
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
        int target = (int) Math.min(desired, Integer.MAX_VALUE - 8);

        List<ColumnDef> pkDefs = resolveColumnDefs(anchor, anchor.primaryKeyColumns());
        String pkList = quoteColumns(dialect, anchor.primaryKeyColumns());
        String sql = "SELECT " + pkList + " FROM " + fq
                + (where != null ? " WHERE " + where : "")
                + " ORDER BY " + pkList;

        SplittableRandom rng = new SplittableRandom(seed ^ (anchor.id().qualifiedName().hashCode() * 0x9E3779B97F4A7C15L));
        boolean takeAll = target >= totalMatching;
        List<CompositeKey> reservoir = new ArrayList<>(Math.min(target, 16_384));
        long seen = 0L;

        try (Statement st = conn.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
            st.setQueryTimeout(300);
            setFetchSizeBestEffort(st, 1000);
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    CompositeKey key = readKey(rs, 1, pkDefs);
                    if (key.hasAnyNull()) continue;
                    seen++;
                    if (takeAll) {
                        reservoir.add(key);
                        if (reservoir.size() >= target) break;
                    } else if (reservoir.size() < target) {
                        reservoir.add(key);
                    } else {
                        long pick = rng.nextLong(seen);
                        if (pick < target) reservoir.set((int) pick, key);
                    }
                }
            }
        }
        return new LinkedHashSet<>(reservoir);
    }

    private Set<CompositeKey> projectTargetKeys(
            Connection conn,
            DatabaseDialect dialect,
            TableDef parent,
            List<String> targetCols,
            Set<CompositeKey> parentPks
    ) throws SQLException {
        int[] perm = pkPermutation(parent.primaryKeyColumns(), targetCols);
        if (perm != null) {
            if (isIdentity(perm)) return parentPks;
            Set<CompositeKey> out = new LinkedHashSet<>(parentPks.size());
            for (CompositeKey pk : parentPks) {
                List<Object> vals = new ArrayList<>(perm.length);
                for (int idx : perm) vals.add(pk.rawValues().get(idx));
                out.add(CompositeKey.of(vals));
            }
            return out;
        }
        // FK targets a non-PK UNIQUE key on parent
        List<ColumnDef> pkDefs = resolveColumnDefs(parent, parent.primaryKeyColumns());
        List<ColumnDef> tgtDefs = resolveColumnDefs(parent, targetCols);
        Set<CompositeKey> out = new LinkedHashSet<>();
        forEachKeyBatch(conn, dialect, parent, pkDefs, parentPks,
                "SELECT DISTINCT " + quoteColumns(dialect, targetCols) + " FROM " + dialect.formatTableName(parent.id()),
                null,
                rs -> {
                    CompositeKey k = readKey(rs, 1, tgtDefs);
                    if (!k.hasAnyNull()) out.add(k);
                });
        return out;
    }

    private void fetchChildKeys(
            Connection conn,
            DatabaseDialect dialect,
            TableDef child,
            List<String> fkCols,
            Set<CompositeKey> parentLookupVals,
            Set<CompositeKey> existing,
            Set<CompositeKey> newlyAdded,
            Map<CompositeKey, Integer> perParent,
            Integer maxChildrenPerParent,
            int maxPerTable,
            Set<String> truncated
    ) throws SQLException {
        List<ColumnDef> pkDefs = resolveColumnDefs(child, child.primaryKeyColumns());
        List<ColumnDef> fkDefs = resolveColumnDefs(child, fkCols);
        int pkCount = pkDefs.size();
        String pkSql = quoteColumns(dialect, child.primaryKeyColumns());
        String fkSql = quoteColumns(dialect, fkCols);
        String prefix = "SELECT " + pkSql + ", " + fkSql + " FROM " + dialect.formatTableName(child.id());
        String orderBy = " ORDER BY " + pkSql;

        forEachKeyBatch(conn, dialect, child, fkDefs, parentLookupVals, prefix, orderBy, rs -> {
            if (maxPerTable > 0 && existing.size() >= maxPerTable) {
                truncated.add(child.id().qualifiedName());
                return;
            }
            CompositeKey childPk = readKey(rs, 1, pkDefs);
            if (childPk.hasAnyNull() || existing.contains(childPk)) return;
            if (maxChildrenPerParent != null && perParent != null) {
                CompositeKey fkVal = readKey(rs, 1 + pkCount, fkDefs);
                int cur = perParent.getOrDefault(fkVal, 0);
                if (cur >= maxChildrenPerParent) return;
                perParent.put(fkVal, cur + 1);
            }
            existing.add(childPk);
            newlyAdded.add(childPk);
        });
    }

    private Set<CompositeKey> fetchDistinctFkValuesForPks(
            Connection conn,
            DatabaseDialect dialect,
            TableDef child,
            List<String> fkCols,
            Set<CompositeKey> childPks
    ) throws SQLException {
        List<ColumnDef> pkDefs = resolveColumnDefs(child, child.primaryKeyColumns());
        List<ColumnDef> fkDefs = resolveColumnDefs(child, fkCols);
        String prefix = "SELECT DISTINCT " + quoteColumns(dialect, fkCols) + " FROM " + dialect.formatTableName(child.id());
        Set<CompositeKey> out = new LinkedHashSet<>();
        forEachKeyBatch(conn, dialect, child, pkDefs, childPks, prefix, null, rs -> {
            CompositeKey k = readKey(rs, 1, fkDefs);
            if (!k.hasAnyNull()) out.add(k);
        });
        return out;
    }

    private Set<CompositeKey> fetchAllDistinctFkValues(
            Connection conn,
            DatabaseDialect dialect,
            TableDef table,
            List<String> fkCols
    ) throws SQLException {
        List<ColumnDef> fkDefs = resolveColumnDefs(table, fkCols);
        StringBuilder notNull = new StringBuilder();
        for (int i = 0; i < fkCols.size(); i++) {
            if (i > 0) notNull.append(" AND ");
            notNull.append(dialect.quoteIdentifier(fkCols.get(i))).append(" IS NOT NULL");
        }
        String sql = "SELECT DISTINCT " + quoteColumns(dialect, fkCols)
                + " FROM " + dialect.formatTableName(table.id()) + " WHERE " + notNull;
        Set<CompositeKey> out = new LinkedHashSet<>();
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(300);
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    CompositeKey k = readKey(rs, 1, fkDefs);
                    if (!k.hasAnyNull()) out.add(k);
                }
            }
        }
        return out;
    }

    private boolean addResolvedParents(
            Connection conn,
            DatabaseDialect dialect,
            TableDef parent,
            List<String> targetCols,
            Set<CompositeKey> refTuples,
            Map<TableId, Set<CompositeKey>> selectedKeys,
            Map<TableId, Set<CompositeKey>> dirty,
            int maxPerTable,
            Set<String> truncated
    ) throws SQLException {
        Set<CompositeKey> existing = selectedKeys.computeIfAbsent(parent.id(), _ -> new LinkedHashSet<>());
        int[] perm = pkPermutation(parent.primaryKeyColumns(), targetCols);
        Set<CompositeKey> missing;
        if (perm != null && isIdentity(perm)) {
            missing = new LinkedHashSet<>();
            for (CompositeKey ref : refTuples) {
                if (!existing.contains(ref)) missing.add(ref);
            }
            if (missing.isEmpty()) return false;
        } else {
            missing = refTuples;
        }

        List<ColumnDef> pkDefs = resolveColumnDefs(parent, parent.primaryKeyColumns());
        List<ColumnDef> tgtDefs = resolveColumnDefs(parent, targetCols);
        String prefix = "SELECT " + quoteColumns(dialect, parent.primaryKeyColumns())
                + " FROM " + dialect.formatTableName(parent.id());

        boolean[] hitCap = {false};
        forEachKeyBatch(conn, dialect, parent, tgtDefs, missing, prefix, null, rs -> {
            CompositeKey pk = readKey(rs, 1, pkDefs);
            if (pk.hasAnyNull() || existing.contains(pk)) return;
            if (maxPerTable > 0 && existing.size() >= maxPerTable) {
                truncated.add(parent.id().qualifiedName());
                hitCap[0] = true;
                return;
            }
            existing.add(pk);
            dirty.computeIfAbsent(parent.id(), _ -> new LinkedHashSet<>()).add(pk);
        });
        return hitCap[0];
    }

    private LinkedHashSet<CompositeKey> orderSelfReferencingRootFirst(
            Connection conn,
            DatabaseDialect dialect,
            TableDef table,
            ForeignKeyDef selfFk,
            Set<CompositeKey> selected,
            List<String> warnings
    ) throws SQLException {
        List<ColumnDef> pkDefs = resolveColumnDefs(table, table.primaryKeyColumns());
        List<ColumnDef> fkDefs = resolveColumnDefs(table, selfFk.sourceColumns());
        int pkCount = pkDefs.size();
        String prefix = "SELECT " + quoteColumns(dialect, table.primaryKeyColumns())
                + ", " + quoteColumns(dialect, selfFk.sourceColumns())
                + " FROM " + dialect.formatTableName(table.id());

        Map<CompositeKey, CompositeKey> parentOf = new LinkedHashMap<>();
        Map<CompositeKey, List<CompositeKey>> childrenOf = new HashMap<>();
        forEachKeyBatch(conn, dialect, table, pkDefs, selected, prefix, null, rs -> {
            CompositeKey pk = readKey(rs, 1, pkDefs);
            CompositeKey fk = readKey(rs, 1 + pkCount, fkDefs);
            if (!selected.contains(pk)) return;
            CompositeKey parent = (fk.hasAnyNull() || fk.equals(pk) || !selected.contains(fk)) ? null : fk;
            parentOf.put(pk, parent);
            if (parent != null) {
                childrenOf.computeIfAbsent(parent, _ -> new ArrayList<>()).add(pk);
            }
        });

        LinkedHashSet<CompositeKey> ordered = new LinkedHashSet<>(selected.size());
        Deque<CompositeKey> q = new ArrayDeque<>();
        for (CompositeKey k : selected) {
            if (parentOf.get(k) == null && ordered.add(k)) {
                q.add(k);
            }
        }
        while (!q.isEmpty()) {
            CompositeKey cur = q.poll();
            for (CompositeKey ch : childrenOf.getOrDefault(cur, List.of())) {
                if (ordered.add(ch)) q.add(ch);
            }
        }
        if (ordered.size() < selected.size()) {
            warnings.add("Self-referencing data cycle detected in " + table.id().qualifiedName()
                    + " — remaining rows appended after acyclic roots.");
            ordered.addAll(selected);
        }
        return ordered;
    }

    @FunctionalInterface
    interface RowConsumer {
        void accept(ResultSet rs) throws SQLException;
    }

    static void forEachKeyBatch(
            Connection conn,
            DatabaseDialect dialect,
            TableDef table,
            List<ColumnDef> keyCols,
            Collection<CompositeKey> keys,
            String selectPrefix,
            String orderBySuffix,
            RowConsumer consumer
    ) throws SQLException {
        if (keys.isEmpty() || keyCols.isEmpty()) return;
        int colCount = keyCols.size();
        int batchSize = (colCount == 1) ? SINGLE_KEY_BATCH : Math.max(1, COMPOSITE_PARAM_BUDGET / colCount);
        List<CompositeKey> list = (keys instanceof List<CompositeKey> l) ? l : new ArrayList<>(keys);
        String singleQuoted = colCount == 1 ? dialect.quoteIdentifier(keyCols.getFirst().name()) : null;
        String[] multiQuoted = null;
        if (colCount > 1) {
            multiQuoted = new String[colCount];
            for (int c = 0; c < colCount; c++) multiQuoted[c] = dialect.quoteIdentifier(keyCols.get(c).name());
        }

        for (int offset = 0; offset < list.size(); offset += batchSize) {
            int end = Math.min(list.size(), offset + batchSize);
            int n = end - offset;
            StringBuilder sql = new StringBuilder(selectPrefix.length() + n * (colCount * 8 + 6) + 32);
            sql.append(selectPrefix).append(" WHERE ");
            if (colCount == 1) {
                sql.append(singleQuoted).append(" IN (");
                for (int i = 0; i < n; i++) {
                    if (i > 0) sql.append(',');
                    sql.append('?');
                }
                sql.append(')');
            } else {
                for (int i = 0; i < n; i++) {
                    if (i > 0) sql.append(" OR ");
                    sql.append('(');
                    for (int c = 0; c < colCount; c++) {
                        if (c > 0) sql.append(" AND ");
                        sql.append(multiQuoted[c]).append("=?");
                    }
                    sql.append(')');
                }
            }
            if (orderBySuffix != null && !orderBySuffix.isBlank()) {
                sql.append(orderBySuffix);
            }
            try (PreparedStatement ps = conn.prepareStatement(sql.toString(), ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                ps.setQueryTimeout(300);
                setFetchSizeBestEffort(ps, Math.min(1000, n * 4));
                int p = 1;
                for (int i = offset; i < end; i++) {
                    List<Object> vals = list.get(i).rawValues();
                    for (int c = 0; c < colCount; c++) {
                        bindParam(ps, p++, vals.get(c), keyCols.get(c));
                    }
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        consumer.accept(rs);
                    }
                }
            }
        }
    }

    private static void setFetchSizeBestEffort(Statement st, int fetchSize) {
        try {
            st.setFetchSize(fetchSize);
        } catch (SQLException e) {
            log.debug("JDBC driver rejected fetch size hint {}: {}", fetchSize, e.getMessage());
        }
    }

    private static void bindParam(PreparedStatement ps, int idx, Object val, ColumnDef col) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.NULL);
        } else if (val instanceof java.time.LocalDate d) {
            ps.setDate(idx, java.sql.Date.valueOf(d));
        } else if (val instanceof java.time.LocalDateTime dt) {
            ps.setTimestamp(idx, Timestamp.valueOf(dt));
        } else {
            ps.setObject(idx, val);
        }
    }

    static List<ColumnDef> resolveColumnDefs(TableDef table, List<String> colNames) {
        List<ColumnDef> out = new ArrayList<>(colNames.size());
        for (String name : colNames) {
            out.add(table.findColumn(name)
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Column " + name + " not found on table " + table.id().qualifiedName())));
        }
        return out;
    }

    static CompositeKey readKey(ResultSet rs, int startColIndex, List<ColumnDef> defs) throws SQLException {
        List<Object> vals = new ArrayList<>(defs.size());
        for (int i = 0; i < defs.size(); i++) {
            vals.add(CopyMaskSqlSupport.readColumnValue(rs, startColIndex + i, defs.get(i)));
        }
        return CompositeKey.of(vals);
    }

    private static String quoteColumns(DatabaseDialect dialect, List<String> cols) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(dialect.quoteIdentifier(cols.get(i)));
        }
        return sb.toString();
    }

    private static int[] pkPermutation(List<String> pkCols, List<String> targetCols) {
        if (pkCols.size() != targetCols.size() || pkCols.isEmpty()) return null;
        int[] perm = new int[targetCols.size()];
        for (int i = 0; i < targetCols.size(); i++) {
            String t = targetCols.get(i);
            int found = -1;
            for (int j = 0; j < pkCols.size(); j++) {
                if (pkCols.get(j).equalsIgnoreCase(t)) {
                    found = j;
                    break;
                }
            }
            if (found < 0) return null;
            perm[i] = found;
        }
        return perm;
    }

    private static boolean isIdentity(int[] perm) {
        for (int i = 0; i < perm.length; i++) {
            if (perm[i] != i) return false;
        }
        return true;
    }

    private static long queryCount(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(120);
            try (ResultSet rs = st.executeQuery(sql)) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }
}
