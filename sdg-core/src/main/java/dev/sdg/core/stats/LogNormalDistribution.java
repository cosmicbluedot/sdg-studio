package dev.sdg.core.stats;

/**
 * Smoothly truncated (optionally shifted) Log-Normal distribution on {@code [min, max]}.
 * <p>
 * Parameterized directly in intuitive space by {@code location} (shift, {@code 0.0} when
 * {@code min >= 0} and {@code median > 0}), {@code muLog = ln(median - location)}, and
 * {@code sigmaLog > 0} (log-space spread). Ideal for salaries, order totals, claim amounts,
 * latencies, and other right-skewed positive quantities.
 */
public final class LogNormalDistribution implements UnivariateDistribution {

    private final double min;
    private final double max;
    private final double shift;
    private final double muLog;
    private final double sigmaLog;
    private final double zeroRate;
    private final double cdfMin;
    private final double cdfSpan;
    private final boolean degenerateFallback;

    public LogNormalDistribution(
            double min,
            double max,
            double shift,
            double muLog,
            double sigmaLog,
            double zeroRate
    ) {
        this.min = Math.min(min, max);
        this.max = Math.max(min, max);
        this.shift = shift;
        this.muLog = muLog;
        this.sigmaLog = (Double.isFinite(sigmaLog) && sigmaLog > 0.01) ? Math.min(sigmaLog, 4.0) : 0.75;
        this.zeroRate = Math.clamp(zeroRate, 0.0, 1.0);
        if (this.max <= this.min || this.max <= this.shift) {
            this.cdfMin = 0.0;
            this.cdfSpan = 0.0;
            this.degenerateFallback = true;
        } else {
            double loAdj = this.min - this.shift;
            double hiAdj = this.max - this.shift;
            double cLo = loAdj <= 0.0 ? 0.0 : NormalMath.cdf((Math.log(loAdj) - this.muLog) / this.sigmaLog);
            double cHi = NormalMath.cdf((Math.log(hiAdj) - this.muLog) / this.sigmaLog);
            this.cdfMin = cLo;
            this.cdfSpan = cHi - cLo;
            this.degenerateFallback = this.cdfSpan < 1e-10;
        }
    }

    @Override public String name() { return "LOG_NORMAL"; }
    @Override public double min() { return min; }
    @Override public double max() { return max; }
    @Override public double zeroRate() { return zeroRate; }
    public double shift() { return shift; }
    public double muLog() { return muLog; }
    public double sigmaLog() { return sigmaLog; }

    @Override
    public double cdfContinuous(double x) {
        if (max <= min) return x >= min ? 1.0 : 0.0;
        if (x <= min) return 0.0;
        if (x >= max) return 1.0;
        if (degenerateFallback) return (x - min) / (max - min);
        double adj = x - shift;
        if (adj <= 0.0) return 0.0;
        double c = NormalMath.cdf((Math.log(adj) - muLog) / sigmaLog);
        return Math.clamp((c - cdfMin) / cdfSpan, 0.0, 1.0);
    }

    @Override
    public double inverseCdfContinuous(double u) {
        if (max <= min) return min;
        double cu = Math.clamp(u, 1e-12, 1.0 - 1e-12);
        if (degenerateFallback) return min + cu * (max - min);
        double targetP = cdfMin + cu * cdfSpan;
        double val = shift + Math.exp(muLog + sigmaLog * NormalMath.inverseCdf(targetP));
        return Math.clamp(val, min, max);
    }
}
