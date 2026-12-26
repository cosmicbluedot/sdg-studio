package dev.sdg.core.stats;

import java.util.*;

/**
 * Streaming per-column, correlation-pair, categorical, and seasonal fidelity trackers
 * used internally by {@link StatisticalFidelityMonitor}.
 */
final class ColumnFidelityTrackers {

    private ColumnFidelityTrackers() {}

    static final class ColumnTracker {
        final String table;
        final String column;
        final String columnLower;
        final UnivariateDistribution target;
        final SplittableRandom rng;
        final double[] reservoir = new double[StatisticalFidelityMonitor.RESERVOIR_CAP];
        long seen;
        int filled;

        ColumnTracker(String table, String column, UnivariateDistribution target, SplittableRandom rng) {
            this.table = table;
            this.column = column;
            this.columnLower = column.toLowerCase(Locale.ROOT);
            this.target = target;
            this.rng = rng;
        }

        void add(double v) {
            seen++;
            if (filled < StatisticalFidelityMonitor.RESERVOIR_CAP) {
                reservoir[filled++] = v;
            } else {
                long slot = rng.nextLong(seen);
                if (slot < StatisticalFidelityMonitor.RESERVOIR_CAP) reservoir[(int) slot] = v;
            }
        }

        StatisticalFidelityMonitor.ColumnFidelity evaluate() {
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
            Double binMin = null;
            Double binMax = null;
            List<Double> targetBins = null;
            List<Double> observedBins = null;
            double lo = target.min();
            double hi = target.max();
            if (Double.isFinite(lo) && Double.isFinite(hi) && hi > lo) {
                List<UnivariateDistribution.CurvePoint> pts = target.previewDensity(32);
                int nBins = pts.size();
                if (nBins > 0) {
                    long[] counts = new long[nBins];
                    for (int i = 0; i < filled; i++) {
                        int bin = Math.clamp((int) (((sorted[i] - lo) / (hi - lo)) * nBins), 0, nBins - 1);
                        counts[bin]++;
                    }
                    long maxCount = 0;
                    for (long c : counts) if (c > maxCount) maxCount = c;
                    List<Double> tBins = new ArrayList<>(nBins);
                    List<Double> oBins = new ArrayList<>(nBins);
                    for (int i = 0; i < nBins; i++) {
                        tBins.add(pts.get(i).density());
                        oBins.add(maxCount > 0 ? Math.round((counts[i] * 10_000.0) / maxCount) / 10_000.0 : 0.0);
                    }
                    binMin = StatisticalFidelityMonitor.round3(lo);
                    binMax = StatisticalFidelityMonitor.round3(hi);
                    targetBins = tBins;
                    observedBins = oBins;
                }
            }
            return new StatisticalFidelityMonitor.ColumnFidelity(
                    table, column, target.name(), seen,
                    StatisticalFidelityMonitor.round3(sum.median()), StatisticalFidelityMonitor.round3(obsMed),
                    StatisticalFidelityMonitor.round3(sum.p10()), StatisticalFidelityMonitor.round3(obsP10),
                    StatisticalFidelityMonitor.round3(sum.p90()), StatisticalFidelityMonitor.round3(obsP90),
                    StatisticalFidelityMonitor.round3(maxD), StatisticalFidelityMonitor.round1(score), status,
                    binMin, binMax, targetBins, observedBins
            );
        }
    }

    static final class PairTracker {
        final String table;
        final String ruleName;
        final String columnA;
        final String columnB;
        final String colALower;
        final String colBLower;
        final double targetR;
        final Double tailDegreesOfFreedom;
        final SplittableRandom rng;
        final double[] xs = new double[StatisticalFidelityMonitor.RESERVOIR_CAP];
        final double[] ys = new double[StatisticalFidelityMonitor.RESERVOIR_CAP];
        long seen;
        int filled;

        PairTracker(String table, String ruleName, String columnA, String columnB, double targetR, Double tailDegreesOfFreedom, SplittableRandom rng) {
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
            this.rng = rng;
        }

        void add(double a, double b) {
            seen++;
            if (filled < StatisticalFidelityMonitor.RESERVOIR_CAP) {
                xs[filled] = a;
                ys[filled] = b;
                filled++;
            } else {
                long slot = rng.nextLong(seen);
                if (slot < StatisticalFidelityMonitor.RESERVOIR_CAP) {
                    xs[(int) slot] = a;
                    ys[(int) slot] = b;
                }
            }
        }

        StatisticalFidelityMonitor.CorrelationFidelity evaluate() {
            if (filled == 0) return null;
            double obsR = StatisticalFidelityMonitor.estimateGaussianCorrelation(xs, ys, filled);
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
                double[] rx = StatisticalFidelityMonitor.averageRanks(xs, filled);
                double[] ry = StatisticalFidelityMonitor.averageRanks(ys, filled);
                double hiCut = 0.90 * filled;
                double loCut = 0.10 * filled;
                int hits = 0;
                for (int i = 0; i < filled; i++) {
                    if (targetR >= 0.0 ? (rx[i] > hiCut && ry[i] > hiCut) : (rx[i] > hiCut && ry[i] <= loCut)) {
                        hits++;
                    }
                }
                jointTailPct = StatisticalFidelityMonitor.round1((hits * 100.0) / filled);
            }
            return new StatisticalFidelityMonitor.CorrelationFidelity(
                    table, ruleName, columnA, columnB, seen,
                    StatisticalFidelityMonitor.round3(targetR), StatisticalFidelityMonitor.round3(obsR),
                    StatisticalFidelityMonitor.round1(score), status,
                    tailDegreesOfFreedom, jointTailPct
            );
        }
    }

    static final class CategoricalTracker {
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

        StatisticalFidelityMonitor.CategoricalFidelity evaluate() {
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
            List<StatisticalFidelityMonitor.CategoryShare> shares = buildCategoryShares(allKeys);
            return new StatisticalFidelityMonitor.CategoricalFidelity(
                    table, column, total, StatisticalFidelityMonitor.round3(tvd),
                    StatisticalFidelityMonitor.round1(score), status, topExp, topObs, shares);
        }

        private List<StatisticalFidelityMonitor.CategoryShare> buildCategoryShares(Set<String> allKeys) {
            List<String> named = new ArrayList<>(allKeys.size());
            for (String k : allKeys) {
                if (!"__OTHER__".equals(k)) named.add(k);
            }
            named.sort((a, b) -> {
                double pa = Math.max(expectedProbs.getOrDefault(a, 0.0), observedCounts.getOrDefault(a, 0L) / (double) total);
                double pb = Math.max(expectedProbs.getOrDefault(b, 0.0), observedCounts.getOrDefault(b, 0L) / (double) total);
                int cmp = Double.compare(pb, pa);
                return cmp != 0 ? cmp : a.compareTo(b);
            });
            List<StatisticalFidelityMonitor.CategoryShare> shares = new ArrayList<>(Math.min(13, named.size() + 1));
            int limit = Math.min(12, named.size());
            for (int i = 0; i < limit; i++) {
                String k = named.get(i);
                double expPct = StatisticalFidelityMonitor.round1(expectedProbs.getOrDefault(k, 0.0) * 100.0);
                double obsPct = StatisticalFidelityMonitor.round1((observedCounts.getOrDefault(k, 0L) * 100.0) / total);
                shares.add(new StatisticalFidelityMonitor.CategoryShare(k, expPct, obsPct));
            }
            double otherExp = expectedProbs.getOrDefault("__OTHER__", 0.0);
            double otherObs = observedCounts.getOrDefault("__OTHER__", 0L) / (double) total;
            for (int i = limit; i < named.size(); i++) {
                String k = named.get(i);
                otherExp += expectedProbs.getOrDefault(k, 0.0);
                otherObs += observedCounts.getOrDefault(k, 0L) / (double) total;
            }
            if (otherExp > 0.0 || otherObs > 0.0) {
                shares.add(new StatisticalFidelityMonitor.CategoryShare(
                        "__OTHER__",
                        StatisticalFidelityMonitor.round1(otherExp * 100.0),
                        StatisticalFidelityMonitor.round1(otherObs * 100.0)));
            }
            return shares;
        }
    }

    static final class SeasonalTracker {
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

        StatisticalFidelityMonitor.SeasonalFidelity evaluate() {
            if (total == 0) return null;
            double l1 = 0.0;
            for (int i = 0; i < expected.length; i++) {
                l1 += Math.abs(expected[i] - (observed[i] / (double) total));
            }
            double tvd = Math.clamp(0.5 * l1, 0.0, 1.0);
            double score = Math.clamp((1.0 - tvd) * 100.0, 0.0, 100.0);
            String status = total < 40 ? "LOW_SAMPLE"
                    : (tvd <= Math.max(0.18, 2.6 / Math.sqrt(total)) ? "PASS" : "DRIFT");
            return new StatisticalFidelityMonitor.SeasonalFidelity(
                    table, column, distribution, total, StatisticalFidelityMonitor.round3(tvd),
                    StatisticalFidelityMonitor.round1(score), status);
        }
    }

    static double estimateGaussianCorrelation(double[] xs, double[] ys, int n) {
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
        return NormalMath.spearmanToGaussianR(cov / Math.sqrt(vx * vy));
    }

    static double[] averageRanks(double[] values, int n) {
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
}
