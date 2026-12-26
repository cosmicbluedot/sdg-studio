package dev.sdg.core.stats;

import java.util.ArrayList;
import java.util.List;
import java.util.random.RandomGenerator;

/**
 * Sealed contract for bounded univariate probability distributions supporting smooth
 * truncated inverse-CDF sampling (no artificial boundary clamping spikes), optional
 * zero-inflation hurdle mass ({@code zeroRate}), exact rank-preserving {@link #cdf(double)}
 * for Gaussian Copula coupling, and live density preview curves.
 */
public sealed interface UnivariateDistribution
        permits UniformDistribution, NormalDistribution, LogNormalDistribution, EmpiricalQuantileDistribution,
                PoissonDistribution, NegativeBinomialDistribution, BetaDistribution, ParetoDistribution,
                WhatIfOverlayDistribution {

    record CurvePoint(double x, String label, double density) {}

    record SummaryStats(
            double min,
            double p10,
            double median,
            double p90,
            double max,
            double mean,
            double stdDev,
            double zeroRate
    ) {}

    String name();

    double min();

    double max();

    /** Fraction of non-null draws emitted as exact {@code 0.0} (in {@code [0, 1]}). */
    double zeroRate();

    /** Cumulative probability on the continuous (truncated) component in {@code [0, 1]}. */
    double cdfContinuous(double x);

    /** Inverse CDF on the continuous (truncated) component for {@code u} in {@code (0, 1)}. */
    double inverseCdfContinuous(double u);

    /**
     * Midpoint-adjusted CDF accounting for optional zero-inflation mass, mapping any
     * observed value {@code x} to an unbiased percentile rank in {@code [0, 1]}.
     */
    default double cdf(double x) {
        double zr = Math.clamp(zeroRate(), 0.0, 1.0);
        if (zr <= 0.0) return Math.clamp(cdfContinuous(x), 0.0, 1.0);
        if (zr >= 1.0) return x < 0.0 ? 0.0 : (x == 0.0 ? 0.5 : 1.0);
        double c = Math.clamp(cdfContinuous(x), 0.0, 1.0);
        if (x < 0.0) return (1.0 - zr) * c;
        if (x == 0.0) return 0.5 * zr + (1.0 - zr) * c;
        return zr + (1.0 - zr) * c;
    }

    /** Maps a uniform percentile {@code u} in {@code (0, 1)} to a sample (respecting {@code zeroRate}). */
    default double sampleFromUniform(double u) {
        double cu = Math.clamp(u, 1e-12, 1.0 - 1e-12);
        double zr = Math.clamp(zeroRate(), 0.0, 1.0);
        if (zr >= 1.0) return Math.clamp(0.0, min(), max());
        if (zr > 0.0) {
            if (cu < zr) return Math.clamp(0.0, min(), max());
            cu = Math.clamp((cu - zr) / (1.0 - zr), 1e-12, 1.0 - 1e-12);
        }
        return Math.clamp(inverseCdfContinuous(cu), min(), max());
    }

    default double sample(RandomGenerator rng) {
        return sampleFromUniform(rng.nextDouble());
    }

    default double sample(dev.sdg.core.generator.CounterRng rng) {
        return sampleFromUniform(rng.nextDouble());
    }

    /** Computes normalized probability density bars across {@code buckets} bins for UI rendering. */
    default List<CurvePoint> previewDensity(int buckets) {
        int n = Math.clamp(buckets, 8, 80);
        double lo = min();
        double hi = max();
        if (hi <= lo || Double.isNaN(lo) || Double.isNaN(hi)) {
            return List.of(new CurvePoint(lo, formatCompact(lo), 1.0));
        }
        double step = (hi - lo) / n;
        double[] masses = new double[n];
        double maxMass = 0.0;
        double prevCdf = cdfContinuous(lo);
        for (int i = 0; i < n; i++) {
            double right = (i == n - 1) ? hi : lo + (i + 1) * step;
            double nextCdf = (i == n - 1) ? 1.0 : cdfContinuous(right);
            masses[i] = Math.max(0.0, nextCdf - prevCdf);
            if (masses[i] > maxMass) maxMass = masses[i];
            prevCdf = nextCdf;
        }
        double norm = maxMass > 0.0 ? maxMass : 1.0;
        List<CurvePoint> pts = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            double mid = lo + (i + 0.5) * step;
            pts.add(new CurvePoint(mid, formatCompact(mid), round4(masses[i] / norm)));
        }
        return pts;
    }

    default SummaryStats summary() {
        double p10 = sampleFromUniform(0.10);
        double med = sampleFromUniform(0.50);
        double p90 = sampleFromUniform(0.90);
        // Fast 99-point midpoint quadrature for truncated mean & stdDev (including zeroRate)
        final int grid = 99;
        double sum = 0.0;
        double sumSq = 0.0;
        for (int i = 0; i < grid; i++) {
            double u = (i + 0.5) / grid;
            double x = sampleFromUniform(u);
            sum += x;
            sumSq += x * x;
        }
        double mean = sum / grid;
        double var = Math.max(0.0, (sumSq / grid) - mean * mean);
        return new SummaryStats(min(), p10, med, p90, max(), mean, Math.sqrt(var), zeroRate());
    }

    static String formatCompact(double v) {
        double av = Math.abs(v);
        if (av >= 1_000_000) return String.format(java.util.Locale.ROOT, "%.1fM", v / 1_000_000.0);
        if (av >= 10_000) return String.format(java.util.Locale.ROOT, "%.1fk", v / 1_000.0);
        if (Math.abs(v - Math.rint(v)) < 1e-6) return String.format(java.util.Locale.ROOT, "%.0f", v);
        if (av >= 100) return String.format(java.util.Locale.ROOT, "%.1f", v);
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }
}
