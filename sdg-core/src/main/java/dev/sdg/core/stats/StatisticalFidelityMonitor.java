package dev.sdg.core.stats;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Constant-memory streaming statistical fidelity verifier executed alongside row generation.
 * <p>
 * Uses fixed-size deterministic Algorithm-R reservoir sampling ({@value #RESERVOIR_CAP}
 * observations per tracked column or correlation pair) plus Welford online moments so it stays
 * bounded at ~16 KB per column even when generating 100M+ rows.
 */
public final class StatisticalFidelityMonitor {

    private static final int RESERVOIR_CAP = 2048;

    public record ColumnFidelity(
            String table,
            String column,
            String distribution,
            long sampleCount,
            double targetMedian,
            double observedMedian,
            double targetP10,
            double observedP10,
            double targetP90,
            double observedP90,
            double ksDistance,
            double fidelityScorePct,
            String status // PASS, DRIFT, LOW_SAMPLE
    ) {}

    public record CorrelationFidelity(
            String table,
            String ruleName,
            String columnA,
            String columnB,
            long pairCount,
            double targetR,
            double observedR,
            double fidelityScorePct,
            String status // PASS, DRIFT, LOW_SAMPLE
    ) {}

    public record FidelitySummary(
            Double overallScorePct,
            List<ColumnFidelity> columnCurves,
            List<CorrelationFidelity> correlations,
            List<String> diagnostics
    ) {
        @JsonIgnore
        public boolean isEmpty() {
            return columnCurves.isEmpty() && correlations.isEmpty() && diagnostics.isEmpty();
        }
    }

    private final List<ColumnTracker> columnTrackers = new ArrayList<>();
    private final Map<String, List<ColumnTracker>> columnTrackersByTable = new HashMap<>();
    private final List<PairTracker> pairTrackers = new ArrayList<>();
    private final Map<String, List<PairTracker>> pairTrackersByTable = new HashMap<>();
    private final Map<String, RetryTracker> retryTrackers = new LinkedHashMap<>();
    private final SplittableRandom reservoirRng;

    public StatisticalFidelityMonitor(long seed) {
        this.reservoirRng = new SplittableRandom(seed ^ 0x6A09E667F3BCC909L);
    }

    public void registerColumn(String table, String column, UnivariateDistribution target) {
        ColumnTracker ct = new ColumnTracker(table, column, target);
        columnTrackers.add(ct);
        columnTrackersByTable.computeIfAbsent(table.toLowerCase(Locale.ROOT), _ -> new ArrayList<>()).add(ct);
    }

    public void registerCorrelationPair(String table, String ruleName, String columnA, String columnB, double targetR) {
        PairTracker pt = new PairTracker(table, ruleName, columnA, columnB, targetR);
        pairTrackers.add(pt);
        pairTrackersByTable.computeIfAbsent(table.toLowerCase(Locale.ROOT), _ -> new ArrayList<>()).add(pt);
    }

    public void recordColumnValue(String table, String columnLower, Object rawValue) {
        List<ColumnTracker> list = columnTrackersByTable.get(table.toLowerCase(Locale.ROOT));
        if (list == null) return;
        double numeric = toNumeric(rawValue);
        if (!Double.isFinite(numeric)) return;
        for (ColumnTracker ct : list) {
            if (ct.columnLower.equals(columnLower)) {
                ct.add(numeric, reservoirRng);
            }
        }
    }

    public void recordTableRow(String table, Map<String, Double> resolvedNumericValues) {
        String key = table.toLowerCase(Locale.ROOT);
        List<ColumnTracker> cols = columnTrackersByTable.get(key);
        if (cols != null) {
            for (ColumnTracker ct : cols) {
                Double v = resolvedNumericValues.get(ct.columnLower);
                if (v != null && Double.isFinite(v)) ct.add(v, reservoirRng);
            }
        }
        List<PairTracker> pairs = pairTrackersByTable.get(key);
        if (pairs != null) {
            for (PairTracker pt : pairs) {
                Double a = resolvedNumericValues.get(pt.colALower);
                Double b = resolvedNumericValues.get(pt.colBLower);
                if (a != null && b != null && Double.isFinite(a) && Double.isFinite(b)) {
                    pt.add(a, b, reservoirRng);
                }
            }
        }
    }

    public boolean tracksTable(String table) {
        String key = table.toLowerCase(Locale.ROOT);
        return columnTrackersByTable.containsKey(key) || pairTrackersByTable.containsKey(key);
    }

    public void recordRowAttempts(String table, int attempts) {
        if (attempts <= 0) return;
        RetryTracker rt = retryTrackers.computeIfAbsent(table, _ -> new RetryTracker());
        rt.totalRows++;
        rt.totalAttempts += attempts;
        if (attempts > 1) rt.retriedRows++;
    }

    public static double toNumeric(Object value) {
        if (value == null) return Double.NaN;
        if (value instanceof Number n) return n.doubleValue();
        if (value instanceof LocalDate ld) return ld.toEpochDay();
        if (value instanceof LocalDateTime ldt) return ldt.toLocalDate().toEpochDay() + (ldt.toLocalTime().toSecondOfDay() / 86_400.0);
        return Double.NaN;
    }

    public FidelitySummary summarize() {
        List<ColumnFidelity> colResults = new ArrayList<>();
        List<CorrelationFidelity> corrResults = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();
        double scoreSum = 0.0;
        int scoreCount = 0;

        for (ColumnTracker ct : columnTrackers) {
            ColumnFidelity cf = ct.evaluate();
            if (cf != null) {
                colResults.add(cf);
                if (!"LOW_SAMPLE".equals(cf.status())) {
                    scoreSum += cf.fidelityScorePct();
                    scoreCount++;
                }
            }
        }
        for (PairTracker pt : pairTrackers) {
            CorrelationFidelity cf = pt.evaluate();
            if (cf != null) {
                corrResults.add(cf);
                if (!"LOW_SAMPLE".equals(cf.status())) {
                    scoreSum += cf.fidelityScorePct();
                    scoreCount++;
                }
            }
        }
        for (Map.Entry<String, RetryTracker> e : retryTrackers.entrySet()) {
            RetryTracker rt = e.getValue();
            if (rt.totalRows >= 20 && rt.retriedRows > 0) {
                double retryPct = (rt.retriedRows * 100.0) / rt.totalRows;
                if (retryPct > 5.0) {
                    diagnostics.add(String.format(Locale.ROOT,
                            "%s: %.1f%% of rows required retry (%d/%d, avg %.2f attempts/row) — check whether a tight row check or unique key constraint conflicts with a column rule or curve.",
                            e.getKey(), retryPct, rt.retriedRows, rt.totalRows,
                            (double) rt.totalAttempts / rt.totalRows));
                }
            }
        }

        Double overall = scoreCount > 0 ? round1(scoreSum / scoreCount) : null;
        return new FidelitySummary(overall, List.copyOf(colResults), List.copyOf(corrResults), List.copyOf(diagnostics));
    }

    /** Computes Spearman rank correlation and converts to latent Gaussian-copula correlation r. */
    public static double estimateGaussianCorrelation(double[] xs, double[] ys, int n) {
        if (n < 3) return 0.0;
        double[] rx = averageRanks(xs, n);
        double[] ry = averageRanks(ys, n);
        double mx = 0.0, my = 0.0;
        for (int i = 0; i < n; i++) { mx += rx[i]; my += ry[i]; }
        mx /= n; my /= n;
        double cov = 0.0, vx = 0.0, vy = 0.0;
        for (int i = 0; i < n; i++) {
            double dx = rx[i] - mx;
            double dy = ry[i] - my;
            cov += dx * dy;
            vx += dx * dx;
            vy += dy * dy;
        }
        if (vx <= 1e-12 || vy <= 1e-12) return 0.0;
        double spearman = cov / Math.sqrt(vx * vy);
        return NormalMath.spearmanToGaussianR(spearman);
    }

    private static double[] averageRanks(double[] values, int n) {
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        Arrays.sort(order, Comparator.comparingDouble(i -> values[i]));
        double[] ranks = new double[n];
        int i = 0;
        while (i < n) {
            int j = i;
            while (j + 1 < n && values[order[j + 1]] == values[order[i]]) j++;
            double avg = 0.5 * (i + j) + 1.0;
            for (int k = i; k <= j; k++) ranks[order[k]] = avg;
            i = j + 1;
        }
        return ranks;
    }

    private static double round1(double v) { return Math.round(v * 10.0) / 10.0; }
    private static double round3(double v) { return Math.round(v * 1000.0) / 1000.0; }

    private static final class ColumnTracker {
        final String table;
        final String column;
        final String columnLower;
        final UnivariateDistribution target;
        final double[] reservoir = new double[RESERVOIR_CAP];
        long seen;
        int filled;

        ColumnTracker(String table, String column, UnivariateDistribution target) {
            this.table = table;
            this.column = column;
            this.columnLower = column.toLowerCase(Locale.ROOT);
            this.target = target;
        }

        void add(double v, SplittableRandom rng) {
            seen++;
            if (filled < RESERVOIR_CAP) {
                reservoir[filled++] = v;
            } else {
                long slot = rng.nextLong(seen);
                if (slot < RESERVOIR_CAP) reservoir[(int) slot] = v;
            }
        }

        ColumnFidelity evaluate() {
            if (filled == 0) return null;
            double[] sorted = Arrays.copyOf(reservoir, filled);
            Arrays.sort(sorted);
            double obsP10 = EmpiricalQuantileDistribution.percentileSorted(sorted, 0.10);
            double obsMed = EmpiricalQuantileDistribution.percentileSorted(sorted, 0.50);
            double obsP90 = EmpiricalQuantileDistribution.percentileSorted(sorted, 0.90);

            double maxD = 0.0;
            int idx = 0;
            while (idx < filled) {
                int end = idx;
                while (end + 1 < filled && sorted[end + 1] == sorted[idx]) end++;
                double x = sorted[idx];
                double empMid = 0.5 * ((double) idx / filled + (end + 1.0) / filled);
                double empHi = (end + 1.0) / filled;
                double zr = target.zeroRate();
                if (zr > 0.0 && x == 0.0) {
                    double targetZeroMass = zr + (1.0 - zr) * target.cdfContinuous(0.0);
                    maxD = Math.max(maxD, Math.abs(empHi - targetZeroMass));
                } else {
                    maxD = Math.max(maxD, Math.abs(empMid - target.cdf(x)));
                }
                idx = end + 1;
            }
            double score = Math.clamp((1.0 - maxD) * 100.0, 0.0, 100.0);
            String status;
            if (filled < 30) {
                status = "LOW_SAMPLE";
            } else {
                double threshold = Math.max(0.12, 1.95 / Math.sqrt(filled));
                status = maxD <= threshold ? "PASS" : "DRIFT";
            }
            UnivariateDistribution.SummaryStats sum = target.summary();
            return new ColumnFidelity(
                    table, column, target.name(), seen,
                    round3(sum.median()), round3(obsMed),
                    round3(sum.p10()), round3(obsP10),
                    round3(sum.p90()), round3(obsP90),
                    round3(maxD), round1(score), status
            );
        }
    }

    private static final class PairTracker {
        final String table;
        final String ruleName;
        final String columnA;
        final String columnB;
        final String colALower;
        final String colBLower;
        final double targetR;
        final double[] xs = new double[RESERVOIR_CAP];
        final double[] ys = new double[RESERVOIR_CAP];
        long seen;
        int filled;

        PairTracker(String table, String ruleName, String columnA, String columnB, double targetR) {
            this.table = table;
            this.ruleName = ruleName;
            this.columnA = columnA;
            this.columnB = columnB;
            this.colALower = columnA.trim().toLowerCase(Locale.ROOT);
            this.colBLower = columnB.trim().toLowerCase(Locale.ROOT);
            this.targetR = targetR;
        }

        void add(double a, double b, SplittableRandom rng) {
            seen++;
            if (filled < RESERVOIR_CAP) {
                xs[filled] = a;
                ys[filled] = b;
                filled++;
            } else {
                long slot = rng.nextLong(seen);
                if (slot < RESERVOIR_CAP) {
                    xs[(int) slot] = a;
                    ys[(int) slot] = b;
                }
            }
        }

        CorrelationFidelity evaluate() {
            if (filled == 0) return null;
            double obsR = estimateGaussianCorrelation(xs, ys, filled);
            double diff = Math.abs(obsR - targetR);
            double score = Math.clamp((1.0 - diff / 2.0) * 100.0, 0.0, 100.0);
            String status;
            if (filled < 30) {
                status = "LOW_SAMPLE";
            } else {
                double threshold = Math.max(0.14, 3.0 / Math.sqrt(filled));
                status = diff <= threshold ? "PASS" : "DRIFT";
            }
            return new CorrelationFidelity(
                    table, ruleName, columnA, columnB, seen,
                    round3(targetR), round3(obsR), round1(score), status
            );
        }
    }

    private static final class RetryTracker {
        long totalRows;
        long retriedRows;
        long totalAttempts;
    }
}
