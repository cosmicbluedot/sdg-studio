package dev.sdg.core.dialect;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tier-A {@link DatabaseDialect} implementation for ClickHouse.
 */
@PublicApi
public final class ClickHouseDialect implements DatabaseDialect {

    private static final DialectCapabilities CAPABILITIES = DialectCapabilities.builder()
            .supportsSchemas(true)
            .supportsCatalogs(false)
            .catalogIsSchema(false)
            .uppercaseCatalog(false)
            .identifierQuotes("\"", "\"")
            .supportsNativeArrays(true)
            .supportsStruct(true)
            .supportsJsonb(false)
            .supportsVector(true)
            .supportsCheckConstraints(false)
            .supportsForeignKeys(false)
            .supportsIdentity(false)
            .jdbcUrlPrefixes(List.of("jdbc:clickhouse:", "jdbc:ch:"))
            .displayName("ClickHouse")
            .build();

    private static final Pattern WRAPPER_TYPE = Pattern.compile(
            "(?i)\\b(?:Nullable|LowCardinality)\\s*\\(([^()]+(?:\\([^()]*\\))?)\\)");
    private static final Pattern CH_TABLE_OPTIONS = Pattern.compile(
            "(?is)\\)\\s*(?:ENGINE\\s*=\\s*[^;]+)");

    @Override
    public DialectId dialectId() {
        return DialectId.CLICKHOUSE;
    }

    @Override
    public DialectCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public String defaultSchema() {
        return "default";
    }

    @Override
    public LogicalType mapSqlType(String rawTypeName) {
        if (rawTypeName == null) return LogicalType.STRING;
        String unwrapped = unwrapClickHouseModifiers(rawTypeName.trim());
        String upper = unwrapped.toUpperCase(Locale.ROOT);
        if (upper.startsWith("ARRAY(") && (upper.contains("FLOAT32") || upper.contains("FLOAT64"))) {
            return LogicalType.VECTOR;
        }
        if (upper.startsWith("ARRAY(") || upper.equals("ARRAY")) {
            return LogicalType.ARRAY;
        }
        if (upper.startsWith("TUPLE(") || upper.equals("TUPLE")) {
            return LogicalType.STRUCT;
        }
        if (upper.startsWith("FIXEDSTRING")) return LogicalType.CHAR;
        if (upper.startsWith("DATETIME64") || upper.equals("DATETIME")) return LogicalType.TIMESTAMP;
        if (upper.equals("DATE32")) return LogicalType.DATE;
        if (upper.equals("INT8") || upper.equals("INT16") || upper.equals("INT32")
                || upper.equals("UINT8") || upper.equals("UINT16") || upper.equals("UINT32")) {
            return LogicalType.INTEGER;
        }
        if (upper.equals("INT64") || upper.equals("INT128") || upper.equals("INT256")
                || upper.equals("UINT64") || upper.equals("UINT128") || upper.equals("UINT256")) {
            return LogicalType.BIGINT;
        }
        if (upper.equals("FLOAT32") || upper.equals("FLOAT64")) return LogicalType.DOUBLE;
        if (upper.startsWith("DECIMAL")) return LogicalType.DECIMAL;
        return DatabaseDialect.super.mapSqlType(unwrapped);
    }

    public static String unwrapClickHouseModifiers(String typeName) {
        String current = typeName.trim();
        for (int i = 0; i < 4; i++) {
            String upper = current.toUpperCase(Locale.ROOT);
            if (upper.startsWith("NULLABLE(") && current.endsWith(")")) {
                current = current.substring("Nullable(".length(), current.length() - 1).trim();
            } else if (upper.startsWith("LOWCARDINALITY(") && current.endsWith(")")) {
                current = current.substring("LowCardinality(".length(), current.length() - 1).trim();
            } else {
                break;
            }
        }
        return current;
    }

    @Override
    public String formatSqlLiteral(Object value, ColumnDef column) {
        if (column != null && (column.logicalType() == LogicalType.ARRAY || column.logicalType() == LogicalType.VECTOR)
                && value instanceof Collection<?> col) {
            StringBuilder sb = new StringBuilder("[");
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
        String sql = rawDdl;
        for (int i = 0; i < 3; i++) {
            Matcher m = WRAPPER_TYPE.matcher(sql);
            if (!m.find()) break;
            sql = m.replaceAll("$1");
        }
        sql = CH_TABLE_OPTIONS.matcher(sql).replaceAll(")");
        return sql;
    }
}
