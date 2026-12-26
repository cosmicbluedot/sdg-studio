package dev.sdg.core.generator;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;

import java.util.*;

/**
 * Memory-compact, chunked columnar parent-row pool (4,096 rows per chunk) backed by typed primitive
 * arrays ({@code int[]}, {@code long[]}, {@code double[]}, {@code BitSet} booleans) with per-chunk
 * null bitsets and automatic promotion to {@code Object[]} if an unexpected runtime type appears.
 *
 * <p>Implements {@link List}{@code <Map<String, Object>>} and {@link RandomAccess} via lightweight
 * flyweight row views so existing planners, indexes, and copula runtimes remain 100% compatible
 * while avoiding per-row {@link HashMap} node allocations (typically 5–10× lower heap usage on
 * large parent pools).</p>
 */
public final class ColumnarRowPool extends AbstractList<Map<String, Object>> implements RandomAccess, ParentRowPool {

    public static final int CHUNK_SIZE = 4_096;

    enum Kind {
        INT, LONG, DOUBLE, BOOLEAN, OBJECT
    }

    private final String[] columnNames;
    private final Map<String, Integer> nameToIndex;
    private final Map<String, Integer> lowerNameToIndex;
    private final ColumnBuffer[] columns;
    private final List<long[]> lineageChunks = new ArrayList<>();
    private int rowCount;

    public ColumnarRowPool(TableDef table, Collection<String> retainedColumns) {
        List<String> ordered = new ArrayList<>(new LinkedHashSet<>(retainedColumns));
        this.columnNames = ordered.toArray(String[]::new);
        Map<String, Integer> idx = HashMap.newHashMap(Math.max(4, ordered.size()));
        Map<String, Integer> lowerIdx = HashMap.newHashMap(Math.max(4, ordered.size()));
        this.columns = new ColumnBuffer[ordered.size()];
        for (int i = 0; i < ordered.size(); i++) {
            String name = ordered.get(i);
            idx.put(name, i);
            lowerIdx.putIfAbsent(name.toLowerCase(Locale.ROOT), i);
            Kind initialKind = Kind.OBJECT;
            if (table != null) {
                Optional<ColumnDef> def = table.findColumn(name);
                if (def.isPresent()) {
                    initialKind = mapLogicalType(def.get().logicalType());
                }
            }
            this.columns[i] = new ColumnBuffer(initialKind);
        }
        this.nameToIndex = idx;
        this.lowerNameToIndex = lowerIdx;
    }

    private static Kind mapLogicalType(LogicalType lt) {
        if (lt == null) return Kind.OBJECT;
        return switch (lt) {
            case INTEGER -> Kind.INT;
            case BIGINT -> Kind.LONG;
            case DOUBLE -> Kind.DOUBLE;
            case BOOLEAN -> Kind.BOOLEAN;
            default -> Kind.OBJECT;
        };
    }

    /**
     * Appends a single row, extracting each retained column via {@link CaseInsensitiveRowView#getCI}.
     */
    @Override
    public boolean add(Map<String, Object> row) {
        addWithLineage(row, CounterRng.mix64(rowCount));
        return true;
    }

    void addWithLineage(Map<String, Object> row, long lineageUid) {
        int r = rowCount;
        int chunkIdx = r / CHUNK_SIZE;
        int offset = r % CHUNK_SIZE;
        if (offset == 0) {
            for (ColumnBuffer col : columns) {
                col.allocateChunk();
            }
            lineageChunks.add(new long[CHUNK_SIZE]);
        }
        for (int c = 0; c < columnNames.length; c++) {
            Object val = row != null ? CaseInsensitiveRowView.getCI(row, columnNames[c]) : null;
            columns[c].set(chunkIdx, offset, val, r);
        }
        lineageChunks.get(chunkIdx)[offset] = lineageUid;
        rowCount = r + 1;
    }

    /**
     * Appends a row directly by projecting {@code retainedColumns} from a full generated row
     * without allocating an intermediate {@link LinkedHashMap}.
     */
    public void addProjected(Map<String, Object> fullRow) {
        add(fullRow);
    }

    /**
     * Builds a mapping from this pool's column ordinals to a {@link TableColumnLayout}'s slot indices
     * so {@link #addProjected(IndexedRow, int[])} copies directly without hash lookups.
     */
    @Override
    public int[] mapLayoutIndices(TableColumnLayout layout) {
        int[] indices = new int[columnNames.length];
        for (int c = 0; c < columnNames.length; c++) {
            indices[c] = layout.indexOf(columnNames[c]);
        }
        return indices;
    }

    @Override
    public void addProjected(IndexedRow row, int[] layoutIndices) {
        addProjected(row, layoutIndices, CounterRng.mix64(rowCount));
    }

    @Override
    public void addProjected(IndexedRow row, int[] layoutIndices, long lineageUid) {
        int r = rowCount;
        int chunkIdx = r / CHUNK_SIZE;
        int offset = r % CHUNK_SIZE;
        if (offset == 0) {
            for (ColumnBuffer col : columns) {
                col.allocateChunk();
            }
            lineageChunks.add(new long[CHUNK_SIZE]);
        }
        for (int c = 0; c < columnNames.length; c++) {
            int srcIdx = layoutIndices[c];
            Object val = srcIdx >= 0 ? row.getByIndex(srcIdx) : row.getIgnoreCase(columnNames[c]);
            columns[c].set(chunkIdx, offset, val, r);
        }
        lineageChunks.get(chunkIdx)[offset] = lineageUid;
        rowCount = r + 1;
    }

    @Override
    public long getLineageUid(int rowIndex) {
        if (rowIndex < 0 || rowIndex >= rowCount) {
            throw new IndexOutOfBoundsException("Row index " + rowIndex + " out of bounds for size " + rowCount);
        }
        return lineageChunks.get(rowIndex / CHUNK_SIZE)[rowIndex % CHUNK_SIZE];
    }

    /** Case-insensitive O(1) column ordinal lookup, or {@code -1} if absent. */
    public int columnIndex(String name) {
        if (name == null) return -1;
        Integer idx = nameToIndex.get(name);
        if (idx != null) return idx;
        Integer low = lowerNameToIndex.get(name.toLowerCase(Locale.ROOT));
        return low != null ? low : -1;
    }

    @Override
    public Map<String, Object> get(int index) {
        if (index < 0 || index >= rowCount) {
            throw new IndexOutOfBoundsException("Row index " + index + " out of bounds for size " + rowCount);
        }
        return new RowView(index);
    }

    @Override
    public int size() {
        return rowCount;
    }

    /**
     * Direct typed-array lookup without allocating a row view map.
     */
    public Object getValue(int rowIndex, int colIndex) {
        return columns[colIndex].get(rowIndex / CHUNK_SIZE, rowIndex % CHUNK_SIZE);
    }

    Kind columnKind(String name) {
        Integer idx = nameToIndex.get(name);
        if (idx == null) throw new IllegalArgumentException("Unknown column: " + name);
        return columns[idx].kind;
    }

    private final class RowView extends AbstractMap<String, Object> implements CaseInsensitiveLookup {
        private final int rowIndex;
        private final int chunkIdx;
        private final int offset;

        RowView(int rowIndex) {
            this.rowIndex = rowIndex;
            this.chunkIdx = rowIndex / CHUNK_SIZE;
            this.offset = rowIndex % CHUNK_SIZE;
        }

        @Override
        public int size() {
            return columnNames.length;
        }

        @Override
        public boolean containsKey(Object key) {
            return key instanceof String s && nameToIndex.containsKey(s);
        }

        @Override
        public Object get(Object key) {
            if (!(key instanceof String s)) return null;
            Integer idx = nameToIndex.get(s);
            return idx != null ? columns[idx].get(chunkIdx, offset) : null;
        }

        @Override
        public Object getIgnoreCase(String key) {
            int idx = columnIndex(key);
            return idx >= 0 ? columns[idx].get(chunkIdx, offset) : null;
        }

        @Override
        public boolean containsKeyIgnoreCase(String key) {
            return columnIndex(key) >= 0;
        }

        @Override
        public Set<String> keySet() {
            return nameToIndex.keySet();
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public int size() {
                    return columnNames.length;
                }

                @Override
                public Iterator<Entry<String, Object>> iterator() {
                    return new Iterator<>() {
                        private int cursor;

                        @Override
                        public boolean hasNext() {
                            return cursor < columnNames.length;
                        }

                        @Override
                        public Entry<String, Object> next() {
                            if (cursor >= columnNames.length) throw new NoSuchElementException();
                            int c = cursor++;
                            return new SimpleImmutableEntry<>(columnNames[c], columns[c].get(chunkIdx, offset));
                        }
                    };
                }
            };
        }

        @Override
        public int hashCode() {
            int h = 0;
            for (int c = 0; c < columnNames.length; c++) {
                Object v = columns[c].get(chunkIdx, offset);
                h += columnNames[c].hashCode() ^ (v == null ? 0 : v.hashCode());
            }
            return h;
        }

        @Override
        public boolean equals(Object o) {
            if (o == this) return true;
            if (o instanceof RowView other && other.parentPool() == ColumnarRowPool.this && other.rowIndex == rowIndex) {
                return true;
            }
            return super.equals(o);
        }

        private ColumnarRowPool parentPool() {
            return ColumnarRowPool.this;
        }
    }

    private static final class ColumnBuffer {
        private Kind kind;
        private List<int[]> intChunks;
        private List<long[]> longChunks;
        private List<double[]> doubleChunks;
        private List<BitSet> boolChunks;
        private List<BitSet> nullChunks;
        private List<Object[]> objectChunks;

        ColumnBuffer(Kind initialKind) {
            this.kind = initialKind;
            switch (initialKind) {
                case INT -> { intChunks = new ArrayList<>(); nullChunks = new ArrayList<>(); }
                case LONG -> { longChunks = new ArrayList<>(); nullChunks = new ArrayList<>(); }
                case DOUBLE -> { doubleChunks = new ArrayList<>(); nullChunks = new ArrayList<>(); }
                case BOOLEAN -> { boolChunks = new ArrayList<>(); nullChunks = new ArrayList<>(); }
                case OBJECT -> objectChunks = new ArrayList<>();
            }
        }

        void allocateChunk() {
            switch (kind) {
                case INT -> { intChunks.add(new int[CHUNK_SIZE]); nullChunks.add(new BitSet()); }
                case LONG -> { longChunks.add(new long[CHUNK_SIZE]); nullChunks.add(new BitSet()); }
                case DOUBLE -> { doubleChunks.add(new double[CHUNK_SIZE]); nullChunks.add(new BitSet()); }
                case BOOLEAN -> { boolChunks.add(new BitSet()); nullChunks.add(new BitSet()); }
                case OBJECT -> objectChunks.add(new Object[CHUNK_SIZE]);
            }
        }

        void set(int chunkIdx, int offset, Object value, int existingCount) {
            if (value == null) {
                if (kind == Kind.OBJECT) {
                    objectChunks.get(chunkIdx)[offset] = null;
                } else {
                    nullChunks.get(chunkIdx).set(offset);
                }
                return;
            }
            switch (kind) {
                case INT -> {
                    if (value instanceof Integer i) {
                        intChunks.get(chunkIdx)[offset] = i;
                    } else if (value instanceof Short s) {
                        intChunks.get(chunkIdx)[offset] = s.intValue();
                    } else if (value instanceof Byte b) {
                        intChunks.get(chunkIdx)[offset] = b.intValue();
                    } else {
                        promoteToObject(existingCount);
                        objectChunks.get(chunkIdx)[offset] = value;
                    }
                }
                case LONG -> {
                    if (value instanceof Long l) {
                        longChunks.get(chunkIdx)[offset] = l;
                    } else {
                        promoteToObject(existingCount);
                        objectChunks.get(chunkIdx)[offset] = value;
                    }
                }
                case DOUBLE -> {
                    if (value instanceof Double d) {
                        doubleChunks.get(chunkIdx)[offset] = d;
                    } else {
                        promoteToObject(existingCount);
                        objectChunks.get(chunkIdx)[offset] = value;
                    }
                }
                case BOOLEAN -> {
                    if (value instanceof Boolean b) {
                        if (b) boolChunks.get(chunkIdx).set(offset);
                    } else {
                        promoteToObject(existingCount);
                        objectChunks.get(chunkIdx)[offset] = value;
                    }
                }
                case OBJECT -> objectChunks.get(chunkIdx)[offset] = value;
            }
        }

        Object get(int chunkIdx, int offset) {
            if (kind == Kind.OBJECT) {
                return objectChunks.get(chunkIdx)[offset];
            }
            if (nullChunks.get(chunkIdx).get(offset)) {
                return null;
            }
            return switch (kind) {
                case INT -> intChunks.get(chunkIdx)[offset];
                case LONG -> longChunks.get(chunkIdx)[offset];
                case DOUBLE -> doubleChunks.get(chunkIdx)[offset];
                case BOOLEAN -> boolChunks.get(chunkIdx).get(offset);
                case OBJECT -> throw new IllegalStateException();
            };
        }

        private void promoteToObject(int existingCount) {
            int numChunks = switch (kind) {
                case INT -> intChunks.size();
                case LONG -> longChunks.size();
                case DOUBLE -> doubleChunks.size();
                case BOOLEAN -> boolChunks.size();
                case OBJECT -> returnExisting();
            };
            List<Object[]> promoted = new ArrayList<>(numChunks);
            for (int c = 0; c < numChunks; c++) {
                promoted.add(new Object[CHUNK_SIZE]);
            }
            for (int r = 0; r < existingCount; r++) {
                int c = r / CHUNK_SIZE;
                int o = r % CHUNK_SIZE;
                promoted.get(c)[o] = get(c, o);
            }
            this.objectChunks = promoted;
            this.intChunks = null;
            this.longChunks = null;
            this.doubleChunks = null;
            this.boolChunks = null;
            this.nullChunks = null;
            this.kind = Kind.OBJECT;
        }

        private int returnExisting() {
            return objectChunks.size();
        }
    }
}
