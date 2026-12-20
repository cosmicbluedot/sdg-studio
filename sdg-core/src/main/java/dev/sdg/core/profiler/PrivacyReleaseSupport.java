package dev.sdg.core.profiler;

import dev.sdg.core.stats.DifferentialPrivacy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;

/**
 * Shared differential privacy, {@code k}-anonymity suppression, seasonal weight normalization,
 * and rounding primitives used when releasing profiled table and column statistics.
 */
final class PrivacyReleaseSupport {

    private PrivacyReleaseSupport() {}

    static long noisedCount(long raw, double eps, RandomGenerator rng) {
        return Math.max(0L, Math.round(raw + DifferentialPrivacy.laplaceNoise(1.0, eps, rng)));
    }

    static double releaseRate(double rawRate, long denom, boolean dp, double eps, RandomGenerator rng) {
        double rate = Math.clamp(rawRate, 0.0, 1.0);
        if (dp && denom > 0) {
            rate = Math.clamp(rate + DifferentialPrivacy.laplaceNoise(1.0 / denom, eps, rng), 0.0, 1.0);
        }
        return round4(rate);
    }

    /**
     * Winsorizes outer bounds using exact order statistics (trimming at least {@code max(k, 1%)}
     * from each tail when enough samples exist) so extreme outlier(s) never leak, then applies
     * domain-scaled Laplace perturbation with PAVA isotonic monotonicity.
     */
    static double[] privatizeQuantiles(
            double[] activeSorted,
            double[] qVals,
            double rawMin,
            int k,
            double eps,
            RandomGenerator rng
    ) {
        int trim = Math.max(1, (int) Math.ceil(activeSorted.length * 0.01));
        if (activeSorted.length >= k * 3 + 10) {
            trim = Math.max(trim, k);
        }
        trim = Math.min(trim, (activeSorted.length - 1) / 3);
        double pLo = activeSorted[trim];
        double pHi = activeSorted[activeSorted.length - 1 - trim];
        double pad = Math.max(0.0, (pHi - pLo) * 0.05);
        double lo = pLo - pad;
        double hi = pHi + pad;
        if (rawMin >= 0.0) lo = Math.max(0.0, lo);
        if (hi <= lo) hi = lo + 1.0;

        double[] clamped = new double[qVals.length];
        for (int qi = 0; qi < qVals.length; qi++) {
            clamped[qi] = Math.clamp(qVals[qi], lo, hi);
        }
        double smoothSens = Math.max(1e-6, (hi - lo) * Math.min(0.15, 2.0 / Math.max(20.0, activeSorted.length)));
        return DifferentialPrivacy.privatizeQuantiles(clamped, smoothSens, eps, lo, hi, rng);
    }

    static Map<String, Long> privatizeCounts(
            Map<String, Long> raw,
            boolean dp,
            double eps,
            int k,
            RandomGenerator rng
    ) {
        if (dp) {
            return DifferentialPrivacy.privatizeHistogram(raw, eps, k, StatisticalProfile.SUPPRESSED_BUCKET, rng);
        }
        Map<String, Long> out = new LinkedHashMap<>();
        long other = 0L;
        List<Map.Entry<String, Long>> sorted = new ArrayList<>(raw.entrySet());
        sorted.sort(java.util.Comparator.comparingLong(
                (Map.Entry<String, Long> e) -> e.getValue() == null ? 0L : e.getValue()
        ).reversed());
        for (Map.Entry<String, Long> e : sorted) {
            long c = e.getValue() == null ? 0L : e.getValue();
            if (c < k) other += c;
            else out.put(e.getKey(), c);
        }
        if (other >= k) out.put(StatisticalProfile.SUPPRESSED_BUCKET, other);
        return out;
    }

    static List<Double> normalizeSeasonal(
            long[] counts,
            boolean dp,
            double eps,
            double minRatio,
            RandomGenerator rng
    ) {
        double[] vals = new double[counts.length];
        double sum = 0.0;
        for (int i = 0; i < counts.length; i++) {
            double c = counts[i];
            if (dp) c = Math.max(0.0, c + DifferentialPrivacy.laplaceNoise(1.0, eps, rng));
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

    static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
