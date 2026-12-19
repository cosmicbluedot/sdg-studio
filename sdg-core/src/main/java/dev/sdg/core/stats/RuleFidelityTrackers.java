package dev.sdg.core.stats;

import java.util.*;

/**
 * Streaming business-rule fidelity trackers backing the public handle types on
 * {@link StatisticalFidelityMonitor}.
 */
final class RuleFidelityTrackers {

    private RuleFidelityTrackers() {}

    static final class NullGroupTracker {
        private final String table;
        private final String ruleName;
        private final String targetLabel;
        private final double targetNullRate;
        private long eligible;
        private long allNull;
        private long partial;
        private long inverseViolations;

        NullGroupTracker(String table, String ruleName, String targetLabel, double targetNullRate) {
            this.table = table;
            this.ruleName = ruleName;
            this.targetLabel = targetLabel;
            this.targetNullRate = targetNullRate;
        }

        void record(boolean conditionMatched, int nullCount, int totalCols, boolean checkInverse) {
            if (totalCols < 2) return;
            if (conditionMatched) {
                eligible++;
                if (nullCount == totalCols) allNull++;
                else if (nullCount > 0) partial++;
            } else if (checkInverse && nullCount > 0) {
                inverseViolations++;
            }
        }

        StatisticalFidelityMonitor.RuleFidelity evaluate() {
            if (eligible == 0 && inverseViolations == 0) return null;
            if (partial > 0 || inverseViolations > 0) {
                String obs = String.format(Locale.ROOT, "%d partial, %d inverse violation(s)", partial, inverseViolations);
                return new StatisticalFidelityMonitor.RuleFidelity(table, "NULL_GROUP", ruleName, targetLabel, obs, eligible, 0.0, "DRIFT");
            }
            double obsRate = eligible == 0 ? 0.0 : (double) allNull / eligible;
            double diff = Math.abs(obsRate - targetNullRate);
            double score = StatisticalFidelityMonitor.round1(Math.clamp((1.0 - diff) * 100.0, 0.0, 100.0));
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
            return new StatisticalFidelityMonitor.RuleFidelity(table, "NULL_GROUP", ruleName, targetLabel, obs, eligible, score, status);
        }
    }

    static final class TimeSeriesTracker {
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

        TimeSeriesTracker(String table, String ruleName, double targetPhi, double driftPerStep, double driftPctPerStep) {
            this.table = table;
            this.ruleName = ruleName;
            this.targetPhi = Math.clamp(targetPhi, -0.99, 1.0);
            this.driftPerStep = driftPerStep;
            this.driftPctPerStep = driftPctPerStep;
        }

        void recordCommitted(String partitionKey, double value, double anchor) {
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

        StatisticalFidelityMonitor.RuleFidelity evaluate() {
            if (pairs == 0) return null;
            double obsPhi = (m2X > 1e-12 && m2Y > 1e-12)
                    ? Math.clamp(cXY / Math.sqrt(m2X * m2Y), -1.0, 1.0)
                    : (targetPhi >= 0.999 ? 1.0 : 0.0);
            double avgDelta = sumDelta / pairs;
            double diff = Math.abs(obsPhi - targetPhi);
            double score = StatisticalFidelityMonitor.round1(Math.clamp((1.0 - diff / 2.0) * 100.0, 0.0, 100.0));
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
            return new StatisticalFidelityMonitor.RuleFidelity(table, "TIME_SERIES", ruleName, target.toString(), obs, pairs, score, status);
        }
    }

    static final class CategoricalDepTracker {
        private static final int MAX_BUCKETS = 64;
        private static final int MAX_VALUES = 64;
        private final String table;
        private final String ruleName;
        private final String label;
        private final Map<String, Map<String, Double>> expectedByKey;
        private final Map<String, Map<String, Long>> observedByKey = new LinkedHashMap<>();
        private final Map<String, Long> totalsByKey = new HashMap<>();
        private long totalMatched;

        CategoricalDepTracker(
                String table, String ruleName, String label, Map<String, Map<String, Double>> expectedByKey
        ) {
            this.table = table;
            this.ruleName = ruleName;
            this.label = label;
            this.expectedByKey = expectedByKey;
        }

        void record(String matchedKey, String observedValue) {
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

        StatisticalFidelityMonitor.RuleFidelity evaluate() {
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
            double score = StatisticalFidelityMonitor.round1(Math.clamp((1.0 - tvd) * 100.0, 0.0, 100.0));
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
            return new StatisticalFidelityMonitor.RuleFidelity(table, "CAT_DEP", ruleName, target, obs, totalMatched, score, status);
        }
    }

    static final class CountCurveTracker {
        private final String table;
        private final String ruleName;
        private final String targetLabel;
        private final UnivariateDistribution target;
        private final SplittableRandom rng;
        private final double[] reservoir = new double[StatisticalFidelityMonitor.RESERVOIR_CAP];
        private long n;
        private int filled;
        private double mean;
        private double m2;

        CountCurveTracker(String table, String ruleName, String targetLabel, UnivariateDistribution target, SplittableRandom rng) {
            this.table = table;
            this.ruleName = ruleName;
            this.targetLabel = targetLabel;
            this.target = target;
            this.rng = rng;
        }

        void record(int count) {
            n++;
            double d = count - mean;
            mean += d / n;
            m2 += d * (count - mean);
            if (filled < StatisticalFidelityMonitor.RESERVOIR_CAP) {
                reservoir[filled++] = count;
            } else {
                long slot = rng.nextLong(n);
                if (slot < StatisticalFidelityMonitor.RESERVOIR_CAP) reservoir[(int) slot] = count;
            }
        }

        StatisticalFidelityMonitor.RuleFidelity evaluate() {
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
            double score = StatisticalFidelityMonitor.round1(Math.clamp((1.0 - maxD) * 100.0, 0.0, 100.0));
            String status = filled < 20 ? "LOW_SAMPLE"
                    : (maxD <= Math.max(0.14, 2.0 / Math.sqrt(filled)) ? "PASS" : "DRIFT");
            String obs = String.format(Locale.ROOT, "μ̂=%.2f, σ²/μ=%.2f (%d parents)", mean, vmr, n);
            return new StatisticalFidelityMonitor.RuleFidelity(table, "CARDINALITY", ruleName, targetLabel, obs, n, score, status);
        }
    }

    static final class DayLagTracker {
        private final String table;
        private final String ruleName;
        private final int minDays;
        private final int maxDays;
        private final String distribution;
        private final Double median;
        private final Double p90;
        private final SplittableRandom rng;
        private final double[] reservoir = new double[StatisticalFidelityMonitor.RESERVOIR_CAP];
        private long n;
        private int filled;

        DayLagTracker(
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

        void record(int lagDays) {
            n++;
            if (filled < StatisticalFidelityMonitor.RESERVOIR_CAP) {
                reservoir[filled++] = lagDays;
            } else {
                long slot = rng.nextLong(n);
                if (slot < StatisticalFidelityMonitor.RESERVOIR_CAP) reservoir[(int) slot] = lagDays;
            }
        }

        StatisticalFidelityMonitor.RuleFidelity evaluate() {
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
            double score = StatisticalFidelityMonitor.round1(Math.clamp((1.0 - maxD) * 100.0, 0.0, 100.0));
            String status = filled < 20 ? "LOW_SAMPLE"
                    : (maxD <= Math.max(0.14, 2.0 / Math.sqrt(filled)) ? "PASS" : "DRIFT");
            String target = String.format(Locale.ROOT, "%s med %.0fd, P90 %.0fd [%d..%d]",
                    distribution, tq[0], tq[1], minDays, maxDays);
            String obs = String.format(Locale.ROOT, "med %.0fd, P90 %.0fd", obsMed, obsP90);
            return new StatisticalFidelityMonitor.RuleFidelity(table, "DAY_LAG", ruleName, target, obs, n, score, status);
        }
    }
}
