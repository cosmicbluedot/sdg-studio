package dev.sdg.core.stats;

/**
 * Non-destructive Decorator applying a "What-If / Stress Test" overlay (median shift,
 * spread scaling, and bounded extreme-outlier injection) on top of any baseline
 * {@link UnivariateDistribution} without mutating the underlying curve or exceeding
 * {@code [min, max]} schema bounds.
 */
public final class WhatIfOverlayDistribution implements UnivariateDistribution {

    private final UnivariateDistribution base;
    private final double baseMedian;
    private final double shiftPct;
    private final double spreadMultiplier;
    private final double outlierRate;
    private final double outLo;
    private final double outHi;

    public WhatIfOverlayDistribution(
            UnivariateDistribution base,
            double shiftPct,
            double spreadMultiplier,
            double outlierRate,
            double outlierMinMultiplier,
            double outlierMaxMultiplier
    ) {
        this.base = base;
        this.baseMedian = base.inverseCdfContinuous(0.5);
        this.shiftPct = Double.isFinite(shiftPct) ? Math.clamp(shiftPct, -0.95, 10.0) : 0.0;
        this.spreadMultiplier = (Double.isFinite(spreadMultiplier) && spreadMultiplier > 0.05)
                ? Math.min(spreadMultiplier, 20.0)
                : 1.0;
        this.outlierRate = Double.isFinite(outlierRate) ? Math.clamp(outlierRate, 0.0, 0.5) : 0.0;

        double targetCenter = Math.abs(baseMedian) > 1e-6 ? baseMedian * (1.0 + this.shiftPct) : 0.5 * (base.min() + base.max());
        double loM = Math.max(0.1, outlierMinMultiplier);
        double hiM = Math.max(loM, outlierMaxMultiplier);
        if (targetCenter > 0.0) {
            this.outLo = Math.clamp(targetCenter * loM, base.min(), base.max());
            this.outHi = Math.clamp(targetCenter * hiM, this.outLo, base.max());
        } else {
            double span = base.max() - base.min();
            this.outLo = base.min() + 0.85 * span;
            this.outHi = base.max();
        }
    }

    @Override public String name() { return base.name() + "+WHATIF"; }
    @Override public double min() { return base.min(); }
    @Override public double max() { return base.max(); }
    @Override public double zeroRate() { return base.zeroRate(); }
    public UnivariateDistribution base() { return base; }

    private double transform(double x) {
        double targetCenter = baseMedian * (1.0 + shiftPct);
        double y = targetCenter + (x - baseMedian) * spreadMultiplier;
        return Math.clamp(y, base.min(), base.max());
    }

    private double inverseTransform(double y) {
        double targetCenter = baseMedian * (1.0 + shiftPct);
        return baseMedian + (y - targetCenter) / spreadMultiplier;
    }

    @Override
    public double cdfContinuous(double y) {
        if (base.max() <= base.min()) return y >= base.min() ? 1.0 : 0.0;
        if (y < base.min()) return 0.0;
        if (y >= base.max()) return 1.0;
        double baseCdf = base.cdfContinuous(inverseTransform(y));
        if (outlierRate <= 0.0) return baseCdf;
        double outCdf;
        if (y <= outLo) outCdf = 0.0;
        else if (y >= outHi || outHi <= outLo) outCdf = 1.0;
        else outCdf = (y - outLo) / (outHi - outLo);
        return Math.clamp((1.0 - outlierRate) * baseCdf + outlierRate * outCdf, 0.0, 1.0);
    }

    @Override
    public double inverseCdfContinuous(double u) {
        double cu = Math.clamp(u, 1e-12, 1.0 - 1e-12);
        if (outlierRate <= 0.0) {
            return transform(base.inverseCdfContinuous(cu));
        }
        double cutoff = 1.0 - outlierRate;
        if (cu < cutoff) {
            return transform(base.inverseCdfContinuous(cu / cutoff));
        }
        double uOut = (cu - cutoff) / outlierRate;
        return Math.clamp(outLo + uOut * (outHi - outLo), base.min(), base.max());
    }
}
