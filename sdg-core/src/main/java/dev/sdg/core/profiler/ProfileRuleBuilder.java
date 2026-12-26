package dev.sdg.core.profiler;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.SeasonalPatternConfig;
import dev.sdg.core.profiler.StatisticalProfile.ColumnStatProfile;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.DistributionFitter;
import dev.sdg.core.stats.EmpiricalQuantileDistribution;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Per-column rule builder extracted from {@link ProfileApplier} for numeric curves, categorical
 * histograms, and seasonal temporal distributions.
 */
final class ProfileRuleBuilder {

    private ProfileRuleBuilder() {}

    static ColumnRuleConfig buildNumericRule(ColumnDef col, TableDef table, ColumnStatProfile cp) {
        double lo = cp.min();
        double hi = cp.max();
        for (CheckConstraintDef ck : table.checkConstraintsForColumn(col.name())) {
            if (ck.minValue() != null) lo = Math.max(lo, ck.minValue().doubleValue());
            if (ck.maxValue() != null) hi = Math.min(hi, ck.maxValue().doubleValue());
        }
        if (hi < lo) {
            lo = cp.min();
            hi = Math.max(lo, cp.max());
        }
        boolean isInt = col.logicalType() == LogicalType.INTEGER || col.logicalType() == LogicalType.BIGINT;
        if (isInt) {
            lo = Math.floor(lo);
            hi = Math.ceil(hi);
        }

        String rec = cp.recommendedDistribution();
        ColumnRuleConfig rule;
        if (("POISSON".equals(rec) || "NEGATIVE_BINOMIAL".equals(rec)) && cp.mean() != null && hi > lo) {
            rule = new ColumnRuleConfig();
            rule.setType(GeneratorType.RANGE);
            rule.setDistribution(rec);
            rule.setMin(toBd(lo, isInt));
            rule.setMax(toBd(hi, isInt));
            double mean = Math.max(0.2, cp.mean());
            rule.setMean(toBd(mean, false));
            if ("NEGATIVE_BINOMIAL".equals(rec)) {
                double sd = cp.stdDev() != null ? cp.stdDev() : Math.sqrt(mean * 2.0);
                double var = sd * sd;
                double r = var > mean ? Math.clamp((mean * mean) / (var - mean), 0.1, 200.0) : 10.0;
                rule.setDispersion(Math.round(r * 100.0) / 100.0);
            }
        } else if (cp.quantiles() != null && cp.quantiles().size() >= 2 && hi > lo) {
            double zr = cp.zeroRate() != null && cp.zeroRate() >= 0.15 && cp.zeroRate() < 1.0 ? cp.zeroRate() : 0.0;
            List<EmpiricalQuantileDistribution.Quantile> eqs = new ArrayList<>(cp.quantiles().size());
            double prev = Double.NEGATIVE_INFINITY;
            for (ColumnRuleConfig.QuantilePoint qp : cp.quantiles()) {
                double v = Math.clamp(qp.getValue(), lo, hi);
                if (v < prev) v = prev;
                prev = v;
                eqs.add(new EmpiricalQuantileDistribution.Quantile(qp.getP(), v));
            }
            DistributionFitter.FitResult fit = DistributionFitter.fitFromQuantiles(eqs, zr);
            rule = DistributionFitter.toSuggestedRule(fit);
            rule.setMin(toBd(lo, isInt));
            rule.setMax(toBd(hi, isInt));
            clampStatFields(rule);
        } else {
            rule = new ColumnRuleConfig();
            rule.setType(GeneratorType.RANGE);
            rule.setDistribution("UNIFORM");
            rule.setMin(toBd(lo, isInt));
            rule.setMax(toBd(hi, isInt));
        }
        return rule;
    }

    static ColumnRuleConfig buildCategoryRule(ColumnStatProfile cp) {
        Map<String, Long> counts = cp.categoryCounts();
        long total = 0L;
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            if (StatisticalProfile.SUPPRESSED_BUCKET.equals(e.getKey()) && counts.size() > 1) continue;
            if (e.getValue() != null && e.getValue() > 0) total += e.getValue();
        }
        if (total <= 0) return null;
        List<ColumnRuleConfig.WeightedValue> wv = new ArrayList<>();
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            if (StatisticalProfile.SUPPRESSED_BUCKET.equals(e.getKey())) continue;
            long c = e.getValue() == null ? 0L : e.getValue();
            if (c <= 0) continue;
            int w = Math.max(1, (int) Math.round((c * 100.0) / total));
            wv.add(new ColumnRuleConfig.WeightedValue(e.getKey(), w));
        }
        if (wv.isEmpty()) return null;
        ColumnRuleConfig rule = new ColumnRuleConfig();
        rule.setType(GeneratorType.CODE_SET);
        rule.setValues(wv);
        return rule;
    }

    static ColumnRuleConfig buildSeasonalRule(ColumnStatProfile cp) {
        ColumnRuleConfig rule = new ColumnRuleConfig();
        rule.setType(GeneratorType.RANGE);
        rule.setStartDate(cp.minDate());
        rule.setEndDate(cp.maxDate());
        rule.setDistribution("SEASONAL");
        SeasonalPatternConfig sp = new SeasonalPatternConfig();
        sp.setPreset("CUSTOM");
        if (cp.dayOfWeekWeights() != null && cp.dayOfWeekWeights().size() == 7) {
            sp.setDayOfWeekWeights(new ArrayList<>(cp.dayOfWeekWeights()));
        }
        if (cp.monthOfYearWeights() != null && cp.monthOfYearWeights().size() == 12) {
            sp.setMonthOfYearWeights(new ArrayList<>(cp.monthOfYearWeights()));
        }
        if (cp.hourOfDayWeights() != null && cp.hourOfDayWeights().size() == 24) {
            sp.setHourOfDayWeights(new ArrayList<>(cp.hourOfDayWeights()));
        }
        rule.setSeasonalPattern(sp);
        return rule;
    }

    static String describeRule(ColumnRuleConfig r) {
        if (r.getType() == GeneratorType.CODE_SET) return "CODE_SET (" + (r.getValues() != null ? r.getValues().size() : 0) + " values)";
        if (r.getType() == GeneratorType.RANGE) {
            if ("SEASONAL".equals(r.getDistribution())) return "SEASONAL (" + r.getStartDate() + " .. " + r.getEndDate() + ")";
            return (r.getDistribution() != null ? r.getDistribution() : "RANGE") + " [" + r.getMin() + ", " + r.getMax() + "]";
        }
        return r.getType() != null ? r.getType().name() : "AUTO";
    }

    private static void clampStatFields(ColumnRuleConfig rule) {
        BigDecimal min = rule.getMin(), max = rule.getMax();
        if (min == null || max == null) return;
        if (rule.getMedian() != null) rule.setMedian(clampBd(rule.getMedian(), min, max));
        if (rule.getMean() != null) rule.setMean(clampBd(rule.getMean(), min, max));
        if (rule.getP10() != null) rule.setP10(clampBd(rule.getP10(), min, max));
        if (rule.getP90() != null) rule.setP90(clampBd(rule.getP90(), min, max));
        if (rule.getP10() != null && rule.getP90() != null && rule.getP10().compareTo(rule.getP90()) > 0) {
            rule.setP10(min);
            rule.setP90(max);
        }
    }

    private static BigDecimal clampBd(BigDecimal v, BigDecimal lo, BigDecimal hi) {
        return v.compareTo(lo) < 0 ? lo : (v.compareTo(hi) > 0 ? hi : v);
    }

    private static BigDecimal toBd(double v, boolean integer) {
        return integer
                ? BigDecimal.valueOf(Math.round(v))
                : BigDecimal.valueOf(Math.round(v * 100.0) / 100.0).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros();
    }
}
