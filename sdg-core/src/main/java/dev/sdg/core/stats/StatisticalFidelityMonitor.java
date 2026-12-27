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

    static final int RESERVOIR_CAP = 2048;

    public record ColumnFidelity(
            String table, String column, String distribution, long sampleCount,
            double targetMedian, double observedMedian, double targetP10, double observedP10,
            double targetP90, double observedP90, double ksDistance, double fidelityScorePct,
            String status, Double binMin, Double binMax, List<Double> targetBins, List<Double> observedBins
    ) {
        public ColumnFidelity {
            targetBins = targetBins == null ? null : List.copyOf(targetBins);
            observedBins = observedBins == null ? null : List.copyOf(observedBins);
        }

        public ColumnFidelity(
                String table, String column, String distribution, long sampleCount,
                double targetMedian, double observedMedian, double targetP10, double observedP10,
                double targetP90, double observedP90, double ksDistance, double fidelityScorePct, String status
        ) {
            this(table, column, distribution, sampleCount, targetMedian, observedMedian,
                    targetP10, observedP10, targetP90, observedP90, ksDistance, fidelityScorePct, status,
                    null, null, null, null);
        }
    }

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

    public record CategoryShare(String label, double expectedPct, double observedPct) {}

    public record CategoricalFidelity(
            String table, String column, long sampleCount, double totalVariationDistance,
            double fidelityScorePct, String status, String topExpected, String topObserved,
            List<CategoryShare> shares
    ) {
        public CategoricalFidelity {
            shares = shares == null ? List.of() : List.copyOf(shares);
        }

        public CategoricalFidelity(
                String table, String column, long sampleCount, double totalVariationDistance,
                double fidelityScorePct, String status, String topExpected, String topObserved
        ) {
            this(table, column, sampleCount, totalVariationDistance, fidelityScorePct, status,
                    topExpected, topObserved, List.of());
        }
    }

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

    public record SlicedWassersteinFidelity(
            String table,
            List<String> columns,
            long sampleCount,
            long referenceCount,
            int projectionCount,
            double sw2Distance,
            double fidelityScorePct,
            String status // PASS, DRIFT, LOW_SAMPLE, SKIPPED
    ) {
        public SlicedWassersteinFidelity {
            columns = columns == null ? List.of() : List.copyOf(columns);
        }
    }

    public record FidelitySummary(
            Double overallScorePct,
            List<ColumnFidelity> columnCurves,
            List<CorrelationFidelity> correlations,
            List<CategoricalFidelity> categoricals,
            List<SeasonalFidelity> seasonals,
            List<RuleFidelity> rules,
            List<SlicedWassersteinFidelity> multivariateFidelity,
            List<String> diagnostics
    ) {
        public FidelitySummary {
            columnCurves = columnCurves == null ? List.of() : List.copyOf(columnCurves);
            correlations = correlations == null ? List.of() : List.copyOf(correlations);
            categoricals = categoricals == null ? List.of() : List.copyOf(categoricals);
            seasonals = seasonals == null ? List.of() : List.copyOf(seasonals);
            rules = rules == null ? List.of() : List.copyOf(rules);
            multivariateFidelity = multivariateFidelity == null ? List.of() : List.copyOf(multivariateFidelity);
            diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        }

        public FidelitySummary(
                Double overallScorePct,
                List<ColumnFidelity> columnCurves,
                List<CorrelationFidelity> correlations,
                List<String> diagnostics
        ) {
            this(overallScorePct, columnCurves, correlations, List.of(), List.of(), List.of(), List.of(), diagnostics);
        }

        public FidelitySummary(
                Double overallScorePct,
                List<ColumnFidelity> columnCurves,
                List<CorrelationFidelity> correlations,
                List<CategoricalFidelity> categoricals,
                List<SeasonalFidelity> seasonals,
                List<String> diagnostics
        ) {
            this(overallScorePct, columnCurves, correlations, categoricals, seasonals, List.of(), List.of(), diagnostics);
        }

        public FidelitySummary(
                Double overallScorePct,
                List<ColumnFidelity> columnCurves,
                List<CorrelationFidelity> correlations,
                List<CategoricalFidelity> categoricals,
                List<SeasonalFidelity> seasonals,
                List<RuleFidelity> rules,
                List<String> diagnostics
        ) {
            this(overallScorePct, columnCurves, correlations, categoricals, seasonals, rules, List.of(), diagnostics);
        }

        @JsonIgnore
        public boolean isEmpty() {
            return columnCurves.isEmpty() && correlations.isEmpty()
                    && categoricals.isEmpty() && seasonals.isEmpty()
                    && rules.isEmpty() && multivariateFidelity.isEmpty() && diagnostics.isEmpty();
        }
    }

    private final List<ColumnFidelityTrackers.ColumnTracker> columnTrackers = new ArrayList<>();
    private final Map<String, List<ColumnFidelityTrackers.ColumnTracker>> columnTrackersByTable = new HashMap<>();
    private final List<ColumnFidelityTrackers.PairTracker> pairTrackers = new ArrayList<>();
    private final Map<String, List<ColumnFidelityTrackers.PairTracker>> pairTrackersByTable = new HashMap<>();
    private final List<ColumnFidelityTrackers.CategoricalTracker> catTrackers = new ArrayList<>();
    private final Map<String, List<ColumnFidelityTrackers.CategoricalTracker>> catTrackersByTable = new HashMap<>();
    private final List<ColumnFidelityTrackers.SeasonalTracker> seasonalTrackers = new ArrayList<>();
    private final Map<String, List<ColumnFidelityTrackers.SeasonalTracker>> seasonalTrackersByTable = new HashMap<>();
    private final List<RuleFidelitySupplier> ruleSuppliers = new ArrayList<>();
    private final List<RuleFidelity> staticRules = new ArrayList<>();
    private final List<MultivariateFidelityTracker> multivariateTrackers = new ArrayList<>();
    private final Map<String, MultivariateFidelityTracker> multivariateTrackersByTable = new HashMap<>();
    private final Map<String, RetryTracker> retryTrackers = new LinkedHashMap<>();
    private final long baseSeed;

    public StatisticalFidelityMonitor(long seed) {
        this.baseSeed = seed ^ 0x6A09E667F3BCC909L;
    }

    private SplittableRandom trackerRng(String kind, String table, String name) {
        long h = baseSeed ^ 0x9E3779B97F4A7C15L;
        h = mixString(h, kind);
        h = mixString(h, table == null ? "" : table.toLowerCase(Locale.ROOT));
        h = mixString(h, name == null ? "" : name.toLowerCase(Locale.ROOT));
        return new SplittableRandom(h ^ (h >>> 31));
    }

    private static long mixString(long h, String s) {
        for (int i = 0; i < s.length(); i++) {
            h = (h ^ s.charAt(i)) * 0xBF58476D1CE4E5B9L;
        }
        return (h ^ 0xFFL) * 0x94D049BB133111EBL;
    }

    /**
     * Deterministically merges a component-scoped monitor into this root monitor in canonical
     * component order so single-threaded and multi-core component runs emit identical summaries.
     */
    public void mergeFrom(StatisticalFidelityMonitor other) {
        if (other == null || other == this) return;
        for (ColumnFidelityTrackers.ColumnTracker ct : other.columnTrackers) {
            columnTrackers.add(ct);
            columnTrackersByTable.computeIfAbsent(ct.table.toLowerCase(Locale.ROOT), _ -> new ArrayList<>()).add(ct);
        }
        for (ColumnFidelityTrackers.PairTracker pt : other.pairTrackers) {
            pairTrackers.add(pt);
            pairTrackersByTable.computeIfAbsent(pt.table.toLowerCase(Locale.ROOT), _ -> new ArrayList<>()).add(pt);
        }
        for (ColumnFidelityTrackers.CategoricalTracker ct : other.catTrackers) {
            catTrackers.add(ct);
            catTrackersByTable.computeIfAbsent(ct.table.toLowerCase(Locale.ROOT), _ -> new ArrayList<>()).add(ct);
        }
        for (ColumnFidelityTrackers.SeasonalTracker st : other.seasonalTrackers) {
            seasonalTrackers.add(st);
            seasonalTrackersByTable.computeIfAbsent(st.table.toLowerCase(Locale.ROOT), _ -> new ArrayList<>()).add(st);
        }
        ruleSuppliers.addAll(other.ruleSuppliers);
        staticRules.addAll(other.staticRules);
        for (MultivariateFidelityTracker mv : other.multivariateTrackers) {
            String key = mv.table.toLowerCase(Locale.ROOT);
            MultivariateFidelityTracker existing = multivariateTrackersByTable.get(key);
            if (existing == null) {
                MultivariateFidelityTracker copy = new MultivariateFidelityTracker(
                        mv.table, mv.columns, mv.referenceRows, trackerRng("MV", mv.table, String.join("|", mv.columns)), mv.metricSeed);
                copy.merge(mv);
                multivariateTrackers.add(copy);
                multivariateTrackersByTable.put(key, copy);
            } else {
                existing.merge(mv);
            }
        }
        for (Map.Entry<String, RetryTracker> e : other.retryTrackers.entrySet()) {
            RetryTracker dst = retryTrackers.computeIfAbsent(e.getKey(), _ -> new RetryTracker());
            dst.totalRows += e.getValue().totalRows;
            dst.totalAttempts += e.getValue().totalAttempts;
            dst.retriedRows += e.getValue().retriedRows;
        }
    }

    public void registerColumn(String table, String column, UnivariateDistribution target) {
        ColumnFidelityTrackers.ColumnTracker ct = new ColumnFidelityTrackers.ColumnTracker(
                table, column, target, trackerRng("COL", table, column));
        columnTrackers.add(ct);
        columnTrackersByTable.computeIfAbsent(table.toLowerCase(Locale.ROOT), _ -> new ArrayList<>()).add(ct);
    }

    public void registerCorrelationPair(String table, String ruleName, String columnA, String columnB, double targetR) {
        registerCorrelationPair(table, ruleName, columnA, columnB, targetR, null);
    }

    public void registerCorrelationPair(
            String table, String ruleName, String columnA, String columnB, double targetR, Double tailDegreesOfFreedom
    ) {
        ColumnFidelityTrackers.PairTracker pt = new ColumnFidelityTrackers.PairTracker(
                table, ruleName, columnA, columnB, targetR, tailDegreesOfFreedom,
                trackerRng("PAIR", table, ruleName + "|" + columnA + "|" + columnB));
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
        CountCurveHandle h = new CountCurveHandle(
                table, ruleName, targetLabel, target, trackerRng("CNT", table, ruleName));
        ruleSuppliers.add(h);
        return h;
    }

    public DayLagHandle registerDayLag(
            String table, String ruleName, int minDays, int maxDays, String distribution, Double median, Double p90
    ) {
        DayLagHandle h = new DayLagHandle(
                table, ruleName, minDays, maxDays, distribution, median, p90, trackerRng("LAG", table, ruleName));
        ruleSuppliers.add(h);
        return h;
    }

    public void registerCategorical(String table, String column, Map<String, Double> expectedWeights) {
        if (expectedWeights == null || expectedWeights.isEmpty()) return;
        ColumnFidelityTrackers.CategoricalTracker ct = new ColumnFidelityTrackers.CategoricalTracker(table, column, expectedWeights);
        catTrackers.add(ct);
        catTrackersByTable.computeIfAbsent(table.toLowerCase(Locale.ROOT), _ -> new ArrayList<>()).add(ct);
    }

    public void registerSeasonal(String table, String column, String distribution, long startEpoch, long endEpoch, double[] expectedBucketProbs) {
        if (expectedBucketProbs == null || expectedBucketProbs.length < 2 || endEpoch <= startEpoch) return;
        ColumnFidelityTrackers.SeasonalTracker st =
                new ColumnFidelityTrackers.SeasonalTracker(table, column, distribution, startEpoch, endEpoch, expectedBucketProbs);
        seasonalTrackers.add(st);
        seasonalTrackersByTable.computeIfAbsent(table.toLowerCase(Locale.ROOT), _ -> new ArrayList<>()).add(st);
    }

    public void registerMultivariate(String table, List<String> columns, double[][] referenceRows) {
        if (table == null || columns == null || columns.size() < 2 || referenceRows == null || referenceRows.length == 0) {
            return;
        }
        String key = table.toLowerCase(Locale.ROOT);
        if (multivariateTrackersByTable.containsKey(key)) {
            return;
        }
        long metricSeed = baseSeed ^ mixString(baseSeed, key);
        MultivariateFidelityTracker mv = new MultivariateFidelityTracker(
                table, columns, referenceRows, trackerRng("MV", table, String.join("|", columns)), metricSeed);
        multivariateTrackers.add(mv);
        multivariateTrackersByTable.put(key, mv);
    }

    public boolean tracksMultivariate(String table) {
        return table != null && multivariateTrackersByTable.containsKey(table.toLowerCase(Locale.ROOT));
    }

    public List<String> multivariateColumns(String table) {
        if (table == null) return List.of();
        MultivariateFidelityTracker mv = multivariateTrackersByTable.get(table.toLowerCase(Locale.ROOT));
        return mv != null ? mv.columns : List.of();
    }

    public void recordMultivariateRow(String table, double[] alignedNumericValues) {
        if (table == null) return;
        MultivariateFidelityTracker mv = multivariateTrackersByTable.get(table.toLowerCase(Locale.ROOT));
        if (mv != null) {
            mv.addRow(alignedNumericValues);
        }
    }

    public void recordColumnValue(String table, String columnLower, Object rawValue) {
        List<ColumnFidelityTrackers.ColumnTracker> list = columnTrackersByTable.get(table.toLowerCase(Locale.ROOT));
        if (list == null) return;
        double numeric = toNumeric(rawValue);
        if (!Double.isFinite(numeric)) return;
        for (ColumnFidelityTrackers.ColumnTracker ct : list) {
            if (ct.columnLower.equals(columnLower)) {
                ct.add(numeric);
            }
        }
    }

    public void recordTableRow(String table, Map<String, Double> resolvedNumericValues) {
        String key = table.toLowerCase(Locale.ROOT);
        List<ColumnFidelityTrackers.ColumnTracker> cols = columnTrackersByTable.get(key);
        if (cols != null) {
            for (ColumnFidelityTrackers.ColumnTracker ct : cols) {
                Double v = resolvedNumericValues.get(ct.columnLower);
                if (v != null && Double.isFinite(v)) ct.add(v);
            }
        }
        List<ColumnFidelityTrackers.PairTracker> pairs = pairTrackersByTable.get(key);
        if (pairs != null) {
            for (ColumnFidelityTrackers.PairTracker pt : pairs) {
                Double a = resolvedNumericValues.get(pt.colALower);
                Double b = resolvedNumericValues.get(pt.colBLower);
                if (a != null && b != null && Double.isFinite(a) && Double.isFinite(b)) {
                    pt.add(a, b);
                }
            }
        }
        MultivariateFidelityTracker mv = multivariateTrackersByTable.get(key);
        if (mv != null) {
            mv.addFromMap(resolvedNumericValues);
        }
    }

    public void recordCategoricalAndSeasonal(String table, Map<String, Object> rowValues) {
        String key = table.toLowerCase(Locale.ROOT);
        List<ColumnFidelityTrackers.CategoricalTracker> cats = catTrackersByTable.get(key);
        if (cats != null) {
            for (ColumnFidelityTrackers.CategoricalTracker ct : cats) {
                for (Map.Entry<String, Object> e : rowValues.entrySet()) {
                    if (e.getKey().equalsIgnoreCase(ct.column) && e.getValue() != null) {
                        ct.add(e.getValue().toString());
                        break;
                    }
                }
            }
        }
        List<ColumnFidelityTrackers.SeasonalTracker> seas = seasonalTrackersByTable.get(key);
        if (seas != null) {
            for (ColumnFidelityTrackers.SeasonalTracker st : seas) {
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
                || catTrackersByTable.containsKey(key) || seasonalTrackersByTable.containsKey(key)
                || multivariateTrackersByTable.containsKey(key);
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
        return FidelitySummaryHelper.buildSummary(
                columnTrackers, pairTrackers, catTrackers, seasonalTrackers,
                ruleSuppliers, staticRules, multivariateTrackers, retryTrackers);
    }

    /** Computes Spearman rank correlation and converts to latent Gaussian-copula correlation r. */
    public static double estimateGaussianCorrelation(double[] xs, double[] ys, int n) {
        return ColumnFidelityTrackers.estimateGaussianCorrelation(xs, ys, n);
    }

    static double[] averageRanks(double[] values, int n) {
        return ColumnFidelityTrackers.averageRanks(values, n);
    }

    static double round1(double v) { return Math.round(v * 10.0) / 10.0; }
    static double round3(double v) { return Math.round(v * 1000.0) / 1000.0; }

    static final class RetryTracker {
        long totalRows;
        long retriedRows;
        long totalAttempts;
    }

    interface RuleFidelitySupplier {
        RuleFidelity evaluate();
    }

    /** Streaming O(1) verifier for a "Blank Together" (correlated nullability) group. */
    public static final class NullGroupHandle implements RuleFidelitySupplier {
        private final RuleFidelityTrackers.NullGroupTracker delegate;

        NullGroupHandle(String table, String ruleName, String targetLabel, double targetNullRate) {
            this.delegate = new RuleFidelityTrackers.NullGroupTracker(table, ruleName, targetLabel, targetNullRate);
        }

        public void record(boolean conditionMatched, int nullCount, int totalCols, boolean checkInverse) {
            delegate.record(conditionMatched, nullCount, totalCols, checkInverse);
        }

        @Override
        public RuleFidelity evaluate() {
            return delegate.evaluate();
        }
    }

    /** Streaming bounded-memory panel lag-1 autocorrelation &amp; step-drift verifier for AR(1) / Random Walk. */
    public static final class TimeSeriesHandle implements RuleFidelitySupplier {
        private final RuleFidelityTrackers.TimeSeriesTracker delegate;
        TimeSeriesHandle(String table, String ruleName, double targetPhi, double driftPerStep, double driftPctPerStep) {
            this.delegate = new RuleFidelityTrackers.TimeSeriesTracker(table, ruleName, targetPhi, driftPerStep, driftPctPerStep);
        }
        public void recordCommitted(String partitionKey, double value, double anchor) { delegate.recordCommitted(partitionKey, value, anchor); }
        @Override public RuleFidelity evaluate() { return delegate.evaluate(); }
    }

    /** Streaming sample-weighted conditional TVD verifier for a Conditional Probability Table (CPT). */
    public static final class CategoricalDepHandle implements RuleFidelitySupplier {
        private final RuleFidelityTrackers.CategoricalDepTracker delegate;
        CategoricalDepHandle(String table, String ruleName, String label, Map<String, Map<String, Double>> expectedByKey) {
            this.delegate = new RuleFidelityTrackers.CategoricalDepTracker(table, ruleName, label, expectedByKey);
        }
        public void record(String matchedKey, String observedValue) { delegate.record(matchedKey, observedValue); }
        @Override public RuleFidelity evaluate() { return delegate.evaluate(); }
    }

    /** Streaming verifier for Poisson / Negative Binomial parent-child count curves. */
    public static final class CountCurveHandle implements RuleFidelitySupplier {
        private final RuleFidelityTrackers.CountCurveTracker delegate;
        CountCurveHandle(String table, String ruleName, String targetLabel, UnivariateDistribution target, SplittableRandom rng) {
            this.delegate = new RuleFidelityTrackers.CountCurveTracker(table, ruleName, targetLabel, target, rng);
        }
        public void record(int count) { delegate.record(count); }
        @Override public RuleFidelity evaluate() { return delegate.evaluate(); }
    }

    /** Streaming verifier for curved RELATIVE_DATE, lifecycle step, and state-machine day lags. */
    public static final class DayLagHandle implements RuleFidelitySupplier {
        private final RuleFidelityTrackers.DayLagTracker delegate;
        DayLagHandle(String table, String ruleName, int minDays, int maxDays, String distribution, Double median, Double p90, SplittableRandom rng) {
            this.delegate = new RuleFidelityTrackers.DayLagTracker(table, ruleName, minDays, maxDays, distribution, median, p90, rng);
        }
        public void record(int lagDays) { delegate.record(lagDays); }
        @Override public RuleFidelity evaluate() { return delegate.evaluate(); }
    }
}
