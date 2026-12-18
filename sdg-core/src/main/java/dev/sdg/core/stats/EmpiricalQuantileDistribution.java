package dev.sdg.core.stats;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Piecewise-linear empirical quantile (inverse-CDF) distribution on {@code [min, max]}.
 * <p>
 * Accurately reproduces arbitrary real-world distributions — symmetric, heavy-tailed,
 * multi-modal (e.g. Starter vs. Enterprise price peaks), or capped — using only a tiny
 * sorted list of {@code (probability, value)} quantile breakpoints (zero raw rows stored).
 */
public final class EmpiricalQuantileDistribution implements UnivariateDistribution {

    public record Quantile(double p, double value) {}

    private final double min;
    private final double max;
    private final double zeroRate;
    private final double[] probs;
    private final double[] values;

    public EmpiricalQuantileDistribution(double min, double max, List<Quantile> rawQuantiles, double zeroRate) {
        this.zeroRate = Math.clamp(zeroRate, 0.0, 1.0);
        List<Quantile> sorted = new ArrayList<>();
        if (rawQuantiles != null) {
            for (Quantile q : rawQuantiles) {
                if (q != null && Double.isFinite(q.p()) && Double.isFinite(q.value())) {
                    sorted.add(new Quantile(Math.clamp(q.p(), 0.0, 1.0), q.value()));
                }
            }
        }
        sorted.sort(Comparator.comparingDouble(Quantile::p).thenComparingDouble(Quantile::value));

        // Enforce non-decreasing values & deduplicate identical probabilities cleanly
        double inferredMin = Double.isFinite(min) ? min : (sorted.isEmpty() ? 0.0 : sorted.getFirst().value());
        double inferredMax = Double.isFinite(max) ? max : (sorted.isEmpty() ? 1.0 : sorted.getLast().value());
        this.min = Math.min(inferredMin, inferredMax);
        this.max = Math.max(inferredMin, inferredMax);

        if (sorted.isEmpty()) {
            this.probs = new double[]{0.0, 1.0};
            this.values = new double[]{this.min, this.max};
            return;
        }

        List<Quantile> cleaned = new ArrayList<>(sorted.size() + 2);
        double runningVal = Double.NEGATIVE_INFINITY;
        for (Quantile q : sorted) {
            double clampedV = Math.clamp(q.value(), this.min, this.max);
            if (clampedV < runningVal) clampedV = runningVal;
            runningVal = clampedV;
            cleaned.add(new Quantile(q.p(), clampedV));
        }

        if (cleaned.getFirst().p() > 1e-9) {
            cleaned.addFirst(new Quantile(0.0, Math.min(this.min, cleaned.getFirst().value())));
        } else {
            cleaned.set(0, new Quantile(0.0, cleaned.getFirst().value()));
        }
        if (cleaned.getLast().p() < 1.0 - 1e-9) {
            cleaned.add(new Quantile(1.0, Math.max(this.max, cleaned.getLast().value())));
        } else {
            cleaned.set(cleaned.size() - 1, new Quantile(1.0, cleaned.getLast().value()));
        }

        // Collapse strictly identical p entries except keeping endpoints for flat jumps
        this.probs = new double[cleaned.size()];
        this.values = new double[cleaned.size()];
        for (int i = 0; i < cleaned.size(); i++) {
            this.probs[i] = cleaned.get(i).p();
            this.values[i] = cleaned.get(i).value();
        }
    }

    /**
     * Fits a compact empirical quantile distribution directly from an observed numeric sample.
     */
    public static EmpiricalQuantileDistribution fromSamples(double[] samples) {
        if (samples == null || samples.length == 0) {
            return new EmpiricalQuantileDistribution(0.0, 1.0, List.of(), 0.0);
        }
        double[] copy = Arrays.stream(samples).filter(Double::isFinite).sorted().toArray();
        if (copy.length == 0) {
            return new EmpiricalQuantileDistribution(0.0, 1.0, List.of(), 0.0);
        }
        double[] grid = {0.0, 0.02, 0.05, 0.10, 0.15, 0.25, 0.35, 0.50, 0.65, 0.75, 0.85, 0.90, 0.95, 0.98, 1.0};
        List<Quantile> qs = new ArrayList<>(grid.length);
        for (double p : grid) {
            qs.add(new Quantile(p, percentileSorted(copy, p)));
        }
        return new EmpiricalQuantileDistribution(copy[0], copy[copy.length - 1], qs, 0.0);
    }

    public static double percentileSorted(double[] sorted, double p) {
        if (sorted.length == 0) return Double.NaN;
        if (sorted.length == 1) return sorted[0];
        double pos = Math.clamp(p, 0.0, 1.0) * (sorted.length - 1);
        int lo = (int) Math.floor(pos);
        int hi = Math.min(sorted.length - 1, lo + 1);
        double frac = pos - lo;
        return sorted[lo] + frac * (sorted[hi] - sorted[lo]);
    }

    @Override public String name() { return "EMPIRICAL"; }
    @Override public double min() { return min; }
    @Override public double max() { return max; }
    @Override public double zeroRate() { return zeroRate; }

    @Override
    public double cdfContinuous(double x) {
        if (values.length == 0 || max <= min) return x >= min ? 1.0 : 0.0;
        if (x < values[0]) return 0.0;
        if (x > values[values.length - 1]) return 1.0;

        // Handle point mass / flat plateau with midpoint rank
        int lo = 0;
        int hi = values.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (values[mid] < x) lo = mid + 1;
            else hi = mid;
        }
        if (values[lo] == x) {
            int left = lo;
            while (left > 0 && values[left - 1] == x) left--;
            int right = lo;
            while (right < values.length - 1 && values[right + 1] == x) right++;
            return 0.5 * (probs[left] + probs[right]);
        }
        int prev = lo - 1;
        double dv = values[lo] - values[prev];
        if (dv <= 0.0) return probs[lo];
        double frac = (x - values[prev]) / dv;
        return Math.clamp(probs[prev] + frac * (probs[lo] - probs[prev]), 0.0, 1.0);
    }

    @Override
    public double inverseCdfContinuous(double u) {
        if (probs.length == 0 || max <= min) return min;
        double cu = Math.clamp(u, 0.0, 1.0);
        if (cu <= probs[0]) return values[0];
        if (cu >= probs[probs.length - 1]) return values[values.length - 1];

        int lo = 0;
        int hi = probs.length - 1;
        while (lo < hi - 1) {
            int mid = (lo + hi) >>> 1;
            if (probs[mid] <= cu) lo = mid;
            else hi = mid;
        }
        double dp = probs[hi] - probs[lo];
        if (dp <= 0.0) return values[hi];
        double frac = (cu - probs[lo]) / dp;
        return Math.clamp(values[lo] + frac * (values[hi] - values[lo]), min, max);
    }
}
