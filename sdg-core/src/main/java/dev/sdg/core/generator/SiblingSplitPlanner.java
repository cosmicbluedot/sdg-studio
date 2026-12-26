package dev.sdg.core.generator;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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

    record FxBalancedEntry(
            Object baseAmount,
            Object foreignAmount,
            Object fxRate,
            String currency,
            boolean isDebit
    ) {}

    private static final List<String> FX_CURRENCIES = List.of("EUR", "GBP", "CAD", "JPY", "CHF", "AUD");
    private static final double[] FX_INIT_RATES = {1.085, 1.265, 0.735, 152.35, 1.125, 0.655};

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

    static List<FxBalancedEntry> fxBalancedPairs(
            BigDecimal baseTotal,
            int count,
            int baseScale,
            BigDecimal minShare,
            boolean useSignedAmounts,
            String baseCurrency,
            ColumnDef baseCol,
            ColumnDef foreignCol,
            ColumnDef fxRateCol,
            RandomGenerator rng
    ) {
        List<BalancedEntry> baseEntries = balancedPairs(
                baseTotal, count, baseScale, minShare, useSignedAmounts, baseCol, rng);
        if (baseEntries.isEmpty()) return List.of();

        int safeBaseScale = Math.max(0, Math.min(baseScale, 6));
        int foreignScale = resolveScale(foreignCol, safeBaseScale);
        int fxScale = resolveFxScale(fxRateCol);
        String effectiveBaseCurr = (baseCurrency == null || baseCurrency.isBlank())
                ? "USD"
                : baseCurrency.trim().toUpperCase(Locale.ROOT);

        List<FxBalancedEntry> out = new ArrayList<>(baseEntries.size());
        for (BalancedEntry entry : baseEntries) {
            BigDecimal signedBase = toBigDecimal(entry.amount(), safeBaseScale);
            boolean neg = signedBase.signum() < 0;
            BigDecimal absBase = signedBase.abs();

            String curr;
            BigDecimal initRate;
            if (rng.nextInt(4) == 0) {
                curr = effectiveBaseCurr;
                initRate = BigDecimal.ONE;
            } else {
                int pick = rng.nextInt(FX_CURRENCIES.size());
                curr = FX_CURRENCIES.get(pick);
                if (curr.equals(effectiveBaseCurr)) {
                    initRate = BigDecimal.ONE;
                } else {
                    double jitter = 0.96 + rng.nextDouble() * 0.08;
                    initRate = BigDecimal.valueOf(FX_INIT_RATES[pick] * jitter);
                }
            }

            BigDecimal absForeign;
            BigDecimal fxRate;
            if (absBase.signum() == 0) {
                absForeign = BigDecimal.ZERO.setScale(foreignScale, RoundingMode.HALF_UP);
                fxRate = BigDecimal.ONE.setScale(fxScale, RoundingMode.HALF_UP);
            } else if (initRate.compareTo(BigDecimal.ONE) == 0) {
                absForeign = absBase.setScale(foreignScale, RoundingMode.HALF_UP);
                if (absForeign.multiply(BigDecimal.ONE).setScale(safeBaseScale, RoundingMode.HALF_UP).compareTo(absBase) == 0) {
                    fxRate = BigDecimal.ONE.setScale(fxScale, RoundingMode.HALF_UP);
                } else {
                    absForeign = absBase;
                    fxRate = BigDecimal.ONE.setScale(fxScale, RoundingMode.HALF_UP);
                }
            } else {
                absForeign = absBase.divide(initRate, foreignScale, RoundingMode.HALF_UP);
                if (absForeign.signum() == 0) {
                    absForeign = absBase;
                    fxRate = BigDecimal.ONE.setScale(fxScale, RoundingMode.HALF_UP);
                } else {
                    fxRate = absBase.divide(absForeign, fxScale, RoundingMode.HALF_UP);
                    if (absForeign.multiply(fxRate).setScale(safeBaseScale, RoundingMode.HALF_UP).compareTo(absBase) != 0) {
                        BigDecimal ulp = BigDecimal.ONE.movePointLeft(fxScale);
                        BigDecimal up = fxRate.add(ulp);
                        BigDecimal down = fxRate.subtract(ulp);
                        if (absForeign.multiply(up).setScale(safeBaseScale, RoundingMode.HALF_UP).compareTo(absBase) == 0) {
                            fxRate = up;
                        } else if (down.signum() > 0 && absForeign.multiply(down).setScale(safeBaseScale, RoundingMode.HALF_UP).compareTo(absBase) == 0) {
                            fxRate = down;
                        } else {
                            absForeign = absBase;
                            fxRate = BigDecimal.ONE.setScale(fxScale, RoundingMode.HALF_UP);
                        }
                    }
                }
            }

            BigDecimal signedForeign = neg ? absForeign.negate() : absForeign;
            out.add(new FxBalancedEntry(
                    entry.amount(),
                    coerceNumeric(signedForeign, foreignCol),
                    coerceNumeric(fxRate, fxRateCol),
                    curr,
                    entry.isDebit()
            ));
        }
        return out;
    }

    private static int resolveFxScale(ColumnDef fxRateCol) {
        if (fxRateCol != null && fxRateCol.scale() != null && fxRateCol.scale() >= 6) {
            return Math.min(8, fxRateCol.scale());
        }
        return 8;
    }

    private static BigDecimal toBigDecimal(Object val, int scale) {
        if (val instanceof BigDecimal bd) return bd.setScale(scale, RoundingMode.HALF_UP);
        if (val instanceof Number n) return BigDecimal.valueOf(n.doubleValue()).setScale(scale, RoundingMode.HALF_UP);
        return new BigDecimal(String.valueOf(val)).setScale(scale, RoundingMode.HALF_UP);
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
