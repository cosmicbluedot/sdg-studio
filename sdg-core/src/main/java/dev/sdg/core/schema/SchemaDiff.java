package dev.sdg.core.schema;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.*;

/**
 * Non-destructive schema drift diff between a baseline schema and an updated schema
 * (after re-uploading DDLs or re-introspecting a live database).
 */
public record SchemaDiff(
        List<TableId> addedTables,
        List<TableId> removedTables,
        List<ColumnChange> columnChanges,
        List<String> warnings
) {
    public enum ChangeKind {
        ADDED,
        REMOVED,
        TYPE_CHANGED,
        LENGTH_NARROWED,
        LENGTH_WIDENED,
        NULLABILITY_TIGHTENED,
        NULLABILITY_RELAXED
    }

    public record ColumnChange(
            TableId tableId,
            String columnName,
            ChangeKind kind,
            String details,
            boolean breaking
    ) {}

    @JsonProperty("hasChanges")
    public boolean hasChanges() {
        return !addedTables.isEmpty() || !removedTables.isEmpty() || !columnChanges.isEmpty();
    }

    @JsonProperty("hasBreakingChanges")
    public boolean hasBreakingChanges() {
        return !removedTables.isEmpty() || columnChanges.stream().anyMatch(ColumnChange::breaking);
    }

    public static SchemaDiff compare(SchemaModel previous, SchemaModel current) {
        List<TableId> addedTables = new ArrayList<>();
        List<TableId> removedTables = new ArrayList<>();
        List<ColumnChange> columnChanges = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        for (TableDef curTable : current.allTables()) {
            if (previous.findTable(curTable.id()).isEmpty()) {
                addedTables.add(curTable.id());
            }
        }
        for (TableDef prevTable : previous.allTables()) {
            Optional<TableDef> maybeCur = current.findTable(prevTable.id());
            if (maybeCur.isEmpty()) {
                removedTables.add(prevTable.id());
                warnings.add("Table removed: " + prevTable.id());
                continue;
            }
            TableDef curTable = maybeCur.get();

            for (ColumnDef curCol : curTable.columns()) {
                Optional<ColumnDef> maybePrev = prevTable.findColumn(curCol.name());
                if (maybePrev.isEmpty()) {
                    columnChanges.add(new ColumnChange(
                            curTable.id(), curCol.name(), ChangeKind.ADDED,
                            "Added " + curCol.rawSqlType(), false
                    ));
                    continue;
                }
                ColumnDef prevCol = maybePrev.get();
                if (prevCol.logicalType() != curCol.logicalType()) {
                    columnChanges.add(new ColumnChange(
                            curTable.id(), curCol.name(), ChangeKind.TYPE_CHANGED,
                            prevCol.logicalType() + " -> " + curCol.logicalType(), true
                    ));
                    warnings.add("Breaking type change on " + curTable.id() + "." + curCol.name());
                }
                if (prevCol.length() != null && curCol.length() != null && !prevCol.length().equals(curCol.length())) {
                    if (curCol.length() < prevCol.length()) {
                        columnChanges.add(new ColumnChange(
                                curTable.id(), curCol.name(), ChangeKind.LENGTH_NARROWED,
                                prevCol.length() + " -> " + curCol.length(), true
                        ));
                        warnings.add("Column length narrowed on " + curTable.id() + "." + curCol.name()
                                + " (" + prevCol.length() + " -> " + curCol.length() + ")");
                    } else {
                        columnChanges.add(new ColumnChange(
                                curTable.id(), curCol.name(), ChangeKind.LENGTH_WIDENED,
                                prevCol.length() + " -> " + curCol.length(), false
                        ));
                    }
                }
                if (prevCol.nullable() && !curCol.nullable()) {
                    columnChanges.add(new ColumnChange(
                            curTable.id(), curCol.name(), ChangeKind.NULLABILITY_TIGHTENED,
                            "NULL -> NOT NULL", true
                    ));
                } else if (!prevCol.nullable() && curCol.nullable()) {
                    columnChanges.add(new ColumnChange(
                            curTable.id(), curCol.name(), ChangeKind.NULLABILITY_RELAXED,
                            "NOT NULL -> NULL", false
                    ));
                }
            }

            for (ColumnDef prevCol : prevTable.columns()) {
                if (curTable.findColumn(prevCol.name()).isEmpty()) {
                    columnChanges.add(new ColumnChange(
                            prevTable.id(), prevCol.name(), ChangeKind.REMOVED,
                            "Removed column (" + prevCol.rawSqlType() + ")", true
                    ));
                    warnings.add("Column removed: " + prevTable.id() + "." + prevCol.name());
                }
            }
        }

        return new SchemaDiff(
                List.copyOf(addedTables),
                List.copyOf(removedTables),
                List.copyOf(columnChanges),
                List.copyOf(warnings)
        );
    }
}
