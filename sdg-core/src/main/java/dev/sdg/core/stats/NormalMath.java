package dev.sdg.core.stats;

/**
 * High-precision standard normal distribution primitives (zero external dependencies).
 * <p>
 * Uses Abramowitz &amp; Stegun 7.1.26 for {@link #cdf(double)} (max absolute error &lt; 1.5e-7)
 * and Peter Acklam's rational approximation for {@link #inverseCdf(double)} (max relative error
 * &lt; 1.15e-9 across the entire open unit interval).
 */
public final class NormalMath {

    public static final double INV_SQRT_2PI = 0.3989422804014327;
    public static final double SQRT_2 = Math.sqrt(2.0);
    /** Standard normal 90th percentile: Phi^-1(0.90). */
    public static final double Z_90 = 1.2815515655446004;
    /** Safe clamp margin avoiding +/-Infinity in inverse CDF calls. */
    public static final double EPS = 1e-12;

    private NormalMath() {}

    public static double pdf(double z) {
        return INV_SQRT_2PI * Math.exp(-0.5 * z * z);
    }

    public static double erf(double x) {
        if (Double.isNaN(x)) return Double.NaN;
        if (x > 8.0) return 1.0;
        if (x < -8.0) return -1.0;
        double sign = x < 0 ? -1.0 : 1.0;
        double ax = Math.abs(x);
        double t = 1.0 / (1.0 + 0.3275911 * ax);
        double poly = (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t;
        return sign * (1.0 - poly * Math.exp(-ax * ax));
    }

    public static double cdf(double z) {
        if (Double.isNaN(z)) return 0.5;
        if (z <= -8.5) return 0.0;
        if (z >= 8.5) return 1.0;
        return 0.5 * (1.0 + erf(z / SQRT_2));
    }

    public static double inverseCdf(double p) {
        if (Double.isNaN(p)) return 0.0;
        double cp = Math.clamp(p, EPS, 1.0 - EPS);

        final double a1 = -3.969683028665376e+01;
        final double a2 =  2.209460984245205e+02;
        final double a3 = -2.759285104469687e+02;
        final double a4 =  1.383577518672690e+02;
        final double a5 = -3.066479806614716e+01;
        final double a6 =  2.506628277459239e+00;

        final double b1 = -5.447609879822406e+01;
        final double b2 =  1.615858368580409e+02;
        final double b3 = -1.556989798598866e+02;
        final double b4 =  6.680131188771972e+01;
        final double b5 = -1.328068155288572e+01;

        final double c1 = -7.784894002430293e-03;
        final double c2 = -3.223964580411365e-01;
        final double c3 = -2.400758277161838e+00;
        final double c4 = -2.549732539343734e+00;
        final double c5 =  4.374664141464968e+00;
        final double c6 =  2.938163982698783e+00;

        final double d1 =  7.784695709041462e-03;
        final double d2 =  3.224671290700398e-01;
        final double d3 =  2.445134137142996e+00;
        final double d4 =  3.754408661907416e+00;

        final double pLow = 0.02425;
        final double pHigh = 1.0 - pLow;

        if (cp < pLow) {
            double q = Math.sqrt(-2.0 * Math.log(cp));
            return (((((c1 * q + c2) * q + c3) * q + c4) * q + c5) * q + c6)
                    / ((((d1 * q + d2) * q + d3) * q + d4) * q + 1.0);
        }
        if (cp <= pHigh) {
            double q = cp - 0.5;
            double r = q * q;
            return (((((a1 * r + a2) * r + a3) * r + a4) * r + a5) * r + a6) * q
                    / (((((b1 * r + b2) * r + b3) * r + b4) * r + b5) * r + 1.0);
        }
        double q = Math.sqrt(-2.0 * Math.log(1.0 - cp));
        return -(((((c1 * q + c2) * q + c3) * q + c4) * q + c5) * q + c6)
                / ((((d1 * q + d2) * q + d3) * q + d4) * q + 1.0);
    }

    /** Exact conversion from Spearman rank correlation to latent Gaussian-copula Pearson r. */
    public static double spearmanToGaussianR(double spearman) {
        return Math.clamp(2.0 * Math.sin((Math.PI / 6.0) * Math.clamp(spearman, -1.0, 1.0)), -1.0, 1.0);
    }

    /** Exact conversion from latent Gaussian-copula Pearson r to expected Spearman rank correlation. */
    public static double gaussianRToSpearman(double r) {
        return (6.0 / Math.PI) * Math.asin(Math.clamp(r, -1.0, 1.0) / 2.0);
    }
}
