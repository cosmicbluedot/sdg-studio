package dev.sdg.core.stats;

/**
 * Bounded (optionally shifted) Pareto Type-I power-law distribution on {@code [min, max]}.
 * Models extreme "80/20 whale" skew ({@code alpha ≈ 1.16} is the classic 80/20 rule;
 * smaller {@code alpha} creates even heavier upper tails). Exact closed-form CDF and inverse CDF.
 */
public final class ParetoDistribution implements UnivariateDistribution {

    private final double min;
    private final double max;
    private final double alpha;
    private final double zeroRate;
    private final double shift;
    private final double xm;
    private final double xmaxShifted;
    private final double denom;

    public ParetoDistribution(double rawMin, double rawMax, double alpha, double zeroRate) {
        this.min = Math.min(rawMin, rawMax);
        this.max = Math.max(rawMin, rawMax);
        this.alpha = (Double.isFinite(alpha) && alpha > 0.1) ? Math.min(alpha, 50.0) : 1.16;
        this.zeroRate = Math.clamp(zeroRate, 0.0, 1.0);
        double span = Math.max(1e-6, this.max - this.min);
        // Shift smoothly so min <= 0 still has a strictly positive scale parameter xm
        this.shift = this.min > 0.0 ? 0.0 : (this.min - Math.max(1.0, span * 0.02));
        this.xm = Math.max(1e-6, this.min - this.shift);
        this.xmaxShifted = Math.max(this.xm, this.max - this.shift);
        this.denom = (this.xmaxShifted > this.xm)
                ? (1.0 - Math.pow(this.xm / this.xmaxShifted, this.alpha))
                : 0.0;
    }

    @Override public String name() { return "PARETO"; }
    @Override public double min() { return min; }
    @Override public double max() { return max; }
    @Override public double zeroRate() { return zeroRate; }
    public double alpha() { return alpha; }

    @Override
    public double cdfContinuous(double x) {
        if (max <= min || denom <= 1e-12) return x >= min ? 1.0 : 0.0;
        if (x <= min) return 0.0;
        if (x >= max) return 1.0;
        double xs = x - shift;
        return Math.clamp((1.0 - Math.pow(xm / xs, alpha)) / denom, 0.0, 1.0);
    }

    @Override
    public double inverseCdfContinuous(double u) {
        if (max <= min || denom <= 1e-12) return min;
        double cu = Math.clamp(u, 0.0, 1.0);
        double base = Math.max(1e-15, 1.0 - cu * denom);
        double xs = xm * Math.pow(base, -1.0 / alpha);
        return Math.clamp(xs + shift, min, max);
    }
}
