package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.HolidayCalendarBitset;
import dev.sdg.core.stats.SeasonalTemporalDistribution;
import dev.sdg.core.stats.UnivariateDistribution;
import net.datafaker.Faker;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * Per-table precompiled column generator executed on the hot row loop via {@link #populateDirect},
 * eliminating per-row rule resolution, CHECK-constraint scans, {@link dev.sdg.core.stats.DistributionFactory}
 * instantiation, upper-case heuristics, and {@link ColumnValueGenerator.GeneratedValue} allocations.
 * Built once per table by {@link ColumnPlanCompiler}.
 */
final class CompiledColumnPlan {

    static final String DIGITS = "0123456789";
    static final String UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    static final String LOWER = "abcdefghijklmnopqrstuvwxyz";
    static final String ALPHA = UPPER + LOWER;
    static final String ALPHANUM = ALPHA + DIGITS;
    static final String ALPHANUM_UPPER = UPPER + DIGITS;
    private static final char[] DIGITS_CHARS = DIGITS.toCharArray();
    private static final char[] UPPER_CHARS = UPPER.toCharArray();
    private static final char[] LOWER_CHARS = LOWER.toCharArray();
    private static final char[] ALPHANUM_UPPER_CHARS = ALPHANUM_UPPER.toCharArray();
    private static final byte[] DIGITS_BYTES = DIGITS.getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] UPPER_BYTES = UPPER.getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] LOWER_BYTES = LOWER.getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] ALPHANUM_UPPER_BYTES = ALPHANUM_UPPER.getBytes(StandardCharsets.ISO_8859_1);

    enum Mode {
        DELEGATE,
        CONSTANT,
        SEQUENCE,
        PATTERN,
        STRING,
        CODE_SET,
        RANGE_NUMERIC,
        RANGE_DATE,
        RANGE_DATE_DYNAMIC_BOUNDS,
        RANGE_TIMESTAMP_SUBDAY,
        COMPUTED_FAST,
        TIERED_BRACKET,
        AUTO_CHECK_IN,
        AUTO_CHECK_COL_CMP,
        AUTO_HEURISTIC,
        AUTO_FALLBACK
    }

    enum AutoHeuristic {
        EMAIL, FIRST_NAME, LAST_NAME, FULL_NAME, CITY, STATE, ZIP, PHONE
    }

    final ColumnDef column;
    final int layoutIndex;
    final ColumnRuleConfig baseRule;
    final GeneratorType type;
    final double nullRate;
    final double edgeRate;
    final boolean edgeEligible;
    final Mode mode;

    Object constantValue;
    long seqStart;
    long seqStep;
    String seqFormat;
    String patternMask;
    boolean patternNeedsCoerce;
    byte[] patternAsciiOps;
    byte patternAsciiState;
    boolean patternFitsNoCoerce;
    String stringCharset;
    int stringMinLen;
    int stringMaxLen;
    int[] codeSetPrefixWeights;
    int codeSetTotalWeight;
    Object[] codeSetValues;
    BigDecimal rangeMin;
    BigDecimal rangeMax;
    double rangeMinD;
    UnivariateDistribution rangeDist;
    int decimalScale;
    LocalDate dateStart;
    LocalDate dateEnd;
    long dateStartEpoch;
    long dateSpanDays;
    String dateDistribution;
    boolean businessDaysOnly;
    HolidayCalendarBitset holidayCalendar = HolidayCalendarBitset.EMPTY;
    SeasonalTemporalDistribution seasonalDist;
    String dynamicStartDateExpr;
    String dynamicEndDateExpr;
    LocalDateTime tsStart;
    long tsSpanSec;
    FastSpelCompiler.FastEvaluator fastComputed;
    int tieredInputColIdx = -1;
    String tieredInputColName;
    double[] bracketUpTo;
    double[] bracketRate;
    double[] bracketFlatFee;
    int comparedColIdx = -1;
    String comparedColName;
    String comparisonOp;
    AutoHeuristic autoHeuristic;
    long autoMaxWhole;
    int autoCharLen;

    CompiledColumnPlan(
            ColumnDef column, int layoutIndex, ColumnRuleConfig baseRule, GeneratorType type,
            double nullRate, double edgeRate, boolean edgeEligible, Mode mode
    ) {
        this.column = column;
        this.layoutIndex = layoutIndex;
        this.baseRule = baseRule;
        this.type = type;
        this.nullRate = nullRate;
        this.edgeRate = edgeRate;
        this.edgeEligible = edgeEligible;
        this.mode = mode;
    }

    boolean populateStateless(
            TableExecutionContext ctx,
            IndexedRow row,
            long rowIndex,
            CounterRng rng
    ) {
        return populateDirect(
                ctx.table, row, rowIndex, rng, ctx.fakerSupplier,
                ctx.edgeCaseRate, ctx.runReferenceTime, ParentContext.EMPTY,
                false, ctx.valueGenerator);
    }

    /**
     * Generates and stores the column value directly into {@code row} at {@link #layoutIndex}
     * using concrete {@link CounterRng} to eliminate {@link RandomGenerator} megamorphism.
     * Returns {@code true} if an edge-case boundary value was injected.
     */
    boolean populateDirect(
            TableDef table,
            IndexedRow row,
            long rowIndex,
            CounterRng rng,
            Supplier<Faker> fakerSupplier,
            double defaultEdgeCaseRate,
            LocalDateTime runReferenceTime,
            ParentContext parentCtx,
            boolean forceNonNull,
            ColumnValueGenerator fallbackGenerator
    ) {
        if (column.nullable() && !forceNonNull && nullRate > 0.0 && rng.nextDouble() < nullRate) {
            row.putByIndex(layoutIndex, null);
            return false;
        }
        if (edgeRate > 0.0 && edgeEligible && rng.nextDouble() < edgeRate) {
            Object boundary = EdgeCaseValueGenerator.generate(table, column, baseRule, rng);
            if (boundary != null) {
                row.putByIndex(layoutIndex, boundary);
                return true;
            }
        }
        if (mode == Mode.DELEGATE) {
            ColumnValueGenerator.GeneratedValue gv = fallbackGenerator.generate(
                    table, column, baseRule, rowIndex, rng, fakerSupplier.get(), row,
                    defaultEdgeCaseRate, runReferenceTime, parentCtx, forceNonNull, holidayCalendar);
            row.putByIndex(layoutIndex, gv.value());
            return gv.edgeCase();
        }
        Object val = generateFast(table, row, rowIndex, rng, fakerSupplier, defaultEdgeCaseRate,
                runReferenceTime, parentCtx, forceNonNull, fallbackGenerator);
        row.putByIndex(layoutIndex, val);
        return false;
    }

    /**
     * Backwards-compatible overload for non-hot callers passing an arbitrary {@link RandomGenerator}.
     */
    boolean populateDirect(
            TableDef table,
            IndexedRow row,
            long rowIndex,
            RandomGenerator rng,
            Supplier<Faker> fakerSupplier,
            double defaultEdgeCaseRate,
            LocalDateTime runReferenceTime,
            ParentContext parentCtx,
            boolean forceNonNull,
            ColumnValueGenerator fallbackGenerator
    ) {
        if (rng instanceof CounterRng cr) {
            return populateDirect(table, row, rowIndex, cr, fakerSupplier, defaultEdgeCaseRate,
                    runReferenceTime, parentCtx, forceNonNull, fallbackGenerator);
        }
        ColumnValueGenerator.GeneratedValue gv = fallbackGenerator.generate(
                table, column, baseRule, rowIndex, rng, fakerSupplier.get(), row,
                defaultEdgeCaseRate, runReferenceTime, parentCtx, forceNonNull, holidayCalendar);
        row.putByIndex(layoutIndex, gv.value());
        return gv.edgeCase();
    }

    private Object generateFast(
            TableDef table, IndexedRow row, long rowIndex, CounterRng rng,
            Supplier<Faker> fakerSupplier, double defaultEdgeCaseRate,
            LocalDateTime runReferenceTime, ParentContext parentCtx,
            boolean forceNonNull, ColumnValueGenerator fallbackGenerator
    ) {
        return switch (mode) {
            case CONSTANT -> constantValue;
            case SEQUENCE -> {
                long val = seqStart + (rowIndex * seqStep);
                if (seqFormat != null) {
                    yield DistributionSampler.fitLength(String.format(Locale.ROOT, seqFormat, val), column);
                }
                yield switch (column.logicalType()) {
                    case INTEGER -> (int) val;
                    case BIGINT -> val;
                    case DECIMAL -> BigDecimal.valueOf(val);
                    default -> DistributionSampler.fitLength(Long.toString(val), column);
                };
            }
            case PATTERN -> {
                byte[] ops = patternAsciiOps;
                if (ops == null && patternAsciiState == 0) {
                    ops = compileAsciiPattern(patternMask);
                    patternAsciiOps = ops;
                    patternFitsNoCoerce = !patternNeedsCoerce
                            && column.logicalType() != LogicalType.CHAR
                            && (column.length() == null || patternMask.length() <= column.length());
                    patternAsciiState = 1;
                }
                if (ops != null) {
                    int len = ops.length;
                    byte[] buf = new byte[len];
                    for (int i = 0; i < len; i++) {
                        byte op = ops[i];
                        buf[i] = switch (op) {
                            case 1 -> DIGITS_BYTES[rng.nextInt(10)];
                            case 2 -> UPPER_BYTES[rng.nextInt(26)];
                            case 3 -> LOWER_BYTES[rng.nextInt(26)];
                            case 4 -> ALPHANUM_UPPER_BYTES[rng.nextInt(36)];
                            default -> op;
                        };
                    }
                    String s = new String(buf, StandardCharsets.ISO_8859_1);
                    if (patternFitsNoCoerce) yield s;
                    String fitted = DistributionSampler.fitLength(s, column);
                    yield patternNeedsCoerce ? DistributionSampler.coerceValue(fitted, column, runReferenceTime) : fitted;
                }
                int len = patternMask.length();
                char[] buf = new char[len];
                for (int i = 0; i < len; i++) {
                    char ch = patternMask.charAt(i);
                    buf[i] = switch (ch) {
                        case '#' -> DIGITS_CHARS[rng.nextInt(10)];
                        case '?' -> UPPER_CHARS[rng.nextInt(26)];
                        case 'a' -> LOWER_CHARS[rng.nextInt(26)];
                        case '*' -> ALPHANUM_UPPER_CHARS[rng.nextInt(36)];
                        default -> ch;
                    };
                }
                String s = DistributionSampler.fitLength(new String(buf), column);
                yield patternNeedsCoerce ? DistributionSampler.coerceValue(s, column, runReferenceTime) : s;
            }
            case STRING -> {
                int len = (stringMinLen >= stringMaxLen) ? stringMaxLen : rng.nextInt(stringMinLen, stringMaxLen + 1);
                yield DistributionSampler.randomChars(stringCharset, len, rng);
            }
            case CODE_SET -> {
                int roll = rng.nextInt(codeSetTotalWeight);
                int[] weights = codeSetPrefixWeights;
                if (weights.length <= 8) {
                    int idx = 0;
                    while (idx < weights.length - 1 && roll >= weights[idx]) {
                        idx++;
                    }
                    yield codeSetValues[idx];
                }
                int lo = 0;
                int hi = weights.length - 1;
                while (lo < hi) {
                    int mid = (lo + hi) >>> 1;
                    if (roll < weights[mid]) hi = mid;
                    else lo = mid + 1;
                }
                yield codeSetValues[lo];
            }
            case RANGE_NUMERIC -> {
                double sampled = rangeDist != null ? rangeDist.sampleFromUniform(rng.nextDouble()) : rangeMinD;
                yield switch (column.logicalType()) {
                    case INTEGER -> (int) Math.round(sampled);
                    case BIGINT -> Math.round(sampled);
                    case DOUBLE -> sampled;
                    case DECIMAL -> {
                        BigDecimal val = BigDecimal.valueOf(sampled);
                        if (val.compareTo(rangeMin) < 0) val = rangeMin;
                        if (val.compareTo(rangeMax) > 0) val = rangeMax;
                        yield val.setScale(decimalScale, RoundingMode.HALF_UP);
                    }
                    default -> DistributionSampler.fitLength(Long.toString(Math.round(sampled)), column);
                };
            }
            case RANGE_TIMESTAMP_SUBDAY -> tsStart.plusSeconds(rng.nextLong(tsSpanSec));
            case RANGE_DATE -> {
                if (seasonalDist != null) {
                    yield column.logicalType() == LogicalType.TIMESTAMP
                            ? seasonalDist.sampleDateTime(rng)
                            : seasonalDist.sampleDate(rng);
                }
                if (!businessDaysOnly && !"RECENT_WEIGHTED".equalsIgnoreCase(dateDistribution)
                        && !"SEASONAL".equalsIgnoreCase(dateDistribution)
                        && column.logicalType() == LogicalType.DATE) {
                    if (dateSpanDays <= 0L) {
                        dateStartEpoch = dateStart.toEpochDay();
                        dateSpanDays = Math.max(1L, java.time.temporal.ChronoUnit.DAYS.between(dateStart, dateEnd) + 1L);
                    }
                    yield LocalDate.ofEpochDay(dateStartEpoch + rng.nextLong(dateSpanDays));
                }
                LocalDate refDate = runReferenceTime.toLocalDate();
                yield column.logicalType() == LogicalType.TIMESTAMP
                        ? DistributionSampler.sampleDateTimeInRange(
                                dateStart, dateEnd, dateDistribution, baseRule, businessDaysOnly, refDate, holidayCalendar, rng)
                        : DistributionSampler.sampleDateInRange(
                                dateStart, dateEnd, dateDistribution, baseRule, businessDaysOnly, refDate, holidayCalendar, rng);
            }
            case RANGE_DATE_DYNAMIC_BOUNDS -> {
                LocalDate refDate = runReferenceTime.toLocalDate();
                LocalDate start = resolveDynamicBound(dynamicStartDateExpr, row, parentCtx, refDate,
                        DistributionSampler.DEFAULT_START_DATE, false);
                LocalDate openFallback = start.isAfter(DistributionSampler.DEFAULT_END_DATE)
                        ? start
                        : (refDate.isAfter(DistributionSampler.DEFAULT_END_DATE) ? refDate : DistributionSampler.DEFAULT_END_DATE);
                LocalDate end = resolveDynamicBound(dynamicEndDateExpr, row, parentCtx, refDate, openFallback, true);
                if (start.isAfter(end)) {
                    end = start;
                }
                yield column.logicalType() == LogicalType.TIMESTAMP
                        ? DistributionSampler.sampleDateTimeInRange(
                                start, end, dateDistribution, baseRule, businessDaysOnly, refDate, holidayCalendar, rng)
                        : DistributionSampler.sampleDateInRange(
                                start, end, dateDistribution, baseRule, businessDaysOnly, refDate, holidayCalendar, rng);
            }
            case TIERED_BRACKET -> {
                Object rawIn = tieredInputColIdx >= 0
                        ? row.getByIndex(tieredInputColIdx)
                        : (tieredInputColName != null ? row.getIgnoreCase(tieredInputColName) : null);
                double x = (rawIn instanceof Number n) ? n.doubleValue()
                        : (rawIn != null ? tryParseDouble(rawIn.toString()) : 0.0);
                double total = computeTieredBracket(x, bracketUpTo, bracketRate, bracketFlatFee);
                yield switch (column.logicalType()) {
                    case INTEGER -> (int) Math.round(total);
                    case BIGINT -> Math.round(total);
                    case DOUBLE -> total;
                    case DECIMAL -> BigDecimal.valueOf(total).setScale(decimalScale, RoundingMode.HALF_UP);
                    default -> DistributionSampler.fitLength(BigDecimal.valueOf(total).setScale(decimalScale, RoundingMode.HALF_UP).toPlainString(), column);
                };
            }
            case COMPUTED_FAST -> DistributionSampler.coerceValue(
                    fastComputed.eval(row, parentCtx), column, runReferenceTime);
            case AUTO_CHECK_IN -> codeSetValues[rng.nextInt(codeSetTotalWeight)];
            case AUTO_CHECK_COL_CMP -> {
                Object baseVal = comparedColIdx >= 0 ? row.getByIndex(comparedColIdx) : row.getIgnoreCase(comparedColName);
                Object rel = DistributionSampler.generateRelativeToColumn(column, baseVal, comparisonOp, rng);
                yield rel != null ? rel : fallbackGenerator.generate(
                        table, column, baseRule, rowIndex, rng, fakerSupplier.get(), row,
                        defaultEdgeCaseRate, runReferenceTime, parentCtx, forceNonNull, holidayCalendar).value();
            }
            case AUTO_HEURISTIC -> {
                String raw = switch (autoHeuristic) {
                    case EMAIL -> fakerSupplier.get().internet().emailAddress();
                    case FIRST_NAME -> fakerSupplier.get().name().firstName();
                    case LAST_NAME -> fakerSupplier.get().name().lastName();
                    case FULL_NAME -> fakerSupplier.get().name().fullName();
                    case CITY -> fakerSupplier.get().address().city();
                    case STATE -> fakerSupplier.get().address().stateAbbr();
                    case ZIP -> String.format("%05d", rng.nextInt(10000, 99999));
                    case PHONE -> String.format("%03d-%03d-%04d", rng.nextInt(200, 999), rng.nextInt(200, 999), rng.nextInt(1000, 9999));
                };
                yield DistributionSampler.fitLength(raw, column);
            }
            case AUTO_FALLBACK -> switch (column.logicalType()) {
                case INTEGER -> (int) (column.identity() ? (rowIndex + 1) : rng.nextInt(1, 100_000));
                case BIGINT -> column.identity() ? (rowIndex + 1L) : rng.nextLong(1L, 1_000_000L);
                case DECIMAL -> BigDecimal.valueOf(rng.nextDouble() * autoMaxWhole)
                        .setScale(decimalScale, RoundingMode.HALF_UP);
                case DOUBLE -> Math.round(rng.nextDouble() * 10_000.0 * 100.0) / 100.0;
                case BOOLEAN -> rng.nextBoolean();
                case DATE -> DistributionSampler.DEFAULT_START_DATE.plusDays(rng.nextInt(2400));
                case TIME -> LocalTime.of(rng.nextInt(24), rng.nextInt(60), rng.nextInt(60));
                case TIMESTAMP -> LocalDateTime.of(
                        DistributionSampler.DEFAULT_START_DATE.plusDays(rng.nextInt(2400)),
                        LocalTime.of(rng.nextInt(24), rng.nextInt(60), rng.nextInt(60)));
                case UUID -> new UUID(rng.nextLong(), rng.nextLong()).toString();
                case JSON -> "{\"seq\":" + (rowIndex + 1) + "}";
                case XML -> "<item id=\"" + (rowIndex + 1) + "\"/>";
                case BINARY -> new byte[]{(byte) rng.nextInt(256), (byte) rng.nextInt(256)};
                case CHAR -> DistributionSampler.randomChars(ALPHANUM_UPPER, autoCharLen, rng);
                case STRING, CLOB -> DistributionSampler.randomChars(ALPHANUM, autoCharLen, rng);
                case ARRAY, STRUCT, VECTOR -> AutoValueGenerator.generateComplexFallback(column, rowIndex, rng);
            };
            case DELEGATE -> throw new IllegalStateException("DELEGATE handled before generateFast");
        };
    }

    private static byte[] compileAsciiPattern(String mask) {
        if (mask == null) return null;
        int len = mask.length();
        byte[] ops = new byte[len];
        for (int i = 0; i < len; i++) {
            char ch = mask.charAt(i);
            switch (ch) {
                case '#' -> ops[i] = 1;
                case '?' -> ops[i] = 2;
                case 'a' -> ops[i] = 3;
                case '*' -> ops[i] = 4;
                default -> {
                    if (ch < 32 || ch > 127) return null;
                    ops[i] = (byte) ch;
                }
            }
        }
        return ops;
    }

    private static final LocalDate OPEN_END_SENTINEL = LocalDate.of(9999, 12, 31);

    private static LocalDate resolveDynamicBound(
            String expr, IndexedRow row, ParentContext parentCtx, LocalDate refDate, LocalDate fallback, boolean clampOpenEnd
    ) {
        if (expr == null || expr.isBlank()) return fallback;
        LocalDate resolved = DynamicDateParser.evaluateDateExpression(expr, row, parentCtx, refDate);
        if (resolved == null) return fallback;
        if (clampOpenEnd && !resolved.isBefore(OPEN_END_SENTINEL)) return fallback;
        return resolved;
    }

    static double computeTieredBracket(double x, double[] upTo, double[] rate, double[] flatFee) {
        if (!Double.isFinite(x) || x <= 0.0 || upTo == null || upTo.length == 0) return 0.0;
        double total = 0.0;
        double prev = 0.0;
        for (int i = 0; i < upTo.length; i++) {
            double cap = upTo[i];
            if (x <= prev) break;
            double slice = Math.min(x, cap) - prev;
            if (slice > 0.0) {
                total += slice * rate[i] + flatFee[i];
            }
            prev = cap;
        }
        return total;
    }

    private static double tryParseDouble(String s) {
        try {
            return Double.parseDouble(s.trim());
        } catch (Exception ignored) {
            return 0.0;
        }
    }
}
