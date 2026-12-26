package dev.sdg.core.generator;

import dev.sdg.core.config.CategoricalDependencyConfig;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.NonOverlappingRangeConfig;
import dev.sdg.core.config.SiblingSplitConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TimeSeriesDriftConfig;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.ConditionalGaussianCopula;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.EmpiricalQuantileDistribution;
import dev.sdg.core.stats.SeasonalTemporalDistribution;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import dev.sdg.core.stats.UniformDistribution;

import java.time.LocalDate;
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
                    rule != null && Boolean.TRUE.equals(rule.getBusinessDaysOnly()), refDate);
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
}
