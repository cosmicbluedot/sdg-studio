package dev.sdg.core.generator;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;

import java.util.*;

/**
 * O(1)-memory parent-row pool for single-column sequential {@code INTEGER}/{@code BIGINT} primary
 * keys (e.g., 100M+ parent rows represented in 64 bytes instead of 800 MB).
 *
 * <p>Dynamically verifies every appended key against the inferred arithmetic progression
 * ({@code first + i * step}). If any retry, edge-case injection, null, or non-monotonic key breaks
 * the progression, seamlessly spills all prior and subsequent rows into an internal
 * {@link ColumnarRowPool} with zero semantic change.</p>
 */
final class VirtualSequencePool extends AbstractList<Map<String, Object>> implements RandomAccess, ParentRowPool {

    private final TableDef table;
    private final String columnName;
    private final String columnNameLower;
    private final boolean longType;

    private boolean virtualMode = true;
    private long first;
    private long step;
    private int count;
    private ColumnarRowPool spilled;

    VirtualSequencePool(TableDef table, ColumnDef pkColumn) {
        this.table = table;
        this.columnName = pkColumn.name();
        this.columnNameLower = this.columnName.toLowerCase(Locale.ROOT);
        this.longType = pkColumn.logicalType() == LogicalType.BIGINT;
    }

    static boolean isEligible(TableDef table, Collection<String> retainedColumns, boolean hasSelfRefFks) {
        if (hasSelfRefFks || table == null || retainedColumns == null || retainedColumns.size() != 1) {
            return false;
        }
        String onlyCol = retainedColumns.iterator().next();
        Optional<ColumnDef> def = table.findColumn(onlyCol);
        if (def.isEmpty()) return false;
        LogicalType lt = def.get().logicalType();
        return lt == LogicalType.INTEGER || lt == LogicalType.BIGINT;
    }

    boolean isVirtual() {
        return virtualMode;
    }

    @Override
    public int columnIndex(String name) {
        if (name == null) return -1;
        if (!virtualMode) return spilled.columnIndex(name);
        return (columnName.equals(name) || columnNameLower.equals(name.toLowerCase(Locale.ROOT))) ? 0 : -1;
    }

    @Override
    public Object getValue(int rowIndex, int colIndex) {
        if (!virtualMode) {
            return spilled.getValue(rowIndex, colIndex);
        }
        if (colIndex != 0) return null;
        return valueAtVirtual(rowIndex);
    }

    @Override
    public int[] mapLayoutIndices(TableColumnLayout layout) {
        return new int[]{layout.indexOf(columnName)};
    }

    @Override
    public void addProjected(IndexedRow row, int[] layoutIndices) {
        if (!virtualMode) {
            spilled.addProjected(row, layoutIndices);
            return;
        }
        int srcIdx = layoutIndices[0];
        Object val = srcIdx >= 0 ? row.getByIndex(srcIdx) : row.getIgnoreCase(columnName);
        if (!tryAppendVirtual(val)) {
            spillAndAppend(val);
        }
    }

    @Override
    public boolean add(Map<String, Object> row) {
        if (!virtualMode) {
            return spilled.add(row);
        }
        Object val = row != null ? CaseInsensitiveRowView.getCI(row, columnName) : null;
        if (!tryAppendVirtual(val)) {
            spillAndAppend(val);
        }
        return true;
    }

    @Override
    public Map<String, Object> get(int index) {
        if (!virtualMode) {
            return spilled.get(index);
        }
        if (index < 0 || index >= count) {
            throw new IndexOutOfBoundsException("Row index " + index + " out of bounds for size " + count);
        }
        return new VirtualRowView(valueAtVirtual(index));
    }

    @Override
    public int size() {
        return virtualMode ? count : spilled.size();
    }

    private Object valueAtVirtual(int rowIndex) {
        long v = first + (rowIndex * step);
        if (longType) {
            return Long.valueOf(v);
        }
        return Integer.valueOf((int) v);
    }

    private boolean tryAppendVirtual(Object val) {
        if (val == null) return false;
        long v;
        if (longType) {
            if (!(val instanceof Long l)) return false;
            v = l;
        } else {
            if (!(val instanceof Integer i)) return false;
            v = i;
        }
        if (count == 0) {
            first = v;
            step = 1L;
            count = 1;
            return true;
        }
        if (count == 1) {
            step = v - first;
            count = 2;
            return true;
        }
        long expected = first + (count * step);
        if (v == expected) {
            count++;
            return true;
        }
        return false;
    }

    private void spillAndAppend(Object failingValue) {
        ColumnarRowPool pool = new ColumnarRowPool(table, List.of(columnName));
        for (int i = 0; i < count; i++) {
            pool.add(Collections.singletonMap(columnName, valueAtVirtual(i)));
        }
        pool.add(Collections.singletonMap(columnName, failingValue));
        this.spilled = pool;
        this.virtualMode = false;
    }

    private final class VirtualRowView extends AbstractMap<String, Object> implements CaseInsensitiveLookup {
        private final Object value;

        VirtualRowView(Object value) {
            this.value = value;
        }

        @Override
        public int size() {
            return 1;
        }

        @Override
        public boolean containsKey(Object key) {
            return key instanceof String s && columnName.equals(s);
        }

        @Override
        public Object get(Object key) {
            return (key instanceof String s && columnName.equals(s)) ? value : null;
        }

        @Override
        public Object getIgnoreCase(String key) {
            return (key != null && (columnName.equals(key) || columnNameLower.equals(key.toLowerCase(Locale.ROOT))))
                    ? value : null;
        }

        @Override
        public boolean containsKeyIgnoreCase(String key) {
            return key != null && (columnName.equals(key) || columnNameLower.equals(key.toLowerCase(Locale.ROOT)));
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            return Collections.singleton(new SimpleImmutableEntry<>(columnName, value));
        }
    }
}
