package dev.sdg.core.generator;

import dev.sdg.core.config.TableConfig;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;

/**
 * Populates standard, filtered, polymorphic, and self-referencing foreign key columns during
 * {@link RowGenerationPipeline} execution with per-table precomputed filtered parent pools.
 */
final class ForeignKeyRowPopulator {

    private ForeignKeyRowPopulator() {}

    static Map<ForeignKeyDef, List<Map<String, Object>>> precomputeFilteredFkPools(
            TablePlan tp,
            TableConfig tc,
            Map<TableId, List<Map<String, Object>>> parentPools
    ) {
        if (tc == null || tc.getFilteredForeignKeys().isEmpty()) {
            return Map.of();
        }
        Map<ForeignKeyDef, List<Map<String, Object>>> map = new HashMap<>(tp.activeForeignKeys().size() * 2);
        for (ForeignKeyDef fk : tp.activeForeignKeys()) {
            List<Map<String, Object>> full = parentPools.getOrDefault(fk.targetTable(), List.of());
            map.put(fk, RowAssignmentPlanner.filterParentPool(fk, tc, full));
        }
        return map;
    }

    static Map<String, Object> populateForeignKey(
            TableDef table,
            ForeignKeyDef fk,
            TableConfig tc,
            RowAssignmentPlanner.RowAssignment assignment,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<ForeignKeyDef, List<Map<String, Object>>> filteredFkPools,
            RandomGenerator rng,
            Map<String, Object> rowValues
    ) {
        Map<String, Object> chosenParent;
        if (assignment != null && assignment.drivingFk() != null && assignment.drivingFk().equals(fk)
                && assignment.drivingParentRow() != null) {
            chosenParent = assignment.drivingParentRow();
        } else {
            List<Map<String, Object>> pool = filteredFkPools.containsKey(fk)
                    ? filteredFkPools.get(fk)
                    : parentPools.getOrDefault(fk.targetTable(), List.of());
            if (pool.isEmpty()) {
                if (table.isForeignKeyNullable(fk)) {
                    for (String col : fk.sourceColumns()) {
                        rowValues.put(TableGenerationPlanner.canonicalName(table, col), null);
                    }
                    return null;
                }
                throw new IllegalStateException("Parent pool empty for FK " + fk.name()
                        + " (" + table.id() + " -> " + fk.targetTable() + ")");
            }
            int pickedIdx = (tc != null && "ZIPF".equalsIgnoreCase(tc.getFkDistribution()) && pool.size() > 1)
                    ? Math.min(pool.size() - 1, (int) Math.floor(Math.pow(rng.nextDouble(), 2.2) * pool.size()))
                    : rng.nextInt(pool.size());
            chosenParent = pool.get(pickedIdx);
        }

        for (int i = 0; i < fk.sourceColumns().size(); i++) {
            String srcCol = TableGenerationPlanner.canonicalName(table, fk.sourceColumns().get(i));
            rowValues.put(srcCol, CaseInsensitiveRowView.getCI(chosenParent, fk.targetColumns().get(i)));
        }
        return chosenParent;
    }

    static void populatePolymorphicFk(
            TableDef table,
            TableConfig.PolymorphicForeignKeyConfig pfk,
            Map<TableId, List<Map<String, Object>>> parentPools,
            RandomGenerator rng,
            Map<String, Object> rowValues
    ) {
        List<Map.Entry<String, TableConfig.PolymorphicTarget>> available = new ArrayList<>();
        for (Map.Entry<String, TableConfig.PolymorphicTarget> entry : pfk.getTargets().entrySet()) {
            TableId targetId = TableId.parse(entry.getValue().getTable(), table.id().dataSource(), table.id().schema());
            if (!parentPools.getOrDefault(targetId, List.of()).isEmpty()) {
                available.add(entry);
            }
        }
        if (available.isEmpty()) return;

        Map.Entry<String, TableConfig.PolymorphicTarget> chosen = available.get(rng.nextInt(available.size()));
        TableId targetId = TableId.parse(chosen.getValue().getTable(), table.id().dataSource(), table.id().schema());
        List<Map<String, Object>> pool = parentPools.get(targetId);
        Map<String, Object> parentRow = pool.get(rng.nextInt(pool.size()));

        rowValues.put(TableGenerationPlanner.canonicalName(table, pfk.getDiscriminatorColumn()), chosen.getKey());
        rowValues.put(TableGenerationPlanner.canonicalName(table, pfk.getTargetColumn()),
                CaseInsensitiveRowView.getCI(parentRow, chosen.getValue().getColumn()));
    }

    static int populateSelfRefFk(
            TableDef table,
            ForeignKeyDef selfFk,
            List<Map<String, Object>> ownPool,
            SelfReferenceHierarchyTracker hierarchyTracker,
            int rowIndex,
            RandomGenerator rng,
            Map<String, Object> rowValues
    ) {
        boolean nullable = table.isForeignKeyNullable(selfFk);
        int parentIdx = hierarchyTracker.pickParentIndex(rowIndex, nullable, rng);
        if (parentIdx < 0 || parentIdx >= ownPool.size()) {
            if (nullable) {
                for (String col : selfFk.sourceColumns()) {
                    rowValues.put(TableGenerationPlanner.canonicalName(table, col), null);
                }
            }
            return -1;
        }
        Map<String, Object> parentRow = ownPool.get(parentIdx);
        for (int i = 0; i < selfFk.sourceColumns().size(); i++) {
            String canonical = TableGenerationPlanner.canonicalName(table, selfFk.sourceColumns().get(i));
            rowValues.put(canonical, CaseInsensitiveRowView.getCI(parentRow, selfFk.targetColumns().get(i)));
        }
        return parentIdx;
    }

    static Map<String, Object> populateCompiledFk(
            TableDef table,
            TableExecutionContext.CompiledFkPlan plan,
            RowAssignmentPlanner.RowAssignment assignment,
            RandomGenerator rng,
            IndexedRow rowValues,
            boolean needParentRowObject
    ) {
        if (assignment != null && assignment.drivingFk() != null
                && assignment.drivingFk().equals(plan.fk) && assignment.drivingParentRow() != null) {
            Map<String, Object> driving = assignment.drivingParentRow();
            for (int i = 0; i < plan.srcColIndices.length; i++) {
                Object val = CaseInsensitiveRowView.getCI(driving, plan.targetColNames[i]);
                if (plan.srcColIndices[i] >= 0) rowValues.putByIndex(plan.srcColIndices[i], val);
                else rowValues.put(plan.srcColNames[i], val);
            }
            return driving;
        }
        List<Map<String, Object>> pool = plan.targetPool;
        int poolSize = pool.size();
        if (poolSize == 0) {
            if (plan.nullable) {
                clearFkColumns(plan, rowValues);
                return null;
            }
            throw new IllegalStateException("Parent pool empty for FK " + plan.fk.name()
                    + " (" + table.id() + " -> " + plan.fk.targetTable() + ")");
        }
        int pickedIdx = (plan.zipf && poolSize > 1)
                ? Math.min(poolSize - 1, (int) Math.floor(Math.pow(rng.nextDouble(), 2.2) * poolSize))
                : rng.nextInt(poolSize);

        if (!needParentRowObject && plan.columnarPool != null) {
            for (int i = 0; i < plan.srcColIndices.length; i++) {
                Object val = plan.columnarPool.getValue(pickedIdx, plan.columnarTargetIndices[i]);
                if (plan.srcColIndices[i] >= 0) rowValues.putByIndex(plan.srcColIndices[i], val);
                else rowValues.put(plan.srcColNames[i], val);
            }
            return null;
        }
        Map<String, Object> chosenParent = pool.get(pickedIdx);
        for (int i = 0; i < plan.srcColIndices.length; i++) {
            Object val = CaseInsensitiveRowView.getCI(chosenParent, plan.targetColNames[i]);
            if (plan.srcColIndices[i] >= 0) rowValues.putByIndex(plan.srcColIndices[i], val);
            else rowValues.put(plan.srcColNames[i], val);
        }
        return chosenParent;
    }

    static void clearFkColumns(TableExecutionContext.CompiledFkPlan plan, IndexedRow rowValues) {
        for (int i = 0; i < plan.srcColIndices.length; i++) {
            if (plan.srcColIndices[i] >= 0) rowValues.putByIndex(plan.srcColIndices[i], null);
            else rowValues.put(plan.srcColNames[i], null);
        }
    }

    static boolean isFkSuppressedByXor(
            TableExecutionContext.CompiledFkPlan plan, ExclusiveGroupEnforcer.Selection xorSelection
    ) {
        if (!plan.nullable || xorSelection.suppressedColumnsUpper().isEmpty()) {
            return false;
        }
        for (int i = 0; i < plan.srcColNames.length; i++) {
            if (xorSelection.isSuppressed(plan.srcColNames[i])) return true;
        }
        return false;
    }
}
