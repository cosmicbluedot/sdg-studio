package dev.sdg.core.generator;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleSupplier;
import java.util.random.RandomGenerator;

/**
 * Exact integer minor-unit partitioner for {@link dev.sdg.core.config.SiblingSplitConfig}.
 * <p>
 * Guarantees that sibling numeric allocations sum to the exact target total down to the smallest
 * decimal unit (e.g. {@code 0.01} or {@code 1}) with zero floating-point drift, and supports
 * double-entry {@code BALANCED_PAIRS} where {@code SUM(debits) == SUM(credits)}.
 */
final class SiblingSplitPlanner {

    record BalancedEntry(Object amount, boolean isDebit) {}

    private SiblingSplitPlanner() {}

    /**
     * Partitions {@code targetTotal} into {@code count} deterministic shares at {@code scale}
     * decimal places whose exact sum equals {@code targetTotal}.
     */
    static List<BigDecimal> partitionExact(
            BigDecimal targetTotal,
            int count,
            int scale,
            BigDecimal minShare,
            RandomGenerator rng
    ) {
        return partitionExact(targetTotal, count, scale, minShare, null, rng);
    }

    /**
     * Partitions {@code targetTotal} into {@code count} deterministic shares whose exact sum
     * equals {@code targetTotal}, optionally using {@code weightSupplier} (e.g. a configured
     * statistical curve) so both the relative shape and exact sum hold simultaneously.
     */
    static List<BigDecimal> partitionExact(
            BigDecimal targetTotal,
            int count,
            int scale,
            BigDecimal minShare,
            DoubleSupplier weightSupplier,
            RandomGenerator rng
    ) {
        if (count <= 0) return List.of();
        int safeScale = Math.max(0, Math.min(scale, 6));
        BigDecimal scaledTarget = targetTotal.setScale(safeScale, RoundingMode.HALF_UP);
        long totalUnits = scaledTarget.movePointRight(safeScale).longValueExact();

        if (count == 1) {
            return List.of(scaledTarget);
        }

        boolean negative = totalUnits < 0;
        long absTotal = Math.abs(totalUnits);

        long minUnits = 0L;
        if (minShare != null && minShare.signum() > 0) {
            long requestedMin = minShare.setScale(safeScale, RoundingMode.HALF_UP)
                    .movePointRight(safeScale).longValue();
            minUnits = Math.min(requestedMin, absTotal / count);
        }

        long remaining = absTotal - (minUnits * count);
        long[] units = new long[count];
        for (int i = 0; i < count; i++) {
            units[i] = minUnits;
        }

        if (remaining > 0) {
            double[] weights = new double[count];
            double weightSum = 0.0;
            for (int i = 0; i < count; i++) {
                double w = (weightSupplier != null) ? Math.abs(weightSupplier.getAsDouble()) : (0.15 + rng.nextDouble());
                if (!Double.isFinite(w) || w <= 1e-6) w = 0.01;
                weights[i] = w;
                weightSum += w;
            }

            long distributed = 0L;
            for (int i = 0; i < count - 1; i++) {
                long share = (long) Math.floor((weights[i] / weightSum) * remaining);
                share = Math.min(share, remaining - distributed);
                units[i] += share;
                distributed += share;
            }
            units[count - 1] += (remaining - distributed);
        }

        List<BigDecimal> result = new ArrayList<>(count);
        for (long u : units) {
            long signed = negative ? -u : u;
            result.add(BigDecimal.valueOf(signed, safeScale));
        }
        return result;
    }

    /**
     * Generates {@code count} balanced double-entry ledger entries where {@code SUM(debits) == SUM(credits)}.
     * When {@code useSignedAmounts} is {@code true}, debits are positive and credits are negative
     * (so total algebraic sum is exactly {@code 0}).
     */
    static List<BalancedEntry> balancedPairs(
            BigDecimal baseTotal,
            int count,
            int scale,
            BigDecimal minShare,
            boolean useSignedAmounts,
            ColumnDef targetCol,
            RandomGenerator rng
    ) {
        if (count <= 0) return List.of();
        int safeScale = Math.max(0, Math.min(scale, 6));
        if (count == 1) {
            Object zero = coerceNumeric(BigDecimal.ZERO.setScale(safeScale, RoundingMode.HALF_UP), targetCol);
            return List.of(new BalancedEntry(zero, true));
        }

        int debitCount = (count == 2) ? 1 : rng.nextInt(1, count);
        int creditCount = count - debitCount;
        BigDecimal positiveTotal = (baseTotal != null && baseTotal.signum() > 0)
                ? baseTotal
                : BigDecimal.valueOf(rng.nextInt(100, 10_000));

        List<BigDecimal> debits = partitionExact(positiveTotal, debitCount, safeScale, minShare, rng);
        List<BigDecimal> credits = partitionExact(positiveTotal, creditCount, safeScale, minShare, rng);

        List<BalancedEntry> entries = new ArrayList<>(count);
        for (BigDecimal d : debits) {
            entries.add(new BalancedEntry(coerceNumeric(d, targetCol), true));
        }
        for (BigDecimal c : credits) {
            BigDecimal val = useSignedAmounts ? c.negate() : c;
            entries.add(new BalancedEntry(coerceNumeric(val, targetCol), false));
        }
        return entries;
    }

    static Object coerceNumeric(BigDecimal bd, ColumnDef col) {
        if (col == null) return bd;
        return switch (col.logicalType()) {
            case INTEGER -> bd.setScale(0, RoundingMode.HALF_UP).intValue();
            case BIGINT -> bd.setScale(0, RoundingMode.HALF_UP).longValue();
            case DOUBLE -> bd.doubleValue();
            case DECIMAL -> {
                int s = col.scale() != null ? col.scale() : bd.scale();
                yield bd.setScale(s, RoundingMode.HALF_UP);
            }
            default -> bd.toPlainString();
        };
    }

    static int resolveScale(ColumnDef col, Integer configuredScale) {
        if (configuredScale != null) return Math.max(0, configuredScale);
        if (col == null) return 2;
        if (col.logicalType() == LogicalType.INTEGER || col.logicalType() == LogicalType.BIGINT) return 0;
        return col.scale() != null ? col.scale() : 2;
    }
}
