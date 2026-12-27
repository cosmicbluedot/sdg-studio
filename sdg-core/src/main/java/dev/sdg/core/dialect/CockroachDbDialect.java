package dev.sdg.core.dialect;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Tier-A {@link DatabaseDialect} implementation for CockroachDB (PostgreSQL wire-compatible).
 */
@PublicApi
public final class CockroachDbDialect implements DatabaseDialect {

    private static final DialectCapabilities CAPABILITIES = DialectCapabilities.builder()
            .supportsSchemas(true)
            .supportsCatalogs(true)
            .catalogIsSchema(false)
            .uppercaseCatalog(false)
            .identifierQuotes("\"", "\"")
            .supportsNativeArrays(true)
            .supportsStruct(false)
            .supportsJsonb(true)
            .supportsVector(false)
            .supportsCheckConstraints(true)
            .supportsForeignKeys(true)
            .supportsIdentity(true)
            .jdbcUrlPrefixes(List.of("jdbc:cockroachdb:"))
            .displayName("CockroachDB")
            .build();

    private static final Pattern GENERATED_IDENTITY = Pattern.compile(
            "(?i)\\bGENERATED\\s+(ALWAYS|BY\\s+DEFAULT)\\s+AS\\s+IDENTITY\\b");
    private static final Pattern GENERATED_STORED = Pattern.compile(
            "(?i)\\bGENERATED\\s+ALWAYS\\s+AS\\s*\\([^)]*\\)\\s*STORED\\b");
    private static final Pattern FAMILY_CLAUSE = Pattern.compile(
            "(?i),\\s*FAMILY\\s+(?:\"?\\w+\"?\\s*)?\\([^)]*\\)");
    private static final Pattern INDEX_CLAUSE = Pattern.compile(
            "(?i),\\s*INDEX\\s+(?:\"?\\w+\"?\\s*)?\\([^)]*\\)(?:\\s+STORING\\s*\\([^)]*\\))?");
    private static final Pattern INTERLEAVE_CLAUSE = Pattern.compile(
            "(?i)\\s+INTERLEAVE\\s+IN\\s+PARENT\\s+[\\w.\"]+\\s*\\([^)]*\\)(?:\\s+ON\\s+DELETE\\s+(?:CASCADE|RESTRICT))?");
    private static final Pattern STORING_CLAUSE = Pattern.compile(
            "(?i)\\s+STORING\\s*\\([^)]*\\)");

    @Override
    public DialectId dialectId() {
        return DialectId.COCKROACHDB;
    }

    @Override
    public DialectCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public String defaultSchema() {
        return "public";
    }

    @Override
    public LogicalType mapSqlType(String rawTypeName) {
        if (rawTypeName == null) return LogicalType.STRING;
        String upper = rawTypeName.trim().toUpperCase(Locale.ROOT);
        if (upper.equals("INT8") || upper.equals("INT64") || upper.equals("SERIAL8")) return LogicalType.BIGINT;
        if (upper.equals("INT4") || upper.equals("INT2") || upper.equals("SERIAL4")) return LogicalType.INTEGER;
        if (upper.equals("STRING")) return LogicalType.STRING;
        if (upper.equals("BYTES")) return LogicalType.BINARY;
        if (upper.equals("FLOAT8")) return LogicalType.DOUBLE;
        return DatabaseDialect.super.mapSqlType(rawTypeName);
    }

    @Override
    public String formatSqlLiteral(Object value, ColumnDef column) {
        if (value instanceof Collection<?> col && column != null && column.logicalType() == LogicalType.ARRAY) {
            StringBuilder sb = new StringBuilder("ARRAY[");
            int idx = 0;
            for (Object item : col) {
                if (idx++ > 0) sb.append(", ");
                sb.append(DatabaseDialect.super.formatSqlLiteral(item, null));
            }
            return sb.append(']').toString();
        }
        return DatabaseDialect.super.formatSqlLiteral(value, column);
    }

    @Override
    public String preprocessDdl(String rawDdl) {
        if (rawDdl == null) return "";
        String sql = FAMILY_CLAUSE.matcher(rawDdl).replaceAll("");
        sql = INDEX_CLAUSE.matcher(sql).replaceAll("");
        sql = INTERLEAVE_CLAUSE.matcher(sql).replaceAll("");
        sql = STORING_CLAUSE.matcher(sql).replaceAll("");
        sql = GENERATED_STORED.matcher(sql).replaceAll("");
        sql = GENERATED_IDENTITY.matcher(sql).replaceAll("");
        return sql;
    }

    @Override
    public Optional<String> catalogCheckConstraintQuery() {
        return Optional.of("""
                SELECT tc.table_schema AS TABLE_SCHEMA, tc.table_name AS TABLE_NAME,
                       cc.constraint_name AS CONSTRAINT_NAME, cc.check_clause AS CHECK_CLAUSE
                FROM information_schema.check_constraints cc
                JOIN information_schema.table_constraints tc
                  ON cc.constraint_name = tc.constraint_name AND cc.constraint_schema = tc.constraint_schema
                WHERE tc.table_schema NOT IN ('pg_catalog', 'information_schema', 'crdb_internal', 'pg_extension')
                  AND cc.check_clause NOT LIKE '% IS NOT NULL'
                """);
    }

    @Override
    public Optional<String> catalogEnumQuery() {
        return Optional.of("""
                SELECT n.nspname AS TABLE_SCHEMA, c.relname AS TABLE_NAME, a.attname AS COLUMN_NAME,
                       string_agg(e.enumlabel, chr(31) ORDER BY e.enumsortorder) AS ENUM_VALUES
                FROM pg_attribute a
                JOIN pg_class c ON a.attrelid = c.oid AND c.relkind IN ('r', 'p')
                JOIN pg_namespace n ON c.relnamespace = n.oid
                JOIN pg_type t ON a.atttypid = t.oid
                JOIN pg_enum e ON t.oid = e.enumtypid
                WHERE a.attnum > 0 AND NOT a.attisdropped
                  AND n.nspname NOT IN ('pg_catalog', 'information_schema', 'crdb_internal')
                GROUP BY n.nspname, c.relname, a.attname
                """);
    }

    @Override
    public Optional<String> catalogRowEstimateQuery() {
        return Optional.of("""
                SELECT c.reltuples::bigint FROM pg_class c
                JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = ? AND c.relname = ?
                """);
    }
}
