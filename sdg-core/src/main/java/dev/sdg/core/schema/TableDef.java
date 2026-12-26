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
        List<CheckConstraintDef> checkConstraints,
        List<ExclusionConstraintDef> exclusionConstraints
) {
    public TableDef(
            TableId id,
            List<ColumnDef> columns,
            List<String> primaryKeyColumns,
            List<UniqueConstraintDef> uniqueConstraints,
            List<ForeignKeyDef> foreignKeys,
            List<CheckConstraintDef> checkConstraints
    ) {
        this(id, columns, primaryKeyColumns, uniqueConstraints, foreignKeys, checkConstraints, List.of());
    }

    public TableDef {
        Objects.requireNonNull(id, "id must not be null");
        columns = List.copyOf(Objects.requireNonNull(columns, "columns must not be null"));
        primaryKeyColumns = primaryKeyColumns == null ? List.of() : List.copyOf(primaryKeyColumns);
        uniqueConstraints = uniqueConstraints == null ? List.of() : List.copyOf(uniqueConstraints);
        foreignKeys = foreignKeys == null ? List.of() : List.copyOf(foreignKeys);
        checkConstraints = checkConstraints == null ? List.of() : List.copyOf(checkConstraints);
        exclusionConstraints = exclusionConstraints == null ? List.of() : List.copyOf(exclusionConstraints);
    }

    public Optional<ColumnDef> findColumn(String columnName) {
        if (columnName == null) return Optional.empty();
        String trimmed = columnName.trim();
        for (int i = 0; i < columns.size(); i++) {
            ColumnDef c = columns.get(i);
            if (c.name().equalsIgnoreCase(trimmed)) {
                return Optional.of(c);
            }
        }
        return Optional.empty();
    }

    public boolean isPrimaryKeyColumn(String columnName) {
        if (columnName == null) return false;
        for (int i = 0; i < primaryKeyColumns.size(); i++) {
            if (primaryKeyColumns.get(i).equalsIgnoreCase(columnName)) {
                return true;
            }
        }
        return false;
    }

    public boolean isCompositePrimaryKey() {
        return primaryKeyColumns.size() > 1;
    }

    /**
     * Columns that should be generated (excludes DB-computed and system-temporal columns).
     */
    public List<ColumnDef> generatableColumns() {
        List<ColumnDef> result = new ArrayList<>(columns.size());
        for (int i = 0; i < columns.size(); i++) {
            ColumnDef c = columns.get(i);
            if (!c.isSystemManaged()) result.add(c);
        }
        return result;
    }

    /**
     * Columns suitable for direct JDBC INSERT when identity values are delegated to the database.
     */
    public List<ColumnDef> directInsertColumns(boolean includeIdentity) {
        List<ColumnDef> result = new ArrayList<>(columns.size());
        for (int i = 0; i < columns.size(); i++) {
            ColumnDef c = columns.get(i);
            if (!c.isSystemManaged() && (includeIdentity || !c.identity())) {
                result.add(c);
            }
        }
        return result;
    }

    public List<CheckConstraintDef> checkConstraintsForColumn(String columnName) {
        if (columnName == null || checkConstraints.isEmpty()) return List.of();
        List<CheckConstraintDef> result = null;
        for (int i = 0; i < checkConstraints.size(); i++) {
            CheckConstraintDef ck = checkConstraints.get(i);
            if (ck.columnName() != null && ck.columnName().equalsIgnoreCase(columnName)) {
                if (result == null) result = new ArrayList<>(2);
                result.add(ck);
            }
        }
        return result == null ? List.of() : result;
    }

    public boolean isForeignKeyNullable(ForeignKeyDef fk) {
        List<String> srcCols = fk.sourceColumns();
        for (int i = 0; i < srcCols.size(); i++) {
            Optional<ColumnDef> col = findColumn(srcCols.get(i));
            if (col.isEmpty() || !col.get().nullable()) {
                return false;
            }
        }
        return true;
    }

    public TableDef withAdditionalForeignKey(ForeignKeyDef fk) {
        List<ForeignKeyDef> updated = new ArrayList<>(foreignKeys);
        updated.add(fk);
        return new TableDef(id, columns, primaryKeyColumns, uniqueConstraints, updated, checkConstraints, exclusionConstraints);
    }
}
