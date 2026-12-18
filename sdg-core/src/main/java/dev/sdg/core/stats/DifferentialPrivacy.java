package dev.sdg.core.stats;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.random.RandomGenerator;

/**
 * Pure-Java {@code epsilon}-differential privacy primitives (Laplace mechanism) and
 * {@code k}-anonymity rare-category suppression with Pool-Adjacent-Violators (PAVA)
 * isotonic post-processing to preserve monotonicity of privatized quantile vectors.
 * <p>
 * Note: Callers are responsible for passing the true global L1 {@code sensitivity}
 * of the statistic being released (e.g., {@code 1.0} for histogram counts).
 */
public final class DifferentialPrivacy {

    private DifferentialPrivacy() {}

    /**
     * Draws calibrated zero-mean {@code Laplace(0, sensitivity / epsilon)} noise via inverse CDF.
     *
     * @throws IllegalArgumentException if {@code epsilon <= 0} or {@code sensitivity < 0}
     */
    public static double laplaceNoise(double sensitivity, double epsilon, RandomGenerator rng) {
        if (!Double.isFinite(sensitivity) || sensitivity < 0.0) {
            throw new IllegalArgumentException("sensitivity must be finite and >= 0");
        }
        if (!Double.isFinite(epsilon) || epsilon <= 0.0) {
            throw new IllegalArgumentException("epsilon must be finite and > 0");
        }
        if (sensitivity == 0.0) return 0.0;
        double scale = sensitivity / epsilon;
        // Uniform in (-0.5, 0.5) strictly excluding endpoints
        double u = Math.clamp(rng.nextDouble() - 0.5, -0.5 + 1e-15, 0.5 - 1e-15);
        return -scale * Math.signum(u) * Math.log(1.0 - 2.0 * Math.abs(u));
    }

    /**
     * Releases a privacy-preserving histogram: rolls categories below {@code kThreshold} into
     * {@code suppressedLabel} (omitting it too if the combined tail is still {@code < kThreshold}),
     * adds independent {@code Laplace(1, epsilon)} noise (disjoint-bin parallel composition gives
     * total {@code epsilon}-DP), and rounds/clamps to non-negative counts.
     */
    public static Map<String, Long> privatizeHistogram(
            Map<String, Long> rawCounts,
            double epsilon,
            int kThreshold,
            String suppressedLabel,
            RandomGenerator rng
    ) {
        int k = Math.max(1, kThreshold);
        Map<String, Long> grouped = new LinkedHashMap<>();
        long suppressedSum = 0L;
        for (Map.Entry<String, Long> e : rawCounts.entrySet()) {
            long c = e.getValue() == null ? 0L : Math.max(0L, e.getValue());
            if (c < k) {
                suppressedSum += c;
            } else {
                grouped.put(e.getKey(), c);
            }
        }
        if (suppressedSum >= k && suppressedLabel != null && !suppressedLabel.isBlank()) {
            grouped.merge(suppressedLabel, suppressedSum, Long::sum);
        }
        Map<String, Long> out = new LinkedHashMap<>(grouped.size());
        for (Map.Entry<String, Long> e : grouped.entrySet()) {
            double noisy = e.getValue() + laplaceNoise(1.0, epsilon, rng);
            long released = Math.max(0L, Math.round(noisy));
            if (released > 0L) out.put(e.getKey(), released);
        }
        return out;
    }

    /**
     * Adds per-coordinate Laplace noise splitting total {@code epsilon} evenly across all
     * {@code m} quantiles (basic sequential composition: {@code eps_i = epsilon / m}),
     * clamps to {@code [minBound, maxBound]}, and applies PAVA isotonic regression
     * (post-processing preserves {@code epsilon}-DP) so the output stays non-decreasing.
     */
    public static double[] privatizeQuantiles(
            double[] sortedQuantiles,
            double perQuantileSensitivity,
            double totalEpsilon,
            double minBound,
            double maxBound,
            RandomGenerator rng
    ) {
        int m = sortedQuantiles.length;
        if (m == 0) return new double[0];
        if (!Double.isFinite(totalEpsilon) || totalEpsilon <= 0.0) {
            throw new IllegalArgumentException("totalEpsilon must be > 0");
        }
        double lo = Math.min(minBound, maxBound);
        double hi = Math.max(minBound, maxBound);
        double epsEach = totalEpsilon / m;
        double[] noisy = new double[m];
        for (int i = 0; i < m; i++) {
            noisy[i] = Math.clamp(sortedQuantiles[i] + laplaceNoise(perQuantileSensitivity, epsEach, rng), lo, hi);
        }
        return isotonicNonDecreasing(noisy);
    }

    /** O(m) Pool-Adjacent-Violators Algorithm (PAVA) for L2-optimal non-decreasing projection. */
    public static double[] isotonicNonDecreasing(double[] y) {
        int n = y.length;
        double[] vals = new double[n];
        int[] weights = new int[n];
        int top = 0;
        for (double v : y) {
            vals[top] = v;
            weights[top] = 1;
            top++;
            while (top >= 2 && vals[top - 2] > vals[top - 1]) {
                int w = weights[top - 2] + weights[top - 1];
                vals[top - 2] = (vals[top - 2] * weights[top - 2] + vals[top - 1] * weights[top - 1]) / w;
                weights[top - 2] = w;
                top--;
            }
        }
        double[] out = new double[n];
        int idx = 0;
        for (int b = 0; b < top; b++) {
            for (int c = 0; c < weights[b]; c++) {
                out[idx++] = vals[b];
            }
        }
        return out;
    }
}
