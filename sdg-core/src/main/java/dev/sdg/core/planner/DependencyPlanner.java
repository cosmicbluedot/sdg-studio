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

        // 4. Topological sort (deterministic tie-breaking by canonical TableId)
        TopologicalOrderIterator<TableId, DefaultEdge> topo = new TopologicalOrderIterator<>(graph, Comparator.naturalOrder());
        List<TablePlan> insertOrder = new ArrayList<>();

        while (topo.hasNext()) {
            TableId tableId = topo.next();
            TableDef table = schema.requireTable(tableId);
            TableConfig tc = config.findTableConfig(tableId).orElse(null);
            TableMode mode = tc != null ? tc.getMode() : TableMode.GENERATE;
            int rows = (tc != null && tc.getRows() != null) ? tc.getRows() : config.getDefaultRows();
            if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB || mode == TableMode.SEED_FILE) {
                rows = 0;
            }
            insertOrder.add(new TablePlan(
                    table,
                    mode,
                    rows,
                    List.copyOf(activeFksByTable.getOrDefault(tableId, List.of())),
                    List.copyOf(selfRefsByTable.getOrDefault(tableId, List.of())),
                    List.copyOf(deferredFksByTable.getOrDefault(tableId, List.of()))
            ));
        }

        List<TableId> deleteOrder = GenerationPlan.reverseOf(insertOrder);
        return new GenerationPlan(insertOrder, deleteOrder, allDeferred);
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
            List<Set<TableId>> cyclicComponents = scc.stronglyConnectedSets().stream()
                    .filter(set -> set.size() > 1)
                    .toList();
            if (cyclicComponents.isEmpty()) {
                return;
            }

            Set<TableId> cycle = cyclicComponents.getFirst();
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
