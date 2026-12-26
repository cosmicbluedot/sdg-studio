package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.HolidayCalendarBitset;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Compiles per-table {@link ColumnDef} + {@link ColumnRuleConfig} pairs into {@link CompiledColumnPlan}
 * instances once at table setup time.
 */
final class ColumnPlanCompiler {

    private ColumnPlanCompiler() {}

    static CompiledColumnPlan compile(
            TableDef table,
            TableColumnLayout layout,
            ColumnDef col,
            ColumnRuleConfig rule,
            double defaultEdgeCaseRate,
            LocalDateTime runReferenceTime,
            ColumnValueGenerator valueGenerator
    ) {
        return compile(table, layout, col, rule, defaultEdgeCaseRate, runReferenceTime,
                valueGenerator, HolidayCalendarBitset.EMPTY);
    }

    static CompiledColumnPlan compile(
            TableDef table,
            TableColumnLayout layout,
            ColumnDef col,
            ColumnRuleConfig rule,
            double defaultEdgeCaseRate,
            LocalDateTime runReferenceTime,
            ColumnValueGenerator valueGenerator,
            HolidayCalendarBitset holidayCalendar
    ) {
        HolidayCalendarBitset cal = holidayCalendar != null ? holidayCalendar : HolidayCalendarBitset.EMPTY;
        int layoutIdx = layout.indexOf(col.name());
        GeneratorType type = (rule == null || rule.getType() == null) ? GeneratorType.AUTO : rule.getType();
        double nullRate = (col.nullable() && rule != null && rule.getNullRate() != null)
                ? Math.clamp(rule.getNullRate(), 0.0, 1.0)
                : 0.0;
        double edgeRate = (rule != null && rule.getEdgeCaseRate() != null)
                ? rule.getEdgeCaseRate()
                : defaultEdgeCaseRate;
        boolean edgeEligible = EdgeCaseValueGenerator.isEligible(type);

        if (valueGenerator.hasCustomStrategy(type)) {
            CompiledColumnPlan p = new CompiledColumnPlan(
                    col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.DELEGATE);
            p.holidayCalendar = cal;
            return p;
        }

        return switch (type) {
            case CONSTANT -> {
                CompiledColumnPlan p = new CompiledColumnPlan(
                        col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.CONSTANT);
                p.constantValue = DistributionSampler.coerceValue(rule.getConstantValue(), col, runReferenceTime);
                yield p;
            }
            case SEQUENCE -> {
                CompiledColumnPlan p = new CompiledColumnPlan(
                        col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.SEQUENCE);
                p.seqStart = rule.getStart() != null ? rule.getStart() : 1L;
                p.seqStep = rule.getStep() != null ? rule.getStep() : 1L;
                p.seqFormat = (rule.getFormat() != null && !rule.getFormat().isBlank()) ? rule.getFormat() : null;
                yield p;
            }
            case PATTERN -> {
                CompiledColumnPlan p = new CompiledColumnPlan(
                        col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.PATTERN);
                p.patternMask = rule.getMask() != null ? rule.getMask() : "########";
                LogicalType lt = col.logicalType();
                p.patternNeedsCoerce = lt != LogicalType.STRING && lt != LogicalType.CHAR && lt != LogicalType.CLOB;
                yield p;
            }
            case STRING -> {
                CompiledColumnPlan p = new CompiledColumnPlan(
                        col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.STRING);
                int colMax = col.effectiveMaxLength(32);
                p.stringMaxLen = rule.getMaxLength() != null ? Math.min(rule.getMaxLength(), colMax) : colMax;
                p.stringMinLen = rule.getMinLength() != null ? Math.min(rule.getMinLength(), p.stringMaxLen) : Math.min(4, p.stringMaxLen);
                p.stringCharset = resolveCharset(rule.getCharset());
                yield p;
            }
            case CODE_SET -> compileCodeSet(table, layout, col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, runReferenceTime);
            case RANGE -> compileRange(table, col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, runReferenceTime, cal);
            case COMPUTED -> compileComputed(col, layout, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible);
            case TIERED_BRACKET -> compileTieredBracket(col, layout, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible);
            case AUTO -> compileAuto(table, layout, col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, runReferenceTime);
            default -> {
                CompiledColumnPlan p = new CompiledColumnPlan(
                        col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.DELEGATE);
                p.holidayCalendar = cal;
                yield p;
            }
        };
    }

    private static CompiledColumnPlan compileCodeSet(
            TableDef table, TableColumnLayout layout, ColumnDef col, int layoutIdx,
            ColumnRuleConfig rule, GeneratorType type, double nullRate, double edgeRate,
            boolean edgeEligible, LocalDateTime runReferenceTime
    ) {
        List<ColumnRuleConfig.WeightedValue> values = rule.getValues();
        if (values == null || values.isEmpty()) {
            return compileAuto(table, layout, col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, runReferenceTime);
        }
        int n = values.size();
        int[] prefix = new int[n];
        Object[] coerced = new Object[n];
        int total = 0;
        for (int i = 0; i < n; i++) {
            ColumnRuleConfig.WeightedValue wv = values.get(i);
            total += Math.max(1, wv.getWeight());
            prefix[i] = total;
            coerced[i] = DistributionSampler.coerceValue(wv.getValue(), col, runReferenceTime);
        }
        CompiledColumnPlan p = new CompiledColumnPlan(
                col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.CODE_SET);
        p.codeSetPrefixWeights = prefix;
        p.codeSetTotalWeight = total;
        p.codeSetValues = coerced;
        return p;
    }

    private static CompiledColumnPlan compileRange(
            TableDef table, ColumnDef col, int layoutIdx, ColumnRuleConfig rule, GeneratorType type,
            double nullRate, double edgeRate, boolean edgeEligible, LocalDateTime runReferenceTime,
            HolidayCalendarBitset holidayCalendar
    ) {
        LogicalType lt = col.logicalType();
        if (lt == LogicalType.DATE || lt == LogicalType.TIMESTAMP) {
            if (DynamicDateParser.isDynamicBoundExpression(rule.getStartDate())
                    || DynamicDateParser.isDynamicBoundExpression(rule.getEndDate())) {
                CompiledColumnPlan p = new CompiledColumnPlan(
                        col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible,
                        CompiledColumnPlan.Mode.RANGE_DATE_DYNAMIC_BOUNDS);
                p.dynamicStartDateExpr = rule.getStartDate();
                p.dynamicEndDateExpr = rule.getEndDate();
                p.dateDistribution = rule.getDistribution();
                p.businessDaysOnly = Boolean.TRUE.equals(rule.getBusinessDaysOnly());
                p.holidayCalendar = holidayCalendar;
                return p;
            }
            boolean subDay = lt == LogicalType.TIMESTAMP
                    && (DynamicDateParser.hasTimePrecision(rule.getStartDate())
                    || DynamicDateParser.hasTimePrecision(rule.getEndDate()));
            if (subDay) {
                LocalDateTime startTs = (rule.getStartDate() != null && !rule.getStartDate().isBlank())
                        ? DynamicDateParser.parseDateTime(rule.getStartDate(), runReferenceTime, LocalTime.MIN)
                        : LocalDateTime.of(DistributionSampler.DEFAULT_START_DATE, LocalTime.MIN);
                LocalDateTime endTs = (rule.getEndDate() != null && !rule.getEndDate().isBlank())
                        ? DynamicDateParser.parseDateTime(rule.getEndDate(), runReferenceTime, LocalTime.of(23, 59, 59))
                        : runReferenceTime;
                if (startTs.isAfter(endTs)) {
                    LocalDateTime tmp = startTs; startTs = endTs; endTs = tmp;
                }
                CompiledColumnPlan p = new CompiledColumnPlan(
                        col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.RANGE_TIMESTAMP_SUBDAY);
                p.tsStart = startTs;
                p.tsSpanSec = Math.max(1L, ChronoUnit.SECONDS.between(startTs, endTs) + 1L);
                return p;
            }
            LocalDate refDate = runReferenceTime.toLocalDate();
            LocalDate start = (rule.getStartDate() != null && !rule.getStartDate().isBlank())
                    ? DynamicDateParser.parseDate(rule.getStartDate(), refDate)
                    : DistributionSampler.DEFAULT_START_DATE;
            LocalDate end = (rule.getEndDate() != null && !rule.getEndDate().isBlank())
                    ? DynamicDateParser.parseDate(rule.getEndDate(), refDate)
                    : DistributionSampler.DEFAULT_END_DATE;
            if (start.isAfter(end)) {
                LocalDate tmp = start; start = end; end = tmp;
            }
            boolean bizDays = Boolean.TRUE.equals(rule.getBusinessDaysOnly());
            CompiledColumnPlan p = new CompiledColumnPlan(
                    col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.RANGE_DATE);
            p.dateStart = start;
            p.dateEnd = end;
            p.dateDistribution = rule.getDistribution();
            p.businessDaysOnly = bizDays;
            p.holidayCalendar = holidayCalendar;
            if ("SEASONAL".equalsIgnoreCase(rule.getDistribution())) {
                p.seasonalDist = DistributionSampler.getOrBuildSeasonal(
                        start, end, rule.getSeasonalPattern(), bizDays, refDate, holidayCalendar);
            }
            return p;
        }

        List<CheckConstraintDef> checks = table.checkConstraintsForColumn(col.name());
        BigDecimal min = DistributionSampler.effectiveMin(checks, rule, BigDecimal.ZERO);
        BigDecimal max = DistributionSampler.effectiveMax(checks, rule, BigDecimal.valueOf(10000));
        if (min.compareTo(max) > 0) {
            BigDecimal tmp = min; min = max; max = tmp;
        }
        return buildNumericRangePlan(col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, min, max);
    }

    private static CompiledColumnPlan buildNumericRangePlan(
            ColumnDef col, int layoutIdx, ColumnRuleConfig rule, GeneratorType type,
            double nullRate, double edgeRate, boolean edgeEligible, BigDecimal min, BigDecimal max
    ) {
        double minD = min.doubleValue();
        double maxD = max.doubleValue();
        CompiledColumnPlan p = new CompiledColumnPlan(
                col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.RANGE_NUMERIC);
        p.rangeMin = min;
        p.rangeMax = max;
        p.rangeMinD = minD;
        p.rangeDist = (minD < maxD) ? DistributionFactory.fromRule(rule, minD, maxD) : null;
        p.decimalScale = DistributionSampler.resolveScale(col, rule);
        return p;
    }

    private static CompiledColumnPlan compileComputed(
            ColumnDef col, TableColumnLayout layout, int layoutIdx, ColumnRuleConfig rule,
            GeneratorType type, double nullRate, double edgeRate, boolean edgeEligible
    ) {
        String expr = rule.getExpression();
        if (expr == null || expr.isBlank()) {
            return new CompiledColumnPlan(
                    col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.CONSTANT);
        }
        FastSpelCompiler.FastEvaluator fast = FastSpelCompiler.tryCompileForLayout(expr, layout);
        if (fast == null) {
            return new CompiledColumnPlan(
                    col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.DELEGATE);
        }
        CompiledColumnPlan p = new CompiledColumnPlan(
                col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.COMPUTED_FAST);
        p.fastComputed = fast;
        return p;
    }

    private static CompiledColumnPlan compileTieredBracket(
            ColumnDef col, TableColumnLayout layout, int layoutIdx, ColumnRuleConfig rule,
            GeneratorType type, double nullRate, double edgeRate, boolean edgeEligible
    ) {
        List<ColumnRuleConfig.BracketTier> raw = rule.getBrackets();
        if (raw == null || raw.isEmpty()) {
            CompiledColumnPlan p = new CompiledColumnPlan(
                    col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.CONSTANT);
            p.constantValue = DistributionSampler.coerceValue(0, col, null);
            return p;
        }
        List<ColumnRuleConfig.BracketTier> sorted = new ArrayList<>(raw);
        sorted.sort(Comparator.comparing(
                t -> t != null && t.getUpTo() != null ? t.getUpTo() : BigDecimal.valueOf(Double.MAX_VALUE)));
        int n = sorted.size();
        double[] upTo = new double[n];
        double[] rate = new double[n];
        double[] flatFee = new double[n];
        for (int i = 0; i < n; i++) {
            ColumnRuleConfig.BracketTier bt = sorted.get(i);
            upTo[i] = (bt != null && bt.getUpTo() != null) ? bt.getUpTo().doubleValue() : Double.POSITIVE_INFINITY;
            rate[i] = (bt != null && bt.getRate() != null) ? bt.getRate().doubleValue() : 0.0;
            flatFee[i] = (bt != null && bt.getFlatFee() != null) ? bt.getFlatFee().doubleValue() : 0.0;
        }
        CompiledColumnPlan p = new CompiledColumnPlan(
                col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.TIERED_BRACKET);
        p.tieredInputColName = rule.getInputColumn();
        p.tieredInputColIdx = rule.getInputColumn() != null ? layout.indexOf(rule.getInputColumn()) : -1;
        p.bracketUpTo = upTo;
        p.bracketRate = rate;
        p.bracketFlatFee = flatFee;
        p.decimalScale = DistributionSampler.resolveScale(col, rule);
        return p;
    }

    private static CompiledColumnPlan compileAuto(
            TableDef table, TableColumnLayout layout, ColumnDef col, int layoutIdx,
            ColumnRuleConfig rule, GeneratorType type, double nullRate, double edgeRate,
            boolean edgeEligible, LocalDateTime runReferenceTime
    ) {
        List<CheckConstraintDef> checks = table.checkConstraintsForColumn(col.name());
        BigDecimal mergedMin = null;
        BigDecimal mergedMax = null;
        for (int i = 0; i < checks.size(); i++) {
            CheckConstraintDef ck = checks.get(i);
            if (ck.hasAllowedValues()) {
                List<String> allowed = ck.allowedValues();
                Object[] coerced = new Object[allowed.size()];
                for (int j = 0; j < allowed.size(); j++) {
                    coerced[j] = DistributionSampler.coerceValue(allowed.get(j), col, runReferenceTime);
                }
                CompiledColumnPlan p = new CompiledColumnPlan(
                        col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.AUTO_CHECK_IN);
                p.codeSetTotalWeight = coerced.length;
                p.codeSetValues = coerced;
                return p;
            }
            if (ck.hasColumnComparison()) {
                CompiledColumnPlan p = new CompiledColumnPlan(
                        col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.AUTO_CHECK_COL_CMP);
                p.comparedColIdx = layout.indexOf(ck.comparedColumn());
                p.comparedColName = ck.comparedColumn();
                p.comparisonOp = ck.comparisonOp();
                return p;
            }
            if (ck.hasNumericRange()) {
                if (ck.minValue() != null) mergedMin = mergedMin == null ? ck.minValue() : mergedMin.max(ck.minValue());
                if (ck.maxValue() != null) mergedMax = mergedMax == null ? ck.maxValue() : mergedMax.min(ck.maxValue());
            }
        }
        LogicalType lt = col.logicalType();
        if ((mergedMin != null || mergedMax != null) && (lt == LogicalType.INTEGER
                || lt == LogicalType.BIGINT || lt == LogicalType.DECIMAL || lt == LogicalType.DOUBLE)) {
            BigDecimal typeCap = maxRepresentableMagnitude(col);
            BigDecimal defaultSpan = BigDecimal.valueOf(10_000);
            BigDecimal effMin;
            BigDecimal effMax;
            if (mergedMin != null && mergedMax != null) {
                effMin = mergedMin;
                effMax = mergedMax.max(mergedMin);
            } else if (mergedMin != null) {
                effMin = mergedMin;
                effMax = mergedMin.add(defaultSpan).min(typeCap).max(mergedMin);
            } else {
                effMax = mergedMax.min(typeCap);
                effMin = effMax.compareTo(BigDecimal.ZERO) >= 0
                        ? BigDecimal.ZERO
                        : effMax.subtract(defaultSpan).max(typeCap.negate());
            }
            ColumnRuleConfig syntheticRange = new ColumnRuleConfig();
            syntheticRange.setType(GeneratorType.RANGE);
            syntheticRange.setMin(effMin);
            syntheticRange.setMax(effMax);
            return buildNumericRangePlan(col, layoutIdx, syntheticRange, type, nullRate, edgeRate, edgeEligible, effMin, effMax);
        }

        if (lt == LogicalType.STRING || lt == LogicalType.CHAR) {
            CompiledColumnPlan.AutoHeuristic h = resolveHeuristic(col.name());
            if (h != null) {
                CompiledColumnPlan p = new CompiledColumnPlan(
                        col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.AUTO_HEURISTIC);
                p.autoHeuristic = h;
                return p;
            }
        }

        CompiledColumnPlan p = new CompiledColumnPlan(
                col, layoutIdx, rule, type, nullRate, edgeRate, edgeEligible, CompiledColumnPlan.Mode.AUTO_FALLBACK);
        p.decimalScale = DistributionSampler.resolveScale(col, null);
        int maxIntDigits = (col.precision() != null) ? Math.max(1, Math.min(6, col.precision() - p.decimalScale)) : 4;
        p.autoMaxWhole = (long) Math.pow(10, maxIntDigits) - 1;
        p.autoCharLen = lt == LogicalType.CHAR
                ? Math.max(1, Math.min(col.effectiveMaxLength(4), 16))
                : Math.max(1, Math.min(Math.min(col.effectiveMaxLength(20), 24), 8));
        return p;
    }

    private static CompiledColumnPlan.AutoHeuristic resolveHeuristic(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        if (upper.contains("EMAIL")) return CompiledColumnPlan.AutoHeuristic.EMAIL;
        if (upper.equals("FIRST_NAME") || upper.equals("FIRSTNAME")) return CompiledColumnPlan.AutoHeuristic.FIRST_NAME;
        if (upper.equals("LAST_NAME") || upper.equals("LASTNAME")) return CompiledColumnPlan.AutoHeuristic.LAST_NAME;
        if (upper.equals("FULL_NAME") || upper.equals("FULLNAME")) return CompiledColumnPlan.AutoHeuristic.FULL_NAME;
        if (upper.contains("CITY")) return CompiledColumnPlan.AutoHeuristic.CITY;
        if (upper.equals("STATE") || upper.equals("STATE_CODE") || upper.equals("STATECODE")) return CompiledColumnPlan.AutoHeuristic.STATE;
        if (upper.contains("ZIP") || upper.contains("POSTAL")) return CompiledColumnPlan.AutoHeuristic.ZIP;
        if (upper.contains("PHONE")) return CompiledColumnPlan.AutoHeuristic.PHONE;
        return null;
    }

    private static String resolveCharset(String charset) {
        if (charset == null) return CompiledColumnPlan.ALPHANUM;
        return switch (charset.trim().toUpperCase(Locale.ROOT)) {
            case "ALPHA" -> CompiledColumnPlan.ALPHA;
            case "UPPERCASE", "UPPER" -> CompiledColumnPlan.UPPER;
            case "LOWERCASE", "LOWER" -> CompiledColumnPlan.LOWER;
            case "NUMERIC", "DIGITS" -> CompiledColumnPlan.DIGITS;
            case "ALPHANUMERIC_UPPER" -> CompiledColumnPlan.ALPHANUM_UPPER;
            default -> CompiledColumnPlan.ALPHANUM;
        };
    }

    private static BigDecimal maxRepresentableMagnitude(ColumnDef column) {
        return switch (column.logicalType()) {
            case INTEGER -> BigDecimal.valueOf(Integer.MAX_VALUE);
            case BIGINT -> BigDecimal.valueOf(1_000_000_000_000L);
            case DECIMAL -> {
                int scale = DistributionSampler.resolveScale(column, null);
                int intDigits = column.precision() != null ? Math.max(1, Math.min(12, column.precision() - scale)) : 9;
                BigDecimal power = BigDecimal.TEN.pow(intDigits);
                BigDecimal step = scale > 0 ? BigDecimal.ONE.movePointLeft(scale) : BigDecimal.ONE;
                yield power.subtract(step);
            }
            default -> BigDecimal.valueOf(1_000_000_000L);
        };
    }
}
