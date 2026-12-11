package dev.sdg.core.schema;

import java.util.List;
import java.util.Objects;

/**
 * Primary key or unique constraint (single-column or composite).
 */
public record UniqueConstraintDef(
        String name,
        List<String> columns,
        boolean primaryKey
) {
    public UniqueConstraintDef {
        columns = List.copyOf(Objects.requireNonNull(columns, "columns must not be null"));
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("Unique constraint must contain at least one column");
        }
        name = (name == null || name.isBlank())
                ? (primaryKey ? "PK_" : "UQ_") + String.join("_", columns)
                : name;
    }

    public boolean isComposite() {
        return columns.size() > 1;
    }
}
