package dev.sdg.core.stats;

import dev.sdg.core.stats.DiscreteGaussianSampler.EntropySource;

import java.util.Arrays;
import java.util.Objects;
import java.util.random.RandomGenerator;

/**
 * Differentially private quantile estimation via recursive log-space Gumbel-max exponential
 * mechanism with Pool-Adjacent-Violators (PAVA) isotonic monotonicity post-processing.
 * <p>
 * Supports both explicit public bounds {@code [lowerBound, upperBound]} and DP-budgeted bounds
 * derived from a fixed, data-independent geometric bin histogram noised with exact CKS20
 * {@link DiscreteGaussianSampler} — eliminating raw data-dependent winsorized bound leaks.
 * <p>
 * Privacy accounting (replace-one and add/remove zCDP):
 * <ul>
 *   <li>Each exponential-mechanism step has rank utility sensitivity {@code Delta_u = 1} and
 *       bounded range {@code 2 * beta}, consuming {@code 0.5 * beta^2}-zCDP.</li>
 *   <li>Recursive binary splitting across {@code m} quantiles has tree depth {@code D = ceil(log2(m + 1))};
 *       spending {@code rho / (2*D - 1)} per call guarantees total cost {@code <= rho}-zCDP under
 *       both add/remove and replace-one adjacency.</li>
 * </ul>
 */
public final class JointExpQuantiles {

    private static final double[] SIGNED_BIN_EDGES = buildSignedBinEdges();
    private static final int SIGNED_ZERO_BIN_IDX = findZeroBinIndex(SIGNED_BIN_EDGES);
    private static final double[] NON_NEGATIVE_BIN_EDGES = buildNonNegativeBinEdges();

    private static final double BOUNDS_BUDGET_SHARE = 0.35;
    private static final double FALSE_POSITIVE_ALPHA = 0.001;

    private JointExpQuantiles() {}

    /** Estimates DP quantiles over explicit public bounds using {@link EntropySource#secureRandom()}. */
    public static double[] estimate(
            double[] sortedValues,
            double[] quantiles,
            double lowerBound,
            double upperBound,
            double rhoBudget
    ) {
        return estimate(sortedValues, quantiles, lowerBound, upperBound, rhoBudget, EntropySource.secureRandom());
    }

    /** Estimates DP quantiles over explicit public bounds using a {@link RandomGenerator}. */
    public static double[] estimate(
            double[] sortedValues,
            double[] quantiles,
            double lowerBound,
            double upperBound,
            double rhoBudget,
            RandomGenerator rng
    ) {
        return estimate(sortedValues, quantiles, lowerBound, upperBound, rhoBudget, EntropySource.fromRandomGenerator(rng));
    }

    /**
     * Estimates DP quantiles over explicit public bounds {@code [lowerBound, upperBound]} via
     * recursive log-space Gumbel-max exponential mechanism + PAVA monotonicity.
     */
    public static double[] estimate(
            double[] sortedValues,
            double[] quantiles,
            double lowerBound,
            double upperBound,
            double rhoBudget,
            EntropySource entropy
    ) {
        Objects.requireNonNull(sortedValues, "sortedValues must not be null");
        Objects.requireNonNull(quantiles, "quantiles must not be null");
        Objects.requireNonNull(entropy, "entropy must not be null");
        if (!Double.isFinite(lowerBound) || !Double.isFinite(upperBound)) {
            throw new IllegalArgumentException("bounds must be finite");
        }
        if (!Double.isFinite(rhoBudget) || rhoBudget <= 0.0) {
            throw new IllegalArgumentException("rhoBudget must be finite and > 0");
        }
        int m = quantiles.length;
        if (m == 0) {
            return new double[0];
        }
        for (int i = 0; i < m; i++) {
            double q = quantiles[i];
            if (!Double.isFinite(q) || q < 0.0 || q > 1.0) {
                throw new IllegalArgumentException("quantiles must be finite and in [0, 1]");
            }
            if (i > 0 && q < quantiles[i - 1]) {
                throw new IllegalArgumentException("quantiles must be non-decreasing");
            }
        }

        double lo = Math.min(lowerBound, upperBound);
        double hi = Math.max(lowerBound, upperBound);
        if (hi <= lo) {
            double[] flat = new double[m];
            Arrays.fill(flat, lo);
            return flat;
        }

        double[] clamped = new double[sortedValues.length];
        for (int i = 0; i < sortedValues.length; i++) {
            clamped[i] = Math.clamp(sortedValues[i], lo, hi);
        }
        Arrays.sort(clamped);

        int depth = treeDepth(m);
        double rhoPerCall = rhoBudget / (2.0 * depth - 1.0);
        double beta = Math.sqrt(2.0 * rhoPerCall);

        double[] rawOut = new double[m];
        fillRecursive(clamped, 0, clamped.length, lo, hi, quantiles, 0, m - 1, 0.0, 1.0, beta, entropy, rawOut);
        double[] mono = isotonicNonDecreasing(rawOut);
        for (int i = 0; i < m; i++) {
            mono[i] = Math.clamp(mono[i], lo, hi);
        }
        return mono;
    }

    /** O(m) Pool-Adjacent-Violators Algorithm (PAVA) for L2-optimal non-decreasing projection. */
    public static double[] isotonicNonDecreasing(double[] y) {
        Objects.requireNonNull(y, "y must not be null");
        int n = y.length;
        if (n == 0) {
            return new double[0];
        }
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

    /**
     * Estimates DP quantiles without caller-supplied bounds by first spending {@code 35%} of
     * {@code rhoBudget} on a DP-noised public geometric-bin histogram to select bounds, then
     * spending the remaining {@code 65%} on log-space Gumbel-max exponential-mechanism quantiles.
     */
    public static double[] estimateWithDpBounds(
            double[] sortedValues,
            double[] quantiles,
            boolean nonNegativeDomain,
            int kThreshold,
            double rhoBudget,
            EntropySource entropy
    ) {
        Objects.requireNonNull(sortedValues, "sortedValues must not be null");
        Objects.requireNonNull(quantiles, "quantiles must not be null");
        Objects.requireNonNull(entropy, "entropy must not be null");
        if (!Double.isFinite(rhoBudget) || rhoBudget <= 0.0) {
            throw new IllegalArgumentException("rhoBudget must be finite and > 0");
        }
        if (quantiles.length == 0) {
            return new double[0];
        }
        double rhoBounds = rhoBudget * BOUNDS_BUDGET_SHARE;
        double rhoQuantiles = rhoBudget - rhoBounds;
        double[] bounds = estimateBoundsDp(sortedValues, nonNegativeDomain, kThreshold, rhoBounds, entropy);
        return estimate(sortedValues, quantiles, bounds[0], bounds[1], rhoQuantiles, entropy);
    }

    /**
     * Estimates DP data-independent-grid bounds {@code [lo, hi]} using CKS20 discrete Gaussian
     * noise over fixed public geometric bins (replace-one L2 sensitivity {@code sqrt(2)},
     * so {@code sigma^2 = 1 / rhoBounds}).
     */
    public static double[] estimateBoundsDp(
            double[] values,
            boolean nonNegativeDomain,
            int kThreshold,
            double rhoBounds,
            EntropySource entropy
    ) {
        Objects.requireNonNull(values, "values must not be null");
        Objects.requireNonNull(entropy, "entropy must not be null");
        if (!Double.isFinite(rhoBounds) || rhoBounds <= 0.0) {
            throw new IllegalArgumentException("rhoBounds must be finite and > 0");
        }
        double[] edges = nonNegativeDomain ? NON_NEGATIVE_BIN_EDGES : SIGNED_BIN_EDGES;
        int bins = edges.length - 1;
        long[] counts = new long[bins];
        for (double v : values) {
            if (!Double.isFinite(v)) continue;
            counts[findBin(edges, v)]++;
        }

        // Replace-one L2 sensitivity is sqrt(2) -> sigma^2 = (sqrt(2))^2 / (2 * rhoBounds) = 1 / rhoBounds = 1^2 / (2 * 0.5 * rhoBounds)
        double sigma = Math.sqrt(1.0 / rhoBounds);
        double threshold = Math.max(Math.max(1, kThreshold), sigma * Math.sqrt(2.0 * Math.log(bins / FALSE_POSITIVE_ALPHA)));

        long[] noisy = new long[bins];
        int loIdx = -1;
        int hiIdx = -1;
        for (int b = 0; b < bins; b++) {
            long nVal = counts[b] + DiscreteGaussianSampler.sampleForRho(1.0, rhoBounds * 0.5, entropy);
            noisy[b] = nVal;
            if (nVal >= threshold) {
                if (loIdx < 0) loIdx = b;
                hiIdx = b;
            }
        }
        if (loIdx >= 0) {
            return new double[]{edges[loIdx], edges[hiIdx + 1]};
        }
        // Pure post-processing fallback when all bins sit below the DP noise floor
        int anchorIdx = nonNegativeDomain ? 0 : SIGNED_ZERO_BIN_IDX;
        int bestIdx = anchorIdx;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int b = 0; b < bins; b++) {
            double score = noisy[b] - 0.5 * sigma * Math.abs(b - anchorIdx);
            if (score > bestScore) {
                bestScore = score;
                bestIdx = b;
            }
        }
        return new double[]{edges[bestIdx], edges[bestIdx + 1]};
    }

    private static void fillRecursive(
            double[] clamped,
            int startIdx,
            int endIdx,
            double subLo,
            double subHi,
            double[] quantiles,
            int qLo,
            int qHi,
            double qRangeLo,
            double qRangeHi,
            double beta,
            EntropySource entropy,
            double[] out
    ) {
        if (qLo > qHi) {
            return;
        }
        int mid = (qLo + qHi) >>> 1;
        double qMid = quantiles[mid];
        double localQ = (qRangeHi > qRangeLo) ? Math.clamp((qMid - qRangeLo) / (qRangeHi - qRangeLo), 0.0, 1.0) : 0.5;
        double est = sampleSingleQuantile(clamped, startIdx, endIdx, subLo, subHi, localQ, beta, entropy);
        out[mid] = est;

        if (qLo < mid || mid < qHi) {
            int splitIdx = upperBound(clamped, startIdx, endIdx, est);
            if (qLo < mid) {
                fillRecursive(clamped, startIdx, splitIdx, subLo, est, quantiles, qLo, mid - 1, qRangeLo, qMid, beta, entropy, out);
            }
            if (mid < qHi) {
                fillRecursive(clamped, splitIdx, endIdx, est, subHi, quantiles, mid + 1, qHi, qMid, qRangeHi, beta, entropy, out);
            }
        }
    }

    /** Log-space Gumbel-max exponential mechanism for a single quantile over {@code [subLo, subHi]}. */
    private static double sampleSingleQuantile(
            double[] clamped,
            int startIdx,
            int endIdx,
            double subLo,
            double subHi,
            double localQ,
            double beta,
            EntropySource entropy
    ) {
        if (subHi <= subLo) {
            return subLo;
        }
        int n = endIdx - startIdx;
        if (n == 0) {
            return subLo + nextUnitDouble(entropy) * (subHi - subLo);
        }
        double targetRank = localQ * n;
        double bestScore = Double.NEGATIVE_INFINITY;
        double bestA = subLo;
        double bestB = subHi;

        for (int i = 0; i <= n; i++) {
            double a = (i == 0) ? subLo : clamped[startIdx + i - 1];
            double b = (i == n) ? subHi : clamped[startIdx + i];
            double width = b - a;
            if (width <= 0.0) {
                continue;
            }
            double logWeight = Math.log(width) - beta * Math.abs(i - targetRank);
            double score = logWeight + sampleStandardGumbel(entropy);
            if (score > bestScore) {
                bestScore = score;
                bestA = a;
                bestB = b;
            }
        }
        return bestA + nextUnitDouble(entropy) * (bestB - bestA);
    }

    private static double sampleStandardGumbel(EntropySource entropy) {
        double u = Math.clamp(nextUnitDouble(entropy), 1e-15, 1.0 - 1e-15);
        return -Math.log(-Math.log(u));
    }

    private static double nextUnitDouble(EntropySource entropy) {
        byte[] buf = new byte[8];
        entropy.nextBytes(buf);
        long v = 0L;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (buf[i] & 0xFFL);
        }
        return (v >>> 11) * 0x1.0p-53;
    }

    private static int treeDepth(int m) {
        int d = 0;
        int rem = m;
        while (rem > 0) {
            d++;
            rem >>>= 1;
        }
        return d;
    }

    private static int upperBound(double[] arr, int from, int to, double key) {
        int lo = from;
        int hi = to;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (arr[mid] <= key) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private static int findBin(double[] edges, double v) {
        int bins = edges.length - 1;
        if (v <= edges[0]) return 0;
        if (v >= edges[bins]) return bins - 1;
        int lo = 0;
        int hi = bins - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (edges[mid] <= v) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return lo;
    }

    private static double[] buildSignedBinEdges() {
        int maxExp = 34;
        // Negative powers -2^34 .. -1, (-1, -0.0625), (-0.0625, 0.0625), (0.0625, 1), 1 .. 2^34
        int totalEdges = (maxExp + 1) + 1 + 1 + (maxExp + 1);
        double[] edges = new double[totalEdges];
        int idx = 0;
        for (int e = maxExp; e >= 0; e--) {
            edges[idx++] = -Math.scalb(1.0, e);
        }
        edges[idx++] = -0.0625;
        edges[idx++] = 0.0625;
        for (int e = 0; e <= maxExp; e++) {
            edges[idx++] = Math.scalb(1.0, e);
        }
        return edges;
    }

    private static int findZeroBinIndex(double[] edges) {
        for (int i = 0; i < edges.length - 1; i++) {
            if (edges[i] <= 0.0 && edges[i + 1] >= 0.0) {
                return i;
            }
        }
        return edges.length / 2;
    }

    private static double[] buildNonNegativeBinEdges() {
        int maxExp = 20; // up to 2^20 = 1,048,576
        double[] edges = new double[maxExp + 2];
        edges[0] = 0.0;
        for (int e = 0; e <= maxExp; e++) {
            edges[e + 1] = Math.scalb(1.0, e);
        }
        return edges;
    }
}
