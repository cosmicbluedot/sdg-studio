package dev.sdg.core.schema;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.sdg.core.config.*;
import dev.sdg.core.schema.SchemaDiff.ChangeKind;
import dev.sdg.core.schema.SchemaDiff.ColumnChange;
import dev.sdg.core.schema.SchemaDiff.ConstraintChange;

import java.util.*;

/**
 * Maps a {@link SchemaDiff} onto configured {@link ProjectConfig} rules to highlight impacted or
 * orphaned rules, and delegates non-destructive draft-only remediation to {@link SchemaDriftHealer}.
 */
public final class SchemaDriftAnalyzer {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ImpactedRule(
            String table,
            String ruleKind,
            String ruleName,
            String column,
            String severity,
            String reason,
            String remediationAction
    ) {}

    public record HealResult(
            ProjectConfig healedConfig,
            List<String> actionsTaken,
            List<ValidationIssue> remainingIssues
    ) {}

    private SchemaDriftAnalyzer() {}

    /** Identifies every configured rule in {@code config} impacted by {@code diff}. */
    public static List<ImpactedRule> analyzeImpact(SchemaModel current, SchemaDiff diff, ProjectConfig config) {
        if (diff == null || config == null || !diff.hasChanges()) return List.of();
        List<ImpactedRule> out = new ArrayList<>();

        Set<String> removedTableKeys = new HashSet<>();
        for (TableId tid : diff.removedTables()) {
            addTableAliases(removedTableKeys, tid);
        }

        // Group column changes by normalized table key -> normalized column name
        Map<String, List<ColumnChange>> colChangesByTable = new HashMap<>();
        for (ColumnChange cc : diff.columnChanges()) {
            if (cc.kind() == ChangeKind.ADDED || cc.kind() == ChangeKind.LENGTH_WIDENED
                    || cc.kind() == ChangeKind.NULLABILITY_RELAXED) {
                continue;
            }
            for (String alias : aliases(cc.tableId())) {
                colChangesByTable.computeIfAbsent(alias, k -> new ArrayList<>()).add(cc);
            }
        }

        Map<String, List<ConstraintChange>> conChangesByTable = new HashMap<>();
        for (ConstraintChange cc : diff.constraintChanges()) {
            if (!cc.breaking()) continue;
            for (String alias : aliases(cc.tableId())) {
                conChangesByTable.computeIfAbsent(alias, k -> new ArrayList<>()).add(cc);
            }
        }

        for (Map.Entry<String, TableConfig> entry : config.getTables().entrySet()) {
            String tableKey = entry.getKey();
            TableConfig tc = entry.getValue();
            if (tc == null) continue;
            String normT = tableKey.trim().toUpperCase(Locale.ROOT);

            if (removedTableKeys.contains(normT)) {
                int ruleCount = tc.getColumns().size() + tc.getLinkedColumns().size() + tc.getNullGroups().size()
                        + tc.getCategoricalDependencies().size() + tc.getTimeSeriesDrifts().size()
                        + tc.getExclusiveGroups().size() + tc.getLogicalUniqueKeys().size()
                        + tc.getRowInvariants().size() + tc.getSiblingSplits().size()
                        + tc.getNonOverlappingRanges().size() + tc.getScopedForeignKeys().size()
                        + (tc.getLifecycleChain() != null ? 1 : 0) + (tc.getStateMachine() != null ? 1 : 0);
                out.add(new ImpactedRule(
                        tableKey, "TABLE", tableKey, null, "ERROR",
                        "Table was removed from schema (" + ruleCount + " configured rule(s) orphaned).",
                        "REMOVE_TABLE_CONFIG"
                ));
                continue;
            }

            List<ColumnChange> changes = deduplicateColChanges(colChangesByTable.getOrDefault(normT, List.of()));
            for (ColumnChange cc : changes) {
                String colUp = cc.columnName().trim().toUpperCase(Locale.ROOT);
                boolean removed = cc.kind() == ChangeKind.REMOVED;
                boolean typeChanged = cc.kind() == ChangeKind.TYPE_CHANGED;
                boolean tightened = cc.kind() == ChangeKind.NULLABILITY_TIGHTENED;
                boolean narrowed = cc.kind() == ChangeKind.LENGTH_NARROWED;

                // Column rules
                for (Map.Entry<String, ColumnRuleConfig> ce : tc.getColumns().entrySet()) {
                    if (!ce.getKey().equalsIgnoreCase(cc.columnName())) continue;
                    ColumnRuleConfig r = ce.getValue();
                    if (removed) {
                        out.add(new ImpactedRule(tableKey, "COLUMN_RULE", ce.getKey(), ce.getKey(), "ERROR",
                                "Column removed; generation rule (" + r.getType() + ") is orphaned.", "REMOVE_COLUMN_RULE"));
                    } else if (typeChanged) {
                        out.add(new ImpactedRule(tableKey, "COLUMN_RULE", ce.getKey(), ce.getKey(), "ERROR",
                                "Column type changed (" + cc.details() + "); rule (" + r.getType() + ") may be incompatible.", "RESET_COLUMN_RULE"));
                    } else if (tightened && r.getNullRate() != null && r.getNullRate() > 0.0) {
                        out.add(new ImpactedRule(tableKey, "COLUMN_RULE", ce.getKey(), ce.getKey(), "ERROR",
                                "Column tightened to NOT NULL while nullRate is " + Math.round(r.getNullRate() * 100) + "%.", "RESET_NULL_RATE"));
                    } else if (narrowed) {
                        out.add(new ImpactedRule(tableKey, "COLUMN_RULE", ce.getKey(), ce.getKey(), "WARNING",
                                "Column length narrowed (" + cc.details() + "); verify pattern/code-set lengths.", "REVIEW"));
                    }
                }

                // Linked columns
                for (LinkedColumnsConfig g : tc.getLinkedColumns()) {
                    if (containsIgnoreCase(g.getColumns(), cc.columnName()) && (removed || typeChanged)) {
                        out.add(new ImpactedRule(tableKey, "LINKED_COLUMNS", label(g.getName(), "Linked columns"),
                                cc.columnName(), "ERROR",
                                "Linked column " + cc.columnName() + " was " + (removed ? "removed" : "retyped (" + cc.details() + ")") + ".",
                                "PRUNE_LINKED_COLUMN"));
                    }
                }

                // Null groups
                for (NullGroupConfig g : tc.getNullGroups()) {
                    if (containsIgnoreCase(g.getColumns(), cc.columnName()) && (removed || tightened)) {
                        out.add(new ImpactedRule(tableKey, "NULL_GROUP", label(g.getName(), "Blank-together group"),
                                cc.columnName(), "ERROR",
                                "Column " + cc.columnName() + " in blank-together group was "
                                        + (removed ? "removed." : "tightened to NOT NULL."),
                                "PRUNE_NULL_GROUP"));
                    }
                }

                // Time-series drift
                for (TimeSeriesDriftConfig ts : tc.getTimeSeriesDrifts()) {
                    boolean hitsCol = eq(ts.getColumn(), colUp);
                    boolean hitsPart = eq(ts.getPartitionBy(), colUp);
                    if ((hitsCol && (removed || typeChanged)) || (hitsPart && removed)) {
                        out.add(new ImpactedRule(tableKey, "TIME_SERIES", label(ts.getName(), "Time-series drift"),
                                cc.columnName(), "ERROR",
                                "Time-series drift references " + cc.columnName() + " (" + cc.kind() + ").",
                                "REMOVE_TIME_SERIES"));
                    }
                }

                // Categorical dependencies
                for (CategoricalDependencyConfig cd : tc.getCategoricalDependencies()) {
                    if ((eq(cd.getTargetColumn(), colUp) || containsIgnoreCase(cd.getGivenColumns(), cc.columnName())) && removed) {
                        out.add(new ImpactedRule(tableKey, "CATEGORICAL_DEP", label(cd.getName(), "Category CPT"),
                                cc.columnName(), "ERROR",
                                "Category dependency references removed column " + cc.columnName() + ".",
                                "REMOVE_CATEGORICAL_DEP"));
                    }
                }

                // Exclusive (XOR) groups
                for (ExclusiveGroupConfig g : tc.getExclusiveGroups()) {
                    if (containsIgnoreCase(g.getColumns(), cc.columnName()) && (removed || tightened)) {
                        out.add(new ImpactedRule(tableKey, "EXCLUSIVE_GROUP", label(g.getName(), "Either/Or group"),
                                cc.columnName(), "ERROR",
                                "Either/Or group column " + cc.columnName() + " was "
                                        + (removed ? "removed." : "tightened to NOT NULL."),
                                "PRUNE_EXCLUSIVE_GROUP"));
                    }
                }

                // Logical unique keys
                for (LogicalUniqueKeyConfig u : tc.getLogicalUniqueKeys()) {
                    if (containsIgnoreCase(u.getColumns(), cc.columnName()) && removed) {
                        out.add(new ImpactedRule(tableKey, "LOGICAL_UNIQUE", label(u.getName(), "Logical unique key"),
                                cc.columnName(), "ERROR",
                                "Logical unique key references removed column " + cc.columnName() + ".",
                                "PRUNE_LOGICAL_UNIQUE"));
                    }
                }

                // Sibling splits
                for (SiblingSplitConfig s : tc.getSiblingSplits()) {
                    if ((eq(s.getColumn(), colUp) || eq(s.getDebitCreditColumn(), colUp)) && (removed || typeChanged)) {
                        out.add(new ImpactedRule(tableKey, "SIBLING_SPLIT", label(s.getName(), "Exact split"),
                                cc.columnName(), "ERROR",
                                "Sibling split column " + cc.columnName() + " was " + cc.kind() + ".",
                                "REMOVE_SIBLING_SPLIT"));
                    }
                }

                // Non-overlapping ranges
                for (NonOverlappingRangeConfig nr : tc.getNonOverlappingRanges()) {
                    if ((eq(nr.getStartColumn(), colUp) || eq(nr.getEndColumn(), colUp)
                            || containsIgnoreCase(nr.getPartitionColumns(), cc.columnName())) && (removed || typeChanged)) {
                        out.add(new ImpactedRule(tableKey, "NON_OVERLAPPING", label(nr.getName(), "No-overlap range"),
                                cc.columnName(), "ERROR",
                                "Non-overlapping range references " + cc.columnName() + " (" + cc.kind() + ").",
                                "REVIEW"));
                    }
                }

                // Scoped foreign keys
                for (ScopedForeignKeyConfig sf : tc.getScopedForeignKeys()) {
                    if ((eq(sf.getLocalColumn(), colUp) || containsIgnoreCase(sf.getFkColumns(), cc.columnName())) && removed) {
                        out.add(new ImpactedRule(tableKey, "SCOPED_FK", label(sf.getName(), "Same-owner FK"),
                                cc.columnName(), "ERROR",
                                "Scoped FK references removed column " + cc.columnName() + ".",
                                "REVIEW"));
                    }
                }

                // Lifecycle chain & state machine
                LifecycleChainConfig lc = tc.getLifecycleChain();
                if (lc != null && (eq(lc.getSequenceColumn(), colUp) || eq(lc.getDateColumn(), colUp)) && (removed || typeChanged)) {
                    out.add(new ImpactedRule(tableKey, "LIFECYCLE", "Ordered lifecycle",
                            cc.columnName(), "ERROR",
                            "Lifecycle references " + cc.columnName() + " (" + cc.kind() + ").",
                            "REVIEW"));
                }
                StateMachineConfig sm = tc.getStateMachine();
                if (sm != null && (eq(sm.getStateColumn(), colUp) || eq(sm.getSequenceColumn(), colUp)
                        || eq(sm.getDateColumn(), colUp)) && (removed || typeChanged)) {
                    out.add(new ImpactedRule(tableKey, "STATE_MACHINE", label(sm.getName(), "State machine"),
                            cc.columnName(), "ERROR",
                            "State machine references " + cc.columnName() + " (" + cc.kind() + ").",
                            "REVIEW"));
                }

                // Row invariants (SpEL heuristic check for #row['col'])
                for (RowInvariantConfig ri : tc.getRowInvariants()) {
                    if (removed && mentionsColumn(ri.getExpression(), cc.columnName())) {
                        out.add(new ImpactedRule(tableKey, "ROW_INVARIANT", label(ri.getName(), "Row check"),
                                cc.columnName(), "WARNING",
                                "Row check expression references removed column " + cc.columnName() + ".",
                                "REVIEW"));
                    }
                }

                // Parent rollups
                if (tc.getRollups() != null) {
                    for (TableConfig.RollupRuleConfig ro : tc.getRollups()) {
                        if (eq(ro.getTargetColumn(), colUp) && (removed || typeChanged)) {
                            out.add(new ImpactedRule(tableKey, "ROLLUP", "Rollup → " + ro.getTargetColumn(),
                                    cc.columnName(), "ERROR",
                                    "Rollup target column " + cc.columnName() + " was " + cc.kind() + ".",
                                    "REVIEW"));
                        }
                    }
                }
            }

            // Constraint drift impacts (FK_REMOVED / PK_CHANGED / CHECK_ADDED)
            for (ConstraintChange cc : deduplicateConChanges(conChangesByTable.getOrDefault(normT, List.of()))) {
                if ("FK_REMOVED".equals(cc.kind()) && (tc.getParentTable() != null || tc.getLifecycleChain() != null
                        || tc.getStateMachine() != null || !tc.getScopedForeignKeys().isEmpty())) {
                    out.add(new ImpactedRule(tableKey, "CONSTRAINT", cc.name(), null, "WARNING",
                            cc.details() + " — verify parent-child rules or declare a logical FK.", "REVIEW"));
                } else if ("PK_CHANGED".equals(cc.kind())) {
                    out.add(new ImpactedRule(tableKey, "CONSTRAINT", cc.name(), null, "WARNING",
                            "Primary key changed (" + cc.details() + ") — review unique/sequence rules and child FKs.", "REVIEW"));
                }
            }
        }

        // Project-level invariants
        for (BusinessInvariantConfig inv : config.getInvariants()) {
            if (inv.getTable() != null && removedTableKeys.contains(inv.getTable().trim().toUpperCase(Locale.ROOT))) {
                out.add(new ImpactedRule(inv.getTable(), "INVARIANT", label(inv.getName(), "Business invariant"),
                        null, "ERROR", "Invariant targets removed table " + inv.getTable() + ".", "REMOVE_INVARIANT"));
            }
            if (inv.getChildTable() != null && removedTableKeys.contains(inv.getChildTable().trim().toUpperCase(Locale.ROOT))) {
                out.add(new ImpactedRule(inv.getChildTable(), "INVARIANT", label(inv.getName(), "Business invariant"),
                        null, "ERROR", "Invariant child table " + inv.getChildTable() + " was removed.", "REMOVE_INVARIANT"));
            }
        }

        // Logical foreign keys referencing removed tables
        if (config.getLogicalForeignKeys() != null) {
            for (ProjectConfig.LogicalForeignKeyConfig lfk : config.getLogicalForeignKeys()) {
                boolean srcGone = lfk.getSourceTable() != null && removedTableKeys.contains(lfk.getSourceTable().trim().toUpperCase(Locale.ROOT));
                boolean tgtGone = lfk.getTargetTable() != null && removedTableKeys.contains(lfk.getTargetTable().trim().toUpperCase(Locale.ROOT));
                if (srcGone || tgtGone) {
                    out.add(new ImpactedRule(srcGone ? lfk.getSourceTable() : lfk.getTargetTable(),
                            "LOGICAL_FK", label(lfk.getName(), "Logical FK"), null, "ERROR",
                            "Logical FK references removed table.", "REMOVE_LOGICAL_FK"));
                }
            }
        }

        return out;
    }

    /**
     * Safely heals orphaned or schema-incompatible rules on a deep copy of {@code draft} against
     * {@code current}. Never mutates the caller's instance or persisted workspace.
     */
    public static HealResult autoHeal(SchemaModel current, ProjectConfig draft) {
        return SchemaDriftHealer.autoHeal(current, draft);
    }

    private static Set<String> aliases(TableId id) {
        Set<String> s = new LinkedHashSet<>();
        addTableAliases(s, id);
        return s;
    }

    private static void addTableAliases(Set<String> target, TableId id) {
        if (id == null) return;
        target.add(id.qualifiedName().toUpperCase(Locale.ROOT));
        target.add(id.sqlName().toUpperCase(Locale.ROOT));
        target.add(id.name().toUpperCase(Locale.ROOT));
    }

    private static List<ColumnChange> deduplicateColChanges(List<ColumnChange> list) {
        return new ArrayList<>(new LinkedHashSet<>(list));
    }

    private static List<ConstraintChange> deduplicateConChanges(List<ConstraintChange> list) {
        return new ArrayList<>(new LinkedHashSet<>(list));
    }

    private static boolean containsIgnoreCase(List<String> list, String target) {
        if (list == null || target == null) return false;
        for (String s : list) {
            if (target.equalsIgnoreCase(s)) return true;
        }
        return false;
    }

    private static boolean eq(String a, String upperTarget) {
        return a != null && a.trim().toUpperCase(Locale.ROOT).equals(upperTarget);
    }

    private static boolean mentionsColumn(String expr, String col) {
        if (expr == null || col == null) return false;
        String lo = expr.toLowerCase(Locale.ROOT);
        String c = col.toLowerCase(Locale.ROOT);
        return lo.contains("'" + c + "'") || lo.contains("\"" + c + "\"");
    }

    private static String label(String name, String fallback) {
        return SchemaDriftHealer.label(name, fallback);
    }
}
