package dev.sdg.core.config;

import dev.sdg.core.generator.DynamicDateParser;
import dev.sdg.core.schema.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * Static rule-conflict and statistical-validity analyzer producing structured
 * {@link ValidationIssue} diagnostics with {@link ValidationIssue.Severity#ERROR} vs.
 * {@link ValidationIssue.Severity#WARNING} severities, precedence explanations, and
 * explicit 1-click {@link ValidationIssue.QuickFix} actions.
 * <p>
 * Enforces one explicit precedence ladder across the entire platform:
 * Schema Constraints &gt; Hard Business Rules &amp; Lifecycles &gt; Deterministic Formulas
 * &gt; Statistical Layer (Copulas &amp; Curves) &gt; Auto-Inferred Defaults.
 */
public final class RuleConflictAnalyzer {

    private RuleConflictAnalyzer() {}

    public static List<ValidationIssue> analyze(SchemaModel schema, ProjectConfig config) {
        List<ValidationIssue> issues = new ArrayList<>();
        LocalDate refDate = LocalDate.now();
        if (config.getReferenceDate() != null && !config.getReferenceDate().isBlank()
                && DynamicDateParser.isValid(config.getReferenceDate())) {
            try {
                refDate = DynamicDateParser.parseDate(config.getReferenceDate(), refDate);
            } catch (Exception ignored) {}
        }

        // Map of all effective FKs (physical + logical) per canonical table key
        Map<String, List<ForeignKeyDef>> fksByTable = collectEffectiveFks(schema, config);

        for (Map.Entry<String, TableConfig> entry : config.getTables().entrySet()) {
            Optional<TableDef> maybeTable = schema.findTable(entry.getKey());
            if (maybeTable.isEmpty()) continue; // already reported by ProjectConfigLoader
            TableDef table = maybeTable.get();
            TableConfig tc = entry.getValue();
            if (tc == null) continue;
            if (tc.getMode() == TableMode.SKIP) continue;

            String tableKey = entry.getKey();
            String tableLabel = table.id().qualifiedName();
            int targetRows = tc.getRows() != null ? tc.getRows() : config.getDefaultRows();

            // Determine columns owned by higher-precedence hard rules on this table
            Map<String, String> hardRuleOwners = collectHardRuleOwners(table, tc);

            // 1. Conflicting row-count / lifecycle drivers
            if (tc.getLifecycleChain() != null && !tc.getLifecycleChain().getSteps().isEmpty()
                    && tc.getStateMachine() != null && !tc.getStateMachine().getStates().isEmpty()) {
                issues.add(ValidationIssue.error(
                        "CONFLICT_LIFECYCLE_AND_STATE_MACHINE", tableLabel, null, "LIFECYCLE",
                        "Both Ordered Lifecycle and Branching State Machine are configured on " + tableLabel
                                + ". Only one can drive child row generation; remove or disable one of them."
                ));
            }
            if ((tc.getLifecycleChain() != null && !tc.getLifecycleChain().getSteps().isEmpty()
                    || tc.getStateMachine() != null && !tc.getStateMachine().getStates().isEmpty())
                    && !tc.getParentCardinalityRules().isEmpty()) {
                issues.add(ValidationIssue.warning(
                        "PRECEDENCE_LIFECYCLE_OVERRIDES_CARDINALITY", tableLabel, null, "LIFECYCLE",
                        "Both a lifecycle/state-machine rule and Conditional Child Counts are configured on " + tableLabel + ".",
                        "The lifecycle/state-machine rule drives row counts per parent and takes precedence over Conditional Child Counts.",
                        null
                ));
            }

            // 2. Duplicate parentCardinalityRules conditions
            Set<String> seenCardWhens = new HashSet<>();
            for (int i = 0; i < tc.getParentCardinalityRules().size(); i++) {
                ParentCardinalityRuleConfig r = tc.getParentCardinalityRules().get(i);
                String norm = r.getWhen() == null ? "" : r.getWhen().trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
                if (!seenCardWhens.add(norm)) {
                    issues.add(ValidationIssue.warning(
                            "DUPLICATE_CARDINALITY_CONDITION", tableLabel, null, "CARDINALITY",
                            "Duplicate Conditional Child Count condition at rule #" + (i + 1) + " on " + tableLabel
                                    + (norm.isEmpty() ? " (blank/always condition)" : " ('" + r.getWhen().trim() + "')"),
                            "The first matching rule always wins; subsequent identical rules are unreachable.",
                            new ValidationIssue.QuickFix(
                                    "REMOVE_DUPLICATE_CARDINALITY_RULE",
                                    "Remove duplicate rule",
                                    "Removes the unreachable duplicate Conditional Child Count rule #" + (i + 1) + ".",
                                    Map.of("tableKey", tableKey, "index", i)
                            )
                    ));
                }
            }

            // 3. Sibling split arithmetic feasibility
            int maxSiblings = estimateMaxSiblings(tc);
            for (int i = 0; i < tc.getSiblingSplits().size(); i++) {
                SiblingSplitConfig split = tc.getSiblingSplits().get(i);
                if ("PARTITION".equalsIgnoreCase(split.getMode())
                        && split.getTargetTotal() != null
                        && split.getMinShare() != null && split.getMinShare().signum() > 0
                        && maxSiblings > 0) {
                    BigDecimal minNeeded = split.getMinShare().multiply(BigDecimal.valueOf(maxSiblings));
                    if (minNeeded.compareTo(split.getTargetTotal().abs()) > 0) {
                        issues.add(ValidationIssue.error(
                                "IMPOSSIBLE_SIBLING_SPLIT", tableLabel, split.getColumn(), "SIBLING_SPLIT",
                                "Exact Total Split on " + tableLabel + "." + split.getColumn()
                                        + " requires minShare " + split.getMinShare() + " × up to " + maxSiblings
                                        + " siblings = " + minNeeded + ", exceeding targetTotal " + split.getTargetTotal()
                                        + ". Lower minShare or reduce max rows per parent."
                        ));
                    }
                }
            }

            // 4. Per-column statistical, temporal, constraint & precedence checks
            for (Map.Entry<String, ColumnRuleConfig> colEntry : tc.getColumns().entrySet()) {
                Optional<ColumnDef> maybeCol = table.findColumn(colEntry.getKey());
                if (maybeCol.isEmpty()) continue;
                ColumnDef col = maybeCol.get();
                String colKey = colEntry.getKey();
                ColumnRuleConfig rawRule = colEntry.getValue();
                if (rawRule == null) continue;
                ColumnRuleConfig rule = config.resolveColumnRule(table.id(), col.name()).orElse(rawRule);
                ColumnRuleConflictValidator.analyzeColumnRule(
                        tableKey, tableLabel, table, colKey, col, rule, targetRows, refDate, hardRuleOwners, issues);
            }

            // 5. Linked Columns (Conditional Gaussian / Student-t Copula) checks
            List<ForeignKeyDef> tableFks = fksByTable.getOrDefault(table.id().canonicalKey(), List.of());
            StatisticalConflictValidator.analyzeLinkedColumns(
                    tableKey, tableLabel, schema, config, table, tc, tableFks, hardRuleOwners, issues);

            // 6. Count cardinality distribution & lifecycle/state-machine day-gap curves
            StatisticalConflictValidator.analyzeCardinalityAndDayGaps(tableLabel, tc, issues);

            // 7. Correlated nullability ("Blank Together"), time-series drift & categorical CPTs
            BusinessRuleConflictValidator.analyzeNullGroups(tableLabel, table, tc, issues);
            BusinessRuleConflictValidator.analyzeTimeSeriesDrifts(
                    tableLabel, schema, config, table, tc, tableFks, hardRuleOwners, issues);
            BusinessRuleConflictValidator.analyzeCategoricalDependencies(
                    tableLabel, schema, config, table, tc, tableFks, issues);
        }

        return issues;
    }

    private static Map<String, String> collectHardRuleOwners(TableDef table, TableConfig tc) {
        Map<String, String> owners = new HashMap<>();
        for (SiblingSplitConfig s : tc.getSiblingSplits()) {
            String lbl = (s.getName() != null && !s.getName().isBlank()) ? "Exact Total Split '" + s.getName() + "'" : "Exact Total Split";
            if (s.getColumn() != null) owners.putIfAbsent(s.getColumn().toUpperCase(Locale.ROOT), lbl);
            if (s.getDebitCreditColumn() != null && !s.getDebitCreditColumn().isBlank()) {
                owners.putIfAbsent(s.getDebitCreditColumn().toUpperCase(Locale.ROOT), lbl);
            }
            if (s.getForeignAmountColumn() != null && !s.getForeignAmountColumn().isBlank()) {
                owners.putIfAbsent(s.getForeignAmountColumn().toUpperCase(Locale.ROOT), lbl);
            }
            if (s.getFxRateColumn() != null && !s.getFxRateColumn().isBlank()) {
                owners.putIfAbsent(s.getFxRateColumn().toUpperCase(Locale.ROOT), lbl);
            }
            if (s.getCurrencyColumn() != null && !s.getCurrencyColumn().isBlank()) {
                owners.putIfAbsent(s.getCurrencyColumn().toUpperCase(Locale.ROOT), lbl);
            }
        }
        for (LedgerAccumulatorConfig la : tc.getStateAccumulators()) {
            if (la == null) continue;
            String lbl = (la.getName() != null && !la.getName().isBlank())
                    ? "Running Balance '" + la.getName() + "'" : "Running Balance";
            if (la.getDeltaColumn() != null && !la.getDeltaColumn().isBlank()) {
                owners.putIfAbsent(la.getDeltaColumn().toUpperCase(Locale.ROOT), lbl);
            }
            if (la.getBalanceBeforeColumn() != null && !la.getBalanceBeforeColumn().isBlank()) {
                owners.putIfAbsent(la.getBalanceBeforeColumn().toUpperCase(Locale.ROOT), lbl);
            }
            if (la.getBalanceAfterColumn() != null && !la.getBalanceAfterColumn().isBlank()) {
                owners.putIfAbsent(la.getBalanceAfterColumn().toUpperCase(Locale.ROOT), lbl);
            }
        }
        for (TableConfig.RollupRuleConfig r : tc.getRollups()) {
            if (r.getTargetColumn() != null) {
                owners.putIfAbsent(r.getTargetColumn().toUpperCase(Locale.ROOT), "Parent Rollup (" + r.getFunction() + ")");
            }
        }
        if (tc.getLifecycleChain() != null) {
            LifecycleChainConfig lc = tc.getLifecycleChain();
            if (lc.getSequenceColumn() != null) owners.putIfAbsent(lc.getSequenceColumn().toUpperCase(Locale.ROOT), "Ordered Lifecycle");
            if (lc.getDateColumn() != null) owners.putIfAbsent(lc.getDateColumn().toUpperCase(Locale.ROOT), "Ordered Lifecycle");
        }
        if (tc.getStateMachine() != null) {
            StateMachineConfig sm = tc.getStateMachine();
            if (sm.getStateColumn() != null) owners.putIfAbsent(sm.getStateColumn().toUpperCase(Locale.ROOT), "State Machine");
            if (sm.getSequenceColumn() != null) owners.putIfAbsent(sm.getSequenceColumn().toUpperCase(Locale.ROOT), "State Machine");
            if (sm.getDateColumn() != null) owners.putIfAbsent(sm.getDateColumn().toUpperCase(Locale.ROOT), "State Machine");
        }
        for (NonOverlappingRangeConfig nr : tc.getNonOverlappingRanges()) {
            if (nr.getStartColumn() != null) owners.putIfAbsent(nr.getStartColumn().toUpperCase(Locale.ROOT), "Non-Overlapping Date Range");
            if (nr.getEndColumn() != null) owners.putIfAbsent(nr.getEndColumn().toUpperCase(Locale.ROOT), "Non-Overlapping Date Range");
        }
        if (tc.getScd2() != null) {
            if (tc.getScd2().getEffectiveDateColumn() != null) owners.putIfAbsent(tc.getScd2().getEffectiveDateColumn().toUpperCase(Locale.ROOT), "SCD Type 2");
            if (tc.getScd2().getExpirationDateColumn() != null) owners.putIfAbsent(tc.getScd2().getExpirationDateColumn().toUpperCase(Locale.ROOT), "SCD Type 2");
        }
        for (TimeSeriesDriftConfig ts : tc.getTimeSeriesDrifts()) {
            if (ts != null && ts.getColumn() != null && !ts.getColumn().isBlank()) {
                String lbl = (ts.getName() != null && !ts.getName().isBlank()) ? "Time-Series Drift '" + ts.getName() + "'" : "Time-Series Drift";
                owners.putIfAbsent(ts.getColumn().toUpperCase(Locale.ROOT), lbl);
            }
        }
        for (CategoricalDependencyConfig cd : tc.getCategoricalDependencies()) {
            if (cd != null && cd.getTargetColumn() != null && !cd.getTargetColumn().isBlank()) {
                String lbl = (cd.getName() != null && !cd.getName().isBlank()) ? "Conditional Category '" + cd.getName() + "'" : "Conditional Category";
                owners.putIfAbsent(cd.getTargetColumn().toUpperCase(Locale.ROOT), lbl);
            }
        }
        return owners;
    }

    private static int estimateMaxSiblings(TableConfig tc) {
        int max = 0;
        if (tc.getMaxPerParent() != null) max = Math.max(max, tc.getMaxPerParent());
        for (ParentCardinalityRuleConfig r : tc.getParentCardinalityRules()) {
            max = Math.max(max, r.getMaxPerParent());
        }
        if (tc.getLifecycleChain() != null) {
            int sum = 0;
            for (LifecycleChainConfig.LifecycleStepConfig st : tc.getLifecycleChain().getSteps()) {
                sum += Math.max(0, st.getMaxCount());
            }
            max = Math.max(max, sum);
        }
        return max;
    }

    private static Map<String, List<ForeignKeyDef>> collectEffectiveFks(SchemaModel schema, ProjectConfig config) {
        Map<String, List<ForeignKeyDef>> map = new HashMap<>();
        for (TableDef t : schema.allTables()) {
            map.put(t.id().canonicalKey(), new ArrayList<>(t.foreignKeys()));
        }
        for (ProjectConfig.LogicalForeignKeyConfig lfk : config.getLogicalForeignKeys()) {
            if (lfk.getSourceTable() == null || lfk.getTargetTable() == null) continue;
            if (lfk.getSourceColumns() == null || lfk.getTargetColumns() == null
                    || lfk.getSourceColumns().isEmpty()
                    || lfk.getSourceColumns().size() != lfk.getTargetColumns().size()) {
                continue;
            }
            Optional<TableDef> src = schema.findTable(lfk.getSourceTable());
            Optional<TableDef> tgt = schema.findTable(lfk.getTargetTable());
            if (src.isPresent() && tgt.isPresent()) {
                map.computeIfAbsent(src.get().id().canonicalKey(), _ -> new ArrayList<>())
                        .add(new ForeignKeyDef(
                                lfk.getName() != null ? lfk.getName() : "LFK_" + src.get().id().name(),
                                src.get().id(), lfk.getSourceColumns(), tgt.get().id(), lfk.getTargetColumns(), true
                        ));
            }
        }
        return map;
    }

    static ForeignKeyDef resolveDrivingFk(TableDef table, TableConfig tc, List<ForeignKeyDef> fks) {
        if (fks.isEmpty()) return null;
        String wanted = tc.getParentTable();
        if (wanted != null && !wanted.isBlank()) {
            TableId id = TableId.parse(wanted, table.id().dataSource(), table.id().schema());
            for (ForeignKeyDef fk : fks) {
                if (fk.targetTable().equals(id) || fk.targetTable().name().equalsIgnoreCase(wanted)
                        || fk.targetTable().sqlName().equalsIgnoreCase(wanted)) {
                    return fk;
                }
            }
        }
        return fks.getFirst();
    }

    static Optional<ColumnDef> resolveParentColumn(
            SchemaModel schema, ProjectConfig config, TableDef table, List<ForeignKeyDef> fks,
            ForeignKeyDef drivingFk, String ref
    ) {
        if (ref == null || ref.isBlank()) return Optional.empty();
        String trimmed = ref.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        Map<String, List<ForeignKeyDef>> fksByTable = collectEffectiveFks(schema, config);

        List<String> segments = new ArrayList<>();
        TableId curTarget = null;
        if (lower.startsWith("parent.") && drivingFk != null) {
            curTarget = drivingFk.targetTable();
            for (String s : trimmed.substring("parent.".length()).split("\\.")) segments.add(s);
        } else if (lower.startsWith("fk.")) {
            String[] parts = trimmed.substring("fk.".length()).split("\\.");
            if (parts.length < 2) return Optional.empty();
            ForeignKeyDef first = findFkByKey(fks, parts[0]);
            if (first == null) return Optional.empty();
            curTarget = first.targetTable();
            for (int i = 1; i < parts.length; i++) segments.add(parts[i]);
        } else {
            return Optional.empty();
        }
        if (curTarget == null || segments.isEmpty()) return Optional.empty();

        Set<TableId> visited = new HashSet<>();
        visited.add(table.id());
        for (int i = 0; i < segments.size() - 1; i++) {
            if (!visited.add(curTarget)) return Optional.empty();
            TableConfig ptc = config.findTableConfig(curTarget).orElse(null);
            if (ptc != null && ptc.getMode() == TableMode.SKIP) return Optional.empty();
            List<ForeignKeyDef> nextFks = fksByTable.getOrDefault(curTarget.canonicalKey(), List.of());
            ForeignKeyDef hop = findFkByKey(nextFks, segments.get(i));
            if (hop == null) return Optional.empty();
            curTarget = hop.targetTable();
        }
        if (curTarget.equals(table.id())) return Optional.empty();
        TableConfig parentTc = config.findTableConfig(curTarget).orElse(null);
        if (parentTc != null && parentTc.getMode() == TableMode.SKIP) return Optional.empty();
        Optional<TableDef> parentDef = schema.findTable(curTarget.qualifiedName());
        if (parentDef.isEmpty()) parentDef = schema.findTable(curTarget.sqlName());
        String wantedCol = segments.getLast();
        if (wantedCol == null || wantedCol.isBlank()) return Optional.empty();
        return parentDef.flatMap(t -> t.findColumn(wantedCol));
    }

    private static ForeignKeyDef findFkByKey(List<ForeignKeyDef> fks, String fkKey) {
        for (ForeignKeyDef fk : fks) {
            boolean matchesSrc = fk.sourceColumns().stream().anyMatch(c -> c.equalsIgnoreCase(fkKey));
            if (matchesSrc || fk.targetTable().name().equalsIgnoreCase(fkKey)
                    || fk.targetTable().sqlName().equalsIgnoreCase(fkKey)
                    || fk.targetTable().qualifiedName().equalsIgnoreCase(fkKey)) {
                return fk;
            }
        }
        return null;
    }
}
