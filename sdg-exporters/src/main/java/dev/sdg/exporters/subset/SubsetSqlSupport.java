package dev.sdg.exporters.subset;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.planner.CompositeKey;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.util.*;

/**
 * Shared keyset cursor pagination, batched key lookup, catalog row-count estimation,
 * and self-referencing root-first topological ordering helpers for subset resolution.
 */
public final class SubsetSqlSupport {

    private static final Logger log = LoggerFactory.getLogger(SubsetSqlSupport.class);

    public static final int SINGLE_KEY_BATCH = 400;
    private static final int COMPOSITE_PARAM_BUDGET = 200;
    public static final int KEYSET_PAGE_SIZE = 2_000;

    @FunctionalInterface
    public interface RowConsumer {
        void accept(ResultSet rs) throws SQLException;
    }

    private SubsetSqlSupport() {}

    /**
     * Estimates table row count using {@link DatabaseDialect#catalogRowEstimateQuery()} when enabled,
     * falling back to {@code SELECT COUNT(*)} only when catalog stats are unavailable or {@code < 0}.
     */
    public static long estimateTableRows(
            Connection conn,
            DatabaseDialect dialect,
            TableDef table,
            boolean useCatalogRowEstimates
    ) throws SQLException {
        if (useCatalogRowEstimates) {
            Optional<String> catQuery = dialect.catalogRowEstimateQuery();
            if (catQuery.isPresent()) {
                String schema = table.id().schema();
                if (schema == null || schema.isBlank()) {
                    schema = dialect.defaultSchema();
                }
                if (schema != null && !schema.isBlank()) {
                    try (PreparedStatement ps = conn.prepareStatement(catQuery.get())) {
                        ps.setQueryTimeout(30);
                        ps.setString(1, schema);
                        ps.setString(2, table.id().name());
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) {
                                long est = rs.getLong(1);
                                if (!rs.wasNull() && est >= 0L) {
                                    return est;
                                }
                            }
                        }
                    } catch (SQLException e) {
                        log.debug("Catalog row estimate failed for {}, falling back to COUNT(*): {}",
                                table.id().qualifiedName(), e.getMessage());
                    }
                }
            }
        }
        return queryExactCount(conn, "SELECT COUNT(*) FROM " + dialect.formatTableName(table.id()));
    }

    public static long queryExactCount(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(120);
            try (ResultSet rs = st.executeQuery(sql)) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    /**
     * Streams rows from {@code table} using keyset cursor pagination ({@code WHERE pk > ? ORDER BY pk},
     * or lexicographical composite expansion {@code (k1 > ?) OR (k1 = ? AND k2 > ?)}) with zero {@code OFFSET}.
     */
    public static void streamTableKeyset(
            Connection conn,
            DatabaseDialect dialect,
            TableDef table,
            List<ColumnDef> selectCols,
            List<ColumnDef> pkCols,
            String baseWhere,
            int pageSize,
            int queryTimeoutSeconds,
            RowConsumer consumer
    ) throws SQLException {
        int effectivePage = Math.max(100, pageSize);
        String selectList = quoteColumns(dialect, selectCols.stream().map(ColumnDef::name).toList());
        String pkOrder = quoteColumns(dialect, pkCols.stream().map(ColumnDef::name).toList());
        String fq = dialect.formatTableName(table.id());
        String cursorPred = buildLexicographicalCursorPredicate(dialect, pkCols);
        String limitSuffix = limitClause(dialect, effectivePage);

        List<Object> lastCursor = null;
        while (true) {
            StringBuilder sql = new StringBuilder("SELECT ").append(selectList).append(" FROM ").append(fq);
            boolean hasBase = baseWhere != null && !baseWhere.isBlank();
            if (hasBase && lastCursor != null) {
                sql.append(" WHERE (").append(baseWhere).append(") AND (").append(cursorPred).append(")");
            } else if (hasBase) {
                sql.append(" WHERE ").append(baseWhere);
            } else if (lastCursor != null) {
                sql.append(" WHERE ").append(cursorPred);
            }
            sql.append(" ORDER BY ").append(pkOrder);
            if (limitSuffix != null && !limitSuffix.isEmpty()) {
                sql.append(' ').append(limitSuffix);
            }

            int rowsInPage = 0;
            List<Object> pageEndCursor = null;
            try (PreparedStatement ps = conn.prepareStatement(
                    sql.toString(), ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                if (queryTimeoutSeconds > 0) {
                    ps.setQueryTimeout(queryTimeoutSeconds);
                }
                setFetchSizeBestEffort(ps, Math.min(1000, effectivePage));
                if (lastCursor != null) {
                    bindLexicographicalCursor(ps, 1, pkCols, lastCursor);
                }
                if (limitSuffix == null || limitSuffix.isEmpty()) {
                    ps.setMaxRows(effectivePage);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rowsInPage++;
                        consumer.accept(rs);
                        pageEndCursor = extractLastCursor(rs, selectCols, pkCols);
                    }
                }
            }
            if (rowsInPage < effectivePage || pageEndCursor == null || pageEndCursor.equals(lastCursor)) {
                break;
            }
            lastCursor = pageEndCursor;
        }
    }

    private static List<Object> extractLastCursor(
            ResultSet rs, List<ColumnDef> selectCols, List<ColumnDef> pkCols
    ) throws SQLException {
        List<Object> vals = new ArrayList<>(pkCols.size());
        for (ColumnDef pk : pkCols) {
            int idx = -1;
            for (int i = 0; i < selectCols.size(); i++) {
                if (selectCols.get(i).name().equalsIgnoreCase(pk.name())) {
                    idx = i + 1;
                    break;
                }
            }
            if (idx < 0) return null;
            Object v = readColumnValue(rs, idx, pk);
            if (v == null) return null;
            vals.add(v);
        }
        return vals;
    }

    /**
     * Builds cross-dialect lexicographical cursor predicate:
     * {@code (k1 > ?) OR (k1 = ? AND k2 > ?) ...}.
     */
    public static String buildLexicographicalCursorPredicate(DatabaseDialect dialect, List<ColumnDef> pkCols) {
        int n = pkCols.size();
        if (n == 1) {
            return dialect.quoteIdentifier(pkCols.getFirst().name()) + " > ?";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(" OR ");
            sb.append('(');
            for (int j = 0; j < i; j++) {
                sb.append(dialect.quoteIdentifier(pkCols.get(j).name())).append(" = ? AND ");
            }
            sb.append(dialect.quoteIdentifier(pkCols.get(i).name())).append(" > ?");
            sb.append(')');
        }
        return sb.toString();
    }

    public static int bindLexicographicalCursor(
            PreparedStatement ps, int startIndex, List<ColumnDef> pkCols, List<Object> cursorVals
    ) throws SQLException {
        int idx = startIndex;
        int n = pkCols.size();
        for (int i = 0; i < n; i++) {
            for (int j = 0; j <= i; j++) {
                bindParam(ps, idx++, cursorVals.get(j), pkCols.get(j));
            }
        }
        return idx;
    }

    public static String limitClause(DatabaseDialect dialect, int limit) {
        if (limit <= 0) return "";
        return switch (dialect.type()) {
            case MYSQL, POSTGRESQL, GENERIC -> "LIMIT " + limit;
            case DB2_LUW, DB2_ZOS, ORACLE -> "FETCH FIRST " + limit + " ROWS ONLY";
            case SQL_SERVER -> "OFFSET 0 ROWS FETCH NEXT " + limit + " ROWS ONLY";
        };
    }

    /**
     * Applies a row limit to an arbitrary {@code SELECT} / {@code SELECT DISTINCT} query that may not
     * declare an {@code ORDER BY} clause (injecting T-SQL {@code TOP (n)} for SQL Server so T-SQL never
     * emits {@code OFFSET ... FETCH} without {@code ORDER BY}).
     */
    public static String applyLimit(DatabaseDialect dialect, String selectSql, int limit) {
        if (limit <= 0 || selectSql == null) return selectSql;
        if (dialect.type() == DialectType.SQL_SERVER) {
            String trimmed = selectSql.stripLeading();
            if (trimmed.regionMatches(true, 0, "SELECT DISTINCT ", 0, 16)) {
                return "SELECT DISTINCT TOP (" + limit + ") " + trimmed.substring(16);
            }
            if (trimmed.regionMatches(true, 0, "SELECT ", 0, 7)) {
                return "SELECT TOP (" + limit + ") " + trimmed.substring(7);
            }
            return selectSql + " ORDER BY (SELECT NULL) " + limitClause(dialect, limit);
        }
        String lim = limitClause(dialect, limit);
        return lim.isEmpty() ? selectSql : selectSql + " " + lim;
    }

    public static void forEachKeyBatch(
            Connection conn,
            DatabaseDialect dialect,
            TableDef table,
            List<ColumnDef> keyCols,
            Collection<CompositeKey> keys,
            String selectPrefix,
            String orderBySuffix,
            RowConsumer consumer
    ) throws SQLException {
        if (keys.isEmpty() || keyCols.isEmpty()) return;
        int colCount = keyCols.size();
        int batchSize = (colCount == 1) ? SINGLE_KEY_BATCH : Math.max(1, COMPOSITE_PARAM_BUDGET / colCount);
        String singleQuoted = colCount == 1 ? dialect.quoteIdentifier(keyCols.getFirst().name()) : null;
        String[] multiQuoted = null;
        if (colCount > 1) {
            multiQuoted = new String[colCount];
            for (int c = 0; c < colCount; c++) multiQuoted[c] = dialect.quoteIdentifier(keyCols.get(c).name());
        }

        List<CompositeKey> batch = new ArrayList<>(batchSize);
        for (CompositeKey key : keys) {
            batch.add(key);
            if (batch.size() >= batchSize) {
                executeKeyBatch(conn, keyCols, batch, singleQuoted, multiQuoted, selectPrefix, orderBySuffix, consumer);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            executeKeyBatch(conn, keyCols, batch, singleQuoted, multiQuoted, selectPrefix, orderBySuffix, consumer);
        }
    }

    private static void executeKeyBatch(
            Connection conn,
            List<ColumnDef> keyCols,
            List<CompositeKey> batch,
            String singleQuoted,
            String[] multiQuoted,
            String selectPrefix,
            String orderBySuffix,
            RowConsumer consumer
    ) throws SQLException {
        int n = batch.size();
        int colCount = keyCols.size();
        StringBuilder sql = new StringBuilder(selectPrefix.length() + n * (colCount * 8 + 6) + 32);
        sql.append(selectPrefix).append(" WHERE ");
        if (colCount == 1) {
            sql.append(singleQuoted).append(" IN (");
            for (int i = 0; i < n; i++) {
                if (i > 0) sql.append(',');
                sql.append('?');
            }
            sql.append(')');
        } else {
            for (int i = 0; i < n; i++) {
                if (i > 0) sql.append(" OR ");
                sql.append('(');
                for (int c = 0; c < colCount; c++) {
                    if (c > 0) sql.append(" AND ");
                    sql.append(multiQuoted[c]).append("=?");
                }
                sql.append(')');
            }
        }
        if (orderBySuffix != null && !orderBySuffix.isBlank()) {
            sql.append(orderBySuffix);
        }
        try (PreparedStatement ps = conn.prepareStatement(
                sql.toString(), ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
            ps.setQueryTimeout(300);
            setFetchSizeBestEffort(ps, Math.min(1000, n * 4));
            int p = 1;
            for (CompositeKey k : batch) {
                List<Object> vals = k.rawValues();
                for (int c = 0; c < colCount; c++) {
                    bindParam(ps, p++, vals.get(c), keyCols.get(c));
                }
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    consumer.accept(rs);
                }
            }
        }
    }

    public static Set<CompositeKey> orderSelfReferencingRootFirst(
            Connection conn,
            DatabaseDialect dialect,
            TableDef table,
            ForeignKeyDef selfFk,
            Set<CompositeKey> selected,
            List<String> warnings,
            int spillThreshold
    ) throws SQLException {
        List<ColumnDef> pkDefs = resolveColumnDefs(table, table.primaryKeyColumns());
        List<ColumnDef> fkDefs = resolveColumnDefs(table, selfFk.sourceColumns());
        int pkCount = pkDefs.size();
        String prefix = "SELECT " + quoteColumns(dialect, table.primaryKeyColumns())
                + ", " + quoteColumns(dialect, selfFk.sourceColumns())
                + " FROM " + dialect.formatTableName(table.id());

        Map<CompositeKey, CompositeKey> parentOf = new LinkedHashMap<>();
        Map<CompositeKey, List<CompositeKey>> childrenOf = new HashMap<>();
        forEachKeyBatch(conn, dialect, table, pkDefs, selected, prefix, null, rs -> {
            CompositeKey pk = readKey(rs, 1, pkDefs);
            CompositeKey fk = readKey(rs, 1 + pkCount, fkDefs);
            if (!selected.contains(pk)) return;
            CompositeKey parent = (fk.hasAnyNull() || fk.equals(pk) || !selected.contains(fk)) ? null : fk;
            parentOf.put(pk, parent);
            if (parent != null) {
                childrenOf.computeIfAbsent(parent, _ -> new ArrayList<>()).add(pk);
            }
        });

        SpillableKeySet ordered = new SpillableKeySet(pkDefs, spillThreshold, true);
        Deque<CompositeKey> q = new ArrayDeque<>();
        for (CompositeKey k : selected) {
            if (parentOf.get(k) == null && ordered.add(k)) {
                q.add(k);
            }
        }
        while (!q.isEmpty()) {
            CompositeKey cur = q.poll();
            for (CompositeKey ch : childrenOf.getOrDefault(cur, List.of())) {
                if (ordered.add(ch)) q.add(ch);
            }
        }
        if (ordered.sizeLong() < selected.size()) {
            warnings.add("Self-referencing data cycle detected in " + table.id().qualifiedName()
                    + " — remaining rows appended after acyclic roots.");
            ordered.addAll(selected);
        }
        return ordered;
    }

    public static void setFetchSizeBestEffort(Statement st, int fetchSize) {
        try {
            st.setFetchSize(fetchSize);
        } catch (SQLException e) {
            log.debug("JDBC driver rejected fetch size hint {}: {}", fetchSize, e.getMessage());
        }
    }

    public static void bindParam(PreparedStatement ps, int idx, Object val, ColumnDef col) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.NULL);
        } else if (val instanceof java.time.LocalDate d) {
            ps.setDate(idx, java.sql.Date.valueOf(d));
        } else if (val instanceof java.time.LocalDateTime dt) {
            ps.setTimestamp(idx, Timestamp.valueOf(dt));
        } else {
            ps.setObject(idx, val);
        }
    }

    public static List<ColumnDef> resolveColumnDefs(TableDef table, List<String> colNames) {
        List<ColumnDef> out = new ArrayList<>(colNames.size());
        for (String name : colNames) {
            out.add(table.findColumn(name)
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Column " + name + " not found on table " + table.id().qualifiedName())));
        }
        return out;
    }

    public static CompositeKey readKey(ResultSet rs, int startColIndex, List<ColumnDef> defs) throws SQLException {
        List<Object> vals = new ArrayList<>(defs.size());
        for (int i = 0; i < defs.size(); i++) {
            vals.add(readColumnValue(rs, startColIndex + i, defs.get(i)));
        }
        return CompositeKey.of(vals);
    }

    static Object readColumnValue(ResultSet rs, int index, ColumnDef col) throws SQLException {
        Object val = rs.getObject(index);
        if (val == null) return null;
        return switch (col.logicalType()) {
            case DATE -> {
                java.sql.Date d = rs.getDate(index);
                yield d != null ? d.toLocalDate() : java.time.LocalDate.parse(val.toString().substring(0, 10));
            }
            case TIME -> {
                Time t = rs.getTime(index);
                yield t != null ? t.toLocalTime() : java.time.LocalTime.parse(val.toString());
            }
            case TIMESTAMP -> {
                Timestamp ts = rs.getTimestamp(index);
                yield ts != null ? ts.toLocalDateTime() : java.time.LocalDateTime.parse(val.toString().replace(' ', 'T'));
            }
            case BOOLEAN -> rs.getBoolean(index);
            case CLOB -> val instanceof Clob clob ? clob.getSubString(1, (int) Math.min(clob.length(), 32_768)) : val.toString();
            case BINARY -> rs.getBytes(index);
            default -> val;
        };
    }

    public static String quoteColumns(DatabaseDialect dialect, List<String> cols) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(dialect.quoteIdentifier(cols.get(i)));
        }
        return sb.toString();
    }

    public static int[] pkPermutation(List<String> pkCols, List<String> targetCols) {
        if (pkCols.size() != targetCols.size() || pkCols.isEmpty()) return null;
        int[] perm = new int[targetCols.size()];
        for (int i = 0; i < targetCols.size(); i++) {
            String t = targetCols.get(i);
            int found = -1;
            for (int j = 0; j < pkCols.size(); j++) {
                if (pkCols.get(j).equalsIgnoreCase(t)) {
                    found = j;
                    break;
                }
            }
            if (found < 0) return null;
            perm[i] = found;
        }
        return perm;
    }

    public static boolean isIdentity(int[] perm) {
        for (int i = 0; i < perm.length; i++) {
            if (perm[i] != i) return false;
        }
        return true;
    }
}
