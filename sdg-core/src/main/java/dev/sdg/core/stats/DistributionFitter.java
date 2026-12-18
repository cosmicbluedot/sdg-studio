package dev.sdg.core.stats;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Automatic univariate curve selector scoring {@code NORMAL}, {@code LOG_NORMAL}, and
 * {@code EMPIRICAL} candidate distributions via Kolmogorov–Smirnov distance against
 * observed quantiles (zero raw rows persisted).
 */
public final class DistributionFitter {

    public record FitResult(
            String recommendedDistribution,
            UnivariateDistribution distribution,
            double ksDistance,
            double fitScorePct,
            String explanation
    ) {}

    private DistributionFitter() {}

    /**
     * Fits the best curve to a list of sorted {@code (probability, value)} quantiles plus
     * optional {@code zeroRate}. Prefers parsimonious parametric curves ({@code NORMAL} /
     * {@code LOG_NORMAL}) when their KS distance is within {@code 0.04} of the empirical curve,
     * and falls back to {@code EMPIRICAL} for bimodal or irregular real-world shapes.
     */
    public static FitResult fitFromQuantiles(
            List<EmpiricalQuantileDistribution.Quantile> quantiles,
            double zeroRate
    ) {
        EmpiricalQuantileDistribution empirical =
                new EmpiricalQuantileDistribution(Double.NaN, Double.NaN, quantiles, zeroRate);
        double min = empirical.min();
        double max = empirical.max();
        if (max <= min) {
            UniformDistribution u = new UniformDistribution(min, max, zeroRate);
            return new FitResult("UNIFORM", u, 0.0, 100.0, "Constant value (" + UnivariateDistribution.formatCompact(min) + ")");
        }

        double p10 = empirical.inverseCdfContinuous(0.10);
        double p25 = empirical.inverseCdfContinuous(0.25);
        double p50 = empirical.inverseCdfContinuous(0.50);
        double p75 = empirical.inverseCdfContinuous(0.75);
        double p90 = empirical.inverseCdfContinuous(0.90);

        // Candidate 1: Normal (robust median + IQR/P10-P90 spread)
        double normSigma = (p90 > p10)
                ? (p90 - p10) / (2.0 * NormalMath.Z_90)
                : Math.max(1e-6, (p75 - p25) / 1.34898);
        NormalDistribution normal = new NormalDistribution(min, max, p50, Math.max(1e-6, normSigma), zeroRate);
        double ksNormal = ksBetween(empirical, normal);

        // Candidate 2: Log-Normal (when strictly positive median & non-negative lower bound)
        LogNormalDistribution logNormal = null;
        double ksLogNormal = Double.POSITIVE_INFINITY;
        if (min >= 0.0 && p50 > 0.0) {
            double lnSigma = (p10 > 0.0 && p90 > p10)
                    ? Math.log(p90 / p10) / (2.0 * NormalMath.Z_90)
                    : (p90 > p50 ? Math.log(p90 / p50) / NormalMath.Z_90 : 0.75);
            lnSigma = Math.clamp(lnSigma, 0.05, 3.0);
            logNormal = new LogNormalDistribution(min, max, 0.0, Math.log(p50), lnSigma, zeroRate);
            ksLogNormal = ksBetween(empirical, logNormal);
        }

        // Candidate 3: Uniform
        UniformDistribution uniform = new UniformDistribution(min, max, zeroRate);
        double ksUniform = ksBetween(empirical, uniform);

        double bestParamKs = Math.min(ksUniform, Math.min(ksNormal, ksLogNormal));
        if (bestParamKs <= 0.055) {
            if (ksUniform <= ksNormal && ksUniform <= ksLogNormal) {
                return result("UNIFORM", uniform, ksUniform, "Flat distribution across ["
                        + UnivariateDistribution.formatCompact(min) + ", " + UnivariateDistribution.formatCompact(max) + "]");
            }
            if (logNormal != null && ksLogNormal < ksNormal) {
                return result("LOG_NORMAL", logNormal, ksLogNormal, String.format(Locale.ROOT,
                        "Right-skewed curve (median %s, P90 %s)",
                        UnivariateDistribution.formatCompact(p50), UnivariateDistribution.formatCompact(p90)));
            }
            return result("NORMAL", normal, ksNormal, String.format(Locale.ROOT,
                    "Bell curve (median %s, spread ±%s)",
                    UnivariateDistribution.formatCompact(p50), UnivariateDistribution.formatCompact(normSigma)));
        }

        return new FitResult("EMPIRICAL", empirical, 0.0, 100.0,
                String.format(Locale.ROOT, "Irregular / multi-modal curve (median %s) — fitted exact percentile curve",
                        UnivariateDistribution.formatCompact(p50)));
    }

    /** Convenience helper fitting directly from an in-memory numeric sample array. */
    public static FitResult fitFromSamples(double[] rawSamples) {
        if (rawSamples == null || rawSamples.length == 0) {
            UniformDistribution u = new UniformDistribution(0, 100, 0);
            return new FitResult("UNIFORM", u, 0.0, 100.0, "No samples available");
        }
        int total = 0;
        int zeros = 0;
        for (double v : rawSamples) {
            if (Double.isFinite(v)) {
                total++;
                if (v == 0.0) zeros++;
            }
        }
        if (total == 0) {
            UniformDistribution u = new UniformDistribution(0, 100, 0);
            return new FitResult("UNIFORM", u, 0.0, 100.0, "No finite samples available");
        }
        double zeroRate = (double) zeros / total;
        boolean hurdle = zeroRate >= 0.15 && zeroRate < 1.0;
        double[] active = hurdle
                ? Arrays.stream(rawSamples).filter(v -> Double.isFinite(v) && v != 0.0).sorted().toArray()
                : Arrays.stream(rawSamples).filter(Double::isFinite).sorted().toArray();

        EmpiricalQuantileDistribution emp = EmpiricalQuantileDistribution.fromSamples(active);
        double[] grid = {0.0, 0.05, 0.10, 0.20, 0.30, 0.40, 0.50, 0.60, 0.70, 0.80, 0.90, 0.95, 1.0};
        List<EmpiricalQuantileDistribution.Quantile> qs = Arrays.stream(grid)
                .mapToObj(p -> new EmpiricalQuantileDistribution.Quantile(p, emp.inverseCdfContinuous(p)))
                .toList();
        return fitFromQuantiles(qs, hurdle ? zeroRate : 0.0);
    }

    private static double ksBetween(UnivariateDistribution reference, UnivariateDistribution candidate) {
        double maxDiff = 0.0;
        final int steps = 49;
        for (int i = 1; i <= steps; i++) {
            double p = i / (double) (steps + 1);
            double x = reference.inverseCdfContinuous(p);
            double candP = candidate.cdfContinuous(x);
            maxDiff = Math.max(maxDiff, Math.abs(p - candP));
        }
        return maxDiff;
    }

    private static FitResult result(String name, UnivariateDistribution dist, double ks, String explanation) {
        double score = Math.round(Math.clamp((1.0 - ks) * 100.0, 0.0, 100.0) * 10.0) / 10.0;
        return new FitResult(name, dist, Math.round(ks * 10000.0) / 10000.0, score, explanation);
    }
}
