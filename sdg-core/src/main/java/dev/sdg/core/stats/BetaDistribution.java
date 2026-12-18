package dev.sdg.core.stats;

/**
 * Scaled Beta({@code alpha}, {@code beta}) distribution on {@code [min, max]}.
 * Ideal for bounded rates/percentages (0–1 or 0–100), left-skewed curves such as
 * SLA uptime or 4.7-star ratings ({@code alpha > beta}), right-skewed churn rates
 * ({@code alpha < beta}), and U-shaped distributions ({@code alpha < 1, beta < 1}).
 * Uses a 129-point precomputed quantile lookup table for O(1) fast inverse-CDF sampling.
 */
public final class BetaDistribution implements UnivariateDistribution {

    private static final int GRID_SIZE = 128;

    private final double min;
    private final double max;
    private final double alpha;
    private final double beta;
    private final double zeroRate;
    private final double[] unitQuantiles; // length GRID_SIZE + 1

    public BetaDistribution(double rawMin, double rawMax, double alpha, double beta, double zeroRate) {
        this.min = Math.min(rawMin, rawMax);
        this.max = Math.max(rawMin, rawMax);
        this.alpha = (Double.isFinite(alpha) && alpha > 0.05) ? Math.min(alpha, 500.0) : 2.0;
        this.beta = (Double.isFinite(beta) && beta > 0.05) ? Math.min(beta, 500.0) : 2.0;
        this.zeroRate = Math.clamp(zeroRate, 0.0, 1.0);
        this.unitQuantiles = new double[GRID_SIZE + 1];
        this.unitQuantiles[0] = 0.0;
        this.unitQuantiles[GRID_SIZE] = 1.0;
        for (int i = 1; i < GRID_SIZE; i++) {
            double p = i / (double) GRID_SIZE;
            this.unitQuantiles[i] = GammaMath.inverseRegularizedIncompleteBeta(p, this.alpha, this.beta);
        }
    }

    @Override public String name() { return "BETA"; }
    @Override public double min() { return min; }
    @Override public double max() { return max; }
    @Override public double zeroRate() { return zeroRate; }
    public double alpha() { return alpha; }
    public double beta() { return beta; }

    @Override
    public double cdfContinuous(double x) {
        if (max <= min) return x >= min ? 1.0 : 0.0;
        if (x <= min) return 0.0;
        if (x >= max) return 1.0;
        double t = (x - min) / (max - min);
        return GammaMath.regularizedIncompleteBeta(t, alpha, beta);
    }

    @Override
    public double inverseCdfContinuous(double u) {
        if (max <= min) return min;
        double cu = Math.clamp(u, 0.0, 1.0);
        if (cu <= 0.0) return min;
        if (cu >= 1.0) return max;
        double pos = cu * GRID_SIZE;
        int lo = (int) Math.floor(pos);
        int hi = Math.min(GRID_SIZE, lo + 1);
        double t = (lo == 0 || hi == GRID_SIZE)
                ? GammaMath.inverseRegularizedIncompleteBeta(cu, alpha, beta)
                : unitQuantiles[lo] + (pos - lo) * (unitQuantiles[hi] - unitQuantiles[lo]);
        return Math.clamp(min + t * (max - min), min, max);
    }
}
