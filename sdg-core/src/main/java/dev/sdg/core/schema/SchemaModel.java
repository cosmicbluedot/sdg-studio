package dev.sdg.core.schema;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectType;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Complete normalized database schema containing tables, columns, constraints, and relationships.
 */
@PublicApi
public final class SchemaModel {

    private final DialectId dialect;
    private final Map<TableId, TableDef> tables;
    private final Map<String, DialectId> dataSourceDialects;
    private final Map<String, TableDef> bySqlNameUpper;
    private final Map<String, TableDef> byBareNameUpper;
    private final Map<String, Map<String, TableDef>> byDataSourceAndBareUpper;

    public SchemaModel(DialectType dialect, Collection<TableDef> tableDefs) {
        this(DialectId.from(Objects.requireNonNull(dialect, "dialect must not be null")), tableDefs, Map.of());
    }

    public SchemaModel(DialectType dialect, Collection<TableDef> tableDefs, Map<String, DialectType> dataSourceDialects) {
        this(
                DialectId.from(Objects.requireNonNull(dialect, "dialect must not be null")),
                tableDefs,
                toDialectIdMap(Objects.requireNonNull(dataSourceDialects, "dataSourceDialects must not be null"))
        );
    }

    public SchemaModel(DialectId dialect, Collection<TableDef> tableDefs) {
        this(dialect, tableDefs, Map.of());
    }

    public SchemaModel(DialectId dialect, Collection<TableDef> tableDefs, Map<String, DialectId> dataSourceDialects) {
        this.dialect = Objects.requireNonNull(dialect, "dialect must not be null");
        Map<TableId, TableDef> map = new LinkedHashMap<>();
        for (TableDef table : Objects.requireNonNull(tableDefs, "tableDefs must not be null")) {
            map.put(table.id(), table);
        }
        this.tables = Collections.unmodifiableMap(map);
        this.dataSourceDialects = Collections.unmodifiableMap(new LinkedHashMap<>(
                Objects.requireNonNull(dataSourceDialects, "dataSourceDialects must not be null")));

        Map<String, TableDef> sqlIdx = new HashMap<>(map.size() * 2);
        Map<String, TableDef> bareIdx = new HashMap<>(map.size() * 2);
        Map<String, Map<String, TableDef>> dsBareIdx = new HashMap<>();
        for (TableDef table : map.values()) {
            sqlIdx.putIfAbsent(table.id().sqlName().toUpperCase(Locale.ROOT), table);
            String bareUpper = table.id().name().toUpperCase(Locale.ROOT);
            bareIdx.putIfAbsent(bareUpper, table);
            if (table.id().dataSource() != null) {
                dsBareIdx.computeIfAbsent(table.id().dataSource().toUpperCase(Locale.ROOT), _ -> new HashMap<>())
                        .putIfAbsent(bareUpper, table);
            }
        }
        this.bySqlNameUpper = sqlIdx;
        this.byBareNameUpper = bareIdx;
        this.byDataSourceAndBareUpper = dsBareIdx;
    }

    private static Map<String, DialectId> toDialectIdMap(Map<String, DialectType> legacy) {
        Map<String, DialectId> converted = new LinkedHashMap<>(legacy.size());
        for (Map.Entry<String, DialectType> entry : legacy.entrySet()) {
            converted.put(entry.getKey(), DialectId.from(entry.getValue()));
        }
        return converted;
    }

    public Map<String, DialectType> dataSourceDialects() {
        Map<String, DialectType> legacy = new LinkedHashMap<>(dataSourceDialects.size());
        for (Map.Entry<String, DialectId> entry : dataSourceDialects.entrySet()) {
            legacy.put(entry.getKey(), entry.getValue().toLegacyTypeOrGeneric());
        }
        return Collections.unmodifiableMap(legacy);
    }

    public Map<String, DialectId> dataSourceDialectIds() {
        return dataSourceDialects;
    }

    public DialectType dialectFor(TableId tableId) {
        return dialectIdFor(tableId).toLegacyTypeOrGeneric();
    }

    public DialectId dialectIdFor(TableId tableId) {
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
            return new TableDef(newId, t.columns(), t.primaryKeyColumns(), t.uniqueConstraints(), newFks, t.checkConstraints(), t.exclusionConstraints());
        }).toList();
        return new SchemaModel(dialect, prefixed, Map.of(dataSourceId, dialect));
    }

    /**
     * Merges multiple data-source-qualified schemas into a single unified {@link SchemaModel}.
     */
    public static SchemaModel merge(DialectType defaultDialect, Map<String, SchemaModel> byDataSource) {
        return merge(DialectId.from(Objects.requireNonNull(defaultDialect, "defaultDialect must not be null")), byDataSource);
    }

    public static SchemaModel merge(DialectId defaultDialect, Map<String, SchemaModel> byDataSource) {
        List<TableDef> allTables = new ArrayList<>();
        Map<String, DialectId> dsDialects = new LinkedHashMap<>();
        for (Map.Entry<String, SchemaModel> e : byDataSource.entrySet()) {
            String dsId = e.getKey();
            SchemaModel scoped = e.getValue().withDataSource(dsId);
            allTables.addAll(scoped.allTables());
            dsDialects.put(dsId, e.getValue().dialectId());
        }
        return new SchemaModel(defaultDialect, allTables, dsDialects);
    }

    public DialectType dialect() {
        return dialect.toLegacyTypeOrGeneric();
    }

    public DialectId dialectId() {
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
            TableDef bySql = bySqlNameUpper.get(id.sqlName().toUpperCase(Locale.ROOT));
            if (bySql != null) return Optional.of(bySql);
        }
        if (id.schema() == null) {
            String bareUpper = id.name().toUpperCase(Locale.ROOT);
            if (id.dataSource() == null) {
                return Optional.ofNullable(byBareNameUpper.get(bareUpper));
            }
            Map<String, TableDef> dsMap = byDataSourceAndBareUpper.get(id.dataSource().toUpperCase(Locale.ROOT));
            return dsMap != null ? Optional.ofNullable(dsMap.get(bareUpper)) : Optional.empty();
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
