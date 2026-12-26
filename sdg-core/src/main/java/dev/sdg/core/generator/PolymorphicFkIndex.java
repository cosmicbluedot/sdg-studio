package dev.sdg.core.generator;

import dev.sdg.core.config.TableConfig;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code O(1)} pre-indexed lookup maps {@code Map<TargetKey, int[]>} built once per
 * {@code (targetTable, matchColumn)} for tenant-scoped polymorphic foreign keys.
 */
final class PolymorphicFkIndex {

    static final PolymorphicFkIndex EMPTY = new PolymorphicFkIndex(Map.of());

    private final Map<String, Map<String, int[]>> indexByTargetAndMatch;

    private PolymorphicFkIndex(Map<String, Map<String, int[]>> indexByTargetAndMatch) {
        this.indexByTargetAndMatch = indexByTargetAndMatch;
    }

    static PolymorphicFkIndex build(
            TableDef table,
            TableConfig tc,
            Map<TableId, List<Map<String, Object>>> parentPools
    ) {
        if (tc == null || tc.getPolymorphicForeignKeys().isEmpty()) {
            return EMPTY;
        }
        Map<String, Map<String, int[]>> map = new HashMap<>();
        for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
            if (pfk == null || pfk.getMatchColumn() == null || pfk.getMatchColumn().isBlank()
                    || pfk.getLocalColumn() == null || pfk.getLocalColumn().isBlank()) {
                continue;
            }
            String matchCol = pfk.getMatchColumn().trim();
            for (TableConfig.PolymorphicTarget pt : pfk.getTargets().values()) {
                if (pt == null || pt.getTable() == null) continue;
                TableId targetId = TableId.parse(pt.getTable(), table.id().dataSource(), table.id().schema());
                String key = cacheKey(targetId, matchCol);
                if (map.containsKey(key)) continue;
                List<Map<String, Object>> pool = parentPools.getOrDefault(targetId, List.of());
                if (pool.isEmpty()) continue;

                Map<String, List<Integer>> buckets = new HashMap<>();
                for (int i = 0; i < pool.size(); i++) {
                    Object v = CaseInsensitiveRowView.getCI(pool.get(i), matchCol);
                    if (v != null) {
                        buckets.computeIfAbsent(ScopedForeignKeyIndex.normalizeKey(v), _ -> new ArrayList<>()).add(i);
                    }
                }
                Map<String, int[]> packed = HashMap.newHashMap(buckets.size());
                for (Map.Entry<String, List<Integer>> e : buckets.entrySet()) {
                    List<Integer> list = e.getValue();
                    int[] arr = new int[list.size()];
                    for (int j = 0; j < list.size(); j++) arr[j] = list.get(j);
                    packed.put(e.getKey(), arr);
                }
                map.put(key, packed);
            }
        }
        return map.isEmpty() ? EMPTY : new PolymorphicFkIndex(map);
    }

    boolean isEmpty() {
        return indexByTargetAndMatch.isEmpty();
    }

    int[] matchingIndices(TableId targetId, String matchColumn, Object localOwnerValue) {
        if (targetId == null || matchColumn == null || localOwnerValue == null || indexByTargetAndMatch.isEmpty()) {
            return null;
        }
        Map<String, int[]> byKey = indexByTargetAndMatch.get(cacheKey(targetId, matchColumn.trim()));
        if (byKey == null) return null;
        return byKey.get(ScopedForeignKeyIndex.normalizeKey(localOwnerValue));
    }

    private static String cacheKey(TableId targetId, String matchColumn) {
        return targetId.canonicalKey() + "::" + matchColumn.toUpperCase(Locale.ROOT);
    }
}
