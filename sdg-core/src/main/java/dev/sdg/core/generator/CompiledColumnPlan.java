package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.SeasonalTemporalDistribution;
import dev.sdg.core.stats.UnivariateDistribution;
import net.datafaker.Faker;

import java.math.BigDecimal;
import java.math.RoundingMode;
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

    enum Mode {
        DELEGATE,
        CONSTANT,
        SEQUENCE,
        PATTERN,
        STRING,
        CODE_SET,
        RANGE_NUMERIC,
        RANGE_DATE,
        RANGE_TIMESTAMP_SUBDAY,
        COMPUTED_FAST,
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
    String dateDistribution;
    boolean businessDaysOnly;
    SeasonalTemporalDistribution seasonalDist;
    LocalDateTime tsStart;
    long tsSpanSec;
    FastSpelCompiler.FastEvaluator fastComputed;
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

    /**
     * Generates and stores the column value directly into {@code row} at {@link #layoutIndex}.
     * Returns {@code true} if an edge-case boundary value was injected.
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
                    defaultEdgeCaseRate, runReferenceTime, parentCtx, forceNonNull);
            row.putByIndex(layoutIndex, gv.value());
            return gv.edgeCase();
        }
        Object val = generateFast(table, row, rowIndex, rng, fakerSupplier, defaultEdgeCaseRate,
                runReferenceTime, parentCtx, forceNonNull, fallbackGenerator);
        row.putByIndex(layoutIndex, val);
        return false;
    }

    private Object generateFast(
            TableDef table, IndexedRow row, long rowIndex, RandomGenerator rng,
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
                int len = patternMask.length();
                StringBuilder sb = new StringBuilder(len);
                for (int i = 0; i < len; i++) {
                    char ch = patternMask.charAt(i);
                    switch (ch) {
                        case '#' -> sb.append(DIGITS.charAt(rng.nextInt(10)));
                        case '?' -> sb.append(UPPER.charAt(rng.nextInt(26)));
                        case 'a' -> sb.append(LOWER.charAt(rng.nextInt(26)));
                        case '*' -> sb.append(ALPHANUM_UPPER.charAt(rng.nextInt(36)));
                        default -> sb.append(ch);
                    }
                }
                String s = DistributionSampler.fitLength(sb.toString(), column);
                yield patternNeedsCoerce ? DistributionSampler.coerceValue(s, column, runReferenceTime) : s;
            }
            case STRING -> {
                int len = (stringMinLen >= stringMaxLen) ? stringMaxLen : rng.nextInt(stringMinLen, stringMaxLen + 1);
                yield DistributionSampler.randomChars(stringCharset, len, rng);
            }
            case CODE_SET -> {
                int roll = rng.nextInt(codeSetTotalWeight);
                int lo = 0;
                int hi = codeSetPrefixWeights.length - 1;
                while (lo < hi) {
                    int mid = (lo + hi) >>> 1;
                    if (roll < codeSetPrefixWeights[mid]) hi = mid;
                    else lo = mid + 1;
                }
                yield codeSetValues[lo];
            }
            case RANGE_NUMERIC -> {
                double sampled = rangeDist != null ? rangeDist.sample(rng) : rangeMinD;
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
                LocalDate refDate = runReferenceTime.toLocalDate();
                yield column.logicalType() == LogicalType.TIMESTAMP
                        ? DistributionSampler.sampleDateTimeInRange(
                                dateStart, dateEnd, dateDistribution, baseRule, businessDaysOnly, refDate, rng)
                        : DistributionSampler.sampleDateInRange(
                                dateStart, dateEnd, dateDistribution, baseRule, businessDaysOnly, refDate, rng);
            }
            case COMPUTED_FAST -> DistributionSampler.coerceValue(
                    fastComputed.eval(row, parentCtx), column, runReferenceTime);
            case AUTO_CHECK_IN -> codeSetValues[rng.nextInt(codeSetTotalWeight)];
            case AUTO_CHECK_COL_CMP -> {
                Object baseVal = comparedColIdx >= 0 ? row.getByIndex(comparedColIdx) : row.getIgnoreCase(comparedColName);
                Object rel = DistributionSampler.generateRelativeToColumn(column, baseVal, comparisonOp, rng);
                yield rel != null ? rel : fallbackGenerator.generate(
                        table, column, baseRule, rowIndex, rng, fakerSupplier.get(), row,
                        defaultEdgeCaseRate, runReferenceTime, parentCtx, forceNonNull).value();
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
            };
            case DELEGATE -> throw new IllegalStateException("DELEGATE handled before generateFast");
        };
    }
}
