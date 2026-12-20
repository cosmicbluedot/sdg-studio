package dev.sdg.core.config;

import dev.sdg.core.generator.DynamicDateParser;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.UniqueConstraintDef;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.SeasonalTemporalDistribution;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * Per-column static conflict and statistical-validity checks invoked by {@link RuleConflictAnalyzer}.
 */
final class ColumnRuleConflictValidator {

    private ColumnRuleConflictValidator() {}

    static void analyzeColumnRule(
            String tableKey,
            String tableLabel,
            TableDef table,
            String colKey,
            ColumnDef col,
            ColumnRuleConfig rule,
            int targetRows,
            LocalDate refDate,
            Map<String, String> hardRuleOwners,
            List<ValidationIssue> issues
    ) {
        String colName = col.name();
        String colUpper = colName.toUpperCase(Locale.ROOT);
        String dist = DistributionFactory.normalizeName(rule.getDistribution());
        boolean isCurve = DistributionFactory.isStatisticalNumericCurve(rule)
                || "SEASONAL".equals(dist) || "RECENT_WEIGHTED".equals(dist);

        // nullRate bounds & NOT NULL conflict (with QuickFix)
        if (rule.getNullRate() != null) {
            double nr = rule.getNullRate();
            if (nr < 0.0 || nr > 1.0 || !Double.isFinite(nr)) {
                issues.add(ValidationIssue.error(
                        "INVALID_NULL_RATE", tableLabel, colName, "COLUMN_RULE",
                        "nullRate on " + tableLabel + "." + colName + " must be between 0.0 and 1.0 (got " + nr + ").",
                        new ValidationIssue.QuickFix("RESET_NULL_RATE", "Reset null rate to 0%",
                                "Sets nullRate to 0 on " + colName + ".",
                                Map.of("tableKey", tableKey, "columnKey", colKey))
                ));
            } else if (nr > 0.0 && !col.nullable()) {
                issues.add(ValidationIssue.error(
                        "NULL_RATE_ON_NOT_NULL", tableLabel, colName, "COLUMN_RULE",
                        "Non-zero nullRate (" + Math.round(nr * 100) + "%) configured on NOT NULL column " + tableLabel + "." + colName + ".",
                        new ValidationIssue.QuickFix("RESET_NULL_RATE", "Set null rate to 0%",
                                "Resets nullRate to 0 so it satisfies the NOT NULL schema constraint.",
                                Map.of("tableKey", tableKey, "columnKey", colKey))
                ));
            }
        }

        // zeroRate bounds & UNIQUE / PK conflict
        if (rule.getZeroRate() != null) {
            double zr = rule.getZeroRate();
            if (zr < 0.0 || zr > 1.0 || !Double.isFinite(zr)) {
                issues.add(ValidationIssue.error(
                        "INVALID_ZERO_RATE", tableLabel, colName, "STAT_CURVE",
                        "zeroRate on " + tableLabel + "." + colName + " must be between 0.0 and 1.0.",
                        new ValidationIssue.QuickFix("RESET_ZERO_RATE", "Reset zero rate to 0%",
                                "Sets zeroRate to 0 on " + colName + ".",
                                Map.of("tableKey", tableKey, "columnKey", colKey))
                ));
            } else if (zr > 0.0) {
                if (isSingleColumnUnique(table, col, rule)) {
                    issues.add(ValidationIssue.error(
                            "ZERO_RATE_ON_UNIQUE", tableLabel, colName, "STAT_CURVE",
                            "Non-zero zeroRate (" + Math.round(zr * 100) + "%) cannot be used on UNIQUE/PRIMARY KEY column "
                                    + tableLabel + "." + colName + ".",
                            new ValidationIssue.QuickFix("RESET_ZERO_RATE", "Set zero rate to 0%",
                                    "Resets zeroRate to 0 to avoid duplicate-key collisions.",
                                    Map.of("tableKey", tableKey, "columnKey", colKey))
                    ));
                }
                double nr = rule.getNullRate() != null ? Math.max(0.0, rule.getNullRate()) : 0.0;
                if (nr + zr > 1.0 + 1e-9) {
                    issues.add(ValidationIssue.error(
                            "NULL_PLUS_ZERO_EXCEEDS_ONE", tableLabel, colName, "STAT_CURVE",
                            "nullRate (" + Math.round(nr * 100) + "%) + zeroRate (" + Math.round(zr * 100)
                                    + "%) exceeds 100% on " + tableLabel + "." + colName + "."
                    ));
                }
            }
        }

        // System-managed column warning
        if (col.isSystemManaged() && isCurve) {
            issues.add(ValidationIssue.warning(
                    "CURVE_ON_DB_MANAGED", tableLabel, colName, "STAT_CURVE",
                    "Statistical curve configured on DB-managed column " + tableLabel + "." + colName + ".",
                    "Database-managed/computed columns are populated by the database and ignore client-side curves.",
                    new ValidationIssue.QuickFix("REMOVE_OVERRIDDEN_CURVE", "Remove curve settings",
                            "Clears curve distribution parameters on " + colName + ".",
                            Map.of("tableKey", tableKey, "columnKey", colKey))
            ));
        }

        // Precedence warning when hard rule or deterministic formula owns the column
        String owner = hardRuleOwners.get(colUpper);
        if (owner != null && isCurve) {
            if (owner.startsWith("Time-Series Drift")) {
                issues.add(ValidationIssue.warning(
                        "CURVE_SEEDS_TIME_SERIES_DRIFT", tableLabel, colName, "STAT_CURVE",
                        "Statistical curve on " + tableLabel + "." + colName + " is paired with " + owner + ".",
                        "The curve is used to seed initial values and the mean-reversion anchor, while Time-Series Drift governs step-to-step evolution.",
                        null
                ));
            } else {
                String note = owner.startsWith("Exact Total Split")
                        ? owner + " controls the final sum — your curve will be used as relative weights scaled proportionally to the exact total."
                        : owner + " takes precedence over statistical curves and will overwrite generated values.";
                issues.add(ValidationIssue.warning(
                        "CURVE_OVERRIDDEN_BY_HARD_RULE", tableLabel, colName, "STAT_CURVE",
                        "Statistical curve on " + tableLabel + "." + colName + " overlaps with " + owner + ".",
                        note,
                        new ValidationIssue.QuickFix("REMOVE_OVERRIDDEN_CURVE", "Remove curve settings",
                                "Resets " + colName + " back to default Uniform so only " + owner + " applies.",
                                Map.of("tableKey", tableKey, "columnKey", colKey))
                ));
            }
        } else if (isCurve && (rule.getType() == GeneratorType.COMPUTED
                || rule.getType() == GeneratorType.CONSTANT
                || rule.getType() == GeneratorType.SEQUENCE)) {
            issues.add(ValidationIssue.warning(
                    "CURVE_OVERRIDDEN_BY_FORMULA", tableLabel, colName, "STAT_CURVE",
                    "Curve settings on " + tableLabel + "." + colName + " have no effect on generator type " + rule.getType() + ".",
                    rule.getType() + " formulas take precedence over statistical curves.",
                    new ValidationIssue.QuickFix("REMOVE_OVERRIDDEN_CURVE", "Clear unused curve",
                            "Removes unused curve fields from " + colName + ".",
                            Map.of("tableKey", tableKey, "columnKey", colKey))
            ));
        }

        // Numeric RANGE & curve math
        if (rule.getType() == GeneratorType.RANGE && DistributionFactory.isNumericType(col.logicalType())) {
            BigDecimal min = rule.getMin();
            BigDecimal max = rule.getMax();
            if (rule.getStdDev() != null && rule.getStdDev().signum() <= 0) {
                issues.add(ValidationIssue.error(
                        "INVALID_STD_DEV", tableLabel, colName, "STAT_CURVE",
                        "stdDev on " + tableLabel + "." + colName + " must be strictly positive (> 0)."
                ));
            }
            if (rule.getMedian() != null) {
                if (min != null && rule.getMedian().compareTo(min) < 0) {
                    issues.add(ValidationIssue.error(
                            "MEDIAN_BELOW_MIN", tableLabel, colName, "STAT_CURVE",
                            "Median (" + rule.getMedian() + ") is below min (" + min + ") on " + tableLabel + "." + colName + "."
                    ));
                }
                if (max != null && rule.getMedian().compareTo(max) > 0) {
                    issues.add(ValidationIssue.error(
                            "MEDIAN_ABOVE_MAX", tableLabel, colName, "STAT_CURVE",
                            "Median (" + rule.getMedian() + ") is above max (" + max + ") on " + tableLabel + "." + colName + "."
                    ));
                }
                if ("LOG_NORMAL".equals(dist) && (min == null || min.signum() >= 0) && rule.getMedian().signum() <= 0) {
                    issues.add(ValidationIssue.error(
                            "LOG_NORMAL_NON_POSITIVE_MEDIAN", tableLabel, colName, "STAT_CURVE",
                            "Log-Normal curve on " + tableLabel + "." + colName + " requires median > 0 (got " + rule.getMedian()
                                    + "). Use zeroRate for a spike at 0, with a strictly positive median for the non-zero values."
                    ));
                }
            }
            if (rule.getP10() != null && rule.getP90() != null && rule.getP10().compareTo(rule.getP90()) > 0) {
                issues.add(ValidationIssue.error(
                        "P10_ABOVE_P90", tableLabel, colName, "STAT_CURVE",
                        "P10 (" + rule.getP10() + ") is greater than P90 (" + rule.getP90() + ") on " + tableLabel + "." + colName + "."
                ));
            }
            if (rule.getP10() != null && rule.getMedian() != null && rule.getP10().compareTo(rule.getMedian()) > 0) {
                issues.add(ValidationIssue.error(
                        "P10_ABOVE_MEDIAN", tableLabel, colName, "STAT_CURVE",
                        "P10 (" + rule.getP10() + ") is greater than Median (" + rule.getMedian() + ") on " + tableLabel + "." + colName + "."
                ));
            }
            if (rule.getMedian() != null && rule.getP90() != null && rule.getMedian().compareTo(rule.getP90()) > 0) {
                issues.add(ValidationIssue.error(
                        "MEDIAN_ABOVE_P90", tableLabel, colName, "STAT_CURVE",
                        "Median (" + rule.getMedian() + ") is greater than P90 (" + rule.getP90() + ") on " + tableLabel + "." + colName + "."
                ));
            }
            if ("POISSON".equals(dist) && rule.getMean() != null && rule.getMean().signum() <= 0) {
                issues.add(ValidationIssue.error(
                        "INVALID_POISSON_MEAN", tableLabel, colName, "STAT_CURVE",
                        "Poisson mean on " + tableLabel + "." + colName + " must be strictly positive (> 0)."
                ));
            }
            if ("NEGATIVE_BINOMIAL".equals(dist)) {
                if (rule.getMean() != null && rule.getMean().signum() <= 0) {
                    issues.add(ValidationIssue.error(
                            "INVALID_NEGBIN_MEAN", tableLabel, colName, "STAT_CURVE",
                            "Negative Binomial mean on " + tableLabel + "." + colName + " must be strictly positive (> 0)."
                    ));
                }
                if (rule.getDispersion() != null && (!Double.isFinite(rule.getDispersion()) || rule.getDispersion() <= 0.05)) {
                    issues.add(ValidationIssue.error(
                            "INVALID_NEGBIN_DISPERSION", tableLabel, colName, "STAT_CURVE",
                            "Negative Binomial dispersion (r) on " + tableLabel + "." + colName + " must be > 0.05."
                    ));
                }
            }
            if ("BETA".equals(dist)) {
                if (rule.getAlpha() != null && (!Double.isFinite(rule.getAlpha()) || rule.getAlpha() <= 0.0)) {
                    issues.add(ValidationIssue.error(
                            "INVALID_BETA_ALPHA", tableLabel, colName, "STAT_CURVE",
                            "Beta alpha (α) on " + tableLabel + "." + colName + " must be > 0."
                    ));
                }
                if (rule.getBeta() != null && (!Double.isFinite(rule.getBeta()) || rule.getBeta() <= 0.0)) {
                    issues.add(ValidationIssue.error(
                            "INVALID_BETA_BETA", tableLabel, colName, "STAT_CURVE",
                            "Beta beta (β) on " + tableLabel + "." + colName + " must be > 0."
                    ));
                }
                if ((rule.getAlpha() != null) != (rule.getBeta() != null)) {
                    issues.add(ValidationIssue.warning(
                            "BETA_PARTIAL_PARAMS", tableLabel, colName, "STAT_CURVE",
                            "Only one of alpha/beta is set on Beta curve " + tableLabel + "." + colName + ".",
                            "Provide both alpha (α) and beta (β) together, or leave both blank to infer from mean/stdDev.",
                            null
                    ));
                }
            }
            if ("PARETO".equals(dist) && rule.getAlpha() != null
                    && (!Double.isFinite(rule.getAlpha()) || rule.getAlpha() <= 0.1)) {
                issues.add(ValidationIssue.error(
                        "INVALID_PARETO_ALPHA", tableLabel, colName, "STAT_CURVE",
                        "Pareto shape alpha (α) on " + tableLabel + "." + colName + " must be > 0.1."
                ));
            }
            if (rule.getWhatIf() != null && rule.getWhatIf().isEnabled()) {
                ColumnRuleConfig.WhatIfOverlay ov = rule.getWhatIf();
                if (ov.getShiftPct() != null && (!Double.isFinite(ov.getShiftPct()) || ov.getShiftPct() < -0.95 || ov.getShiftPct() > 10.0)) {
                    issues.add(ValidationIssue.error(
                            "INVALID_WHATIF_SHIFT", tableLabel, colName, "STAT_CURVE",
                            "What-If shiftPct on " + tableLabel + "." + colName + " must be between -0.95 (-95%) and 10.0 (+1000%)."
                    ));
                }
                if (ov.getSpreadMultiplier() != null && (!Double.isFinite(ov.getSpreadMultiplier()) || ov.getSpreadMultiplier() <= 0.05)) {
                    issues.add(ValidationIssue.error(
                            "INVALID_WHATIF_SPREAD", tableLabel, colName, "STAT_CURVE",
                            "What-If spreadMultiplier on " + tableLabel + "." + colName + " must be > 0.05."
                    ));
                }
                if (ov.getOutlierRate() != null && (!Double.isFinite(ov.getOutlierRate()) || ov.getOutlierRate() < 0.0 || ov.getOutlierRate() > 0.5)) {
                    issues.add(ValidationIssue.error(
                            "INVALID_WHATIF_OUTLIER_RATE", tableLabel, colName, "STAT_CURVE",
                            "What-If outlierRate on " + tableLabel + "." + colName + " must be between 0.0 and 0.5 (0%–50%)."
                    ));
                }
                double outLo = ov.getOutlierMinMultiplier() != null ? ov.getOutlierMinMultiplier() : 4.0;
                double outHi = ov.getOutlierMaxMultiplier() != null ? ov.getOutlierMaxMultiplier() : 10.0;
                if (!Double.isFinite(outLo) || !Double.isFinite(outHi) || outLo <= 0.0 || outHi < outLo) {
                    issues.add(ValidationIssue.error(
                            "INVALID_WHATIF_OUTLIER_BOUNDS", tableLabel, colName, "STAT_CURVE",
                            "What-If outlier multipliers on " + tableLabel + "." + colName + " must satisfy 0 < min <= max."
                    ));
                }
            }

            if ("EMPIRICAL".equals(dist)) {
                List<ColumnRuleConfig.QuantilePoint> qs = rule.getQuantiles();
                if (qs == null || qs.size() < 2) {
                    issues.add(ValidationIssue.error(
                            "EMPIRICAL_TOO_FEW_QUANTILES", tableLabel, colName, "STAT_CURVE",
                            "Empirical curve on " + tableLabel + "." + colName + " needs at least 2 percentile breakpoints."
                    ));
                } else {
                    boolean unsorted = false;
                    for (int i = 0; i < qs.size(); i++) {
                        ColumnRuleConfig.QuantilePoint q = qs.get(i);
                        if (q == null || q.getP() < 0.0 || q.getP() > 1.0 || !Double.isFinite(q.getP()) || !Double.isFinite(q.getValue())) {
                            issues.add(ValidationIssue.error(
                                    "EMPIRICAL_INVALID_QUANTILE", tableLabel, colName, "STAT_CURVE",
                                    "Empirical quantile #" + (i + 1) + " on " + tableLabel + "." + colName
                                            + " must have probability p in [0.0, 1.0] and finite value."
                            ));
                        } else if (i > 0 && (q.getP() < qs.get(i - 1).getP() || q.getValue() < qs.get(i - 1).getValue())) {
                            unsorted = true;
                        }
                    }
                    if (unsorted) {
                        issues.add(ValidationIssue.error(
                                "EMPIRICAL_UNSORTED_QUANTILES", tableLabel, colName, "STAT_CURVE",
                                "Empirical percentiles on " + tableLabel + "." + colName + " are out of ascending order.",
                                new ValidationIssue.QuickFix("SORT_QUANTILES", "Sort percentiles",
                                        "Sorts quantile breakpoints in ascending order and enforces non-decreasing values.",
                                        Map.of("tableKey", tableKey, "columnKey", colKey))
                        ));
                    }
                }
            }

            // SQL CHECK constraint overlap check
            BigDecimal ckMin = null;
            BigDecimal ckMax = null;
            for (CheckConstraintDef ck : table.checkConstraintsForColumn(colName)) {
                if (ck.minValue() != null && (ckMin == null || ck.minValue().compareTo(ckMin) > 0)) ckMin = ck.minValue();
                if (ck.maxValue() != null && (ckMax == null || ck.maxValue().compareTo(ckMax) < 0)) ckMax = ck.maxValue();
            }
            if ((ckMin != null || ckMax != null) && (min != null || max != null)) {
                boolean disjoint = (ckMin != null && max != null && max.compareTo(ckMin) < 0)
                        || (ckMax != null && min != null && min.compareTo(ckMax) > 0);
                boolean overflows = (ckMin != null && min != null && min.compareTo(ckMin) < 0)
                        || (ckMax != null && max != null && max.compareTo(ckMax) > 0);
                Map<String, Object> fixParams = new LinkedHashMap<>();
                fixParams.put("tableKey", tableKey);
                fixParams.put("columnKey", colKey);
                if (ckMin != null) fixParams.put("min", ckMin.doubleValue());
                if (ckMax != null) fixParams.put("max", ckMax.doubleValue());
                ValidationIssue.QuickFix clampFix = new ValidationIssue.QuickFix(
                        "CLAMP_RANGE_TO_CHECK",
                        "Fit bounds to CHECK",
                        "Clamps min/max to satisfy the SQL CHECK constraint ["
                                + (ckMin != null ? ckMin : "-∞") + ", " + (ckMax != null ? ckMax : "+∞") + "].",
                        fixParams
                );
                if (disjoint) {
                    issues.add(ValidationIssue.error(
                            "RANGE_DISJOINT_FROM_CHECK", tableLabel, colName, "STAT_CURVE",
                            "Range [" + min + ", " + max + "] on " + tableLabel + "." + colName
                                    + " is completely outside SQL CHECK constraint ["
                                    + (ckMin != null ? ckMin : "-∞") + ", " + (ckMax != null ? ckMax : "+∞") + "].",
                            clampFix
                    ));
                } else if (overflows) {
                    issues.add(ValidationIssue.warning(
                            "RANGE_EXCEEDS_CHECK", tableLabel, colName, "STAT_CURVE",
                            "Range [" + min + ", " + max + "] on " + tableLabel + "." + colName
                                    + " extends outside SQL CHECK constraint ["
                                    + (ckMin != null ? ckMin : "-∞") + ", " + (ckMax != null ? ckMax : "+∞") + "].",
                            "The SQL CHECK constraint wins; sampling will automatically truncate smoothly inside the CHECK bounds.",
                            clampFix
                    ));
                }
            }

            // Narrow UNIQUE integer domain vs requested row count
            if ((col.logicalType() == LogicalType.INTEGER || col.logicalType() == LogicalType.BIGINT)
                    && isSingleColumnUnique(table, col, rule)
                    && min != null && max != null && max.compareTo(min) >= 0) {
                BigDecimal capacity = max.subtract(min).add(BigDecimal.ONE);
                if (targetRows > 1 && capacity.compareTo(BigDecimal.valueOf(targetRows)) < 0) {
                    issues.add(ValidationIssue.error(
                            "UNIQUE_RANGE_TOO_SMALL", tableLabel, colName, "COLUMN_RULE",
                            "UNIQUE integer column " + tableLabel + "." + colName + " only allows " + capacity
                                    + " distinct values [" + min + ".." + max + "], which cannot fill " + targetRows + " rows."
                    ));
                }
            }
        }

        // Temporal RANGE & SEASONAL checks
        if ((rule.getType() == GeneratorType.RANGE || rule.getType() == GeneratorType.LEGACY_DATE)
                && (DistributionFactory.isTemporalType(col.logicalType()) || rule.getType() == GeneratorType.LEGACY_DATE)) {
            if (rule.getStartDate() != null && rule.getEndDate() != null
                    && !rule.getStartDate().contains("#") && !rule.getEndDate().contains("#")
                    && DynamicDateParser.isValid(rule.getStartDate()) && DynamicDateParser.isValid(rule.getEndDate())) {
                LocalDate s = DynamicDateParser.parseDate(rule.getStartDate(), refDate);
                LocalDate e = DynamicDateParser.parseDate(rule.getEndDate(), refDate);
                if (s.isAfter(e)) {
                    issues.add(ValidationIssue.error(
                            "START_DATE_AFTER_END_DATE", tableLabel, colName, "SEASONAL_CURVE",
                            "startDate (" + rule.getStartDate() + ") is after endDate (" + rule.getEndDate()
                                    + ") on " + tableLabel + "." + colName + "."
                    ));
                } else if (Boolean.TRUE.equals(rule.getBusinessDaysOnly())
                        && !SeasonalTemporalDistribution.hasAtLeastOneBusinessDay(s, e)) {
                    issues.add(ValidationIssue.error(
                            "BUSINESS_DAYS_WEEKEND_ONLY", tableLabel, colName, "SEASONAL_CURVE",
                            "businessDaysOnly is enabled on " + tableLabel + "." + colName
                                    + ", but [" + s + ".." + e + "] contains only weekend days."
                    ));
                }
            }
            if ("SEASONAL".equals(dist) && rule.getSeasonalPattern() != null) {
                SeasonalPatternConfig sp = rule.getSeasonalPattern();
                checkWeightVector(sp.getDayOfWeekWeights(), 7, "dayOfWeekWeights", tableLabel, colName, issues);
                checkWeightVector(sp.getMonthOfYearWeights(), 12, "monthOfYearWeights", tableLabel, colName, issues);
                checkWeightVector(sp.getHourOfDayWeights(), 24, "hourOfDayWeights", tableLabel, colName, issues);
            }
        }

        // RELATIVE_DATE curved day-gap validation
        if (rule.getType() == GeneratorType.RELATIVE_DATE && rule.getDistribution() != null && !rule.getDistribution().isBlank()) {
            int minDays = rule.getMinDays() != null ? rule.getMinDays() : 1;
            int defaultMax = (int) Math.min((long) minDays + 30L, Integer.MAX_VALUE);
            int maxDays = rule.getMaxDays() != null ? Math.max(minDays, rule.getMaxDays()) : defaultMax;
            StatisticalConflictValidator.validateDayGapCurve(tableLabel, colName, "RELATIVE_DATE " + colName,
                    minDays, maxDays, rule.getDistribution(),
                    rule.getMedian() != null ? rule.getMedian().doubleValue() : null,
                    rule.getP90() != null ? rule.getP90().doubleValue() : null,
                    issues);
        }

        // Duplicate CONDITIONAL branch conditions
        if (rule.getType() == GeneratorType.CONDITIONAL && rule.getCases() != null && rule.getCases().size() > 1) {
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < rule.getCases().size(); i++) {
                ColumnRuleConfig.ConditionalBranch br = rule.getCases().get(i);
                if (br == null || br.getWhen() == null) continue;
                String norm = br.getWhen().trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
                if (!norm.isEmpty() && !seen.add(norm)) {
                    issues.add(ValidationIssue.warning(
                            "DUPLICATE_CONDITIONAL_BRANCH", tableLabel, colName, "COLUMN_RULE",
                            "Duplicate If / Else If condition '" + br.getWhen().trim() + "' (branch #" + (i + 1)
                                    + ") on " + tableLabel + "." + colName + ".",
                            "The first matching branch wins; duplicate branches can never execute.",
                            new ValidationIssue.QuickFix(
                                    "REMOVE_DUPLICATE_BRANCH",
                                    "Remove duplicate branch",
                                    "Removes duplicate If / Else If branch #" + (i + 1) + " on " + colName + ".",
                                    Map.of("tableKey", tableKey, "columnKey", colKey, "index", i)
                            )
                    ));
                }
            }
        }
    }

    private static void checkWeightVector(
            List<Double> weights, int expectedLen, String field, String tableLabel, String colName,
            List<ValidationIssue> issues
    ) {
        if (weights == null) return;
        if (weights.size() != expectedLen) {
            issues.add(ValidationIssue.error(
                    "SEASONAL_WEIGHT_LENGTH", tableLabel, colName, "SEASONAL_CURVE",
                    "Seasonal " + field + " on " + tableLabel + "." + colName
                            + " must have exactly " + expectedLen + " entries (got " + weights.size() + ")."
            ));
            return;
        }
        double sum = 0.0;
        for (Double w : weights) {
            if (w == null || !Double.isFinite(w) || w < 0.0) {
                issues.add(ValidationIssue.error(
                        "SEASONAL_NEGATIVE_WEIGHT", tableLabel, colName, "SEASONAL_CURVE",
                        "Seasonal " + field + " on " + tableLabel + "." + colName + " cannot contain negative weights."
                ));
                return;
            }
            sum += w;
        }
        if (sum <= 0.0) {
            issues.add(ValidationIssue.error(
                    "SEASONAL_ALL_ZERO_WEIGHTS", tableLabel, colName, "SEASONAL_CURVE",
                    "Seasonal " + field + " on " + tableLabel + "." + colName + " has all weights equal to 0."
            ));
        }
    }

    private static boolean isSingleColumnUnique(TableDef table, ColumnDef col, ColumnRuleConfig rule) {
        if (Boolean.TRUE.equals(rule.getUnique())) return true;
        if (table.primaryKeyColumns().size() == 1 && table.isPrimaryKeyColumn(col.name())) return true;
        for (UniqueConstraintDef uk : table.uniqueConstraints()) {
            if (uk.columns().size() == 1 && uk.columns().getFirst().equalsIgnoreCase(col.name())) return true;
        }
        return false;
    }
}
