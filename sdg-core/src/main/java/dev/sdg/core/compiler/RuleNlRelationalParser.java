package dev.sdg.core.compiler;

import dev.sdg.core.config.LedgerAccumulatorConfig;
import dev.sdg.core.config.LifecycleChainConfig;
import dev.sdg.core.config.NonOverlappingRangeConfig;
import dev.sdg.core.config.ScopedForeignKeyConfig;
import dev.sdg.core.config.SiblingSplitConfig;
import dev.sdg.core.config.StateMachineConfig;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Package-private deterministic template compiler for table-level relational rules
 * (sibling splits, ledger accumulators, non-overlapping ranges, scoped FKs, state machines,
 * and lifecycle chains).
 */
final class RuleNlRelationalParser {

    private static final Pattern DECIMAL_NUM = Pattern.compile("(-?\\d+(?:\\.\\d+)?)");

    private RuleNlRelationalParser() {}

    static SiblingSplitConfig tryCompileSiblingSplit(TableDef table, List<ColumnDef> cols, String prompt) {
        String lower = prompt.toLowerCase(Locale.ROOT);
        if (!lower.contains("sibling split") && !lower.contains("split across") && !lower.contains("balanced pair")
                && !lower.contains("double-entry") && !lower.contains("double entry")
                && !lower.contains("fx_balanced") && !lower.contains("sum to")) {
            return null;
        }
        if (table == null) return null;
        ColumnDef amountCol = cols.stream().filter(c -> RuleNlAstParser.isNumeric(c.logicalType())).findFirst()
                .orElseGet(() -> RuleNlAstParser.findNumericCol(table, "amount", "total", "share", "value"));
        if (amountCol == null) return null;

        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setName("Split " + amountCol.name());
        split.setColumn(amountCol.name());
        if (lower.contains("fx_balanced") || (lower.contains("fx") && lower.contains("balanced"))) {
            split.setMode("FX_BALANCED_PAIRS");
        } else if (lower.contains("balanced") || lower.contains("double-entry") || lower.contains("double entry")) {
            split.setMode("BALANCED_PAIRS");
            cols.stream().filter(c -> !c.name().equalsIgnoreCase(amountCol.name())
                    && c.logicalType() == LogicalType.STRING).findFirst()
                    .ifPresent(dc -> split.setDebitCreditColumn(dc.name()));
        } else {
            split.setMode("PARTITION");
            if (lower.contains("#parent")) {
                int idx = prompt.indexOf("#parent");
                int end = idx;
                while (end < prompt.length() && !Character.isWhitespace(prompt.charAt(end))) end++;
                split.setTargetTotalExpression(prompt.substring(idx, end));
            } else {
                Matcher dm = DECIMAL_NUM.matcher(prompt);
                split.setTargetTotal(dm.find() ? new BigDecimal(dm.group(1)) : BigDecimal.valueOf(100));
            }
        }
        return split;
    }

    static LedgerAccumulatorConfig tryCompileLedgerAccumulator(TableDef table, List<ColumnDef> cols, String prompt) {
        String lower = prompt.toLowerCase(Locale.ROOT);
        if (!lower.contains("running balance") && !lower.contains("ledger") && !lower.contains("accumulator")) {
            return null;
        }
        if (table == null) return null;
        ColumnDef deltaCol = RuleNlAstParser.findColumnMatching(table, cols, "delta", "amount", "change");
        ColumnDef afterCol = RuleNlAstParser.findColumnMatching(table, cols, "balance_after", "ending_balance", "balance");
        ColumnDef beforeCol = RuleNlAstParser.findColumnMatching(table, cols, "balance_before", "opening_balance", "prev_balance");
        if (deltaCol == null || afterCol == null) return null;

        LedgerAccumulatorConfig acc = new LedgerAccumulatorConfig();
        acc.setName("Running balance on " + table.id().name());
        acc.setDeltaColumn(deltaCol.name());
        acc.setBalanceAfterColumn(afterCol.name());
        if (beforeCol != null && !beforeCol.name().equalsIgnoreCase(afterCol.name())) {
            acc.setBalanceBeforeColumn(beforeCol.name());
        }
        if (lower.contains("non-negative") || lower.contains("never go negative") || lower.contains(">= 0")) {
            acc.setMinBalance(BigDecimal.ZERO);
        }
        return acc;
    }

    static NonOverlappingRangeConfig tryCompileNonOverlapping(TableDef table, List<ColumnDef> cols, String prompt) {
        String lower = prompt.toLowerCase(Locale.ROOT);
        if (!lower.contains("overlap") && !lower.contains("double-book") && !lower.contains("double book")) {
            return null;
        }
        if (table == null) return null;
        List<ColumnDef> temporals = cols.stream().filter(c -> RuleNlAstParser.isTemporal(c.logicalType())).toList();
        ColumnDef startCol = !temporals.isEmpty() ? temporals.get(0)
                : RuleNlAstParser.findColumnMatching(table, List.of(), "start_date", "effective_date", "check_in", "start_at");
        ColumnDef endCol = temporals.size() >= 2 ? temporals.get(1)
                : RuleNlAstParser.findColumnMatching(table, List.of(), "end_date", "expiration_date", "check_out", "end_at");
        if (startCol == null || endCol == null) return null;

        NonOverlappingRangeConfig nr = NonOverlappingRangeConfig.of(
                "No overlapping " + startCol.name() + ".." + endCol.name(),
                startCol.name(), endCol.name(), 1, 30, 1, 14);
        List<String> partCols = new ArrayList<>();
        for (ColumnDef c : cols) {
            if (!c.name().equalsIgnoreCase(startCol.name()) && !c.name().equalsIgnoreCase(endCol.name())) {
                partCols.add(c.name());
            }
        }
        if (!partCols.isEmpty()) nr.setPartitionColumns(partCols);
        return nr;
    }

    static ScopedForeignKeyConfig tryCompileScopedFk(TableDef table, List<ColumnDef> cols, String prompt) {
        String lower = prompt.toLowerCase(Locale.ROOT);
        if (!lower.contains("same-owner") && !lower.contains("same owner") && !lower.contains("same tenant")
                && !lower.contains("same org") && !lower.contains("scoped fk") && !lower.contains("scoped foreign")) {
            return null;
        }
        if (table == null || table.foreignKeys().isEmpty()) return null;
        ForeignKeyDef fk = table.foreignKeys().getFirst();
        ColumnDef scopeCol = cols.stream()
                .filter(c -> !fk.sourceColumns().contains(c.name()))
                .findFirst()
                .orElseGet(() -> RuleNlAstParser.findColumnMatching(table, List.of(), "tenant_id", "org_id", "account_id", "owner_id"));
        if (scopeCol == null) return null;
        return ScopedForeignKeyConfig.of(
                "Same " + scopeCol.name() + " for " + fk.name(),
                fk.sourceColumns(), scopeCol.name(), scopeCol.name());
    }

    static StateMachineConfig tryCompileStateMachine(TableDef table, List<ColumnDef> cols, String prompt) {
        String lower = prompt.toLowerCase(Locale.ROOT);
        if (!lower.contains("state machine") && !lower.contains("transition") && !prompt.contains("->")) {
            return null;
        }
        if (table == null) return null;
        ColumnDef stateCol = cols.stream().filter(c -> c.logicalType() == LogicalType.STRING).findFirst()
                .orElseGet(() -> RuleNlAstParser.findColumnMatching(table, List.of(), "status", "state", "stage"));
        if (stateCol == null) return null;

        String[] chain = prompt.contains("->") ? prompt.split("->") : new String[0];
        List<String> states = new ArrayList<>();
        for (String part : chain) {
            String tok = part.replaceAll("[^A-Za-z0-9_ ]", " ").trim();
            String[] words = tok.split("\\s+");
            if (words.length > 0) {
                String candidate = words[words.length - 1];
                if (!candidate.isBlank() && !states.contains(candidate)) {
                    states.add(candidate);
                }
            }
        }
        if (states.size() < 2) {
            return null;
        }
        StateMachineConfig sm = new StateMachineConfig();
        sm.setName("State machine on " + stateCol.name());
        sm.setStateColumn(stateCol.name());
        sm.setInitialState(states.getFirst());
        List<StateMachineConfig.StateConfig> configs = new ArrayList<>();
        for (int i = 0; i < states.size(); i++) {
            boolean terminal = (i == states.size() - 1);
            List<StateMachineConfig.TransitionConfig> tr = terminal
                    ? List.of()
                    : List.of(StateMachineConfig.TransitionConfig.of(states.get(i + 1), 1));
            configs.add(StateMachineConfig.StateConfig.of(states.get(i), terminal, 1, 7, tr));
        }
        sm.setStates(configs);
        return sm;
    }

    static LifecycleChainConfig tryCompileLifecycleChain(TableDef table, List<ColumnDef> cols, String prompt) {
        String lower = prompt.toLowerCase(Locale.ROOT);
        if (!lower.contains("lifecycle")) return null;
        if (table == null) return null;
        LifecycleChainConfig lc = new LifecycleChainConfig();
        cols.stream().filter(c -> RuleNlAstParser.isNumeric(c.logicalType())).findFirst().ifPresent(c -> lc.setSequenceColumn(c.name()));
        cols.stream().filter(c -> RuleNlAstParser.isTemporal(c.logicalType())).findFirst().ifPresent(c -> lc.setDateColumn(c.name()));
        List<LifecycleChainConfig.LifecycleStepConfig> steps = new ArrayList<>();
        Matcher m = Pattern.compile("\\b([A-Z][A-Z0-9_]{1,24})\\b").matcher(prompt);
        Set<String> seen = new LinkedHashSet<>();
        while (m.find()) {
            String s = m.group(1);
            if (table.findColumn(s).isEmpty() && !s.equals("SQL") && !s.equals("YAML")) {
                seen.add(s);
            }
        }
        for (String stepName : seen) {
            steps.add(LifecycleChainConfig.LifecycleStepConfig.of(stepName, 1, 1));
        }
        if (steps.isEmpty()) {
            steps.add(LifecycleChainConfig.LifecycleStepConfig.of("INIT", 1, 1));
            steps.add(LifecycleChainConfig.LifecycleStepConfig.of("COMPLETE", 1, 1));
        }
        lc.setSteps(steps);
        return lc;
    }
}
