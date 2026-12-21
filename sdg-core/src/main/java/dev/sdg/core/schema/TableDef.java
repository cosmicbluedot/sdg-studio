package dev.sdg.core.schema;

import dev.sdg.core.api.PublicApi;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Normalized representation of a database table and all of its constraints.
 */
@PublicApi
public record TableDef(
        TableId id,
        List<ColumnDef> columns,
        List<String> primaryKeyColumns,
        List<UniqueConstraintDef> uniqueConstraints,
        List<ForeignKeyDef> foreignKeys,
        List<CheckConstraintDef> checkConstraints
) {
    public TableDef {
        Objects.requireNonNull(id, "id must not be null");
        columns = List.copyOf(Objects.requireNonNull(columns, "columns must not be null"));
        primaryKeyColumns = primaryKeyColumns == null ? List.of() : List.copyOf(primaryKeyColumns);
        uniqueConstraints = uniqueConstraints == null ? List.of() : List.copyOf(uniqueConstraints);
        foreignKeys = foreignKeys == null ? List.of() : List.copyOf(foreignKeys);
        checkConstraints = checkConstraints == null ? List.of() : List.copyOf(checkConstraints);
    }

    public Optional<ColumnDef> findColumn(String columnName) {
        if (columnName == null) return Optional.empty();
        String target = columnName.trim().toUpperCase(Locale.ROOT);
        return columns.stream()
                .filter(c -> c.name().toUpperCase(Locale.ROOT).equals(target))
                .findFirst();
    }

    public boolean isPrimaryKeyColumn(String columnName) {
        String target = columnName.toUpperCase(Locale.ROOT);
        return primaryKeyColumns.stream().anyMatch(pk -> pk.toUpperCase(Locale.ROOT).equals(target));
    }

    public boolean isCompositePrimaryKey() {
        return primaryKeyColumns.size() > 1;
    }

    /**
     * Columns that should be generated (excludes DB-computed and system-temporal columns).
     */
    public List<ColumnDef> generatableColumns() {
        return columns.stream().filter(c -> !c.isSystemManaged()).toList();
    }

    /**
     * Columns suitable for direct JDBC INSERT when identity values are delegated to the database.
     */
    public List<ColumnDef> directInsertColumns(boolean includeIdentity) {
        return columns.stream()
                .filter(c -> !c.isSystemManaged() && (includeIdentity || !c.identity()))
                .toList();
    }

    public List<CheckConstraintDef> checkConstraintsForColumn(String columnName) {
        String target = columnName.toUpperCase(Locale.ROOT);
        return checkConstraints.stream()
                .filter(ck -> ck.columnName() != null && ck.columnName().toUpperCase(Locale.ROOT).equals(target))
                .toList();
    }

    public boolean isForeignKeyNullable(ForeignKeyDef fk) {
        return fk.sourceColumns().stream()
                .allMatch(col -> findColumn(col).map(ColumnDef::nullable).orElse(false));
    }

    public TableDef withAdditionalForeignKey(ForeignKeyDef fk) {
        List<ForeignKeyDef> updated = new ArrayList<>(foreignKeys);
        updated.add(fk);
        return new TableDef(id, columns, primaryKeyColumns, uniqueConstraints, updated, checkConstraints);
    }
}
