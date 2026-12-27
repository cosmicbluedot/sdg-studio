package dev.sdg.junit5;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Ergonomic immutable view over a vended synthetic dataset slice injected by {@link SdgSliceExtension}.
 */
public record SdgSliceData(
        String leaseId,
        String project,
        String scenarioSlug,
        long seed,
        boolean local,
        String format,
        boolean qualityPassed,
        boolean truncated,
        Map<String, List<String>> columns,
        Map<String, List<Map<String, Object>>> tables,
        Map<String, Integer> rowCounts,
        String formattedText,
        Map<String, String> formattedFiles
) {
    public SdgSliceData {
        columns = columns == null ? Map.of() : Map.copyOf(columns);
        tables = tables == null ? Map.of() : Map.copyOf(tables);
        rowCounts = rowCounts == null ? Map.of() : Map.copyOf(rowCounts);
        formattedFiles = formattedFiles == null ? Map.of() : Map.copyOf(formattedFiles);
    }

    public static SdgSliceData fromLease(VendingLease lease) {
        return new SdgSliceData(
                lease.leaseId(),
                lease.project(),
                lease.scenarioSlug(),
                lease.seed(),
                lease.isLocal(),
                lease.format(),
                lease.qualityPassed(),
                lease.truncated(),
                lease.columns(),
                lease.tables(),
                lease.rowCounts(),
                lease.formattedText(),
                lease.formattedFiles()
        );
    }

    /** Returns the generated rows for {@code tableName} (matching exact, case-insensitive, or bare name). */
    public List<Map<String, Object>> table(String tableName) {
        List<Map<String, Object>> found = lookupTableMap(tables, tableName);
        return found != null ? found : List.of();
    }

    /** Returns the ordered column names for {@code tableName}. */
    public List<String> columnNames(String tableName) {
        List<String> found = lookupTableMap(columns, tableName);
        return found != null ? found : List.of();
    }

    /** Returns the row count for {@code tableName}. */
    public int rowCount(String tableName) {
        Integer found = lookupTableMap(rowCounts, tableName);
        if (found != null) {
            return found;
        }
        return table(tableName).size();
    }

    /** Returns all table keys present in this slice. */
    public Set<String> tableNames() {
        return tables.keySet();
    }

    static <V> V lookupTableMap(Map<String, V> map, String tableName) {
        if (map == null || map.isEmpty() || tableName == null || tableName.isBlank()) {
            return null;
        }
        V exact = map.get(tableName);
        if (exact != null) {
            return exact;
        }
        String targetLower = tableName.trim().toLowerCase(Locale.ROOT);
        String targetBare = stripQualifier(targetLower);
        for (Map.Entry<String, V> entry : map.entrySet()) {
            String keyLower = entry.getKey().toLowerCase(Locale.ROOT);
            if (keyLower.equals(targetLower)) {
                return entry.getValue();
            }
        }
        for (Map.Entry<String, V> entry : map.entrySet()) {
            String keyBare = stripQualifier(entry.getKey().toLowerCase(Locale.ROOT));
            if (keyBare.equals(targetBare)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static String stripQualifier(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 && dot + 1 < name.length() ? name.substring(dot + 1) : name;
    }
}
