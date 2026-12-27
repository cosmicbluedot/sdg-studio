package dev.sdg.exporters.subset;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.planner.CompositeKey;
import dev.sdg.core.schema.ColumnDef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.util.List;

/**
 * Dialect-specific session temp-table DDL, sanitized naming, batch insertion, streaming key readback,
 * and safe cleanup helpers for {@link TempTableSubsetExecutor}.
 */
final class TempTableSqlHelper {

    private static final Logger log = LoggerFactory.getLogger(TempTableSqlHelper.class);

    private TempTableSqlHelper() {}

    static String createTempTable(
            Connection conn,
            DatabaseDialect dialect,
            String runTag,
            int tableIndex,
            List<ColumnDef> pkCols,
            List<String> createdTempTables
    ) throws SQLException {
        String formattedName = allocateTempTableName(dialect, runTag, tableIndex);
        StringBuilder ddl = new StringBuilder();
        switch (dialect.type()) {
            case DB2_LUW, DB2_ZOS -> ddl.append("DECLARE GLOBAL TEMPORARY TABLE ").append(formattedName).append(" (");
            case ORACLE -> ddl.append("CREATE PRIVATE TEMPORARY TABLE ").append(formattedName).append(" (");
            case SQL_SERVER -> ddl.append("CREATE TABLE ").append(formattedName).append(" (");
            case MYSQL -> ddl.append("CREATE TEMPORARY TABLE ").append(formattedName).append(" (");
            case POSTGRESQL -> ddl.append("CREATE TEMP TABLE ").append(formattedName).append(" (");
            case GENERIC -> ddl.append("CREATE LOCAL TEMPORARY TABLE ").append(formattedName).append(" (");
        }
        for (int i = 0; i < pkCols.size(); i++) {
            if (i > 0) ddl.append(", ");
            ColumnDef col = pkCols.get(i);
            ddl.append(dialect.quoteIdentifier(col.name())).append(' ').append(columnSqlType(dialect, col)).append(" NOT NULL");
        }
        if (dialect.type() == DialectType.MYSQL || dialect.type() == DialectType.POSTGRESQL
                || dialect.type() == DialectType.GENERIC || dialect.type() == DialectType.SQL_SERVER) {
            ddl.append(", PRIMARY KEY (").append(SubsetSqlSupport.quoteColumns(dialect, colNames(pkCols))).append(')');
        }
        ddl.append(')');
        if (dialect.type() == DialectType.DB2_LUW || dialect.type() == DialectType.DB2_ZOS) {
            ddl.append(" ON COMMIT PRESERVE ROWS NOT LOGGED");
        } else if (dialect.type() == DialectType.ORACLE) {
            ddl.append(" ON COMMIT PRESERVE DEFINITION");
        }
        try (Statement st = conn.createStatement()) {
            st.execute(ddl.toString());
        }
        createdTempTables.add(formattedName);
        return formattedName;
    }

    static String allocateTempTableName(DatabaseDialect dialect, String runTag, int tableIndex) {
        String raw = sanitizeIdentifier("sdg_sub_" + runTag + "_" + tableIndex, 28);
        return switch (dialect.type()) {
            case SQL_SERVER -> dialect.quoteIdentifier("#" + sanitizeIdentifier("sdg_sub_" + runTag + "_" + tableIndex, 27));
            case DB2_LUW, DB2_ZOS -> "SESSION." + dialect.quoteIdentifier(raw);
            case ORACLE -> dialect.quoteIdentifier("ORA$PTT_" + sanitizeIdentifier(runTag + "_" + tableIndex, 20));
            default -> dialect.quoteIdentifier(raw);
        };
    }

    static String sanitizeIdentifier(String raw, int maxLen) {
        StringBuilder sb = new StringBuilder(Math.min(maxLen, raw.length()));
        for (int i = 0; i < raw.length() && sb.length() < maxLen; i++) {
            char c = Character.toLowerCase(raw.charAt(i));
            sb.append(((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') ? c : '_');
        }
        return sb.isEmpty() ? "sdg_sub_t" : sb.toString();
    }

    private static String columnSqlType(DatabaseDialect dialect, ColumnDef col) {
        return switch (col.logicalType()) {
            case INTEGER -> "INT";
            case BIGINT -> dialect.type() == DialectType.ORACLE ? "NUMBER(19)" : "BIGINT";
            case DECIMAL -> "DECIMAL(" + Math.max(1, col.precision() != null ? col.precision() : 18) + ","
                    + Math.max(0, col.scale() != null ? col.scale() : 0) + ")";
            case DOUBLE -> dialect.type() == DialectType.ORACLE ? "BINARY_DOUBLE" : "DOUBLE PRECISION";
            case BOOLEAN -> (dialect.type() == DialectType.ORACLE || dialect.type() == DialectType.SQL_SERVER) ? "SMALLINT" : "BOOLEAN";
            case DATE -> "DATE";
            case TIME -> dialect.type() == DialectType.ORACLE ? "VARCHAR2(32)" : "TIME";
            case TIMESTAMP -> "TIMESTAMP";
            case UUID -> dialect.type() == DialectType.POSTGRESQL ? "UUID"
                    : dialect.type() == DialectType.SQL_SERVER ? "UNIQUEIDENTIFIER"
                    : dialect.type() == DialectType.ORACLE ? "VARCHAR2(64)" : "VARCHAR(64)";
            default -> {
                int len = col.length() != null && col.length() > 0 ? Math.min(col.length(), 4000) : 255;
                yield dialect.type() == DialectType.ORACLE ? "VARCHAR2(" + len + ")" : "VARCHAR(" + len + ")";
            }
        };
    }

    static void batchInsertTempKeys(
            Connection conn, DatabaseDialect dialect, String tempName, List<ColumnDef> pkCols, List<CompositeKey> keys
    ) throws SQLException {
        if (keys.isEmpty()) return;
        StringBuilder sql = new StringBuilder("INSERT INTO ").append(tempName).append(" (")
                .append(SubsetSqlSupport.quoteColumns(dialect, colNames(pkCols))).append(") VALUES (");
        for (int i = 0; i < pkCols.size(); i++) {
            if (i > 0) sql.append(", ");
            sql.append('?');
        }
        sql.append(')');
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int n = 0;
            for (CompositeKey key : keys) {
                for (int c = 0; c < pkCols.size(); c++) {
                    SubsetSqlSupport.bindParam(ps, c + 1, key.rawValues().get(c), pkCols.get(c));
                }
                ps.addBatch();
                if (++n % 1000 == 0) ps.executeBatch();
            }
            if (n % 1000 != 0) ps.executeBatch();
        }
    }

    static void readTempKeys(
            Connection conn, DatabaseDialect dialect, String tempName, List<ColumnDef> pkCols, SpillableKeySet out
    ) throws SQLException {
        String sql = "SELECT " + SubsetSqlSupport.quoteColumns(dialect, colNames(pkCols)) + " FROM " + tempName;
        try (Statement st = conn.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
            st.setQueryTimeout(300);
            SubsetSqlSupport.setFetchSizeBestEffort(st, 1000);
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    CompositeKey k = SubsetSqlSupport.readKey(rs, 1, pkCols);
                    if (!k.hasAnyNull()) out.add(k);
                }
            }
        }
    }

    static long countTempRows(Connection conn, String tempName) throws SQLException {
        return SubsetSqlSupport.queryExactCount(conn, "SELECT COUNT(*) FROM " + tempName);
    }

    static void cleanupTempTables(Connection conn, DatabaseDialect dialect, List<String> createdTempTables, boolean failed) {
        if (failed && dialect.type() == DialectType.POSTGRESQL) {
            try {
                if (!conn.getAutoCommit()) conn.rollback();
            } catch (SQLException ignored) {}
        }
        for (int i = createdTempTables.size() - 1; i >= 0; i--) {
            String name = createdTempTables.get(i);
            try (Statement st = conn.createStatement()) {
                String drop = (dialect.type() == DialectType.ORACLE || dialect.type() == DialectType.DB2_LUW
                        || dialect.type() == DialectType.DB2_ZOS)
                        ? "DROP TABLE " + name : "DROP TABLE IF EXISTS " + name;
                st.execute(drop);
            } catch (SQLException e) {
                log.debug("Failed dropping subset temp table {}: {}", name, e.getMessage());
            }
        }
    }

    static String prefixColumns(DatabaseDialect dialect, String alias, List<String> cols) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(alias).append('.').append(dialect.quoteIdentifier(cols.get(i)));
        }
        return sb.toString();
    }

    static String joinEquality(
            DatabaseDialect dialect, String a1, List<String> c1, String a2, List<String> c2
    ) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(c1.size(), c2.size()); i++) {
            if (i > 0) sb.append(" AND ");
            sb.append(a1).append('.').append(dialect.quoteIdentifier(c1.get(i)))
                    .append(" = ").append(a2).append('.').append(dialect.quoteIdentifier(c2.get(i)));
        }
        return sb.toString();
    }

    static String notNullPredicate(DatabaseDialect dialect, String alias, List<String> cols) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(" AND ");
            sb.append(alias).append('.').append(dialect.quoteIdentifier(cols.get(i))).append(" IS NOT NULL");
        }
        return sb.toString();
    }

    static String notExistsPredicate(
            DatabaseDialect dialect, String srcAlias, String targetTemp, String tgtAlias, List<String> cols
    ) {
        return "NOT EXISTS (SELECT 1 FROM " + targetTemp + " " + tgtAlias + " WHERE "
                + joinEquality(dialect, srcAlias, cols, tgtAlias, cols) + ")";
    }

    static List<String> colNames(List<ColumnDef> cols) {
        return cols.stream().map(ColumnDef::name).toList();
    }
}
