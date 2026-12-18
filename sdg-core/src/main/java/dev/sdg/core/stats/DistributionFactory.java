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
            default -> up;
        };
    }

    public static boolean isStatisticalNumericCurve(ColumnRuleConfig rule) {
        if (rule == null) return false;
        String d = normalizeName(rule.getDistribution());
        return "NORMAL".equals(d) || "LOG_NORMAL".equals(d) || "EMPIRICAL".equals(d)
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

        return switch (dist) {
            case "NORMAL" -> buildNormal(rule, min, max, zeroRate);
            case "LOG_NORMAL" -> buildLogNormal(rule, min, max, zeroRate);
            case "EMPIRICAL" -> buildEmpirical(rule, min, max, zeroRate);
            default -> new UniformDistribution(min, max, zeroRate);
        };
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

    private static Double toDouble(BigDecimal bd) {
        return bd == null ? null : bd.doubleValue();
    }
}
