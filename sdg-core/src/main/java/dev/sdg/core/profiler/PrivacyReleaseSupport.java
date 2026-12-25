package dev.sdg.core.profiler;

import dev.sdg.core.stats.DiscreteGaussianSampler;
import dev.sdg.core.stats.DiscreteGaussianSampler.EntropySource;
import dev.sdg.core.stats.JointExpQuantiles;
import dev.sdg.core.stats.ZcdpBudgetLedger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;

/**
 * Shared zCDP differential privacy (CKS20 discrete Gaussian &amp; {@link JointExpQuantiles}),
 * {@code k}-anonymity suppression, seasonal weight normalization, and rounding primitives used
 * when releasing profiled table and column statistics.
 */
final class PrivacyReleaseSupport {

    private static final double CORRELATION_GRID_SCALE = 1_000.0;

    private PrivacyReleaseSupport() {}

    /** Releases a count noised with exact CKS20 Discrete Gaussian charged against {@code ledger}. */
    static long noisedCount(long raw, ZcdpBudgetLedger ledger, double rho, String label, EntropySource entropy) {
        double spent = ledger.spend(label, rho);
        long noise = DiscreteGaussianSampler.sampleForRho(1.0, spent, entropy);
        return Math.max(0L, raw + noise);
    }

    /** Releases a rate {@code rawRate = count / denom} using CKS20 Discrete Gaussian on the integer numerator. */
    static double releaseRate(
            double rawRate,
            long denom,
            boolean dp,
            ZcdpBudgetLedger ledger,
            double rho,
            String label,
            EntropySource entropy
    ) {
        double rate = Math.clamp(rawRate, 0.0, 1.0);
        if (dp && denom > 0) {
            double spent = ledger.spend(label, rho);
            long rawNumerator = Math.round(rate * denom);
            long noisyNumerator = rawNumerator + DiscreteGaussianSampler.sampleForRho(1.0, spent, entropy);
            rate = Math.clamp((double) noisyNumerator / denom, 0.0, 1.0);
        }
        return round4(rate);
    }

    /** Releases a correlation or lag-1 autocorrelation coefficient in {@code [-0.98, 0.98]} via integer-grid CKS20 noise. */
    static double noisedCorrelation(
            double rawR,
            int sampleSize,
            ZcdpBudgetLedger ledger,
            double rho,
            String label,
            EntropySource entropy
    ) {
        double spent = ledger.spend(label, rho);
        // Scale to 1/1000 integer grid; raw sensitivity 2/n plus rounding sensitivity 1 grid unit
        long scaled = Math.round(Math.clamp(rawR, -1.0, 1.0) * CORRELATION_GRID_SCALE);
        double gridSensitivity = Math.max(1.0, Math.ceil((2.0 / Math.max(1, sampleSize)) * CORRELATION_GRID_SCALE) + 1.0);
        long noise = DiscreteGaussianSampler.sampleForRho(gridSensitivity, spent, entropy);
        return Math.clamp((scaled + noise) / CORRELATION_GRID_SCALE, -0.98, 0.98);
    }

    /** Releases a bounded day shift in {@code [-14, 14]} using CKS20 Discrete Gaussian. */
    static long noisedDayShift(ZcdpBudgetLedger ledger, double rho, String label, EntropySource entropy) {
        double spent = ledger.spend(label, rho);
        long noise = DiscreteGaussianSampler.sampleForRho(1.0, spent, entropy);
        return Math.clamp(noise, -14L, 14L);
    }

    /**
     * Releases differentially private quantiles using {@link JointExpQuantiles} over DP-budgeted
     * geometric bounds + PAVA monotonicity, eliminating data-dependent winsorized bound leaks.
     */
    static double[] privatizeQuantiles(
            double[] activeSorted,
            double[] quantileGrid,
            boolean nonNegativeDomain,
            int k,
            ZcdpBudgetLedger ledger,
            double rho,
            String label,
            EntropySource entropy
    ) {
        double spent = ledger.spend(label, rho);
        return JointExpQuantiles.estimateWithDpBounds(activeSorted, quantileGrid, nonNegativeDomain, k, spent, entropy);
    }

    /**
     * Releases a k-anonymity-filtered histogram; when {@code dp} is enabled, adds independent CKS20
     * Discrete Gaussian noise across disjoint bins (parallel composition -> single {@code rho} spend).
     */
    static Map<String, Long> privatizeCounts(
            Map<String, Long> raw,
            boolean dp,
            ZcdpBudgetLedger ledger,
            double rho,
            String label,
            int k,
            EntropySource entropy
    ) {
        Map<String, Long> grouped = suppressRareBuckets(raw, k);
        if (!dp) {
            return grouped;
        }
        double spent = ledger.spend(label, rho);
        return noiseDisjointBins(grouped, spent, entropy);
    }

    /**
     * Releases a 2D conditional count table where every cell {@code (g, t)} is disjoint across rows,
     * charging a single {@code rho} across the entire table via parallel composition.
     */
    static Map<String, Map<String, Long>> privatizeConditionalCounts(
            Map<String, Map<String, Long>> rawDirected,
            boolean dp,
            ZcdpBudgetLedger ledger,
            double rho,
            String label,
            int k,
            EntropySource entropy
    ) {
        Map<String, Map<String, Long>> filtered = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Long>> e : rawDirected.entrySet()) {
            long total = 0L;
            for (long c : e.getValue().values()) total += c;
            if (total < k) continue;
            Map<String, Long> grouped = suppressRareBuckets(e.getValue(), k);
            if (!grouped.isEmpty()) {
                filtered.put(e.getKey(), grouped);
            }
        }
        if (!dp || filtered.isEmpty()) {
            return filtered;
        }
        double spent = ledger.spend(label, rho);
        Map<String, Map<String, Long>> out = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Long>> e : filtered.entrySet()) {
            Map<String, Long> noisyRow = noiseDisjointBins(e.getValue(), spent, entropy);
            if (!noisyRow.isEmpty()) {
                out.put(e.getKey(), noisyRow);
            }
        }
        return out;
    }

    /** Normalizes disjoint seasonal bin counts (day-of-week, month, hour) with CKS20 noise when DP is enabled. */
    static List<Double> normalizeSeasonal(
            long[] counts,
            boolean dp,
            ZcdpBudgetLedger ledger,
            double rho,
            String label,
            double minRatio,
            EntropySource entropy
    ) {
        double spent = dp ? ledger.spend(label, rho) : 0.0;
        double[] vals = new double[counts.length];
        double sum = 0.0;
        for (int i = 0; i < counts.length; i++) {
            double c = counts[i];
            if (dp) {
                // Disjoint calendar bins: parallel composition gives single rho spend across all bins
                c = Math.max(0.0, c + DiscreteGaussianSampler.sampleForRho(1.0, spent, entropy));
            }
            vals[i] = c;
            sum += c;
        }
        if (sum <= 0.0) return null;
        double mean = sum / vals.length;
        double min = Double.POSITIVE_INFINITY;
        double max = 0.0;
        List<Double> out = new ArrayList<>(vals.length);
        for (double v : vals) {
            double w = round2(v / mean);
            out.add(w);
            if (w < min) min = w;
            if (w > max) max = w;
        }
        if (max <= 0.0) return null;
        double ratio = min > 0.0 ? max / min : Double.POSITIVE_INFINITY;
        return ratio >= minRatio ? out : null;
    }

    // -------------------------------------------------------------------------
    // Backward-compatible package-private overloads (routed via CKS20 + zCDP)
    // -------------------------------------------------------------------------

    static double releaseRate(double rawRate, long denom, boolean dp, double eps, RandomGenerator rng) {
        ZcdpBudgetLedger ledger = dp ? ZcdpBudgetLedger.fromEpsilon(eps) : null;
        double rho = dp ? ledger.rhoTotal() : 0.0;
        return releaseRate(rawRate, denom, dp, ledger, rho, "rate", EntropySource.fromRandomGenerator(rng));
    }

    static double[] privatizeQuantiles(
            double[] activeSorted,
            double[] qVals,
            double rawMin,
            int k,
            double eps,
            RandomGenerator rng
    ) {
        double[] grid = new double[qVals.length];
        for (int i = 0; i < qVals.length; i++) {
            grid[i] = qVals.length == 1 ? 0.5 : (double) i / (qVals.length - 1);
        }
        ZcdpBudgetLedger ledger = ZcdpBudgetLedger.fromEpsilon(eps);
        return privatizeQuantiles(
                activeSorted, grid, false, k, ledger, ledger.rhoTotal(), "quantiles",
                EntropySource.fromRandomGenerator(rng)
        );
    }

    static Map<String, Long> privatizeCounts(
            Map<String, Long> raw,
            boolean dp,
            double eps,
            int k,
            RandomGenerator rng
    ) {
        ZcdpBudgetLedger ledger = dp ? ZcdpBudgetLedger.fromEpsilon(eps) : null;
        double rho = dp ? ledger.rhoTotal() : 0.0;
        return privatizeCounts(raw, dp, ledger, rho, "histogram", k, EntropySource.fromRandomGenerator(rng));
    }

    static List<Double> normalizeSeasonal(
            long[] counts,
            boolean dp,
            double eps,
            double minRatio,
            RandomGenerator rng
    ) {
        ZcdpBudgetLedger ledger = dp ? ZcdpBudgetLedger.fromEpsilon(eps) : null;
        double rho = dp ? ledger.rhoTotal() : 0.0;
        return normalizeSeasonal(counts, dp, ledger, rho, "seasonal", minRatio, EntropySource.fromRandomGenerator(rng));
    }

    private static Map<String, Long> suppressRareBuckets(Map<String, Long> raw, int kThreshold) {
        int k = Math.max(1, kThreshold);
        Map<String, Long> out = new LinkedHashMap<>();
        long other = 0L;
        List<Map.Entry<String, Long>> sorted = new ArrayList<>(raw.entrySet());
        sorted.sort(Comparator.comparingLong(
                (Map.Entry<String, Long> e) -> e.getValue() == null ? 0L : e.getValue()
        ).reversed());
        for (Map.Entry<String, Long> e : sorted) {
            long c = e.getValue() == null ? 0L : Math.max(0L, e.getValue());
            if (c < k) other += c;
            else out.put(e.getKey(), c);
        }
        if (other >= k) {
            out.put(StatisticalProfile.SUPPRESSED_BUCKET, other);
        }
        return out;
    }

    private static Map<String, Long> noiseDisjointBins(
            Map<String, Long> grouped,
            double rho,
            EntropySource entropy
    ) {
        Map<String, Long> out = new LinkedHashMap<>(grouped.size());
        for (Map.Entry<String, Long> e : grouped.entrySet()) {
            long released = Math.max(0L, e.getValue() + DiscreteGaussianSampler.sampleForRho(1.0, rho, entropy));
            if (released > 0L) {
                out.put(e.getKey(), released);
            }
        }
        return out;
    }

    static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
