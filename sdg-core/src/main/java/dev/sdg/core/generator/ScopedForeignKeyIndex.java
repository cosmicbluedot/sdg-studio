package dev.sdg.core.generator;

import dev.sdg.core.config.ScopedForeignKeyConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.util.*;
import java.util.random.RandomGenerator;

/**
 * {@code O(1)} partitioned index for tenant-scoped / diamond-consistent ("same-owner") foreign keys.
 * <p>
 * Constructed once per child table (only when {@code scopedForeignKeys} is non-empty — zero cost
 * otherwise). Partitions each constrained FK's target parent pool by {@code matchColumn} so every
 * child row selects a same-owner parent in {@code O(1)} without scanning the parent pool.
 */
final class ScopedForeignKeyIndex {

    static final ScopedForeignKeyIndex EMPTY = new ScopedForeignKeyIndex(Map.of());

    private record IndexedScope(
            ScopedForeignKeyConfig config,
            List<Map<String, Object>> fullPool,
            Map<String, List<Map<String, Object>>> byOwnerKey
    ) {}

    private final Map<String, IndexedScope> scopesByFkKey;

    private ScopedForeignKeyIndex(Map<String, IndexedScope> scopesByFkKey) {
        this.scopesByFkKey = scopesByFkKey;
    }

    static ScopedForeignKeyIndex build(
            TablePlan tp,
            TableConfig tc,
            Map<TableId, List<Map<String, Object>>> parentPools
    ) {
        if (tc == null || tc.getScopedForeignKeys().isEmpty() || tp.activeForeignKeys().isEmpty()) {
            return EMPTY;
        }
        Map<String, IndexedScope> map = new HashMap<>();
        for (ScopedForeignKeyConfig sfk : tc.getScopedForeignKeys()) {
            ForeignKeyDef matchedFk = findMatchingFk(tp.activeForeignKeys(), sfk.getFkColumns());
            if (matchedFk == null) continue;

            List<Map<String, Object>> filteredPool = RowAssignmentPlanner.filterParentPool(
                    matchedFk, tc, parentPools.getOrDefault(matchedFk.targetTable(), List.of()));
            Map<String, List<Map<String, Object>>> partitioned = new HashMap<>();
            for (Map<String, Object> parentRow : filteredPool) {
                Object ownerVal = CaseInsensitiveRowView.getCI(parentRow, sfk.getMatchColumn());
                if (ownerVal != null) {
                    partitioned.computeIfAbsent(normalizeKey(ownerVal), _ -> new ArrayList<>()).add(parentRow);
                }
            }
            map.put(fkKey(matchedFk), new IndexedScope(sfk, filteredPool, partitioned));
        }
        return map.isEmpty() ? EMPTY : new ScopedForeignKeyIndex(map);
    }

    boolean isScoped(ForeignKeyDef fk) {
        return scopesByFkKey.containsKey(fkKey(fk));
    }

    /**
     * Resolves a same-owner parent row for {@code fk} in {@code O(1)} using the already-populated
     * {@code localColumn} value on {@code rowValues}. Returns {@code null} only if no match exists
     * and the configured {@link ScopedForeignKeyConfig.FallbackPolicy} permits NULL.
     */
    Map<String, Object> resolveScopedParent(
            TableDef table,
            ForeignKeyDef fk,
            TableConfig tc,
            Map<String, Object> rowValues,
            RandomGenerator rng
    ) {
        IndexedScope scope = scopesByFkKey.get(fkKey(fk));
        if (scope == null) return null;

        Object localOwner = CaseInsensitiveRowView.getCI(rowValues, scope.config().getLocalColumn());
        List<Map<String, Object>> candidates = (localOwner != null)
                ? scope.byOwnerKey().getOrDefault(normalizeKey(localOwner), List.of())
                : List.of();

        if (!candidates.isEmpty()) {
            return pickFromPool(candidates, tc, rng);
        }

        // No same-owner parent exists for this row's owner key — apply configured FallbackPolicy
        return switch (scope.config().getFallbackPolicy()) {
            case NULL_IF_NULLABLE -> {
                if (table.isForeignKeyNullable(fk)) {
                    yield null;
                }
                yield scope.fullPool().isEmpty() ? null : pickFromPool(scope.fullPool(), tc, rng);
            }
            case ANY_PARENT -> scope.fullPool().isEmpty() ? null : pickFromPool(scope.fullPool(), tc, rng);
            case ERROR -> throw new IllegalStateException(
                    "Scoped FK '" + scope.config().getName() + "' on " + table.id()
                            + ": no parent row in " + fk.targetTable() + " matches "
                            + scope.config().getMatchColumn() + " = " + localOwner);
        };
    }

    static ForeignKeyDef findMatchingFk(List<ForeignKeyDef> fks, List<String> fkCols) {
        if (fkCols == null || fkCols.isEmpty()) return null;
        for (ForeignKeyDef fk : fks) {
            if (fk.sourceColumns().size() == fkCols.size()) {
                boolean allMatch = true;
                for (int i = 0; i < fkCols.size(); i++) {
                    if (!fk.sourceColumns().get(i).equalsIgnoreCase(fkCols.get(i))) {
                        allMatch = false;
                        break;
                    }
                }
                if (allMatch) return fk;
            }
        }
        return null;
    }

    private static Map<String, Object> pickFromPool(
            List<Map<String, Object>> pool, TableConfig tc, RandomGenerator rng
    ) {
        if (pool.size() == 1) return pool.getFirst();
        int idx = (tc != null && "ZIPF".equalsIgnoreCase(tc.getFkDistribution()))
                ? Math.min(pool.size() - 1, (int) Math.floor(Math.pow(rng.nextDouble(), 2.2) * pool.size()))
                : rng.nextInt(pool.size());
        return pool.get(idx);
    }

    private static String fkKey(ForeignKeyDef fk) {
        return fk.targetTable().canonicalKey() + "::" + String.join(",", fk.sourceColumns()).toUpperCase(Locale.ROOT);
    }

    static String normalizeKey(Object val) {
        return String.valueOf(val).trim();
    }
}
