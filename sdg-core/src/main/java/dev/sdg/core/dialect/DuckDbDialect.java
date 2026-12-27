package dev.sdg.core.dialect;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableId;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Tier-A {@link DatabaseDialect} implementation for DuckDB (in-process & analytical Parquet SQL).
 */
@PublicApi
public final class DuckDbDialect implements DatabaseDialect {

    private static final DialectCapabilities CAPABILITIES = DialectCapabilities.builder()
            .supportsSchemas(true)
            .supportsCatalogs(true)
            .catalogIsSchema(false)
            .uppercaseCatalog(false)
            .identifierQuotes("\"", "\"")
            .supportsNativeArrays(true)
            .supportsStruct(true)
            .supportsJsonb(false)
            .supportsVector(true)
            .supportsCheckConstraints(true)
            .supportsForeignKeys(true)
            .supportsIdentity(true)
            .jdbcUrlPrefixes(List.of("jdbc:duckdb:"))
            .displayName("DuckDB")
            .build();

    private static final Pattern CREATE_SEQUENCE = Pattern.compile(
            "(?im)^\\s*CREATE\\s+(?:OR\\s+REPLACE\\s+)?SEQUENCE\\b[^;]*;?");
    private static final Pattern NEXTVAL_DEFAULT = Pattern.compile(
            "(?i)\\bDEFAULT\\s+nextval\\s*\\([^)]*\\)");

    @Override
    public DialectId dialectId() {
        return DialectId.DUCKDB;
    }

    @Override
    public DialectCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public String defaultSchema() {
        return "main";
    }

    @Override
    public LogicalType mapSqlType(String rawTypeName) {
        if (rawTypeName == null) return LogicalType.STRING;
        String upper = rawTypeName.trim().toUpperCase(Locale.ROOT);
        if (upper.equals("HUGEINT") || upper.equals("UBIGINT") || upper.equals("INT8")) return LogicalType.BIGINT;
        if (upper.equals("UTINYINT") || upper.equals("USMALLINT") || upper.equals("UINTEGER")
                || upper.equals("INT1") || upper.equals("INT2") || upper.equals("INT4")) {
            return LogicalType.INTEGER;
        }
        if (upper.equals("FLOAT4") || upper.equals("FLOAT8") || upper.equals("FLOAT")) return LogicalType.DOUBLE;
        if (upper.matches("^(?:FLOAT|DOUBLE)\\s*\\[\\s*\\d+\\s*]$")) return LogicalType.VECTOR;
        if (upper.equals("LIST") || upper.startsWith("LIST<") || upper.endsWith("[]")) return LogicalType.ARRAY;
        if (upper.equals("STRUCT") || upper.startsWith("STRUCT(") || upper.startsWith("STRUCT<")) return LogicalType.STRUCT;
        return DatabaseDialect.super.mapSqlType(rawTypeName);
    }

    @Override
    public String formatSqlLiteral(Object value, ColumnDef column) {
        if (column != null && column.logicalType() == LogicalType.ARRAY && value instanceof Collection<?> col) {
            StringBuilder sb = new StringBuilder("[");
            int idx = 0;
            for (Object item : col) {
                if (idx++ > 0) sb.append(", ");
                sb.append(DatabaseDialect.super.formatSqlLiteral(item, null));
            }
            return sb.append(']').toString();
        }
        if (column != null && column.logicalType() == LogicalType.VECTOR && value instanceof Collection<?> col) {
            StringBuilder sb = new StringBuilder("[");
            int idx = 0;
            for (Object item : col) {
                if (idx++ > 0) sb.append(", ");
                sb.append(item);
            }
            return sb.append(']').toString();
        }
        return DatabaseDialect.super.formatSqlLiteral(value, column);
    }

    @Override
    public String preprocessDdl(String rawDdl) {
        if (rawDdl == null) return "";
        String sql = CREATE_SEQUENCE.matcher(rawDdl).replaceAll("");
        sql = NEXTVAL_DEFAULT.matcher(sql).replaceAll("");
        return sql;
    }

    public String copyFromParquetSql(TableId table, String parquetPath) {
        String escapedPath = parquetPath.replace("'", "''");
        return "COPY " + formatTableName(table) + " FROM '" + escapedPath + "' (FORMAT PARQUET)";
    }
}
