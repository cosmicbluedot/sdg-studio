package dev.sdg.core.planner;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.jgrapht.Graph;
import org.jgrapht.alg.connectivity.KosarajuStrongConnectivityInspector;
import org.jgrapht.graph.DefaultDirectedGraph;
import org.jgrapht.graph.DefaultEdge;

import java.util.*;

/**
 * Pure in-memory static relational subsetting graph planner (requires zero DB connection).
 * <p>
 * Computes the exact two-phase closure (anchor → downward descendants → upward parent fixpoint,
 * plus full-copy reference tables) without ever expanding back down from upward-only parent tables.
 */
public final class SubsetGraphPlanner {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PlannedTable(
            String table,
            String role,
            int depth,
            boolean hasPrimaryKey,
            List<String> primaryKeyColumns,
            String reason
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TraversalEdge(
            String fromTable,
            String toTable,
            String direction,
            List<String> fkColumns,
            String fkName,
            boolean selfRef,
            boolean logical
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StaticSubsetPlan(
            String anchorTable,
            SubsetConfig.SampleMode mode,
            List<PlannedTable> tables,
            List<TraversalEdge> edges,
            List<String> warnings,
            boolean hasCycles,
            boolean hasSelfReferences
    ) {}

    private SubsetGraphPlanner() {}

    public static StaticSubsetPlan plan(
            SchemaModel rawSchema,
            ProjectConfig config,
            SubsetConfig subset,
            String dataSourceFilter
    ) {
        Objects.requireNonNull(rawSchema, "schema must not be null");
        if (subset == null || subset.getAnchorTable() == null || subset.getAnchorTable().isBlank()) {
            throw new IllegalArgumentException("Subset anchorTable is required");
        }
        SchemaModel schema = DependencyPlanner.enrichWithLogicalForeignKeys(rawSchema, config);
        Map<TableId, TableDef> byId = new LinkedHashMap<>();
        String dsFilter = (dataSourceFilter != null && !dataSourceFilter.isBlank()) ? dataSourceFilter.trim() : null;
        for (TableDef t : schema.allTables()) {
            if (dsFilter != null && t.id().dataSource() != null && !t.id().dataSource().equalsIgnoreCase(dsFilter)) {
                continue;
            }
            byId.put(t.id(), t);
        }

        TableDef anchor = findTable(byId.values(), subset.getAnchorTable());
        if (anchor == null) {
            throw new IllegalArgumentException("Anchor table not found in schema: " + subset.getAnchorTable());
        }

        // Incoming FKs (parent -> list of child FKs)
        Map<TableId, List<ForeignKeyDef>> incoming = new HashMap<>();
        for (TableDef t : byId.values()) {
            for (ForeignKeyDef fk : t.foreignKeys()) {
                if (byId.containsKey(fk.targetTable()) && !fk.isSelfReference()) {
                    incoming.computeIfAbsent(fk.targetTable(), _ -> new ArrayList<>()).add(fk);
                }
            }
        }

        Set<TableId> excluded = new HashSet<>();
        for (String name : subset.getExcludedTables()) {
            TableDef t = findTable(byId.values(), name);
            if (t != null && !t.id().equals(anchor.id())) excluded.add(t.id());
        }
        Set<TableId> fullCopy = new LinkedHashSet<>();
        for (String name : subset.getFullCopyTables()) {
            TableDef t = findTable(byId.values(), name);
            if (t != null && !excluded.contains(t.id())) fullCopy.add(t.id());
        }

        Set<TableId> downwardSet = new LinkedHashSet<>();
        Set<TableId> upwardSet = new LinkedHashSet<>();
        Map<TableId, Integer> depthMap = new HashMap<>();
        Map<TableId, String> reasonMap = new LinkedHashMap<>();
        List<TraversalEdge> edges = new ArrayList<>();
        Set<String> seenEdges = new HashSet<>();
        List<String> warnings = new ArrayList<>();

        depthMap.put(anchor.id(), 0);
        reasonMap.put(anchor.id(), "Anchor table (" + describeAnchor(subset) + ")");
        Set<TableId> included = new LinkedHashSet<>();
        included.add(anchor.id());

        // Phase B: Downward BFS from anchor (never descending from upward-only parents or full-copy tables)
        if (subset.isIncludeDownward()) {
            Integer maxDepth = subset.getMaxDownwardDepth();
            Deque<TableId> downQ = new ArrayDeque<>();
            downQ.add(anchor.id());
            Map<TableId, Integer> downDepth = new HashMap<>();
            downDepth.put(anchor.id(), 0);

            while (!downQ.isEmpty()) {
                TableId cur = downQ.poll();
                int d = downDepth.get(cur);
                if (maxDepth != null && d >= maxDepth) continue;
                for (ForeignKeyDef fk : incoming.getOrDefault(cur, List.of())) {
                    TableId child = fk.sourceTable();
                    if (excluded.contains(child) || fullCopy.contains(child)) continue;
                    if (child.equals(anchor.id())) continue;
                    addEdge(edges, seenEdges, cur, child, "DOWN", fk, false);
                    if (!downDepth.containsKey(child)) {
                        downDepth.put(child, d + 1);
                        depthMap.putIfAbsent(child, d + 1);
                        downwardSet.add(child);
                        included.add(child);
                        reasonMap.putIfAbsent(child, "Child of " + cur.qualifiedName() + " via " + fk.name());
                        downQ.add(child);
                    }
                }
            }
        }

        // Full-copy reference tables
        for (TableId fc : fullCopy) {
            included.add(fc);
            depthMap.putIfAbsent(fc, 0);
            reasonMap.put(fc, "Full-copy reference table");
        }

        // Phase C: Upward fixpoint BFS from all included tables (parents + self-ref ancestors)
        boolean hasSelfRefs = false;
        if (subset.isIncludeUpward() || subset.isIncludeSelfRefAncestors()) {
            Deque<TableId> upQ = new ArrayDeque<>(included);
            Set<TableId> visitedUp = new HashSet<>(included);
            while (!upQ.isEmpty()) {
                TableId cur = upQ.poll();
                TableDef def = byId.get(cur);
                if (def == null) continue;
                for (ForeignKeyDef fk : def.foreignKeys()) {
                    TableId parent = fk.targetTable();
                    if (!byId.containsKey(parent)) continue;
                    if (fk.isSelfReference()) {
                        if (subset.isIncludeSelfRefAncestors()) {
                            hasSelfRefs = true;
                            addEdge(edges, seenEdges, cur, cur, "SELF_UP", fk, true);
                        }
                        continue;
                    }
                    if (!subset.isIncludeUpward()) continue;
                    if (excluded.contains(parent)) {
                        if (!def.isForeignKeyNullable(fk)) {
                            warnings.add("Table " + cur.qualifiedName() + " has NOT NULL FK " + fk.name()
                                    + " referencing excluded table " + parent.qualifiedName()
                                    + " — target inserts may fail without it.");
                        }
                        continue;
                    }
                    addEdge(edges, seenEdges, cur, parent, "UP", fk, false);
                    if (!parent.equals(anchor.id())) {
                        upwardSet.add(parent);
                    }
                    if (visitedUp.add(parent)) {
                        included.add(parent);
                        depthMap.putIfAbsent(parent, depthMap.getOrDefault(cur, 0) + 1);
                        reasonMap.putIfAbsent(parent, "Required parent of " + cur.qualifiedName() + " via " + fk.name());
                        upQ.add(parent);
                    }
                }
            }
        }

        // Detect multi-table cycles inside the selected subgraph
        Graph<TableId, DefaultEdge> sub = new DefaultDirectedGraph<>(DefaultEdge.class);
        for (TableId id : included) sub.addVertex(id);
        for (TableId id : included) {
            TableDef def = byId.get(id);
            if (def == null) continue;
            for (ForeignKeyDef fk : def.foreignKeys()) {
                if (!fk.isSelfReference() && included.contains(fk.targetTable()) && !sub.containsEdge(fk.targetTable(), id)) {
                    sub.addEdge(fk.targetTable(), id);
                }
            }
        }
        boolean hasCycles = false;
        for (Set<TableId> scc : new KosarajuStrongConnectivityInspector<>(sub).stronglyConnectedSets()) {
            if (scc.size() > 1) {
                hasCycles = true;
                warnings.add("Multi-table FK cycle detected among "
                        + scc.stream().map(TableId::qualifiedName).sorted().toList()
                        + " — fixpoint traversal will resolve all referenced rows.");
            }
        }

        // Order parent-first using DependencyPlanner (fall back cleanly on non-nullable legacy cycles)
        ProjectConfig scopedCfg = new ProjectConfig();
        scopedCfg.setDialect(schema.dialect());
        scopedCfg.setSubsetTables(included.stream().map(TableId::qualifiedName).toList());
        List<TableId> orderedIds = new ArrayList<>();
        try {
            GenerationPlan genPlan = new DependencyPlanner().plan(schema, scopedCfg);
            for (TablePlan tp : genPlan.insertOrder()) {
                orderedIds.add(tp.table().id());
            }
        } catch (IllegalStateException ex) {
            warnings.add(ex.getMessage() + " — use Suspend Target FKs (DISABLE_TARGET_FKS) if loading into a target DB.");
            orderedIds.addAll(included);
            orderedIds.sort(Comparator.comparingInt((TableId id) -> depthMap.getOrDefault(id, 0))
                    .thenComparing(TableId::qualifiedName));
        }

        List<PlannedTable> planned = new ArrayList<>();
        Set<TableId> emitted = new HashSet<>();
        for (TableId id : orderedIds) {
            TableDef def = byId.get(id);
            if (def == null || !included.contains(id) || !emitted.add(id)) continue;
            planned.add(buildPlannedTable(def, anchor.id(), fullCopy, downwardSet, upwardSet, depthMap, reasonMap, warnings));
        }
        for (TableId id : included) {
            if (emitted.add(id)) {
                TableDef def = byId.get(id);
                if (def != null) {
                    planned.add(buildPlannedTable(def, anchor.id(), fullCopy, downwardSet, upwardSet, depthMap, reasonMap, warnings));
                }
            }
        }

        return new StaticSubsetPlan(
                anchor.id().qualifiedName(),
                subset.getMode(),
                planned,
                edges,
                warnings,
                hasCycles,
                hasSelfRefs
        );
    }

    private static PlannedTable buildPlannedTable(
            TableDef def,
            TableId anchorId,
            Set<TableId> fullCopy,
            Set<TableId> downwardSet,
            Set<TableId> upwardSet,
            Map<TableId, Integer> depthMap,
            Map<TableId, String> reasonMap,
            List<String> warnings
    ) {
        TableId id = def.id();
        String role;
        if (id.equals(anchorId)) role = "ANCHOR";
        else if (fullCopy.contains(id)) role = "FULL_COPY";
        else if (downwardSet.contains(id) && upwardSet.contains(id)) role = "DOWNWARD_AND_UPWARD";
        else if (downwardSet.contains(id)) role = "DOWNWARD_CHILD";
        else role = "UPWARD_PARENT";

        boolean hasPk = !def.primaryKeyColumns().isEmpty();
        if (!hasPk && !fullCopy.contains(id)) {
            warnings.add("Table " + id.qualifiedName()
                    + " has no declared PRIMARY KEY — subsetting will fall back to FK filtering.");
        }
        return new PlannedTable(
                id.qualifiedName(),
                role,
                depthMap.getOrDefault(id, 0),
                hasPk,
                def.primaryKeyColumns(),
                reasonMap.getOrDefault(id, "")
        );
    }

    private static void addEdge(
            List<TraversalEdge> edges, Set<String> seen,
            TableId from, TableId to, String dir, ForeignKeyDef fk, boolean selfRef
    ) {
        String key = dir + "::" + from.qualifiedName() + "->" + to.qualifiedName() + "::" + fk.name();
        if (seen.add(key)) {
            edges.add(new TraversalEdge(
                    from.qualifiedName(), to.qualifiedName(), dir,
                    fk.sourceColumns(), fk.name(), selfRef, fk.logical()
            ));
        }
    }

    private static String describeAnchor(SubsetConfig s) {
        return switch (s.getMode()) {
            case PERCENT -> s.effectivePercent() + "%" + (s.getWhereClause() != null ? " filtered" : "");
            case ROW_COUNT -> s.effectiveRowCount() + " rows" + (s.getWhereClause() != null ? " filtered" : "");
            case WHERE_ONLY -> "WHERE filter" + (s.effectiveMaxAnchorRows() > 0 ? " (cap " + s.effectiveMaxAnchorRows() + ")" : "");
        };
    }

    public static TableDef findTable(Collection<TableDef> tables, String name) {
        if (name == null || name.isBlank()) return null;
        String t = name.trim();
        for (TableDef def : tables) {
            if (def.id().qualifiedName().equalsIgnoreCase(t)
                    || def.id().sqlName().equalsIgnoreCase(t)
                    || def.id().name().equalsIgnoreCase(t)) {
                return def;
            }
        }
        return null;
    }
}
