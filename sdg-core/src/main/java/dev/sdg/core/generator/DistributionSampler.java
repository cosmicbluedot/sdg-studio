package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;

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
final class DistributionSampler {

    static final LocalDate DEFAULT_START_DATE = LocalDate.of(2020, 1, 1);
    static final LocalDate DEFAULT_END_DATE = LocalDate.of(2026, 12, 31);

    private DistributionSampler() {}

    static double sampleNumericInRange(double min, double max, ColumnRuleConfig rule, RandomGenerator rng) {
        if (min >= max) return min;
        String dist = rule != null && rule.getDistribution() != null
                ? rule.getDistribution().trim().toUpperCase(Locale.ROOT)
                : "UNIFORM";
        return switch (dist) {
            case "NORMAL", "GAUSSIAN" -> {
                double mean = (rule.getMean() != null) ? rule.getMean().doubleValue() : (min + max) / 2.0;
                double std = (rule.getStdDev() != null && rule.getStdDev().doubleValue() > 0)
                        ? rule.getStdDev().doubleValue()
                        : Math.max(1e-6, (max - min) / 6.0);
                yield Math.clamp(mean + rng.nextGaussian() * std, min, max);
            }
            case "LOG_NORMAL", "LOGNORMAL", "SKEWED" -> {
                double g = rng.nextGaussian() * 0.65;
                double frac = Math.min(1.0, Math.exp(g - 1.2));
                yield Math.clamp(min + frac * (max - min), min, max);
            }
            default -> min + rng.nextDouble() * (max - min);
        };
    }

    static LocalDate sampleDateInRange(
            LocalDate start,
            LocalDate end,
            String distribution,
            boolean businessDaysOnly,
            RandomGenerator rng
    ) {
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
        return businessDaysOnly ? snapToBusinessDay(picked, start, end) : picked;
    }

    static LocalDate snapToBusinessDay(LocalDate d, LocalDate min, LocalDate max) {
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
        return coerceValue(val, column, LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS));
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
            case DATE -> val instanceof LocalDate d ? d : DynamicDateParser.parseDate(val.toString().trim(), refTime.toLocalDate());
            case TIMESTAMP -> val instanceof LocalDateTime dt
                    ? dt
                    : DynamicDateParser.parseDateTime(val.toString().trim(), refTime, LocalTime.MIDNIGHT);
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
