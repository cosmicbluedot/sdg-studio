package dev.sdg.core.stats;

import java.util.random.RandomGenerator;

/**
 * High-precision special mathematical functions (zero external dependencies):
 * <ul>
 *   <li>Lanczos {@link #logGamma(double)} (&lt; 1e-13 relative error)</li>
 *   <li>Regularized incomplete beta {@link #regularizedIncompleteBeta(double, double, double)} (Lentz CF)</li>
 *   <li>Student-<em>t</em> {@link #studentTCdf(double, double)} and {@link #studentTInverseCdf(double, double)}</li>
 *   <li>Exact Gamma &amp; Chi-Squared sampling via Marsaglia–Tsang ({@link #sampleGamma})</li>
 * </ul>
 */
public final class GammaMath {

    private static final double[] LANCZOS = {
            676.5203681218851,
            -1259.1392167224028,
            771.32342877765313,
            -176.61502916214059,
            12.507343278686905,
            -0.13857109526572012,
            9.9843695780195716e-6,
            1.5056327351493116e-7
    };

    private static final double LOG_SQRT_2PI = 0.5 * Math.log(2.0 * Math.PI);

    private GammaMath() {}

    public static double logGamma(double z) {
        if (z < 0.5) {
            return Math.log(Math.PI / Math.sin(Math.PI * z)) - logGamma(1.0 - z);
        }
        double zm1 = z - 1.0;
        double x = 0.99999999999980993;
        for (int i = 0; i < LANCZOS.length; i++) {
            x += LANCZOS[i] / (zm1 + i + 1.0);
        }
        double t = zm1 + LANCZOS.length - 0.5;
        return LOG_SQRT_2PI + (zm1 + 0.5) * Math.log(t) - t + Math.log(x);
    }

    public static double logBeta(double a, double b) {
        return logGamma(a) + logGamma(b) - logGamma(a + b);
    }

    /** Regularized incomplete beta function {@code I_x(a, b)} in {@code [0, 1]} for {@code a, b > 0}. */
    public static double regularizedIncompleteBeta(double x, double a, double b) {
        if (Double.isNaN(x) || a <= 0.0 || b <= 0.0) return Double.NaN;
        if (x <= 0.0) return 0.0;
        if (x >= 1.0) return 1.0;
        double bt = Math.exp(a * Math.log(x) + b * Math.log(1.0 - x) - logBeta(a, b));
        if (x < (a + 1.0) / (a + b + 2.0)) {
            return Math.clamp(bt * betacf(x, a, b) / a, 0.0, 1.0);
        }
        return Math.clamp(1.0 - bt * betacf(1.0 - x, b, a) / b, 0.0, 1.0);
    }

    private static double betacf(double x, double a, double b) {
        final int maxIter = 200;
        final double eps = 3.0e-12;
        final double fpMin = 1.0e-30;
        double qab = a + b;
        double qap = a + 1.0;
        double qam = a - 1.0;
        double c = 1.0;
        double d = 1.0 - qab * x / qap;
        if (Math.abs(d) < fpMin) d = fpMin;
        d = 1.0 / d;
        double h = d;
        for (int m = 1; m <= maxIter; m++) {
            int m2 = 2 * m;
            double aa = m * (b - m) * x / ((qam + m2) * (a + m2));
            d = 1.0 + aa * d;
            if (Math.abs(d) < fpMin) d = fpMin;
            c = 1.0 + aa / c;
            if (Math.abs(c) < fpMin) c = fpMin;
            d = 1.0 / d;
            h *= d * c;

            aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2));
            d = 1.0 + aa * d;
            if (Math.abs(d) < fpMin) d = fpMin;
            c = 1.0 + aa / c;
            if (Math.abs(c) < fpMin) c = fpMin;
            d = 1.0 / d;
            double del = d * c;
            h *= del;
            if (Math.abs(del - 1.0) < eps) break;
        }
        return h;
    }

    /** Exact inverse of {@link #regularizedIncompleteBeta} via bracketed bisection (&lt; 1e-10). */
    public static double inverseRegularizedIncompleteBeta(double p, double a, double b) {
        double cp = Math.clamp(p, 1e-12, 1.0 - 1e-12);
        double lo = 0.0;
        double hi = 1.0;
        for (int i = 0; i < 60; i++) {
            double mid = 0.5 * (lo + hi);
            if (regularizedIncompleteBeta(mid, a, b) < cp) {
                lo = mid;
            } else {
                hi = mid;
            }
            if (hi - lo < 1e-11) break;
        }
        return 0.5 * (lo + hi);
    }

    /** Standard Student-<em>t</em> CDF with {@code df > 0} degrees of freedom. */
    public static double studentTCdf(double t, double df) {
        if (df > 200.0) return NormalMath.cdf(t);
        if (t == 0.0) return 0.5;
        double x = df / (df + t * t);
        double ib = 0.5 * regularizedIncompleteBeta(x, 0.5 * df, 0.5);
        return t > 0.0 ? 1.0 - ib : ib;
    }

    /** Standard Student-<em>t</em> quantile function with {@code df > 0} degrees of freedom. */
    public static double studentTInverseCdf(double p, double df) {
        if (df > 200.0) return NormalMath.inverseCdf(p);
        double cp = Math.clamp(p, 1e-10, 1.0 - 1e-10);
        if (Math.abs(cp - 0.5) < 1e-12) return 0.0;
        double tail = cp < 0.5 ? cp : 1.0 - cp;
        double x = inverseRegularizedIncompleteBeta(2.0 * tail, 0.5 * df, 0.5);
        double mag = Math.sqrt(Math.max(0.0, df * (1.0 - x) / Math.max(1e-15, x)));
        return cp < 0.5 ? -mag : mag;
    }

    /** Exact Gamma(shape, scale) sampler using Marsaglia–Tsang (2000). */
    public static double sampleGamma(double shape, double scale, RandomGenerator rng) {
        if (shape <= 0.0 || scale <= 0.0) return 0.0;
        if (shape < 1.0) {
            double u = Math.max(1e-12, rng.nextDouble());
            return sampleGamma(shape + 1.0, scale, rng) * Math.pow(u, 1.0 / shape);
        }
        double d = shape - 1.0 / 3.0;
        double c = 1.0 / Math.sqrt(9.0 * d);
        for (int iter = 0; iter < 10_000; iter++) {
            double x;
            double v;
            int innerTries = 0;
            do {
                x = rng.nextGaussian();
                v = 1.0 + c * x;
                innerTries++;
            } while (v <= 0.0 && innerTries < 1_000);
            if (v <= 0.0) continue;
            v = v * v * v;
            double u = Math.max(1e-12, rng.nextDouble());
            double x2 = x * x;
            if (u < 1.0 - 0.0331 * x2 * x2) return d * v * scale;
            if (Math.log(u) < 0.5 * x2 + d * (1.0 - v + Math.log(v))) return d * v * scale;
        }
        return shape * scale;
    }

    /** Exact Chi-Squared({@code df}) sampler. */
    public static double sampleChiSquared(double df, RandomGenerator rng) {
        return sampleGamma(0.5 * df, 2.0, rng);
    }
}
