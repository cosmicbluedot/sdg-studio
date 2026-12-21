package dev.sdg.core.stats;

import dev.sdg.core.config.ColumnRuleConfig;

import java.math.BigDecimal;
import java.math.RoundingMode;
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

        // Candidate 4: Scaled Beta (great for bounded rates & left-skewed curves; moments from continuous part only)
        BetaDistribution betaDist = null;
        double ksBeta = Double.POSITIVE_INFINITY;
        double span = max - min;
        if (span > 1e-6) {
            double sum = 0.0;
            double sumSq = 0.0;
            final int qGrid = 99;
            for (int i = 0; i < qGrid; i++) {
                double t = (empirical.inverseCdfContinuous((i + 0.5) / qGrid) - min) / span;
                sum += t;
                sumSq += t * t;
            }
            double m = Math.clamp(sum / qGrid, 0.02, 0.98);
            double v = Math.max(0.0, (sumSq / qGrid) - m * m);
            if (v > 1e-6 && v < m * (1.0 - m)) {
                double conc = Math.clamp((m * (1.0 - m)) / v - 1.0, 0.3, 150.0);
                betaDist = new BetaDistribution(min, max, m * conc, (1.0 - m) * conc, zeroRate);
                ksBeta = ksBetween(empirical, betaDist);
            }
        }

        // Candidate 5: Bounded Pareto (extreme 80/20 right skew)
        ParetoDistribution paretoDist = null;
        double ksPareto = Double.POSITIVE_INFINITY;
        if (min > 0.0 && p50 > min && p90 > p50 * 2.0) {
            double estAlpha = Math.clamp(Math.log(2.0) / Math.log(p50 / min), 0.4, 8.0);
            paretoDist = new ParetoDistribution(min, max, estAlpha, zeroRate);
            ksPareto = ksBetween(empirical, paretoDist);
        }

        // Slight parsimony margin so Beta/Pareto only override simpler 2-param curves when genuinely better
        double scoreBeta = ksBeta + 0.012;
        double scorePareto = ksPareto + 0.012;
        double bestScore = Math.min(Math.min(ksUniform, Math.min(ksNormal, ksLogNormal)), Math.min(scoreBeta, scorePareto));
        double rawBestKs = Math.min(Math.min(ksUniform, Math.min(ksNormal, ksLogNormal)), Math.min(ksBeta, ksPareto));
        if (rawBestKs <= 0.065) {
            if (Double.compare(ksUniform, bestScore) == 0) {
                return result("UNIFORM", uniform, ksUniform, "Flat distribution across ["
                        + UnivariateDistribution.formatCompact(min) + ", " + UnivariateDistribution.formatCompact(max) + "]");
            }
            if (logNormal != null && Double.compare(ksLogNormal, bestScore) == 0) {
                return result("LOG_NORMAL", logNormal, ksLogNormal, String.format(Locale.ROOT,
                        "Right-skewed curve (median %s, P90 %s)",
                        UnivariateDistribution.formatCompact(p50), UnivariateDistribution.formatCompact(p90)));
            }
            if (Double.compare(ksNormal, bestScore) == 0) {
                return result("NORMAL", normal, ksNormal, String.format(Locale.ROOT,
                        "Bell curve (median %s, spread ±%s)",
                        UnivariateDistribution.formatCompact(p50), UnivariateDistribution.formatCompact(normSigma)));
            }
            if (betaDist != null && Double.compare(scoreBeta, bestScore) == 0) {
                String skew = betaDist.alpha() > betaDist.beta() * 1.15 ? "Left-skewed" : (betaDist.beta() > betaDist.alpha() * 1.15 ? "Right-skewed" : "Bounded");
                return result("BETA", betaDist, ksBeta, String.format(Locale.ROOT,
                        "%s Beta curve (α=%.2f, β=%.2f)", skew, betaDist.alpha(), betaDist.beta()));
            }
            if (paretoDist != null) {
                return result("PARETO", paretoDist, ksPareto, String.format(Locale.ROOT,
                        "Heavy-tail Pareto power law (α=%.2f)", paretoDist.alpha()));
            }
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
        double[] grid = {0.0, 0.01, 0.02, 0.05, 0.10, 0.20, 0.30, 0.40, 0.50, 0.60, 0.70, 0.80, 0.90, 0.95, 0.98, 0.99, 1.0};
        List<EmpiricalQuantileDistribution.Quantile> qs = Arrays.stream(grid)
                .mapToObj(p -> new EmpiricalQuantileDistribution.Quantile(p, emp.inverseCdfContinuous(p)))
                .toList();
        return fitFromQuantiles(qs, hurdle ? zeroRate : 0.0);
    }

    /** Fits directly from samples with optional discrete count detection (Poisson / Negative Binomial). */
    public static FitResult fitFromSamples(double[] rawSamples, boolean discreteHint) {
        FitResult base = fitFromSamples(rawSamples);
        if (rawSamples == null || rawSamples.length < 10) return base;
        boolean allNonNegInt = true;
        double sum = 0.0, sumSq = 0.0, min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY;
        int n = 0;
        for (double v : rawSamples) {
            if (!Double.isFinite(v)) continue;
            if (v < 0.0 || Math.abs(v - Math.rint(v)) > 1e-6) { allNonNegInt = false; break; }
            sum += v; sumSq += v * v; n++;
            if (v < min) min = v;
            if (v > max) max = v;
        }
        if (!allNonNegInt || n < 10 || max <= min || (!discreteHint && max > 200)) return base;
        double mean = sum / n;
        double var = Math.max(0.0, (sumSq / n) - mean * mean);
        double[] sortedInts = Arrays.stream(rawSamples).filter(Double::isFinite).sorted().toArray();
        PoissonDistribution pois = new PoissonDistribution(min, max, Math.max(0.2, mean), 0.0);
        double ksPois = ksDiscrete(sortedInts, pois);
        if (var > mean * 1.35) {
            double r = Math.clamp((mean * mean) / (var - mean), 0.1, 200.0);
            NegativeBinomialDistribution nb = new NegativeBinomialDistribution(min, max, Math.max(0.2, mean), r, 0.0);
            double ksNb = ksDiscrete(sortedInts, nb);
            if (ksNb <= 0.12 && ksNb <= ksPois + 0.02 && (discreteHint || ksNb < base.ksDistance())) {
                return result("NEGATIVE_BINOMIAL", nb, ksNb, String.format(Locale.ROOT,
                        "Overdispersed spiky count (mean %.2f, r=%.2f)", mean, r));
            }
        }
        if (ksPois <= 0.12 && (discreteHint || ksPois < base.ksDistance())) {
            return result("POISSON", pois, ksPois, String.format(Locale.ROOT,
                    "Discrete Poisson count (mean %.2f)", mean));
        }
        return base;
    }

    /** Exact mid-CDF Kolmogorov–Smirnov distance for discrete integer samples (handles ties cleanly). */
    private static double ksDiscrete(double[] sorted, UnivariateDistribution candidate) {
        int n = sorted.length;
        double maxDiff = 0.0;
        int i = 0;
        while (i < n) {
            int j = i;
            while (j + 1 < n && sorted[j + 1] == sorted[i]) j++;
            double empMid = 0.5 * ((double) i / n + (j + 1.0) / n);
            double candMid = candidate.cdfContinuous(sorted[i]);
            maxDiff = Math.max(maxDiff, Math.abs(empMid - candMid));
            i = j + 1;
        }
        return maxDiff;
    }

    /** Converts a {@link FitResult} into a ready-to-apply {@link ColumnRuleConfig}. */
    public static ColumnRuleConfig toSuggestedRule(FitResult fit) {
        ColumnRuleConfig rule = new ColumnRuleConfig();
        rule.setType(dev.sdg.core.config.GeneratorType.RANGE);
        UnivariateDistribution d = fit.distribution();
        rule.setDistribution(fit.recommendedDistribution());
        rule.setMin(bd(d.min()));
        rule.setMax(bd(d.max()));
        if (d.zeroRate() > 0.0) rule.setZeroRate(Math.round(d.zeroRate() * 1000.0) / 1000.0);
        UnivariateDistribution.SummaryStats s = d.summary();
        switch (fit.recommendedDistribution()) {
            case "NORMAL" -> {
                rule.setMedian(bd(s.median()));
                rule.setMean(bd(s.mean()));
                rule.setStdDev(bd(Math.max(1e-3, s.stdDev())));
            }
            case "LOG_NORMAL" -> {
                rule.setMedian(bd(Math.max(1e-3, s.median())));
                rule.setP10(bd(s.p10()));
                rule.setP90(bd(s.p90()));
            }
            case "BETA" -> {
                if (d instanceof BetaDistribution bdDist) {
                    rule.setAlpha(round2(bdDist.alpha()));
                    rule.setBeta(round2(bdDist.beta()));
                }
            }
            case "PARETO" -> {
                if (d instanceof ParetoDistribution pd) rule.setAlpha(round2(pd.alpha()));
            }
            case "POISSON" -> {
                if (d instanceof PoissonDistribution pd) rule.setMean(bd(pd.lambda()));
            }
            case "NEGATIVE_BINOMIAL" -> {
                if (d instanceof NegativeBinomialDistribution nb) {
                    rule.setMean(bd(nb.meanParam()));
                    rule.setDispersion(round2(nb.dispersion()));
                }
            }
            case "EMPIRICAL" -> {
                double[] grid = {0.0, 0.10, 0.25, 0.50, 0.75, 0.90, 1.0};
                rule.setQuantiles(Arrays.stream(grid)
                        .mapToObj(p -> new ColumnRuleConfig.QuantilePoint(p, round2(d.inverseCdfContinuous(p))))
                        .toList());
            }
            default -> {}
        }
        return rule;
    }

    private static BigDecimal bd(double v) {
        return BigDecimal.valueOf(round2(v)).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros();
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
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
