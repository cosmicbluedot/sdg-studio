package dev.sdg.core.generator;

import dev.sdg.core.config.CategoricalDependencyConfig;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.LedgerAccumulatorConfig;
import dev.sdg.core.config.LinkedColumnsConfig;
import dev.sdg.core.config.NonOverlappingRangeConfig;
import dev.sdg.core.config.SiblingSplitConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TimeSeriesDriftConfig;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.ConditionalGaussianCopula;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.EmpiricalQuantileDistribution;
import dev.sdg.core.stats.HolidayCalendarBitset;
import dev.sdg.core.stats.SeasonalTemporalDistribution;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import dev.sdg.core.stats.UniformDistribution;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Package-private metadata resolution helpers extracted from {@link TableCopulaRuntime}:
 * temporal marginal construction, parent marginal pool fallback resolution, and owned-column tracking.
 */
final class TableCopulaMetadataHelper {

    private TableCopulaMetadataHelper() {}

    record TemporalInfo(
            ConditionalGaussianCopula.MarginalAdapter adapter,
            double startEpoch,
            double endEpoch,
            SeasonalTemporalDistribution seasonal
    ) {}

    static TemporalInfo resolveTemporal(ColumnRuleConfig rule, LocalDate refDate) {
        return resolveTemporal(rule, refDate, HolidayCalendarBitset.EMPTY);
    }

    static TemporalInfo resolveTemporal(
            ColumnRuleConfig rule, LocalDate refDate, HolidayCalendarBitset holidayCalendar
    ) {
        LocalDate start = DistributionSampler.DEFAULT_START_DATE;
        LocalDate end = DistributionSampler.DEFAULT_END_DATE;
        if (rule != null) {
            if (rule.getStartDate() != null && !rule.getStartDate().isBlank() && !rule.getStartDate().contains("#")
                    && DynamicDateParser.isValid(rule.getStartDate())) {
                start = DynamicDateParser.parseDate(rule.getStartDate(), refDate);
            }
            if (rule.getEndDate() != null && !rule.getEndDate().isBlank() && !rule.getEndDate().contains("#")
                    && DynamicDateParser.isValid(rule.getEndDate())) {
                end = DynamicDateParser.parseDate(rule.getEndDate(), refDate);
            }
        }
        if (start.isAfter(end)) {
            LocalDate tmp = start;
            start = end;
            end = tmp;
        }
        long sEp = start.toEpochDay();
        long eEp = end.toEpochDay();
        String dist = rule != null ? DistributionFactory.normalizeName(rule.getDistribution()) : "UNIFORM";
        if ("SEASONAL".equals(dist)) {
            SeasonalTemporalDistribution seasonal = DistributionSampler.getOrBuildSeasonal(
                    start, end, rule != null ? rule.getSeasonalPattern() : null,
                    rule != null && Boolean.TRUE.equals(rule.getBusinessDaysOnly()), refDate, holidayCalendar);
            return new TemporalInfo(new ConditionalGaussianCopula.MarginalAdapter() {
                @Override
                public double cdf(double value) {
                    return seasonal.cdf(LocalDate.ofEpochDay(Math.round(value)));
                }

                @Override
                public double sampleFromUniform(double u) {
                    return seasonal.inverseCdfDate(u).toEpochDay();
                }
            }, sEp, eEp, seasonal);
        }
        if ("RECENT_WEIGHTED".equals(dist) && eEp > sEp) {
            long span = eEp - sEp;
            return new TemporalInfo(new ConditionalGaussianCopula.MarginalAdapter() {
                @Override
                public double cdf(double value) {
                    double frac = Math.clamp((value - sEp) / (double) span, 0.0, 1.0);
                    return Math.exp(-3.5 * (1.0 - frac));
                }

                @Override
                public double sampleFromUniform(double u) {
                    double cu = Math.clamp(u, 1e-9, 1.0);
                    double backFrac = Math.min(1.0, -Math.log(cu) / 3.5);
                    return sEp + (1.0 - backFrac) * span;
                }
            }, sEp, eEp, null);
        }
        UniformDistribution uniform = new UniformDistribution(sEp, eEp, 0.0);
        return new TemporalInfo(ConditionalGaussianCopula.ofDistribution(uniform), sEp, eEp, null);
    }

    static ConditionalGaussianCopula.MarginalAdapter resolveParentMarginal(
            TablePlan tp,
            ForeignKeyDef drivingFk,
            String pRef,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsByTable
    ) {
        String trimmed = pRef.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        TableId targetId = null;
        String colName = null;
        if (lower.startsWith("parent.") && drivingFk != null) {
            targetId = drivingFk.targetTable();
            colName = trimmed.substring("parent.".length());
        } else if (lower.startsWith("fk.")) {
            String rest = trimmed.substring("fk.".length());
            int dot = rest.indexOf('.');
            if (dot > 0 && dot < rest.length() - 1) {
                String fkKey = rest.substring(0, dot);
                colName = rest.substring(dot + 1);
                for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                    boolean matchesSrc = fk.sourceColumns().stream().anyMatch(c -> c.equalsIgnoreCase(fkKey));
                    if (matchesSrc || fk.targetTable().name().equalsIgnoreCase(fkKey)
                            || fk.targetTable().sqlName().equalsIgnoreCase(fkKey)
                            || fk.targetTable().qualifiedName().equalsIgnoreCase(fkKey)) {
                        targetId = fk.targetTable();
                        break;
                    }
                }
            }
        }
        if (targetId == null || colName == null || colName.isBlank()) return null;

        Map<String, ConditionalGaussianCopula.MarginalAdapter> tableMap =
                marginalsByTable.computeIfAbsent(targetId, _ -> new HashMap<>());
        String colLower = colName.toLowerCase(Locale.ROOT);
        ConditionalGaussianCopula.MarginalAdapter existing = tableMap.get(colLower);
        if (existing != null) return existing;

        // Fallback: fit an exact empirical quantile CDF from the retained parent pool (covers EXISTING_DB, SEED_FILE, AUTO, COMPUTED)
        List<Map<String, Object>> pool = parentPools.getOrDefault(targetId, List.of());
        if (pool.isEmpty()) return null;
        double[] buf = new double[pool.size()];
        int count = 0;
        for (Map<String, Object> row : pool) {
            double v = StatisticalFidelityMonitor.toNumeric(CaseInsensitiveRowView.getCI(row, colName));
            if (Double.isFinite(v)) buf[count++] = v;
        }
        if (count < 2) return null;
        EmpiricalQuantileDistribution emp = EmpiricalQuantileDistribution.fromSamples(Arrays.copyOf(buf, count));
        ConditionalGaussianCopula.MarginalAdapter adapter = ConditionalGaussianCopula.ofDistribution(emp);
        tableMap.put(colLower, adapter);
        return adapter;
    }

    static Set<String> collectHardOwnedUpper(TableConfig tc) {
        if (tc == null) return Set.of();
        Set<String> set = new HashSet<>();
        for (SiblingSplitConfig s : tc.getSiblingSplits()) {
            if (s.getColumn() != null) set.add(s.getColumn().toUpperCase(Locale.ROOT));
            if (s.getDebitCreditColumn() != null) set.add(s.getDebitCreditColumn().toUpperCase(Locale.ROOT));
            if (s.getForeignAmountColumn() != null) set.add(s.getForeignAmountColumn().toUpperCase(Locale.ROOT));
            if (s.getFxRateColumn() != null) set.add(s.getFxRateColumn().toUpperCase(Locale.ROOT));
            if (s.getCurrencyColumn() != null) set.add(s.getCurrencyColumn().toUpperCase(Locale.ROOT));
        }
        for (LedgerAccumulatorConfig la : tc.getStateAccumulators()) {
            if (la == null) continue;
            if (la.getDeltaColumn() != null) set.add(la.getDeltaColumn().toUpperCase(Locale.ROOT));
            if (la.getBalanceBeforeColumn() != null) set.add(la.getBalanceBeforeColumn().toUpperCase(Locale.ROOT));
            if (la.getBalanceAfterColumn() != null) set.add(la.getBalanceAfterColumn().toUpperCase(Locale.ROOT));
        }
        for (TableConfig.RollupRuleConfig r : tc.getRollups()) {
            if (r.getTargetColumn() != null) set.add(r.getTargetColumn().toUpperCase(Locale.ROOT));
        }
        if (tc.getLifecycleChain() != null) {
            if (tc.getLifecycleChain().getSequenceColumn() != null) set.add(tc.getLifecycleChain().getSequenceColumn().toUpperCase(Locale.ROOT));
            if (tc.getLifecycleChain().getDateColumn() != null) set.add(tc.getLifecycleChain().getDateColumn().toUpperCase(Locale.ROOT));
        }
        if (tc.getStateMachine() != null) {
            if (tc.getStateMachine().getStateColumn() != null) set.add(tc.getStateMachine().getStateColumn().toUpperCase(Locale.ROOT));
            if (tc.getStateMachine().getSequenceColumn() != null) set.add(tc.getStateMachine().getSequenceColumn().toUpperCase(Locale.ROOT));
            if (tc.getStateMachine().getDateColumn() != null) set.add(tc.getStateMachine().getDateColumn().toUpperCase(Locale.ROOT));
        }
        for (NonOverlappingRangeConfig nr : tc.getNonOverlappingRanges()) {
            if (nr.getStartColumn() != null) set.add(nr.getStartColumn().toUpperCase(Locale.ROOT));
            if (nr.getEndColumn() != null) set.add(nr.getEndColumn().toUpperCase(Locale.ROOT));
        }
        for (TimeSeriesDriftConfig ts : tc.getTimeSeriesDrifts()) {
            if (ts != null && ts.getColumn() != null) set.add(ts.getColumn().toUpperCase(Locale.ROOT));
        }
        for (CategoricalDependencyConfig cd : tc.getCategoricalDependencies()) {
            if (cd != null && cd.getTargetColumn() != null) set.add(cd.getTargetColumn().toUpperCase(Locale.ROOT));
        }
        return set;
    }

    static Set<String> collectOverrideOwnedUpper(TableConfig tc) {
        if (tc == null) return Set.of();
        Set<String> set = new HashSet<>();
        if (tc.getLifecycleChain() != null) {
            for (var st : tc.getLifecycleChain().getSteps()) {
                for (String k : st.getColumnOverrides().keySet()) set.add(k.toUpperCase(Locale.ROOT));
            }
        }
        if (tc.getStateMachine() != null) {
            for (var st : tc.getStateMachine().getStates()) {
                for (String k : st.getColumnOverrides().keySet()) set.add(k.toUpperCase(Locale.ROOT));
            }
        }
        for (var pcr : tc.getParentCardinalityRules()) {
            for (String k : pcr.getColumnOverrides().keySet()) set.add(k.toUpperCase(Locale.ROOT));
        }
        return set;
    }

    static ConditionalGaussianCopula.ChildBounds buildChildBounds(
            ColumnDef col, ColumnRuleConfig rule, double minVal, double maxVal
    ) {
        LogicalType lt = col.logicalType();
        double step;
        if (lt == LogicalType.INTEGER || lt == LogicalType.BIGINT
                || lt == LogicalType.DATE || lt == LogicalType.TIMESTAMP) {
            step = 1.0;
        } else if (lt == LogicalType.DECIMAL) {
            int scale = DistributionSampler.resolveScale(col, rule);
            step = Math.pow(10.0, -Math.max(0, scale));
        } else {
            step = 0.0;
        }
        return new ConditionalGaussianCopula.ChildBounds(minVal, maxVal, step);
    }

    static List<LinkedColumnsConfig.OrderConstraint> resolveOrderConstraints(
            TableDef table,
            List<String> childNames,
            List<LinkedColumnsConfig.OrderConstraint> configured
    ) {
        List<LinkedColumnsConfig.OrderConstraint> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Map<String, String> canonByLower = new HashMap<>(childNames.size() * 2);
        for (String name : childNames) {
            canonByLower.put(name.toLowerCase(Locale.ROOT), name);
        }
        if (configured != null) {
            for (LinkedColumnsConfig.OrderConstraint oc : configured) {
                if (oc == null || oc.getLowerColumn() == null || oc.getUpperColumn() == null) continue;
                String lo = canonByLower.get(oc.getLowerColumn().trim().toLowerCase(Locale.ROOT));
                String hi = canonByLower.get(oc.getUpperColumn().trim().toLowerCase(Locale.ROOT));
                if (lo != null && hi != null && !lo.equals(hi)) {
                    String key = lo.toLowerCase(Locale.ROOT) + "->" + hi.toLowerCase(Locale.ROOT);
                    if (seen.add(key)) {
                        out.add(new LinkedColumnsConfig.OrderConstraint(lo, hi, oc.isStrict()));
                    }
                }
            }
        }
        for (String name : childNames) {
            for (CheckConstraintDef ck : table.checkConstraintsForColumn(name)) {
                if (!ck.hasColumnComparison()) continue;
                String other = canonByLower.get(ck.comparedColumn().trim().toLowerCase(Locale.ROOT));
                if (other == null || other.equals(name)) continue;
                String op = ck.comparisonOp().trim();
                String lo = null, hi = null;
                boolean strict = false;
                if ("<".equals(op) || "<=".equals(op)) {
                    lo = name; hi = other; strict = "<".equals(op);
                } else if (">".equals(op) || ">=".equals(op)) {
                    lo = other; hi = name; strict = ">".equals(op);
                }
                if (lo != null) {
                    String key = lo.toLowerCase(Locale.ROOT) + "->" + hi.toLowerCase(Locale.ROOT);
                    if (seen.add(key)) {
                        out.add(new LinkedColumnsConfig.OrderConstraint(lo, hi, strict));
                    }
                }
            }
        }
        return out;
    }

    static Long computeParentEntitySeed(
            ForeignKeyDef drivingFk,
            int drivingFkIndex,
            ParentRowPool drivingParentPool,
            int groupIndex,
            ParentContext parentCtx,
            RowAssignmentPlanner.RowAssignment assignment,
            int[] pickedParentOrdinals,
            long tableSeed
    ) {
        if (drivingFk == null) return null;
        int parentOrd = -1;
        if (assignment != null && assignment.drivingFk() != null
                && assignment.drivingFk().equals(drivingFk) && assignment.drivingParentOrdinal() >= 0) {
            parentOrd = assignment.drivingParentOrdinal();
        } else if (pickedParentOrdinals != null && drivingFkIndex >= 0
                && drivingFkIndex < pickedParentOrdinals.length) {
            parentOrd = pickedParentOrdinals[drivingFkIndex];
        }
        if (drivingParentPool != null && parentOrd >= 0 && parentOrd < drivingParentPool.size()) {
            long parentUid = drivingParentPool.getLineageUid(parentOrd);
            return CounterRng.mix64(tableSeed ^ ((groupIndex + 1L) * 0x9E3779B97F4A7C15L) ^ parentUid);
        }
        if (parentCtx == null || parentCtx.isEmpty()) return null;
        Map<String, Object> parentRow = parentCtx.fkParentRow(drivingFk.sourceColumns().getFirst());
        if (parentRow == null) parentRow = parentCtx.fkParentRow(drivingFk.targetTable().qualifiedName());
        if (parentRow == null) parentRow = parentCtx.drivingParent();
        if (parentRow == null || parentRow.isEmpty()) return null;
        long h = tableSeed ^ ((groupIndex + 1L) * 0x9E3779B97F4A7C15L);
        for (String pkCol : drivingFk.targetColumns()) {
            Object v = CaseInsensitiveRowView.getCI(parentRow, pkCol);
            h = (h ^ (v == null ? 0L : v.toString().hashCode())) * 0xBF58476D1CE4E5B9L;
        }
        return h ^ (h >>> 31);
    }

    static void recordMultivariate(
            String tableName,
            int[] mvIndices,
            double[] mvBuf,
            String[] mvColNames,
            Map<String, Object> rowValues,
            StatisticalFidelityMonitor monitor
    ) {
        if (rowValues instanceof IndexedRow ir) {
            for (int i = 0; i < mvIndices.length; i++) {
                double v = StatisticalFidelityMonitor.toNumeric(ir.getByIndex(mvIndices[i]));
                if (!Double.isFinite(v)) return;
                mvBuf[i] = v;
            }
        } else {
            for (int i = 0; i < mvColNames.length; i++) {
                double v = StatisticalFidelityMonitor.toNumeric(CaseInsensitiveRowView.getCI(rowValues, mvColNames[i]));
                if (!Double.isFinite(v)) return;
                mvBuf[i] = v;
            }
        }
        monitor.recordMultivariateRow(tableName, mvBuf);
    }
}
