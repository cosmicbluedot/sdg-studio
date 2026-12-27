package dev.sdg.core.stats;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Bounded-memory aligned numeric sample reservoir ({@value StatisticalFidelityMonitor#RESERVOIR_CAP} rows)
 * for computing multivariate Sliced Wasserstein-2 ({@code SW2}) fidelity against a cold reference sample.
 */
final class MultivariateFidelityTracker {

    final String table;
    final List<String> columns;
    final String[] colsLower;
    final double[][] referenceRows;
    final double[][] reservoir;
    final SplittableRandom rng;
    final long metricSeed;
    final double[] scratch;
    long seen;
    int filled;

    MultivariateFidelityTracker(
            String table,
            List<String> columns,
            double[][] referenceRows,
            SplittableRandom rng,
            long metricSeed
    ) {
        this.table = table;
        this.columns = List.copyOf(columns);
        this.colsLower = new String[this.columns.size()];
        for (int i = 0; i < this.columns.size(); i++) {
            this.colsLower[i] = this.columns.get(i).trim().toLowerCase(Locale.ROOT);
        }
        this.referenceRows = referenceRows;
        this.reservoir = new double[StatisticalFidelityMonitor.RESERVOIR_CAP][this.columns.size()];
        this.rng = rng;
        this.metricSeed = metricSeed;
        this.scratch = new double[this.columns.size()];
    }

    void addRow(double[] numericValues) {
        if (numericValues == null || numericValues.length < colsLower.length) {
            return;
        }
        for (int i = 0; i < colsLower.length; i++) {
            if (!Double.isFinite(numericValues[i])) {
                return;
            }
        }
        seen++;
        if (filled < StatisticalFidelityMonitor.RESERVOIR_CAP) {
            System.arraycopy(numericValues, 0, reservoir[filled++], 0, colsLower.length);
        } else {
            long slot = rng.nextLong(seen);
            if (slot < StatisticalFidelityMonitor.RESERVOIR_CAP) {
                System.arraycopy(numericValues, 0, reservoir[(int) slot], 0, colsLower.length);
            }
        }
    }

    void addFromMap(Map<String, Double> resolvedNumericValues) {
        if (resolvedNumericValues == null || resolvedNumericValues.isEmpty()) {
            return;
        }
        for (int i = 0; i < colsLower.length; i++) {
            Double v = resolvedNumericValues.get(colsLower[i]);
            if (v == null || !Double.isFinite(v)) {
                return;
            }
            scratch[i] = v;
        }
        addRow(scratch);
    }

    void merge(MultivariateFidelityTracker other) {
        if (other == null || other.filled == 0 || other.colsLower.length != colsLower.length) {
            return;
        }
        if (this.filled == 0) {
            for (int i = 0; i < other.filled; i++) {
                System.arraycopy(other.reservoir[i], 0, this.reservoir[i], 0, colsLower.length);
            }
            this.filled = other.filled;
            this.seen = other.seen;
            return;
        }
        for (int i = 0; i < other.filled; i++) {
            addRow(other.reservoir[i]);
        }
    }

    StatisticalFidelityMonitor.SlicedWassersteinFidelity evaluate() {
        if (filled == 0 || referenceRows == null || referenceRows.length == 0 || columns.size() < 2) {
            return null;
        }
        double[][] genSample = filled == reservoir.length ? reservoir : Arrays.copyOf(reservoir, filled);
        double sw2 = SlicedWassersteinMetric.compute(
                referenceRows, genSample, SlicedWassersteinMetric.DEFAULT_PROJECTIONS, metricSeed);
        double roundedSw2 = Math.round(sw2 * 10_000.0) / 10_000.0;
        double score = Math.clamp((1.0 - sw2 / 2.0) * 100.0, 0.0, 100.0);
        String status = filled < 30 ? "LOW_SAMPLE" : (sw2 <= 0.35 ? "PASS" : "DRIFT");
        return new StatisticalFidelityMonitor.SlicedWassersteinFidelity(
                table,
                columns,
                seen,
                referenceRows.length,
                SlicedWassersteinMetric.DEFAULT_PROJECTIONS,
                roundedSw2,
                StatisticalFidelityMonitor.round1(score),
                status
        );
    }
}
