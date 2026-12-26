package dev.sdg.core.generator;

import dev.sdg.core.config.TableConfig;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.util.*;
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
            map.put(fk, filterParentPool(fk, tc, full));
        }
        return map;
    }

    static List<Map<String, Object>> filterParentPool(
            ForeignKeyDef fk, TableConfig tc, List<Map<String, Object>> fullPool
    ) {
        if (tc == null || tc.getFilteredForeignKeys().isEmpty() || fullPool.isEmpty()) return fullPool;
        for (TableConfig.FilteredForeignKeyConfig ffk : tc.getFilteredForeignKeys()) {
            if (matchesColumns(fk.sourceColumns(), ffk.getFkColumns())) {
                Set<String> allowed = new HashSet<>();
                for (String v : ffk.getParentAllowedValues()) allowed.add(v.toUpperCase(Locale.ROOT));
                if (fullPool instanceof ParentRowPool prp) {
                    int colIdx = prp.columnIndex(ffk.getParentFilterColumn());
                    int n = prp.size();
                    int[] matched = new int[n];
                    int m = 0;
                    for (int i = 0; i < n; i++) {
                        Object val = colIdx >= 0
                                ? prp.getValue(i, colIdx)
                                : CaseInsensitiveRowView.getCI(prp.get(i), ffk.getParentFilterColumn());
                        if (val != null && allowed.contains(val.toString().toUpperCase(Locale.ROOT))) {
                            matched[m++] = i;
                        }
                    }
                    if (m > 0) {
                        return new FilteredParentRowPool(prp, Arrays.copyOf(matched, m));
                    }
                } else {
                    List<Map<String, Object>> filtered = fullPool.stream()
                            .filter(row -> {
                                Object val = CaseInsensitiveRowView.getCI(row, ffk.getParentFilterColumn());
                                return val != null && allowed.contains(val.toString().toUpperCase(Locale.ROOT));
                            })
                            .toList();
                    if (!filtered.isEmpty()) return filtered;
                }
            }
        }
        return fullPool;
    }

    static int originalOrdinal(List<Map<String, Object>> parentPool, int p) {
        return (parentPool instanceof FilteredParentRowPool fp) ? fp.originalIndex(p) : p;
    }

    private static boolean matchesColumns(List<String> a, List<String> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).equalsIgnoreCase(b.get(i))) return false;
        }
        return true;
    }

    static final class FilteredParentRowPool extends AbstractList<Map<String, Object>>
            implements RandomAccess, ParentRowPool {
        private final ParentRowPool delegate;
        private final int[] originalIndices;

        FilteredParentRowPool(ParentRowPool delegate, int[] originalIndices) {
            this.delegate = delegate;
            this.originalIndices = originalIndices;
        }

        int originalIndex(int index) { return originalIndices[index]; }

        @Override public int size() { return originalIndices.length; }
        @Override public Map<String, Object> get(int index) { return delegate.get(originalIndices[index]); }
        @Override public int columnIndex(String name) { return delegate.columnIndex(name); }
        @Override public Object getValue(int rowIndex, int colIndex) { return delegate.getValue(originalIndices[rowIndex], colIndex); }
        @Override public int[] mapLayoutIndices(TableColumnLayout layout) { return delegate.mapLayoutIndices(layout); }
        @Override public long getLineageUid(int rowIndex) { return delegate.getLineageUid(originalIndices[rowIndex]); }
        @Override public void addProjected(IndexedRow row, int[] layoutIndices) { throw new UnsupportedOperationException(); }
        @Override public void addProjected(IndexedRow row, int[] layoutIndices, long lineageUid) { throw new UnsupportedOperationException(); }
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

    static int populateScopedFk(
            TableExecutionContext ctx,
            TableExecutionContext.CompiledFkPlan plan,
            IndexedRow rowValues,
            ParentContext interimCtx,
            ParentContext.Builder parentCtxBuilder
    ) {
        ScopedForeignKeyIndex.ScopedPick picked = ctx.scopedFkIndex.resolveScopedParentWithOrdinal(
                ctx.table, plan.fk, ctx.tc, rowValues, interimCtx, ctx.rowRng);
        if (picked == null) {
            clearFkColumns(plan, rowValues);
            return -1;
        }
        Map<String, Object> chosenParent = picked.row();
        for (int c = 0; c < plan.srcColIndices.length; c++) {
            Object val = CaseInsensitiveRowView.getCI(chosenParent, plan.targetColNames[c]);
            if (plan.srcColIndices[c] >= 0) rowValues.putByIndex(plan.srcColIndices[c], val);
            else rowValues.put(plan.srcColNames[c], val);
        }
        if (parentCtxBuilder != null) {
            parentCtxBuilder.registerFkParent(plan.fk, chosenParent);
        }
        return picked.ordinal();
    }

    static void populatePolymorphicFk(
            TableDef table,
            TableConfig.PolymorphicForeignKeyConfig pfk,
            Map<TableId, List<Map<String, Object>>> parentPools,
            RandomGenerator rng,
            Map<String, Object> rowValues
    ) {
        populatePolymorphicFk(table, pfk, parentPools, PolymorphicFkIndex.EMPTY, ParentContext.EMPTY, rng, rowValues);
    }

    static void populatePolymorphicFk(
            TableDef table,
            TableConfig.PolymorphicForeignKeyConfig pfk,
            Map<TableId, List<Map<String, Object>>> parentPools,
            PolymorphicFkIndex polyIndex,
            ParentContext parentCtx,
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

        String discCol = TableGenerationPlanner.canonicalName(table, pfk.getDiscriminatorColumn());
        String tgtCol = TableGenerationPlanner.canonicalName(table, pfk.getTargetColumn());
        Object existingDisc = CaseInsensitiveRowView.getCI(rowValues, discCol);
        Map.Entry<String, TableConfig.PolymorphicTarget> chosen = null;
        if (existingDisc != null) {
            String discStr = existingDisc.toString().trim();
            for (Map.Entry<String, TableConfig.PolymorphicTarget> e : available) {
                if (e.getKey().equalsIgnoreCase(discStr)) {
                    chosen = e;
                    break;
                }
            }
        }
        if (chosen == null) {
            chosen = pickWeightedTarget(available, pfk.getWeights(), rng);
        }

        TableId targetId = TableId.parse(chosen.getValue().getTable(), table.id().dataSource(), table.id().schema());
        List<Map<String, Object>> pool = parentPools.get(targetId);

        Map<String, Object> parentRow = null;
        if (pfk.getMatchColumn() != null && !pfk.getMatchColumn().isBlank()
                && pfk.getLocalColumn() != null && !pfk.getLocalColumn().isBlank()
                && polyIndex != null && !polyIndex.isEmpty()) {
            String localRef = pfk.getLocalColumn().trim();
            Object localOwner = (localRef.toLowerCase(Locale.ROOT).startsWith("parent.")
                    || localRef.toLowerCase(Locale.ROOT).startsWith("fk."))
                    ? (parentCtx != null ? parentCtx.resolvePath(localRef) : null)
                    : CaseInsensitiveRowView.getCI(rowValues, localRef);
            int[] matching = polyIndex.matchingIndices(targetId, pfk.getMatchColumn(), localOwner);
            if (matching != null && matching.length > 0) {
                parentRow = pool.get(matching[rng.nextInt(matching.length)]);
            } else if (table.findColumn(tgtCol).map(c -> c.nullable()).orElse(false)) {
                rowValues.put(discCol, chosen.getKey());
                rowValues.put(tgtCol, null);
                return;
            }
        }
        if (parentRow == null) {
            parentRow = pool.get(rng.nextInt(pool.size()));
        }

        rowValues.put(discCol, chosen.getKey());
        rowValues.put(tgtCol, CaseInsensitiveRowView.getCI(parentRow, chosen.getValue().getColumn()));
    }

    private static Map.Entry<String, TableConfig.PolymorphicTarget> pickWeightedTarget(
            List<Map.Entry<String, TableConfig.PolymorphicTarget>> available,
            Map<String, Integer> weights,
            RandomGenerator rng
    ) {
        if (weights == null || weights.isEmpty() || available.size() == 1) {
            return available.get(rng.nextInt(available.size()));
        }
        int[] effWeights = new int[available.size()];
        int total = 0;
        for (int i = 0; i < available.size(); i++) {
            String key = available.get(i).getKey();
            Integer w = weights.get(key);
            if (w == null) {
                for (Map.Entry<String, Integer> we : weights.entrySet()) {
                    if (we.getKey() != null && we.getKey().equalsIgnoreCase(key)) {
                        w = we.getValue();
                        break;
                    }
                }
            }
            int v = (w != null && w > 0) ? w : 0;
            effWeights[i] = v;
            total += v;
        }
        if (total <= 0) {
            return available.get(rng.nextInt(available.size()));
        }
        int roll = rng.nextInt(total);
        int running = 0;
        for (int i = 0; i < available.size(); i++) {
            running += effWeights[i];
            if (roll < running) return available.get(i);
        }
        return available.getFirst();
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

    static void populateAllFast(
            TableExecutionContext ctx,
            RowAssignmentPlanner.RowAssignment assignment,
            CounterRng rng,
            IndexedRow rowValues
    ) {
        TableExecutionContext.CompiledFkPlan[] plans = ctx.activeFkPlans;
        for (int i = 0; i < plans.length; i++) {
            populateCompiledFkOrdinal(ctx.table, plans[i], assignment, rng, rowValues);
        }
    }

    static int populateCompiledFkOrdinal(
            TableDef table,
            TableExecutionContext.CompiledFkPlan plan,
            RowAssignmentPlanner.RowAssignment assignment,
            CounterRng rng,
            IndexedRow rowValues
    ) {
        if (assignment != null && assignment.drivingFk() != null
                && assignment.drivingFk().equals(plan.fk) && assignment.drivingParentRow() != null) {
            Map<String, Object> driving = assignment.drivingParentRow();
            for (int i = 0; i < plan.srcColIndices.length; i++) {
                Object val = CaseInsensitiveRowView.getCI(driving, plan.targetColNames[i]);
                if (plan.srcColIndices[i] >= 0) rowValues.putByIndex(plan.srcColIndices[i], val);
                else rowValues.put(plan.srcColNames[i], val);
            }
            return assignment.drivingParentOrdinal();
        }
        List<Map<String, Object>> pool = plan.targetPool;
        int poolSize = pool.size();
        if (poolSize == 0) {
            if (plan.nullable) {
                clearFkColumns(plan, rowValues);
                return -1;
            }
            throw new IllegalStateException("Parent pool empty for FK " + plan.fk.name()
                    + " (" + table.id() + " -> " + plan.fk.targetTable() + ")");
        }
        int pickedIdx = (plan.zipf && poolSize > 1)
                ? Math.min(poolSize - 1, (int) Math.floor(Math.pow(rng.nextDouble(), 2.2) * poolSize))
                : rng.nextInt(poolSize);

        if (plan.columnarPool != null) {
            for (int i = 0; i < plan.srcColIndices.length; i++) {
                Object val = plan.columnarPool.getValue(pickedIdx, plan.columnarTargetIndices[i]);
                if (plan.srcColIndices[i] >= 0) rowValues.putByIndex(plan.srcColIndices[i], val);
                else rowValues.put(plan.srcColNames[i], val);
            }
            return pickedIdx;
        }
        Map<String, Object> chosenParent = pool.get(pickedIdx);
        for (int i = 0; i < plan.srcColIndices.length; i++) {
            Object val = CaseInsensitiveRowView.getCI(chosenParent, plan.targetColNames[i]);
            if (plan.srcColIndices[i] >= 0) rowValues.putByIndex(plan.srcColIndices[i], val);
            else rowValues.put(plan.srcColNames[i], val);
        }
        return pickedIdx;
    }

    static Map<String, Object> populateCompiledFk(
            TableDef table,
            TableExecutionContext.CompiledFkPlan plan,
            RowAssignmentPlanner.RowAssignment assignment,
            RandomGenerator rng,
            IndexedRow rowValues,
            boolean needParentRowObject
    ) {
        if (rng instanceof CounterRng cr) {
            int pickedIdx = populateCompiledFkOrdinal(table, plan, assignment, cr, rowValues);
            if (!needParentRowObject || pickedIdx < 0) return null;
            if (assignment != null && assignment.drivingFk() != null
                    && assignment.drivingFk().equals(plan.fk) && assignment.drivingParentRow() != null) {
                return assignment.drivingParentRow();
            }
            return pickedIdx < plan.targetPool.size() ? plan.targetPool.get(pickedIdx) : null;
        }
        return populateForeignKey(table, plan.fk, null, assignment, Map.of(), Map.of(plan.fk, plan.targetPool), rng, rowValues);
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
