package dev.sdg.core.stats;

import java.util.Arrays;

/**
 * Truncated discrete Poisson({@code lambda}) count distribution on {@code [min, max]}.
 * Uses an exact log-space CDF table for integer spans up to {@value #MAX_EXACT_SPAN}
 * and {@code lambda <= 500}, falling back seamlessly to a smooth continuity-corrected
 * truncated Normal({@code lambda, sqrt(lambda)}) for huge rates.
 */
public final class PoissonDistribution implements UnivariateDistribution {

    private static final int MAX_EXACT_SPAN = 5_000;

    private final double min;
    private final double max;
    private final double lambda;
    private final double zeroRate;
    private final int loInt;
    private final int hiInt;
    private final double[] cdfTable; // null when using Normal approximation
    private final NormalDistribution approx;

    public PoissonDistribution(double rawMin, double rawMax, double lambda, double zeroRate) {
        this.min = Math.max(0.0, Math.min(rawMin, rawMax));
        this.max = Math.max(this.min, Math.max(rawMin, rawMax));
        this.lambda = (Double.isFinite(lambda) && lambda > 0.0) ? lambda : Math.max(0.5, 0.5 * (this.min + this.max));
        this.zeroRate = Math.clamp(zeroRate, 0.0, 1.0);
        this.loInt = (int) Math.ceil(this.min);
        this.hiInt = (int) Math.max(this.loInt, Math.floor(this.max));

        int span = this.hiInt - this.loInt + 1;
        if (span >= 1 && span <= MAX_EXACT_SPAN && this.lambda <= 500.0) {
            double[] logPmf = new double[span];
            double maxLog = Double.NEGATIVE_INFINITY;
            double logLam = Math.log(this.lambda);
            for (int i = 0; i < span; i++) {
                int k = loInt + i;
                double lp = k * logLam - this.lambda - GammaMath.logGamma(k + 1.0);
                logPmf[i] = lp;
                if (lp > maxLog) maxLog = lp;
            }
            double[] table = new double[span];
            double sum = 0.0;
            for (int i = 0; i < span; i++) {
                sum += Math.exp(logPmf[i] - maxLog);
                table[i] = sum;
            }
            if (sum <= 0.0) {
                for (int i = 0; i < span; i++) table[i] = (i + 1.0) / span;
            } else {
                for (int i = 0; i < span; i++) table[i] /= sum;
                table[span - 1] = 1.0;
            }
            this.cdfTable = table;
            this.approx = null;
        } else {
            this.cdfTable = null;
            this.approx = new NormalDistribution(this.min, this.max, this.lambda, Math.sqrt(this.lambda), 0.0);
        }
    }

    @Override public String name() { return "POISSON"; }
    @Override public double min() { return min; }
    @Override public double max() { return max; }
    @Override public double zeroRate() { return zeroRate; }
    public double lambda() { return lambda; }

    @Override
    public double cdfContinuous(double x) {
        if (approx != null) return approx.cdfContinuous(x);
        if (x < loInt) return 0.0;
        if (x > hiInt) return 1.0;
        int k = Math.min((int) Math.floor(x) - loInt, cdfTable.length - 1);
        double prev = k == 0 ? 0.0 : cdfTable[k - 1];
        return 0.5 * (prev + cdfTable[k]);
    }

    @Override
    public double inverseCdfContinuous(double u) {
        if (approx != null) return Math.rint(approx.inverseCdfContinuous(u));
        double cu = Math.clamp(u, 0.0, 1.0 - 1e-12);
        int idx = Arrays.binarySearch(cdfTable, cu);
        if (idx < 0) idx = -idx - 1;
        idx = Math.clamp(idx, 0, cdfTable.length - 1);
        return loInt + idx;
    }
}
