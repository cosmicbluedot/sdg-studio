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
import java.util.Locale;
import java.util.Optional;

/**
 * Pluggable SPI encapsulating SQL dialect quirks across DB2 z/OS, DB2 LUW, SQL Server,
 * PostgreSQL, MySQL, and Oracle.
 */
@PublicApi
public interface DatabaseDialect {

    DialectType type();

    default String defaultSchema() {
        return null;
    }

    default String quoteIdentifier(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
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
        String upper = rawTypeName.trim().toUpperCase(Locale.ROOT)
                .replaceAll("\\s*\\(\\s*\\)", "")
                .replaceAll("\\s+(UNSIGNED|IDENTITY)$", "")
                .trim();
        return switch (upper) {
            case "CHAR", "CHARACTER", "BPCHAR", "NCHAR", "GRAPHIC" -> LogicalType.CHAR;
            case "VARCHAR", "VARCHAR2", "NVARCHAR", "NVARCHAR2", "VARGRAPHIC", "CHARACTER VARYING",
                 "TEXT", "NTEXT", "TINYTEXT", "ENUM", "SET" -> LogicalType.STRING;
            case "CLOB", "NCLOB", "LONGTEXT", "MEDIUMTEXT", "DBCLOB" -> LogicalType.CLOB;
            case "INT", "INTEGER", "SMALLINT", "TINYINT", "MEDIUMINT", "SERIAL", "SMALLSERIAL",
                 "INT2", "INT4" -> LogicalType.INTEGER;
            case "BIGINT", "BIGSERIAL", "INT8" -> LogicalType.BIGINT;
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
            default -> "'" + value.toString().replace("\u0000", "").replace("'", "''") + "'";
        };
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

    /**
     * Optional dialect-specific SQL query to inspect CHECK constraints from system catalogs.
     * Expected result columns: TABLE_SCHEMA, TABLE_NAME, CONSTRAINT_NAME, CHECK_CLAUSE.
     */
    default Optional<String> catalogCheckConstraintQuery() {
        return Optional.empty();
    }

    /**
     * Optional dialect-specific SQL query to inspect native database ENUM column allowed values.
     * Expected result columns: TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, ENUM_VALUES.
     */
    default Optional<String> catalogEnumQuery() {
        return Optional.empty();
    }

    /**
     * Optional dialect-specific SQL query to inspect system-maintained / temporal / hidden columns
     * that must not be supplied in INSERT statements.
     * Expected result columns: TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME.
     */
    default Optional<String> catalogSystemMaintainedColumnsQuery() {
        return Optional.empty();
    }

    /**
     * Optional dialect-specific SQL query returning read-only temporal history tables that should be
     * excluded from schema discovery and introspection.
     * Expected result columns: TABLE_SCHEMA, TABLE_NAME.
     */
    default Optional<String> catalogHistoryTablesQuery() {
        return Optional.empty();
    }

    /**
     * Optional dialect-specific SQL query returning an approximate row count from system catalog
     * statistics without scanning the table ({@code SELECT COUNT(*)}).
     * Expects two positional {@code ?} parameters: {@code (schema, table)} and a single numeric
     * column ({@code estimated_rows}), returning {@code < 0} when statistics are unavailable.
     */
    default Optional<String> catalogRowEstimateQuery() {
        return Optional.empty();
    }
}
