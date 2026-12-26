package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.config.SeasonalPatternConfig;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.HolidayCalendarBitset;
import dev.sdg.core.stats.SeasonalTemporalDistribution;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.random.RandomGenerator;

/**
 * Statistical distribution sampling, business-day calendar snapping, checksum generators,
 * type coercion, and constraint-bound helpers shared across column value strategies.
 */
public final class DistributionSampler {

    static final LocalDate DEFAULT_START_DATE = LocalDate.of(2020, 1, 1);
    static final LocalDate DEFAULT_END_DATE = LocalDate.of(2026, 12, 31);

    private static final java.util.Map<String, SeasonalTemporalDistribution> SEASONAL_CACHE =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, SeasonalTemporalDistribution> eldest) {
                    return size() > 64;
                }
            });

    private DistributionSampler() {}

    static SeasonalTemporalDistribution getOrBuildSeasonal(
            LocalDate start, LocalDate end, SeasonalPatternConfig cfg, boolean businessDaysOnly, LocalDate refDate
    ) {
        return getOrBuildSeasonal(start, end, cfg, businessDaysOnly, refDate, HolidayCalendarBitset.EMPTY);
    }

    static SeasonalTemporalDistribution getOrBuildSeasonal(
            LocalDate start, LocalDate end, SeasonalPatternConfig cfg, boolean businessDaysOnly,
            LocalDate refDate, HolidayCalendarBitset holidays
    ) {
        HolidayCalendarBitset cal = holidays != null ? holidays : HolidayCalendarBitset.EMPTY;
        String key = buildSeasonalKey(start, end, cfg, businessDaysOnly, refDate, cal.fingerprint());
        SeasonalTemporalDistribution cached = SEASONAL_CACHE.get(key);
        if (cached != null) return cached;
        SeasonalTemporalDistribution built = SeasonalTemporalDistribution.create(start, end, cfg, businessDaysOnly, refDate, cal);
        SEASONAL_CACHE.put(key, built);
        return built;
    }

    private static String buildSeasonalKey(
            LocalDate start, LocalDate end, SeasonalPatternConfig cfg, boolean businessDaysOnly,
            LocalDate refDate, long holidayFingerprint
    ) {
        StringBuilder sb = new StringBuilder(144);
        sb.append(start).append('|').append(end).append('|').append(businessDaysOnly)
                .append('|').append(refDate).append('|').append(holidayFingerprint);
        if (cfg != null) {
            sb.append('|').append(cfg.getPreset())
              .append('|').append(cfg.getDayOfWeekWeights())
              .append('|').append(cfg.getHourOfDayWeights())
              .append('|').append(cfg.getMonthOfYearWeights())
              .append('|').append(cfg.getTrendPerYear())
              .append('|').append(cfg.getMonthEndBoost());
            for (SeasonalPatternConfig.AnomalyWindow aw : cfg.getAnomalyWindows()) {
                sb.append('|').append(aw.getStartDate()).append('~').append(aw.getEndDate()).append('x').append(aw.getMultiplier());
            }
        }
        return sb.toString();
    }

    public static double sampleNumericInRange(double min, double max, ColumnRuleConfig rule, RandomGenerator rng) {
        if (min >= max) return min;
        return DistributionFactory.fromRule(rule, min, max).sample(rng);
    }

    static LocalDate sampleDateInRange(
            LocalDate start,
            LocalDate end,
            String distribution,
            boolean businessDaysOnly,
            RandomGenerator rng
    ) {
        return sampleDateInRange(start, end, distribution, null, businessDaysOnly, LocalDate.now(), rng);
    }

    static LocalDate sampleDateInRange(
            LocalDate start,
            LocalDate end,
            String distribution,
            ColumnRuleConfig rule,
            boolean businessDaysOnly,
            LocalDate refDate,
            RandomGenerator rng
    ) {
        return sampleDateInRange(start, end, distribution, rule, businessDaysOnly, refDate, HolidayCalendarBitset.EMPTY, rng);
    }

    static LocalDate sampleDateInRange(
            LocalDate start,
            LocalDate end,
            String distribution,
            ColumnRuleConfig rule,
            boolean businessDaysOnly,
            LocalDate refDate,
            HolidayCalendarBitset holidays,
            RandomGenerator rng
    ) {
        HolidayCalendarBitset cal = holidays != null ? holidays : HolidayCalendarBitset.EMPTY;
        if ("SEASONAL".equalsIgnoreCase(distribution)) {
            return getOrBuildSeasonal(start, end, rule != null ? rule.getSeasonalPattern() : null, businessDaysOnly, refDate, cal)
                    .sampleDate(rng);
        }
        long span = Math.max(1L, ChronoUnit.DAYS.between(start, end) + 1L);
        long offset;
        if ("RECENT_WEIGHTED".equalsIgnoreCase(distribution) && span > 1) {
            double u = Math.max(1e-9, rng.nextDouble());
            double backFrac = Math.min(1.0, -Math.log(u) / 3.5);
            offset = Math.clamp(Math.round((1.0 - backFrac) * (span - 1)), 0L, span - 1);
        } else {
            offset = rng.nextLong(span);
        }
        LocalDate picked = start.plusDays(offset);
        return businessDaysOnly ? snapToBusinessDay(picked, start, end, cal) : picked;
    }

    static LocalDateTime sampleDateTimeInRange(
            LocalDate start,
            LocalDate end,
            String distribution,
            ColumnRuleConfig rule,
            boolean businessDaysOnly,
            LocalDate refDate,
            RandomGenerator rng
    ) {
        return sampleDateTimeInRange(start, end, distribution, rule, businessDaysOnly, refDate, HolidayCalendarBitset.EMPTY, rng);
    }

    static LocalDateTime sampleDateTimeInRange(
            LocalDate start,
            LocalDate end,
            String distribution,
            ColumnRuleConfig rule,
            boolean businessDaysOnly,
            LocalDate refDate,
            HolidayCalendarBitset holidays,
            RandomGenerator rng
    ) {
        HolidayCalendarBitset cal = holidays != null ? holidays : HolidayCalendarBitset.EMPTY;
        if ("SEASONAL".equalsIgnoreCase(distribution)) {
            return getOrBuildSeasonal(start, end, rule != null ? rule.getSeasonalPattern() : null, businessDaysOnly, refDate, cal)
                    .sampleDateTime(rng);
        }
        LocalDate picked = sampleDateInRange(start, end, distribution, rule, businessDaysOnly, refDate, cal, rng);
        return LocalDateTime.of(picked, LocalTime.of(rng.nextInt(24), rng.nextInt(60), rng.nextInt(60)));
    }

    static LocalDate snapToBusinessDay(LocalDate d, LocalDate min, LocalDate max) {
        return snapToBusinessDay(d, min, max, HolidayCalendarBitset.EMPTY);
    }

    static LocalDate snapToBusinessDay(LocalDate d, LocalDate min, LocalDate max, HolidayCalendarBitset holidays) {
        if (holidays != null && !holidays.isEmpty()) {
            return holidays.snapToBusinessDay(d, min, max);
        }
        DayOfWeek dow = d.getDayOfWeek();
        if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) return d;
        LocalDate friday = dow == DayOfWeek.SATURDAY ? d.minusDays(1) : d.minusDays(2);
        LocalDate monday = dow == DayOfWeek.SATURDAY ? d.plusDays(2) : d.plusDays(1);
        if (!friday.isBefore(min)) return friday;
        if (!monday.isAfter(max)) return monday;
        return d;
    }

    static String generateLuhnTestCard(RandomGenerator rng) {
        int[] digits = new int[16];
        digits[0] = 4; digits[1] = 2; digits[2] = 4; digits[3] = 2;
        for (int i = 4; i < 15; i++) digits[i] = rng.nextInt(10);
        int sum = 0;
        for (int i = 0; i < 15; i++) {
            int d = digits[14 - i];
            if (i % 2 == 0) {
                d *= 2;
                if (d > 9) d -= 9;
            }
            sum += d;
        }
        digits[15] = (10 - (sum % 10)) % 10;
        StringBuilder sb = new StringBuilder(16);
        for (int d : digits) sb.append(d);
        return sb.toString();
    }

    static String generateAbaRoutingNumber(RandomGenerator rng) {
        int[] d = new int[9];
        int prefix = rng.nextInt(1, 13);
        d[0] = prefix / 10;
        d[1] = prefix % 10;
        for (int i = 2; i < 8; i++) d[i] = rng.nextInt(10);
        int weighted = 3 * (d[0] + d[3] + d[6]) + 7 * (d[1] + d[4] + d[7]) + (d[2] + d[5]);
        d[8] = (10 - (weighted % 10)) % 10;
        StringBuilder sb = new StringBuilder(9);
        for (int x : d) sb.append(x);
        return sb.toString();
    }

    static Object generateRelativeToColumn(ColumnDef column, Object baseVal, String op, RandomGenerator rng) {
        if (baseVal == null || op == null) return null;
        boolean after = op.startsWith(">");
        boolean strict = op.length() == 1;
        int minDelta = strict ? 1 : 0;

        if (baseVal instanceof LocalDate d && column.logicalType() == LogicalType.DATE) {
            int days = rng.nextInt(minDelta, 31);
            return after ? d.plusDays(days) : d.minusDays(days);
        }
        if (baseVal instanceof LocalDateTime dt && column.logicalType() == LogicalType.TIMESTAMP) {
            int minutes = rng.nextInt(minDelta, 43_200);
            return after ? dt.plusMinutes(minutes) : dt.minusMinutes(minutes);
        }
        if (baseVal instanceof LocalTime t && column.logicalType() == LogicalType.TIME) {
            int mins = rng.nextInt(minDelta, 120);
            return after ? t.plusMinutes(mins) : t.minusMinutes(mins);
        }
        if (baseVal instanceof Number n) {
            return switch (column.logicalType()) {
                case INTEGER -> {
                    int delta = rng.nextInt(minDelta, 100);
                    yield after ? n.intValue() + delta : n.intValue() - delta;
                }
                case BIGINT -> {
                    long delta = rng.nextLong(minDelta, 100);
                    yield after ? n.longValue() + delta : n.longValue() - delta;
                }
                case DECIMAL -> {
                    BigDecimal bd = (n instanceof BigDecimal b) ? b : BigDecimal.valueOf(n.doubleValue());
                    int scale = column.scale() != null ? column.scale() : 2;
                    BigDecimal delta = BigDecimal.valueOf(rng.nextDouble(minDelta, 100.0))
                            .setScale(scale, RoundingMode.HALF_UP);
                    if (strict && delta.compareTo(BigDecimal.ZERO) == 0) {
                        delta = BigDecimal.ONE.movePointLeft(scale);
                    }
                    yield (after ? bd.add(delta) : bd.subtract(delta)).setScale(scale, RoundingMode.HALF_UP);
                }
                case DOUBLE -> {
                    double delta = Math.round(rng.nextDouble(minDelta, 100.0) * 100.0) / 100.0;
                    if (strict && delta == 0.0) delta = 0.01;
                    yield after ? n.doubleValue() + delta : n.doubleValue() - delta;
                }
                default -> null;
            };
        }
        return null;
    }

    static Object coerceValue(Object val, ColumnDef column) {
        return coerceValue(val, column, null);
    }

    static Object coerceValue(Object val, ColumnDef column, LocalDateTime refTime) {
        if (val == null) return null;
        return switch (column.logicalType()) {
            case INTEGER -> val instanceof Number n ? n.intValue() : Integer.parseInt(val.toString().trim());
            case BIGINT -> val instanceof Number n ? n.longValue() : Long.parseLong(val.toString().trim());
            case DECIMAL -> {
                BigDecimal bd = (val instanceof BigDecimal b) ? b : new BigDecimal(val.toString().trim());
                int scale = column.scale() != null ? column.scale() : bd.scale();
                yield bd.setScale(scale, RoundingMode.HALF_UP);
            }
            case DOUBLE -> val instanceof Number n ? n.doubleValue() : Double.parseDouble(val.toString().trim());
            case BOOLEAN -> val instanceof Boolean b ? b : Boolean.parseBoolean(val.toString().trim());
            case DATE -> {
                if (val instanceof LocalDate d) yield d;
                LocalDateTime rt = refTime != null ? refTime : LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
                yield DynamicDateParser.parseDate(val.toString().trim(), rt.toLocalDate());
            }
            case TIMESTAMP -> {
                if (val instanceof LocalDateTime dt) yield dt;
                LocalDateTime rt = refTime != null ? refTime : LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
                yield DynamicDateParser.parseDateTime(val.toString().trim(), rt, LocalTime.MIDNIGHT);
            }
            default -> fitLength(val.toString(), column);
        };
    }

    static String fitLength(String value, ColumnDef column) {
        if (value == null) return null;
        if (column.length() != null && column.length() > 0 && value.length() > column.length()) {
            return value.substring(0, column.length());
        }
        return value;
    }

    static int resolveScale(ColumnDef column, ColumnRuleConfig rule) {
        if (rule != null && rule.getScale() != null) return rule.getScale();
        return column.scale() != null ? column.scale() : 2;
    }

    static BigDecimal effectiveMin(List<CheckConstraintDef> checks, ColumnRuleConfig rule, BigDecimal fallback) {
        BigDecimal res = (rule != null && rule.getMin() != null) ? rule.getMin() : null;
        for (CheckConstraintDef ck : checks) {
            if (ck.minValue() != null && (res == null || ck.minValue().compareTo(res) > 0)) {
                res = ck.minValue();
            }
        }
        return res != null ? res : fallback;
    }

    static BigDecimal effectiveMax(List<CheckConstraintDef> checks, ColumnRuleConfig rule, BigDecimal fallback) {
        BigDecimal res = (rule != null && rule.getMax() != null) ? rule.getMax() : null;
        for (CheckConstraintDef ck : checks) {
            if (ck.maxValue() != null && (res == null || ck.maxValue().compareTo(res) < 0)) {
                res = ck.maxValue();
            }
        }
        return res != null ? res : fallback;
    }

    static String randomChars(String alphabet, int length, RandomGenerator rng) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(alphabet.charAt(rng.nextInt(alphabet.length())));
        }
        return sb.toString();
    }
}
