package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.HolidayCalendarBitset;
import net.datafaker.Faker;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Deterministic column value generator dispatching to extensible {@link ValueGeneratorStrategy}
 * implementations registered per {@link GeneratorType}.
 */
public final class ColumnValueGenerator {

    private static final String DIGITS = "0123456789";
    private static final String UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final String LOWER = "abcdefghijklmnopqrstuvwxyz";
    private static final String ALPHA = UPPER + LOWER;
    private static final String ALPHANUM = ALPHA + DIGITS;
    private static final String ALPHANUM_UPPER = UPPER + DIGITS;

    private final SpelExpressionEvaluator spelEvaluator = SpelExpressionEvaluator.SHARED;
    private final Map<GeneratorType, ValueGeneratorStrategy> strategies = new EnumMap<>(GeneratorType.class);
    private final Set<GeneratorType> customStrategies = EnumSet.noneOf(GeneratorType.class);
    private final ThreadLocal<HolidayCalendarBitset> activeHolidayCalendar =
            ThreadLocal.withInitial(() -> HolidayCalendarBitset.EMPTY);

    public record GeneratedValue(Object value, boolean edgeCase) {}

    public ColumnValueGenerator() {
        registerDefaultStrategies();
    }

    /** Allows registering or overriding a strategy for a specific {@link GeneratorType}. */
    public void registerStrategy(GeneratorType type, ValueGeneratorStrategy strategy) {
        GeneratorType nonNullType = Objects.requireNonNull(type);
        strategies.put(nonNullType, Objects.requireNonNull(strategy));
        customStrategies.add(nonNullType);
    }

    boolean hasCustomStrategy(GeneratorType type) {
        return customStrategies.contains(type);
    }

    private void registerDefaultStrategies() {
        ValueGeneratorStrategy rangeStrategy = this::generateRange;

        strategies.put(GeneratorType.CONSTANT, ctx ->
                DistributionSampler.coerceValue(ctx.rule().getConstantValue(), ctx.column(), ctx.referenceDateTime()));
        strategies.put(GeneratorType.SEQUENCE, this::generateSequence);
        strategies.put(GeneratorType.PATTERN, this::generatePattern);
        strategies.put(GeneratorType.REGEX, this::generateRegex);
        strategies.put(GeneratorType.STRING, this::generateString);
        strategies.put(GeneratorType.CODE_SET, this::generateCodeSet);
        strategies.put(GeneratorType.RANGE, rangeStrategy);
        strategies.put(GeneratorType.RELATIVE_DATE, this::generateRelativeDate);
        strategies.put(GeneratorType.LEGACY_DATE, this::generateLegacyDate);
        strategies.put(GeneratorType.PAYLOAD, PayloadTemplateRenderer::render);
        strategies.put(GeneratorType.FAKER, this::generateFaker);
        strategies.put(GeneratorType.CONDITIONAL, this::generateConditional);
        strategies.put(GeneratorType.WEIGHTED_MIX, this::generateWeightedMix);
        strategies.put(GeneratorType.COMPUTED, this::generateComputed);
        strategies.put(GeneratorType.TIERED_BRACKET, this::generateTieredBracket);
        strategies.put(GeneratorType.CUSTOM, AutoValueGenerator::generateCustom);
        strategies.put(GeneratorType.AUTO, ctx -> AutoValueGenerator.generate(ctx, rangeStrategy));
    }

    public GeneratedValue generate(
            TableDef table,
            ColumnDef column,
            ColumnRuleConfig rule,
            long rowIndex,
            RandomGenerator rng,
            Faker faker,
            Map<String, Object> currentRow,
            double defaultEdgeCaseRate
    ) {
        return generate(table, column, rule, rowIndex, rng, faker, currentRow, defaultEdgeCaseRate,
                LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS));
    }

    public GeneratedValue generate(
            TableDef table,
            ColumnDef column,
            ColumnRuleConfig rule,
            long rowIndex,
            RandomGenerator rng,
            Faker faker,
            Map<String, Object> currentRow,
            double defaultEdgeCaseRate,
            LocalDateTime referenceDateTime
    ) {
        return generate(table, column, rule, rowIndex, rng, faker, currentRow, defaultEdgeCaseRate,
                referenceDateTime, ParentContext.EMPTY, false);
    }

    public GeneratedValue generate(
            TableDef table,
            ColumnDef column,
            ColumnRuleConfig rule,
            long rowIndex,
            RandomGenerator rng,
            Faker faker,
            Map<String, Object> currentRow,
            double defaultEdgeCaseRate,
            LocalDateTime referenceDateTime,
            ParentContext parentContext,
            boolean forceNonNull
    ) {
        return generate(table, column, rule, rowIndex, rng, faker, currentRow, defaultEdgeCaseRate,
                referenceDateTime, parentContext, forceNonNull, HolidayCalendarBitset.EMPTY);
    }

    GeneratedValue generate(
            TableDef table,
            ColumnDef column,
            ColumnRuleConfig rule,
            long rowIndex,
            RandomGenerator rng,
            Faker faker,
            Map<String, Object> currentRow,
            double defaultEdgeCaseRate,
            LocalDateTime referenceDateTime,
            ParentContext parentContext,
            boolean forceNonNull,
            HolidayCalendarBitset holidayCalendar
    ) {
        HolidayCalendarBitset prevCal = activeHolidayCalendar.get();
        HolidayCalendarBitset nextCal = holidayCalendar != null ? holidayCalendar : prevCal;
        activeHolidayCalendar.set(nextCal);
        try {
            LocalDateTime refTime = referenceDateTime != null
                    ? referenceDateTime
                    : LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
            ParentContext pCtx = parentContext != null ? parentContext : ParentContext.EMPTY;

            // 1. Nullability check (skipped when forceNonNull e.g. winning XOR exclusive-group branch)
            double nullRate = forceNonNull ? 0.0 : resolveNullRate(column, rule);
            if (column.nullable() && nullRate > 0.0 && rng.nextDouble() < nullRate) {
                return new GeneratedValue(null, false);
            }

            // 2. Edge-case / boundary injection check
            double edgeRate = (rule != null && rule.getEdgeCaseRate() != null)
                    ? rule.getEdgeCaseRate()
                    : defaultEdgeCaseRate;
            GeneratorType type = (rule == null || rule.getType() == null) ? GeneratorType.AUTO : rule.getType();
            if (type == GeneratorType.AUTO && rule != null
                    && rule.getCustomRuleType() != null && !rule.getCustomRuleType().isBlank()) {
                type = GeneratorType.CUSTOM;
            }

            if (edgeRate > 0.0 && EdgeCaseValueGenerator.isEligible(type) && rng.nextDouble() < edgeRate) {
                Object boundary = EdgeCaseValueGenerator.generate(table, column, rule, rng);
                if (boundary != null) {
                    return new GeneratedValue(boundary, true);
                }
            }

            // 3. Dispatch registered Strategy
            ValueGenerationContext ctx = new ValueGenerationContext(
                    table, column, rule, rowIndex, rng, faker, currentRow, defaultEdgeCaseRate, refTime, pCtx);
            ValueGeneratorStrategy strategy = strategies.getOrDefault(type, strategies.get(GeneratorType.AUTO));
            return new GeneratedValue(strategy.generate(ctx), false);
        } finally {
            activeHolidayCalendar.set(prevCal);
        }
    }

    private double resolveNullRate(ColumnDef column, ColumnRuleConfig rule) {
        if (!column.nullable()) return 0.0;
        if (rule != null && rule.getNullRate() != null) {
            return Math.clamp(rule.getNullRate(), 0.0, 1.0);
        }
        return 0.0;
    }

    private Object generateSequence(ValueGenerationContext ctx) {
        var rule = ctx.rule();
        var column = ctx.column();
        long start = rule.getStart() != null ? rule.getStart() : 1L;
        long step = rule.getStep() != null ? rule.getStep() : 1L;
        long val = start + (ctx.rowIndex() * step);

        if (rule.getFormat() != null && !rule.getFormat().isBlank()) {
            return DistributionSampler.fitLength(String.format(Locale.ROOT, rule.getFormat(), val), column);
        }
        return switch (column.logicalType()) {
            case INTEGER -> (int) val;
            case BIGINT -> val;
            case DECIMAL -> BigDecimal.valueOf(val);
            default -> DistributionSampler.fitLength(Long.toString(val), column);
        };
    }

    private Object generatePattern(ValueGenerationContext ctx) {
        String mask = ctx.rule().getMask() != null ? ctx.rule().getMask() : "########";
        RandomGenerator rng = ctx.rng();
        StringBuilder sb = new StringBuilder(mask.length());
        for (int i = 0; i < mask.length(); i++) {
            char ch = mask.charAt(i);
            switch (ch) {
                case '#' -> sb.append(DIGITS.charAt(rng.nextInt(DIGITS.length())));
                case '?' -> sb.append(UPPER.charAt(rng.nextInt(UPPER.length())));
                case 'a' -> sb.append(LOWER.charAt(rng.nextInt(LOWER.length())));
                case '*' -> sb.append(ALPHANUM_UPPER.charAt(rng.nextInt(ALPHANUM_UPPER.length())));
                default -> sb.append(ch);
            }
        }
        return DistributionSampler.coerceValue(DistributionSampler.fitLength(sb.toString(), ctx.column()), ctx.column());
    }

    private Object generateRegex(ValueGenerationContext ctx) {
        String regex = ctx.rule().getRegex() != null ? ctx.rule().getRegex() : "[A-Z]{3}[0-9]{5}";
        String value = ctx.faker().regexify(regex);
        return DistributionSampler.coerceValue(DistributionSampler.fitLength(value, ctx.column()), ctx.column());
    }

    private Object generateString(ValueGenerationContext ctx) {
        var column = ctx.column();
        var rule = ctx.rule();
        int colMax = column.effectiveMaxLength(32);
        int maxLen = rule.getMaxLength() != null ? Math.min(rule.getMaxLength(), colMax) : colMax;
        int minLen = rule.getMinLength() != null ? Math.min(rule.getMinLength(), maxLen) : Math.min(4, maxLen);
        int len = (minLen >= maxLen) ? maxLen : ctx.rng().nextInt(minLen, maxLen + 1);
        return DistributionSampler.randomChars(resolveCharset(rule.getCharset()), len, ctx.rng());
    }

    private Object generateCodeSet(ValueGenerationContext ctx) {
        List<ColumnRuleConfig.WeightedValue> values = ctx.rule().getValues();
        if (values == null || values.isEmpty()) {
            return strategies.get(GeneratorType.AUTO).generate(ctx);
        }
        int totalWeight = 0;
        for (ColumnRuleConfig.WeightedValue wv : values) {
            totalWeight += Math.max(1, wv.getWeight());
        }
        int roll = ctx.rng().nextInt(totalWeight);
        int acc = 0;
        String picked = values.getFirst().getValue();
        for (ColumnRuleConfig.WeightedValue wv : values) {
            acc += Math.max(1, wv.getWeight());
            if (roll < acc) {
                picked = wv.getValue();
                break;
            }
        }
        return DistributionSampler.coerceValue(picked, ctx.column());
    }

    private Object generateRange(ValueGenerationContext ctx) {
        var column = ctx.column();
        var rule = ctx.rule();
        var rng = ctx.rng();
        var refTime = ctx.referenceDateTime();

        if (column.logicalType() == LogicalType.DATE || column.logicalType() == LogicalType.TIMESTAMP) {
            HolidayCalendarBitset cal = activeHolidayCalendar.get();
            boolean hasDynamicBound = DynamicDateParser.isDynamicBoundExpression(rule.getStartDate())
                    || DynamicDateParser.isDynamicBoundExpression(rule.getEndDate());
            boolean subDay = column.logicalType() == LogicalType.TIMESTAMP
                    && !hasDynamicBound
                    && (DynamicDateParser.hasTimePrecision(rule.getStartDate())
                    || DynamicDateParser.hasTimePrecision(rule.getEndDate()));
            if (subDay) {
                LocalDateTime startTs = (rule.getStartDate() != null && !rule.getStartDate().isBlank())
                        ? DynamicDateParser.parseDateTime(rule.getStartDate(), refTime, LocalTime.MIN)
                        : LocalDateTime.of(DistributionSampler.DEFAULT_START_DATE, LocalTime.MIN);
                LocalDateTime endTs = (rule.getEndDate() != null && !rule.getEndDate().isBlank())
                        ? DynamicDateParser.parseDateTime(rule.getEndDate(), refTime, LocalTime.of(23, 59, 59))
                        : refTime;
                if (startTs.isAfter(endTs)) {
                    LocalDateTime tmp = startTs; startTs = endTs; endTs = tmp;
                }
                long spanSec = Math.max(1L, ChronoUnit.SECONDS.between(startTs, endTs) + 1L);
                return startTs.plusSeconds(rng.nextLong(spanSec));
            }
            LocalDate refDate = refTime.toLocalDate();
            LocalDate start = resolveDateBound(rule.getStartDate(), ctx, refDate, DistributionSampler.DEFAULT_START_DATE, false);
            LocalDate openFallback = start.isAfter(DistributionSampler.DEFAULT_END_DATE)
                    ? start
                    : (refDate.isAfter(DistributionSampler.DEFAULT_END_DATE) ? refDate : DistributionSampler.DEFAULT_END_DATE);
            LocalDate end = resolveDateBound(rule.getEndDate(), ctx, refDate, openFallback, true);
            if (start.isAfter(end)) {
                end = start;
            }
            if (column.logicalType() == LogicalType.TIMESTAMP) {
                return DistributionSampler.sampleDateTimeInRange(
                        start, end, rule.getDistribution(), rule, Boolean.TRUE.equals(rule.getBusinessDaysOnly()), refDate, cal, rng);
            }
            return DistributionSampler.sampleDateInRange(
                    start, end, rule.getDistribution(), rule, Boolean.TRUE.equals(rule.getBusinessDaysOnly()), refDate, cal, rng);
        }

        List<CheckConstraintDef> checks = ctx.table() != null ? ctx.table().checkConstraintsForColumn(column.name()) : List.of();
        BigDecimal min = DistributionSampler.effectiveMin(checks, rule, BigDecimal.ZERO);
        BigDecimal max = DistributionSampler.effectiveMax(checks, rule, BigDecimal.valueOf(10000));
        if (min.compareTo(max) > 0) {
            BigDecimal tmp = min; min = max; max = tmp;
        }

        double sampled = DistributionSampler.sampleNumericInRange(min.doubleValue(), max.doubleValue(), rule, rng);

        return switch (column.logicalType()) {
            case INTEGER -> (int) Math.round(sampled);
            case BIGINT -> Math.round(sampled);
            case DOUBLE -> sampled;
            case DECIMAL -> {
                int scale = DistributionSampler.resolveScale(column, rule);
                BigDecimal val = BigDecimal.valueOf(sampled);
                if (val.compareTo(min) < 0) val = min;
                if (val.compareTo(max) > 0) val = max;
                yield val.setScale(scale, RoundingMode.HALF_UP);
            }
            default -> DistributionSampler.fitLength(Long.toString(Math.round(sampled)), column);
        };
    }

    private Object generateRelativeDate(ValueGenerationContext ctx) {
        var rule = ctx.rule();
        var rng = ctx.rng();
        LocalDate baseDate = DistributionSampler.DEFAULT_START_DATE;
        if (rule.getAfterColumn() != null) {
            Object baseVal = ctx.lookupRowValue(rule.getAfterColumn());
            if (baseVal instanceof LocalDate ld) {
                baseDate = ld;
            } else if (baseVal instanceof LocalDateTime ldt) {
                baseDate = ldt.toLocalDate();
            } else if (baseVal instanceof String s && s.length() >= 10) {
                try { baseDate = LocalDate.parse(s.substring(0, 10)); } catch (Exception ignored) {}
            }
        }
        int minDays = rule.getMinDays() != null ? rule.getMinDays() : 1;
        int maxDays = rule.getMaxDays() != null ? Math.max(minDays, rule.getMaxDays()) : minDays + 30;
        int gapDays = dev.sdg.core.stats.DistributionFactory.sampleDayGap(
                minDays, maxDays, rule.getDistribution(),
                rule.getMedian() != null ? rule.getMedian().doubleValue() : null,
                rule.getP90() != null ? rule.getP90().doubleValue() : null,
                rng
        );
        LocalDate result = baseDate.plusDays(gapDays);
        if (Boolean.TRUE.equals(rule.getBusinessDaysOnly())) {
            HolidayCalendarBitset cal = activeHolidayCalendar.get();
            if (cal != null && !cal.isEmpty()) {
                result = cal.snapForwardToBusinessDay(result);
            } else {
                while (result.getDayOfWeek() == DayOfWeek.SATURDAY || result.getDayOfWeek() == DayOfWeek.SUNDAY) {
                    result = result.plusDays(1);
                }
            }
        }
        if (ctx.column().logicalType() == LogicalType.TIMESTAMP) {
            return LocalDateTime.of(result, LocalTime.of(rng.nextInt(24), rng.nextInt(60), rng.nextInt(60)));
        }
        return result;
    }

    private Object generateLegacyDate(ValueGenerationContext ctx) {
        var rule = ctx.rule();
        var column = ctx.column();
        LocalDate refDate = ctx.referenceDateTime().toLocalDate();
        LocalDate start = resolveDateBound(rule.getStartDate(), ctx, refDate, DistributionSampler.DEFAULT_START_DATE, false);
        LocalDate end = resolveDateBound(rule.getEndDate(), ctx, refDate, DistributionSampler.DEFAULT_END_DATE, true);
        if (start.isAfter(end)) {
            LocalDate tmp = start; start = end; end = tmp;
        }
        LocalDate date = DistributionSampler.sampleDateInRange(
                start, end, rule.getDistribution(), rule, Boolean.TRUE.equals(rule.getBusinessDaysOnly()),
                refDate, activeHolidayCalendar.get(), ctx.rng());
        String pattern = (rule.getFormat() != null && !rule.getFormat().isBlank()) ? rule.getFormat() : "yyyyMMdd";
        String formatted = DateTimeFormatter.ofPattern(pattern).format(date);

        boolean asNumber = Boolean.TRUE.equals(rule.getAsNumber())
                || column.logicalType() == LogicalType.INTEGER
                || column.logicalType() == LogicalType.BIGINT
                || column.logicalType() == LogicalType.DECIMAL;
        if (asNumber) {
            return switch (column.logicalType()) {
                case INTEGER -> Integer.parseInt(formatted);
                case BIGINT -> Long.parseLong(formatted);
                case DECIMAL -> new BigDecimal(formatted);
                default -> Integer.parseInt(formatted);
            };
        }
        return DistributionSampler.fitLength(formatted, column);
    }

    private Object generateFaker(ValueGenerationContext ctx) {
        String val = FakerProviderRegistry.generate(ctx.rule().getProvider(), ctx.faker(), ctx.rng());
        return DistributionSampler.coerceValue(DistributionSampler.fitLength(val, ctx.column()), ctx.column());
    }

    private Object generateConditional(ValueGenerationContext ctx) {
        var rule = ctx.rule();
        ColumnRuleConfig branch = null;
        boolean matched = false;

        if (rule.getCases() != null && !rule.getCases().isEmpty()) {
            for (ColumnRuleConfig.ConditionalBranch c : rule.getCases()) {
                if (c == null) continue;
                if (c.getWhen() != null && !c.getWhen().isBlank()
                        && spelEvaluator.evaluateBoolean(c.getWhen(), ctx.currentRow(), ctx.parentContext())) {
                    branch = c.getThenRule();
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                branch = rule.getElseRule();
            }
        } else {
            if (rule.getWhen() != null && !rule.getWhen().isBlank()) {
                matched = spelEvaluator.evaluateBoolean(rule.getWhen(), ctx.currentRow(), ctx.parentContext());
            }
            branch = matched ? rule.getThenRule() : rule.getElseRule();
        }

        if (branch == null) {
            return ctx.column().nullable() ? null : strategies.get(GeneratorType.AUTO).generate(ctx);
        }
        return generate(
                ctx.table(), ctx.column(), branch, ctx.rowIndex(),
                ctx.rng(), ctx.faker(), ctx.currentRow(), ctx.defaultEdgeCaseRate(),
                ctx.referenceDateTime(), ctx.parentContext(), false, activeHolidayCalendar.get()
        ).value();
    }

    private Object generateWeightedMix(ValueGenerationContext ctx) {
        List<ColumnRuleConfig.WeightedVariant> variants = ctx.rule().getVariants();
        if (variants == null || variants.isEmpty()) {
            return strategies.get(GeneratorType.AUTO).generate(ctx);
        }
        int totalWeight = 0;
        for (ColumnRuleConfig.WeightedVariant v : variants) {
            if (v != null) totalWeight += v.getWeight();
        }
        if (totalWeight <= 0) {
            return strategies.get(GeneratorType.AUTO).generate(ctx);
        }
        int pick = ctx.rng().nextInt(totalWeight);
        int running = 0;
        ColumnRuleConfig chosenRule = null;
        for (ColumnRuleConfig.WeightedVariant v : variants) {
            if (v == null) continue;
            running += v.getWeight();
            if (pick < running) {
                chosenRule = v.getRule();
                break;
            }
        }
        if (chosenRule == null) {
            return ctx.column().nullable() ? null : strategies.get(GeneratorType.AUTO).generate(ctx);
        }
        return generate(
                ctx.table(), ctx.column(), chosenRule, ctx.rowIndex(),
                ctx.rng(), ctx.faker(), ctx.currentRow(), ctx.defaultEdgeCaseRate(),
                ctx.referenceDateTime(), ctx.parentContext(), false, activeHolidayCalendar.get()
        ).value();
    }

    private Object generateComputed(ValueGenerationContext ctx) {
        if (ctx.rule().getExpression() == null || ctx.rule().getExpression().isBlank()) {
            return null;
        }
        Object result = spelEvaluator.evaluate(ctx.rule().getExpression(), ctx.currentRow(), ctx.parentContext());
        return DistributionSampler.coerceValue(result, ctx.column(), ctx.referenceDateTime());
    }

    private Object generateTieredBracket(ValueGenerationContext ctx) {
        ColumnRuleConfig rule = ctx.rule();
        List<ColumnRuleConfig.BracketTier> brackets = rule.getBrackets();
        if (brackets == null || brackets.isEmpty()) {
            return DistributionSampler.coerceValue(0, ctx.column(), ctx.referenceDateTime());
        }
        Object rawIn = rule.getInputColumn() != null ? ctx.lookupRowValue(rule.getInputColumn()) : null;
        double x = 0.0;
        if (rawIn instanceof Number n) {
            x = n.doubleValue();
        } else if (rawIn != null) {
            try { x = Double.parseDouble(rawIn.toString().trim()); } catch (NumberFormatException ignored) {}
        }
        List<ColumnRuleConfig.BracketTier> sorted = new ArrayList<>(brackets);
        sorted.sort(Comparator.comparing(
                t -> t != null && t.getUpTo() != null ? t.getUpTo() : BigDecimal.valueOf(Double.MAX_VALUE)));
        double[] upTo = new double[sorted.size()];
        double[] rate = new double[sorted.size()];
        double[] flatFee = new double[sorted.size()];
        for (int i = 0; i < sorted.size(); i++) {
            ColumnRuleConfig.BracketTier bt = sorted.get(i);
            upTo[i] = (bt != null && bt.getUpTo() != null) ? bt.getUpTo().doubleValue() : Double.POSITIVE_INFINITY;
            rate[i] = (bt != null && bt.getRate() != null) ? bt.getRate().doubleValue() : 0.0;
            flatFee[i] = (bt != null && bt.getFlatFee() != null) ? bt.getFlatFee().doubleValue() : 0.0;
        }
        double total = CompiledColumnPlan.computeTieredBracket(x, upTo, rate, flatFee);
        int scale = DistributionSampler.resolveScale(ctx.column(), rule);
        return DistributionSampler.coerceValue(
                BigDecimal.valueOf(total).setScale(scale, RoundingMode.HALF_UP),
                ctx.column(),
                ctx.referenceDateTime());
    }

    private LocalDate resolveDateBound(
            String expr, ValueGenerationContext ctx, LocalDate refDate, LocalDate fallback, boolean clampOpenEnd
    ) {
        if (expr == null || expr.isBlank()) return fallback;
        LocalDate resolved = DynamicDateParser.evaluateDateExpression(expr, ctx.currentRow(), ctx.parentContext(), refDate);
        if (resolved == null) return fallback;
        if (clampOpenEnd && !resolved.isBefore(LocalDate.of(9999, 12, 31))) return fallback;
        return resolved;
    }

    private static String resolveCharset(String charset) {
        if (charset == null) return ALPHANUM;
        return switch (charset.trim().toUpperCase(Locale.ROOT)) {
            case "ALPHA" -> ALPHA;
            case "UPPERCASE", "UPPER" -> UPPER;
            case "LOWERCASE", "LOWER" -> LOWER;
            case "NUMERIC", "DIGITS" -> DIGITS;
            case "ALPHANUMERIC_UPPER" -> ALPHANUM_UPPER;
            default -> ALPHANUM;
        };
    }
}
