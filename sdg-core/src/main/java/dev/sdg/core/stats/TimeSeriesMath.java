package dev.sdg.core.stats;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.random.RandomGenerator;

/**
 * Pure-Java AR(1) and Random-Walk transition math shared by the runtime
 * {@code TimeSeriesDriftTracker} and the live UI sparkline preview endpoint so
 * preview trajectories never diverge from generated rows.
 */
public final class TimeSeriesMath {

    private TimeSeriesMath() {}

    /**
     * Advances a single trajectory one step with smooth {@code O(1)} reflection at {@code [min, max]}.
     * For {@code phi >= 0.999}, runs a pure random walk with additive/multiplicative drift;
     * otherwise runs a stationary AR(1) process anchored at {@code anchor}.
     */
    public static double step(
            double prev,
            double anchor,
            double phi,
            double drift,
            double driftPct,
            double shockStdDev,
            double min,
            double max,
            RandomGenerator rng
    ) {
        double shock = rng.nextGaussian() * Math.max(0.0, shockStdDev);
        double raw = (phi >= 0.999)
                ? (prev + drift + prev * driftPct + shock)
                : (anchor + phi * (prev - anchor) + drift + prev * driftPct + shock);
        return reflect(raw, min, max);
    }

    /** {@code O(1)} smooth triangle-wave reflection keeping values strictly inside {@code [min, max]}. */
    public static double reflect(double value, double min, double max) {
        double lo = Math.min(min, max);
        double hi = Math.max(min, max);
        double span = hi - lo;
        if (!Double.isFinite(value) || span <= 0.0) return lo;
        if (value >= lo && value <= hi) return value;
        double period = 2.0 * span;
        double shifted = ((value - lo) % period + period) % period;
        return Math.clamp(shifted <= span ? (lo + shifted) : (hi - (shifted - span)), lo, hi);
    }

    /** Simulates {@code pathCount} deterministic sample trajectories of length {@code steps} for UI preview. */
    public static List<double[]> simulatePaths(
            int pathCount,
            int steps,
            double start,
            double anchor,
            double phi,
            double drift,
            double driftPct,
            double shockStdDev,
            double min,
            double max,
            long seed
    ) {
        int nPaths = Math.clamp(pathCount, 1, 6);
        int nSteps = Math.clamp(steps, 4, 64);
        double lo = Math.min(min, max);
        double hi = Math.max(min, max);
        double cPhi = Double.isFinite(phi) ? Math.clamp(phi, -0.99, 1.0) : 0.85;
        double cStart = reflect(start, lo, hi);
        double cAnchor = reflect(anchor, lo, hi);
        SplittableRandom rng = new SplittableRandom(seed);
        List<double[]> out = new ArrayList<>(nPaths);
        for (int p = 0; p < nPaths; p++) {
            double[] series = new double[nSteps];
            double cur = cStart;
            for (int t = 0; t < nSteps; t++) {
                series[t] = Math.round(cur * 100.0) / 100.0;
                cur = step(cur, cAnchor, cPhi, drift, driftPct, shockStdDev, lo, hi, rng);
            }
            out.add(series);
        }
        return out;
    }
}
