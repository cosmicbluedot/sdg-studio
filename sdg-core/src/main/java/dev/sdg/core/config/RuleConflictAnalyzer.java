package dev.sdg.core.config;

import dev.sdg.core.generator.DynamicDateParser;
import dev.sdg.core.generator.SpelExpressionEvaluator;
import dev.sdg.core.schema.*;
import dev.sdg.core.stats.ConditionalGaussianCopula;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.MatrixMath;
import dev.sdg.core.stats.SeasonalTemporalDistribution;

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
                analyzeColumnRule(tableKey, tableLabel, table, colKey, col, rule, targetRows, refDate, hardRuleOwners, issues);
            }

            // 5. Linked Columns (Conditional Gaussian / Student-t Copula) checks
            List<ForeignKeyDef> tableFks = fksByTable.getOrDefault(table.id().canonicalKey(), List.of());
            analyzeLinkedColumns(tableKey, tableLabel, schema, config, table, tc, tableFks, hardRuleOwners, issues);

            // 6. Count cardinality distribution & lifecycle/state-machine day-gap curves
            analyzeCardinalityAndDayGaps(tableLabel, tc, issues);

            // 7. Correlated nullability ("Blank Together"), time-series drift & categorical CPTs
            analyzeNullGroups(tableLabel, table, tc, issues);
            analyzeTimeSeriesDrifts(tableLabel, schema, config, table, tc, tableFks, hardRuleOwners, issues);
            analyzeCategoricalDependencies(tableLabel, schema, config, table, tc, tableFks, issues);
        }

        return issues;
    }

    private static void analyzeColumnRule(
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
            int maxDays = rule.getMaxDays() != null ? Math.max(minDays, rule.getMaxDays()) : minDays + 30;
            validateDayGapCurve(tableLabel, colName, "RELATIVE_DATE " + colName,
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

    private static void analyzeLinkedColumns(
            String tableKey,
            String tableLabel,
            SchemaModel schema,
            ProjectConfig config,
            TableDef table,
            TableConfig tc,
            List<ForeignKeyDef> tableFks,
            Map<String, String> hardRuleOwners,
            List<ValidationIssue> issues
    ) {
        List<LinkedColumnsConfig> groups = tc.getLinkedColumns();
        if (groups.isEmpty()) return;

        Map<String, Integer> ownerGroupByColLower = new HashMap<>();
        ForeignKeyDef drivingFk = resolveDrivingFk(table, tc, tableFks);

        for (int gi = 0; gi < groups.size(); gi++) {
            LinkedColumnsConfig g = groups.get(gi);
            String label = (g.getName() != null && !g.getName().isBlank()) ? g.getName() : "Linked Columns #" + (gi + 1);
            List<String> localCols = g.getColumns();
            List<String> parentCols = g.effectiveParentColumns();

            if (localCols.isEmpty()) {
                issues.add(ValidationIssue.error(
                        "LINKED_COLS_EMPTY", tableLabel, null, "LINKED_COLUMNS",
                        "Linked Columns rule '" + label + "' on " + tableLabel + " must include at least 1 local column."
                ));
                continue;
            }
            if (localCols.size() + parentCols.size() < 2
                    && (g.getWithinParentConsistency() == null || g.getWithinParentConsistency() <= 0.0)) {
                issues.add(ValidationIssue.error(
                        "LINKED_COLS_TOO_FEW", tableLabel, null, "LINKED_COLUMNS",
                        "Linked Columns rule '" + label + "' on " + tableLabel
                                + " needs at least 2 columns (or a parent column, or a sibling consistency > 0)."
                ));
            }
            if (g.getTailDegreesOfFreedom() != null) {
                double df = g.getTailDegreesOfFreedom();
                if (!Double.isFinite(df) || df <= 2.0) {
                    issues.add(ValidationIssue.error(
                            "LINKED_INVALID_TAIL_DF", tableLabel, null, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' tailDegreesOfFreedom must be > 2.0 (e.g. 3 for heavy crash tails, 6 for moderate)."
                    ));
                }
            }
            if (g.getWithinParentConsistency() != null) {
                double rho = g.getWithinParentConsistency();
                if (!Double.isFinite(rho) || rho < 0.0 || rho > 0.99) {
                    issues.add(ValidationIssue.error(
                            "INVALID_SIBLING_CONSISTENCY", tableLabel, null, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' withinParentConsistency must be in [0.0, 0.99]."
                    ));
                }
            }

            Set<String> validVarsLower = new LinkedHashSet<>();
            List<String> orderedVars = new ArrayList<>();
            for (String colName : localCols) {
                Optional<ColumnDef> maybeCol = table.findColumn(colName);
                if (maybeCol.isEmpty()) {
                    issues.add(ValidationIssue.error(
                            "LINKED_COL_NOT_FOUND", tableLabel, colName, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' references missing column " + tableLabel + "." + colName + "."
                    ));
                    continue;
                }
                ColumnDef col = maybeCol.get();
                if (!DistributionFactory.isCopulaEligible(col.logicalType())) {
                    issues.add(ValidationIssue.error(
                            "LINKED_COL_WRONG_TYPE", tableLabel, col.name(), "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' column " + tableLabel + "." + col.name()
                                    + " has type " + col.logicalType() + " — only numeric and date/timestamp columns can be correlated."
                    ));
                }
                String lower = col.name().toLowerCase(Locale.ROOT);
                Integer prevGroup = ownerGroupByColLower.putIfAbsent(lower, gi);
                if (prevGroup != null && prevGroup != gi) {
                    issues.add(ValidationIssue.error(
                            "LINKED_COL_DUPLICATE_GROUP", tableLabel, col.name(), "LINKED_COLUMNS",
                            "Column " + tableLabel + "." + col.name() + " is controlled by two separate Linked Columns rules (#"
                                    + (prevGroup + 1) + " and #" + (gi + 1) + ").",
                            new ValidationIssue.QuickFix(
                                    "MERGE_LINKED_COLUMNS",
                                    "Merge into one group",
                                    "Combines the two overlapping Linked Columns rules into a single joint correlation group.",
                                    Map.of("tableKey", tableKey, "primaryIndex", prevGroup, "secondaryIndex", gi)
                            )
                    ));
                }
                String hardOwner = hardRuleOwners.get(col.name().toUpperCase(Locale.ROOT));
                if (hardOwner != null) {
                    issues.add(ValidationIssue.warning(
                            "LINKED_COL_OVERRIDDEN_BY_HARD_RULE", tableLabel, col.name(), "LINKED_COLUMNS",
                            "Linked column " + tableLabel + "." + col.name() + " in '" + label + "' overlaps with " + hardOwner + ".",
                            hardOwner + " takes precedence over the Linked Columns correlation for " + col.name() + ".",
                            null
                    ));
                }
                if (validVarsLower.add(lower)) orderedVars.add(col.name());
            }

            // Validate parent conditioning columns
            for (String pRef : parentCols) {
                Optional<ColumnDef> resolved = resolveParentColumn(schema, config, table, tableFks, drivingFk, pRef);
                if (resolved.isEmpty()) {
                    issues.add(ValidationIssue.error(
                            "LINKED_PARENT_COL_NOT_FOUND", tableLabel, pRef, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' references parent column '" + pRef
                                    + "', which could not be resolved through an active FK (or its parent table is SKIPped)."
                    ));
                } else if (!DistributionFactory.isCopulaEligible(resolved.get().logicalType())) {
                    issues.add(ValidationIssue.error(
                            "LINKED_PARENT_COL_WRONG_TYPE", tableLabel, pRef, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' parent column '" + pRef + "' has type "
                                    + resolved.get().logicalType() + " — only numeric and date/timestamp columns can be correlated."
                    ));
                }
                String lower = pRef.trim().toLowerCase(Locale.ROOT);
                if (validVarsLower.add(lower)) orderedVars.add(pRef.trim());
            }

            // Validate correlation pairs
            Set<String> seenPairs = new HashSet<>();
            boolean hasPairError = false;
            for (LinkedColumnsConfig.CorrelationPair pair : g.getCorrelations()) {
                if (pair == null) continue;
                String a = pair.getColumnA() == null ? "" : pair.getColumnA().trim();
                String b = pair.getColumnB() == null ? "" : pair.getColumnB().trim();
                String al = a.toLowerCase(Locale.ROOT);
                String bl = b.toLowerCase(Locale.ROOT);
                if (al.isEmpty() || bl.isEmpty() || al.equals(bl)) {
                    issues.add(ValidationIssue.error(
                            "LINKED_SELF_OR_BLANK_PAIR", tableLabel, a, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' contains a blank or self-correlation pair (" + a + " ↔ " + b + ")."
                    ));
                    hasPairError = true;
                    continue;
                }
                if (!validVarsLower.contains(al) || !validVarsLower.contains(bl)) {
                    issues.add(ValidationIssue.error(
                            "LINKED_PAIR_UNKNOWN_VAR", tableLabel, a, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' pair (" + a + " ↔ " + b
                                    + ") references a column not listed in this rule's columns or parentColumns."
                    ));
                    hasPairError = true;
                    continue;
                }
                if (!Double.isFinite(pair.getR()) || pair.getR() < -1.0 || pair.getR() > 1.0) {
                    issues.add(ValidationIssue.error(
                            "LINKED_INVALID_R", tableLabel, a, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' correlation (" + a + " ↔ " + b
                                    + ") must be between -1.0 and +1.0 (got " + pair.getR() + ")."
                    ));
                    hasPairError = true;
                    continue;
                }
                String edgeKey = al.compareTo(bl) <= 0 ? al + "::" + bl : bl + "::" + al;
                if (!seenPairs.add(edgeKey)) {
                    issues.add(ValidationIssue.warning(
                            "LINKED_DUPLICATE_PAIR", tableLabel, a, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' defines the pair (" + a + " ↔ " + b + ") more than once.",
                            "The last correlation value listed for this pair is used.",
                            null
                    ));
                }
            }

            // PSD check on correlation matrix
            if (!hasPairError && orderedVars.size() >= 3 && !g.getCorrelations().isEmpty()) {
                double[][] raw = ConditionalGaussianCopula.buildRawMatrix(orderedVars, g.getCorrelations());
                MatrixMath.RepairResult repair = MatrixMath.nearestCorrelationMatrix(raw);
                if (repair.wasModified()) {
                    String previewChanges = formatMatrixChanges(orderedVars, raw, repair.repaired());
                    ValidationIssue.QuickFix fix = new ValidationIssue.QuickFix(
                            "REPAIR_CORRELATION_MATRIX",
                            "Adjust to nearest valid matrix",
                            "Projects conflicting correlations onto the nearest valid mathematical matrix (" + previewChanges + ").",
                            Map.of("tableKey", tableKey, "groupIndex", gi, "maxDelta", round3(repair.maxDelta()))
                    );
                    if (Boolean.TRUE.equals(g.getAutoRepairMatrix())) {
                        issues.add(ValidationIssue.warning(
                                "LINKED_MATRIX_AUTO_REPAIRED", tableLabel, null, "LINKED_COLUMNS",
                                "Linked Columns '" + label + "' has mathematically conflicting correlations (" + previewChanges + ").",
                                "autoRepairMatrix is enabled — SDG will use the nearest valid matrix at generation time (max change ±"
                                        + round3(repair.maxDelta()) + ").",
                                fix
                        ));
                    } else {
                        issues.add(ValidationIssue.error(
                                "LINKED_MATRIX_NOT_PSD", tableLabel, null, "LINKED_COLUMNS",
                                "Linked Columns '" + label + "' has mathematically conflicting correlations (e.g. " + previewChanges
                                        + "). Click 'Adjust to nearest valid matrix' or relax one slider.",
                                fix
                        ));
                    }
                }
            }
        }
    }

    private static String formatMatrixChanges(List<String> vars, double[][] before, double[][] after) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < vars.size() && parts.size() < 4; i++) {
            for (int j = i + 1; j < vars.size() && parts.size() < 4; j++) {
                if (Math.abs(after[i][j] - before[i][j]) >= 0.01) {
                    parts.add(String.format(Locale.ROOT, "%s↔%s: %.2f → %.2f",
                            vars.get(i), vars.get(j), before[i][j], after[i][j]));
                }
            }
        }
        return parts.isEmpty() ? "minor rounding adjustment" : String.join(", ", parts);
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

    private static Map<String, String> collectHardRuleOwners(TableDef table, TableConfig tc) {
        Map<String, String> owners = new HashMap<>();
        for (SiblingSplitConfig s : tc.getSiblingSplits()) {
            if (s.getColumn() != null) {
                String lbl = (s.getName() != null && !s.getName().isBlank()) ? "Exact Total Split '" + s.getName() + "'" : "Exact Total Split";
                owners.putIfAbsent(s.getColumn().toUpperCase(Locale.ROOT), lbl);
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

    private static void analyzeCardinalityAndDayGaps(String tableLabel, TableConfig tc, List<ValidationIssue> issues) {
        validateCountDistribution(tableLabel, tableLabel,
                tc.getCardinalityDistribution(), tc.getCardinalityMean(), tc.getCardinalityDispersion(), issues);
        List<ParentCardinalityRuleConfig> pcrRules = tc.getParentCardinalityRules();
        for (int i = 0; i < pcrRules.size(); i++) {
            ParentCardinalityRuleConfig r = pcrRules.get(i);
            if (r == null) continue;
            String lbl = "Conditional Child Count '" + (r.getName() != null && !r.getName().isBlank() ? r.getName() : "#" + (i + 1)) + "' on " + tableLabel;
            validateCountDistribution(tableLabel, lbl,
                    r.getCardinalityDistribution(), r.getCardinalityMean(), r.getCardinalityDispersion(), issues);
        }
        if (tc.getLifecycleChain() != null) {
            List<LifecycleChainConfig.LifecycleStepConfig> steps = tc.getLifecycleChain().getSteps();
            for (int i = 0; i < steps.size(); i++) {
                var st = steps.get(i);
                if (st.getDayGapDistribution() != null && !st.getDayGapDistribution().isBlank()) {
                    String lbl = "Lifecycle step '" + (st.getName() != null ? st.getName() : "#" + (i + 1)) + "'";
                    validateDayGapCurve(tableLabel, tc.getLifecycleChain().getDateColumn(), lbl,
                            Math.max(0, st.getDayGapMin()), Math.max(Math.max(0, st.getDayGapMin()), st.getDayGapMax()),
                            st.getDayGapDistribution(), st.getDayGapMedian(), st.getDayGapP90(), issues);
                }
            }
        }
        if (tc.getStateMachine() != null) {
            List<StateMachineConfig.StateConfig> states = tc.getStateMachine().getStates();
            for (int i = 0; i < states.size(); i++) {
                var st = states.get(i);
                if (st.getDayGapDistribution() != null && !st.getDayGapDistribution().isBlank()) {
                    String lbl = "State '" + (st.getName() != null ? st.getName() : "#" + (i + 1)) + "'";
                    validateDayGapCurve(tableLabel, tc.getStateMachine().getDateColumn(), lbl,
                            st.getDayGapMin(), Math.max(st.getDayGapMin(), st.getDayGapMax()),
                            st.getDayGapDistribution(), st.getDayGapMedian(), st.getDayGapP90(), issues);
                }
            }
        }
    }

    private static void validateCountDistribution(
            String tableLabel, String subject, String rawDist, Double mean, Double dispersion, List<ValidationIssue> issues
    ) {
        if (rawDist == null || rawDist.isBlank()) return;
        String cd = DistributionFactory.normalizeName(rawDist);
        if (!"UNIFORM".equals(cd) && !"POISSON".equals(cd) && !"NEGATIVE_BINOMIAL".equals(cd)) {
            issues.add(ValidationIssue.error(
                    "INVALID_CARDINALITY_DISTRIBUTION", tableLabel, null, "CARDINALITY",
                    "cardinalityDistribution for " + subject + " must be UNIFORM, POISSON, or NEGATIVE_BINOMIAL (got '"
                            + rawDist + "')."
            ));
        }
        if (mean != null && (!Double.isFinite(mean) || mean <= 0.0)) {
            issues.add(ValidationIssue.error(
                    "INVALID_CARDINALITY_MEAN", tableLabel, null, "CARDINALITY",
                    "cardinalityMean for " + subject + " must be > 0."
            ));
        }
        if (dispersion != null && (!Double.isFinite(dispersion) || dispersion <= 0.05)) {
            issues.add(ValidationIssue.error(
                    "INVALID_CARDINALITY_DISPERSION", tableLabel, null, "CARDINALITY",
                    "cardinalityDispersion for " + subject + " must be > 0.05."
            ));
        }
    }

    private static void validateDayGapCurve(
            String tableLabel, String colName, String label, int minDays, int maxDays,
            String rawDist, Double median, Double p90, List<ValidationIssue> issues
    ) {
        String d = DistributionFactory.normalizeName(rawDist);
        if (!"UNIFORM".equals(d) && !"EXPONENTIAL".equals(d) && !"LOG_NORMAL".equals(d) && !"NORMAL".equals(d)) {
            issues.add(ValidationIssue.error(
                    "INVALID_DAY_GAP_DISTRIBUTION", tableLabel, colName, "SEASONAL_CURVE",
                    label + " on " + tableLabel + " has unsupported day-gap curve '" + rawDist
                            + "' (use UNIFORM, EXPONENTIAL, LOG_NORMAL, or NORMAL)."
            ));
        }
        if (median != null && (!Double.isFinite(median) || median < minDays || median > maxDays)) {
            issues.add(ValidationIssue.error(
                    "INVALID_DAY_GAP_MEDIAN", tableLabel, colName, "SEASONAL_CURVE",
                    label + " on " + tableLabel + " has day-gap median (" + median
                            + ") outside [" + minDays + ", " + maxDays + "]."
            ));
        }
        if (p90 != null && (!Double.isFinite(p90) || p90 < minDays || p90 > maxDays)) {
            issues.add(ValidationIssue.error(
                    "INVALID_DAY_GAP_P90", tableLabel, colName, "SEASONAL_CURVE",
                    label + " on " + tableLabel + " has day-gap P90 (" + p90
                            + ") outside [" + minDays + ", " + maxDays + "]."
            ));
        }
        if (median != null && p90 != null && p90 < median) {
            issues.add(ValidationIssue.error(
                    "INVALID_DAY_GAP_ORDER", tableLabel, colName, "SEASONAL_CURVE",
                    label + " on " + tableLabel + " has day-gap P90 (" + p90 + ") below median (" + median + ")."
            ));
        }
    }

    private static void analyzeNullGroups(String tableLabel, TableDef table, TableConfig tc, List<ValidationIssue> issues) {
        List<NullGroupConfig> groups = tc.getNullGroups();
        if (groups.isEmpty()) return;

        Set<String> xorColsUpper = new HashSet<>();
        for (ExclusiveGroupConfig eg : tc.getExclusiveGroups()) {
            for (String c : eg.getColumns()) xorColsUpper.add(c.toUpperCase(Locale.ROOT));
        }
        Map<String, Integer> ownerByColUpper = new HashMap<>();

        for (int i = 0; i < groups.size(); i++) {
            NullGroupConfig ng = groups.get(i);
            String label = (ng.getName() != null && !ng.getName().isBlank()) ? ng.getName() : "Blank Together #" + (i + 1);
            List<String> cols = ng.getColumns();
            if (cols.size() < 2) {
                issues.add(ValidationIssue.error(
                        "NULL_GROUP_TOO_FEW_COLS", tableLabel, null, "NULL_GROUP",
                        "Blank Together rule '" + label + "' on " + tableLabel + " requires at least 2 nullable columns."
                ));
            }
            if (ng.getNullRate() != null && (!Double.isFinite(ng.getNullRate()) || ng.getNullRate() < 0.0 || ng.getNullRate() > 1.0)) {
                issues.add(ValidationIssue.error(
                        "NULL_GROUP_INVALID_RATE", tableLabel, null, "NULL_GROUP",
                        "Blank Together rule '" + label + "' nullRate must be between 0.0 and 1.0."
                ));
            }
            if (ng.getWhen() != null && !ng.getWhen().isBlank()) {
                SpelExpressionEvaluator.SHARED.validateSyntax(ng.getWhen()).ifPresent(err ->
                        issues.add(ValidationIssue.error(
                                "NULL_GROUP_INVALID_WHEN", tableLabel, null, "NULL_GROUP",
                                "Blank Together rule '" + label + "' has invalid condition expression: " + err
                        )));
            }
            for (String rawCol : cols) {
                Optional<ColumnDef> maybeCol = table.findColumn(rawCol);
                if (maybeCol.isEmpty()) {
                    issues.add(ValidationIssue.error(
                            "NULL_GROUP_COL_NOT_FOUND", tableLabel, rawCol, "NULL_GROUP",
                            "Blank Together rule '" + label + "' references missing column " + tableLabel + "." + rawCol + "."
                    ));
                    continue;
                }
                ColumnDef col = maybeCol.get();
                if (!col.nullable()) {
                    issues.add(ValidationIssue.error(
                            "NULL_GROUP_NOT_NULL_COL", tableLabel, col.name(), "NULL_GROUP",
                            "Blank Together rule '" + label + "' includes NOT NULL column " + tableLabel + "." + col.name() + "."
                    ));
                }
                String upper = col.name().toUpperCase(Locale.ROOT);
                Integer prev = ownerByColUpper.putIfAbsent(upper, i);
                if (prev != null && prev != i) {
                    issues.add(ValidationIssue.error(
                            "NULL_GROUP_OVERLAP", tableLabel, col.name(), "NULL_GROUP",
                            "Column " + tableLabel + "." + col.name() + " appears in two Blank Together rules (#"
                                    + (prev + 1) + " and #" + (i + 1) + ")."
                    ));
                }
                if (xorColsUpper.contains(upper)) {
                    issues.add(ValidationIssue.error(
                            "NULL_GROUP_XOR_CONFLICT", tableLabel, col.name(), "NULL_GROUP",
                            "Column " + tableLabel + "." + col.name() + " cannot belong to both a Blank Together rule ('"
                                    + label + "') and an Either / Or (XOR) rule."
                    ));
                }
            }
        }
    }

    private static void analyzeTimeSeriesDrifts(
            String tableLabel, SchemaModel schema, ProjectConfig config, TableDef table, TableConfig tc,
            List<ForeignKeyDef> tableFks, Map<String, String> hardRuleOwners, List<ValidationIssue> issues
    ) {
        List<TimeSeriesDriftConfig> drifts = tc.getTimeSeriesDrifts();
        if (drifts.isEmpty()) return;
        ForeignKeyDef drivingFk = resolveDrivingFk(table, tc, tableFks);
        Map<String, Integer> ownerByColUpper = new HashMap<>();

        for (int i = 0; i < drifts.size(); i++) {
            TimeSeriesDriftConfig ts = drifts.get(i);
            String label = (ts.getName() != null && !ts.getName().isBlank()) ? ts.getName() : "Time-Series Drift #" + (i + 1);
            if (ts.getColumn() == null || ts.getColumn().isBlank()) {
                issues.add(ValidationIssue.error(
                        "TS_DRIFT_MISSING_COL", tableLabel, null, "TIME_SERIES",
                        "Time-Series Drift '" + label + "' on " + tableLabel + " must select a numeric column."
                ));
                continue;
            }
            Optional<ColumnDef> maybeCol = table.findColumn(ts.getColumn());
            if (maybeCol.isEmpty()) {
                issues.add(ValidationIssue.error(
                        "TS_DRIFT_COL_NOT_FOUND", tableLabel, ts.getColumn(), "TIME_SERIES",
                        "Time-Series Drift '" + label + "' references missing column " + tableLabel + "." + ts.getColumn() + "."
                ));
            } else {
                ColumnDef col = maybeCol.get();
                if (!DistributionFactory.isNumericType(col.logicalType())) {
                    issues.add(ValidationIssue.error(
                            "TS_DRIFT_WRONG_TYPE", tableLabel, col.name(), "TIME_SERIES",
                            "Time-Series Drift '" + label + "' target " + tableLabel + "." + col.name()
                                    + " has type " + col.logicalType() + " — only numeric columns are supported."
                    ));
                }
                String upper = col.name().toUpperCase(Locale.ROOT);
                Integer prev = ownerByColUpper.putIfAbsent(upper, i);
                if (prev != null && prev != i) {
                    issues.add(ValidationIssue.error(
                            "TS_DRIFT_DUPLICATE_COL", tableLabel, col.name(), "TIME_SERIES",
                            "Column " + tableLabel + "." + col.name() + " is targeted by multiple Time-Series Drift rules."
                    ));
                }
                String hardOwner = hardRuleOwners.get(upper);
                if (hardOwner != null && !hardOwner.startsWith("Time-Series Drift")) {
                    issues.add(ValidationIssue.warning(
                            "TS_DRIFT_OVERRIDDEN", tableLabel, col.name(), "TIME_SERIES",
                            "Time-Series Drift '" + label + "' on " + tableLabel + "." + col.name() + " overlaps with " + hardOwner + ".",
                            hardOwner + " takes precedence over Time-Series Drift.",
                            null
                    ));
                }
            }
            double phi = ts.getAutocorrelation();
            if (!Double.isFinite(phi) || phi < -0.99 || phi > 1.0) {
                issues.add(ValidationIssue.error(
                        "TS_DRIFT_INVALID_PHI", tableLabel, ts.getColumn(), "TIME_SERIES",
                        "Time-Series Drift '" + label + "' autocorrelation must be in [-0.99, 1.0]."
                ));
            }
            if (ts.getShockStdDev() != null && (!Double.isFinite(ts.getShockStdDev()) || ts.getShockStdDev() <= 0.0)) {
                issues.add(ValidationIssue.error(
                        "TS_DRIFT_INVALID_SHOCK", tableLabel, ts.getColumn(), "TIME_SERIES",
                        "Time-Series Drift '" + label + "' shockStdDev must be > 0."
                ));
            }
            if (ts.getMin() != null && ts.getMax() != null && ts.getMin() > ts.getMax()) {
                issues.add(ValidationIssue.error(
                        "TS_DRIFT_INVALID_BOUNDS", tableLabel, ts.getColumn(), "TIME_SERIES",
                        "Time-Series Drift '" + label + "' min (" + ts.getMin() + ") exceeds max (" + ts.getMax() + ")."
                ));
            }
            if (ts.getInitialExpression() != null && !ts.getInitialExpression().isBlank()) {
                SpelExpressionEvaluator.SHARED.validateSyntax(ts.getInitialExpression()).ifPresent(err ->
                        issues.add(ValidationIssue.error(
                                "TS_DRIFT_INVALID_INIT_EXPR", tableLabel, ts.getColumn(), "TIME_SERIES",
                                "Time-Series Drift '" + label + "' has invalid initialExpression: " + err
                        )));
            }
            if (ts.getPartitionBy() != null && !ts.getPartitionBy().isBlank()) {
                String pb = ts.getPartitionBy().trim();
                boolean isParentRef = pb.toLowerCase(Locale.ROOT).startsWith("parent.") || pb.toLowerCase(Locale.ROOT).startsWith("fk.");
                boolean ok = isParentRef
                        ? resolveParentColumn(schema, config, table, tableFks, drivingFk, pb).isPresent()
                        : table.findColumn(pb).isPresent();
                if (!ok) {
                    issues.add(ValidationIssue.error(
                            "TS_DRIFT_INVALID_PARTITION", tableLabel, pb, "TIME_SERIES",
                            "Time-Series Drift '" + label + "' partitionBy column '" + pb + "' was not found."
                    ));
                }
            }
        }
    }

    private static void analyzeCategoricalDependencies(
            String tableLabel, SchemaModel schema, ProjectConfig config, TableDef table, TableConfig tc,
            List<ForeignKeyDef> tableFks, List<ValidationIssue> issues
    ) {
        List<CategoricalDependencyConfig> deps = tc.getCategoricalDependencies();
        if (deps.isEmpty()) return;
        ForeignKeyDef drivingFk = resolveDrivingFk(table, tc, tableFks);
        Map<String, Integer> ownerByTargetUpper = new HashMap<>();
        Map<String, Set<String>> localAdj = new HashMap<>(); // givenUpper -> targetUppers

        for (int i = 0; i < deps.size(); i++) {
            CategoricalDependencyConfig cd = deps.get(i);
            String label = (cd.getName() != null && !cd.getName().isBlank()) ? cd.getName() : "Conditional Category #" + (i + 1);
            String target = cd.getTargetColumn();
            String targetUpper = null;
            if (target == null || target.isBlank()) {
                issues.add(ValidationIssue.error(
                        "CAT_DEP_MISSING_TARGET", tableLabel, null, "CATEGORICAL_DEP",
                        "Conditional Category '" + label + "' on " + tableLabel + " must pick a target column."
                ));
            } else if (table.findColumn(target).isEmpty()) {
                issues.add(ValidationIssue.error(
                        "CAT_DEP_TARGET_NOT_FOUND", tableLabel, target, "CATEGORICAL_DEP",
                        "Conditional Category '" + label + "' target column " + tableLabel + "." + target + " does not exist."
                ));
            } else {
                targetUpper = table.findColumn(target).get().name().toUpperCase(Locale.ROOT);
                Integer prev = ownerByTargetUpper.putIfAbsent(targetUpper, i);
                if (prev != null && prev != i) {
                    issues.add(ValidationIssue.error(
                            "CAT_DEP_DUPLICATE_TARGET", tableLabel, target, "CATEGORICAL_DEP",
                            "Column " + tableLabel + "." + target + " is targeted by multiple Conditional Category rules."
                    ));
                }
            }

            List<String> givens = cd.getGivenColumns();
            if (givens.isEmpty()) {
                issues.add(ValidationIssue.error(
                        "CAT_DEP_NO_GIVENS", tableLabel, target, "CATEGORICAL_DEP",
                        "Conditional Category '" + label + "' must specify at least one conditioning ('given') column."
                ));
            } else {
                for (String g : givens) {
                    if (g == null || g.isBlank()) continue;
                    String trimmed = g.trim();
                    String lower = trimmed.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("parent.") || lower.startsWith("fk.")) {
                        if (resolveParentColumn(schema, config, table, tableFks, drivingFk, trimmed).isEmpty()) {
                            issues.add(ValidationIssue.error(
                                    "CAT_DEP_GIVEN_NOT_FOUND", tableLabel, trimmed, "CATEGORICAL_DEP",
                                    "Conditional Category '" + label + "' conditioning column '" + trimmed + "' could not be resolved."
                            ));
                        }
                    } else {
                        Optional<ColumnDef> maybeG = table.findColumn(trimmed);
                        if (maybeG.isEmpty()) {
                            issues.add(ValidationIssue.error(
                                    "CAT_DEP_GIVEN_NOT_FOUND", tableLabel, trimmed, "CATEGORICAL_DEP",
                                    "Conditional Category '" + label + "' conditioning column " + tableLabel + "." + trimmed + " does not exist."
                            ));
                        } else {
                            String gUpper = maybeG.get().name().toUpperCase(Locale.ROOT);
                            if (gUpper.equals(targetUpper)) {
                                issues.add(ValidationIssue.error(
                                        "CAT_DEP_SELF_REF", tableLabel, target, "CATEGORICAL_DEP",
                                        "Conditional Category '" + label + "' cannot condition " + target + " on itself."
                                ));
                            } else if (targetUpper != null) {
                                localAdj.computeIfAbsent(gUpper, _ -> new HashSet<>()).add(targetUpper);
                            }
                        }
                    }
                }
            }

            Map<String, List<ColumnRuleConfig.WeightedValue>> dists = cd.getDistributions();
            if (dists.isEmpty()) {
                issues.add(ValidationIssue.error(
                        "CAT_DEP_EMPTY_DISTRIBUTIONS", tableLabel, target, "CATEGORICAL_DEP",
                        "Conditional Category '" + label + "' must define at least one outcome row in distributions."
                ));
            } else {
                for (var e : dists.entrySet()) {
                    List<ColumnRuleConfig.WeightedValue> list = e.getValue();
                    int sum = 0;
                    if (list != null) {
                        for (var wv : list) {
                            if (wv != null && wv.getWeight() > 0) sum += wv.getWeight();
                        }
                    }
                    if (sum <= 0) {
                        issues.add(ValidationIssue.error(
                                "CAT_DEP_ZERO_WEIGHT", tableLabel, target, "CATEGORICAL_DEP",
                                "Conditional Category '" + label + "' key '" + e.getKey() + "' has no positive-weight outcomes."
                        ));
                    }
                }
            }
        }

        // Cycle detection across local given -> target dependencies via 3-color DFS
        if (!localAdj.isEmpty()) {
            Map<String, Integer> color = new HashMap<>(); // 1=visiting, 2=done
            for (String node : localAdj.keySet()) {
                if (color.getOrDefault(node, 0) == 0 && hasCycle(node, localAdj, color)) {
                    issues.add(ValidationIssue.error(
                            "CAT_DEP_CYCLE", tableLabel, null, "CATEGORICAL_DEP",
                            "Conditional Category rules on " + tableLabel + " contain a circular dependency involving " + node + "."
                    ));
                    break;
                }
            }
        }
    }

    private static boolean hasCycle(String node, Map<String, Set<String>> adj, Map<String, Integer> color) {
        color.put(node, 1);
        for (String next : adj.getOrDefault(node, Set.of())) {
            int c = color.getOrDefault(next, 0);
            if (c == 1) return true;
            if (c == 0 && hasCycle(next, adj, color)) return true;
        }
        color.put(node, 2);
        return false;
    }

    private static boolean isSingleColumnUnique(TableDef table, ColumnDef col, ColumnRuleConfig rule) {
        if (Boolean.TRUE.equals(rule.getUnique())) return true;
        if (table.primaryKeyColumns().size() == 1 && table.isPrimaryKeyColumn(col.name())) return true;
        for (UniqueConstraintDef uk : table.uniqueConstraints()) {
            if (uk.columns().size() == 1 && uk.columns().getFirst().equalsIgnoreCase(col.name())) return true;
        }
        return false;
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

    private static ForeignKeyDef resolveDrivingFk(TableDef table, TableConfig tc, List<ForeignKeyDef> fks) {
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

    private static Optional<ColumnDef> resolveParentColumn(
            SchemaModel schema, ProjectConfig config, TableDef table, List<ForeignKeyDef> fks,
            ForeignKeyDef drivingFk, String ref
    ) {
        String trimmed = ref.trim();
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
                for (ForeignKeyDef fk : fks) {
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
        if (targetId == null || colName == null || colName.isBlank()) return Optional.empty();
        if (targetId.equals(table.id())) return Optional.empty();
        TableConfig parentTc = config.findTableConfig(targetId).orElse(null);
        if (parentTc != null && parentTc.getMode() == TableMode.SKIP) return Optional.empty();
        Optional<TableDef> parentDef = schema.findTable(targetId.qualifiedName());
        if (parentDef.isEmpty()) parentDef = schema.findTable(targetId.sqlName());
        final String wantedCol = colName;
        return parentDef.flatMap(t -> t.findColumn(wantedCol));
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
