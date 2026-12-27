package dev.sdg.core.parser;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.schema.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared JDBC catalog query helper used by {@link JdbcSchemaIntrospector} and {@link JdbcDependencyResolver}.
 */
final class JdbcCatalogMetadataHelper {

    private static final Logger log = LoggerFactory.getLogger(JdbcCatalogMetadataHelper.class);
    private static final Pattern ENUM_QUOTED_VALUE = Pattern.compile("'([^']*(?:''[^']*)*)'");

    private JdbcCatalogMetadataHelper() {}

    static final class TableBuilder {
        final TableId id;
        final List<ColumnDef> columns = new ArrayList<>();
        final List<String> primaryKeyColumns = new ArrayList<>();
        final List<UniqueConstraintDef> uniqueConstraints = new ArrayList<>();
        final List<ForeignKeyDef> foreignKeys = new ArrayList<>();
        final List<CheckConstraintDef> checkConstraints = new ArrayList<>();

        TableBuilder(TableId id) {
            this.id = id;
        }

        TableDef build() {
            List<UniqueConstraintDef> allUnique = new ArrayList<>(uniqueConstraints);
            if (!primaryKeyColumns.isEmpty()) {
                allUnique.addFirst(new UniqueConstraintDef("PK_" + id.name(), primaryKeyColumns, true));
            }
            return new TableDef(id, columns, primaryKeyColumns, allUnique, foreignKeys, checkConstraints);
        }
    }

    static Set<String> loadHistoryTables(Connection connection, DatabaseDialect dialect) {
        Set<String> out = new HashSet<>();
        dialect.catalogHistoryTablesQuery().ifPresent(query -> {
            try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(query)) {
                while (rs.next()) {
                    String s = rs.getString("TABLE_SCHEMA");
                    String t = rs.getString("TABLE_NAME");
                    if (t != null) {
                        String key = (s == null || s.isBlank() ? "" : s.trim() + ".") + t.trim();
                        out.add(key.toUpperCase(Locale.ROOT));
                    }
                }
            } catch (SQLException e) {
                log.debug("Skipping catalog history tables query (dialect={}): {}", dialect.dialectId(), e.getMessage());
            }
        });
        return out;
    }

    static boolean isHistoryTable(Set<String> historyTables, String schema, String table) {
        if (historyTables.isEmpty() || table == null) return false;
        String key = (schema == null || schema.isBlank() ? "" : schema.trim() + ".") + table.trim();
        return historyTables.contains(key.toUpperCase(Locale.ROOT));
    }

    static void loadDialectCheckConstraints(
            Connection connection,
            DatabaseDialect dialect,
            Map<TableId, TableBuilder> builders
    ) {
        dialect.catalogCheckConstraintQuery().ifPresent(query -> {
            try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(query)) {
                while (rs.next()) {
                    TableBuilder tb = findBuilder(builders, rs.getString("TABLE_SCHEMA"), rs.getString("TABLE_NAME"));
                    if (tb != null) {
                        String ckName = rs.getString("CONSTRAINT_NAME");
                        String clause = rs.getString("CHECK_CLAUSE");
                        if (clause != null && !clause.isBlank()
                                && !clause.trim().toUpperCase(Locale.ROOT).endsWith("IS NOT NULL")) {
                            tb.checkConstraints.add(CheckConstraintParser.parse(ckName, clause));
                        }
                    }
                }
            } catch (SQLException e) {
                log.debug("Skipping catalog CHECK query (dialect={}): {}", dialect.dialectId(), e.getMessage());
            }
        });
    }

    static void loadDialectEnumValues(
            Connection connection,
            DatabaseDialect dialect,
            Map<TableId, TableBuilder> builders
    ) {
        dialect.catalogEnumQuery().ifPresent(query -> {
            try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(query)) {
                while (rs.next()) {
                    TableBuilder tb = findBuilder(builders, rs.getString("TABLE_SCHEMA"), rs.getString("TABLE_NAME"));
                    if (tb == null) continue;
                    String colName = rs.getString("COLUMN_NAME");
                    String rawVals = rs.getString("ENUM_VALUES");
                    List<String> allowed = parseEnumValues(rawVals);
                    if (!allowed.isEmpty()) {
                        String expr = colName + " IN ("
                                + String.join(", ", allowed.stream().map(v -> "'" + v + "'").toList()) + ")";
                        tb.checkConstraints.add(
                                new CheckConstraintDef("ENUM_" + colName, expr, colName, allowed, null, null));
                    }
                }
            } catch (SQLException e) {
                log.debug("Skipping catalog ENUM query (dialect={}): {}", dialect.dialectId(), e.getMessage());
            }
        });
    }

    static void loadDialectSystemMaintainedColumns(
            Connection connection,
            DatabaseDialect dialect,
            Map<TableId, TableBuilder> builders
    ) {
        dialect.catalogSystemMaintainedColumnsQuery().ifPresent(query -> {
            try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(query)) {
                while (rs.next()) {
                    TableBuilder tb = findBuilder(builders, rs.getString("TABLE_SCHEMA"), rs.getString("TABLE_NAME"));
                    if (tb == null) continue;
                    String colName = rs.getString("COLUMN_NAME");
                    if (colName == null) continue;
                    for (int i = 0; i < tb.columns.size(); i++) {
                        ColumnDef c = tb.columns.get(i);
                        if (c.name().equalsIgnoreCase(colName) && !c.temporal()) {
                            tb.columns.set(i, new ColumnDef(
                                    c.name(), c.rawSqlType(), c.logicalType(), c.length(), c.precision(), c.scale(),
                                    c.nullable(), c.defaultExpression(), c.identity(), c.computed(), true, c.typeSpec()
                            ));
                        }
                    }
                }
            } catch (SQLException e) {
                log.debug("Skipping catalog system-maintained columns query (dialect={}): {}",
                        dialect.dialectId(), e.getMessage());
            }
        });
    }

    static List<String> parseEnumValues(String rawVals) {
        if (rawVals == null || rawVals.isBlank()) return List.of();
        String trimmed = rawVals.trim();
        if (trimmed.toLowerCase(Locale.ROOT).startsWith("enum(")) {
            List<String> out = new ArrayList<>();
            Matcher m = ENUM_QUOTED_VALUE.matcher(trimmed);
            while (m.find()) {
                out.add(m.group(1).replace("''", "'"));
            }
            return out;
        }
        return Arrays.stream(trimmed.split("\u001F"))
                .filter(s -> !s.isEmpty())
                .toList();
    }

    static TableBuilder findBuilder(Map<TableId, TableBuilder> builders, String schema, String table) {
        if (table == null) return null;
        TableBuilder exact = builders.get(TableId.of(schema, table));
        if (exact != null) return exact;
        TableBuilder unqualified = builders.get(TableId.of(null, table));
        if (unqualified != null) return unqualified;
        for (TableBuilder tb : builders.values()) {
            boolean schemaMatch = (schema == null || tb.id.schema() == null) || schema.equalsIgnoreCase(tb.id.schema());
            if (schemaMatch && table.equalsIgnoreCase(tb.id.name())) return tb;
        }
        return null;
    }

    static TableId parseCatalogTableId(String raw, String fallbackSchema, DatabaseDialect dialect) {
        String s = raw.replace("\"", "").replace("[", "").replace("]", "").replace("`", "").trim();
        int dot = s.indexOf('.');
        String schema = dot > 0 ? s.substring(0, dot).trim() : fallbackSchema;
        String name = dot > 0 ? s.substring(dot + 1).trim() : s;
        if (dialect.capabilities().uppercaseCatalog()) {
            if (schema != null) schema = schema.toUpperCase(Locale.ROOT);
            name = name.toUpperCase(Locale.ROOT);
        }
        return TableId.of(schema, name);
    }

    static String canonicalKey(TableId id) {
        return id.sqlName().toUpperCase(Locale.ROOT);
    }

    static String safeString(ResultSet rs, String col) {
        try {
            return rs.getString(col);
        } catch (SQLException ignored) {
            return null;
        }
    }

    static boolean isSystemSchema(String schema) {
        if (schema == null) return false;
        String upper = schema.toUpperCase(Locale.ROOT);
        return upper.equals("INFORMATION_SCHEMA")
                || upper.equals("PG_CATALOG")
                || upper.equals("MYSQL")
                || upper.equals("PERFORMANCE_SCHEMA")
                || upper.equals("GUEST")
                || upper.startsWith("DB_")
                || upper.startsWith("SYS")
                || upper.equals("SYSCAT")
                || upper.equals("SYSIBM")
                || upper.equals("SYSSTAT")
                || upper.equals("SQLJ")
                || upper.equals("NULLID")
                || upper.equals("XDB")
                || upper.equals("CTXSYS")
                || upper.equals("MDSYS")
                || upper.equals("ORDSYS");
    }
}
