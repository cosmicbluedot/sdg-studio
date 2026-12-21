package dev.sdg.exporters;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;

/**
 * Shared SQL construction, JDBC {@link ResultSet} reading, FK-coherence filtering,
 * PII leak detection, and case-insensitive lookup utilities for Copy &amp; Mask execution.
 */
final class CopyMaskSqlSupport {

    private static final Logger log = LoggerFactory.getLogger(CopyMaskSqlSupport.class);

    private CopyMaskSqlSupport() {}

    static String buildSelectSql(
            DatabaseDialect dialect,
            TableDef table,
            List<ColumnDef> cols,
            String sanitizedWhere
    ) {
        StringBuilder select = new StringBuilder("SELECT ");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) select.append(", ");
            select.append(dialect.quoteIdentifier(cols.get(i).name()));
        }
        select.append(" FROM ").append(dialect.formatTableName(table.id()));
        if (sanitizedWhere != null && !sanitizedWhere.isBlank()) {
            select.append(" WHERE ").append(sanitizedWhere);
        }
        return select.toString();
    }

    static Set<String> collectTrackedKeyColumns(TableDef parent, List<TableDef> allScoped) {
        Set<String> cols = new HashSet<>();
        for (String pk : parent.primaryKeyColumns()) cols.add(pk.toUpperCase(Locale.ROOT));
        for (TableDef other : allScoped) {
            for (ForeignKeyDef fk : other.foreignKeys()) {
                if (fk.targetTable().equals(parent.id())) {
                    for (String tc : fk.targetColumns()) cols.add(tc.toUpperCase(Locale.ROOT));
                }
            }
        }
        return cols;
    }

    static boolean satisfiesCopiedParents(
            Map<String, Object> rawRow,
            List<ForeignKeyDef> parentFks,
            Map<TableId, Map<String, Set<Object>>> copiedKeyValues
    ) {
        for (ForeignKeyDef fk : parentFks) {
            Map<String, Set<Object>> parentCols = copiedKeyValues.get(fk.targetTable());
            if (parentCols == null) continue;
            for (int i = 0; i < fk.sourceColumns().size() && i < fk.targetColumns().size(); i++) {
                String srcCol = fk.sourceColumns().get(i);
                String tgtCol = fk.targetColumns().get(i).toUpperCase(Locale.ROOT);
                Object val = findRowValueIgnoreCase(rawRow, srcCol);
                if (val == null) continue;
                Set<Object> allowed = parentCols.get(tgtCol);
                if (allowed == null || !allowed.contains(normalizeKey(val))) return false;
            }
        }
        return true;
    }

    static Object normalizeKey(Object v) {
        if (v instanceof Number n) return n.longValue();
        return v.toString().trim();
    }

    static boolean isPiiLeak(Object orig, Object masked, DataMasker.MaskStrategy strategy) {
        if (orig == null || masked == null) return false;
        if (strategy == DataMasker.MaskStrategy.NULLIFY) return false;
        String o = orig.toString().trim();
        if (o.length() < 3) return false;
        return o.equalsIgnoreCase(masked.toString().trim());
    }

    static void enforceReadOnlyBestEffort(Connection conn) {
        try {
            conn.setReadOnly(true);
        } catch (SQLException e) {
            log.debug("Source JDBC driver does not support read-only connection mode: {}", e.getMessage());
        }
    }

    static boolean matchesAny(TableDef table, List<String> names) {
        for (String n : names) {
            if (n == null) continue;
            String trimmed = n.trim();
            if (trimmed.equalsIgnoreCase(table.id().qualifiedName())
                    || trimmed.equalsIgnoreCase(table.id().sqlName())
                    || trimmed.equalsIgnoreCase(table.id().name())) {
                return true;
            }
        }
        return false;
    }

    static String findTableWhere(Map<String, String> map, TableDef table) {
        if (map == null || map.isEmpty()) return null;
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (matchesTableKey(e.getKey(), table)) return e.getValue();
        }
        return null;
    }

    static int findTableLimit(Map<String, Integer> map, TableDef table, int fallback) {
        if (map == null || map.isEmpty()) return Math.max(0, fallback);
        for (Map.Entry<String, Integer> e : map.entrySet()) {
            if (matchesTableKey(e.getKey(), table)) {
                return e.getValue() != null ? Math.max(0, e.getValue()) : Math.max(0, fallback);
            }
        }
        return Math.max(0, fallback);
    }

    static Map<String, DataMasker.MaskStrategy> findTableMasks(
            Map<String, Map<String, DataMasker.MaskStrategy>> map,
            TableDef table
    ) {
        if (map == null || map.isEmpty()) return Map.of();
        for (Map.Entry<String, Map<String, DataMasker.MaskStrategy>> e : map.entrySet()) {
            if (matchesTableKey(e.getKey(), table)) {
                return e.getValue() == null ? Map.of() : e.getValue();
            }
        }
        return Map.of();
    }

    static DataMasker.MaskStrategy findColMask(Map<String, DataMasker.MaskStrategy> map, String colName) {
        if (map == null || map.isEmpty()) return null;
        for (Map.Entry<String, DataMasker.MaskStrategy> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(colName)) return e.getValue();
        }
        return null;
    }

    static Map<String, FpeColumnConfig> findTableFpeOptions(
            Map<String, Map<String, FpeColumnConfig>> map,
            TableDef table
    ) {
        if (map == null || map.isEmpty()) return Map.of();
        for (Map.Entry<String, Map<String, FpeColumnConfig>> e : map.entrySet()) {
            if (matchesTableKey(e.getKey(), table)) {
                return e.getValue() == null ? Map.of() : e.getValue();
            }
        }
        return Map.of();
    }

    static FpeColumnConfig findColFpe(Map<String, FpeColumnConfig> map, String colName) {
        if (map == null || map.isEmpty()) return null;
        for (Map.Entry<String, FpeColumnConfig> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(colName)) return e.getValue();
        }
        return null;
    }

    static Object readColumnValue(ResultSet rs, int index, ColumnDef col) throws SQLException {
        Object val = rs.getObject(index);
        if (val == null) return null;
        return switch (col.logicalType()) {
            case DATE -> {
                java.sql.Date d = rs.getDate(index);
                yield d != null ? d.toLocalDate() : LocalDate.parse(val.toString().substring(0, 10));
            }
            case TIME -> {
                Time t = rs.getTime(index);
                yield t != null ? t.toLocalTime() : LocalTime.parse(val.toString());
            }
            case TIMESTAMP -> {
                Timestamp ts = rs.getTimestamp(index);
                yield ts != null ? ts.toLocalDateTime() : LocalDateTime.parse(val.toString().replace(' ', 'T'));
            }
            case BOOLEAN -> rs.getBoolean(index);
            case CLOB -> val instanceof Clob clob ? clob.getSubString(1, (int) Math.min(clob.length(), 32_768)) : val.toString();
            case BINARY -> rs.getBytes(index);
            default -> val;
        };
    }

    private static boolean matchesTableKey(String key, TableDef table) {
        return key.equalsIgnoreCase(table.id().qualifiedName())
                || key.equalsIgnoreCase(table.id().sqlName())
                || key.equalsIgnoreCase(table.id().name());
    }

    private static Object findRowValueIgnoreCase(Map<String, Object> row, String col) {
        Object direct = row.get(col);
        if (direct != null || row.containsKey(col)) return direct;
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey().equalsIgnoreCase(col)) return e.getValue();
        }
        return null;
    }
}
