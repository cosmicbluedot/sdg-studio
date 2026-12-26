package dev.sdg.core.config;

import dev.sdg.core.generator.DynamicDateParser;
import dev.sdg.core.generator.SpelExpressionEvaluator;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Validates table-level relational and behavioral business rules configured on a {@link TableConfig}
 * (parent cardinality, lifecycle chains, sibling splits, exclusive groups, logical unique keys,
 * row invariants, self-referencing hierarchies, scoped foreign keys, state machines,
 * non-overlapping date/timestamp ranges, running-balance accumulators, and DAG edge rules).
 */
final class TableBusinessRuleValidator {

    private TableBusinessRuleValidator() {}

    static void validate(
            SchemaModel schema,
            TableDef table,
            TableConfig tc,
            List<String> issues
    ) {
        validate(schema, new ProjectConfig(), table, tc, issues);
    }

    static void validate(
            SchemaModel schema,
            ProjectConfig config,
            TableDef table,
            TableConfig tc,
            List<String> issues
    ) {
        // 1. Parent-conditioned child cardinality rules
        for (int i = 0; i < tc.getParentCardinalityRules().size(); i++) {
            ParentCardinalityRuleConfig r = tc.getParentCardinalityRules().get(i);
            String label = r.getName() != null && !r.getName().isBlank() ? r.getName() : "rule #" + (i + 1);
            if (r.getMinPerParent() < 0) {
                issues.add("parentCardinalityRules '" + label + "' on " + table.id() + ": minPerParent must be >= 0");
            }
            if (r.getMaxPerParent() < r.getMinPerParent()) {
                issues.add("parentCardinalityRules '" + label + "' on " + table.id()
                        + ": maxPerParent (" + r.getMaxPerParent() + ") < minPerParent (" + r.getMinPerParent() + ")");
            }
            if (r.getWhen() != null && !r.getWhen().isBlank()) {
                ProjectConfigRuleValidator.validateSpel(
                        r.getWhen(), "parentCardinalityRules '" + label + "' on " + table.id(), issues);
            }
            for (String ovCol : r.getColumnOverrides().keySet()) {
                if (table.findColumn(ovCol).isEmpty()) {
                    issues.add("parentCardinalityRules '" + label + "' override column not found: " + table.id() + "." + ovCol);
                }
            }
        }

        // 2. Ordered lifecycle / event chains & per-parent slots
        LifecycleChainConfig lc = tc.getLifecycleChain();
        if (lc != null) {
            if (lc.getParentTable() != null && !lc.getParentTable().isBlank()
                    && schema.findTable(lc.getParentTable()).isEmpty()) {
                issues.add("lifecycleChain parentTable not found: " + lc.getParentTable() + " (on " + table.id() + ")");
            }
            if (lc.getSequenceColumn() != null && !lc.getSequenceColumn().isBlank()
                    && table.findColumn(lc.getSequenceColumn()).isEmpty()) {
                issues.add("lifecycleChain sequenceColumn not found: " + table.id() + "." + lc.getSequenceColumn());
            }
            if (lc.getDateColumn() != null && !lc.getDateColumn().isBlank()
                    && table.findColumn(lc.getDateColumn()).isEmpty()) {
                issues.add("lifecycleChain dateColumn not found: " + table.id() + "." + lc.getDateColumn());
            }
            if (lc.getAnchorDateExpression() != null && !lc.getAnchorDateExpression().isBlank()) {
                if (SpelExpressionEvaluator.looksLikeSpel(lc.getAnchorDateExpression())) {
                    ProjectConfigRuleValidator.validateSpel(
                            lc.getAnchorDateExpression(), "lifecycleChain anchorDateExpression on " + table.id(), issues);
                } else if (!DynamicDateParser.isValid(lc.getAnchorDateExpression())) {
                    issues.add("Invalid lifecycleChain anchorDateExpression '" + lc.getAnchorDateExpression() + "' on " + table.id());
                }
            }
            if (lc.getSteps().isEmpty()) {
                issues.add("lifecycleChain on " + table.id() + " must define at least one step");
            }
            for (int i = 0; i < lc.getSteps().size(); i++) {
                LifecycleChainConfig.LifecycleStepConfig step = lc.getSteps().get(i);
                String label = step.getName() != null && !step.getName().isBlank() ? step.getName() : "step #" + (i + 1);
                if (step.getMinCount() < 0 || step.getMaxCount() < step.getMinCount()) {
                    issues.add("lifecycleChain step '" + label + "' on " + table.id()
                            + ": invalid count bounds [" + step.getMinCount() + ", " + step.getMaxCount() + "]");
                }
                if (step.getProbability() != null && (step.getProbability() < 0.0 || step.getProbability() > 1.0)) {
                    issues.add("lifecycleChain step '" + label + "' on " + table.id() + ": probability must be in [0.0, 1.0]");
                }
                if (step.getDayGapMax() < step.getDayGapMin()) {
                    issues.add("lifecycleChain step '" + label + "' on " + table.id()
                            + ": dayGapMax (" + step.getDayGapMax() + ") < dayGapMin (" + step.getDayGapMin() + ")");
                }
                if (step.getWhen() != null && !step.getWhen().isBlank()) {
                    ProjectConfigRuleValidator.validateSpel(
                            step.getWhen(), "lifecycleChain step '" + label + "' when on " + table.id(), issues);
                }
                for (String ovCol : step.getColumnOverrides().keySet()) {
                    if (table.findColumn(ovCol).isEmpty()) {
                        issues.add("lifecycleChain step '" + label + "' override column not found: " + table.id() + "." + ovCol);
                    }
                }
            }
        }

        // 3. Sibling splits (exact allocation sums & double-entry balanced pairs)
        for (int i = 0; i < tc.getSiblingSplits().size(); i++) {
            SiblingSplitConfig split = tc.getSiblingSplits().get(i);
            String label = split.getName() != null && !split.getName().isBlank() ? split.getName() : "split #" + (i + 1);
            if (split.getColumn() == null || table.findColumn(split.getColumn()).isEmpty()) {
                issues.add("siblingSplits '" + label + "' column not found: " + table.id() + "." + split.getColumn());
            }
            String mode = split.getMode().trim().toUpperCase(Locale.ROOT);
            if (!Set.of("PARTITION", "BALANCED_PAIRS", "FX_BALANCED_PAIRS").contains(mode)) {
                issues.add("siblingSplits '" + label + "' unsupported mode '" + split.getMode()
                        + "' (use PARTITION, BALANCED_PAIRS, or FX_BALANCED_PAIRS)");
            }
            if (split.getWhen() != null && !split.getWhen().isBlank()) {
                ProjectConfigRuleValidator.validateSpel(
                        split.getWhen(), "siblingSplits '" + label + "' when on " + table.id(), issues);
            }
            if ("PARTITION".equals(mode) && split.getTargetTotal() == null
                    && (split.getTargetTotalExpression() == null || split.getTargetTotalExpression().isBlank())) {
                issues.add("siblingSplits '" + label + "' on " + table.id()
                        + " requires targetTotal or targetTotalExpression");
            }
            if (split.getTargetTotalExpression() != null && !split.getTargetTotalExpression().isBlank()) {
                ProjectConfigRuleValidator.validateSpel(
                        split.getTargetTotalExpression(), "siblingSplits '" + label + "' targetTotalExpression on " + table.id(), issues);
            }
            if (split.getDebitCreditColumn() != null && !split.getDebitCreditColumn().isBlank()
                    && table.findColumn(split.getDebitCreditColumn()).isEmpty()) {
                issues.add("siblingSplits '" + label + "' debitCreditColumn not found: " + table.id() + "." + split.getDebitCreditColumn());
            }
            if (split.getForeignAmountColumn() != null && !split.getForeignAmountColumn().isBlank()
                    && table.findColumn(split.getForeignAmountColumn()).isEmpty()) {
                issues.add("siblingSplits '" + label + "' foreignAmountColumn not found: " + table.id() + "." + split.getForeignAmountColumn());
            }
            if (split.getFxRateColumn() != null && !split.getFxRateColumn().isBlank()
                    && table.findColumn(split.getFxRateColumn()).isEmpty()) {
                issues.add("siblingSplits '" + label + "' fxRateColumn not found: " + table.id() + "." + split.getFxRateColumn());
            }
            if (split.getCurrencyColumn() != null && !split.getCurrencyColumn().isBlank()
                    && table.findColumn(split.getCurrencyColumn()).isEmpty()) {
                issues.add("siblingSplits '" + label + "' currencyColumn not found: " + table.id() + "." + split.getCurrencyColumn());
            }
        }

        // 4. Exclusive groups (XOR / exclusive-arc FKs)
        for (int i = 0; i < tc.getExclusiveGroups().size(); i++) {
            ExclusiveGroupConfig eg = tc.getExclusiveGroups().get(i);
            String label = eg.getName() != null && !eg.getName().isBlank() ? eg.getName() : "exclusiveGroup #" + (i + 1);
            if (eg.getColumns().size() < 2) {
                issues.add("exclusiveGroups '" + label + "' on " + table.id() + " must list at least 2 columns");
            }
            for (String colName : eg.getColumns()) {
                Optional<ColumnDef> col = table.findColumn(colName);
                if (col.isEmpty()) {
                    issues.add("exclusiveGroups '" + label + "' column not found: " + table.id() + "." + colName);
                } else if (!col.get().nullable()) {
                    issues.add("exclusiveGroups '" + label + "' column " + table.id() + "." + colName
                            + " must be nullable so unselected branches can be NULL");
                }
            }
            if (!eg.getWeights().isEmpty() && eg.getWeights().size() != eg.getColumns().size()) {
                issues.add("exclusiveGroups '" + label + "' on " + table.id()
                        + ": weights count must match columns count");
            }
        }

        // 5. Logical & filtered unique keys
        for (int i = 0; i < tc.getLogicalUniqueKeys().size(); i++) {
            LogicalUniqueKeyConfig luk = tc.getLogicalUniqueKeys().get(i);
            String label = luk.getName() != null && !luk.getName().isBlank() ? luk.getName() : "logicalUniqueKey #" + (i + 1);
            if (luk.getColumns().isEmpty()) {
                issues.add("logicalUniqueKeys '" + label + "' on " + table.id() + " must list at least 1 column");
            }
            for (String colName : luk.getColumns()) {
                if (table.findColumn(colName).isEmpty()) {
                    issues.add("logicalUniqueKeys '" + label + "' column not found: " + table.id() + "." + colName);
                }
            }
            if (luk.getWhere() != null && !luk.getWhere().isBlank()) {
                ProjectConfigRuleValidator.validateSpel(
                        luk.getWhere(), "logicalUniqueKeys '" + label + "' where on " + table.id(), issues);
            }
        }

        // 6. Generation-time row invariants
        for (int i = 0; i < tc.getRowInvariants().size(); i++) {
            RowInvariantConfig ri = tc.getRowInvariants().get(i);
            String label = ri.getName() != null && !ri.getName().isBlank() ? ri.getName() : "rowInvariant #" + (i + 1);
            if (ri.getExpression() == null || ri.getExpression().isBlank()) {
                issues.add("rowInvariants '" + label + "' on " + table.id() + " requires a non-blank SpEL expression");
            } else {
                ProjectConfigRuleValidator.validateSpel(
                        ri.getExpression(), "rowInvariants '" + label + "' on " + table.id(), issues);
            }
        }

        // 7. Self-referencing hierarchy depth
        if (tc.getSelfRefHierarchy() != null) {
            SelfRefHierarchyConfig sh = tc.getSelfRefHierarchy();
            if (sh.getMaxDepth() != null && sh.getMaxDepth() < 1) {
                issues.add("selfRefHierarchy maxDepth on " + table.id() + " must be >= 1");
            }
            if (sh.getRootRate() != null && (sh.getRootRate() < 0.0 || sh.getRootRate() > 1.0)) {
                issues.add("selfRefHierarchy rootRate on " + table.id() + " must be in [0.0, 1.0]");
            }
        }

        // 8. Scoped / diamond-consistent ("same-owner") foreign keys
        for (int i = 0; i < tc.getScopedForeignKeys().size(); i++) {
            ScopedForeignKeyConfig sfk = tc.getScopedForeignKeys().get(i);
            String label = sfk.getName() != null && !sfk.getName().isBlank() ? sfk.getName() : "scopedForeignKey #" + (i + 1);
            if (sfk.getFkColumns().isEmpty()) {
                issues.add("scopedForeignKeys '" + label + "' on " + table.id() + " must specify fkColumns");
                continue;
            }
            for (String c : sfk.getFkColumns()) {
                if (table.findColumn(c).isEmpty()) {
                    issues.add("scopedForeignKeys '" + label + "' fkColumn not found: " + table.id() + "." + c);
                }
            }
            if (!validateLocalOrCrossRef(schema, config, table, tc, sfk.getLocalColumn())) {
                issues.add("scopedForeignKeys '" + label + "' localColumn not found: " + table.id() + "." + sfk.getLocalColumn());
            }
            if (sfk.getMatchColumn() == null || sfk.getMatchColumn().isBlank()) {
                issues.add("scopedForeignKeys '" + label + "' on " + table.id() + " must specify matchColumn");
            }
        }

        // 9. Branching State Machine (Markov workflow lifecycle)
        if (tc.getStateMachine() != null) {
            StateMachineConfig sm = tc.getStateMachine();
            if (sm.getStateColumn() == null || sm.getStateColumn().isBlank()
                    || table.findColumn(sm.getStateColumn()).isEmpty()) {
                issues.add("stateMachine stateColumn not found: " + table.id() + "." + sm.getStateColumn());
            }
            if (sm.getSequenceColumn() != null && !sm.getSequenceColumn().isBlank()
                    && table.findColumn(sm.getSequenceColumn()).isEmpty()) {
                issues.add("stateMachine sequenceColumn not found: " + table.id() + "." + sm.getSequenceColumn());
            }
            if (sm.getDateColumn() != null && !sm.getDateColumn().isBlank()
                    && table.findColumn(sm.getDateColumn()).isEmpty()) {
                issues.add("stateMachine dateColumn not found: " + table.id() + "." + sm.getDateColumn());
            }
            if (sm.getAnchorDateExpression() != null && !sm.getAnchorDateExpression().isBlank()
                    && sm.getAnchorDateExpression().contains("#")) {
                ProjectConfigRuleValidator.validateSpel(
                        sm.getAnchorDateExpression(), "stateMachine anchorDateExpression on " + table.id(), issues);
            }
            if (sm.getStates().isEmpty()) {
                issues.add("stateMachine on " + table.id() + " must define at least one state");
            } else {
                Set<String> declaredStates = new HashSet<>();
                for (StateMachineConfig.StateConfig st : sm.getStates()) {
                    if (st.getName() == null || st.getName().isBlank()) {
                        issues.add("stateMachine on " + table.id() + " has a state with blank name");
                    } else {
                        declaredStates.add(st.getName());
                    }
                }
                if (sm.getInitialState() == null || !declaredStates.contains(sm.getInitialState())) {
                    issues.add("stateMachine initialState '" + sm.getInitialState() + "' on " + table.id() + " is not in states[]");
                }
                for (StateMachineConfig.StateConfig st : sm.getStates()) {
                    for (StateMachineConfig.TransitionConfig tr : st.getTransitions()) {
                        if (tr.getTo() == null || !declaredStates.contains(tr.getTo())) {
                            issues.add("stateMachine transition target '" + tr.getTo() + "' from '" + st.getName()
                                    + "' on " + table.id() + " is not declared in states[]");
                        }
                        if (tr.getWhen() != null && !tr.getWhen().isBlank()) {
                            ProjectConfigRuleValidator.validateSpel(
                                    tr.getWhen(),
                                    "stateMachine transition '" + st.getName() + "->" + tr.getTo() + "' when on " + table.id(),
                                    issues);
                        }
                    }
                }
            }
        }

        // 10. Non-overlapping date/timestamp interval schedules
        for (int i = 0; i < tc.getNonOverlappingRanges().size(); i++) {
            NonOverlappingRangeConfig nr = tc.getNonOverlappingRanges().get(i);
            String label = nr.getName() != null && !nr.getName().isBlank() ? nr.getName() : "nonOverlappingRange #" + (i + 1);
            if (nr.getStartColumn() == null || table.findColumn(nr.getStartColumn()).isEmpty()) {
                issues.add("nonOverlappingRanges '" + label + "' startColumn not found: " + table.id() + "." + nr.getStartColumn());
            }
            if (nr.getEndColumn() == null || table.findColumn(nr.getEndColumn()).isEmpty()) {
                issues.add("nonOverlappingRanges '" + label + "' endColumn not found: " + table.id() + "." + nr.getEndColumn());
            }
            for (String pc : nr.getPartitionColumns()) {
                if (table.findColumn(pc).isEmpty()) {
                    issues.add("nonOverlappingRanges '" + label + "' partitionColumn not found: " + table.id() + "." + pc);
                }
            }
            if (nr.getAnchorDateExpression() != null && !nr.getAnchorDateExpression().isBlank()
                    && nr.getAnchorDateExpression().contains("#")) {
                ProjectConfigRuleValidator.validateSpel(
                        nr.getAnchorDateExpression(), "nonOverlappingRanges '" + label + "' anchorDateExpression on " + table.id(), issues);
            }
            if (nr.getMaxEndDateExpression() != null && !nr.getMaxEndDateExpression().isBlank()) {
                if (SpelExpressionEvaluator.looksLikeSpel(nr.getMaxEndDateExpression())) {
                    ProjectConfigRuleValidator.validateSpel(
                            nr.getMaxEndDateExpression(), "nonOverlappingRanges '" + label + "' maxEndDateExpression on " + table.id(), issues);
                } else if (!DynamicDateParser.isValidDateExpressionOrRef(nr.getMaxEndDateExpression())) {
                    issues.add("nonOverlappingRanges '" + label + "' invalid maxEndDateExpression '"
                            + nr.getMaxEndDateExpression() + "' on " + table.id());
                }
            }
            for (String bd : nr.getBlackoutDates()) {
                try {
                    LocalDate.parse(bd.trim());
                } catch (Exception ex) {
                    issues.add("nonOverlappingRanges '" + label + "' invalid blackoutDate (expected YYYY-MM-DD): " + bd);
                }
            }
        }

        // 11. Running-balance accumulators
        for (int i = 0; i < tc.getStateAccumulators().size(); i++) {
            LedgerAccumulatorConfig acc = tc.getStateAccumulators().get(i);
            String label = acc.getName() != null && !acc.getName().isBlank() ? acc.getName() : "stateAccumulator #" + (i + 1);
            validateNumericColumn(table, acc.getDeltaColumn(), "stateAccumulators '" + label + "' deltaColumn", issues);
            validateNumericColumn(table, acc.getBalanceAfterColumn(), "stateAccumulators '" + label + "' balanceAfterColumn", issues);
            if (acc.getBalanceBeforeColumn() != null && !acc.getBalanceBeforeColumn().isBlank()) {
                validateNumericColumn(table, acc.getBalanceBeforeColumn(), "stateAccumulators '" + label + "' balanceBeforeColumn", issues);
            }
            for (String pc : acc.getPartitionColumns()) {
                if (!validateLocalOrCrossRef(schema, config, table, tc, pc)) {
                    issues.add("stateAccumulators '" + label + "' partitionColumn not found: " + table.id() + "." + pc);
                }
            }
            if (acc.getMinBalance() != null && acc.getMaxBalance() != null
                    && acc.getMinBalance().compareTo(acc.getMaxBalance()) > 0) {
                issues.add("stateAccumulators '" + label + "' on " + table.id() + ": minBalance > maxBalance");
            }
            if (acc.getInitialBalance() != null && acc.getMinBalance() != null
                    && acc.getInitialBalance().compareTo(acc.getMinBalance()) < 0) {
                issues.add("stateAccumulators '" + label + "' on " + table.id() + ": initialBalance < minBalance");
            }
            if (acc.getInitialBalance() != null && acc.getMaxBalance() != null
                    && acc.getInitialBalance().compareTo(acc.getMaxBalance()) > 0) {
                issues.add("stateAccumulators '" + label + "' on " + table.id() + ": initialBalance > maxBalance");
            }
            if (acc.getDeltaMin() != null && acc.getDeltaMax() != null
                    && acc.getDeltaMin().compareTo(acc.getDeltaMax()) > 0) {
                issues.add("stateAccumulators '" + label + "' on " + table.id() + ": deltaMin > deltaMax");
            }
            validateOptionalSpel(acc.getInitialBalanceExpression(), "stateAccumulators '" + label + "' initialBalanceExpression on " + table.id(), issues);
            validateOptionalSpel(acc.getMinBalanceExpression(), "stateAccumulators '" + label + "' minBalanceExpression on " + table.id(), issues);
            validateOptionalSpel(acc.getMaxBalanceExpression(), "stateAccumulators '" + label + "' maxBalanceExpression on " + table.id(), issues);
        }

        // 12. Acyclic DAG edges
        for (int i = 0; i < tc.getDagEdges().size(); i++) {
            DagEdgeConfig edge = tc.getDagEdges().get(i);
            String label = edge.getName() != null && !edge.getName().isBlank() ? edge.getName() : "dagEdge #" + (i + 1);
            if (edge.getSourceColumn() == null || table.findColumn(edge.getSourceColumn()).isEmpty()) {
                issues.add("dagEdges '" + label + "' sourceColumn not found: " + table.id() + "." + edge.getSourceColumn());
            }
            if (edge.getTargetColumn() == null || table.findColumn(edge.getTargetColumn()).isEmpty()) {
                issues.add("dagEdges '" + label + "' targetColumn not found: " + table.id() + "." + edge.getTargetColumn());
            }
            if (edge.getSourceColumn() != null && edge.getTargetColumn() != null
                    && edge.getSourceColumn().equalsIgnoreCase(edge.getTargetColumn())) {
                issues.add("dagEdges '" + label + "' sourceColumn and targetColumn must differ on " + table.id());
            }
            if (edge.getMaxInDegree() != null && edge.getMaxInDegree() < 1) {
                issues.add("dagEdges '" + label + "' maxInDegree must be >= 1");
            }
            if (edge.getMaxOutDegree() != null && edge.getMaxOutDegree() < 1) {
                issues.add("dagEdges '" + label + "' maxOutDegree must be >= 1");
            }
        }

        // 13. Weighted / tenant-scoped polymorphic foreign keys
        for (int i = 0; i < tc.getPolymorphicForeignKeys().size(); i++) {
            TableConfig.PolymorphicForeignKeyConfig pfk = tc.getPolymorphicForeignKeys().get(i);
            if (pfk.getLocalColumn() != null && !pfk.getLocalColumn().isBlank()
                    && !validateLocalOrCrossRef(schema, config, table, tc, pfk.getLocalColumn())) {
                issues.add("polymorphicForeignKeys #" + (i + 1) + " localColumn not found: " + table.id() + "." + pfk.getLocalColumn());
            }
            for (Map.Entry<String, Integer> w : pfk.getWeights().entrySet()) {
                if (w.getValue() == null || w.getValue() < 0) {
                    issues.add("polymorphicForeignKeys #" + (i + 1) + " weight for '" + w.getKey() + "' must be >= 0");
                }
            }
        }
    }

    private static boolean validateLocalOrCrossRef(
            SchemaModel schema, ProjectConfig config, TableDef table, TableConfig tc, String ref
    ) {
        if (ref == null || ref.isBlank()) return false;
        String lower = ref.trim().toLowerCase(Locale.ROOT);
        if (!lower.startsWith("parent.") && !lower.startsWith("fk.")) {
            return table.findColumn(ref).isPresent();
        }
        List<ForeignKeyDef> effectiveFks = new ArrayList<>(table.foreignKeys());
        for (ProjectConfig.LogicalForeignKeyConfig lfk : config.getLogicalForeignKeys()) {
            if (lfk.getSourceTable() != null && schema.findTable(lfk.getSourceTable())
                    .map(t -> t.id().equals(table.id())).orElse(false)) {
                schema.findTable(lfk.getTargetTable()).ifPresent(tgt -> effectiveFks.add(new ForeignKeyDef(
                        lfk.getName() != null ? lfk.getName() : "LFK",
                        table.id(), lfk.getSourceColumns(), tgt.id(), lfk.getTargetColumns(), true)));
            }
        }
        ForeignKeyDef driving = RuleConflictAnalyzer.resolveDrivingFk(table, tc, effectiveFks);
        return RuleConflictAnalyzer.resolveParentColumn(schema, config, table, effectiveFks, driving, ref).isPresent();
    }

    private static void validateNumericColumn(TableDef table, String colName, String context, List<String> issues) {
        Optional<ColumnDef> col = colName == null ? Optional.empty() : table.findColumn(colName);
        if (col.isEmpty()) {
            issues.add(context + " not found: " + table.id() + "." + colName);
        } else {
            LogicalType lt = col.get().logicalType();
            if (lt != LogicalType.INTEGER && lt != LogicalType.BIGINT && lt != LogicalType.DECIMAL
                    && lt != LogicalType.DOUBLE) {
                issues.add(context + " must be numeric on " + table.id() + "." + col.get().name());
            }
        }
    }

    private static void validateOptionalSpel(String expr, String context, List<String> issues) {
        if (expr != null && !expr.isBlank() && SpelExpressionEvaluator.looksLikeSpel(expr)) {
            ProjectConfigRuleValidator.validateSpel(expr, context, issues);
        }
    }
}
