package dev.sdg.core.schema;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.dialect.DialectType;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Complete normalized database schema containing tables, columns, constraints, and relationships.
 */
@PublicApi
public final class SchemaModel {

    private final DialectType dialect;
    private final Map<TableId, TableDef> tables;
    private final Map<String, DialectType> dataSourceDialects;

    public SchemaModel(DialectType dialect, Collection<TableDef> tableDefs) {
        this(dialect, tableDefs, Map.of());
    }

    public SchemaModel(DialectType dialect, Collection<TableDef> tableDefs, Map<String, DialectType> dataSourceDialects) {
        this.dialect = Objects.requireNonNull(dialect, "dialect must not be null");
        Map<TableId, TableDef> map = new LinkedHashMap<>();
        for (TableDef table : Objects.requireNonNull(tableDefs, "tableDefs must not be null")) {
            map.put(table.id(), table);
        }
        this.tables = Collections.unmodifiableMap(map);
        this.dataSourceDialects = Collections.unmodifiableMap(new LinkedHashMap<>(dataSourceDialects));
    }

    public Map<String, DialectType> dataSourceDialects() {
        return dataSourceDialects;
    }

    public DialectType dialectFor(TableId tableId) {
        if (tableId != null && tableId.dataSource() != null && dataSourceDialects.containsKey(tableId.dataSource())) {
            return dataSourceDialects.get(tableId.dataSource());
        }
        return dialect;
    }

    /**
     * Prefixes every table and intra-source foreign key in this schema with a data source ID
     * so multiple databases can be merged cleanly into one unified multi-datasource schema.
     */
    public SchemaModel withDataSource(String dataSourceId) {
        if (dataSourceId == null || dataSourceId.isBlank()) return this;
        List<TableDef> prefixed = tables.values().stream().map(t -> {
            TableId newId = t.id().withDataSource(dataSourceId);
            List<ForeignKeyDef> newFks = t.foreignKeys().stream()
                    .map(fk -> new ForeignKeyDef(
                            fk.name(),
                            fk.sourceTable().withDataSource(dataSourceId),
                            fk.sourceColumns(),
                            fk.targetTable().dataSource() == null
                                    ? fk.targetTable().withDataSource(dataSourceId)
                                    : fk.targetTable(),
                            fk.targetColumns(),
                            fk.logical()
                    ))
                    .toList();
            return new TableDef(newId, t.columns(), t.primaryKeyColumns(), t.uniqueConstraints(), newFks, t.checkConstraints());
        }).toList();
        return new SchemaModel(dialect, prefixed, Map.of(dataSourceId, dialect));
    }

    /**
     * Merges multiple data-source-qualified schemas into a single unified {@link SchemaModel}.
     */
    public static SchemaModel merge(DialectType defaultDialect, Map<String, SchemaModel> byDataSource) {
        List<TableDef> allTables = new ArrayList<>();
        Map<String, DialectType> dsDialects = new LinkedHashMap<>();
        for (Map.Entry<String, SchemaModel> e : byDataSource.entrySet()) {
            String dsId = e.getKey();
            SchemaModel scoped = e.getValue().withDataSource(dsId);
            allTables.addAll(scoped.allTables());
            dsDialects.put(dsId, e.getValue().dialect());
        }
        return new SchemaModel(defaultDialect, allTables, dsDialects);
    }

    public DialectType dialect() {
        return dialect;
    }

    public Map<TableId, TableDef> tables() {
        return tables;
    }

    public List<TableDef> allTables() {
        return List.copyOf(tables.values());
    }

    public Optional<TableDef> findTable(TableId id) {
        if (id == null) return Optional.empty();
        TableDef exact = tables.get(id);
        if (exact != null) return Optional.of(exact);
        if (id.dataSource() == null) {
            Optional<TableDef> bySql = tables.values().stream()
                    .filter(t -> t.id().sqlName().equalsIgnoreCase(id.sqlName()))
                    .findFirst();
            if (bySql.isPresent()) return bySql;
        }
        if (id.schema() == null) {
            return tables.values().stream()
                    .filter(t -> (id.dataSource() == null || id.dataSource().equalsIgnoreCase(t.id().dataSource()))
                            && t.id().name().equalsIgnoreCase(id.name()))
                    .findFirst();
        }
        return Optional.empty();
    }

    public Optional<TableDef> findTable(String rawName) {
        return findTable(TableId.parse(rawName, null));
    }

    public TableDef requireTable(TableId id) {
        return findTable(id).orElseThrow(() -> new IllegalArgumentException("Table not found in schema: " + id));
    }

    public List<ForeignKeyDef> incomingForeignKeys(TableId targetTable) {
        return tables.values().stream()
                .flatMap(t -> t.foreignKeys().stream())
                .filter(fk -> fk.targetTable().equals(targetTable))
                .toList();
    }

    public int tableCount() {
        return tables.size();
    }
}
