package dev.sdg.core.schema;

import java.util.List;
import java.util.Objects;

/**
 * Foreign key relationship between a source (child) table and a target (parent) table.
 * Supports single-column and composite foreign keys, as well as user-declared logical FKs.
 */
public record ForeignKeyDef(
        String name,
        TableId sourceTable,
        List<String> sourceColumns,
        TableId targetTable,
        List<String> targetColumns,
        boolean logical
) {
    public ForeignKeyDef {
        Objects.requireNonNull(sourceTable, "sourceTable must not be null");
        Objects.requireNonNull(targetTable, "targetTable must not be null");
        sourceColumns = List.copyOf(Objects.requireNonNull(sourceColumns, "sourceColumns must not be null"));
        targetColumns = List.copyOf(Objects.requireNonNull(targetColumns, "targetColumns must not be null"));
        if (sourceColumns.isEmpty() || sourceColumns.size() != targetColumns.size()) {
            throw new IllegalArgumentException("Foreign key source and target column lists must be non-empty and equal length");
        }
        name = (name == null || name.isBlank())
                ? "FK_" + sourceTable.name() + "_" + String.join("_", sourceColumns)
                : name;
    }

    public boolean isSelfReference() {
        return sourceTable.equals(targetTable);
    }

    public boolean isComposite() {
        return sourceColumns.size() > 1;
    }
}
