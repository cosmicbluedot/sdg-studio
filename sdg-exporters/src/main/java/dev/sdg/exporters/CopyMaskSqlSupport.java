package dev.sdg.exporters;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.planner.CompositeKey;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.exporters.copymask.CopyMaskPreflightPlanner;
import dev.sdg.exporters.copymask.WatermarkDeltaPlanner;
import dev.sdg.exporters.subset.SpillableKeySet;
import dev.sdg.exporters.subset.SubsetSqlSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;

/**
 * Shared SQL construction, JDBC {@link ResultSet} reading, bounded spillable FK-coherence filtering,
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
        return buildSelectSql(dialect, table, cols, sanitizedWhere, null);
    }

    static String buildSelectSql(
            DatabaseDialect dialect,
            TableDef table,
            List<ColumnDef> cols,
            String sanitizedWhere,
            List<ColumnDef> orderByPkCols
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
        if (orderByPkCols != null && !orderByPkCols.isEmpty()) {
            select.append(" ORDER BY ");
            for (int i = 0; i < orderByPkCols.size(); i++) {
                if (i > 0) select.append(", ");
                select.append(dialect.quoteIdentifier(orderByPkCols.get(i).name()));
            }
        }
        return select.toString();
    }

    static PreparedStatement prepareSelectStatement(
            Connection conn,
            DatabaseDialect dialect,
            TableDef table,
            List<ColumnDef> cols,
            String userWhere,
            Optional<WatermarkDeltaPlanner.PlannedDeltaPredicate> deltaOpt,
            List<ColumnDef> pkDefs,
            List<Object> resumeCursor,
            boolean orderByPk,
            int queryTimeoutSeconds,
            int maxRows
    ) throws SQLException {
        String effectiveWhere = userWhere;
        List<Object> params = new ArrayList<>();
        List<ColumnDef> paramCols = new ArrayList<>();

        if (deltaOpt.isPresent()) {
            var delta = deltaOpt.get();
            effectiveWhere = combineWhere(effectiveWhere, delta.whereClause());
            params.addAll(delta.parameters());
            paramCols.addAll(delta.paramColumns());
        }
        if (resumeCursor != null && !resumeCursor.isEmpty() && !pkDefs.isEmpty()) {
            effectiveWhere = CopyMaskPreflightPlanner.appendCursorPredicate(dialect, pkDefs, effectiveWhere);
            int n = pkDefs.size();
            for (int i = 0; i < n; i++) {
                for (int j = 0; j <= i; j++) {
                    params.add(resumeCursor.get(j));
                    paramCols.add(pkDefs.get(j));
                }
            }
        }

        List<ColumnDef> orderCols = orderByPk && !pkDefs.isEmpty() ? pkDefs : null;
        String sql = buildSelectSql(dialect, table, cols, effectiveWhere, orderCols);
        PreparedStatement ps = conn.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        try {
            if (queryTimeoutSeconds > 0) {
                ps.setQueryTimeout(queryTimeoutSeconds);
            }
            SubsetSqlSupport.setFetchSizeBestEffort(ps, 1000);
            if (maxRows > 0) {
                ps.setMaxRows(maxRows);
            }
            for (int i = 0; i < params.size(); i++) {
                SubsetSqlSupport.bindParam(ps, i + 1, params.get(i), paramCols.get(i));
            }
            return ps;
        } catch (SQLException | RuntimeException e) {
            try {
                ps.close();
            } catch (SQLException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    private static String combineWhere(String a, String b) {
        if (a == null || a.isBlank()) return b;
        if (b == null || b.isBlank()) return a;
        return "(" + a + ") AND (" + b + ")";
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
            Map<TableId, ? extends Map<String, ? extends Set<?>>> copiedKeyValues
    ) {
        for (ForeignKeyDef fk : parentFks) {
            Map<String, ? extends Set<?>> parentCols = copiedKeyValues.get(fk.targetTable());
            if (parentCols == null) continue;
            for (int i = 0; i < fk.sourceColumns().size() && i < fk.targetColumns().size(); i++) {
                String srcCol = fk.sourceColumns().get(i);
                String tgtCol = fk.targetColumns().get(i).toUpperCase(Locale.ROOT);
                Object val = findRowValueIgnoreCase(rawRow, srcCol);
                if (val == null) continue;
                Set<?> allowed = parentCols.get(tgtCol);
                if (allowed == null) return false;
                if (allowed instanceof SpillableKeySet sks) {
                    if (!sks.contains(CompositeKey.ofSingle(val))) return false;
                } else if (!allowed.contains(normalizeKey(val))) {
                    return false;
                }
            }
        }
        return true;
    }

    static Object normalizeKey(Object v) {
        if (v instanceof Number n) return n.longValue();
        return v.toString().trim();
    }

    static void closeCopiedKeySets(Map<TableId, Map<String, SpillableKeySet>> copiedKeyValues) {
        if (copiedKeyValues == null) return;
        for (Map<String, SpillableKeySet> byCol : copiedKeyValues.values()) {
            for (SpillableKeySet ks : byCol.values()) {
                ks.close();
            }
        }
        copiedKeyValues.clear();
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

    static WatermarkDeltaPlanner.WatermarkSpec findTableWatermark(
            Map<String, WatermarkDeltaPlanner.WatermarkSpec> map,
            TableDef table,
            String globalCol,
            String globalSince,
            String globalUntil
    ) {
        if (map != null && !map.isEmpty()) {
            for (Map.Entry<String, WatermarkDeltaPlanner.WatermarkSpec> e : map.entrySet()) {
                if (matchesTableKey(e.getKey(), table) && e.getValue() != null) {
                    return e.getValue();
                }
            }
        }
        if (globalCol != null && !globalCol.isBlank()) {
            return new WatermarkDeltaPlanner.WatermarkSpec(globalCol, globalSince, globalUntil);
        }
        return null;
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
