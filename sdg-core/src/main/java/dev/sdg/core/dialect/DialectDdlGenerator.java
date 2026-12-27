package dev.sdg.core.dialect;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.schema.*;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Pure, deterministic, zero-JDBC multi-dialect DDL generator emitting schema creation,
 * {@code DROP TABLE}, {@code CREATE TABLE}, and {@code ALTER TABLE ... ADD CONSTRAINT FOREIGN KEY}
 * statements across built-in, Tier-A, and plugin {@link DialectId} targets.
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
     * Ordered DDL bundle produced by {@link #generate(DialectId, List, DdlOptions)}.
     */
    public record GeneratedDdlBundle(
            DialectType dialect,
            DialectId dialectId,
            List<String> dropStatements,
            List<String> schemaStatements,
            List<String> createTableStatements,
            List<String> foreignKeyStatements
    ) {
        public GeneratedDdlBundle(
                DialectType dialect,
                List<String> dropStatements,
                List<String> schemaStatements,
                List<String> createTableStatements,
                List<String> foreignKeyStatements
        ) {
            this(dialect == null ? DialectType.GENERIC : dialect,
                    DialectId.from(dialect),
                    dropStatements, schemaStatements, createTableStatements, foreignKeyStatements);
        }

        public GeneratedDdlBundle(
                DialectId dialectId,
                List<String> dropStatements,
                List<String> schemaStatements,
                List<String> createTableStatements,
                List<String> foreignKeyStatements
        ) {
            this((dialectId == null ? DialectId.GENERIC : dialectId).toLegacyTypeOrGeneric(),
                    dialectId == null ? DialectId.GENERIC : dialectId,
                    dropStatements, schemaStatements, createTableStatements, foreignKeyStatements);
        }

        public GeneratedDdlBundle {
            dialectId = dialectId == null ? DialectId.from(dialect) : dialectId;
            dialect = dialect == null ? dialectId.toLegacyTypeOrGeneric() : dialect;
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

    public static GeneratedDdlBundle generate(
            DialectType dialectType,
            List<TableDef> tablesInTopologicalOrder,
            DdlOptions options
    ) {
        return generate(DialectId.from(dialectType), tablesInTopologicalOrder, options);
    }

    /** Generates deterministic, fully quoted multi-dialect DDL for tables in topological order. */
    public static GeneratedDdlBundle generate(
            DialectId dialectId,
            List<TableDef> tablesInTopologicalOrder,
            DdlOptions options
    ) {
        DialectId resolvedId = dialectId == null ? DialectId.GENERIC : dialectId;
        DatabaseDialect dialect = DialectRegistry.get(resolvedId);
        DdlOptions opts = options == null ? DdlOptions.safeAdditive(true) : options;
        List<TableDef> tables = tablesInTopologicalOrder == null ? List.of() : tablesInTopologicalOrder;

        List<String> drops = opts.includeDropStatements()
                ? buildDropStatements(resolvedId, dialect, tables) : List.of();
        List<String> schemas = opts.includeSchemaCreation()
                ? buildSchemaStatements(resolvedId, dialect, tables) : List.of();

        Set<TableId> knownTables = new HashSet<>(tables.size());
        for (TableDef table : tables) {
            knownTables.add(table.id());
        }

        List<String> creates = new ArrayList<>(tables.size());
        List<String> foreignKeys = new ArrayList<>();
        boolean emitFks = dialect.capabilities().supportsForeignKeys();
        for (TableDef table : tables) {
            creates.add(buildCreateTable(resolvedId, dialect, table, opts.includeCheckConstraints()));
            if (emitFks) {
                appendForeignKeys(dialect, table, knownTables, foreignKeys);
            }
        }
        return new GeneratedDdlBundle(resolvedId, drops, schemas, creates, foreignKeys);
    }

    private static List<String> buildDropStatements(
            DialectId id, DatabaseDialect dialect, List<TableDef> tables
    ) {
        List<String> drops = new ArrayList<>(tables.size());
        for (int i = tables.size() - 1; i >= 0; i--) {
            String tbl = dialect.formatTableName(tables.get(i).id());
            drops.add(switch (id.id()) {
                case "POSTGRESQL", "COCKROACHDB" -> "DROP TABLE IF EXISTS " + tbl + " CASCADE";
                case "ORACLE" -> "DROP TABLE IF EXISTS " + tbl + " CASCADE CONSTRAINTS";
                case "DB2_LUW", "DB2_ZOS" -> "DROP TABLE " + tbl;
                default -> "DROP TABLE IF EXISTS " + tbl;
            });
        }
        return drops;
    }

    private static List<String> buildSchemaStatements(
            DialectId id, DatabaseDialect dialect, List<TableDef> tables
    ) {
        Map<String, String> distinctSchemas = new LinkedHashMap<>();
        for (TableDef table : tables) {
            String schema = table.id().schema();
            if (schema != null && !isDefaultSchema(id, dialect, schema)) {
                distinctSchemas.putIfAbsent(schema.toUpperCase(Locale.ROOT), schema);
            }
        }
        List<String> statements = new ArrayList<>(distinctSchemas.size());
        for (String schema : distinctSchemas.values()) {
            String quoted = dialect.quoteIdentifier(schema);
            String stmt = switch (id.id()) {
                case "SQL_SERVER" -> "IF SCHEMA_ID('" + schema.replace("'", "''")
                        + "') IS NULL EXEC('CREATE SCHEMA " + quoted.replace("'", "''") + "')";
                case "DB2_LUW", "DB2_ZOS" -> "CREATE SCHEMA " + quoted;
                case "ORACLE" -> null;
                case "CLICKHOUSE" -> "CREATE DATABASE IF NOT EXISTS " + quoted;
                default -> "CREATE SCHEMA IF NOT EXISTS " + quoted;
            };
            if (stmt != null) {
                statements.add(stmt);
            }
        }
        return statements;
    }

    private static boolean isDefaultSchema(DialectId id, DatabaseDialect dialect, String schema) {
        String defaultSchema = dialect.defaultSchema();
        if (defaultSchema != null && defaultSchema.equalsIgnoreCase(schema)) {
            return true;
        }
        return (DialectId.DB2_LUW.equals(id) || DialectId.DB2_ZOS.equals(id))
                && "SYSIBM".equalsIgnoreCase(schema);
    }

    private static String buildCreateTable(
            DialectId id, DatabaseDialect dialect, TableDef table, boolean includeChecks
    ) {
        Set<String> indexedColsUpper = collectIndexedColumnsUpper(table);
        List<String> defs = new ArrayList<>();
        boolean isMysqlFamily = DialectId.MYSQL.equals(id) || DialectId.MARIADB.equals(id);
        boolean isClickHouse = DialectId.CLICKHOUSE.equals(id);

        for (ColumnDef col : table.columns()) {
            boolean isPk = table.isPrimaryKeyColumn(col.name());
            boolean indexed = indexedColsUpper.contains(col.name().toUpperCase(Locale.ROOT));
            String typeSql = DialectColumnTypeMapper.mapColumnType(id, col, indexed);
            if (isClickHouse) {
                boolean isNullable = col.nullable() && !isPk;
                String chType = isNullable ? "Nullable(" + typeSql + ")" : typeSql;
                defs.add(dialect.quoteIdentifier(col.name()) + " " + chType);
                continue;
            }
            String nullability = (!col.nullable() || isPk) ? " NOT NULL" : "";
            String identityClause = DialectColumnTypeMapper.buildIdentityClause(id, col);
            String colDdl = isMysqlFamily
                    ? dialect.quoteIdentifier(col.name()) + " " + typeSql + nullability + identityClause
                    : dialect.quoteIdentifier(col.name()) + " " + typeSql + identityClause + nullability;
            defs.add(colDdl);
        }

        if (!isClickHouse && !table.primaryKeyColumns().isEmpty()) {
            defs.add("PRIMARY KEY (" + joinQuoted(dialect, table.primaryKeyColumns()) + ")");
        }

        if (!isClickHouse) {
            for (UniqueConstraintDef uk : table.uniqueConstraints()) {
                if (!uk.primaryKey() && !matchesColumnListIgnoreCase(uk.columns(), table.primaryKeyColumns())) {
                    defs.add("CONSTRAINT " + dialect.quoteIdentifier(uk.name())
                            + " UNIQUE (" + joinQuoted(dialect, uk.columns()) + ")");
                }
            }
        }

        if (includeChecks && dialect.capabilities().supportsCheckConstraints()) {
            for (CheckConstraintDef ck : table.checkConstraints()) {
                String expr = sanitizePortableCheckExpression(id, ck.expression());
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
        if (isMysqlFamily) {
            ddl.append(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        } else if (isClickHouse) {
            String orderBy = table.primaryKeyColumns().isEmpty()
                    ? "tuple()"
                    : "(" + joinQuoted(dialect, table.primaryKeyColumns()) + ")";
            ddl.append(" ENGINE = MergeTree() ORDER BY ").append(orderBy);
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

    private static String sanitizePortableCheckExpression(DialectId id, String rawExpression) {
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
        if (!DialectId.POSTGRESQL.equals(id) && !DialectId.COCKROACHDB.equals(id)
                && (outside.contains("::") || PG_ANY_ARRAY.matcher(outside).find())) {
            return null;
        }
        if (!DialectId.MYSQL.equals(id) && !DialectId.MARIADB.equals(id)
                && (MYSQL_CHARSET_PREFIX.matcher(expr).find() || outside.indexOf('`') >= 0)) {
            return null;
        }
        if (!DialectId.SQL_SERVER.equals(id) && SQLSERVER_BRACKET_IDENT.matcher(outside).find()) {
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
