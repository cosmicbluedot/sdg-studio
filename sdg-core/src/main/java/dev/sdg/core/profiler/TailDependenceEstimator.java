package dev.sdg.core.profiler;

import dev.sdg.core.stats.DiscreteGaussianSampler.EntropySource;
import dev.sdg.core.stats.GammaMath;
import dev.sdg.core.stats.NormalMath;
import dev.sdg.core.stats.ZcdpBudgetLedger;

import java.util.Arrays;

/**
 * Estimates Student-<em>t</em> tail degrees of freedom ({@code nu in [3.0, 30.0]}) from empirical
 * 5% joint upper/lower tail exceedances compared against the Gaussian copula baseline.
 */
final class TailDependenceEstimator {

    private static final double TAIL_Q = 0.05;
    private static final double EXCESS_THRESHOLD = 0.04;
    private static final double MIN_NU = 3.0;
    private static final double MAX_NU = 30.0;
    private static final int QUAD_STEPS = 16;

    private TailDependenceEstimator() {}

    static Double estimateTailDegreesOfFreedom(
            double[] xs,
            double[] ys,
            int n,
            double estR,
            boolean dp,
            ZcdpBudgetLedger ledger,
            double tailRho,
            String label,
            EntropySource entropy
    ) {
        if (n < 80 || !Double.isFinite(estR) || Math.abs(estR) < 0.25) {
            return null;
        }

        double[] ux = empiricalRanks(xs, n);
        double[] uy = empiricalRanks(ys, n);
        boolean positive = estR >= 0.0;

        long jointTailCount = 0L;
        for (int i = 0; i < n; i++) {
            double u = ux[i];
            double v = positive ? uy[i] : (1.0 - uy[i]);
            if ((u >= 1.0 - TAIL_Q && v >= 1.0 - TAIL_Q) || (u <= TAIL_Q && v <= TAIL_Q)) {
                jointTailCount++;
            }
        }

        long releasedCount = dp
                ? PrivacyReleaseSupport.noisedCount(jointTailCount, ledger, tailRho, label + ".tail", entropy)
                : jointTailCount;
        double denom = 2.0 * Math.max(1.0, TAIL_Q * n);
        double lambdaHat = Math.clamp(releasedCount / denom, 0.0, 1.0);

        double absR = Math.min(0.98, Math.abs(estR));
        double lambdaGauss = gaussianTailExceedance(absR);
        if (lambdaHat - lambdaGauss <= EXCESS_THRESHOLD) {
            return null;
        }

        double lowLambda = studentTTailExceedance(MAX_NU, absR);
        if (lambdaHat <= lowLambda) {
            return MAX_NU;
        }
        double highLambda = studentTTailExceedance(MIN_NU, absR);
        if (lambdaHat >= highLambda) {
            return MIN_NU;
        }

        // Bisection on monotonic decreasing lambda_t(nu, |r|) over [3.0, 30.0]
        double lo = MIN_NU;
        double hi = MAX_NU;
        for (int iter = 0; iter < 18; iter++) {
            double mid = 0.5 * (lo + hi);
            double lam = studentTTailExceedance(mid, absR);
            if (lam > lambdaHat) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return Math.round((0.5 * (lo + hi)) * 10.0) / 10.0;
    }

    static double gaussianTailExceedance(double r) {
        double absR = Math.clamp(r, 0.0, 0.99);
        double denom = Math.sqrt(Math.max(1e-9, 1.0 - absR * absR));
        double zq = NormalMath.inverseCdf(1.0 - TAIL_Q);
        double uMin = 1.0 - TAIL_Q;
        double uMax = 0.99999;
        double h = (uMax - uMin) / QUAD_STEPS;
        double sum = 0.0;
        for (int i = 0; i < QUAD_STEPS; i++) {
            double u = uMin + (i + 0.5) * h;
            double z = NormalMath.inverseCdf(u);
            double arg = (zq - absR * z) / denom;
            sum += 1.0 - NormalMath.cdf(arg);
        }
        return Math.clamp((sum * h) / TAIL_Q, 0.0, 1.0);
    }

    static double studentTTailExceedance(double nu, double r) {
        double absR = Math.clamp(r, 0.0, 0.99);
        double oneMinusR2 = Math.max(1e-9, 1.0 - absR * absR);
        double tq = GammaMath.studentTInverseCdf(1.0 - TAIL_Q, nu);
        double uMin = 1.0 - TAIL_Q;
        double uMax = 0.99995;
        double h = (uMax - uMin) / QUAD_STEPS;
        double sum = 0.0;
        for (int i = 0; i < QUAD_STEPS; i++) {
            double u = uMin + (i + 0.5) * h;
            double t = GammaMath.studentTInverseCdf(u, nu);
            double condScale = Math.sqrt(((nu + t * t) / (nu + 1.0)) * oneMinusR2);
            double arg = (tq - absR * t) / Math.max(1e-9, condScale);
            sum += 1.0 - GammaMath.studentTCdf(arg, nu + 1.0);
        }
        return Math.clamp((sum * h) / TAIL_Q, 0.0, 1.0);
    }

    private static double[] empiricalRanks(double[] vals, int n) {
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Double.compare(vals[a], vals[b]));
        double[] u = new double[n];
        int i = 0;
        while (i < n) {
            int j = i + 1;
            while (j < n && vals[order[j]] == vals[order[i]]) {
                j++;
            }
            double avgRank = 0.5 * (i + j - 1) + 1.0;
            double pct = avgRank / (n + 1.0);
            for (int k = i; k < j; k++) {
                u[order[k]] = pct;
            }
            i = j;
        }
        return u;
    }
}
