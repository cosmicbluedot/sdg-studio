package dev.sdg.exporters;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ColumnTypeSpec;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic warehouse DDL and bulk-load script generator for Snowflake, BigQuery,
 * Databricks Delta Lake, and Amazon Redshift over Parquet / Delta outputs.
 */
public final class WarehouseDdlGenerator {

    public enum WarehouseTarget {
        SNOWFLAKE,
        BIGQUERY,
        DATABRICKS,
        REDSHIFT
    }

    public record WarehouseOptions(
            WarehouseTarget target,
            String catalog,
            String schema,
            String stageOrBucket,
            String uriPrefix,
            String iamRole,
            boolean copyIntoForDatabricks
    ) {
        public WarehouseOptions {
            target = Objects.requireNonNull(target, "target must not be null");
        }

        public static WarehouseOptions defaults(WarehouseTarget target) {
            return new WarehouseOptions(target, null, null, null, null, null, false);
        }

        public WarehouseOptions withStage(String stage) {
            return new WarehouseOptions(target, catalog, schema, stage, uriPrefix, iamRole, copyIntoForDatabricks);
        }

        public WarehouseOptions withUriPrefix(String prefix) {
            return new WarehouseOptions(target, catalog, schema, stageOrBucket, prefix, iamRole, copyIntoForDatabricks);
        }

        public WarehouseOptions withIamRole(String role) {
            return new WarehouseOptions(target, catalog, schema, stageOrBucket, uriPrefix, role, copyIntoForDatabricks);
        }
    }

    public record WarehouseScriptBundle(
            WarehouseTarget target,
            String fileName,
            String sqlScript,
            Map<String, String> statementsByTable
    ) {}

    private WarehouseDdlGenerator() {}

    public static WarehouseScriptBundle generate(List<TableDef> tables, WarehouseOptions options) {
        Objects.requireNonNull(tables, "tables must not be null");
        Objects.requireNonNull(options, "options must not be null");
        validateOptions(options);

        StringBuilder allSql = new StringBuilder();
        allSql.append("-- Warehouse DDL & Load Script (target=").append(options.target()).append(")\n\n");
        Map<String, String> byTable = new LinkedHashMap<>();

        for (TableDef table : tables) {
            String stmt = generateForTable(table, options);
            byTable.put(table.id().qualifiedName(), stmt);
            allSql.append(stmt).append('\n');
        }
        String fileName = "load-" + options.target().name().toLowerCase(Locale.ROOT) + ".sql";
        return new WarehouseScriptBundle(options.target(), fileName, allSql.toString(), Map.copyOf(byTable));
    }

    public static Path writeScript(Path outputDir, List<TableDef> tables, WarehouseOptions options) throws IOException {
        Objects.requireNonNull(outputDir, "outputDir must not be null");
        Files.createDirectories(outputDir);
        WarehouseScriptBundle bundle = generate(tables, options);
        Path targetFile = outputDir.resolve(bundle.fileName());
        Files.writeString(targetFile, bundle.sqlScript(), StandardCharsets.UTF_8);
        return targetFile;
    }

    public static String generateForTable(TableDef table, WarehouseOptions options) {
        Objects.requireNonNull(table, "table must not be null");
        Objects.requireNonNull(options, "options must not be null");
        validateOptions(options);

        return switch (options.target()) {
            case SNOWFLAKE -> buildSnowflake(table, options);
            case BIGQUERY -> buildBigQuery(table, options);
            case DATABRICKS -> buildDatabricks(table, options);
            case REDSHIFT -> buildRedshift(table, options);
        };
    }

    private static String buildSnowflake(TableDef table, WarehouseOptions opts) {
        String tableRef = formatDoubleQuotedTable(table, opts.schema(), "PUBLIC");
        String stage = sanitizeLiteralToken(firstNonBlank(opts.stageOrBucket(), "SDG_STAGE"), "stage");
        if (stage.startsWith("@")) {
            stage = stage.substring(1);
        }
        String prefix = sanitizeOptionalPrefix(opts.uriPrefix());
        String filePart = parquetFileName(table);
        String stagePath = prefix.isEmpty() ? "@" + stage + "/" + filePart : "@" + stage + "/" + prefix + "/" + filePart;

        StringBuilder sb = new StringBuilder();
        sb.append(buildCreateTableIfNotExists(table, tableRef, WarehouseTarget.SNOWFLAKE)).append("\n");
        sb.append("COPY INTO ").append(tableRef)
                .append(" FROM '").append(escapeSingleQuotes(stagePath)).append("'")
                .append(" FILE_FORMAT = (TYPE = PARQUET)")
                .append(" MATCH_BY_COLUMN_NAME = CASE_INSENSITIVE;\n");
        return sb.toString();
    }

    private static String buildBigQuery(TableDef table, WarehouseOptions opts) {
        String dataset = validateIdent(firstNonBlank(opts.schema(), table.id().schema(), "sdg_dataset"), "dataset");
        String tbl = validateIdent(table.id().name(), "table");
        String qualified = "`" + dataset + "." + tbl + "`";

        String uriBase = firstNonBlank(opts.uriPrefix(), opts.stageOrBucket(), "gs://sdg-staging");
        validateNoControlChars(uriBase, "uriPrefix");
        String gsUri = normalizeSchemeUri(uriBase, "gs://") + "/" + parquetFileName(table);

        StringBuilder sb = new StringBuilder();
        sb.append(buildCreateTableIfNotExists(table, qualified, WarehouseTarget.BIGQUERY)).append("\n");
        sb.append("LOAD DATA OVERWRITE ").append(qualified)
                .append(" FROM FILES (format = 'PARQUET', uris = ['")
                .append(escapeSingleQuotes(gsUri)).append("']);\n");
        return sb.toString();
    }

    private static String buildDatabricks(TableDef table, WarehouseOptions opts) {
        String catalog = validateIdent(firstNonBlank(opts.catalog(), "main"), "catalog");
        String schema = validateIdent(firstNonBlank(opts.schema(), table.id().schema(), "default"), "schema");
        String tbl = validateIdent(table.id().name(), "table");
        String qualified = "`" + catalog + "`.`" + schema + "`.`" + tbl + "`";

        String uriBase = firstNonBlank(opts.uriPrefix(), opts.stageOrBucket(), "s3://sdg-delta");
        validateNoControlChars(uriBase, "uriPrefix");
        String cleanBase = stripTrailingSlashes(uriBase);
        String tableDirName = sanitizePathSegment(table.id().sqlName());

        if (opts.copyIntoForDatabricks()) {
            String parquetUri = cleanBase + "/" + parquetFileName(table);
            return buildCreateTableIfNotExists(table, qualified, WarehouseTarget.DATABRICKS) + "\n"
                    + "COPY INTO " + qualified + " FROM '" + escapeSingleQuotes(parquetUri)
                    + "' FILEFORMAT = PARQUET;\n";
        }
        String deltaUri = cleanBase + "/" + tableDirName;
        return "CREATE TABLE IF NOT EXISTS " + qualified
                + " USING DELTA LOCATION '" + escapeSingleQuotes(deltaUri) + "';\n";
    }

    private static String buildRedshift(TableDef table, WarehouseOptions opts) {
        String schema = firstNonBlank(opts.schema(), table.id().schema(), "public");
        String tableRef = formatDoubleQuotedTable(table, schema, "public");

        String uriBase = firstNonBlank(opts.uriPrefix(), opts.stageOrBucket(), "s3://sdg-staging");
        validateNoControlChars(uriBase, "uriPrefix");
        String s3Uri = normalizeSchemeUri(uriBase, "s3://") + "/" + parquetFileName(table);

        String role = firstNonBlank(opts.iamRole(), "arn:aws:iam::000000000000:role/sdg-redshift-load");
        validateNoControlChars(role, "iamRole");

        StringBuilder sb = new StringBuilder();
        sb.append(buildCreateTableIfNotExists(table, tableRef, WarehouseTarget.REDSHIFT)).append("\n");
        sb.append("COPY ").append(tableRef)
                .append(" FROM '").append(escapeSingleQuotes(s3Uri)).append("'")
                .append(" IAM_ROLE '").append(escapeSingleQuotes(role)).append("'")
                .append(" FORMAT AS PARQUET;\n");
        return sb.toString();
    }

    private static String buildCreateTableIfNotExists(TableDef table, String tableRef, WarehouseTarget target) {
        List<ColumnDef> cols = table.generatableColumns();
        if (cols.isEmpty()) {
            cols = table.columns();
        }
        StringBuilder sb = new StringBuilder("CREATE TABLE IF NOT EXISTS ").append(tableRef).append(" (\n");
        for (int i = 0; i < cols.size(); i++) {
            ColumnDef col = cols.get(i);
            String colName = quoteColumn(col.name(), target);
            String sqlType = mapColumnType(col, target);
            sb.append("  ").append(colName).append(' ').append(sqlType);
            if (!col.nullable() && target != WarehouseTarget.BIGQUERY) {
                sb.append(" NOT NULL");
            }
            if (i + 1 < cols.size()) {
                sb.append(',');
            }
            sb.append('\n');
        }
        sb.append(");");
        return sb.toString();
    }

    private static String mapColumnType(ColumnDef col, WarehouseTarget target) {
        ColumnTypeSpec spec = col.effectiveTypeSpec();
        if (spec.kind() == ColumnTypeSpec.Kind.VECTOR) {
            return switch (target) {
                case SNOWFLAKE -> "VECTOR(FLOAT, " + (spec.vectorDimensions() != null ? spec.vectorDimensions() : 128) + ")";
                case BIGQUERY -> "ARRAY<FLOAT64>";
                case DATABRICKS -> "ARRAY<FLOAT>";
                case REDSHIFT -> "SUPER";
            };
        }
        if (spec.kind() == ColumnTypeSpec.Kind.ARRAY) {
            return switch (target) {
                case SNOWFLAKE -> "ARRAY";
                case BIGQUERY -> "ARRAY<" + mapScalarType(
                        spec.elementType() != null && spec.elementType().scalarType() != null
                                ? spec.elementType().scalarType() : LogicalType.STRING, null, target) + ">";
                case DATABRICKS -> "ARRAY<" + mapScalarType(
                        spec.elementType() != null && spec.elementType().scalarType() != null
                                ? spec.elementType().scalarType() : LogicalType.STRING, null, target) + ">";
                case REDSHIFT -> "SUPER";
            };
        }
        if (spec.kind() == ColumnTypeSpec.Kind.STRUCT) {
            return switch (target) {
                case SNOWFLAKE -> "OBJECT";
                case BIGQUERY -> buildBigQueryStructType(spec);
                case DATABRICKS -> buildDatabricksStructType(spec);
                case REDSHIFT -> "SUPER";
            };
        }
        if (spec.kind() == ColumnTypeSpec.Kind.JSONB || col.logicalType() == LogicalType.JSON) {
            return switch (target) {
                case SNOWFLAKE -> "VARIANT";
                case BIGQUERY -> "JSON";
                case DATABRICKS -> "STRING";
                case REDSHIFT -> "SUPER";
            };
        }
        return mapScalarType(col.logicalType(), col, target);
    }

    private static String buildBigQueryStructType(ColumnTypeSpec spec) {
        if (spec.fields().isEmpty()) {
            return "STRUCT<id INT64, label STRING>";
        }
        List<String> parts = new ArrayList<>(spec.fields().size());
        for (ColumnTypeSpec.StructField sf : spec.fields()) {
            String fName = validateIdent(sf.name(), "struct field");
            LogicalType lt = sf.type().scalarType() != null ? sf.type().scalarType() : LogicalType.STRING;
            parts.add("`" + fName + "` " + mapScalarType(lt, null, WarehouseTarget.BIGQUERY));
        }
        return "STRUCT<" + String.join(", ", parts) + ">";
    }

    private static String buildDatabricksStructType(ColumnTypeSpec spec) {
        if (spec.fields().isEmpty()) {
            return "STRUCT<id: BIGINT, label: STRING>";
        }
        List<String> parts = new ArrayList<>(spec.fields().size());
        for (ColumnTypeSpec.StructField sf : spec.fields()) {
            String fName = validateIdent(sf.name(), "struct field");
            LogicalType lt = sf.type().scalarType() != null ? sf.type().scalarType() : LogicalType.STRING;
            parts.add("`" + fName + "`: " + mapScalarType(lt, null, WarehouseTarget.DATABRICKS));
        }
        return "STRUCT<" + String.join(", ", parts) + ">";
    }

    private static String mapScalarType(LogicalType lt, ColumnDef col, WarehouseTarget target) {
        int p = (col != null && col.precision() != null && col.precision() > 0) ? Math.min(col.precision(), 38) : 18;
        int s = (col != null && col.scale() != null && col.scale() >= 0) ? Math.min(col.scale(), p) : 4;
        int len = (col != null && col.length() != null && col.length() > 0) ? Math.min(col.length(), 65535) : 255;
        return switch (target) {
            case SNOWFLAKE -> switch (lt) {
                case INTEGER -> "INTEGER";
                case BIGINT -> "BIGINT";
                case DECIMAL -> "NUMBER(" + p + "," + s + ")";
                case DOUBLE -> "DOUBLE";
                case BOOLEAN -> "BOOLEAN";
                case DATE -> "DATE";
                case TIME -> "TIME";
                case TIMESTAMP -> "TIMESTAMP_NTZ";
                case BINARY -> "BINARY";
                case JSON -> "VARIANT";
                default -> "VARCHAR(" + len + ")";
            };
            case BIGQUERY -> switch (lt) {
                case INTEGER, BIGINT -> "INT64";
                case DECIMAL -> "NUMERIC(" + p + "," + s + ")";
                case DOUBLE -> "FLOAT64";
                case BOOLEAN -> "BOOL";
                case DATE -> "DATE";
                case TIME -> "TIME";
                case TIMESTAMP -> "TIMESTAMP";
                case BINARY -> "BYTES";
                case JSON -> "JSON";
                default -> "STRING";
            };
            case DATABRICKS -> switch (lt) {
                case INTEGER -> "INT";
                case BIGINT -> "BIGINT";
                case DECIMAL -> "DECIMAL(" + p + "," + s + ")";
                case DOUBLE -> "DOUBLE";
                case BOOLEAN -> "BOOLEAN";
                case DATE -> "DATE";
                case TIMESTAMP -> "TIMESTAMP";
                case BINARY -> "BINARY";
                default -> "STRING";
            };
            case REDSHIFT -> switch (lt) {
                case INTEGER -> "INTEGER";
                case BIGINT -> "BIGINT";
                case DECIMAL -> "DECIMAL(" + p + "," + s + ")";
                case DOUBLE -> "DOUBLE PRECISION";
                case BOOLEAN -> "BOOLEAN";
                case DATE -> "DATE";
                case TIME -> "TIME";
                case TIMESTAMP -> "TIMESTAMP";
                case BINARY -> "VARBYTE";
                case JSON -> "SUPER";
                default -> "VARCHAR(" + len + ")";
            };
        };
    }

    private static String formatDoubleQuotedTable(TableDef table, String overrideSchema, String fallbackSchema) {
        String schema = firstNonBlank(overrideSchema, table.id().schema(), fallbackSchema);
        String tbl = validateIdent(table.id().name(), "table");
        if (schema == null || schema.isBlank()) {
            return quoteDouble(tbl);
        }
        return quoteDouble(validateIdent(schema, "schema")) + "." + quoteDouble(tbl);
    }

    private static String quoteColumn(String name, WarehouseTarget target) {
        String clean = validateIdent(name, "column");
        return switch (target) {
            case SNOWFLAKE, REDSHIFT -> quoteDouble(clean);
            case BIGQUERY, DATABRICKS -> "`" + clean + "`";
        };
    }

    private static String quoteDouble(String ident) {
        return "\"" + ident.replace("\"", "\"\"") + "\"";
    }

    private static void validateOptions(WarehouseOptions opts) {
        if (opts.catalog() != null && !opts.catalog().isBlank()) {
            validateIdent(opts.catalog(), "catalog");
        }
        if (opts.schema() != null && !opts.schema().isBlank()) {
            validateIdent(opts.schema(), "schema");
        }
        if (opts.stageOrBucket() != null) {
            validateNoControlChars(opts.stageOrBucket(), "stageOrBucket");
        }
        if (opts.uriPrefix() != null) {
            validateNoControlChars(opts.uriPrefix(), "uriPrefix");
        }
        if (opts.iamRole() != null) {
            validateNoControlChars(opts.iamRole(), "iamRole");
        }
    }

    private static String validateIdent(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(label + " identifier must not be blank");
        }
        validateNoControlChars(raw, label);
        String trimmed = raw.trim();
        if (trimmed.indexOf('`') >= 0 || trimmed.indexOf(';') >= 0) {
            throw new IllegalArgumentException("Invalid character in " + label + " identifier: " + trimmed);
        }
        return trimmed;
    }

    private static String sanitizeLiteralToken(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        validateNoControlChars(raw, label);
        return stripTrailingSlashes(raw.trim());
    }

    private static String sanitizeOptionalPrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        validateNoControlChars(raw, "uriPrefix");
        String s = raw.trim();
        while (s.startsWith("/")) s = s.substring(1);
        return stripTrailingSlashes(s);
    }

    private static void validateNoControlChars(String value, String field) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\u0000' || c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("Control or NUL character forbidden in " + field);
            }
        }
    }

    private static String escapeSingleQuotes(String raw) {
        validateNoControlChars(raw, "SQL literal");
        return raw.replace("'", "''");
    }

    private static String normalizeSchemeUri(String uriBase, String schemePrefix) {
        String trimmed = stripTrailingSlashes(uriBase.trim());
        if (trimmed.contains("://")) {
            return trimmed;
        }
        while (trimmed.startsWith("/")) trimmed = trimmed.substring(1);
        return schemePrefix + trimmed;
    }

    private static String stripTrailingSlashes(String s) {
        String out = s;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    private static String parquetFileName(TableDef table) {
        String ds = table.id().dataSource();
        String tbl = sanitizePathSegment(table.id().sqlName()) + ".parquet";
        return (ds != null && !ds.isBlank()) ? sanitizePathSegment(ds) + "/" + tbl : tbl;
    }

    private static String sanitizePathSegment(String raw) {
        return raw.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return null;
    }
}
