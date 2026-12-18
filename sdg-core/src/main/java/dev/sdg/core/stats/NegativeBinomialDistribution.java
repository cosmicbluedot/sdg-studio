package dev.sdg.core.stats;

import java.util.Arrays;

/**
 * Truncated discrete Negative Binomial distribution for overdispersed ("spiky") counts
 * where {@code Var(X) = mean + mean^2 / r} ({@code r = dispersion > 0}; smaller {@code r}
 * yields heavier spikes, while {@code r -> inf} converges to Poisson).
 */
public final class NegativeBinomialDistribution implements UnivariateDistribution {

    private static final int MAX_EXACT_SPAN = 5_000;

    private final double min;
    private final double max;
    private final double mean;
    private final double dispersion; // size parameter r > 0
    private final double zeroRate;
    private final int loInt;
    private final int hiInt;
    private final double[] cdfTable;
    private final LogNormalDistribution approx;

    public NegativeBinomialDistribution(double rawMin, double rawMax, double mean, double dispersion, double zeroRate) {
        this.min = Math.max(0.0, Math.min(rawMin, rawMax));
        this.max = Math.max(this.min, Math.max(rawMin, rawMax));
        this.mean = (Double.isFinite(mean) && mean > 0.0) ? mean : Math.max(1.0, this.min + 0.25 * (this.max - this.min));
        this.dispersion = (Double.isFinite(dispersion) && dispersion > 0.05) ? Math.min(dispersion, 1000.0) : 1.0;
        this.zeroRate = Math.clamp(zeroRate, 0.0, 1.0);
        this.loInt = (int) Math.ceil(this.min);
        this.hiInt = (int) Math.max(this.loInt, Math.floor(this.max));

        int span = this.hiInt - this.loInt + 1;
        if (span >= 1 && span <= MAX_EXACT_SPAN) {
            double r = this.dispersion;
            double p = r / (r + this.mean);
            double logP = Math.log(Math.max(1e-15, p));
            double log1mP = Math.log(Math.max(1e-15, 1.0 - p));
            double lgR = GammaMath.logGamma(r);

            double[] logPmf = new double[span];
            double maxLog = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < span; i++) {
                int k = loInt + i;
                double lp = GammaMath.logGamma(k + r) - GammaMath.logGamma(k + 1.0) - lgR + r * logP + k * log1mP;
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
            double var = this.mean + (this.mean * this.mean) / this.dispersion;
            double cv2 = var / (this.mean * this.mean);
            double sigmaLog = Math.sqrt(Math.log(1.0 + cv2));
            double muLog = Math.log(this.mean) - 0.5 * sigmaLog * sigmaLog;
            this.cdfTable = null;
            this.approx = new LogNormalDistribution(this.min, this.max, -0.5, muLog, sigmaLog, 0.0);
        }
    }

    @Override public String name() { return "NEGATIVE_BINOMIAL"; }
    @Override public double min() { return min; }
    @Override public double max() { return max; }
    @Override public double zeroRate() { return zeroRate; }
    public double meanParam() { return mean; }
    public double dispersion() { return dispersion; }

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
        if (approx != null) return Math.rint(Math.clamp(approx.inverseCdfContinuous(u), min, max));
        double cu = Math.clamp(u, 0.0, 1.0 - 1e-12);
        int idx = Arrays.binarySearch(cdfTable, cu);
        if (idx < 0) idx = -idx - 1;
        idx = Math.clamp(idx, 0, cdfTable.length - 1);
        return loInt + idx;
    }
}
