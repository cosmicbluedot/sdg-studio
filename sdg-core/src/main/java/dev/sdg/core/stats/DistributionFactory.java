package dev.sdg.core.stats;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.random.RandomGenerator;

/**
 * Factory translating a declarative {@link ColumnRuleConfig} (and effective numeric bounds)
 * into a concrete {@link UnivariateDistribution}.
 */
public final class DistributionFactory {

    private DistributionFactory() {}

    public static String normalizeName(String raw) {
        if (raw == null || raw.isBlank()) return "UNIFORM";
        String up = raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "GAUSSIAN", "BELL" -> "NORMAL";
            case "LOGNORMAL", "SKEWED" -> "LOG_NORMAL";
            case "QUANTILE", "HISTOGRAM" -> "EMPIRICAL";
            case "NEGBIN", "NB" -> "NEGATIVE_BINOMIAL";
            case "POWER_LAW", "ZIPF" -> "PARETO";
            case "LEFT_SKEWED" -> "BETA";
            case "EXP" -> "EXPONENTIAL";
            default -> up;
        };
    }

    public static boolean isStatisticalNumericCurve(ColumnRuleConfig rule) {
        if (rule == null) return false;
        String d = normalizeName(rule.getDistribution());
        boolean hasOverlay = rule.getWhatIf() != null && rule.getWhatIf().isEnabled()
                && ((rule.getWhatIf().getShiftPct() != null && rule.getWhatIf().getShiftPct() != 0.0)
                || (rule.getWhatIf().getSpreadMultiplier() != null && rule.getWhatIf().getSpreadMultiplier() != 1.0)
                || (rule.getWhatIf().getOutlierRate() != null && rule.getWhatIf().getOutlierRate() > 0.0));
        return hasOverlay
                || "NORMAL".equals(d) || "LOG_NORMAL".equals(d) || "EMPIRICAL".equals(d)
                || "POISSON".equals(d) || "NEGATIVE_BINOMIAL".equals(d)
                || "BETA".equals(d) || "PARETO".equals(d)
                || (rule.getZeroRate() != null && rule.getZeroRate() > 0.0);
    }

    public static boolean isTemporalType(LogicalType type) {
        return type == LogicalType.DATE || type == LogicalType.TIMESTAMP;
    }

    public static boolean isNumericType(LogicalType type) {
        return type == LogicalType.INTEGER || type == LogicalType.BIGINT
                || type == LogicalType.DECIMAL || type == LogicalType.DOUBLE;
    }

    public static boolean isCopulaEligible(LogicalType type) {
        return isNumericType(type) || isTemporalType(type);
    }

    public static double[] resolveEffectiveNumericBounds(TableDef table, ColumnDef column, ColumnRuleConfig rule) {
        List<CheckConstraintDef> checks = (table != null && column != null)
                ? table.checkConstraintsForColumn(column.name())
                : List.of();
        BigDecimal min = (rule != null && rule.getMin() != null) ? rule.getMin() : null;
        BigDecimal max = (rule != null && rule.getMax() != null) ? rule.getMax() : null;
        for (CheckConstraintDef ck : checks) {
            if (ck.minValue() != null && (min == null || ck.minValue().compareTo(min) > 0)) {
                min = ck.minValue();
            }
            if (ck.maxValue() != null && (max == null || ck.maxValue().compareTo(max) < 0)) {
                max = ck.maxValue();
            }
        }
        double lo = min != null ? min.doubleValue() : 0.0;
        double hi = max != null ? max.doubleValue() : 10_000.0;
        if (rule != null && rule.getQuantiles() != null && !rule.getQuantiles().isEmpty()
                && min == null && max == null) {
            double qLo = Double.POSITIVE_INFINITY;
            double qHi = Double.NEGATIVE_INFINITY;
            for (ColumnRuleConfig.QuantilePoint qp : rule.getQuantiles()) {
                if (qp != null && Double.isFinite(qp.getValue())) {
                    qLo = Math.min(qLo, qp.getValue());
                    qHi = Math.max(qHi, qp.getValue());
                }
            }
            if (Double.isFinite(qLo) && Double.isFinite(qHi)) {
                lo = qLo;
                hi = qHi;
            }
        }
        if (lo > hi) {
            double tmp = lo; lo = hi; hi = tmp;
        }
        return new double[]{lo, hi};
    }

    public static UnivariateDistribution fromRule(ColumnRuleConfig rule, double rawMin, double rawMax) {
        double min = Math.min(rawMin, rawMax);
        double max = Math.max(rawMin, rawMax);
        double zeroRate = (rule != null && rule.getZeroRate() != null)
                ? Math.clamp(rule.getZeroRate(), 0.0, 1.0)
                : 0.0;
        String dist = rule == null ? "UNIFORM" : normalizeName(rule.getDistribution());

        UnivariateDistribution base = switch (dist) {
            case "NORMAL" -> buildNormal(rule, min, max, zeroRate);
            case "LOG_NORMAL" -> buildLogNormal(rule, min, max, zeroRate);
            case "EMPIRICAL" -> buildEmpirical(rule, min, max, zeroRate);
            case "POISSON" -> buildPoisson(rule, min, max, zeroRate);
            case "NEGATIVE_BINOMIAL" -> buildNegativeBinomial(rule, min, max, zeroRate);
            case "BETA" -> buildBeta(rule, min, max, zeroRate);
            case "PARETO" -> buildPareto(rule, min, max, zeroRate);
            default -> new UniformDistribution(min, max, zeroRate);
        };

        if (rule != null && rule.getWhatIf() != null && rule.getWhatIf().isEnabled()) {
            ColumnRuleConfig.WhatIfOverlay ov = rule.getWhatIf();
            double shift = ov.getShiftPct() != null ? ov.getShiftPct() : 0.0;
            double spread = ov.getSpreadMultiplier() != null ? ov.getSpreadMultiplier() : 1.0;
            double outRate = ov.getOutlierRate() != null ? ov.getOutlierRate() : 0.0;
            if (shift != 0.0 || spread != 1.0 || outRate > 0.0) {
                double outLo = ov.getOutlierMinMultiplier() != null ? ov.getOutlierMinMultiplier() : 4.0;
                double outHi = ov.getOutlierMaxMultiplier() != null ? ov.getOutlierMaxMultiplier() : 10.0;
                return new WhatIfOverlayDistribution(base, shift, spread, outRate, outLo, outHi);
            }
        }
        return base;
    }

    /**
     * Samples a bounded non-negative day lag in {@code [minDays, maxDays]} for {@code RELATIVE_DATE},
     * lifecycle steps, and state machine transitions. Supports {@code UNIFORM}, {@code EXPONENTIAL},
     * {@code LOG_NORMAL}, and {@code NORMAL}.
     */
    public static int sampleDayGap(
            int minDays,
            int maxDays,
            String distribution,
            Double median,
            Double p90,
            RandomGenerator rng
    ) {
        int lo = minDays;
        int hi = Math.max(lo, maxDays);
        if (lo == hi) return lo;
        String d = normalizeName(distribution);
        if ("UNIFORM".equals(d)) {
            return rng.nextInt(lo, hi + 1);
        }
        if ("EXPONENTIAL".equals(d)) {
            double span = hi - lo;
            double medOffset = (median != null && median > lo) ? (median - lo) : Math.max(0.5, span * 0.22);
            double rate = Math.log(2.0) / Math.max(0.05, medOffset);
            double cdfMax = 1.0 - Math.exp(-rate * span);
            double u = Math.clamp(rng.nextDouble(), 1e-12, 1.0 - 1e-12);
            double offset = cdfMax > 1e-9 ? -Math.log(Math.max(1e-12, 1.0 - u * cdfMax)) / rate : u * span;
            return Math.clamp((int) Math.round(lo + offset), lo, hi);
        }
        ColumnRuleConfig tmp = new ColumnRuleConfig();
        tmp.setDistribution(d);
        tmp.setMin(BigDecimal.valueOf(lo));
        tmp.setMax(BigDecimal.valueOf(hi));
        if (median != null) tmp.setMedian(BigDecimal.valueOf(median));
        if (p90 != null) tmp.setP90(BigDecimal.valueOf(p90));
        double sampled = fromRule(tmp, lo, hi).sample(rng);
        return Math.clamp((int) Math.round(sampled), lo, hi);
    }

    /**
     * Builds a bounded discrete count distribution ({@code POISSON} or {@code NEGATIVE_BINOMIAL})
     * for {@code [min, max]}, or returns {@code null} for {@code UNIFORM} / degenerate spans.
     */
    public static UnivariateDistribution buildCountDistribution(
            int min, int max, String distribution, Double mean, Double dispersion
    ) {
        int lo = Math.max(0, min);
        int hi = Math.max(lo, max);
        if (lo >= hi) return null;
        String d = normalizeName(distribution);
        if (!"POISSON".equals(d) && !"NEGATIVE_BINOMIAL".equals(d)) return null;
        double mu = (mean != null && Double.isFinite(mean) && mean > 0.0)
                ? mean
                : Math.max(0.5, lo + 0.25 * (hi - lo));
        if ("POISSON".equals(d)) {
            return new PoissonDistribution(lo, hi, mu, 0.0);
        }
        double r = (dispersion != null && Double.isFinite(dispersion) && dispersion > 0.05) ? dispersion : 1.0;
        return new NegativeBinomialDistribution(lo, hi, mu, r, 0.0);
    }

    /** Exact mid-CDF of {@link #sampleDayGap} at integer {@code day} in {@code [minDays, maxDays]}. */
    public static double dayGapCdfMid(
            int day, int minDays, int maxDays, String distribution, Double median, Double p90
    ) {
        int lo = minDays;
        int hi = Math.max(lo, maxDays);
        if (day < lo) return 0.0;
        if (day > hi) return 1.0;
        if (lo == hi) return 0.5;
        String d = normalizeName(distribution);
        if ("UNIFORM".equals(d)) {
            return ((day - lo) + 0.5) / (hi - lo + 1.0);
        }
        double prev = day == lo ? 0.0 : dayGapContinuousCdf(day - 0.5, lo, hi, d, median, p90);
        double cur = day == hi ? 1.0 : dayGapContinuousCdf(day + 0.5, lo, hi, d, median, p90);
        return 0.5 * (prev + cur);
    }

    /** Returns {@code [targetMedian, targetP90]} for {@link #sampleDayGap}. */
    public static double[] dayGapTargetQuantiles(
            int minDays, int maxDays, String distribution, Double median, Double p90
    ) {
        int lo = minDays;
        int hi = Math.max(lo, maxDays);
        if (lo == hi) return new double[]{lo, hi};
        String d = normalizeName(distribution);
        if ("EXPONENTIAL".equals(d)) {
            double span = hi - lo;
            double medOffset = (median != null && median > lo) ? (median - lo) : Math.max(0.5, span * 0.22);
            double rate = Math.log(2.0) / Math.max(0.05, medOffset);
            double cdfMax = 1.0 - Math.exp(-rate * span);
            double q50 = lo + (cdfMax > 1e-9 ? -Math.log(Math.max(1e-12, 1.0 - 0.50 * cdfMax)) / rate : 0.5 * span);
            double q90 = lo + (cdfMax > 1e-9 ? -Math.log(Math.max(1e-12, 1.0 - 0.90 * cdfMax)) / rate : 0.9 * span);
            return new double[]{Math.round(q50), Math.round(q90)};
        }
        ColumnRuleConfig tmp = new ColumnRuleConfig();
        tmp.setDistribution(d);
        tmp.setMin(BigDecimal.valueOf(lo));
        tmp.setMax(BigDecimal.valueOf(hi));
        if (median != null) tmp.setMedian(BigDecimal.valueOf(median));
        if (p90 != null) tmp.setP90(BigDecimal.valueOf(p90));
        UnivariateDistribution dist = fromRule(tmp, lo, hi);
        return new double[]{Math.round(dist.inverseCdfContinuous(0.50)), Math.round(dist.inverseCdfContinuous(0.90))};
    }

    private static double dayGapContinuousCdf(double x, int lo, int hi, String d, Double median, Double p90) {
        if (x <= lo) return 0.0;
        if (x >= hi) return 1.0;
        if ("EXPONENTIAL".equals(d)) {
            double span = hi - lo;
            double medOffset = (median != null && median > lo) ? (median - lo) : Math.max(0.5, span * 0.22);
            double rate = Math.log(2.0) / Math.max(0.05, medOffset);
            double cdfMax = 1.0 - Math.exp(-rate * span);
            return cdfMax > 1e-9 ? (1.0 - Math.exp(-rate * (x - lo))) / cdfMax : (x - lo) / span;
        }
        ColumnRuleConfig tmp = new ColumnRuleConfig();
        tmp.setDistribution(d);
        tmp.setMin(BigDecimal.valueOf(lo));
        tmp.setMax(BigDecimal.valueOf(hi));
        if (median != null) tmp.setMedian(BigDecimal.valueOf(median));
        if (p90 != null) tmp.setP90(BigDecimal.valueOf(p90));
        return fromRule(tmp, lo, hi).cdfContinuous(x);
    }

    private static NormalDistribution buildNormal(ColumnRuleConfig rule, double min, double max, double zeroRate) {
        Double mean = toDouble(rule.getMean());
        Double median = toDouble(rule.getMedian());
        Double stdDev = toDouble(rule.getStdDev());
        Double p10 = toDouble(rule.getP10());
        Double p90 = toDouble(rule.getP90());

        double center = mean != null ? mean : (median != null ? median : (min + max) / 2.0);
        double sigma;
        if (stdDev != null && stdDev > 0.0) {
            sigma = stdDev;
        } else if (p10 != null && p90 != null && p90 > p10) {
            sigma = (p90 - p10) / (2.0 * NormalMath.Z_90);
        } else if (p90 != null && p90 > center) {
            sigma = (p90 - center) / NormalMath.Z_90;
        } else if (p10 != null && p10 < center) {
            sigma = (center - p10) / NormalMath.Z_90;
        } else {
            sigma = Math.max(1e-6, (max - min) / 6.0);
        }
        return new NormalDistribution(min, max, center, sigma, zeroRate);
    }

    private static LogNormalDistribution buildLogNormal(ColumnRuleConfig rule, double min, double max, double zeroRate) {
        Double median = toDouble(rule.getMedian());
        Double mean = toDouble(rule.getMean());
        Double stdDev = toDouble(rule.getStdDev());
        Double p10 = toDouble(rule.getP10());
        Double p90 = toDouble(rule.getP90());
        double span = Math.max(1e-6, max - min);

        boolean hasExplicitCenter = (median != null) || (mean != null);
        if (!hasExplicitCenter && p10 == null && p90 == null) {
            // Classic intuitive default right-skewed shape across [min, max]
            double shift = min;
            double medOffset = 0.22 * span;
            double sigmaLog = 0.80;
            return new LogNormalDistribution(min, max, shift, Math.log(medOffset), sigmaLog, zeroRate);
        }

        double shift = (min >= 0.0 && (median == null || median > 0.0) && (mean == null || mean > 0.0))
                ? 0.0
                : (min - Math.max(1.0, span * 0.01));

        double rawCenter = median != null ? median : (mean != null ? mean : min + 0.22 * span);
        double adjCenter = Math.max(1e-6, rawCenter - shift);
        double sigmaLog;
        if (p10 != null && p90 != null && p10 > shift && p90 > p10) {
            sigmaLog = Math.log((p90 - shift) / (p10 - shift)) / (2.0 * NormalMath.Z_90);
        } else if (p90 != null && p90 > rawCenter) {
            sigmaLog = Math.log((p90 - shift) / adjCenter) / NormalMath.Z_90;
        } else if (p10 != null && p10 > shift && p10 < rawCenter) {
            sigmaLog = Math.log(adjCenter / (p10 - shift)) / NormalMath.Z_90;
        } else if (stdDev != null && stdDev > 0.0) {
            double cv = stdDev / adjCenter;
            sigmaLog = Math.sqrt(Math.log(1.0 + cv * cv));
        } else {
            sigmaLog = 0.75;
        }
        sigmaLog = Math.clamp(sigmaLog, 0.05, 3.0);

        double muLog = (median == null && mean != null)
                ? Math.log(adjCenter) - 0.5 * sigmaLog * sigmaLog
                : Math.log(adjCenter);
        return new LogNormalDistribution(min, max, shift, muLog, sigmaLog, zeroRate);
    }

    private static EmpiricalQuantileDistribution buildEmpirical(ColumnRuleConfig rule, double min, double max, double zeroRate) {
        List<EmpiricalQuantileDistribution.Quantile> qs = new ArrayList<>();
        if (rule.getQuantiles() != null) {
            for (ColumnRuleConfig.QuantilePoint qp : rule.getQuantiles()) {
                if (qp != null) {
                    qs.add(new EmpiricalQuantileDistribution.Quantile(qp.getP(), qp.getValue()));
                }
            }
        }
        return new EmpiricalQuantileDistribution(min, max, qs, zeroRate);
    }

    private static PoissonDistribution buildPoisson(ColumnRuleConfig rule, double min, double max, double zeroRate) {
        Double mean = toDouble(rule.getMean());
        Double median = toDouble(rule.getMedian());
        double lo = Math.max(0.0, min);
        double hi = Math.max(lo, max);
        double lambda = (mean != null && mean > 0.0)
                ? mean
                : (median != null && median > 0.0 ? median + 0.33 : Math.max(0.5, lo + 0.25 * (hi - lo)));
        return new PoissonDistribution(lo, hi, lambda, zeroRate);
    }

    private static NegativeBinomialDistribution buildNegativeBinomial(ColumnRuleConfig rule, double min, double max, double zeroRate) {
        Double mean = toDouble(rule.getMean());
        Double median = toDouble(rule.getMedian());
        double lo = Math.max(0.0, min);
        double hi = Math.max(lo, max);
        double mu = (mean != null && mean > 0.0)
                ? mean
                : (median != null && median > 0.0 ? median : Math.max(1.0, lo + 0.25 * (hi - lo)));
        double r = (rule.getDispersion() != null && rule.getDispersion() > 0.05) ? rule.getDispersion() : 1.0;
        if (rule.getDispersion() == null && rule.getStdDev() != null && rule.getStdDev().doubleValue() > 0.0) {
            double var = rule.getStdDev().doubleValue() * rule.getStdDev().doubleValue();
            if (var > mu * 1.05) {
                r = (mu * mu) / (var - mu);
            }
        }
        return new NegativeBinomialDistribution(lo, hi, mu, r, zeroRate);
    }

    private static BetaDistribution buildBeta(ColumnRuleConfig rule, double min, double max, double zeroRate) {
        double alpha;
        double beta;
        if (rule.getAlpha() != null && rule.getBeta() != null && rule.getAlpha() > 0.0 && rule.getBeta() > 0.0) {
            alpha = rule.getAlpha();
            beta = rule.getBeta();
        } else {
            double span = Math.max(1e-6, max - min);
            Double mean = toDouble(rule.getMean());
            Double median = toDouble(rule.getMedian());
            Double stdDev = toDouble(rule.getStdDev());
            if (mean != null || median != null) {
                double m = Math.clamp(((mean != null ? mean : median) - min) / span, 0.02, 0.98);
                if (stdDev != null && stdDev > 0.0) {
                    double v = Math.pow(stdDev / span, 2);
                    double conc = Math.clamp((m * (1.0 - m)) / Math.max(1e-5, v) - 1.0, 0.4, 200.0);
                    alpha = m * conc;
                    beta = (1.0 - m) * conc;
                } else {
                    double conc = 8.0;
                    alpha = Math.max(0.2, m * conc);
                    beta = Math.max(0.2, (1.0 - m) * conc);
                }
            } else {
                // Default crisp left-skewed curve (e.g., high ratings / high SLA uptime)
                alpha = 5.0;
                beta = 2.0;
            }
        }
        return new BetaDistribution(min, max, alpha, beta, zeroRate);
    }

    private static ParetoDistribution buildPareto(ColumnRuleConfig rule, double min, double max, double zeroRate) {
        double alpha = (rule.getAlpha() != null && rule.getAlpha() > 0.1) ? rule.getAlpha() : 1.16;
        return new ParetoDistribution(min, max, alpha, zeroRate);
    }

    private static Double toDouble(BigDecimal bd) {
        return bd == null ? null : bd.doubleValue();
    }
}
