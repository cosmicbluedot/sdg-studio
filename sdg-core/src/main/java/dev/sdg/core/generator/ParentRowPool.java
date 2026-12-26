package dev.sdg.core.generator;

import java.util.List;
import java.util.Map;

/**
 * Package-private unified contract for memory-compact parent pools ({@link ColumnarRowPool} and
 * {@link VirtualSequencePool}) supporting zero-{@code RowView} direct value reads and direct
 * ordinal projection from {@link IndexedRow}.
 */
interface ParentRowPool extends List<Map<String, Object>> {

    int columnIndex(String name);

    Object getValue(int rowIndex, int colIndex);

    int[] mapLayoutIndices(TableColumnLayout layout);

    void addProjected(IndexedRow row, int[] layoutIndices);

    void addProjected(IndexedRow row, int[] layoutIndices, long lineageUid);

    long getLineageUid(int rowIndex);
}
