package dev.sdg.junit5;

import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Schema-aware JUnit 5 assertions for vended synthetic dataset slices.
 */
public final class SdgAssertions {

    private SdgAssertions() {}

    public static void assertRowCount(VendingLease lease, String table, int expected) {
        Objects.requireNonNull(lease, "lease must not be null");
        assertRowCount(lease.toSliceData(), table, expected);
    }

    public static void assertRowCount(SdgSliceData slice, String table, int expected) {
        Objects.requireNonNull(slice, "slice must not be null");
        Objects.requireNonNull(table, "table must not be null");
        int actual = slice.rowCount(table);
        if (actual != expected) {
            throw new AssertionError(
                    "Expected table '" + table + "' to have " + expected + " rows, but found " + actual + ".");
        }
    }

    public static void assertNoNulls(VendingLease lease, String table, String... columns) {
        Objects.requireNonNull(lease, "lease must not be null");
        assertNoNulls(lease.toSliceData(), table, columns);
    }

    public static void assertNoNulls(SdgSliceData slice, String table, String... columns) {
        Objects.requireNonNull(slice, "slice must not be null");
        Objects.requireNonNull(table, "table must not be null");
        if (columns == null || columns.length == 0) {
            throw new IllegalArgumentException("At least one column name is required for assertNoNulls.");
        }
        List<Map<String, Object>> rows = slice.table(table);
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            Map<String, Object> row = rows.get(rowIndex);
            for (String col : columns) {
                Object val = lookupColumnValue(row, col);
                if (val == null) {
                    throw new AssertionError(
                            "Null value found in table '" + table + "' column '" + col + "' at row " + rowIndex + ".");
                }
            }
        }
    }

    public static void assertColumnValues(
            VendingLease lease,
            String table,
            String column,
            Predicate<Object> predicate
    ) {
        Objects.requireNonNull(lease, "lease must not be null");
        assertColumnValues(lease.toSliceData(), table, column, predicate);
    }

    public static void assertColumnValues(
            SdgSliceData slice,
            String table,
            String column,
            Predicate<Object> predicate
    ) {
        Objects.requireNonNull(slice, "slice must not be null");
        Objects.requireNonNull(table, "table must not be null");
        Objects.requireNonNull(column, "column must not be null");
        Objects.requireNonNull(predicate, "predicate must not be null");
        List<Map<String, Object>> rows = slice.table(table);
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            Object val = lookupColumnValue(rows.get(rowIndex), column);
            if (!predicate.test(val)) {
                throw new AssertionError(
                        "Predicate failed for table '" + table + "' column '" + column
                                + "' at row " + rowIndex + " (value=" + val + ").");
            }
        }
    }

    public static void assertColumnValues(
            VendingLease lease,
            String table,
            String column,
            Collection<?> allowedValues
    ) {
        Objects.requireNonNull(lease, "lease must not be null");
        assertColumnValues(lease.toSliceData(), table, column, allowedValues);
    }

    public static void assertColumnValues(
            SdgSliceData slice,
            String table,
            String column,
            Collection<?> allowedValues
    ) {
        Objects.requireNonNull(allowedValues, "allowedValues must not be null");
        Set<Object> normalizedAllowed = new HashSet<>(allowedValues.size() * 2);
        for (Object allowed : allowedValues) {
            normalizedAllowed.add(normalizeScalar(allowed));
        }
        assertColumnValues(slice, table, column, val -> normalizedAllowed.contains(normalizeScalar(val)));
    }

    public static void assertAllForeignKeysValid(VendingLease lease, SchemaModel schema) {
        Objects.requireNonNull(lease, "lease must not be null");
        assertAllForeignKeysValid(lease.toSliceData(), schema);
    }

    public static void assertAllForeignKeysValid(SdgSliceData slice, SchemaModel schema) {
        Objects.requireNonNull(slice, "slice must not be null");
        Objects.requireNonNull(schema, "schema must not be null");
        for (TableDef childTable : schema.allTables()) {
            if (childTable.foreignKeys().isEmpty()) {
                continue;
            }
            List<Map<String, Object>> childRows = lookupRowsForTable(slice, childTable);
            if (childRows.isEmpty()) {
                continue;
            }
            for (ForeignKeyDef fk : childTable.foreignKeys()) {
                validateForeignKey(slice, schema, childTable, childRows, fk);
            }
        }
    }

    private static void validateForeignKey(
            SdgSliceData slice,
            SchemaModel schema,
            TableDef childTable,
            List<Map<String, Object>> childRows,
            ForeignKeyDef fk
    ) {
        TableDef parentTable = schema.findTable(fk.targetTable()).orElse(null);
        List<Map<String, Object>> parentRows = parentTable != null
                ? lookupRowsForTable(slice, parentTable)
                : slice.table(fk.targetTable().qualifiedName());

        Set<List<Object>> parentKeys = new HashSet<>(Math.max(16, parentRows.size() * 2));
        for (Map<String, Object> parentRow : parentRows) {
            List<Object> keyTuple = extractKeyTuple(parentRow, fk.targetColumns());
            if (!containsNull(keyTuple)) {
                parentKeys.add(keyTuple);
            }
        }

        for (int rowIndex = 0; rowIndex < childRows.size(); rowIndex++) {
            Map<String, Object> childRow = childRows.get(rowIndex);
            List<Object> fkTuple = extractKeyTuple(childRow, fk.sourceColumns());
            if (containsNull(fkTuple)) {
                continue;
            }
            if (!parentKeys.contains(fkTuple)) {
                throw new AssertionError(
                        "Foreign key '" + fk.name() + "' violation on table '" + childTable.id().qualifiedName()
                                + "' row " + rowIndex + ": columns " + fk.sourceColumns() + "=" + fkTuple
                                + " missing in parent table '" + fk.targetTable().qualifiedName() + "'."
                );
            }
        }
    }

    private static List<Map<String, Object>> lookupRowsForTable(SdgSliceData slice, TableDef table) {
        List<Map<String, Object>> qualified = slice.table(table.id().qualifiedName());
        if (!qualified.isEmpty()) {
            return qualified;
        }
        return slice.table(table.id().name());
    }

    private static List<Object> extractKeyTuple(Map<String, Object> row, List<String> columns) {
        List<Object> tuple = new ArrayList<>(columns.size());
        for (String col : columns) {
            tuple.add(normalizeScalar(lookupColumnValue(row, col)));
        }
        return tuple;
    }

    private static boolean containsNull(List<Object> tuple) {
        for (Object item : tuple) {
            if (item == null) {
                return true;
            }
        }
        return false;
    }

    private static Object lookupColumnValue(Map<String, Object> row, String columnName) {
        if (row == null || columnName == null) {
            return null;
        }
        if (row.containsKey(columnName)) {
            return row.get(columnName);
        }
        String targetLower = columnName.trim().toLowerCase(Locale.ROOT);
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey().toLowerCase(Locale.ROOT).equals(targetLower)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static Object normalizeScalar(Object value) {
        if (value instanceof BigDecimal bd) {
            return bd.stripTrailingZeros();
        }
        if (value instanceof Number num) {
            return new BigDecimal(num.toString()).stripTrailingZeros();
        }
        return value;
    }
}
