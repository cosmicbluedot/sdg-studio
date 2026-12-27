package dev.sdg.exporters;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Locale;

/**
 * Typed JDBC parameter binding, generated-key extraction, and SQL {@code INSERT} building
 * helpers extracted from {@link JdbcBatchExporter}.
 */
final class JdbcBatchSqlHelper {

    private JdbcBatchSqlHelper() {}

    static String buildInsertSql(DatabaseDialect dialect, TableDef table, List<ColumnDef> cols, boolean overridingSystemValue) {
        StringBuilder sb = new StringBuilder("INSERT INTO ")
                .append(dialect.formatTableName(table.id()))
                .append(" (");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(dialect.quoteIdentifier(cols.get(i).name()));
        }
        sb.append(overridingSystemValue ? ") OVERRIDING SYSTEM VALUE VALUES (" : ") VALUES (");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append('?');
        }
        sb.append(')');
        return sb.toString();
    }

    static ColumnDef findSingleIdentityPk(TableDef table) {
        if (table.primaryKeyColumns().size() != 1) return null;
        return table.findColumn(table.primaryKeyColumns().getFirst())
                .filter(ColumnDef::identity)
                .orElse(null);
    }

    static Object readGeneratedKey(PreparedStatement ps, ColumnDef idCol, Object fallback) throws SQLException {
        try (ResultSet keys = ps.getGeneratedKeys()) {
            if (keys.next()) {
                Object raw = keys.getObject(1);
                if (raw instanceof Number n) {
                    return switch (idCol.logicalType()) {
                        case INTEGER -> n.intValue();
                        case BIGINT -> n.longValue();
                        case DECIMAL -> new BigDecimal(n.toString());
                        default -> n;
                    };
                }
                return raw;
            }
        }
        return fallback;
    }

    static void setTypedParameter(DatabaseDialect dialect, PreparedStatement ps, int index, Object value, ColumnDef col) throws SQLException {
        if (value == null) {
            ps.setNull(index, jdbcSqlType(col));
            return;
        }
        if (dialect.type() == DialectType.POSTGRESQL && col != null && value instanceof String s) {
            if (col.logicalType() == LogicalType.UUID
                    || col.logicalType() == LogicalType.JSON
                    || isCustomPostgresEnum(col)) {
                ps.setObject(index, s, Types.OTHER);
                return;
            }
        }
        switch (value) {
            case LocalDate d -> ps.setDate(index, java.sql.Date.valueOf(d));
            case LocalTime t -> ps.setTime(index, java.sql.Time.valueOf(t));
            case LocalDateTime dt -> ps.setTimestamp(index, Timestamp.valueOf(dt));
            case BigDecimal bd -> ps.setBigDecimal(index, bd);
            case Integer i -> ps.setInt(index, i);
            case Long l -> ps.setLong(index, l);
            case Double d -> ps.setDouble(index, d);
            case Boolean b -> ps.setBoolean(index, b);
            default -> ps.setObject(index, value);
        }
    }

    private static int jdbcSqlType(ColumnDef col) {
        if (col == null || col.logicalType() == null) return Types.VARCHAR;
        return switch (col.logicalType()) {
            case INTEGER -> Types.INTEGER;
            case BIGINT -> Types.BIGINT;
            case DECIMAL -> Types.DECIMAL;
            case DOUBLE -> Types.DOUBLE;
            case BOOLEAN -> Types.BOOLEAN;
            case CHAR -> Types.CHAR;
            case STRING, UUID, JSON, XML -> Types.VARCHAR;
            case CLOB -> Types.CLOB;
            case BINARY -> Types.VARBINARY;
            case DATE -> Types.DATE;
            case TIME -> Types.TIME;
            case TIMESTAMP -> Types.TIMESTAMP;
        };
    }

    private static boolean isCustomPostgresEnum(ColumnDef col) {
        if (col.logicalType() != LogicalType.STRING || col.rawSqlType() == null) return false;
        String upper = col.rawSqlType().trim().toUpperCase(Locale.ROOT);
        return !(upper.startsWith("VARCHAR") || upper.startsWith("CHAR") || upper.equals("BPCHAR")
                || upper.equals("TEXT") || upper.equals("NAME") || upper.equals("CITEXT"));
    }
}
