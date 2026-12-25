package dev.sdg.core.planner;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.jgrapht.Graph;
import org.jgrapht.alg.connectivity.KosarajuStrongConnectivityInspector;
import org.jgrapht.graph.DefaultDirectedGraph;
import org.jgrapht.graph.DefaultEdge;
import org.jgrapht.traverse.TopologicalOrderIterator;

import java.util.*;

/**
 * Computes parent-first topological insert order, reverse-topological delete order,
 * FK-aware subsetting, self-referencing handling, and nullable-edge cycle breaking using JGraphT.
 */
public final class DependencyPlanner {

    public GenerationPlan plan(SchemaModel rawSchema, ProjectConfig config) {
        SchemaModel schema = enrichWithLogicalForeignKeys(rawSchema, config);

        // 1. Determine active subset of tables
        Set<TableId> includedTables = resolveIncludedTables(schema, config);

        // 2. Build directed dependency graph: edge (parent -> child) means parent must be inserted before child
        Graph<TableId, DefaultEdge> graph = new DefaultDirectedGraph<>(DefaultEdge.class);
        for (TableId id : includedTables) {
            graph.addVertex(id);
        }

        Map<TableId, List<ForeignKeyDef>> selfRefsByTable = new HashMap<>();
        Map<TableId, List<ForeignKeyDef>> activeFksByTable = new HashMap<>();
        Map<TableId, List<ForeignKeyDef>> deferredFksByTable = new HashMap<>();
        List<ForeignKeyDef> allDeferred = new ArrayList<>();

        for (TableId id : includedTables) {
            TableDef table = schema.requireTable(id);
            List<ForeignKeyDef> selfRefs = new ArrayList<>();
            List<ForeignKeyDef> activeFks = new ArrayList<>();

            for (ForeignKeyDef fk : table.foreignKeys()) {
                if (!includedTables.contains(fk.targetTable())) {
                    continue;
                }
                if (fk.isSelfReference()) {
                    selfRefs.add(fk);
                } else {
                    activeFks.add(fk);
                    if (!graph.containsEdge(fk.targetTable(), id)) {
                        graph.addEdge(fk.targetTable(), id);
                    }
                }
            }

            // Polymorphic FK targets must also precede the child table
            config.findTableConfig(id).ifPresent(tc -> {
                for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                    for (TableConfig.PolymorphicTarget pt : pfk.getTargets().values()) {
                        schema.findTable(pt.getTable()).ifPresent(parent -> {
                            if (includedTables.contains(parent.id()) && !parent.id().equals(id)) {
                                if (!graph.containsEdge(parent.id(), id)) {
                                    graph.addEdge(parent.id(), id);
                                }
                            }
                        });
                    }
                }
            });

            selfRefsByTable.put(id, selfRefs);
            activeFksByTable.put(id, activeFks);
            deferredFksByTable.put(id, new ArrayList<>());
        }

        // 3. Detect & break multi-table cycles via nullable foreign keys
        breakCycles(graph, schema, activeFksByTable, deferredFksByTable, allDeferred);

        // 4. Component-grouped deterministic topological sort over the COMPLETE connectivity graph
        //    (active FKs, deferred cycle FKs, polymorphic FKs, rollup child links, and cross-table invariants)
        //    so each component is 100% isolated for O(1)-per-pod heap AND deterministic multi-core execution.
        Map<TableId, Set<TableId>> undirectedCouplings = buildCompleteCouplings(
                graph, includedTables, schema, config, allDeferred);
        List<List<TableId>> componentIdLists = componentGroupedTopologicalOrder(graph, undirectedCouplings);
        List<TablePlan> insertOrder = new ArrayList<>(includedTables.size());
        List<List<TablePlan>> componentPlans = new ArrayList<>(componentIdLists.size());

        for (List<TableId> compIds : componentIdLists) {
            List<TablePlan> compPlan = new ArrayList<>(compIds.size());
            for (TableId tableId : compIds) {
                TableDef table = schema.requireTable(tableId);
                TableConfig tc = config.findTableConfig(tableId).orElse(null);
                TableMode mode = tc != null ? tc.getMode() : TableMode.GENERATE;
                int rows = (tc != null && tc.getRows() != null) ? tc.getRows() : config.getDefaultRows();
                if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB || mode == TableMode.SEED_FILE) {
                    rows = 0;
                }
                TablePlan tp = new TablePlan(
                        table,
                        mode,
                        rows,
                        List.copyOf(activeFksByTable.getOrDefault(tableId, List.of())),
                        List.copyOf(selfRefsByTable.getOrDefault(tableId, List.of())),
                        List.copyOf(deferredFksByTable.getOrDefault(tableId, List.of()))
                );
                insertOrder.add(tp);
                compPlan.add(tp);
            }
            if (!compPlan.isEmpty()) {
                componentPlans.add(List.copyOf(compPlan));
            }
        }

        List<TableId> deleteOrder = GenerationPlan.reverseOf(insertOrder);
        return new GenerationPlan(insertOrder, deleteOrder, allDeferred, componentPlans);
    }

    private static Map<TableId, Set<TableId>> buildCompleteCouplings(
            Graph<TableId, DefaultEdge> graph,
            Set<TableId> includedTables,
            SchemaModel schema,
            ProjectConfig config,
            List<ForeignKeyDef> deferredFks
    ) {
        Map<TableId, Set<TableId>> adj = HashMap.newHashMap(includedTables.size());
        for (TableId v : includedTables) {
            adj.put(v, new LinkedHashSet<>());
        }
        for (DefaultEdge e : graph.edgeSet()) {
            TableId u = graph.getEdgeSource(e);
            TableId v = graph.getEdgeTarget(e);
            if (!u.equals(v)) {
                adj.get(u).add(v);
                adj.get(v).add(u);
            }
        }
        for (ForeignKeyDef fk : deferredFks) {
            TableId u = fk.sourceTable();
            TableId v = fk.targetTable();
            if (includedTables.contains(u) && includedTables.contains(v) && !u.equals(v)) {
                adj.get(u).add(v);
                adj.get(v).add(u);
            }
        }
        if (config != null) {
            for (TableId parentId : includedTables) {
                TableConfig tc = config.findTableConfig(parentId).orElse(null);
                if (tc != null && !tc.getRollups().isEmpty()) {
                    for (var r : tc.getRollups()) {
                        if (r.getChildTable() == null) continue;
                        schema.findTable(r.getChildTable()).ifPresent(child -> {
                            if (includedTables.contains(child.id()) && !child.id().equals(parentId)) {
                                adj.get(parentId).add(child.id());
                                adj.get(child.id()).add(parentId);
                            }
                        });
                    }
                }
            }
            for (var inv : config.getInvariants()) {
                if (inv == null || inv.getTable() == null || inv.getChildTable() == null) continue;
                Optional<TableDef> t1 = schema.findTable(inv.getTable());
                Optional<TableDef> t2 = schema.findTable(inv.getChildTable());
                if (t1.isPresent() && t2.isPresent()) {
                    TableId u = t1.get().id();
                    TableId v = t2.get().id();
                    if (includedTables.contains(u) && includedTables.contains(v) && !u.equals(v)) {
                        adj.get(u).add(v);
                        adj.get(v).add(u);
                    }
                }
            }
        }
        return adj;
    }

    private static List<List<TableId>> componentGroupedTopologicalOrder(
            Graph<TableId, DefaultEdge> graph,
            Map<TableId, Set<TableId>> undirectedCouplings
    ) {
        Set<TableId> vertices = graph.vertexSet();
        if (vertices.isEmpty()) return List.of();

        Set<TableId> visited = new HashSet<>(vertices.size() * 2);
        List<Set<TableId>> components = new ArrayList<>();
        Deque<TableId> bfs = new ArrayDeque<>();
        for (TableId start : vertices) {
            if (!visited.add(start)) continue;
            Set<TableId> comp = new LinkedHashSet<>();
            bfs.add(start);
            while (!bfs.isEmpty()) {
                TableId cur = bfs.poll();
                comp.add(cur);
                for (TableId neighbor : undirectedCouplings.getOrDefault(cur, Set.of())) {
                    if (visited.add(neighbor)) bfs.add(neighbor);
                }
            }
            components.add(comp);
        }

        if (components.size() <= 1) {
            List<TableId> ordered = new ArrayList<>(vertices.size());
            TopologicalOrderIterator<TableId, DefaultEdge> topo =
                    new TopologicalOrderIterator<>(graph, Comparator.naturalOrder());
            while (topo.hasNext()) ordered.add(topo.next());
            return List.of(ordered);
        }

        // Deterministically sort components by minimum canonical TableId and Kahn-sort each component
        components.sort(Comparator.comparing(Collections::min));
        List<List<TableId>> result = new ArrayList<>(components.size());
        for (Set<TableId> comp : components) {
            Map<TableId, Integer> inDegree = new HashMap<>(comp.size() * 2);
            PriorityQueue<TableId> ready = new PriorityQueue<>(Comparator.naturalOrder());
            for (TableId v : comp) {
                int deg = graph.inDegreeOf(v);
                inDegree.put(v, deg);
                if (deg == 0) ready.add(v);
            }
            List<TableId> ordered = new ArrayList<>(comp.size());
            while (!ready.isEmpty()) {
                TableId cur = ready.poll();
                ordered.add(cur);
                for (DefaultEdge e : graph.outgoingEdgesOf(cur)) {
                    TableId child = graph.getEdgeTarget(e);
                    Integer rem = inDegree.get(child);
                    if (rem != null) {
                        int nextDeg = rem - 1;
                        inDegree.put(child, nextDeg);
                        if (nextDeg == 0) ready.add(child);
                    }
                }
            }
            result.add(ordered);
        }
        return result;
    }

    public static SchemaModel enrichWithLogicalForeignKeys(SchemaModel schema, ProjectConfig config) {
        if (config == null || config.getLogicalForeignKeys() == null || config.getLogicalForeignKeys().isEmpty()) {
            return schema;
        }
        Map<TableId, TableDef> mutable = new LinkedHashMap<>(schema.tables());
        for (ProjectConfig.LogicalForeignKeyConfig lfk : config.getLogicalForeignKeys()) {
            Optional<TableDef> src = schema.findTable(lfk.getSourceTable());
            Optional<TableDef> tgt = schema.findTable(lfk.getTargetTable());
            if (src.isPresent() && tgt.isPresent()) {
                ForeignKeyDef fk = new ForeignKeyDef(
                        lfk.getName(),
                        src.get().id(),
                        lfk.getSourceColumns(),
                        tgt.get().id(),
                        lfk.getTargetColumns(),
                        true
                );
                TableDef current = mutable.get(src.get().id());
                mutable.put(src.get().id(), current.withAdditionalForeignKey(fk));
            }
        }
        return new SchemaModel(schema.dialect(), mutable.values(), schema.dataSourceDialects());
    }

    private Set<TableId> resolveIncludedTables(SchemaModel schema, ProjectConfig config) {
        Set<TableId> projectScope = resolveProjectScopeWithAncestors(schema, config);
        List<String> subsetNames = config != null ? config.getSubsetTables() : null;
        if (subsetNames == null || subsetNames.isEmpty()) {
            return projectScope != null ? projectScope : new LinkedHashSet<>(schema.tables().keySet());
        }
        Set<TableId> selected = new LinkedHashSet<>();
        Deque<TableId> queue = new ArrayDeque<>();

        for (String name : subsetNames) {
            TableDef table = schema.findTable(name)
                    .orElseThrow(() -> new IllegalArgumentException("Subset table not found: " + name));
            if (selected.add(table.id())) {
                queue.add(table.id());
            }
        }

        // Always pull in transitive parent ancestors needed to satisfy FKs; bound optional child expansion to projectScope
        while (!queue.isEmpty()) {
            TableId cur = queue.poll();
            addParentAncestors(schema, config, cur, selected, queue);
            if (config.isIncludeChildTables()) {
                for (ForeignKeyDef incoming : schema.incomingForeignKeys(cur)) {
                    TableId childId = incoming.sourceTable();
                    if ((projectScope == null || projectScope.contains(childId)) && selected.add(childId)) {
                        queue.add(childId);
                    }
                }
            }
        }
        return selected;
    }

    private Set<TableId> resolveProjectScopeWithAncestors(SchemaModel schema, ProjectConfig config) {
        if (config == null || config.getProjectTables() == null || config.getProjectTables().isEmpty()) {
            return null;
        }
        Set<TableId> scoped = new LinkedHashSet<>();
        Deque<TableId> queue = new ArrayDeque<>();
        for (String raw : config.getProjectTables()) {
            if (raw == null || raw.isBlank()) continue;
            schema.findTable(raw.trim()).ifPresent(t -> {
                if (scoped.add(t.id())) queue.add(t.id());
            });
        }
        if (scoped.isEmpty()) {
            return null;
        }
        while (!queue.isEmpty()) {
            addParentAncestors(schema, config, queue.poll(), scoped, queue);
        }
        return scoped;
    }

    private void addParentAncestors(
            SchemaModel schema, ProjectConfig config, TableId cur, Set<TableId> selected, Deque<TableId> queue
    ) {
        TableDef table = schema.requireTable(cur);
        for (ForeignKeyDef fk : table.foreignKeys()) {
            if (schema.findTable(fk.targetTable()).isPresent() && selected.add(fk.targetTable())) {
                queue.add(fk.targetTable());
            }
        }
        if (config != null) {
            config.findTableConfig(cur).ifPresent(tc -> {
                for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                    for (TableConfig.PolymorphicTarget pt : pfk.getTargets().values()) {
                        schema.findTable(pt.getTable()).ifPresent(p -> {
                            if (selected.add(p.id())) queue.add(p.id());
                        });
                    }
                }
            });
        }
    }

    private void breakCycles(
            Graph<TableId, DefaultEdge> graph,
            SchemaModel schema,
            Map<TableId, List<ForeignKeyDef>> activeFksByTable,
            Map<TableId, List<ForeignKeyDef>> deferredFksByTable,
            List<ForeignKeyDef> allDeferred
    ) {
        while (true) {
            KosarajuStrongConnectivityInspector<TableId, DefaultEdge> scc =
                    new KosarajuStrongConnectivityInspector<>(graph);
            List<Set<TableId>> cyclicComponents = new ArrayList<>();
            for (Set<TableId> set : scc.stronglyConnectedSets()) {
                if (set.size() > 1) {
                    cyclicComponents.add(set);
                }
            }
            if (cyclicComponents.isEmpty()) {
                return;
            }

            // Sort disjoint strongly connected components deterministically by min TableId and break
            // one nullable edge per component in the same pass (2 passes instead of K+1 for K disjoint cycles)
            cyclicComponents.sort(Comparator.comparing(c -> Collections.min(c)));
            for (Set<TableId> cycle : cyclicComponents) {
                ForeignKeyDef nullableEdgeToDefer = findNullableCycleEdge(cycle, schema, activeFksByTable);
                if (nullableEdgeToDefer == null) {
                    throw new IllegalStateException(
                            "Unbreakable cyclic foreign key dependency among tables " + cycle
                                    + ": at least one FK edge in the cycle must be nullable.");
                }

                // Defer this nullable FK to post-insert UPDATE and remove the graph edge
                TableId child = nullableEdgeToDefer.sourceTable();
                activeFksByTable.get(child).remove(nullableEdgeToDefer);
                deferredFksByTable.get(child).add(nullableEdgeToDefer);
                allDeferred.add(nullableEdgeToDefer);

                boolean stillHasOtherEdge = activeFksByTable.get(child).stream()
                        .anyMatch(fk -> fk.targetTable().equals(nullableEdgeToDefer.targetTable()));
                if (!stillHasOtherEdge) {
                    graph.removeEdge(nullableEdgeToDefer.targetTable(), child);
                }
            }
        }
    }

    private ForeignKeyDef findNullableCycleEdge(
            Set<TableId> cycle,
            SchemaModel schema,
            Map<TableId, List<ForeignKeyDef>> activeFksByTable
    ) {
        List<TableId> sortedCycle = cycle.stream().sorted().toList();
        for (TableId child : sortedCycle) {
            TableDef table = schema.requireTable(child);
            for (ForeignKeyDef fk : activeFksByTable.getOrDefault(child, List.of())) {
                if (cycle.contains(fk.targetTable()) && table.isForeignKeyNullable(fk)) {
                    return fk;
                }
            }
        }
        return null;
    }
}
