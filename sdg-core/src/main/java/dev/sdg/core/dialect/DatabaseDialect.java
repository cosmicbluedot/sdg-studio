package dev.sdg.core.dialect;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableId;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Pluggable SPI encapsulating SQL dialect behavior across built-in, Tier-A, and external plugin engines.
 */
@PublicApi
public interface DatabaseDialect {

    default DialectId dialectId() {
        return DialectId.from(type());
    }

    default DialectCapabilities capabilities() {
        return DialectCapabilities.defaults();
    }

    default DialectType type() {
        return dialectId().toLegacyTypeOrGeneric();
    }

    default String defaultSchema() {
        return null;
    }

    default String quoteIdentifier(String identifier) {
        DialectCapabilities caps = capabilities();
        String open = caps.identifierQuoteOpen();
        String close = caps.identifierQuoteClose();
        return open + identifier.replace(close, close + close) + close;
    }

    default String formatTableName(TableId tableId) {
        if (tableId.schema() == null || tableId.schema().isBlank()) {
            return quoteIdentifier(tableId.name());
        }
        return quoteIdentifier(tableId.schema()) + "." + quoteIdentifier(tableId.name());
    }

    /**
     * Normalizes dialect-specific DDL syntax (tablespaces, CCSID, GO batches, storage clauses, etc.)
     * into clean SQL statements suitable for JSqlParser while preserving table/column constraints.
     */
    default String preprocessDdl(String rawDdl) {
        return rawDdl == null ? "" : rawDdl;
    }

    /**
     * Maps a raw SQL type name (without length/precision parentheses) to a normalized {@link LogicalType}.
     */
    default LogicalType mapSqlType(String rawTypeName) {
        if (rawTypeName == null) return LogicalType.STRING;
        String trimmed = rawTypeName.trim();
        String upper = trimmed.toUpperCase(Locale.ROOT)
                .replaceAll("\\s*\\(\\s*\\)", "")
                .replaceAll("\\s+(UNSIGNED|IDENTITY)$", "")
                .trim();

        if (upper.endsWith("[]") || upper.equals("ARRAY") || upper.startsWith("ARRAY<")
                || upper.startsWith("ARRAY(") || upper.equals("LIST") || upper.startsWith("LIST<")) {
            return LogicalType.ARRAY;
        }
        if (upper.equals("STRUCT") || upper.startsWith("STRUCT<") || upper.startsWith("STRUCT(")
                || upper.startsWith("ROW(") || upper.startsWith("TUPLE(")) {
            return LogicalType.STRUCT;
        }
        if (upper.equals("VECTOR") || upper.startsWith("VECTOR(")
                || upper.matches("^(?:FLOAT|DOUBLE|REAL)\\s*\\[\\s*\\d+\\s*]$")) {
            return LogicalType.VECTOR;
        }

        return switch (upper) {
            case "CHAR", "CHARACTER", "BPCHAR", "NCHAR", "GRAPHIC" -> LogicalType.CHAR;
            case "VARCHAR", "VARCHAR2", "NVARCHAR", "NVARCHAR2", "VARGRAPHIC", "CHARACTER VARYING",
                 "TEXT", "NTEXT", "TINYTEXT", "ENUM", "SET" -> LogicalType.STRING;
            case "CLOB", "NCLOB", "LONGTEXT", "MEDIUMTEXT", "DBCLOB" -> LogicalType.CLOB;
            case "INT", "INTEGER", "SMALLINT", "TINYINT", "MEDIUMINT", "SERIAL", "SMALLSERIAL",
                 "INT2", "INT4", "UTINYINT", "USMALLINT", "UINTEGER" -> LogicalType.INTEGER;
            case "BIGINT", "BIGSERIAL", "INT8", "HUGEINT", "UBIGINT" -> LogicalType.BIGINT;
            case "DECIMAL", "DEC", "NUMERIC", "NUMBER", "MONEY", "SMALLMONEY" -> LogicalType.DECIMAL;
            case "FLOAT", "FLOAT4", "FLOAT8", "DOUBLE", "DOUBLE PRECISION", "REAL",
                 "BINARY_FLOAT", "BINARY_DOUBLE" -> LogicalType.DOUBLE;
            case "BOOL", "BOOLEAN", "BIT" -> LogicalType.BOOLEAN;
            case "DATE" -> LogicalType.DATE;
            case "TIME", "TIMETZ", "TIME WITH TIME ZONE", "TIME WITHOUT TIME ZONE" -> LogicalType.TIME;
            case "TIMESTAMP", "TIMESTMP", "DATETIME", "DATETIME2", "SMALLDATETIME", "TIMESTAMPTZ",
                 "TIMESTAMP WITH TIME ZONE", "TIMESTAMP WITHOUT TIME ZONE", "DATETIMEOFFSET" -> LogicalType.TIMESTAMP;
            case "UUID", "UNIQUEIDENTIFIER" -> LogicalType.UUID;
            case "JSON", "JSONB" -> LogicalType.JSON;
            case "XML", "XMLTYPE" -> LogicalType.XML;
            case "BINARY", "VARBINARY", "BLOB", "TINYBLOB", "MEDIUMBLOB", "LONGBLOB",
                 "BYTEA", "IMAGE", "RAW" -> LogicalType.BINARY;
            default -> {
                if (upper.startsWith("TIMESTAMP")) yield LogicalType.TIMESTAMP;
                if (upper.startsWith("TIME")) yield LogicalType.TIME;
                if (upper.startsWith("VARCHAR") || upper.startsWith("NVARCHAR")) yield LogicalType.STRING;
                if (upper.startsWith("CHAR") || upper.startsWith("NCHAR") || upper.startsWith("BPCHAR")) yield LogicalType.CHAR;
                if (upper.startsWith("DEC") || upper.startsWith("NUM")) yield LogicalType.DECIMAL;
                yield LogicalType.STRING;
            }
        };
    }

    /**
     * Formats a Java value as a SQL literal appropriate for this dialect.
     */
    default String formatSqlLiteral(Object value, ColumnDef column) {
        if (value == null) {
            return "NULL";
        }
        return switch (value) {
            case Boolean b -> formatBooleanLiteral(b);
            case Integer i -> i.toString();
            case Long l -> l.toString();
            case BigDecimal bd -> bd.toPlainString();
            case Number n -> n.toString();
            case LocalDate d -> formatDateLiteral(d);
            case LocalTime t -> "'" + DateTimeFormatter.ISO_LOCAL_TIME.format(t) + "'";
            case LocalDateTime dt -> formatTimestampLiteral(dt);
            case float[] fa -> formatNumericArrayString(fa);
            case double[] da -> formatNumericArrayString(da);
            case Collection<?> col -> formatCollectionLiteral(col);
            case Map<?, ?> map -> "'" + escapeSingleQuotes(toCompactJson(map)) + "'";
            default -> "'" + escapeSingleQuotes(value.toString()) + "'";
        };
    }

    private static String escapeSingleQuotes(String raw) {
        return raw.replace("\u0000", "").replace("'", "''");
    }

    private static String formatNumericArrayString(float[] fa) {
        StringBuilder sb = new StringBuilder("'[");
        for (int i = 0; i < fa.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(fa[i]);
        }
        return sb.append("]'").toString();
    }

    private static String formatNumericArrayString(double[] da) {
        StringBuilder sb = new StringBuilder("'[");
        for (int i = 0; i < da.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(da[i]);
        }
        return sb.append("]'").toString();
    }

    private static String formatCollectionLiteral(Collection<?> col) {
        StringBuilder sb = new StringBuilder("[");
        int idx = 0;
        for (Object item : col) {
            if (idx++ > 0) sb.append(',');
            sb.append(toJsonValue(item));
        }
        sb.append(']');
        return "'" + escapeSingleQuotes(sb.toString()) + "'";
    }

    private static String toCompactJson(Map<?, ?> map) {
        StringBuilder sb = new StringBuilder("{");
        int idx = 0;
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (idx++ > 0) sb.append(',');
            sb.append('"').append(escapeJsonString(String.valueOf(e.getKey()))).append("\":");
            sb.append(toJsonValue(e.getValue()));
        }
        return sb.append('}').toString();
    }

    private static String toJsonValue(Object v) {
        if (v == null) return "null";
        if (v instanceof Number || v instanceof Boolean) return v.toString();
        if (v instanceof Map<?, ?> m) return toCompactJson(m);
        if (v instanceof Collection<?> c) {
            StringBuilder sb = new StringBuilder("[");
            int i = 0;
            for (Object item : c) {
                if (i++ > 0) sb.append(',');
                sb.append(toJsonValue(item));
            }
            return sb.append(']').toString();
        }
        return "\"" + escapeJsonString(v.toString()) + "\"";
    }

    private static String escapeJsonString(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    default String formatBooleanLiteral(boolean value) {
        return value ? "TRUE" : "FALSE";
    }

    default String formatDateLiteral(LocalDate date) {
        return "'" + DateTimeFormatter.ISO_LOCAL_DATE.format(date) + "'";
    }

    default String formatTimestampLiteral(LocalDateTime ts) {
        return "'" + DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").format(ts) + "'";
    }

    default Optional<String> catalogCheckConstraintQuery() {
        return Optional.empty();
    }

    default Optional<String> catalogEnumQuery() {
        return Optional.empty();
    }

    default Optional<String> catalogSystemMaintainedColumnsQuery() {
        return Optional.empty();
    }

    default Optional<String> catalogHistoryTablesQuery() {
        return Optional.empty();
    }

    default Optional<String> catalogRowEstimateQuery() {
        return Optional.empty();
    }
}
