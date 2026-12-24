package dev.sdg.core.dialect;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.schema.*;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Pure, deterministic, zero-JDBC multi-dialect DDL generator emitting schema creation,
 * {@code DROP TABLE}, {@code CREATE TABLE}, and {@code ALTER TABLE ... ADD CONSTRAINT FOREIGN KEY}
 * statements across all seven {@link DialectType} targets.
 * <p>
 * Foreign keys are always emitted in {@link GeneratedDdlBundle#foreignKeyStatements()} as
 * {@code ALTER TABLE ... ADD CONSTRAINT} statements so self-referencing and cyclic foreign keys
 * work reliably across every relational engine. Callers honoring {@link DdlOptions#deferForeignKeys()}
 * execute {@link GeneratedDdlBundle#preLoadStatements()} before loading rows and
 * {@link GeneratedDdlBundle#foreignKeyStatements()} afterward, or {@link GeneratedDdlBundle#allStatementsInOrder()}
 * upfront when {@code deferForeignKeys} is {@code false}.
 */
@PublicApi
public final class DialectDdlGenerator {

    private static final Pattern PG_ANY_ARRAY = Pattern.compile("(?i)\\bANY\\s*\\(\\s*\\(?\\s*ARRAY\\b");
    private static final Pattern MYSQL_CHARSET_PREFIX = Pattern.compile("(?i)(?:^|[^A-Za-z0-9_])_[a-z0-9_]+'");
    private static final Pattern SQLSERVER_BRACKET_IDENT = Pattern.compile("\\[[A-Za-z_][A-Za-z0-9_ ]*]");

    private DialectDdlGenerator() {}

    /** Controls which DDL sections are generated and whether FKs are intended to be deferred. */
    public record DdlOptions(
            boolean includeSchemaCreation,
            boolean includeCheckConstraints,
            boolean deferForeignKeys,
            boolean includeDropStatements
    ) {
        public static DdlOptions safeAdditive(boolean deferForeignKeys) {
            return new DdlOptions(true, true, deferForeignKeys, false);
        }

        public static DdlOptions cleanRecreate(boolean deferForeignKeys) {
            return new DdlOptions(true, true, deferForeignKeys, true);
        }
    }

    /**
     * Ordered DDL bundle produced by {@link #generate(DialectType, List, DdlOptions)}.
     * Individual statements omit trailing semicolons for JDBC execution; {@link #toSqlScript()}
     * renders a formatted script terminated with {@code ;\n}.
     */
    public record GeneratedDdlBundle(
            DialectType dialect,
            List<String> dropStatements,
            List<String> schemaStatements,
            List<String> createTableStatements,
            List<String> foreignKeyStatements
    ) {
        public GeneratedDdlBundle {
            dialect = Objects.requireNonNull(dialect, "dialect must not be null");
            dropStatements = dropStatements == null ? List.of() : List.copyOf(dropStatements);
            schemaStatements = schemaStatements == null ? List.of() : List.copyOf(schemaStatements);
            createTableStatements = createTableStatements == null ? List.of() : List.copyOf(createTableStatements);
            foreignKeyStatements = foreignKeyStatements == null ? List.of() : List.copyOf(foreignKeyStatements);
        }

        public List<String> allStatementsInOrder() {
            List<String> pre = preLoadStatements();
            List<String> all = new ArrayList<>(pre.size() + foreignKeyStatements.size());
            all.addAll(pre);
            all.addAll(foreignKeyStatements);
            return List.copyOf(all);
        }

        public List<String> preLoadStatements() {
            List<String> pre = new ArrayList<>(
                    schemaStatements.size() + dropStatements.size() + createTableStatements.size());
            pre.addAll(schemaStatements);
            pre.addAll(dropStatements);
            pre.addAll(createTableStatements);
            return List.copyOf(pre);
        }

        public String toSqlScript() {
            List<String> all = allStatementsInOrder();
            if (all.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (String stmt : all) {
                sb.append(stmt).append(";\n");
            }
            return sb.toString();
        }
    }

    /** Generates deterministic, fully quoted multi-dialect DDL for tables in topological order. */
    public static GeneratedDdlBundle generate(
            DialectType dialectType,
            List<TableDef> tablesInTopologicalOrder,
            DdlOptions options
    ) {
        DialectType resolvedType = dialectType == null ? DialectType.GENERIC : dialectType;
        DatabaseDialect dialect = DialectRegistry.get(resolvedType);
        DdlOptions opts = options == null ? DdlOptions.safeAdditive(true) : options;
        List<TableDef> tables = tablesInTopologicalOrder == null ? List.of() : tablesInTopologicalOrder;

        List<String> drops = opts.includeDropStatements()
                ? buildDropStatements(resolvedType, dialect, tables) : List.of();
        List<String> schemas = opts.includeSchemaCreation()
                ? buildSchemaStatements(resolvedType, dialect, tables) : List.of();

        Set<TableId> knownTables = new HashSet<>(tables.size());
        for (TableDef table : tables) {
            knownTables.add(table.id());
        }

        List<String> creates = new ArrayList<>(tables.size());
        List<String> foreignKeys = new ArrayList<>();
        for (TableDef table : tables) {
            creates.add(buildCreateTable(resolvedType, dialect, table, opts.includeCheckConstraints()));
            appendForeignKeys(dialect, table, knownTables, foreignKeys);
        }
        return new GeneratedDdlBundle(resolvedType, drops, schemas, creates, foreignKeys);
    }

    private static List<String> buildDropStatements(
            DialectType type, DatabaseDialect dialect, List<TableDef> tables
    ) {
        List<String> drops = new ArrayList<>(tables.size());
        for (int i = tables.size() - 1; i >= 0; i--) {
            String tbl = dialect.formatTableName(tables.get(i).id());
            drops.add(switch (type) {
                case POSTGRESQL -> "DROP TABLE IF EXISTS " + tbl + " CASCADE";
                case ORACLE -> "DROP TABLE IF EXISTS " + tbl + " CASCADE CONSTRAINTS";
                case DB2_LUW, DB2_ZOS -> "DROP TABLE " + tbl;
                case MYSQL, SQL_SERVER, GENERIC -> "DROP TABLE IF EXISTS " + tbl;
            });
        }
        return drops;
    }

    private static List<String> buildSchemaStatements(
            DialectType type, DatabaseDialect dialect, List<TableDef> tables
    ) {
        Map<String, String> distinctSchemas = new LinkedHashMap<>();
        for (TableDef table : tables) {
            String schema = table.id().schema();
            if (schema != null && !isDefaultSchema(type, dialect, schema)) {
                distinctSchemas.putIfAbsent(schema.toUpperCase(Locale.ROOT), schema);
            }
        }
        List<String> statements = new ArrayList<>(distinctSchemas.size());
        for (String schema : distinctSchemas.values()) {
            String quoted = dialect.quoteIdentifier(schema);
            String stmt = switch (type) {
                case POSTGRESQL, MYSQL, GENERIC -> "CREATE SCHEMA IF NOT EXISTS " + quoted;
                case SQL_SERVER -> "IF SCHEMA_ID('" + schema.replace("'", "''")
                        + "') IS NULL EXEC('CREATE SCHEMA " + quoted.replace("'", "''") + "')";
                case DB2_LUW, DB2_ZOS -> "CREATE SCHEMA " + quoted;
                case ORACLE -> null;
            };
            if (stmt != null) {
                statements.add(stmt);
            }
        }
        return statements;
    }

    private static boolean isDefaultSchema(DialectType type, DatabaseDialect dialect, String schema) {
        String defaultSchema = dialect.defaultSchema();
        if (defaultSchema != null && defaultSchema.equalsIgnoreCase(schema)) {
            return true;
        }
        return (type == DialectType.DB2_LUW || type == DialectType.DB2_ZOS)
                && "SYSIBM".equalsIgnoreCase(schema);
    }

    private static String buildCreateTable(
            DialectType type, DatabaseDialect dialect, TableDef table, boolean includeChecks
    ) {
        Set<String> indexedColsUpper = collectIndexedColumnsUpper(table);
        List<String> defs = new ArrayList<>();

        for (ColumnDef col : table.columns()) {
            boolean isPk = table.isPrimaryKeyColumn(col.name());
            boolean indexed = indexedColsUpper.contains(col.name().toUpperCase(Locale.ROOT));
            String nullability = (!col.nullable() || isPk) ? " NOT NULL" : "";
            String identityClause = buildIdentityClause(type, col);
            String colDdl = (type == DialectType.MYSQL)
                    ? dialect.quoteIdentifier(col.name()) + " " + mapColumnType(type, col, indexed) + nullability + identityClause
                    : dialect.quoteIdentifier(col.name()) + " " + mapColumnType(type, col, indexed) + identityClause + nullability;
            defs.add(colDdl);
        }

        if (!table.primaryKeyColumns().isEmpty()) {
            defs.add("PRIMARY KEY (" + joinQuoted(dialect, table.primaryKeyColumns()) + ")");
        }

        for (UniqueConstraintDef uk : table.uniqueConstraints()) {
            if (!uk.primaryKey() && !matchesColumnListIgnoreCase(uk.columns(), table.primaryKeyColumns())) {
                defs.add("CONSTRAINT " + dialect.quoteIdentifier(uk.name())
                        + " UNIQUE (" + joinQuoted(dialect, uk.columns()) + ")");
            }
        }

        if (includeChecks) {
            for (CheckConstraintDef ck : table.checkConstraints()) {
                String expr = sanitizePortableCheckExpression(type, ck.expression());
                if (expr != null) {
                    defs.add("CONSTRAINT " + dialect.quoteIdentifier(ck.name()) + " CHECK (" + expr + ")");
                }
            }
        }

        StringBuilder ddl = new StringBuilder();
        ddl.append("CREATE TABLE ").append(dialect.formatTableName(table.id())).append(" (\n");
        for (int i = 0; i < defs.size(); i++) {
            ddl.append("    ").append(defs.get(i));
            if (i < defs.size() - 1) {
                ddl.append(',');
            }
            ddl.append('\n');
        }
        ddl.append(')');
        if (type == DialectType.MYSQL) {
            ddl.append(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        }
        return ddl.toString();
    }

    private static void appendForeignKeys(
            DatabaseDialect dialect, TableDef table, Set<TableId> knownTables, List<String> foreignKeys
    ) {
        for (ForeignKeyDef fk : table.foreignKeys()) {
            if (!knownTables.contains(fk.targetTable()) && fk.targetTable().schema() == null) {
                continue;
            }
            foreignKeys.add("ALTER TABLE " + dialect.formatTableName(table.id())
                    + " ADD CONSTRAINT " + dialect.quoteIdentifier(fk.name())
                    + " FOREIGN KEY (" + joinQuoted(dialect, fk.sourceColumns()) + ")"
                    + " REFERENCES " + dialect.formatTableName(fk.targetTable())
                    + " (" + joinQuoted(dialect, fk.targetColumns()) + ")");
        }
    }

    private static Set<String> collectIndexedColumnsUpper(TableDef table) {
        Set<String> cols = new HashSet<>();
        table.primaryKeyColumns().forEach(c -> cols.add(c.toUpperCase(Locale.ROOT)));
        table.uniqueConstraints().forEach(uk -> uk.columns().forEach(c -> cols.add(c.toUpperCase(Locale.ROOT))));
        table.foreignKeys().forEach(fk -> fk.sourceColumns().forEach(c -> cols.add(c.toUpperCase(Locale.ROOT))));
        return cols;
    }

    private static String buildIdentityClause(DialectType dialect, ColumnDef col) {
        if (!col.identity()) {
            return "";
        }
        LogicalType lt = col.logicalType();
        if (lt != LogicalType.INTEGER && lt != LogicalType.BIGINT && lt != LogicalType.DECIMAL) {
            return "";
        }
        return switch (dialect) {
            case SQL_SERVER -> " IDENTITY(1,1)";
            case MYSQL -> " AUTO_INCREMENT";
            case POSTGRESQL, ORACLE, DB2_LUW, DB2_ZOS, GENERIC -> " GENERATED BY DEFAULT AS IDENTITY";
        };
    }

    private static String mapColumnType(DialectType dialect, ColumnDef col, boolean indexed) {
        return switch (col.logicalType()) {
            case CHAR -> charType(dialect, col);
            case STRING -> stringType(dialect, col, indexed);
            case CLOB -> clobType(dialect, indexed);
            case INTEGER -> switch (dialect) {
                case ORACLE -> "NUMBER(10)";
                case MYSQL, SQL_SERVER -> "INT";
                case POSTGRESQL, DB2_LUW, DB2_ZOS, GENERIC -> "INTEGER";
            };
            case BIGINT -> dialect == DialectType.ORACLE ? "NUMBER(19)" : "BIGINT";
            case DECIMAL -> decimalType(dialect, col);
            case DOUBLE -> switch (dialect) {
                case POSTGRESQL, GENERIC -> "DOUBLE PRECISION";
                case MYSQL, DB2_LUW, DB2_ZOS -> "DOUBLE";
                case SQL_SERVER -> "FLOAT";
                case ORACLE -> "BINARY_DOUBLE";
            };
            case BOOLEAN -> switch (dialect) {
                case SQL_SERVER -> "BIT";
                case ORACLE -> "NUMBER(1)";
                case DB2_ZOS -> "SMALLINT";
                case POSTGRESQL, MYSQL, DB2_LUW, GENERIC -> "BOOLEAN";
            };
            case DATE -> "DATE";
            case TIME -> dialect == DialectType.ORACLE ? "VARCHAR2(16)" : "TIME";
            case TIMESTAMP -> switch (dialect) {
                case MYSQL -> "DATETIME";
                case SQL_SERVER -> "DATETIME2";
                case POSTGRESQL, ORACLE, DB2_LUW, DB2_ZOS, GENERIC -> "TIMESTAMP";
            };
            case UUID -> switch (dialect) {
                case POSTGRESQL -> "UUID";
                case SQL_SERVER -> "UNIQUEIDENTIFIER";
                case MYSQL, DB2_LUW, DB2_ZOS -> "CHAR(36)";
                case ORACLE -> "VARCHAR2(36)";
                case GENERIC -> "VARCHAR(36)";
            };
            case JSON -> switch (dialect) {
                case POSTGRESQL -> "JSONB";
                case MYSQL -> "JSON";
                case SQL_SERVER -> "NVARCHAR(MAX)";
                case ORACLE, DB2_LUW, DB2_ZOS, GENERIC -> "CLOB";
            };
            case XML -> switch (dialect) {
                case POSTGRESQL, SQL_SERVER, DB2_LUW, DB2_ZOS -> "XML";
                case ORACLE -> "XMLTYPE";
                case MYSQL -> "LONGTEXT";
                case GENERIC -> "CLOB";
            };
            case BINARY -> binaryType(dialect, col, indexed);
        };
    }

    private static String charType(DialectType dialect, ColumnDef col) {
        int maxLen = switch (dialect) {
            case SQL_SERVER -> 4_000;
            case ORACLE -> 2_000;
            case DB2_LUW, DB2_ZOS -> 254;
            case POSTGRESQL, MYSQL, GENERIC -> 255;
        };
        int len = (col.length() != null && col.length() > 0) ? Math.min(col.length(), maxLen) : 1;
        return (dialect == DialectType.SQL_SERVER ? "NCHAR(" : "CHAR(") + len + ")";
    }

    private static String stringType(DialectType dialect, ColumnDef col, boolean indexed) {
        int len = (col.length() != null && col.length() > 0) ? col.length() : 255;
        return switch (dialect) {
            case POSTGRESQL -> (len > 65_535 && !indexed) ? "TEXT" : "VARCHAR(" + Math.min(len, 65_535) + ")";
            case MYSQL -> len > 16_383
                    ? (indexed ? "VARCHAR(255)" : "TEXT")
                    : "VARCHAR(" + (indexed ? Math.min(len, 255) : len) + ")";
            case SQL_SERVER -> len > 4_000
                    ? (indexed ? "NVARCHAR(450)" : "NVARCHAR(MAX)")
                    : "NVARCHAR(" + (indexed ? Math.min(len, 450) : len) + ")";
            case ORACLE -> len > 4_000
                    ? (indexed ? "VARCHAR2(4000)" : "CLOB")
                    : "VARCHAR2(" + len + ")";
            case DB2_LUW, DB2_ZOS -> len > 32_672
                    ? (indexed ? "VARCHAR(255)" : "CLOB")
                    : "VARCHAR(" + len + ")";
            case GENERIC -> (indexed && len > 32_672)
                    ? "VARCHAR(255)"
                    : (len > 65_535 ? "CLOB" : "VARCHAR(" + len + ")");
        };
    }

    private static String clobType(DialectType dialect, boolean indexed) {
        return switch (dialect) {
            case POSTGRESQL -> "TEXT";
            case MYSQL -> indexed ? "VARCHAR(255)" : "LONGTEXT";
            case SQL_SERVER -> indexed ? "NVARCHAR(450)" : "NVARCHAR(MAX)";
            case ORACLE -> indexed ? "VARCHAR2(4000)" : "CLOB";
            case DB2_LUW, DB2_ZOS, GENERIC -> indexed ? "VARCHAR(255)" : "CLOB";
        };
    }

    private static String decimalType(DialectType dialect, ColumnDef col) {
        int maxPrecision = switch (dialect) {
            case MYSQL -> 65;
            case DB2_LUW, DB2_ZOS -> 31;
            case POSTGRESQL, SQL_SERVER, ORACLE, GENERIC -> 38;
        };
        int precision = (col.precision() != null && col.precision() > 0)
                ? Math.min(col.precision(), maxPrecision) : 18;
        int scale = (col.scale() != null && col.scale() >= 0)
                ? Math.min(col.scale(), precision) : 2;
        String sqlName = switch (dialect) {
            case POSTGRESQL -> "NUMERIC";
            case ORACLE -> "NUMBER";
            case MYSQL, SQL_SERVER, DB2_LUW, DB2_ZOS, GENERIC -> "DECIMAL";
        };
        return sqlName + "(" + precision + ", " + scale + ")";
    }

    private static String binaryType(DialectType dialect, ColumnDef col, boolean indexed) {
        int len = (col.length() != null && col.length() > 0) ? col.length() : 0;
        return switch (dialect) {
            case POSTGRESQL -> "BYTEA";
            case MYSQL -> (len > 0 && len <= 65_535)
                    ? "VARBINARY(" + (indexed ? Math.min(len, 255) : len) + ")"
                    : (indexed ? "VARBINARY(255)" : "LONGBLOB");
            case SQL_SERVER -> (len > 0 && len <= 8_000)
                    ? "VARBINARY(" + (indexed ? Math.min(len, 900) : len) + ")"
                    : (indexed ? "VARBINARY(900)" : "VARBINARY(MAX)");
            case ORACLE, DB2_LUW, DB2_ZOS, GENERIC -> "BLOB";
        };
    }

    private static String sanitizePortableCheckExpression(DialectType targetDialect, String rawExpression) {
        if (rawExpression == null || rawExpression.indexOf('\0') >= 0) {
            return null;
        }
        String expr = rawExpression.trim();
        if (expr.isEmpty() || expr.contains(";") || expr.contains("--")
                || expr.contains("/*") || expr.contains("*/")) {
            return null;
        }
        String outside = extractOutsideSingleQuotedLiterals(expr);
        if (outside == null) {
            return null;
        }
        if (targetDialect != DialectType.POSTGRESQL
                && (outside.contains("::") || PG_ANY_ARRAY.matcher(outside).find())) {
            return null;
        }
        if (targetDialect != DialectType.MYSQL
                && (MYSQL_CHARSET_PREFIX.matcher(expr).find() || outside.indexOf('`') >= 0)) {
            return null;
        }
        if (targetDialect != DialectType.SQL_SERVER
                && SQLSERVER_BRACKET_IDENT.matcher(outside).find()) {
            return null;
        }
        return expr;
    }

    private static String extractOutsideSingleQuotedLiterals(String sql) {
        StringBuilder outside = new StringBuilder(sql.length());
        boolean inQuote = false;
        int parenDepth = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                if (inQuote && i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                    i++;
                    continue;
                }
                inQuote = !inQuote;
                outside.append(' ');
            } else if (!inQuote) {
                if (c == '(') {
                    parenDepth++;
                } else if (c == ')' && --parenDepth < 0) {
                    return null;
                }
                outside.append(c);
            }
        }
        return (inQuote || parenDepth != 0) ? null : outside.toString();
    }

    private static boolean matchesColumnListIgnoreCase(List<String> left, List<String> right) {
        if (left.size() != right.size()) {
            return false;
        }
        for (int i = 0; i < left.size(); i++) {
            if (!left.get(i).equalsIgnoreCase(right.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static String joinQuoted(DatabaseDialect dialect, List<String> identifiers) {
        return identifiers.stream().map(dialect::quoteIdentifier).collect(Collectors.joining(", "));
    }
}
