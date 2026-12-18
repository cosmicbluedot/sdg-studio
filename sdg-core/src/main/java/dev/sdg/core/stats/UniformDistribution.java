package dev.sdg.core.stats;

/** Uniform distribution on {@code [min, max]} with optional zero-inflation mass. */
public final class UniformDistribution implements UnivariateDistribution {

    private final double min;
    private final double max;
    private final double zeroRate;

    public UniformDistribution(double min, double max, double zeroRate) {
        this.min = Math.min(min, max);
        this.max = Math.max(min, max);
        this.zeroRate = Math.clamp(zeroRate, 0.0, 1.0);
    }

    @Override public String name() { return "UNIFORM"; }
    @Override public double min() { return min; }
    @Override public double max() { return max; }
    @Override public double zeroRate() { return zeroRate; }

    @Override
    public double cdfContinuous(double x) {
        if (max <= min) return x >= min ? 1.0 : 0.0;
        if (x <= min) return 0.0;
        if (x >= max) return 1.0;
        return (x - min) / (max - min);
    }

    @Override
    public double inverseCdfContinuous(double u) {
        if (max <= min) return min;
        return min + Math.clamp(u, 0.0, 1.0) * (max - min);
    }
}
