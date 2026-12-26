package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.SiblingSplitConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import dev.sdg.core.stats.UnivariateDistribution;

import java.math.BigDecimal;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.DoubleSupplier;
import java.util.random.RandomGenerator;

/**
 * Applies {@link SiblingSplitConfig} allocations ({@code PARTITION} &amp; {@code BALANCED_PAIRS})
 * to a single parent's child assignment group, extracted from {@link RowAssignmentPlanner}.
 */
final class SiblingSplitApplier {

    private SiblingSplitApplier() {}

    static void recordSummary(
            String tableName,
            List<SiblingSplitConfig> splits,
            List<RowAssignmentPlanner.RowAssignment> assignments,
            StatisticalFidelityMonitor monitor
    ) {
        IdentityHashMap<Map<String, Object>, Integer> countsByParent = new IdentityHashMap<>();
        for (RowAssignmentPlanner.RowAssignment ra : assignments) {
            if (ra.drivingParentRow() != null) countsByParent.merge(ra.drivingParentRow(), 1, Integer::sum);
        }
        if (countsByParent.isEmpty()) return;
        long groups = countsByParent.size();
        long totalRows = 0;
        for (int c : countsByParent.values()) totalRows += c;
        double avg = (double) totalRows / groups;
        for (int i = 0; i < splits.size(); i++) {
            SiblingSplitConfig s = splits.get(i);
            String label = (s.getName() != null && !s.getName().isBlank()) ? s.getName() : "Exact Total #" + (i + 1);
            String target = ("BALANCED_PAIRS".equalsIgnoreCase(s.getMode()) || "FX_BALANCED_PAIRS".equalsIgnoreCase(s.getMode()))
                    ? "Debits = Credits (" + s.getColumn() + ")"
                    : "SUM(" + s.getColumn() + ") = "
                            + (s.getTargetTotalExpression() != null && !s.getTargetTotalExpression().isBlank()
                            ? s.getTargetTotalExpression()
                            : (s.getTargetTotal() != null ? s.getTargetTotal() : "target"));
            String obs = String.format(Locale.ROOT, "%d groups · avg %.1f rows/group", groups, avg);
            monitor.addRuleFidelity(new StatisticalFidelityMonitor.RuleFidelity(
                    tableName, "SIBLING_SPLIT", label, target, obs, groups, null, "INFO"));
        }
    }

    static void applyToGroup(
            TableDef table,
            Map<String, Object> parentRow,
            List<RowAssignmentPlanner.MutableRowAssignment> group,
            List<SiblingSplitConfig> splits,
            TableConfig tc,
            RandomGenerator rng
    ) {
        if (splits == null || splits.isEmpty() || group.isEmpty()) return;
        ParentContext parentCtx = ParentContext.ofDrivingParent(parentRow);

        for (SiblingSplitConfig split : splits) {
            if (split.getWhen() != null && !split.getWhen().isBlank()
                    && !SpelExpressionEvaluator.SHARED.evaluateBoolean(split.getWhen(), Map.of(), parentCtx)) {
                continue;
            }
            ColumnDef targetCol = table.findColumn(split.getColumn()).orElse(null);
            if (targetCol == null) continue;
            int scale = SiblingSplitPlanner.resolveScale(targetCol, split.getScale());
            BigDecimal targetTotal = resolveSplitTotal(split, parentCtx);
            String mode = split.getMode().trim().toUpperCase(Locale.ROOT);

            if ("FX_BALANCED_PAIRS".equals(mode)) {
                ColumnDef dcCol = (split.getDebitCreditColumn() != null && !split.getDebitCreditColumn().isBlank())
                        ? table.findColumn(split.getDebitCreditColumn()).orElse(null) : null;
                ColumnDef foreignCol = (split.getForeignAmountColumn() != null && !split.getForeignAmountColumn().isBlank())
                        ? table.findColumn(split.getForeignAmountColumn()).orElse(null) : null;
                ColumnDef fxRateCol = (split.getFxRateColumn() != null && !split.getFxRateColumn().isBlank())
                        ? table.findColumn(split.getFxRateColumn()).orElse(null) : null;
                ColumnDef currCol = (split.getCurrencyColumn() != null && !split.getCurrencyColumn().isBlank())
                        ? table.findColumn(split.getCurrencyColumn()).orElse(null) : null;
                boolean useSigned = (dcCol == null);
                List<SiblingSplitPlanner.FxBalancedEntry> entries = SiblingSplitPlanner.fxBalancedPairs(
                        targetTotal, group.size(), scale, split.getMinShare(), useSigned,
                        split.getBaseCurrency(), targetCol, foreignCol, fxRateCol, rng);
                for (int i = 0; i < group.size(); i++) {
                    SiblingSplitPlanner.FxBalancedEntry e = entries.get(i);
                    Map<String, Object> pre = group.get(i).prePopulatedValues;
                    pre.put(targetCol.name(), e.baseAmount());
                    if (foreignCol != null) pre.put(foreignCol.name(), e.foreignAmount());
                    if (fxRateCol != null) pre.put(fxRateCol.name(), e.fxRate());
                    if (currCol != null) pre.put(currCol.name(), e.currency());
                    if (dcCol != null) pre.put(dcCol.name(), e.isDebit() ? split.getDebitValue() : split.getCreditValue());
                }
            } else if ("BALANCED_PAIRS".equals(mode)) {
                ColumnDef dcCol = (split.getDebitCreditColumn() != null && !split.getDebitCreditColumn().isBlank())
                        ? table.findColumn(split.getDebitCreditColumn()).orElse(null) : null;
                boolean useSigned = (dcCol == null);
                List<SiblingSplitPlanner.BalancedEntry> entries = SiblingSplitPlanner.balancedPairs(
                        targetTotal, group.size(), scale, split.getMinShare(), useSigned, targetCol, rng);
                for (int i = 0; i < group.size(); i++) {
                    SiblingSplitPlanner.BalancedEntry e = entries.get(i);
                    group.get(i).prePopulatedValues.put(targetCol.name(), e.amount());
                    if (dcCol != null) {
                        group.get(i).prePopulatedValues.put(dcCol.name(),
                                e.isDebit() ? split.getDebitValue() : split.getCreditValue());
                    }
                }
            } else {
                if (targetTotal == null) continue;
                DoubleSupplier weightSupplier = buildCurveWeightSupplier(table, targetCol, tc, rng);
                List<BigDecimal> shares = SiblingSplitPlanner.partitionExact(
                        targetTotal, group.size(), scale, split.getMinShare(), weightSupplier, rng);
                for (int i = 0; i < group.size(); i++) {
                    group.get(i).prePopulatedValues.put(
                            targetCol.name(), SiblingSplitPlanner.coerceNumeric(shares.get(i), targetCol));
                }
            }
        }
    }

    private static DoubleSupplier buildCurveWeightSupplier(
            TableDef table, ColumnDef targetCol, TableConfig tc, RandomGenerator rng
    ) {
        if (tc == null || tc.getColumns() == null) return null;
        ColumnRuleConfig rule = null;
        for (Map.Entry<String, ColumnRuleConfig> e : tc.getColumns().entrySet()) {
            if (e.getKey().equalsIgnoreCase(targetCol.name())) {
                rule = e.getValue();
                break;
            }
        }
        if (rule == null || !DistributionFactory.isStatisticalNumericCurve(rule)) return null;
        double[] bounds = DistributionFactory.resolveEffectiveNumericBounds(table, targetCol, rule);
        UnivariateDistribution dist = DistributionFactory.fromRule(rule, bounds[0], bounds[1]);
        return () -> dist.sampleFromUniform(rng.nextDouble());
    }

    private static BigDecimal resolveSplitTotal(SiblingSplitConfig split, ParentContext parentCtx) {
        if (split.getTargetTotalExpression() != null && !split.getTargetTotalExpression().isBlank()) {
            Object raw = SpelExpressionEvaluator.SHARED.evaluate(split.getTargetTotalExpression(), Map.of(), parentCtx);
            if (raw instanceof BigDecimal bd) return bd;
            if (raw instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
            if (raw != null) {
                try { return new BigDecimal(raw.toString().trim()); } catch (NumberFormatException ignored) {}
            }
        }
        return split.getTargetTotal();
    }
}
