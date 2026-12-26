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
    private static final int[] EMPTY_INTS = new int[0];

    record ScopedPick(int ordinal, Map<String, Object> row) {}

    record IndexedScope(
            ScopedForeignKeyConfig config,
            List<Map<String, Object>> fullPool,
            Map<String, List<Map<String, Object>>> byOwnerKey,
            Map<String, int[]> ordinalsByOwnerKey,
            String[] ownerKeysByOrdinal
    ) {}

    private final Map<ForeignKeyDef, IndexedScope> scopesByFk;

    private ScopedForeignKeyIndex(Map<ForeignKeyDef, IndexedScope> scopesByFk) {
        this.scopesByFk = scopesByFk;
    }

    static ScopedForeignKeyIndex build(
            TablePlan tp,
            TableConfig tc,
            Map<TableId, List<Map<String, Object>>> parentPools
    ) {
        return build(tp, tc, parentPools, Map.of());
    }

    static ScopedForeignKeyIndex build(
            TablePlan tp,
            TableConfig tc,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, TablePlan> plansById
    ) {
        if (tc == null || tc.getScopedForeignKeys().isEmpty() || tp.activeForeignKeys().isEmpty()) {
            return EMPTY;
        }
        Map<ForeignKeyDef, IndexedScope> map = new HashMap<>();
        for (ScopedForeignKeyConfig sfk : tc.getScopedForeignKeys()) {
            ForeignKeyDef matchedFk = findMatchingFk(tp.activeForeignKeys(), sfk.getFkColumns());
            if (matchedFk == null) continue;

            List<Map<String, Object>> filteredPool = RowAssignmentPlanner.filterParentPool(
                    matchedFk, tc, parentPools.getOrDefault(matchedFk.targetTable(), List.of()));
            MultiHopPathResolver.CompiledMultiHopLookup multiMatch = null;
            String matchCol = sfk.getMatchColumn();
            if (matchCol != null && matchCol.indexOf('.') >= 0 && plansById != null && !plansById.isEmpty()) {
                TablePlan targetTp = plansById.get(matchedFk.targetTable());
                MultiHopPathResolver.ParsedChain chain = MultiHopPathResolver.parseChain(targetTp, null, matchCol, plansById);
                if (chain != null) {
                    multiMatch = MultiHopPathResolver.compileChain(chain, parentPools);
                }
            }
            Map<String, List<Map<String, Object>>> partitioned = new HashMap<>();
            Map<String, List<Integer>> ordLists = new HashMap<>();
            String[] ownerKeysByOrd = new String[filteredPool.size()];
            for (int ord = 0; ord < filteredPool.size(); ord++) {
                Map<String, Object> parentRow = filteredPool.get(ord);
                Object ownerVal = multiMatch != null
                        ? resolveMultiHopFromTargetRow(parentRow, multiMatch, plansById.get(matchedFk.targetTable()), matchCol)
                        : CaseInsensitiveRowView.getCI(parentRow, matchCol);
                if (ownerVal != null) {
                    String key = normalizeKey(ownerVal);
                    ownerKeysByOrd[ord] = key;
                    partitioned.computeIfAbsent(key, _ -> new ArrayList<>()).add(parentRow);
                    ordLists.computeIfAbsent(key, _ -> new ArrayList<>()).add(ord);
                }
            }
            Map<String, int[]> ordsByKey = HashMap.newHashMap(ordLists.size());
            for (Map.Entry<String, List<Integer>> e : ordLists.entrySet()) {
                List<Integer> list = e.getValue();
                int[] arr = new int[list.size()];
                for (int i = 0; i < list.size(); i++) arr[i] = list.get(i);
                ordsByKey.put(e.getKey(), arr);
            }
            map.put(matchedFk, new IndexedScope(sfk, filteredPool, partitioned, ordsByKey, ownerKeysByOrd));
        }
        return map.isEmpty() ? EMPTY : new ScopedForeignKeyIndex(map);
    }

    private static Object resolveMultiHopFromTargetRow(
            Map<String, Object> targetRow,
            MultiHopPathResolver.CompiledMultiHopLookup lookup,
            TablePlan targetTp,
            String matchPath
    ) {
        if (targetRow == null || lookup == null) return null;
        String key = MultiHopPathResolver.compositeKey(targetRow, lookup.firstFk().sourceColumns());
        if (key == null) return null;
        // Build lookup directly from first hop's target pool via targetRow's FK columns
        return lookup.valueByFirstTargetKey().get(key);
    }

    boolean isEmpty() {
        return scopesByFk.isEmpty();
    }

    boolean isScoped(ForeignKeyDef fk) {
        return !scopesByFk.isEmpty() && scopesByFk.containsKey(fk);
    }

    IndexedScope scopeFor(ForeignKeyDef fk) {
        return fk != null ? scopesByFk.get(fk) : null;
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
        return resolveScopedParent(table, fk, tc, rowValues, ParentContext.EMPTY, rng);
    }

    Map<String, Object> resolveScopedParent(
            TableDef table,
            ForeignKeyDef fk,
            TableConfig tc,
            Map<String, Object> rowValues,
            ParentContext parentCtx,
            RandomGenerator rng
    ) {
        ScopedPick pick = resolveScopedParentWithOrdinal(table, fk, tc, rowValues, parentCtx, rng);
        return pick != null ? pick.row() : null;
    }

    ScopedPick resolveScopedParentWithOrdinal(
            TableDef table,
            ForeignKeyDef fk,
            TableConfig tc,
            Map<String, Object> rowValues,
            ParentContext parentCtx,
            RandomGenerator rng
    ) {
        IndexedScope scope = scopesByFk.get(fk);
        if (scope == null) return null;

        String localRef = scope.config().getLocalColumn();
        Object localOwner = (localRef != null && (localRef.toLowerCase(Locale.ROOT).startsWith("parent.")
                || localRef.toLowerCase(Locale.ROOT).startsWith("fk.")))
                ? (parentCtx != null ? parentCtx.resolvePath(localRef.trim()) : null)
                : CaseInsensitiveRowView.getCI(rowValues, localRef);
        int[] candidateOrds = (localOwner != null)
                ? scope.ordinalsByOwnerKey().getOrDefault(normalizeKey(localOwner), EMPTY_INTS)
                : EMPTY_INTS;

        if (candidateOrds.length > 0) {
            int ord = pickOrdinal(candidateOrds, tc, rng);
            return new ScopedPick(ord, scope.fullPool().get(ord));
        }

        // No same-owner parent exists for this row's owner key — apply configured FallbackPolicy
        return switch (scope.config().getFallbackPolicy()) {
            case NULL_IF_NULLABLE -> {
                if (table.isForeignKeyNullable(fk) || scope.fullPool().isEmpty()) {
                    yield null;
                }
                int ord = pickOrdinal(scope.fullPool().size(), tc, rng);
                yield new ScopedPick(ord, scope.fullPool().get(ord));
            }
            case ANY_PARENT -> {
                if (scope.fullPool().isEmpty()) yield null;
                int ord = pickOrdinal(scope.fullPool().size(), tc, rng);
                yield new ScopedPick(ord, scope.fullPool().get(ord));
            }
            case ERROR -> throw new IllegalStateException(
                    "Scoped FK '" + scope.config().getName() + "' on " + table.id()
                            + ": no parent row in " + fk.targetTable() + " matches "
                            + scope.config().getMatchColumn() + " = " + localOwner);
        };
    }

    private static int pickOrdinal(int[] ordinals, TableConfig tc, RandomGenerator rng) {
        if (ordinals.length == 1) return ordinals[0];
        int idx = pickOrdinal(ordinals.length, tc, rng);
        return ordinals[idx];
    }

    private static int pickOrdinal(int size, TableConfig tc, RandomGenerator rng) {
        if (size <= 1) return 0;
        return (tc != null && "ZIPF".equalsIgnoreCase(tc.getFkDistribution()))
                ? Math.min(size - 1, (int) Math.floor(Math.pow(rng.nextDouble(), 2.2) * size))
                : rng.nextInt(size);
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

    static String normalizeKey(Object val) {
        return String.valueOf(val).trim();
    }
}
