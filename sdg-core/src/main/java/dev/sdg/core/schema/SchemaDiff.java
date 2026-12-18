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
        List<String> warnings,
        List<ConstraintChange> constraintChanges
) {
    public SchemaDiff {
        addedTables = addedTables == null ? List.of() : List.copyOf(addedTables);
        removedTables = removedTables == null ? List.of() : List.copyOf(removedTables);
        columnChanges = columnChanges == null ? List.of() : List.copyOf(columnChanges);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
        constraintChanges = constraintChanges == null ? List.of() : List.copyOf(constraintChanges);
    }

    /** Backward-compatible 4-argument constructor (empty {@code constraintChanges}). */
    public SchemaDiff(
            List<TableId> addedTables,
            List<TableId> removedTables,
            List<ColumnChange> columnChanges,
            List<String> warnings
    ) {
        this(addedTables, removedTables, columnChanges, warnings, List.of());
    }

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

    /**
     * Table-level constraint drift: {@code PK_CHANGED}, {@code FK_ADDED}, {@code FK_REMOVED},
     * {@code UNIQUE_ADDED}, {@code UNIQUE_REMOVED}, {@code CHECK_ADDED}, {@code CHECK_REMOVED}.
     */
    public record ConstraintChange(
            TableId tableId,
            String kind,
            String name,
            String details,
            boolean breaking
    ) {}

    @JsonProperty("hasChanges")
    public boolean hasChanges() {
        return !addedTables.isEmpty()
                || !removedTables.isEmpty()
                || !columnChanges.isEmpty()
                || !constraintChanges.isEmpty();
    }

    @JsonProperty("hasBreakingChanges")
    public boolean hasBreakingChanges() {
        return !removedTables.isEmpty()
                || columnChanges.stream().anyMatch(ColumnChange::breaking)
                || constraintChanges.stream().anyMatch(ConstraintChange::breaking);
    }

    public static SchemaDiff compare(SchemaModel previous, SchemaModel current) {
        List<TableId> addedTables = new ArrayList<>();
        List<TableId> removedTables = new ArrayList<>();
        List<ColumnChange> columnChanges = new ArrayList<>();
        List<ConstraintChange> constraintChanges = new ArrayList<>();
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

            compareConstraints(prevTable, curTable, constraintChanges, warnings);
        }

        return new SchemaDiff(addedTables, removedTables, columnChanges, warnings, constraintChanges);
    }

    private static void compareConstraints(
            TableDef prev,
            TableDef cur,
            List<ConstraintChange> out,
            List<String> warnings
    ) {
        // 1. Primary key columns (order-sensitive, case-insensitive)
        List<String> prevPk = upperList(prev.primaryKeyColumns());
        List<String> curPk = upperList(cur.primaryKeyColumns());
        if (!prevPk.equals(curPk)) {
            out.add(new ConstraintChange(
                    cur.id(), "PK_CHANGED", "PRIMARY KEY",
                    formatCols(prev.primaryKeyColumns()) + " -> " + formatCols(cur.primaryKeyColumns()),
                    true
            ));
            warnings.add("Primary key changed on " + cur.id());
        }

        // 2. Foreign keys (by structural signature: sourceCols -> targetTable(targetCols))
        Map<String, ForeignKeyDef> prevFks = new LinkedHashMap<>();
        for (ForeignKeyDef fk : prev.foreignKeys()) prevFks.putIfAbsent(fkSignature(fk), fk);
        Map<String, ForeignKeyDef> curFks = new LinkedHashMap<>();
        for (ForeignKeyDef fk : cur.foreignKeys()) curFks.putIfAbsent(fkSignature(fk), fk);

        for (Map.Entry<String, ForeignKeyDef> e : curFks.entrySet()) {
            if (!prevFks.containsKey(e.getKey())) {
                ForeignKeyDef fk = e.getValue();
                out.add(new ConstraintChange(
                        cur.id(), "FK_ADDED", fk.name(),
                        formatCols(fk.sourceColumns()) + " -> " + fk.targetTable().qualifiedName() + formatCols(fk.targetColumns()),
                        true
                ));
            }
        }
        for (Map.Entry<String, ForeignKeyDef> e : prevFks.entrySet()) {
            if (!curFks.containsKey(e.getKey())) {
                ForeignKeyDef fk = e.getValue();
                out.add(new ConstraintChange(
                        cur.id(), "FK_REMOVED", fk.name(),
                        "Removed FK " + formatCols(fk.sourceColumns()) + " -> " + fk.targetTable().qualifiedName(),
                        true
                ));
                warnings.add("Foreign key removed on " + cur.id() + ": " + fk.name());
            }
        }

        // 3. Unique constraints (non-PK, by normalized column tuple)
        Map<String, UniqueConstraintDef> prevUq = new LinkedHashMap<>();
        for (UniqueConstraintDef u : prev.uniqueConstraints()) {
            if (!u.primaryKey()) prevUq.putIfAbsent(String.join(",", upperList(u.columns())), u);
        }
        Map<String, UniqueConstraintDef> curUq = new LinkedHashMap<>();
        for (UniqueConstraintDef u : cur.uniqueConstraints()) {
            if (!u.primaryKey()) curUq.putIfAbsent(String.join(",", upperList(u.columns())), u);
        }
        for (Map.Entry<String, UniqueConstraintDef> e : curUq.entrySet()) {
            if (!prevUq.containsKey(e.getKey())) {
                out.add(new ConstraintChange(
                        cur.id(), "UNIQUE_ADDED", e.getValue().name(),
                        "UNIQUE " + formatCols(e.getValue().columns()),
                        true
                ));
            }
        }
        for (Map.Entry<String, UniqueConstraintDef> e : prevUq.entrySet()) {
            if (!curUq.containsKey(e.getKey())) {
                out.add(new ConstraintChange(
                        cur.id(), "UNIQUE_REMOVED", e.getValue().name(),
                        "Removed UNIQUE " + formatCols(e.getValue().columns()),
                        false
                ));
            }
        }

        // 4. CHECK constraints (by normalized expression)
        Map<String, CheckConstraintDef> prevCk = new LinkedHashMap<>();
        for (CheckConstraintDef ck : prev.checkConstraints()) prevCk.putIfAbsent(normExpr(ck.expression()), ck);
        Map<String, CheckConstraintDef> curCk = new LinkedHashMap<>();
        for (CheckConstraintDef ck : cur.checkConstraints()) curCk.putIfAbsent(normExpr(ck.expression()), ck);

        for (Map.Entry<String, CheckConstraintDef> e : curCk.entrySet()) {
            if (!prevCk.containsKey(e.getKey())) {
                out.add(new ConstraintChange(
                        cur.id(), "CHECK_ADDED", e.getValue().name(),
                        e.getValue().expression(),
                        true
                ));
            }
        }
        for (Map.Entry<String, CheckConstraintDef> e : prevCk.entrySet()) {
            if (!curCk.containsKey(e.getKey())) {
                out.add(new ConstraintChange(
                        cur.id(), "CHECK_REMOVED", e.getValue().name(),
                        "Removed CHECK (" + e.getValue().expression() + ")",
                        false
                ));
            }
        }
    }

    private static List<String> upperList(List<String> cols) {
        return cols.stream().map(c -> c.trim().toUpperCase(Locale.ROOT)).toList();
    }

    private static String fkSignature(ForeignKeyDef fk) {
        return String.join(",", upperList(fk.sourceColumns()))
                + "->" + fk.targetTable().qualifiedName().toUpperCase(Locale.ROOT)
                + "(" + String.join(",", upperList(fk.targetColumns())) + ")";
    }

    private static String normExpr(String expr) {
        return expr == null ? "" : expr.trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
    }

    private static String formatCols(List<String> cols) {
        return cols.isEmpty() ? "(none)" : "(" + String.join(", ", cols) + ")";
    }
}
