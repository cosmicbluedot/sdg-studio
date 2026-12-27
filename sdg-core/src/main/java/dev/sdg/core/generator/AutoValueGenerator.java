package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.plugin.CustomRuleProvider;
import dev.sdg.core.plugin.PluginRegistry;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ColumnTypeSpec;
import dev.sdg.core.schema.LogicalType;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Default {@link GeneratorType#AUTO} strategy: honors parsed SQL CHECK constraints first,
 * applies realistic column-name Faker heuristics second, and falls back to normalized
 * {@link LogicalType} generation.
 */
final class AutoValueGenerator {

    private static final String ALPHANUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final String ALPHANUM_UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

    private AutoValueGenerator() {}

    static Object generateCustom(ValueGenerationContext ctx) {
        String customType = ctx.rule() != null ? ctx.rule().getCustomRuleType() : null;
        CustomRuleProvider provider = PluginRegistry.findCustomRuleProvider(customType)
                .orElseThrow(() -> new IllegalStateException("No CustomRuleProvider registered for: " + customType));
        Map<String, Object> params = ctx.rule().getCustomRuleParams() != null
                ? ctx.rule().getCustomRuleParams() : Map.of();
        Map<String, Object> rowValues = ctx.currentRow() != null ? ctx.currentRow() : Map.of();
        Object raw = provider.generateValue(params, rowValues, ctx.rng().nextLong());
        LogicalType lt = ctx.column().logicalType();
        if (raw == null || lt == LogicalType.ARRAY || lt == LogicalType.STRUCT || lt == LogicalType.VECTOR
                || raw instanceof Collection<?> || raw instanceof Map<?, ?> || raw instanceof float[]) {
            return raw;
        }
        return DistributionSampler.coerceValue(raw, ctx.column(), ctx.referenceDateTime());
    }

    static Object generate(ValueGenerationContext ctx, ValueGeneratorStrategy rangeStrategy) {
        var table = ctx.table();
        var column = ctx.column();
        var rng = ctx.rng();
        var faker = ctx.faker();

        // 1. Honor parsed SQL CHECK constraints automatically (including one-sided bounds)
        if (table != null) {
            List<CheckConstraintDef> checks = table.checkConstraintsForColumn(column.name());
            BigDecimal mergedMin = null;
            BigDecimal mergedMax = null;
            for (CheckConstraintDef ck : checks) {
                if (ck.hasAllowedValues()) {
                    String picked = ck.allowedValues().get(rng.nextInt(ck.allowedValues().size()));
                    return DistributionSampler.coerceValue(picked, column);
                }
                if (ck.hasColumnComparison() && ctx.currentRow() != null) {
                    Object baseVal = ctx.lookupRowValue(ck.comparedColumn());
                    Object relative = DistributionSampler.generateRelativeToColumn(column, baseVal, ck.comparisonOp(), rng);
                    if (relative != null) return relative;
                }
                if (ck.hasNumericRange()) {
                    if (ck.minValue() != null) {
                        mergedMin = mergedMin == null ? ck.minValue() : mergedMin.max(ck.minValue());
                    }
                    if (ck.maxValue() != null) {
                        mergedMax = mergedMax == null ? ck.maxValue() : mergedMax.min(ck.maxValue());
                    }
                }
            }
            if ((mergedMin != null || mergedMax != null) && (column.logicalType() == LogicalType.INTEGER
                    || column.logicalType() == LogicalType.BIGINT
                    || column.logicalType() == LogicalType.DECIMAL
                    || column.logicalType() == LogicalType.DOUBLE)) {
                BigDecimal typeCap = maxRepresentableMagnitude(column);
                BigDecimal defaultSpan = BigDecimal.valueOf(10_000);
                BigDecimal effectiveMin;
                BigDecimal effectiveMax;
                if (mergedMin != null && mergedMax != null) {
                    effectiveMin = mergedMin;
                    effectiveMax = mergedMax.max(mergedMin);
                } else if (mergedMin != null) {
                    effectiveMin = mergedMin;
                    effectiveMax = mergedMin.add(defaultSpan).min(typeCap).max(mergedMin);
                } else {
                    effectiveMax = mergedMax.min(typeCap);
                    effectiveMin = effectiveMax.compareTo(BigDecimal.ZERO) >= 0
                            ? BigDecimal.ZERO
                            : effectiveMax.subtract(defaultSpan).max(typeCap.negate());
                }
                ColumnRuleConfig syntheticRange = new ColumnRuleConfig();
                syntheticRange.setType(GeneratorType.RANGE);
                syntheticRange.setMin(effectiveMin);
                syntheticRange.setMax(effectiveMax);
                return rangeStrategy.generate(ctx.withRule(syntheticRange));
            }
        }

        // 2. Column-name heuristics for realistic string defaults
        if (column.logicalType() == LogicalType.STRING || column.logicalType() == LogicalType.CHAR) {
            String upper = column.name().toUpperCase(Locale.ROOT);
            if (faker != null) {
                if (upper.contains("EMAIL")) return DistributionSampler.fitLength(faker.internet().emailAddress(), column);
                if (upper.equals("FIRST_NAME") || upper.equals("FIRSTNAME")) return DistributionSampler.fitLength(faker.name().firstName(), column);
                if (upper.equals("LAST_NAME") || upper.equals("LASTNAME")) return DistributionSampler.fitLength(faker.name().lastName(), column);
                if (upper.equals("FULL_NAME") || upper.equals("FULLNAME")) return DistributionSampler.fitLength(faker.name().fullName(), column);
                if (upper.contains("CITY")) return DistributionSampler.fitLength(faker.address().city(), column);
                if (upper.equals("STATE") || upper.equals("STATE_CODE") || upper.equals("STATECODE")) return DistributionSampler.fitLength(faker.address().stateAbbr(), column);
                if (upper.contains("ZIP") || upper.contains("POSTAL")) return DistributionSampler.fitLength(String.format("%05d", rng.nextInt(10000, 99999)), column);
                if (upper.contains("PHONE")) return DistributionSampler.fitLength(String.format("%03d-%03d-%04d", rng.nextInt(200, 999), rng.nextInt(200, 999), rng.nextInt(1000, 9999)), column);
            }
        }

        // 3. Fallback by normalized LogicalType
        return fallbackByLogicalType(column, ctx.rowIndex(), rng);
    }

    private static Object fallbackByLogicalType(ColumnDef column, long rowIndex, java.util.random.RandomGenerator rng) {
        return switch (column.logicalType()) {
            case INTEGER -> (int) (column.identity() ? (rowIndex + 1) : rng.nextInt(1, 100_000));
            case BIGINT -> column.identity() ? (rowIndex + 1L) : rng.nextLong(1L, 1_000_000L);
            case DECIMAL -> {
                int scale = DistributionSampler.resolveScale(column, null);
                int maxIntDigits = (column.precision() != null)
                        ? Math.max(1, Math.min(6, column.precision() - scale))
                        : 4;
                long maxWhole = (long) Math.pow(10, maxIntDigits) - 1;
                double raw = rng.nextDouble() * maxWhole;
                yield BigDecimal.valueOf(raw).setScale(scale, RoundingMode.HALF_UP);
            }
            case DOUBLE -> Math.round(rng.nextDouble() * 10_000.0 * 100.0) / 100.0;
            case BOOLEAN -> rng.nextBoolean();
            case DATE -> DistributionSampler.DEFAULT_START_DATE.plusDays(rng.nextInt(2400));
            case TIME -> LocalTime.of(rng.nextInt(24), rng.nextInt(60), rng.nextInt(60));
            case TIMESTAMP -> LocalDateTime.of(
                    DistributionSampler.DEFAULT_START_DATE.plusDays(rng.nextInt(2400)),
                    LocalTime.of(rng.nextInt(24), rng.nextInt(60), rng.nextInt(60))
            );
            case UUID -> new UUID(rng.nextLong(), rng.nextLong()).toString();
            case JSON -> "{\"seq\":" + (rowIndex + 1) + "}";
            case XML -> "<item id=\"" + (rowIndex + 1) + "\"/>";
            case BINARY -> new byte[]{(byte) rng.nextInt(256), (byte) rng.nextInt(256)};
            case CHAR -> {
                int len = Math.max(1, Math.min(column.effectiveMaxLength(4), 16));
                yield DistributionSampler.randomChars(ALPHANUM_UPPER, len, rng);
            }
            case STRING, CLOB -> {
                int maxLen = Math.min(column.effectiveMaxLength(20), 24);
                int len = Math.max(1, Math.min(maxLen, 8));
                yield DistributionSampler.randomChars(ALPHANUM, len, rng);
            }
            case ARRAY, STRUCT, VECTOR -> generateComplexFallback(column, rowIndex, rng);
        };
    }

    static Object generateComplexFallback(ColumnDef column, long rowIndex, java.util.random.RandomGenerator rng) {
        ColumnTypeSpec spec = column.effectiveTypeSpec();
        return switch (column.logicalType()) {
            case ARRAY -> generateArray(spec.elementType(), rowIndex, rng);
            case STRUCT -> generateStruct(spec.fields(), rowIndex, rng);
            case VECTOR -> generateVector(spec.vectorDimensions(), rng);
            default -> fallbackByLogicalType(column, rowIndex, rng);
        };
    }

    private static List<Object> generateArray(
            ColumnTypeSpec elementType, long rowIndex, java.util.random.RandomGenerator rng
    ) {
        int count = 1 + rng.nextInt(4);
        List<Object> list = new ArrayList<>(count);
        ColumnTypeSpec elem = elementType != null ? elementType : ColumnTypeSpec.scalar(LogicalType.STRING);
        for (int i = 0; i < count; i++) {
            list.add(generateFromTypeSpec(elem, rowIndex + i, rng));
        }
        return list;
    }

    private static Map<String, Object> generateStruct(
            List<ColumnTypeSpec.StructField> fields, long rowIndex, java.util.random.RandomGenerator rng
    ) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (fields == null || fields.isEmpty()) {
            map.put("id", rowIndex + 1);
            map.put("label", "item-" + (rowIndex + 1));
            return map;
        }
        for (ColumnTypeSpec.StructField f : fields) {
            map.put(f.name(), generateFromTypeSpec(f.type(), rowIndex, rng));
        }
        return map;
    }

    private static List<Float> generateVector(Integer dimensions, java.util.random.RandomGenerator rng) {
        int dims = (dimensions != null && dimensions > 0) ? dimensions : 128;
        List<Float> vec = new ArrayList<>(dims);
        for (int i = 0; i < dims; i++) {
            float val = Math.round((rng.nextFloat() * 2.0f - 1.0f) * 10_000.0f) / 10_000.0f;
            vec.add(val);
        }
        return vec;
    }

    private static Object generateFromTypeSpec(
            ColumnTypeSpec spec, long rowIndex, java.util.random.RandomGenerator rng
    ) {
        if (spec == null) {
            return DistributionSampler.randomChars(ALPHANUM, 6, rng);
        }
        return switch (spec.kind()) {
            case ARRAY -> generateArray(spec.elementType(), rowIndex, rng);
            case STRUCT -> generateStruct(spec.fields(), rowIndex, rng);
            case VECTOR -> generateVector(spec.vectorDimensions(), rng);
            case JSONB -> "{\"seq\":" + (rowIndex + 1) + "}";
            case SCALAR -> {
                LogicalType lt = spec.scalarType() != null ? spec.scalarType() : LogicalType.STRING;
                yield fallbackByLogicalType(ColumnDef.builder("elem", lt).build(), rowIndex, rng);
            }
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
