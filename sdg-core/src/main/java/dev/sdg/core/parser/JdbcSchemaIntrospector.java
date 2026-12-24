package dev.sdg.core.parser;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Introspects live database schemas via JDBC {@link DatabaseMetaData} plus dialect-specific
 * system catalog queries for CHECK constraints, native ENUM types, and system-maintained temporal columns.
 */
@PublicApi
public final class JdbcSchemaIntrospector {

    private static final Logger log = LoggerFactory.getLogger(JdbcSchemaIntrospector.class);
    private static final int MAX_MEANINGFUL_CHAR_LENGTH = 10_000_000;
    private static final Set<String> UNBOUNDED_TEXT_TYPES = Set.of(
            "TEXT", "NTEXT", "TINYTEXT", "MEDIUMTEXT", "LONGTEXT", "CLOB", "NCLOB", "DBCLOB"
    );
    private static final Pattern ENUM_QUOTED_VALUE = Pattern.compile("'([^']*(?:''[^']*)*)'");

    /**
     * Lists non-system schema (or MySQL database/catalog) names available on a live connection.
     */
    public List<String> discoverSchemas(Connection connection, DialectType dialectType) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        Set<String> schemas = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        if (dialectType == DialectType.MYSQL) {
            try (ResultSet rs = meta.getCatalogs()) {
                while (rs.next()) {
                    String cat = rs.getString("TABLE_CAT");
                    if (cat != null && !cat.isBlank() && !isSystemSchema(cat)) {
                        schemas.add(cat);
                    }
                }
            }
        } else {
            try (ResultSet rs = meta.getSchemas()) {
                while (rs.next()) {
                    String sch = rs.getString("TABLE_SCHEM");
                    if (sch != null && !sch.isBlank() && !isSystemSchema(sch)) {
                        schemas.add(sch);
                    }
                }
            }
        }
        return List.copyOf(schemas);
    }

    /**
     * Lists tables ({@code schema.table}) visible under the given schemas without loading full column metadata.
     */
    public List<String> discoverTables(
            Connection connection,
            DialectType dialectType,
            List<String> schemaPatterns
    ) throws SQLException {
        DatabaseDialect dialect = DialectRegistry.get(dialectType);
        DatabaseMetaData meta = connection.getMetaData();
        String defaultCatalog = connection.getCatalog();
        boolean isMySql = (dialectType == DialectType.MYSQL);
        Set<String> historyTables = loadHistoryTables(connection, dialect);
        List<String> patterns = (schemaPatterns == null || schemaPatterns.isEmpty())
                ? Collections.singletonList(null)
                : schemaPatterns;

        Set<String> found = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String schemaPattern : patterns) {
            int before = found.size();
            collectTableNames(meta, defaultCatalog, isMySql, schemaPattern, historyTables, found);
            // DB2 and Oracle store unquoted schema names in UPPERCASE; retry uppercase if lowercase matched nothing
            if (found.size() == before && schemaPattern != null && isUppercaseCatalogDialect(dialectType)) {
                String upper = schemaPattern.toUpperCase(Locale.ROOT);
                if (!upper.equals(schemaPattern)) {
                    collectTableNames(meta, defaultCatalog, isMySql, upper, historyTables, found);
                }
            }
        }
        return List.copyOf(found);
    }

    public record DependencyResolution(
            List<String> selectedTables,
            List<String> addedParents,
            List<String> addedChildren,
            Map<String, String> reasons,
            List<String> allTables
    ) {}

    /**
     * Fast O(selected) live catalog FK dependency resolver for large enterprise schemas (1,000+ tables).
     * Walks {@code getImportedKeys} upward to pull in all transitive required parent tables, and optionally
     * walks {@code getExportedKeys} downward from the user's explicitly selected tables up to {@code childDepth}
     * levels (followed by a parent-closure pass so every FK in the resulting set is satisfied).
     */
    public DependencyResolution resolveTableDependencies(
            Connection connection,
            DialectType dialectType,
            List<String> schemaPatterns,
            Collection<String> seedTables,
            boolean includeParents,
            boolean includeChildren,
            int childDepth
    ) throws SQLException {
        if (seedTables == null || seedTables.isEmpty()) {
            return new DependencyResolution(List.of(), List.of(), List.of(), Map.of(), List.of());
        }
        DatabaseDialect dialect = DialectRegistry.get(dialectType);
        DatabaseMetaData meta = connection.getMetaData();
        String defaultCatalog = connection.getCatalog();
        boolean isMySql = (dialectType == DialectType.MYSQL);
        Set<String> historyTables = loadHistoryTables(connection, dialect);

        String fallbackSchema = (schemaPatterns != null && !schemaPatterns.isEmpty() && schemaPatterns.getFirst() != null)
                ? schemaPatterns.getFirst().trim()
                : dialect.defaultSchema();

        Map<String, TableId> selectedByKey = new LinkedHashMap<>();
        for (String raw : seedTables) {
            if (raw == null || raw.isBlank()) continue;
            TableId tid = parseCatalogTableId(raw.trim(), fallbackSchema, dialectType);
            selectedByKey.putIfAbsent(canonicalKey(tid), tid);
        }

        Map<String, TableId> addedParents = new LinkedHashMap<>();
        Map<String, TableId> addedChildren = new LinkedHashMap<>();
        Map<String, String> reasons = new LinkedHashMap<>();

        // 1. Optional downward child walk starting ONLY from user-selected tables
        // (avoids pulling in 500 unrelated tables that share a common lookup parent like REF.CURRENCY)
        if (includeChildren && childDepth > 0) {
            record DepthNode(TableId id, int depth) {}
            Deque<DepthNode> queue = new ArrayDeque<>();
            Set<String> visitedDown = new HashSet<>(selectedByKey.keySet());
            for (TableId seed : selectedByKey.values()) {
                queue.add(new DepthNode(seed, 0));
            }
            while (!queue.isEmpty()) {
                DepthNode cur = queue.poll();
                if (cur.depth() >= childDepth) continue;
                for (TableId child : fetchExportedChildTables(meta, defaultCatalog, isMySql, dialectType, cur.id())) {
                    if (isSystemSchema(child.schema()) || isHistoryTable(historyTables, child.schema(), child.name())) {
                        continue;
                    }
                    String key = canonicalKey(child);
                    if (visitedDown.add(key)) {
                        addedChildren.put(key, child);
                        reasons.put(child.sqlName(), "Child of " + cur.id().sqlName());
                        queue.add(new DepthNode(child, cur.depth() + 1));
                    }
                }
            }
        }

        // 2. Upward transitive parent walk from BOTH selected tables and any newly added child tables
        if (includeParents) {
            Deque<TableId> queue = new ArrayDeque<>();
            Set<String> knownKeys = new HashSet<>(selectedByKey.keySet());
            knownKeys.addAll(addedChildren.keySet());
            queue.addAll(selectedByKey.values());
            queue.addAll(addedChildren.values());

            while (!queue.isEmpty()) {
                TableId cur = queue.poll();
                for (TableId parent : fetchImportedParentTables(meta, defaultCatalog, isMySql, dialectType, cur)) {
                    if (isSystemSchema(parent.schema()) || isHistoryTable(historyTables, parent.schema(), parent.name())) {
                        continue;
                    }
                    String key = canonicalKey(parent);
                    if (knownKeys.add(key)) {
                        addedParents.put(key, parent);
                        reasons.put(parent.sqlName(), "Required parent of " + cur.sqlName());
                        queue.add(parent);
                    }
                }
            }
        }

        List<String> selectedNames = selectedByKey.values().stream().map(TableId::sqlName).toList();
        List<String> parentNames = addedParents.values().stream().map(TableId::sqlName).toList();
        List<String> childNames = addedChildren.values().stream().map(TableId::sqlName).toList();
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        merged.addAll(selectedNames);
        merged.addAll(parentNames);
        merged.addAll(childNames);

        return new DependencyResolution(selectedNames, parentNames, childNames, reasons, List.copyOf(merged));
    }

    private static TableId parseCatalogTableId(String raw, String fallbackSchema, DialectType dialectType) {
        String s = raw.replace("\"", "").replace("[", "").replace("]", "").replace("`", "").trim();
        int dot = s.indexOf('.');
        String schema = dot > 0 ? s.substring(0, dot).trim() : fallbackSchema;
        String name = dot > 0 ? s.substring(dot + 1).trim() : s;
        if (isUppercaseCatalogDialect(dialectType)) {
            if (schema != null) schema = schema.toUpperCase(Locale.ROOT);
            name = name.toUpperCase(Locale.ROOT);
        }
        return TableId.of(schema, name);
    }

    private static String canonicalKey(TableId id) {
        return id.sqlName().toUpperCase(Locale.ROOT);
    }

    private static List<TableId> fetchImportedParentTables(
            DatabaseMetaData meta,
            String defaultCatalog,
            boolean isMySql,
            DialectType dialectType,
            TableId table
    ) throws SQLException {
        List<TableId> parents = new ArrayList<>();
        String catalog = isMySql ? table.schema() : defaultCatalog;
        String schema = isMySql ? null : table.schema();
        try (ResultSet rs = meta.getImportedKeys(catalog, schema, table.name())) {
            while (rs.next()) {
                String rawPkSchema = rs.getString("PKTABLE_SCHEM");
                String pkSchema = ((rawPkSchema == null || rawPkSchema.isBlank()) && isMySql)
                        ? rs.getString("PKTABLE_CAT")
                        : rawPkSchema;
                String pkTable = rs.getString("PKTABLE_NAME");
                if (pkTable == null || pkTable.isBlank()) continue;
                TableId p = TableId.of(pkSchema, pkTable);
                if (!canonicalKey(p).equals(canonicalKey(table)) && !parents.contains(p)) {
                    parents.add(p);
                }
            }
        } catch (SQLException e) {
            log.debug("getImportedKeys skipped for {} (dialect={}): {}", table, dialectType, e.getMessage());
        }
        return parents;
    }

    private static List<TableId> fetchExportedChildTables(
            DatabaseMetaData meta,
            String defaultCatalog,
            boolean isMySql,
            DialectType dialectType,
            TableId table
    ) throws SQLException {
        List<TableId> children = new ArrayList<>();
        String catalog = isMySql ? table.schema() : defaultCatalog;
        String schema = isMySql ? null : table.schema();
        try (ResultSet rs = meta.getExportedKeys(catalog, schema, table.name())) {
            while (rs.next()) {
                String rawFkSchema = rs.getString("FKTABLE_SCHEM");
                String fkSchema = ((rawFkSchema == null || rawFkSchema.isBlank()) && isMySql)
                        ? rs.getString("FKTABLE_CAT")
                        : rawFkSchema;
                String fkTable = rs.getString("FKTABLE_NAME");
                if (fkTable == null || fkTable.isBlank()) continue;
                TableId c = TableId.of(fkSchema, fkTable);
                if (!canonicalKey(c).equals(canonicalKey(table)) && !children.contains(c)) {
                    children.add(c);
                }
            }
        } catch (SQLException e) {
            log.debug("getExportedKeys skipped for {} (dialect={}): {}", table, dialectType, e.getMessage());
        }
        return children;
    }

    public SchemaModel introspect(
            Connection connection,
            DialectType dialectType,
            List<String> schemaPatterns
    ) throws SQLException {
        return introspect(connection, dialectType, schemaPatterns, List.of());
    }

    public SchemaModel introspect(
            Connection connection,
            DialectType dialectType,
            List<String> schemaPatterns,
            Collection<String> includeTables
    ) throws SQLException {
        DatabaseDialect dialect = DialectRegistry.get(dialectType);
        DatabaseMetaData meta = connection.getMetaData();

        List<String> patterns = (schemaPatterns == null || schemaPatterns.isEmpty())
                ? Collections.singletonList(null)
                : schemaPatterns;

        Set<String> tableFilter = new HashSet<>();
        if (includeTables != null) {
            for (String t : includeTables) {
                if (t != null && !t.isBlank()) {
                    tableFilter.add(t.trim().toLowerCase(Locale.ROOT));
                }
            }
        }

        Map<TableId, TableBuilder> builders = new LinkedHashMap<>();
        String defaultCatalog = connection.getCatalog();
        boolean isMySql = (dialectType == DialectType.MYSQL);
        String omitCatalog = (isMySql && defaultCatalog != null && !defaultCatalog.isBlank()
                && patterns.size() == 1 && (patterns.getFirst() == null || patterns.getFirst().equalsIgnoreCase(defaultCatalog)))
                ? defaultCatalog : null;
        Set<String> historyTables = loadHistoryTables(connection, dialect);

        for (String schemaPattern : patterns) {
            int before = builders.size();
            collectTables(meta, defaultCatalog, isMySql, omitCatalog, schemaPattern, tableFilter, historyTables, builders);
            if (builders.size() == before && schemaPattern != null && isUppercaseCatalogDialect(dialectType)) {
                String upper = schemaPattern.toUpperCase(Locale.ROOT);
                if (!upper.equals(schemaPattern)) {
                    collectTables(meta, defaultCatalog, isMySql, omitCatalog, upper, tableFilter, historyTables, builders);
                }
            }
        }

        for (TableBuilder tb : builders.values()) {
            String tblCatalog = isMySql ? (tb.id.schema() != null ? tb.id.schema() : defaultCatalog) : defaultCatalog;
            String tblSchema = isMySql ? null : tb.id.schema();
            loadColumns(meta, tblCatalog, tblSchema, tb, dialect);
            loadPrimaryKey(meta, tblCatalog, tblSchema, tb);
            loadForeignKeys(meta, tblCatalog, tblSchema, tb, isMySql, omitCatalog);
            loadUniqueIndexes(meta, tblCatalog, tblSchema, tb);
        }

        loadDialectCheckConstraints(connection, dialect, builders);
        loadDialectEnumValues(connection, dialect, builders);
        loadDialectSystemMaintainedColumns(connection, dialect, builders);

        List<TableDef> tables = builders.values().stream()
                .map(TableBuilder::build)
                .toList();
        return new SchemaModel(dialectType, tables);
    }

    private void collectTableNames(
            DatabaseMetaData meta,
            String defaultCatalog,
            boolean isMySql,
            String schemaPattern,
            Set<String> historyTables,
            Set<String> out
    ) throws SQLException {
        String queryCatalog = isMySql
                ? (schemaPattern != null && !schemaPattern.isBlank() ? schemaPattern : defaultCatalog)
                : defaultCatalog;
        String querySchema = isMySql ? null : schemaPattern;

        try (ResultSet rs = meta.getTables(queryCatalog, querySchema, "%", new String[]{"TABLE"})) {
            while (rs.next()) {
                String tableSchema = rs.getString("TABLE_SCHEM");
                if ((tableSchema == null || tableSchema.isBlank()) && isMySql) {
                    tableSchema = rs.getString("TABLE_CAT");
                }
                String tableName = rs.getString("TABLE_NAME");
                if (isSystemSchema(tableSchema)) continue;
                if (isHistoryTable(historyTables, tableSchema, tableName)) continue;
                String qualified = (tableSchema != null && !tableSchema.isBlank())
                        ? tableSchema + "." + tableName
                        : tableName;
                out.add(qualified);
            }
        }
    }

    private void collectTables(
            DatabaseMetaData meta, String defaultCatalog, boolean isMySql, String omitCatalog,
            String schemaPattern, Set<String> tableFilter, Set<String> historyTables, Map<TableId, TableBuilder> builders
    ) throws SQLException {
        String queryCatalog = isMySql
                ? (schemaPattern != null && !schemaPattern.isBlank() ? schemaPattern : defaultCatalog)
                : defaultCatalog;
        String querySchema = isMySql ? null : schemaPattern;

        try (ResultSet rs = meta.getTables(queryCatalog, querySchema, "%", new String[]{"TABLE"})) {
            while (rs.next()) {
                String tableSchema = rs.getString("TABLE_SCHEM");
                if ((tableSchema == null || tableSchema.isBlank()) && isMySql) {
                    tableSchema = rs.getString("TABLE_CAT");
                }
                String tableName = rs.getString("TABLE_NAME");
                if (isSystemSchema(tableSchema) || isHistoryTable(historyTables, tableSchema, tableName)) continue;
                String idSchema = (omitCatalog != null && omitCatalog.equalsIgnoreCase(tableSchema)) ? null : tableSchema;
                TableId id = TableId.of(idSchema, tableName);
                if (!matchesTableFilter(id, tableFilter) && !matchesTableFilter(TableId.of(tableSchema, tableName), tableFilter)) continue;
                builders.computeIfAbsent(id, TableBuilder::new);
            }
        }
    }

    private static Set<String> loadHistoryTables(Connection connection, DatabaseDialect dialect) {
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
                log.debug("Skipping catalog history tables query (dialect={}): {}", dialect.type(), e.getMessage());
            }
        });
        return out;
    }

    private static boolean isHistoryTable(Set<String> historyTables, String schema, String table) {
        if (historyTables.isEmpty() || table == null) return false;
        String key = (schema == null || schema.isBlank() ? "" : schema.trim() + ".") + table.trim();
        return historyTables.contains(key.toUpperCase(Locale.ROOT));
    }

    private static boolean matchesTableFilter(TableId id, Set<String> tableFilter) {
        if (tableFilter.isEmpty()) return true;
        String nameLower = id.name().toLowerCase(Locale.ROOT);
        String sqlLower = id.sqlName().toLowerCase(Locale.ROOT);
        return tableFilter.contains(nameLower) || tableFilter.contains(sqlLower);
    }

    private void loadColumns(
            DatabaseMetaData meta,
            String catalog,
            String schema,
            TableBuilder tb,
            DatabaseDialect dialect
    ) throws SQLException {
        try (ResultSet rs = meta.getColumns(catalog, schema, tb.id.name(), "%")) {
            while (rs.next()) {
                String colName = rs.getString("COLUMN_NAME");
                String rawType = rs.getString("TYPE_NAME");
                LogicalType logicalType = dialect.mapSqlType(rawType);
                int colSize = rs.getInt("COLUMN_SIZE");
                int decimalDigits = rs.getInt("DECIMAL_DIGITS");
                boolean nullable = rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls;
                String defVal = rs.getString("COLUMN_DEF");
                boolean identity = "YES".equalsIgnoreCase(safeString(rs, "IS_AUTOINCREMENT"));
                boolean computed = !identity && "YES".equalsIgnoreCase(safeString(rs, "IS_GENERATEDCOLUMN"));

                String rawUpper = rawType == null ? "" : rawType.trim().toUpperCase(Locale.ROOT);
                boolean isUnboundedText = UNBOUNDED_TEXT_TYPES.contains(rawUpper);
                Integer length = (logicalType == LogicalType.STRING || logicalType == LogicalType.CHAR)
                        && !isUnboundedText
                        && colSize > 0
                        && colSize < MAX_MEANINGFUL_CHAR_LENGTH
                        ? colSize
                        : null;
                Integer precision = logicalType == LogicalType.DECIMAL && colSize > 0 ? colSize : null;
                Integer scale = logicalType == LogicalType.DECIMAL && decimalDigits >= 0 ? decimalDigits : null;

                tb.columns.add(new ColumnDef(
                        colName, rawType, logicalType, length, precision, scale,
                        nullable, defVal, identity, computed, false
                ));
            }
        }
    }

    private void loadPrimaryKey(DatabaseMetaData meta, String catalog, String schema, TableBuilder tb) throws SQLException {
        Map<Short, String> orderedPk = new TreeMap<>();
        try (ResultSet rs = meta.getPrimaryKeys(catalog, schema, tb.id.name())) {
            while (rs.next()) {
                orderedPk.put(rs.getShort("KEY_SEQ"), rs.getString("COLUMN_NAME"));
            }
        }
        tb.primaryKeyColumns.addAll(orderedPk.values());
    }

    private void loadForeignKeys(
            DatabaseMetaData meta, String catalog, String schema, TableBuilder tb, boolean isMySql, String omitCatalog
    ) throws SQLException {
        Map<String, FkAccumulator> grouped = new LinkedHashMap<>();
        try (ResultSet rs = meta.getImportedKeys(catalog, schema, tb.id.name())) {
            while (rs.next()) {
                String fkName = rs.getString("FK_NAME");
                String rawPkSchema = rs.getString("PKTABLE_SCHEM");
                String candidatePkSchema = ((rawPkSchema == null || rawPkSchema.isBlank()) && isMySql)
                        ? rs.getString("PKTABLE_CAT")
                        : rawPkSchema;
                String pkSchema = (omitCatalog != null && omitCatalog.equalsIgnoreCase(candidatePkSchema))
                        ? null : candidatePkSchema;
                String pkTable = rs.getString("PKTABLE_NAME");
                String pkCol = rs.getString("PKCOLUMN_NAME");
                String fkCol = rs.getString("FKCOLUMN_NAME");
                short keySeq = rs.getShort("KEY_SEQ");
                String groupKey = (fkName != null ? fkName : pkSchema + "." + pkTable + "_" + keySeq);
                grouped.computeIfAbsent(groupKey, _ -> new FkAccumulator(fkName, TableId.of(pkSchema, pkTable)))
                        .add(keySeq, fkCol, pkCol);
            }
        }
        for (FkAccumulator acc : grouped.values()) {
            tb.foreignKeys.add(acc.toForeignKey(tb.id));
        }
    }

    private void loadUniqueIndexes(DatabaseMetaData meta, String catalog, String schema, TableBuilder tb) throws SQLException {
        Map<String, TreeMap<Short, String>> indexes = new LinkedHashMap<>();
        // approximate=true avoids Oracle ojdbc11 invoking SYS.DBMS_STATS (which fails with ORA-20000 on quoted mixed-case tables and read-only users)
        try (ResultSet rs = meta.getIndexInfo(catalog, schema, tb.id.name(), true, true)) {
            while (rs.next()) {
                String idxName = rs.getString("INDEX_NAME");
                String colName = rs.getString("COLUMN_NAME");
                if (idxName == null || colName == null) continue;
                indexes.computeIfAbsent(idxName, _ -> new TreeMap<>())
                        .put(rs.getShort("ORDINAL_POSITION"), colName);
            }
        }
        for (Map.Entry<String, TreeMap<Short, String>> entry : indexes.entrySet()) {
            List<String> cols = new ArrayList<>(entry.getValue().values());
            if (!cols.equals(tb.primaryKeyColumns)) {
                tb.uniqueConstraints.add(new UniqueConstraintDef(entry.getKey(), cols, false));
            }
        }
    }

    private void loadDialectCheckConstraints(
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
                        if (clause != null && !clause.isBlank() && !clause.trim().toUpperCase(Locale.ROOT).endsWith("IS NOT NULL")) {
                            tb.checkConstraints.add(CheckConstraintParser.parse(ckName, clause));
                        }
                    }
                }
            } catch (SQLException e) {
                log.debug("Skipping catalog CHECK query (dialect={}): {}", dialect.type(), e.getMessage());
            }
        });
    }

    private void loadDialectEnumValues(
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
                        String expr = colName + " IN (" + String.join(", ", allowed.stream().map(v -> "'" + v + "'").toList()) + ")";
                        tb.checkConstraints.add(new CheckConstraintDef("ENUM_" + colName, expr, colName, allowed, null, null));
                    }
                }
            } catch (SQLException e) {
                log.debug("Skipping catalog ENUM query (dialect={}): {}", dialect.type(), e.getMessage());
            }
        });
    }

    private void loadDialectSystemMaintainedColumns(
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
                                    c.nullable(), c.defaultExpression(), c.identity(), c.computed(), true
                            ));
                        }
                    }
                }
            } catch (SQLException e) {
                log.debug("Skipping catalog system-maintained columns query (dialect={}): {}", dialect.type(), e.getMessage());
            }
        });
    }

    private static List<String> parseEnumValues(String rawVals) {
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

    private static TableBuilder findBuilder(Map<TableId, TableBuilder> builders, String schema, String table) {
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

    private static boolean isUppercaseCatalogDialect(DialectType dialectType) {
        return dialectType == DialectType.DB2_ZOS
                || dialectType == DialectType.DB2_LUW
                || dialectType == DialectType.ORACLE;
    }

    private static String safeString(ResultSet rs, String col) {
        try {
            return rs.getString(col);
        } catch (SQLException ignored) {
            return null;
        }
    }

    private static boolean isSystemSchema(String schema) {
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

    private static final class FkAccumulator {
        final String name;
        final TableId targetTable;
        final TreeMap<Short, String> srcCols = new TreeMap<>();
        final TreeMap<Short, String> tgtCols = new TreeMap<>();

        FkAccumulator(String name, TableId targetTable) {
            this.name = name;
            this.targetTable = targetTable;
        }

        void add(short seq, String src, String tgt) {
            srcCols.put(seq, src);
            tgtCols.put(seq, tgt);
        }

        ForeignKeyDef toForeignKey(TableId sourceTable) {
            return new ForeignKeyDef(name, sourceTable, new ArrayList<>(srcCols.values()),
                    targetTable, new ArrayList<>(tgtCols.values()), false);
        }
    }

    private static final class TableBuilder {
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
}
