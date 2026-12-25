package dev.sdg.core.planner;

import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableId;

import java.util.*;

/**
 * Complete dependency-ordered execution plan produced by {@link DependencyPlanner}.
 */
public record GenerationPlan(
        List<TablePlan> insertOrder,
        List<TableId> deleteOrder,
        List<ForeignKeyDef> deferredCycleUpdates,
        List<List<TablePlan>> components
) {
    public GenerationPlan(
            List<TablePlan> insertOrder,
            List<TableId> deleteOrder,
            List<ForeignKeyDef> deferredCycleUpdates
    ) {
        this(insertOrder, deleteOrder, deferredCycleUpdates,
                (insertOrder == null || insertOrder.isEmpty()) ? List.of() : List.of(List.copyOf(insertOrder)));
    }

    public GenerationPlan {
        insertOrder = List.copyOf(insertOrder);
        deleteOrder = List.copyOf(deleteOrder);
        deferredCycleUpdates = List.copyOf(deferredCycleUpdates);
        if (components == null || components.isEmpty()) {
            components = insertOrder.isEmpty() ? List.of() : List.of(insertOrder);
        } else {
            List<List<TablePlan>> copy = new ArrayList<>(components.size());
            for (List<TablePlan> c : components) {
                copy.add(List.copyOf(c));
            }
            components = List.copyOf(copy);
        }
    }

    /**
     * Groups {@link #insertOrder()} into topological execution waves so independent tables
     * within the same wave can execute concurrently without violating parent-before-child FK order.
     */
    public List<List<TablePlan>> executionWaves() {
        Map<TableId, Integer> depthByTable = new HashMap<>();
        Set<TableId> scoped = new HashSet<>();
        for (TablePlan tp : insertOrder) scoped.add(tp.table().id());

        int maxDepth = 0;
        for (TablePlan tp : insertOrder) {
            int depth = 0;
            TableId tid = tp.table().id();
            for (ForeignKeyDef fk : tp.table().foreignKeys()) {
                TableId parent = fk.targetTable();
                if (!parent.equals(tid) && scoped.contains(parent)) {
                    depth = Math.max(depth, depthByTable.getOrDefault(parent, 0) + 1);
                }
            }
            depthByTable.put(tid, depth);
            maxDepth = Math.max(maxDepth, depth);
        }

        List<List<TablePlan>> waves = new ArrayList<>();
        for (int i = 0; i <= maxDepth; i++) waves.add(new ArrayList<>());
        for (TablePlan tp : insertOrder) {
            waves.get(depthByTable.getOrDefault(tp.table().id(), 0)).add(tp);
        }
        return waves.stream().filter(w -> !w.isEmpty()).map(List::copyOf).toList();
    }

    public static List<TableId> reverseOf(List<TablePlan> plans) {
        List<TableId> reversed = new ArrayList<>();
        for (TablePlan tp : plans) {
            reversed.add(tp.table().id());
        }
        Collections.reverse(reversed);
        return reversed;
    }
}
