package dev.sdg.core.schema;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.sdg.core.config.*;
import dev.sdg.core.schema.SchemaDiff.ChangeKind;
import dev.sdg.core.schema.SchemaDiff.ColumnChange;
import dev.sdg.core.schema.SchemaDiff.ConstraintChange;

import java.util.*;

/**
 * Maps a {@link SchemaDiff} onto configured {@link ProjectConfig} rules to highlight impacted or
 * orphaned rules, and provides non-destructive draft-only {@link #autoHeal(SchemaModel, ProjectConfig)}
 * remediation.
 */
public final class SchemaDriftAnalyzer {

    private static final ProjectConfigLoader CONFIG_LOADER = new ProjectConfigLoader();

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
        Objects.requireNonNull(current, "current schema must not be null");
        Objects.requireNonNull(draft, "draft config must not be null");

        ProjectConfig copy = CONFIG_LOADER.parseYaml(CONFIG_LOADER.toYaml(draft));
        List<String> actions = new ArrayList<>();

        Iterator<Map.Entry<String, TableConfig>> tableIt = copy.getTables().entrySet().iterator();
        while (tableIt.hasNext()) {
            Map.Entry<String, TableConfig> entry = tableIt.next();
            String tableKey = entry.getKey();
            TableConfig tc = entry.getValue();
            TableDef table = resolveTable(current, tableKey);
            if (table == null) {
                tableIt.remove();
                actions.add("Removed configuration for missing table " + tableKey);
                continue;
            }
            if (tc == null) continue;

            // 1. Column rules: remove missing columns, reset nullRate on NOT NULL, reset incompatible RANGE
            Iterator<Map.Entry<String, ColumnRuleConfig>> colIt = tc.getColumns().entrySet().iterator();
            while (colIt.hasNext()) {
                Map.Entry<String, ColumnRuleConfig> ce = colIt.next();
                String colKey = ce.getKey();
                ColumnRuleConfig rule = ce.getValue();
                Optional<ColumnDef> maybeCol = table.findColumn(colKey);
                if (maybeCol.isEmpty()) {
                    colIt.remove();
                    actions.add("Removed orphaned column rule " + tableKey + "." + colKey);
                    continue;
                }
                ColumnDef col = maybeCol.get();
                if (!col.nullable() && rule.getNullRate() != null && rule.getNullRate() > 0.0) {
                    rule.setNullRate(0.0);
                    actions.add("Reset nullRate to 0 on NOT NULL column " + tableKey + "." + colKey);
                }
                if (rule.getType() == GeneratorType.RANGE) {
                    boolean hasNumBounds = rule.getMin() != null || rule.getMax() != null;
                    boolean hasDateBounds = rule.getStartDate() != null || rule.getEndDate() != null;
                    if (hasNumBounds && !isNumeric(col.logicalType()) && !isTemporal(col.logicalType())) {
                        colIt.remove();
                        actions.add("Removed incompatible numeric RANGE rule on " + tableKey + "." + colKey
                                + " (now " + col.logicalType() + ")");
                    } else if (hasDateBounds && !hasNumBounds && !isTemporal(col.logicalType())
                            && col.logicalType() != LogicalType.STRING && col.logicalType() != LogicalType.INTEGER) {
                        colIt.remove();
                        actions.add("Removed incompatible date RANGE rule on " + tableKey + "." + colKey
                                + " (now " + col.logicalType() + ")");
                    }
                }
            }

            // 2. Linked columns
            if (!tc.getLinkedColumns().isEmpty()) {
                List<LinkedColumnsConfig> next = new ArrayList<>();
                for (LinkedColumnsConfig g : tc.getLinkedColumns()) {
                    List<String> kept = g.getColumns().stream()
                            .filter(c -> table.findColumn(c)
                                    .map(cd -> isNumeric(cd.logicalType()) || isTemporal(cd.logicalType()))
                                    .orElse(false))
                            .toList();
                    Set<String> keptUp = new HashSet<>();
                    for (String c : kept) keptUp.add(c.toUpperCase(Locale.ROOT));
                    List<LinkedColumnsConfig.CorrelationPair> keptPairs = g.getCorrelations().stream()
                            .filter(p -> (LinkedColumnsConfig.isParentRef(p.getColumnA()) || keptUp.contains(p.getColumnA().toUpperCase(Locale.ROOT)))
                                    && (LinkedColumnsConfig.isParentRef(p.getColumnB()) || keptUp.contains(p.getColumnB().toUpperCase(Locale.ROOT))))
                            .toList();
                    Set<String> parentRefs = new LinkedHashSet<>();
                    for (String p : g.getParentColumns()) {
                        if (p != null && !p.isBlank()) parentRefs.add(p.trim().toLowerCase(Locale.ROOT));
                    }
                    for (LinkedColumnsConfig.CorrelationPair p : keptPairs) {
                        if (LinkedColumnsConfig.isParentRef(p.getColumnA())) parentRefs.add(p.getColumnA().trim().toLowerCase(Locale.ROOT));
                        if (LinkedColumnsConfig.isParentRef(p.getColumnB())) parentRefs.add(p.getColumnB().trim().toLowerCase(Locale.ROOT));
                    }
                    int totalVars = kept.size() + parentRefs.size();
                    if (kept.size() >= 1 && totalVars >= 2) {
                        if (kept.size() != g.getColumns().size() || keptPairs.size() != g.getCorrelations().size()) {
                            g.setColumns(kept);
                            g.setCorrelations(keptPairs);
                            actions.add("Pruned missing/non-numeric columns from linked group '" + label(g.getName(), "group") + "' on " + tableKey);
                        }
                        next.add(g);
                    } else {
                        actions.add("Removed invalid linked-columns group '" + label(g.getName(), "group") + "' on " + tableKey);
                    }
                }
                tc.setLinkedColumns(next);
            }

            // 3. Null groups
            if (!tc.getNullGroups().isEmpty()) {
                List<NullGroupConfig> next = new ArrayList<>();
                for (NullGroupConfig g : tc.getNullGroups()) {
                    List<String> kept = g.getColumns().stream()
                            .filter(c -> table.findColumn(c).map(ColumnDef::nullable).orElse(false))
                            .toList();
                    if (kept.size() >= 2) {
                        if (kept.size() != g.getColumns().size()) {
                            g.setColumns(kept);
                            actions.add("Pruned missing/NOT NULL columns from blank-together group '" + label(g.getName(), "group") + "' on " + tableKey);
                        }
                        next.add(g);
                    } else {
                        actions.add("Removed blank-together group '" + label(g.getName(), "group") + "' on " + tableKey + " (< 2 nullable columns left)");
                    }
                }
                tc.setNullGroups(next);
            }

            // 4. Time-series drifts
            if (!tc.getTimeSeriesDrifts().isEmpty()) {
                List<TimeSeriesDriftConfig> next = new ArrayList<>();
                for (TimeSeriesDriftConfig ts : tc.getTimeSeriesDrifts()) {
                    boolean colOk = ts.getColumn() != null && table.findColumn(ts.getColumn()).map(cd -> isNumeric(cd.logicalType())).orElse(false);
                    boolean partOk = ts.getPartitionBy() == null || ts.getPartitionBy().isBlank()
                            || ts.getPartitionBy().toLowerCase(Locale.ROOT).startsWith("parent.")
                            || table.findColumn(ts.getPartitionBy()).isPresent();
                    if (colOk && partOk) {
                        next.add(ts);
                    } else {
                        actions.add("Removed invalid time-series drift '" + label(ts.getName(), ts.getColumn()) + "' on " + tableKey);
                    }
                }
                tc.setTimeSeriesDrifts(next);
            }

            // 5. Categorical dependencies
            if (!tc.getCategoricalDependencies().isEmpty()) {
                List<CategoricalDependencyConfig> next = new ArrayList<>();
                for (CategoricalDependencyConfig cd : tc.getCategoricalDependencies()) {
                    boolean tgtOk = cd.getTargetColumn() != null && table.findColumn(cd.getTargetColumn()).isPresent();
                    boolean givenOk = !cd.getGivenColumns().isEmpty() && cd.getGivenColumns().stream()
                            .allMatch(g -> LinkedColumnsConfig.isParentRef(g) || table.findColumn(g).isPresent());
                    if (tgtOk && givenOk) {
                        next.add(cd);
                    } else {
                        actions.add("Removed invalid category dependency '" + label(cd.getName(), cd.getTargetColumn()) + "' on " + tableKey);
                    }
                }
                tc.setCategoricalDependencies(next);
            }

            // 6. Exclusive (XOR) groups
            if (!tc.getExclusiveGroups().isEmpty()) {
                List<ExclusiveGroupConfig> next = new ArrayList<>();
                for (ExclusiveGroupConfig g : tc.getExclusiveGroups()) {
                    List<String> kept = g.getColumns().stream()
                            .filter(c -> table.findColumn(c).map(ColumnDef::nullable).orElse(false))
                            .toList();
                    if (kept.size() >= 2) {
                        if (kept.size() != g.getColumns().size()) {
                            g.setColumns(kept);
                            g.setWeights(new ArrayList<>());
                            actions.add("Pruned missing/NOT NULL columns from Either/Or group '" + label(g.getName(), "group") + "' on " + tableKey);
                        }
                        next.add(g);
                    } else {
                        actions.add("Removed Either/Or group '" + label(g.getName(), "group") + "' on " + tableKey + " (< 2 nullable columns left)");
                    }
                }
                tc.setExclusiveGroups(next);
            }

            // 7. Logical unique keys
            if (!tc.getLogicalUniqueKeys().isEmpty()) {
                List<LogicalUniqueKeyConfig> next = new ArrayList<>();
                for (LogicalUniqueKeyConfig u : tc.getLogicalUniqueKeys()) {
                    List<String> kept = u.getColumns().stream()
                            .filter(c -> table.findColumn(c).isPresent())
                            .toList();
                    if (!kept.isEmpty()) {
                        if (kept.size() != u.getColumns().size()) {
                            u.setColumns(kept);
                            actions.add("Pruned missing columns from logical unique key '" + label(u.getName(), "key") + "' on " + tableKey);
                        }
                        next.add(u);
                    } else {
                        actions.add("Removed empty logical unique key '" + label(u.getName(), "key") + "' on " + tableKey);
                    }
                }
                tc.setLogicalUniqueKeys(next);
            }

            // 8. Sibling splits with removed target column
            if (!tc.getSiblingSplits().isEmpty()) {
                List<SiblingSplitConfig> next = new ArrayList<>();
                for (SiblingSplitConfig s : tc.getSiblingSplits()) {
                    boolean colOk = s.getColumn() != null && table.findColumn(s.getColumn()).isPresent();
                    if (colOk) next.add(s);
                    else actions.add("Removed orphaned sibling split '" + label(s.getName(), s.getColumn()) + "' on " + tableKey);
                }
                tc.setSiblingSplits(next);
            }
        }

        // Prune masking entries for removed tables/columns
        if (copy.getMasking() != null && copy.getMasking().getTables() != null) {
            Iterator<Map.Entry<String, Map<String, dev.sdg.core.generator.DataMasker.MaskStrategy>>> mt =
                    copy.getMasking().getTables().entrySet().iterator();
            while (mt.hasNext()) {
                Map.Entry<String, Map<String, dev.sdg.core.generator.DataMasker.MaskStrategy>> e = mt.next();
                TableDef t = resolveTable(current, e.getKey());
                if (t == null) {
                    mt.remove();
                    actions.add("Removed masking policy for missing table " + e.getKey());
                } else {
                    e.getValue().keySet().removeIf(c -> t.findColumn(c).isEmpty());
                }
            }
        }

        // Prune logical foreign keys referencing missing tables or columns
        if (copy.getLogicalForeignKeys() != null && !copy.getLogicalForeignKeys().isEmpty()) {
            List<ProjectConfig.LogicalForeignKeyConfig> keptLfks = new ArrayList<>();
            for (ProjectConfig.LogicalForeignKeyConfig lfk : copy.getLogicalForeignKeys()) {
                TableDef src = resolveTable(current, lfk.getSourceTable());
                TableDef tgt = resolveTable(current, lfk.getTargetTable());
                boolean ok = src != null && tgt != null
                        && lfk.getSourceColumns().stream().allMatch(c -> src.findColumn(c).isPresent())
                        && lfk.getTargetColumns().stream().allMatch(c -> tgt.findColumn(c).isPresent());
                if (ok) keptLfks.add(lfk);
                else actions.add("Removed logical FK '" + label(lfk.getName(), lfk.getSourceTable()) + "' referencing missing table/column");
            }
            copy.setLogicalForeignKeys(keptLfks);
        }

        // Prune project-level invariants targeting missing tables
        if (!copy.getInvariants().isEmpty()) {
            List<BusinessInvariantConfig> keptInv = new ArrayList<>();
            for (BusinessInvariantConfig inv : copy.getInvariants()) {
                boolean tOk = inv.getTable() == null || resolveTable(current, inv.getTable()) != null;
                boolean cOk = inv.getChildTable() == null || resolveTable(current, inv.getChildTable()) != null;
                if (tOk && cOk) keptInv.add(inv);
                else actions.add("Removed invariant '" + label(inv.getName(), inv.getType().name()) + "' referencing missing table");
            }
            copy.setInvariants(keptInv);
        }

        List<ValidationIssue> remaining = CONFIG_LOADER.validateDetailed(current, copy);
        return new HealResult(copy, actions, remaining);
    }

    private static TableDef resolveTable(SchemaModel schema, String key) {
        if (schema == null || key == null) return null;
        return schema.findTable(key).orElseGet(() -> schema.allTables().stream()
                .filter(t -> t.id().qualifiedName().equalsIgnoreCase(key)
                        || t.id().sqlName().equalsIgnoreCase(key)
                        || t.id().name().equalsIgnoreCase(key))
                .findFirst().orElse(null));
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
        return (name != null && !name.isBlank()) ? name : (fallback != null ? fallback : "rule");
    }

    private static boolean isNumeric(LogicalType lt) {
        return lt == LogicalType.INTEGER || lt == LogicalType.BIGINT
                || lt == LogicalType.DECIMAL || lt == LogicalType.DOUBLE;
    }

    private static boolean isTemporal(LogicalType lt) {
        return lt == LogicalType.DATE || lt == LogicalType.TIMESTAMP;
    }
}
