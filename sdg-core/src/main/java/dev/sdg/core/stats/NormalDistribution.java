package dev.sdg.core.stats;

/**
 * Smoothly truncated Gaussian (Normal) distribution on {@code [min, max]}.
 * <p>
 * Samples via inverse-CDF within {@code [Phi((min-mu)/sigma), Phi((max-mu)/sigma)]}
 * rather than naive clamping, avoiding artificial probability spikes piled up at {@code min} or {@code max}.
 */
public final class NormalDistribution implements UnivariateDistribution {

    private final double min;
    private final double max;
    private final double mu;
    private final double sigma;
    private final double zeroRate;
    private final double cdfMin;
    private final double cdfSpan;
    private final boolean degenerateFallback;

    public NormalDistribution(double min, double max, double mu, double sigma, double zeroRate) {
        this.min = Math.min(min, max);
        this.max = Math.max(min, max);
        this.mu = mu;
        this.sigma = (Double.isFinite(sigma) && sigma > 0.0) ? sigma : Math.max(1e-6, (this.max - this.min) / 6.0);
        this.zeroRate = Math.clamp(zeroRate, 0.0, 1.0);
        if (this.max <= this.min) {
            this.cdfMin = 0.0;
            this.cdfSpan = 0.0;
            this.degenerateFallback = true;
        } else {
            double cLo = NormalMath.cdf((this.min - this.mu) / this.sigma);
            double cHi = NormalMath.cdf((this.max - this.mu) / this.sigma);
            this.cdfMin = cLo;
            this.cdfSpan = cHi - cLo;
            // If user set mu far in the extreme tail (> 6 sigma outside [min, max]), gracefully fall back to uniform
            this.degenerateFallback = this.cdfSpan < 1e-10;
        }
    }

    @Override public String name() { return "NORMAL"; }
    @Override public double min() { return min; }
    @Override public double max() { return max; }
    @Override public double zeroRate() { return zeroRate; }
    public double mu() { return mu; }
    public double sigma() { return sigma; }

    @Override
    public double cdfContinuous(double x) {
        if (max <= min) return x >= min ? 1.0 : 0.0;
        if (x <= min) return 0.0;
        if (x >= max) return 1.0;
        if (degenerateFallback) return (x - min) / (max - min);
        double c = NormalMath.cdf((x - mu) / sigma);
        return Math.clamp((c - cdfMin) / cdfSpan, 0.0, 1.0);
    }

    @Override
    public double inverseCdfContinuous(double u) {
        if (max <= min) return min;
        double cu = Math.clamp(u, 1e-12, 1.0 - 1e-12);
        if (degenerateFallback) return min + cu * (max - min);
        double targetP = cdfMin + cu * cdfSpan;
        double val = mu + sigma * NormalMath.inverseCdf(targetP);
        return Math.clamp(val, min, max);
    }
}
