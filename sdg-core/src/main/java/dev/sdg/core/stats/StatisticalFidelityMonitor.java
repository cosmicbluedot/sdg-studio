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
            String status, // PASS, DRIFT, LOW_SAMPLE
            Double tailDegreesOfFreedom,
            Double observedJointTailPct
    ) {
        public CorrelationFidelity(
                String table, String ruleName, String columnA, String columnB,
                long pairCount, double targetR, double observedR, double fidelityScorePct, String status
        ) {
            this(table, ruleName, columnA, columnB, pairCount, targetR, observedR, fidelityScorePct, status, null, null);
        }
    }

    public record CategoricalFidelity(
            String table,
            String column,
            long sampleCount,
            double totalVariationDistance,
            double fidelityScorePct,
            String status, // PASS, DRIFT, LOW_SAMPLE
            String topExpected,
            String topObserved
    ) {}

    public record SeasonalFidelity(
            String table,
            String column,
            String distribution,
            long sampleCount,
            double totalVariationDistance,
            double fidelityScorePct,
            String status // PASS, DRIFT, LOW_SAMPLE
    ) {}

    public record RuleFidelity(
            String table,
            String ruleType,        // NULL_GROUP, TIME_SERIES, CAT_DEP, CARDINALITY, DAY_LAG, XOR_SPLIT, COND_CARDINALITY, LIFECYCLE, STATE_MACHINE, SIBLING_SPLIT
            String ruleName,
            String targetSummary,
            String observedSummary,
            long sampleCount,
            Double fidelityScorePct, // null for INFO-only deterministic rule summaries
            String status            // PASS, DRIFT, LOW_SAMPLE, INFO
    ) {}

    public record FidelitySummary(
            Double overallScorePct,
            List<ColumnFidelity> columnCurves,
            List<CorrelationFidelity> correlations,
            List<CategoricalFidelity> categoricals,
            List<SeasonalFidelity> seasonals,
            List<RuleFidelity> rules,
            List<String> diagnostics
    ) {
        public FidelitySummary {
            columnCurves = columnCurves == null ? List.of() : List.copyOf(columnCurves);
            correlations = correlations == null ? List.of() : List.copyOf(correlations);
            categoricals = categoricals == null ? List.of() : List.copyOf(categoricals);
            seasonals = seasonals == null ? List.of() : List.copyOf(seasonals);
            rules = rules == null ? List.of() : List.copyOf(rules);
            diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        }

        public FidelitySummary(
                Double overallScorePct,
                List<ColumnFidelity> columnCurves,
                List<CorrelationFidelity> correlations,
                List<String> diagnostics
        ) {
            this(overallScorePct, columnCurves, correlations, List.of(), List.of(), List.of(), diagnostics);
        }

        public FidelitySummary(
                Double overallScorePct,
                List<ColumnFidelity> columnCurves,
                List<CorrelationFidelity> correlations,
                List<CategoricalFidelity> categoricals,
                List<SeasonalFidelity> seasonals,
                List<String> diagnostics
        ) {
            this(overallScorePct, columnCurves, correlations, categoricals, seasonals, List.of(), diagnostics);
        }

        @JsonIgnore
        public boolean isEmpty() {
            return columnCurves.isEmpty() && correlations.isEmpty()
                    && categoricals.isEmpty() && seasonals.isEmpty()
                    && rules.isEmpty() && diagnostics.isEmpty();
        }
    }

    private final List<ColumnTracker> columnTrackers = new ArrayList<>();
    private final Map<String, List<ColumnTracker>> columnTrackersByTable = new HashMap<>();
    private final List<PairTracker> pairTrackers = new ArrayList<>();
    private final Map<String, List<PairTracker>> pairTrackersByTable = new HashMap<>();
    private final List<CategoricalTracker> catTrackers = new ArrayList<>();
    private final Map<String, List<CategoricalTracker>> catTrackersByTable = new HashMap<>();
    private final List<SeasonalTracker> seasonalTrackers = new ArrayList<>();
    private final Map<String, List<SeasonalTracker>> seasonalTrackersByTable = new HashMap<>();
    private final List<RuleFidelitySupplier> ruleSuppliers = new ArrayList<>();
    private final List<RuleFidelity> staticRules = new ArrayList<>();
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
        registerCorrelationPair(table, ruleName, columnA, columnB, targetR, null);
    }

    public void registerCorrelationPair(
            String table, String ruleName, String columnA, String columnB, double targetR, Double tailDegreesOfFreedom
    ) {
        PairTracker pt = new PairTracker(table, ruleName, columnA, columnB, targetR, tailDegreesOfFreedom);
        pairTrackers.add(pt);
        pairTrackersByTable.computeIfAbsent(table.toLowerCase(Locale.ROOT), _ -> new ArrayList<>()).add(pt);
    }

    /** Appends a pre-aggregated business-rule fidelity or informational summary entry. */
    public void addRuleFidelity(RuleFidelity rf) {
        if (rf != null) staticRules.add(rf);
    }

    public NullGroupHandle registerNullGroup(String table, String ruleName, String targetLabel, double targetNullRate) {
        NullGroupHandle h = new NullGroupHandle(table, ruleName, targetLabel, Math.clamp(targetNullRate, 0.0, 1.0));
        ruleSuppliers.add(h);
        return h;
    }

    public TimeSeriesHandle registerTimeSeries(
            String table, String ruleName, double targetPhi, double driftPerStep, double driftPctPerStep
    ) {
        TimeSeriesHandle h = new TimeSeriesHandle(table, ruleName, targetPhi, driftPerStep, driftPctPerStep);
        ruleSuppliers.add(h);
        return h;
    }

    public CategoricalDepHandle registerCategoricalDep(
            String table, String ruleName, String givenToTargetLabel, Map<String, Map<String, Double>> expectedByKey
    ) {
        CategoricalDepHandle h = new CategoricalDepHandle(table, ruleName, givenToTargetLabel, expectedByKey);
        ruleSuppliers.add(h);
        return h;
    }

    public CountCurveHandle registerCountCurve(
            String table, String ruleName, String targetLabel, UnivariateDistribution target
    ) {
        CountCurveHandle h = new CountCurveHandle(table, ruleName, targetLabel, target, reservoirRng);
        ruleSuppliers.add(h);
        return h;
    }

    public DayLagHandle registerDayLag(
            String table, String ruleName, int minDays, int maxDays, String distribution, Double median, Double p90
    ) {
        DayLagHandle h = new DayLagHandle(table, ruleName, minDays, maxDays, distribution, median, p90, reservoirRng);
        ruleSuppliers.add(h);
        return h;
    }

    public void registerCategorical(String table, String column, Map<String, Double> expectedWeights) {
        if (expectedWeights == null || expectedWeights.isEmpty()) return;
        CategoricalTracker ct = new CategoricalTracker(table, column, expectedWeights);
        catTrackers.add(ct);
        catTrackersByTable.computeIfAbsent(table.toLowerCase(Locale.ROOT), _ -> new ArrayList<>()).add(ct);
    }

    public void registerSeasonal(String table, String column, String distribution, long startEpoch, long endEpoch, double[] expectedBucketProbs) {
        if (expectedBucketProbs == null || expectedBucketProbs.length < 2 || endEpoch <= startEpoch) return;
        SeasonalTracker st = new SeasonalTracker(table, column, distribution, startEpoch, endEpoch, expectedBucketProbs);
        seasonalTrackers.add(st);
        seasonalTrackersByTable.computeIfAbsent(table.toLowerCase(Locale.ROOT), _ -> new ArrayList<>()).add(st);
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

    public void recordCategoricalAndSeasonal(String table, Map<String, Object> rowValues) {
        String key = table.toLowerCase(Locale.ROOT);
        List<CategoricalTracker> cats = catTrackersByTable.get(key);
        if (cats != null) {
            for (CategoricalTracker ct : cats) {
                for (Map.Entry<String, Object> e : rowValues.entrySet()) {
                    if (e.getKey().equalsIgnoreCase(ct.column) && e.getValue() != null) {
                        ct.add(e.getValue().toString());
                        break;
                    }
                }
            }
        }
        List<SeasonalTracker> seas = seasonalTrackersByTable.get(key);
        if (seas != null) {
            for (SeasonalTracker st : seas) {
                for (Map.Entry<String, Object> e : rowValues.entrySet()) {
                    if (e.getKey().equalsIgnoreCase(st.column) && e.getValue() != null) {
                        double ep = toNumeric(e.getValue());
                        if (Double.isFinite(ep)) st.add((long) Math.floor(ep));
                        break;
                    }
                }
            }
        }
    }

    public boolean tracksTable(String table) {
        String key = table.toLowerCase(Locale.ROOT);
        return columnTrackersByTable.containsKey(key) || pairTrackersByTable.containsKey(key)
                || catTrackersByTable.containsKey(key) || seasonalTrackersByTable.containsKey(key);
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
        List<CategoricalFidelity> catResults = new ArrayList<>();
        List<SeasonalFidelity> seasonalResults = new ArrayList<>();
        List<RuleFidelity> ruleResults = new ArrayList<>();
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
        for (CategoricalTracker ct : catTrackers) {
            CategoricalFidelity cf = ct.evaluate();
            if (cf != null) {
                catResults.add(cf);
                if (!"LOW_SAMPLE".equals(cf.status())) {
                    scoreSum += cf.fidelityScorePct();
                    scoreCount++;
                }
            }
        }
        for (SeasonalTracker st : seasonalTrackers) {
            SeasonalFidelity sf = st.evaluate();
            if (sf != null) {
                seasonalResults.add(sf);
                if (!"LOW_SAMPLE".equals(sf.status())) {
                    scoreSum += sf.fidelityScorePct();
                    scoreCount++;
                }
            }
        }
        for (RuleFidelitySupplier sup : ruleSuppliers) {
            RuleFidelity rf = sup.evaluate();
            if (rf != null) {
                ruleResults.add(rf);
                if (rf.fidelityScorePct() != null && ("PASS".equals(rf.status()) || "DRIFT".equals(rf.status()))) {
                    scoreSum += rf.fidelityScorePct();
                    scoreCount++;
                }
            }
        }
        for (RuleFidelity rf : staticRules) {
            ruleResults.add(rf);
            if (rf.fidelityScorePct() != null && ("PASS".equals(rf.status()) || "DRIFT".equals(rf.status()))) {
                scoreSum += rf.fidelityScorePct();
                scoreCount++;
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
        return new FidelitySummary(overall, List.copyOf(colResults), List.copyOf(corrResults),
                List.copyOf(catResults), List.copyOf(seasonalResults), List.copyOf(ruleResults), List.copyOf(diagnostics));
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
                } else if (target instanceof WhatIfOverlayDistribution && (x == target.min() || x == target.max())) {
                    maxD = Math.max(maxD, Math.abs(empHi - target.cdf(x)));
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
        final Double tailDegreesOfFreedom;
        final double[] xs = new double[RESERVOIR_CAP];
        final double[] ys = new double[RESERVOIR_CAP];
        long seen;
        int filled;

        PairTracker(String table, String ruleName, String columnA, String columnB, double targetR, Double tailDegreesOfFreedom) {
            this.table = table;
            this.ruleName = ruleName;
            this.columnA = columnA;
            this.columnB = columnB;
            this.colALower = columnA.trim().toLowerCase(Locale.ROOT);
            this.colBLower = columnB.trim().toLowerCase(Locale.ROOT);
            this.targetR = targetR;
            this.tailDegreesOfFreedom = (tailDegreesOfFreedom != null && Double.isFinite(tailDegreesOfFreedom)
                    && tailDegreesOfFreedom > 2.0 && tailDegreesOfFreedom <= 200.0)
                    ? tailDegreesOfFreedom
                    : null;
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
            Double jointTailPct = null;
            if (tailDegreesOfFreedom != null && filled >= 30) {
                double[] rx = averageRanks(xs, filled);
                double[] ry = averageRanks(ys, filled);
                double hiCut = 0.90 * filled;
                double loCut = 0.10 * filled;
                int hits = 0;
                for (int i = 0; i < filled; i++) {
                    if (targetR >= 0.0 ? (rx[i] > hiCut && ry[i] > hiCut) : (rx[i] > hiCut && ry[i] <= loCut)) {
                        hits++;
                    }
                }
                jointTailPct = round1((hits * 100.0) / filled);
            }
            return new CorrelationFidelity(
                    table, ruleName, columnA, columnB, seen,
                    round3(targetR), round3(obsR), round1(score), status,
                    tailDegreesOfFreedom, jointTailPct
            );
        }
    }

    private static final class CategoricalTracker {
        final String table;
        final String column;
        final Map<String, Double> expectedProbs = new LinkedHashMap<>();
        final Map<String, Long> observedCounts = new HashMap<>();
        long total;

        CategoricalTracker(String table, String column, Map<String, Double> weights) {
            this.table = table;
            this.column = column;
            double sum = 0.0;
            for (double w : weights.values()) sum += Math.max(0.0, w);
            if (sum <= 0.0) sum = 1.0;
            for (var e : weights.entrySet()) {
                expectedProbs.put(e.getKey(), Math.max(0.0, e.getValue()) / sum);
            }
        }

        void add(String val) {
            total++;
            if (observedCounts.size() < 256 || observedCounts.containsKey(val)) {
                observedCounts.merge(val, 1L, Long::sum);
            } else {
                observedCounts.merge("__OTHER__", 1L, Long::sum);
            }
        }

        CategoricalFidelity evaluate() {
            if (total == 0) return null;
            Set<String> allKeys = new LinkedHashSet<>(expectedProbs.keySet());
            allKeys.addAll(observedCounts.keySet());
            double l1 = 0.0;
            for (String k : allKeys) {
                double exp = expectedProbs.getOrDefault(k, 0.0);
                double obs = observedCounts.getOrDefault(k, 0L) / (double) total;
                l1 += Math.abs(exp - obs);
            }
            double tvd = Math.clamp(0.5 * l1, 0.0, 1.0);
            double score = Math.clamp((1.0 - tvd) * 100.0, 0.0, 100.0);
            String topExp = expectedProbs.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(e -> e.getKey() + " (" + Math.round(e.getValue() * 100) + "%)")
                    .orElse("-");
            String topObs = observedCounts.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(e -> e.getKey() + " (" + Math.round((e.getValue() * 100.0) / total) + "%)")
                    .orElse("-");
            String status = total < 30 ? "LOW_SAMPLE"
                    : (tvd <= Math.max(0.12, 1.8 / Math.sqrt(total)) ? "PASS" : "DRIFT");
            return new CategoricalFidelity(table, column, total, round3(tvd), round1(score), status, topExp, topObs);
        }
    }

    private static final class SeasonalTracker {
        final String table;
        final String column;
        final String distribution;
        final long startEpoch;
        final long span;
        final double[] expected;
        final long[] observed;
        long total;

        SeasonalTracker(String table, String column, String distribution, long startEpoch, long endEpoch, double[] expectedProbs) {
            this.table = table;
            this.column = column;
            this.distribution = distribution;
            this.startEpoch = startEpoch;
            this.span = Math.max(1L, endEpoch - startEpoch + 1L);
            double sum = 0.0;
            for (double p : expectedProbs) sum += Math.max(0.0, p);
            if (sum <= 0.0) sum = 1.0;
            this.expected = new double[expectedProbs.length];
            for (int i = 0; i < expectedProbs.length; i++) this.expected[i] = Math.max(0.0, expectedProbs[i]) / sum;
            this.observed = new long[expectedProbs.length];
        }

        void add(long epochDay) {
            if (epochDay < startEpoch || epochDay >= startEpoch + span) return;
            int idx = Math.clamp((int) (((epochDay - startEpoch) * observed.length) / span), 0, observed.length - 1);
            observed[idx]++;
            total++;
        }

        SeasonalFidelity evaluate() {
            if (total == 0) return null;
            double l1 = 0.0;
            for (int i = 0; i < expected.length; i++) {
                l1 += Math.abs(expected[i] - (observed[i] / (double) total));
            }
            double tvd = Math.clamp(0.5 * l1, 0.0, 1.0);
            double score = Math.clamp((1.0 - tvd) * 100.0, 0.0, 100.0);
            String status = total < 40 ? "LOW_SAMPLE"
                    : (tvd <= Math.max(0.18, 2.6 / Math.sqrt(total)) ? "PASS" : "DRIFT");
            return new SeasonalFidelity(table, column, distribution, total, round3(tvd), round1(score), status);
        }
    }

    private static final class RetryTracker {
        long totalRows;
        long retriedRows;
        long totalAttempts;
    }

    private interface RuleFidelitySupplier {
        RuleFidelity evaluate();
    }

    /** Streaming O(1) verifier for a "Blank Together" (correlated nullability) group. */
    public static final class NullGroupHandle implements RuleFidelitySupplier {
        private final String table;
        private final String ruleName;
        private final String targetLabel;
        private final double targetNullRate;
        private long eligible;
        private long allNull;
        private long partial;
        private long inverseViolations;

        NullGroupHandle(String table, String ruleName, String targetLabel, double targetNullRate) {
            this.table = table;
            this.ruleName = ruleName;
            this.targetLabel = targetLabel;
            this.targetNullRate = targetNullRate;
        }

        public void record(boolean conditionMatched, int nullCount, int totalCols, boolean checkInverse) {
            if (totalCols < 2) return;
            if (conditionMatched) {
                eligible++;
                if (nullCount == totalCols) allNull++;
                else if (nullCount > 0) partial++;
            } else if (checkInverse && nullCount > 0) {
                inverseViolations++;
            }
        }

        @Override
        public RuleFidelity evaluate() {
            if (eligible == 0 && inverseViolations == 0) return null;
            if (partial > 0 || inverseViolations > 0) {
                String obs = String.format(Locale.ROOT, "%d partial, %d inverse violation(s)", partial, inverseViolations);
                return new RuleFidelity(table, "NULL_GROUP", ruleName, targetLabel, obs, eligible, 0.0, "DRIFT");
            }
            double obsRate = eligible == 0 ? 0.0 : (double) allNull / eligible;
            double diff = Math.abs(obsRate - targetNullRate);
            double score = round1(Math.clamp((1.0 - diff) * 100.0, 0.0, 100.0));
            String status;
            if (eligible < 20) {
                status = "LOW_SAMPLE";
            } else {
                double thresh = (targetNullRate <= 0.001 || targetNullRate >= 0.999)
                        ? 0.005
                        : Math.max(0.10, 2.0 / Math.sqrt(eligible));
                status = diff <= thresh ? "PASS" : "DRIFT";
            }
            String obs = String.format(Locale.ROOT, "%.1f%% blank (%d/%d, 0 partial)", obsRate * 100.0, allNull, eligible);
            return new RuleFidelity(table, "NULL_GROUP", ruleName, targetLabel, obs, eligible, score, status);
        }
    }

    /** Streaming bounded-memory panel lag-1 autocorrelation &amp; step-drift verifier for AR(1) / Random Walk. */
    public static final class TimeSeriesHandle implements RuleFidelitySupplier {
        private static final int MAX_PARTITIONS = 4096;
        private final String table;
        private final String ruleName;
        private final double targetPhi;
        private final double driftPerStep;
        private final double driftPctPerStep;
        private final Map<String, Double> prevByPart = new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Double> eldest) {
                return size() > MAX_PARTITIONS;
            }
        };
        private long pairs;
        private long distinctPartitions;
        private double meanX;
        private double meanY;
        private double m2X;
        private double m2Y;
        private double cXY;
        private double sumDelta;

        TimeSeriesHandle(String table, String ruleName, double targetPhi, double driftPerStep, double driftPctPerStep) {
            this.table = table;
            this.ruleName = ruleName;
            this.targetPhi = Math.clamp(targetPhi, -0.99, 1.0);
            this.driftPerStep = driftPerStep;
            this.driftPctPerStep = driftPctPerStep;
        }

        public void recordCommitted(String partitionKey, double value, double anchor) {
            if (!Double.isFinite(value)) return;
            Double prev = prevByPart.put(partitionKey, value);
            if (prev == null) {
                distinctPartitions++;
                return;
            }
            sumDelta += (value - prev);
            // Center around known anchor for stationary AR(1) to eliminate between-parent heterogeneity bias
            double x = targetPhi >= 0.999 ? prev : (prev - anchor);
            double y = targetPhi >= 0.999 ? value : (value - anchor);
            pairs++;
            double dx = x - meanX;
            double dy = y - meanY;
            meanX += dx / pairs;
            meanY += dy / pairs;
            m2X += dx * (x - meanX);
            m2Y += dy * (y - meanY);
            cXY += dx * (y - meanY);
        }

        @Override
        public RuleFidelity evaluate() {
            if (pairs == 0) return null;
            double obsPhi = (m2X > 1e-12 && m2Y > 1e-12)
                    ? Math.clamp(cXY / Math.sqrt(m2X * m2Y), -1.0, 1.0)
                    : (targetPhi >= 0.999 ? 1.0 : 0.0);
            double avgDelta = sumDelta / pairs;
            double diff = Math.abs(obsPhi - targetPhi);
            double score = round1(Math.clamp((1.0 - diff / 2.0) * 100.0, 0.0, 100.0));
            String status = pairs < 20 ? "LOW_SAMPLE"
                    : (diff <= Math.max(0.16, 2.8 / Math.sqrt(pairs)) ? "PASS" : "DRIFT");
            StringBuilder target = new StringBuilder();
            target.append(targetPhi >= 0.999 ? "Random walk (φ=1.00)" : String.format(Locale.ROOT, "AR(1) φ=%.2f", targetPhi));
            if (Math.abs(driftPerStep) > 1e-9) {
                target.append(String.format(Locale.ROOT, ", %s%s/step",
                        driftPerStep > 0 ? "+" : "", UnivariateDistribution.formatCompact(driftPerStep)));
            } else if (Math.abs(driftPctPerStep) > 1e-9) {
                target.append(String.format(Locale.ROOT, ", %s%.1f%%/step",
                        driftPctPerStep > 0 ? "+" : "", driftPctPerStep * 100.0));
            }
            String obs = String.format(Locale.ROOT, "φ̂=%.2f, avg Δ %s%s (%d series)",
                    obsPhi, avgDelta >= 0 ? "+" : "", UnivariateDistribution.formatCompact(avgDelta), distinctPartitions);
            return new RuleFidelity(table, "TIME_SERIES", ruleName, target.toString(), obs, pairs, score, status);
        }
    }

    /** Streaming sample-weighted conditional TVD verifier for a Conditional Probability Table (CPT). */
    public static final class CategoricalDepHandle implements RuleFidelitySupplier {
        private static final int MAX_BUCKETS = 64;
        private static final int MAX_VALUES = 64;
        private final String table;
        private final String ruleName;
        private final String label;
        private final Map<String, Map<String, Double>> expectedByKey;
        private final Map<String, Map<String, Long>> observedByKey = new LinkedHashMap<>();
        private final Map<String, Long> totalsByKey = new HashMap<>();
        private long totalMatched;

        CategoricalDepHandle(
                String table, String ruleName, String label, Map<String, Map<String, Double>> expectedByKey
        ) {
            this.table = table;
            this.ruleName = ruleName;
            this.label = label;
            this.expectedByKey = expectedByKey;
        }

        public void record(String matchedKey, String observedValue) {
            if (matchedKey == null || observedValue == null || !expectedByKey.containsKey(matchedKey)) return;
            if (!observedByKey.containsKey(matchedKey) && observedByKey.size() >= MAX_BUCKETS) return;
            Map<String, Long> counts = observedByKey.computeIfAbsent(matchedKey, _ -> new HashMap<>());
            if (counts.size() < MAX_VALUES || counts.containsKey(observedValue)) {
                counts.merge(observedValue, 1L, Long::sum);
            } else {
                counts.merge("__OTHER__", 1L, Long::sum);
            }
            totalsByKey.merge(matchedKey, 1L, Long::sum);
            totalMatched++;
        }

        @Override
        public RuleFidelity evaluate() {
            if (totalMatched == 0) return null;
            double weightedTvd = 0.0;
            String topKey = null;
            long topKeyCount = 0;
            for (var e : observedByKey.entrySet()) {
                String k = e.getKey();
                long nk = totalsByKey.getOrDefault(k, 0L);
                if (nk == 0) continue;
                if (nk > topKeyCount) { topKeyCount = nk; topKey = k; }
                Map<String, Double> exp = expectedByKey.getOrDefault(k, Map.of());
                Map<String, Long> obs = e.getValue();
                Set<String> allVals = new HashSet<>(exp.keySet());
                allVals.addAll(obs.keySet());
                double l1 = 0.0;
                for (String v : allVals) {
                    l1 += Math.abs(exp.getOrDefault(v, 0.0) - (obs.getOrDefault(v, 0L) / (double) nk));
                }
                weightedTvd += (0.5 * l1) * ((double) nk / totalMatched);
            }
            double tvd = Math.clamp(weightedTvd, 0.0, 1.0);
            double score = round1(Math.clamp((1.0 - tvd) * 100.0, 0.0, 100.0));
            String status = totalMatched < 20 ? "LOW_SAMPLE"
                    : (tvd <= Math.max(0.15, 2.2 * Math.sqrt(Math.max(1, observedByKey.size()) / (double) totalMatched))
                            ? "PASS" : "DRIFT");
            String topSnippet = "";
            if (topKey != null && topKeyCount > 0) {
                var topObs = observedByKey.get(topKey).entrySet().stream()
                        .max(Map.Entry.comparingByValue()).orElse(null);
                if (topObs != null) {
                    long obsPct = Math.round((topObs.getValue() * 100.0) / topKeyCount);
                    long expPct = Math.round(expectedByKey.getOrDefault(topKey, Map.of()).getOrDefault(topObs.getKey(), 0.0) * 100.0);
                    topSnippet = String.format(Locale.ROOT, " · %s: %s %d%% (exp %d%%)", topKey, topObs.getKey(), obsPct, expPct);
                }
            }
            String target = label + " (" + expectedByKey.size() + " cases)";
            String obs = String.format(Locale.ROOT, "TVD=%.3f%s", tvd, topSnippet);
            return new RuleFidelity(table, "CAT_DEP", ruleName, target, obs, totalMatched, score, status);
        }
    }

    /** Streaming verifier for Poisson / Negative Binomial parent-child count curves. */
    public static final class CountCurveHandle implements RuleFidelitySupplier {
        private final String table;
        private final String ruleName;
        private final String targetLabel;
        private final UnivariateDistribution target;
        private final SplittableRandom rng;
        private final double[] reservoir = new double[RESERVOIR_CAP];
        private long n;
        private int filled;
        private double mean;
        private double m2;

        CountCurveHandle(String table, String ruleName, String targetLabel, UnivariateDistribution target, SplittableRandom rng) {
            this.table = table;
            this.ruleName = ruleName;
            this.targetLabel = targetLabel;
            this.target = target;
            this.rng = rng;
        }

        public void record(int count) {
            n++;
            double d = count - mean;
            mean += d / n;
            m2 += d * (count - mean);
            if (filled < RESERVOIR_CAP) {
                reservoir[filled++] = count;
            } else {
                long slot = rng.nextLong(n);
                if (slot < RESERVOIR_CAP) reservoir[(int) slot] = count;
            }
        }

        @Override
        public RuleFidelity evaluate() {
            if (filled == 0) return null;
            double[] sorted = Arrays.copyOf(reservoir, filled);
            Arrays.sort(sorted);
            double maxD = 0.0;
            int idx = 0;
            while (idx < filled) {
                int end = idx;
                while (end + 1 < filled && sorted[end + 1] == sorted[idx]) end++;
                double empMid = 0.5 * ((double) idx / filled + (end + 1.0) / filled);
                maxD = Math.max(maxD, Math.abs(empMid - target.cdfContinuous(sorted[idx])));
                idx = end + 1;
            }
            double var = n > 1 ? m2 / (n - 1) : 0.0;
            double vmr = mean > 1e-6 ? var / mean : 0.0;
            double score = round1(Math.clamp((1.0 - maxD) * 100.0, 0.0, 100.0));
            String status = filled < 20 ? "LOW_SAMPLE"
                    : (maxD <= Math.max(0.14, 2.0 / Math.sqrt(filled)) ? "PASS" : "DRIFT");
            String obs = String.format(Locale.ROOT, "μ̂=%.2f, σ²/μ=%.2f (%d parents)", mean, vmr, n);
            return new RuleFidelity(table, "CARDINALITY", ruleName, targetLabel, obs, n, score, status);
        }
    }

    /** Streaming verifier for curved RELATIVE_DATE, lifecycle step, and state-machine day lags. */
    public static final class DayLagHandle implements RuleFidelitySupplier {
        private final String table;
        private final String ruleName;
        private final int minDays;
        private final int maxDays;
        private final String distribution;
        private final Double median;
        private final Double p90;
        private final SplittableRandom rng;
        private final double[] reservoir = new double[RESERVOIR_CAP];
        private long n;
        private int filled;

        DayLagHandle(
                String table, String ruleName, int minDays, int maxDays,
                String distribution, Double median, Double p90, SplittableRandom rng
        ) {
            this.table = table;
            this.ruleName = ruleName;
            this.minDays = minDays;
            this.maxDays = Math.max(minDays, maxDays);
            this.distribution = DistributionFactory.normalizeName(distribution);
            this.median = median;
            this.p90 = p90;
            this.rng = rng;
        }

        public void record(int lagDays) {
            n++;
            if (filled < RESERVOIR_CAP) {
                reservoir[filled++] = lagDays;
            } else {
                long slot = rng.nextLong(n);
                if (slot < RESERVOIR_CAP) reservoir[(int) slot] = lagDays;
            }
        }

        @Override
        public RuleFidelity evaluate() {
            if (filled == 0) return null;
            double[] sorted = Arrays.copyOf(reservoir, filled);
            Arrays.sort(sorted);
            double maxD = 0.0;
            int idx = 0;
            while (idx < filled) {
                int end = idx;
                while (end + 1 < filled && sorted[end + 1] == sorted[idx]) end++;
                double empMid = 0.5 * ((double) idx / filled + (end + 1.0) / filled);
                double targetMid = DistributionFactory.dayGapCdfMid((int) Math.round(sorted[idx]), minDays, maxDays, distribution, median, p90);
                maxD = Math.max(maxD, Math.abs(empMid - targetMid));
                idx = end + 1;
            }
            double obsMed = EmpiricalQuantileDistribution.percentileSorted(sorted, 0.50);
            double obsP90 = EmpiricalQuantileDistribution.percentileSorted(sorted, 0.90);
            double[] tq = DistributionFactory.dayGapTargetQuantiles(minDays, maxDays, distribution, median, p90);
            double score = round1(Math.clamp((1.0 - maxD) * 100.0, 0.0, 100.0));
            String status = filled < 20 ? "LOW_SAMPLE"
                    : (maxD <= Math.max(0.14, 2.0 / Math.sqrt(filled)) ? "PASS" : "DRIFT");
            String target = String.format(Locale.ROOT, "%s med %.0fd, P90 %.0fd [%d..%d]",
                    distribution, tq[0], tq[1], minDays, maxDays);
            String obs = String.format(Locale.ROOT, "med %.0fd, P90 %.0fd", obsMed, obsP90);
            return new RuleFidelity(table, "DAY_LAG", ruleName, target, obs, n, score, status);
        }
    }
}
