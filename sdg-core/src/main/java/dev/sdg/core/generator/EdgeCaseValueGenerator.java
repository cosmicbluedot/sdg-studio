package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.random.RandomGenerator;

/**
 * Generates controlled boundary and edge-case test values (quotes, max-length strings,
 * leap-day timestamps, min/max numeric boundaries) while honoring CHECK constraints.
 */
final class EdgeCaseValueGenerator {

    private EdgeCaseValueGenerator() {}

    static boolean isEligible(GeneratorType type) {
        return type == GeneratorType.AUTO
                || type == GeneratorType.STRING
                || type == GeneratorType.RANGE
                || type == GeneratorType.FAKER;
    }

    static Object generate(TableDef table, ColumnDef column, ColumnRuleConfig rule, RandomGenerator rng) {
        List<CheckConstraintDef> checks = table.checkConstraintsForColumn(column.name());
        boolean hasRestrictedCheck = checks.stream()
                .anyMatch(ck -> ck.hasAllowedValues() || ck.hasColumnComparison());
        if (hasRestrictedCheck) return null;

        return switch (column.logicalType()) {
            case STRING, CLOB -> {
                int maxLen = Math.min(column.effectiveMaxLength(40), 120);
                int choice = rng.nextInt(3);
                if (choice == 0 && maxLen >= 7) {
                    yield DistributionSampler.fitLength("O'Brien", column);
                } else if (choice == 1) {
                    yield "X".repeat(Math.max(1, maxLen));
                } else {
                    yield DistributionSampler.fitLength("Edge_Case-01!", column);
                }
            }
            case CHAR -> "Z".repeat(Math.max(1, column.effectiveMaxLength(1)));
            case INTEGER -> {
                BigDecimal min = DistributionSampler.effectiveMin(checks, rule, BigDecimal.ZERO);
                BigDecimal max = DistributionSampler.effectiveMax(checks, rule, BigDecimal.valueOf(100000));
                yield rng.nextBoolean() ? min.intValue() : max.intValue();
            }
            case BIGINT -> {
                BigDecimal min = DistributionSampler.effectiveMin(checks, rule, BigDecimal.ZERO);
                BigDecimal max = DistributionSampler.effectiveMax(checks, rule, BigDecimal.valueOf(1_000_000L));
                yield rng.nextBoolean() ? min.longValue() : max.longValue();
            }
            case DECIMAL -> {
                int scale = DistributionSampler.resolveScale(column, rule);
                BigDecimal min = DistributionSampler.effectiveMin(checks, rule, BigDecimal.ZERO);
                BigDecimal max = DistributionSampler.effectiveMax(checks, rule, BigDecimal.valueOf(9999.99));
                BigDecimal picked = rng.nextBoolean() ? min : max;
                yield picked.setScale(scale, RoundingMode.HALF_UP);
            }
            case DATE -> LocalDate.of(2024, 2, 29);
            case TIMESTAMP -> LocalDateTime.of(2024, 2, 29, 23, 59, 59);
            default -> null;
        };
    }
}
