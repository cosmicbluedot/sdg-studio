package dev.sdg.core.parser;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.*;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

/**
 * Introspects live database schemas via JDBC {@link DatabaseMetaData} plus capability-driven
 * {@link DatabaseDialect} system catalog queries for CHECK constraints, native ENUM types,
 * and system-maintained temporal columns.
 */
@PublicApi
public final class JdbcSchemaIntrospector {

    private static final int MAX_MEANINGFUL_CHAR_LENGTH = 10_000_000;
    private static final Set<String> UNBOUNDED_TEXT_TYPES = Set.of(
            "TEXT", "NTEXT", "TINYTEXT", "MEDIUMTEXT", "LONGTEXT", "CLOB", "NCLOB", "DBCLOB"
    );

    public record DependencyResolution(
            List<String> selectedTables,
            List<String> addedParents,
            List<String> addedChildren,
            Map<String, String> reasons,
            List<String> allTables
    ) {}

    public List<String> discoverSchemas(Connection connection, DialectType dialectType) throws SQLException {
        return discoverSchemas(connection, DialectId.from(dialectType));
    }

    /**
     * Lists non-system schema (or catalog-as-schema) names available on a live connection.
     */
    public List<String> discoverSchemas(Connection connection, DialectId dialectId) throws SQLException {
        DatabaseDialect dialect = DialectRegistry.get(dialectId);
        DatabaseMetaData meta = connection.getMetaData();
        Set<String> schemas = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        if (dialect.capabilities().catalogIsSchema()) {
            try (ResultSet rs = meta.getCatalogs()) {
                while (rs.next()) {
                    String cat = rs.getString("TABLE_CAT");
                    if (cat != null && !cat.isBlank() && !JdbcCatalogMetadataHelper.isSystemSchema(cat)) {
                        schemas.add(cat);
                    }
                }
            }
        } else {
            try (ResultSet rs = meta.getSchemas()) {
                while (rs.next()) {
                    String sch = rs.getString("TABLE_SCHEM");
                    if (sch != null && !sch.isBlank() && !JdbcCatalogMetadataHelper.isSystemSchema(sch)) {
                        schemas.add(sch);
                    }
                }
            }
        }
        return List.copyOf(schemas);
    }

    public List<String> discoverTables(
            Connection connection,
            DialectType dialectType,
            List<String> schemaPatterns
    ) throws SQLException {
        return discoverTables(connection, DialectId.from(dialectType), schemaPatterns);
    }

    /**
     * Lists tables ({@code schema.table}) visible under the given schemas without loading full column metadata.
     */
    public List<String> discoverTables(
            Connection connection,
            DialectId dialectId,
            List<String> schemaPatterns
    ) throws SQLException {
        DatabaseDialect dialect = DialectRegistry.get(dialectId);
        DatabaseMetaData meta = connection.getMetaData();
        String defaultCatalog = connection.getCatalog();
        boolean catalogIsSchema = dialect.capabilities().catalogIsSchema();
        boolean uppercaseCatalog = dialect.capabilities().uppercaseCatalog();
        Set<String> historyTables = JdbcCatalogMetadataHelper.loadHistoryTables(connection, dialect);
        List<String> patterns = (schemaPatterns == null || schemaPatterns.isEmpty())
                ? Collections.singletonList(null)
                : schemaPatterns;

        Set<String> found = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String schemaPattern : patterns) {
            int before = found.size();
            collectTableNames(meta, defaultCatalog, catalogIsSchema, schemaPattern, historyTables, found);
            if (found.size() == before && schemaPattern != null && uppercaseCatalog) {
                String upper = schemaPattern.toUpperCase(Locale.ROOT);
                if (!upper.equals(schemaPattern)) {
                    collectTableNames(meta, defaultCatalog, catalogIsSchema, upper, historyTables, found);
                }
            }
        }
        return List.copyOf(found);
    }

    public DependencyResolution resolveTableDependencies(
            Connection connection,
            DialectType dialectType,
            List<String> schemaPatterns,
            Collection<String> seedTables,
            boolean includeParents,
            boolean includeChildren,
            int childDepth
    ) throws SQLException {
        return resolveTableDependencies(connection, DialectId.from(dialectType),
                schemaPatterns, seedTables, includeParents, includeChildren, childDepth);
    }

    public DependencyResolution resolveTableDependencies(
            Connection connection,
            DialectId dialectId,
            List<String> schemaPatterns,
            Collection<String> seedTables,
            boolean includeParents,
            boolean includeChildren,
            int childDepth
    ) throws SQLException {
        return JdbcDependencyResolver.resolve(
                connection, DialectRegistry.get(dialectId), schemaPatterns,
                seedTables, includeParents, includeChildren, childDepth);
    }

    public SchemaModel introspect(
            Connection connection,
            DialectType dialectType,
            List<String> schemaPatterns
    ) throws SQLException {
        return introspect(connection, DialectId.from(dialectType), schemaPatterns, List.of());
    }

    public SchemaModel introspect(
            Connection connection,
            DialectId dialectId,
            List<String> schemaPatterns
    ) throws SQLException {
        return introspect(connection, dialectId, schemaPatterns, List.of());
    }

    public SchemaModel introspect(
            Connection connection,
            DialectType dialectType,
            List<String> schemaPatterns,
            Collection<String> includeTables
    ) throws SQLException {
        return introspect(connection, DialectId.from(dialectType), schemaPatterns, includeTables);
    }

    public SchemaModel introspect(
            Connection connection,
            DialectId dialectId,
            List<String> schemaPatterns,
            Collection<String> includeTables
    ) throws SQLException {
        DialectId resolvedId = dialectId == null ? DialectId.GENERIC : dialectId;
        DatabaseDialect dialect = DialectRegistry.get(resolvedId);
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

        Map<TableId, JdbcCatalogMetadataHelper.TableBuilder> builders = new LinkedHashMap<>();
        String defaultCatalog = connection.getCatalog();
        boolean catalogIsSchema = dialect.capabilities().catalogIsSchema();
        boolean uppercaseCatalog = dialect.capabilities().uppercaseCatalog();
        String omitCatalog = (catalogIsSchema && defaultCatalog != null && !defaultCatalog.isBlank()
                && patterns.size() == 1 && (patterns.getFirst() == null || patterns.getFirst().equalsIgnoreCase(defaultCatalog)))
                ? defaultCatalog : null;
        Set<String> historyTables = JdbcCatalogMetadataHelper.loadHistoryTables(connection, dialect);

        for (String schemaPattern : patterns) {
            int before = builders.size();
            collectTables(meta, defaultCatalog, catalogIsSchema, omitCatalog, schemaPattern,
                    tableFilter, historyTables, builders);
            if (builders.size() == before && schemaPattern != null && uppercaseCatalog) {
                String upper = schemaPattern.toUpperCase(Locale.ROOT);
                if (!upper.equals(schemaPattern)) {
                    collectTables(meta, defaultCatalog, catalogIsSchema, omitCatalog, upper,
                            tableFilter, historyTables, builders);
                }
            }
        }

        for (JdbcCatalogMetadataHelper.TableBuilder tb : builders.values()) {
            String tblCatalog = catalogIsSchema ? (tb.id.schema() != null ? tb.id.schema() : defaultCatalog) : defaultCatalog;
            String tblSchema = catalogIsSchema ? null : tb.id.schema();
            loadColumns(meta, tblCatalog, tblSchema, tb, dialect);
            loadPrimaryKey(meta, tblCatalog, tblSchema, tb);
            loadForeignKeys(meta, tblCatalog, tblSchema, tb, catalogIsSchema, omitCatalog);
            loadUniqueIndexes(meta, tblCatalog, tblSchema, tb);
        }

        JdbcCatalogMetadataHelper.loadDialectCheckConstraints(connection, dialect, builders);
        JdbcCatalogMetadataHelper.loadDialectEnumValues(connection, dialect, builders);
        JdbcCatalogMetadataHelper.loadDialectSystemMaintainedColumns(connection, dialect, builders);

        List<TableDef> tables = builders.values().stream()
                .map(JdbcCatalogMetadataHelper.TableBuilder::build)
                .toList();
        return new SchemaModel(resolvedId, tables);
    }

    private void collectTableNames(
            DatabaseMetaData meta,
            String defaultCatalog,
            boolean catalogIsSchema,
            String schemaPattern,
            Set<String> historyTables,
            Set<String> out
    ) throws SQLException {
        String queryCatalog = catalogIsSchema
                ? (schemaPattern != null && !schemaPattern.isBlank() ? schemaPattern : defaultCatalog)
                : defaultCatalog;
        String querySchema = catalogIsSchema ? null : schemaPattern;

        try (ResultSet rs = meta.getTables(queryCatalog, querySchema, "%", new String[]{"TABLE"})) {
            while (rs.next()) {
                String tableSchema = rs.getString("TABLE_SCHEM");
                if ((tableSchema == null || tableSchema.isBlank()) && catalogIsSchema) {
                    tableSchema = rs.getString("TABLE_CAT");
                }
                String tableName = rs.getString("TABLE_NAME");
                if (JdbcCatalogMetadataHelper.isSystemSchema(tableSchema)) continue;
                if (JdbcCatalogMetadataHelper.isHistoryTable(historyTables, tableSchema, tableName)) continue;
                String qualified = (tableSchema != null && !tableSchema.isBlank())
                        ? tableSchema + "." + tableName
                        : tableName;
                out.add(qualified);
            }
        }
    }

    private void collectTables(
            DatabaseMetaData meta, String defaultCatalog, boolean catalogIsSchema, String omitCatalog,
            String schemaPattern, Set<String> tableFilter, Set<String> historyTables,
            Map<TableId, JdbcCatalogMetadataHelper.TableBuilder> builders
    ) throws SQLException {
        String queryCatalog = catalogIsSchema
                ? (schemaPattern != null && !schemaPattern.isBlank() ? schemaPattern : defaultCatalog)
                : defaultCatalog;
        String querySchema = catalogIsSchema ? null : schemaPattern;

        try (ResultSet rs = meta.getTables(queryCatalog, querySchema, "%", new String[]{"TABLE"})) {
            while (rs.next()) {
                String tableSchema = rs.getString("TABLE_SCHEM");
                if ((tableSchema == null || tableSchema.isBlank()) && catalogIsSchema) {
                    tableSchema = rs.getString("TABLE_CAT");
                }
                String tableName = rs.getString("TABLE_NAME");
                if (JdbcCatalogMetadataHelper.isSystemSchema(tableSchema)
                        || JdbcCatalogMetadataHelper.isHistoryTable(historyTables, tableSchema, tableName)) {
                    continue;
                }
                String idSchema = (omitCatalog != null && omitCatalog.equalsIgnoreCase(tableSchema)) ? null : tableSchema;
                TableId id = TableId.of(idSchema, tableName);
                if (!matchesTableFilter(id, tableFilter)
                        && !matchesTableFilter(TableId.of(tableSchema, tableName), tableFilter)) {
                    continue;
                }
                builders.computeIfAbsent(id, JdbcCatalogMetadataHelper.TableBuilder::new);
            }
        }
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
            JdbcCatalogMetadataHelper.TableBuilder tb,
            DatabaseDialect dialect
    ) throws SQLException {
        try (ResultSet rs = meta.getColumns(catalog, schema, tb.id.name(), "%")) {
            while (rs.next()) {
                String colName = rs.getString("COLUMN_NAME");
                String rawType = rs.getString("TYPE_NAME");
                DdlComplexTypeScanner.ScannedColumnType complex =
                        DdlComplexTypeScanner.parseComplexType(rawType, dialect);
                LogicalType logicalType = complex != null ? complex.logicalType() : dialect.mapSqlType(rawType);
                ColumnTypeSpec spec = complex != null ? complex.typeSpec() : null;

                int colSize = rs.getInt("COLUMN_SIZE");
                int decimalDigits = rs.getInt("DECIMAL_DIGITS");
                boolean nullable = rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls;
                String defVal = rs.getString("COLUMN_DEF");
                boolean identity = "YES".equalsIgnoreCase(JdbcCatalogMetadataHelper.safeString(rs, "IS_AUTOINCREMENT"));
                boolean computed = !identity
                        && "YES".equalsIgnoreCase(JdbcCatalogMetadataHelper.safeString(rs, "IS_GENERATEDCOLUMN"));

                String rawUpper = rawType == null ? "" : rawType.trim().toUpperCase(Locale.ROOT);
                boolean isUnboundedText = UNBOUNDED_TEXT_TYPES.contains(rawUpper);
                Integer length = (logicalType == LogicalType.STRING || logicalType == LogicalType.CHAR)
                        && !isUnboundedText && colSize > 0 && colSize < MAX_MEANINGFUL_CHAR_LENGTH
                        ? colSize : null;
                Integer precision = logicalType == LogicalType.DECIMAL && colSize > 0 ? colSize : null;
                Integer scale = logicalType == LogicalType.DECIMAL && decimalDigits >= 0 ? decimalDigits : null;

                tb.columns.add(new ColumnDef(
                        colName, rawType, logicalType, length, precision, scale,
                        nullable, defVal, identity, computed, false, spec
                ));
            }
        }
    }

    private void loadPrimaryKey(
            DatabaseMetaData meta, String catalog, String schema, JdbcCatalogMetadataHelper.TableBuilder tb
    ) throws SQLException {
        Map<Short, String> orderedPk = new TreeMap<>();
        try (ResultSet rs = meta.getPrimaryKeys(catalog, schema, tb.id.name())) {
            while (rs.next()) {
                orderedPk.put(rs.getShort("KEY_SEQ"), rs.getString("COLUMN_NAME"));
            }
        }
        tb.primaryKeyColumns.addAll(orderedPk.values());
    }

    private void loadForeignKeys(
            DatabaseMetaData meta, String catalog, String schema, JdbcCatalogMetadataHelper.TableBuilder tb,
            boolean catalogIsSchema, String omitCatalog
    ) throws SQLException {
        Map<String, FkAccumulator> grouped = new LinkedHashMap<>();
        try (ResultSet rs = meta.getImportedKeys(catalog, schema, tb.id.name())) {
            while (rs.next()) {
                String fkName = rs.getString("FK_NAME");
                String rawPkSchema = rs.getString("PKTABLE_SCHEM");
                String candidatePkSchema = ((rawPkSchema == null || rawPkSchema.isBlank()) && catalogIsSchema)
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

    private void loadUniqueIndexes(
            DatabaseMetaData meta, String catalog, String schema, JdbcCatalogMetadataHelper.TableBuilder tb
    ) throws SQLException {
        Map<String, TreeMap<Short, String>> indexes = new LinkedHashMap<>();
        // approximate=true avoids Oracle ojdbc11 invoking SYS.DBMS_STATS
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
}
