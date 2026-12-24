package dev.sdg.core.generator;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable per-table column ordinal layout built once per table execution so hot-path row reads,
 * writes, uniqueness checks, SpEL evaluations, and quality accumulation index directly into a
 * flat {@code Object[]} instead of per-row {@link java.util.LinkedHashMap} buckets.
 */
final class TableColumnLayout {

    private final String[] names;
    private final Map<String, Integer> exactIndex;
    private final Map<String, Integer> lowerIndex;

    private TableColumnLayout(String[] names, Map<String, Integer> exactIndex, Map<String, Integer> lowerIndex) {
        this.names = names;
        this.exactIndex = exactIndex;
        this.lowerIndex = lowerIndex;
    }

    static TableColumnLayout forTable(TableDef table) {
        List<ColumnDef> cols = table.columns();
        int n = cols.size();
        String[] names = new String[n];
        Map<String, Integer> exact = HashMap.newHashMap(n);
        Map<String, Integer> lower = HashMap.newHashMap(n);
        for (int i = 0; i < n; i++) {
            String name = cols.get(i).name();
            names[i] = name;
            exact.put(name, i);
            lower.putIfAbsent(name.toLowerCase(Locale.ROOT), i);
        }
        return new TableColumnLayout(names, exact, lower);
    }

    int size() {
        return names.length;
    }

    String nameAt(int index) {
        return names[index];
    }

    int indexOf(String columnName) {
        if (columnName == null) return -1;
        Integer idx = exactIndex.get(columnName);
        if (idx != null) return idx;
        Integer lowIdx = lowerIndex.get(columnName.toLowerCase(Locale.ROOT));
        return lowIdx != null ? lowIdx : -1;
    }

    int exactIndexOf(String columnName) {
        if (columnName == null) return -1;
        Integer idx = exactIndex.get(columnName);
        return idx != null ? idx : -1;
    }
}
