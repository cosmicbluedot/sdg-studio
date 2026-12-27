package dev.sdg.core.dialect;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.schema.ColumnDef;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Tier-A {@link DatabaseDialect} implementation for MariaDB (10.6+ / 11.x).
 */
@PublicApi
public final class MariaDbDialect implements DatabaseDialect {

    private static final DialectCapabilities CAPABILITIES = DialectCapabilities.builder()
            .supportsSchemas(true)
            .supportsCatalogs(true)
            .catalogIsSchema(true)
            .uppercaseCatalog(false)
            .identifierQuotes("`", "`")
            .supportsNativeArrays(false)
            .supportsStruct(false)
            .supportsJsonb(false)
            .supportsVector(true)
            .supportsCheckConstraints(true)
            .supportsForeignKeys(true)
            .supportsIdentity(true)
            .jdbcUrlPrefixes(List.of("jdbc:mariadb:"))
            .displayName("MariaDB")
            .build();

    private static final Pattern GENERATED_COL = Pattern.compile(
            "(?i)\\bGENERATED\\s+ALWAYS\\s+AS\\s*\\([^)]*\\)\\s*(STORED|VIRTUAL|PERSISTENT)?\\b");
    private static final Pattern SEQUENCE_STMT = Pattern.compile(
            "(?im)^\\s*CREATE\\s+(?:OR\\s+REPLACE\\s+)?SEQUENCE\\b[^;]*;?");
    private static final Pattern ENGINE_CLAUSE = Pattern.compile(
            "(?i)\\)\\s*(?:ENGINE\\s*=\\s*\\w+|DEFAULT\\s+CHARSET\\s*=\\s*\\w+|COLLATE\\s*=\\s*\\w+|AUTO_INCREMENT\\s*=\\s*\\d+)(?:\\s+(?:ENGINE\\s*=\\s*\\w+|DEFAULT\\s+CHARSET\\s*=\\s*\\w+|COLLATE\\s*=\\s*\\w+|AUTO_INCREMENT\\s*=\\s*\\d+))*");

    @Override
    public DialectId dialectId() {
        return DialectId.MARIADB;
    }

    @Override
    public DialectCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public String formatSqlLiteral(Object value, ColumnDef column) {
        if (value == null
                || value instanceof Boolean
                || value instanceof Number
                || value instanceof LocalDate
                || value instanceof LocalTime
                || value instanceof LocalDateTime) {
            return DatabaseDialect.super.formatSqlLiteral(value, column);
        }
        String raw = value instanceof java.util.Collection<?> || value instanceof java.util.Map<?, ?>
                || value instanceof float[] || value instanceof double[]
                ? stripOuterQuotes(DatabaseDialect.super.formatSqlLiteral(value, column))
                : value.toString();
        return "'" + escapeMySqlString(raw) + "'";
    }

    private static String stripOuterQuotes(String sqlLiteral) {
        if (sqlLiteral.length() >= 2 && sqlLiteral.startsWith("'") && sqlLiteral.endsWith("'")) {
            return sqlLiteral.substring(1, sqlLiteral.length() - 1).replace("''", "'");
        }
        return sqlLiteral;
    }

    private static String escapeMySqlString(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '\'' -> sb.append("''");
                case '\u0000' -> sb.append("\\0");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\u001a' -> sb.append("\\Z");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    @Override
    public String preprocessDdl(String rawDdl) {
        if (rawDdl == null) return "";
        String sql = SEQUENCE_STMT.matcher(rawDdl).replaceAll("");
        sql = GENERATED_COL.matcher(sql).replaceAll("");
        sql = ENGINE_CLAUSE.matcher(sql).replaceAll(")");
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
                WHERE tc.table_schema NOT IN ('mysql', 'information_schema', 'performance_schema', 'sys')
                """);
    }

    @Override
    public Optional<String> catalogEnumQuery() {
        return Optional.of("""
                SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, COLUMN_TYPE AS ENUM_VALUES
                FROM information_schema.columns
                WHERE DATA_TYPE = 'enum'
                  AND TABLE_SCHEMA NOT IN ('mysql', 'information_schema', 'performance_schema', 'sys')
                """);
    }

    @Override
    public Optional<String> catalogRowEstimateQuery() {
        return Optional.of("""
                SELECT TABLE_ROWS FROM information_schema.TABLES
                WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?
                """);
    }
}
