package dev.sdg.core.profiler;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.profiler.StatisticalProfile.CategoricalDepEstimate;
import dev.sdg.core.profiler.StatisticalProfile.ColumnStatProfile;
import dev.sdg.core.profiler.StatisticalProfile.CorrelationEstimate;
import dev.sdg.core.profiler.StatisticalProfile.NullGroupEstimate;
import dev.sdg.core.profiler.StatisticalProfile.PrivacySettings;
import dev.sdg.core.profiler.StatisticalProfile.TimeSeriesEstimate;
import dev.sdg.core.stats.DiscreteGaussianSampler.EntropySource;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import dev.sdg.core.stats.ZcdpBudgetLedger;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Estimates table-level multivariate and temporal dependencies from aligned column reservoirs:
 * latent Gaussian rank correlations, co-nullability clusters, conditional categorical probability
 * tables (via Cramér's V), and partitioned lag-1 AR(1) autocorrelation parameters.
 */
final class MultivariateDependencyEstimator {

    private static final int MAX_CORR_COLUMNS = 16;
    private static final int MAX_CAT_DEP_COLUMNS = 12;

    private final ColumnAccumulator[] states;
    private final Set<Integer> keyColIndices;
    private final int reservoirSize;
    private final int partitionColIdx;
    private final long[] reservoirPartHash;
    private final double[] reservoirOrderKey;
    private final PrivacySettings privacy;
    private final ZcdpBudgetLedger ledger;
    private final double mvRhoBudget;
    private final EntropySource entropy;

    MultivariateDependencyEstimator(
            ColumnAccumulator[] states,
            Set<Integer> keyColIndices,
            int reservoirSize,
            int partitionColIdx,
            long[] reservoirPartHash,
            double[] reservoirOrderKey,
            PrivacySettings privacy,
            ZcdpBudgetLedger ledger,
            double mvRhoBudget,
            EntropySource entropy
    ) {
        this.states = states;
        this.keyColIndices = keyColIndices;
        this.reservoirSize = reservoirSize;
        this.partitionColIdx = partitionColIdx;
        this.reservoirPartHash = reservoirPartHash;
        this.reservoirOrderKey = reservoirOrderKey;
        this.privacy = privacy;
        this.ledger = ledger;
        this.mvRhoBudget = mvRhoBudget;
        this.entropy = entropy;
    }

    List<CorrelationEstimate> estimateCorrelations() {
        if (reservoirSize < 30) return List.of();
        boolean dp = privacy.differentialPrivacyEnabled();

        List<Integer> candidates = new ArrayList<>();
        for (int i = 0; i < states.length && candidates.size() < MAX_CORR_COLUMNS; i++) {
            ColumnAccumulator st = states[i];
            if (keyColIndices.contains(i)) continue;
            if (st.numericReservoir() == null || st.nonNull() < 30) continue;
            if (st.isNumeric() && st.rawMax() <= st.rawMin()) continue;
            if (st.isTemporal() && (st.minDate() == null || st.minDate().equals(st.maxDate()))) continue;
            candidates.add(i);
        }
        if (candidates.size() < 2) return List.of();

        int totalPairs = (candidates.size() * (candidates.size() - 1)) / 2;
        double pairRho = dp ? (mvRhoBudget * 0.35) / Math.max(1, totalPairs) : 0.0;

        double[] xs = new double[reservoirSize];
        double[] ys = new double[reservoirSize];
        List<CorrelationEstimate> out = new ArrayList<>();
        for (int a = 0; a < candidates.size(); a++) {
            int ia = candidates.get(a);
            double[] ra = states[ia].numericReservoir();
            for (int b = a + 1; b < candidates.size(); b++) {
                int ib = candidates.get(b);
                double[] rb = states[ib].numericReservoir();
                int n = 0;
                for (int r = 0; r < reservoirSize; r++) {
                    if (Double.isFinite(ra[r]) && Double.isFinite(rb[r])) {
                        xs[n] = ra[r];
                        ys[n] = rb[r];
                        n++;
                    }
                }
                if (n < 30) continue;
                double estR = StatisticalFidelityMonitor.estimateGaussianCorrelation(xs, ys, n);
                if (!Double.isFinite(estR)) continue;
                String label = "corr:" + states[ia].col().name() + ":" + states[ib].col().name();
                double corrRho = dp ? pairRho * 0.70 : 0.0;
                double tailRho = dp ? pairRho * 0.30 : 0.0;
                if (dp) {
                    estR = PrivacyReleaseSupport.noisedCorrelation(estR, n, ledger, corrRho, label, entropy);
                }
                if (Math.abs(estR) >= 0.25) {
                    Double tailDf = TailDependenceEstimator.estimateTailDegreesOfFreedom(
                            xs, ys, n, estR, dp, ledger, tailRho, label, entropy);
                    out.add(new CorrelationEstimate(
                            states[ia].col().name(), states[ib].col().name(), estR, n, false, tailDf));
                }
            }
        }
        out.sort(Comparator.comparingDouble((CorrelationEstimate c) -> Math.abs(c.r())).reversed());
        return out;
    }

    List<NullGroupEstimate> estimateNullGroups() {
        int k = privacy.kAnonymityThreshold();
        if (reservoirSize < Math.max(20, k)) return List.of();

        List<Integer> nullable = new ArrayList<>();
        for (int i = 0; i < states.length; i++) {
            ColumnAccumulator st = states[i];
            if (!st.col().nullable() || keyColIndices.contains(i)) continue;
            int nulls = st.nullBits().cardinality();
            double rate = (double) nulls / reservoirSize;
            if (nulls >= Math.max(5, k) && rate >= 0.02 && rate <= 0.98) {
                nullable.add(i);
            }
        }
        int m = nullable.size();
        if (m < 2) return List.of();

        int[] parent = new int[m];
        for (int i = 0; i < m; i++) parent[i] = i;
        double[][] jaccard = new double[m][m];
        int minSupport = Math.max(5, k);

        for (int a = 0; a < m; a++) {
            BitSet ba = states[nullable.get(a)].nullBits();
            int ca = ba.cardinality();
            for (int b = a + 1; b < m; b++) {
                BitSet bb = states[nullable.get(b)].nullBits();
                BitSet copy = (BitSet) ba.clone();
                copy.and(bb);
                int both = copy.cardinality();
                int union = ca + bb.cardinality() - both;
                if (both >= minSupport && union > 0) {
                    double j = (double) both / union;
                    jaccard[a][b] = jaccard[b][a] = j;
                    if (j >= 0.85) {
                        union(parent, a, b);
                    }
                }
            }
        }

        Map<Integer, List<Integer>> groups = new LinkedHashMap<>();
        for (int i = 0; i < m; i++) {
            groups.computeIfAbsent(find(parent, i), x -> new ArrayList<>()).add(i);
        }

        boolean dp = privacy.differentialPrivacyEnabled();
        double groupRho = dp ? (mvRhoBudget * 0.10) / Math.max(1, groups.size()) : 0.0;
        List<NullGroupEstimate> out = new ArrayList<>();
        for (List<Integer> members : groups.values()) {
            if (members.size() < 2) continue;
            List<String> names = new ArrayList<>(members.size());
            BitSet allNull = null;
            for (int idx : members) {
                ColumnAccumulator st = states[nullable.get(idx)];
                names.add(st.col().name());
                if (allNull == null) allNull = (BitSet) st.nullBits().clone();
                else allNull.and(st.nullBits());
            }
            double minJ = 1.0;
            for (int a = 0; a < members.size(); a++) {
                for (int b = a + 1; b < members.size(); b++) {
                    double j = jaccard[members.get(a)][members.get(b)];
                    if (j > 0.0) minJ = Math.min(minJ, j);
                }
            }
            int support = allNull != null ? allNull.cardinality() : 0;
            if (support >= minSupport) {
                long releasedSupport = dp
                        ? PrivacyReleaseSupport.noisedCount(support, ledger, groupRho, "nullGroup:" + names.getFirst(), entropy)
                        : support;
                double coNullRate = Math.clamp((double) releasedSupport / reservoirSize, 0.0, 1.0);
                out.add(new NullGroupEstimate(names, coNullRate, minJ, releasedSupport));
            }
        }
        return out;
    }

    List<CategoricalDepEstimate> estimateCategoricalDeps(
            Set<Integer> suppressedPiiIndices,
            List<ColumnStatProfile> colProfiles
    ) {
        boolean dp = privacy.differentialPrivacyEnabled();
        int k = privacy.kAnonymityThreshold();
        int maxEnum = privacy.maxEnumCardinality();

        if (reservoirSize < Math.max(40, k * 4)) return List.of();
        int capEnum = Math.min(12, maxEnum);
        List<Integer> cats = new ArrayList<>();
        for (int i = 0; i < states.length && cats.size() < MAX_CAT_DEP_COLUMNS; i++) {
            if (keyColIndices.contains(i) || suppressedPiiIndices.contains(i)) continue;
            ColumnAccumulator st = states[i];
            if (st.catReservoir() == null) continue;
            ColumnStatProfile cp = colProfiles.get(i);
            if (cp.histogramSuppressed() || cp.categoryCounts() == null) continue;
            int card = cp.categoryCounts().size();
            if (card >= 2 && card <= capEnum) {
                cats.add(i);
            }
        }
        if (cats.size() < 2) return List.of();

        int totalPairs = (cats.size() * (cats.size() - 1)) / 2;
        double pairRho = dp ? (mvRhoBudget * 0.30) / Math.max(1, totalPairs) : 0.0;

        List<CategoricalDepEstimate> out = new ArrayList<>();
        for (int a = 0; a < cats.size(); a++) {
            int ia = cats.get(a);
            for (int b = a + 1; b < cats.size(); b++) {
                int ib = cats.get(b);
                CategoricalDepEstimate est = testCategoricalPair(ia, ib, colProfiles, dp, pairRho, k);
                if (est != null) out.add(est);
            }
        }
        out.sort(Comparator.comparingDouble(CategoricalDepEstimate::cramersV).reversed());
        return out;
    }

    private CategoricalDepEstimate testCategoricalPair(
            int ia, int ib, List<ColumnStatProfile> colProfiles, boolean dp, double pairRho, int k
    ) {
        String[] ra = states[ia].catReservoir();
        String[] rb = states[ib].catReservoir();
        Set<String> allowedA = colProfiles.get(ia).categoryCounts().keySet();
        Set<String> allowedB = colProfiles.get(ib).categoryCounts().keySet();

        Map<String, Map<String, Long>> tableAB = new LinkedHashMap<>();
        Map<String, Long> rowSums = new LinkedHashMap<>();
        Map<String, Long> colSums = new LinkedHashMap<>();
        long n = 0L;
        for (int r = 0; r < reservoirSize; r++) {
            String va = ra[r];
            String vb = rb[r];
            if (va == null || vb == null) continue;
            if (!allowedA.contains(va) || !allowedB.contains(vb)) continue;
            tableAB.computeIfAbsent(va, x -> new LinkedHashMap<>()).merge(vb, 1L, Long::sum);
            rowSums.merge(va, 1L, Long::sum);
            colSums.merge(vb, 1L, Long::sum);
            n++;
        }
        if (n < Math.max(40, k * 4) || rowSums.size() < 2 || colSums.size() < 2) return null;

        double chi2 = 0.0;
        for (Map.Entry<String, Long> re : rowSums.entrySet()) {
            Map<String, Long> row = tableAB.get(re.getKey());
            for (Map.Entry<String, Long> ce : colSums.entrySet()) {
                long obs = row.getOrDefault(ce.getKey(), 0L);
                double exp = (double) re.getValue() * ce.getValue() / n;
                if (exp > 0.0) {
                    double diff = obs - exp;
                    chi2 += (diff * diff) / exp;
                }
            }
        }
        int minDim = Math.min(rowSums.size() - 1, colSums.size() - 1);
        double v = Math.sqrt(chi2 / (n * minDim));
        if (!Double.isFinite(v) || v < 0.30) return null;

        // Direct from lower-cardinality column to higher-cardinality column (tie-break by name)
        int givenIdx = ia;
        int targetIdx = ib;
        if (colSums.size() < rowSums.size()
                || (colSums.size() == rowSums.size()
                && states[ib].col().name().compareToIgnoreCase(states[ia].col().name()) < 0)) {
            givenIdx = ib;
            targetIdx = ia;
        }

        Map<String, Map<String, Long>> rawDirected = new LinkedHashMap<>();
        String[] rg = states[givenIdx].catReservoir();
        String[] rt = states[targetIdx].catReservoir();
        Set<String> allowedG = colProfiles.get(givenIdx).categoryCounts().keySet();
        Set<String> allowedT = colProfiles.get(targetIdx).categoryCounts().keySet();
        for (int r = 0; r < reservoirSize; r++) {
            String vg = rg[r];
            String vt = rt[r];
            if (vg == null || vt == null || !allowedG.contains(vg) || !allowedT.contains(vt)) continue;
            rawDirected.computeIfAbsent(vg, x -> new LinkedHashMap<>()).merge(vt, 1L, Long::sum);
        }

        String pairLabel = "catDep:" + states[givenIdx].col().name() + "->" + states[targetIdx].col().name();
        Map<String, Map<String, Long>> released = PrivacyReleaseSupport.privatizeConditionalCounts(
                rawDirected, dp, ledger, pairRho * 0.85, pairLabel + ".table", k, entropy);
        if (released.size() < 2) return null;

        return new CategoricalDepEstimate(
                List.of(states[givenIdx].col().name()),
                states[targetIdx].col().name(),
                released,
                v,
                dp ? PrivacyReleaseSupport.noisedCount(n, ledger, pairRho * 0.15, pairLabel + ".support", entropy) : n
        );
    }

    List<TimeSeriesEstimate> estimateTimeSeries(List<ColumnStatProfile> colProfiles) {
        if (reservoirPartHash == null || reservoirOrderKey == null || reservoirSize < 40) return List.of();
        boolean dp = privacy.differentialPrivacyEnabled();

        Map<Long, List<Integer>> byPart = new LinkedHashMap<>();
        for (int r = 0; r < reservoirSize; r++) {
            if (reservoirPartHash[r] == Long.MIN_VALUE || !Double.isFinite(reservoirOrderKey[r])) continue;
            byPart.computeIfAbsent(reservoirPartHash[r], x -> new ArrayList<>()).add(r);
        }
        if (byPart.isEmpty()) return List.of();
        for (List<Integer> idxs : byPart.values()) {
            if (idxs.size() >= 2) {
                idxs.sort(Comparator.comparingDouble(r -> reservoirOrderKey[r]));
            }
        }

        int numCandidates = 0;
        for (int i = 0; i < states.length; i++) {
            ColumnAccumulator st = states[i];
            if (st.isNumeric() && !keyColIndices.contains(i) && st.numericReservoir() != null) {
                numCandidates++;
            }
        }
        double colTsRho = dp ? (mvRhoBudget * 0.25) / Math.max(1, numCandidates) : 0.0;

        String partColName = states[partitionColIdx].col().name();
        List<TimeSeriesEstimate> out = new ArrayList<>();
        for (int i = 0; i < states.length; i++) {
            ColumnAccumulator st = states[i];
            if (!st.isNumeric() || keyColIndices.contains(i) || st.numericReservoir() == null) continue;
            double[] vals = st.numericReservoir();
            double sumX = 0, sumY = 0, sumXX = 0, sumYY = 0, sumXY = 0, sumDelta = 0;
            int pairs = 0;
            for (List<Integer> idxs : byPart.values()) {
                if (idxs.size() < 3) continue;
                for (int t = 1; t < idxs.size(); t++) {
                    double prev = vals[idxs.get(t - 1)];
                    double cur = vals[idxs.get(t)];
                    if (!Double.isFinite(prev) || !Double.isFinite(cur)) continue;
                    sumX += prev; sumY += cur;
                    sumXX += prev * prev; sumYY += cur * cur; sumXY += prev * cur;
                    sumDelta += (cur - prev);
                    pairs++;
                }
            }
            if (pairs < 25) continue;
            double mx = sumX / pairs;
            double my = sumY / pairs;
            double vx = sumXX / pairs - mx * mx;
            double vy = sumYY / pairs - my * my;
            if (vx <= 1e-9 || vy <= 1e-9) continue;
            double phi = (sumXY / pairs - mx * my) / Math.sqrt(vx * vy);
            if (!Double.isFinite(phi)) continue;
            String tsLabel = "ts:" + st.col().name();
            if (dp) {
                phi = PrivacyReleaseSupport.noisedCorrelation(phi, pairs, ledger, colTsRho * 0.85, tsLabel + ".phi", entropy);
            }
            if (Math.abs(phi) < 0.45) continue;
            double meanDelta;
            double shock;
            if (dp) {
                ColumnStatProfile cp = (colProfiles != null && i < colProfiles.size()) ? colProfiles.get(i) : null;
                double q25 = cp != null ? interpolateQuantile(cp.quantiles(), 0.25) : Double.NaN;
                double q75 = cp != null ? interpolateQuantile(cp.quantiles(), 0.75) : Double.NaN;
                double sigmaY = (Double.isFinite(q25) && Double.isFinite(q75)) ? (q75 - q25) / 1.349 : Double.NaN;
                if (!Double.isFinite(sigmaY) || sigmaY <= 0.0) {
                    sigmaY = (cp != null && cp.stdDev() != null && Double.isFinite(cp.stdDev())) ? cp.stdDev() : 0.0;
                }
                meanDelta = 0.0;
                shock = Math.max(0.0, sigmaY) * Math.sqrt(Math.max(0.0, 1.0 - phi * phi));
            } else {
                meanDelta = sumDelta / pairs;
                double residVar = Math.max(0.0, vy * (1.0 - phi * phi));
                shock = Math.sqrt(residVar);
            }
            out.add(new TimeSeriesEstimate(
                    st.col().name(), partColName, phi,
                    PrivacyReleaseSupport.round4(meanDelta),
                    PrivacyReleaseSupport.round4(shock),
                    dp ? PrivacyReleaseSupport.noisedCount(pairs, ledger, colTsRho * 0.15, tsLabel + ".pairs", entropy) : pairs
            ));
        }
        return out;
    }

    private static double interpolateQuantile(List<ColumnRuleConfig.QuantilePoint> quantiles, double targetP) {
        if (quantiles == null || quantiles.isEmpty()) {
            return Double.NaN;
        }
        ColumnRuleConfig.QuantilePoint prev = null;
        for (ColumnRuleConfig.QuantilePoint cur : quantiles) {
            if (cur == null || !Double.isFinite(cur.getP()) || !Double.isFinite(cur.getValue())) {
                continue;
            }
            if (cur.getP() >= targetP) {
                if (prev == null || cur.getP() <= prev.getP()) {
                    return cur.getValue();
                }
                double frac = (targetP - prev.getP()) / (cur.getP() - prev.getP());
                return prev.getValue() + frac * (cur.getValue() - prev.getValue());
            }
            prev = cur;
        }
        return prev != null ? prev.getValue() : Double.NaN;
    }

    private static int find(int[] p, int x) {
        while (p[x] != x) { p[x] = p[p[x]]; x = p[x]; }
        return x;
    }

    private static void union(int[] p, int a, int b) {
        int ra = find(p, a), rb = find(p, b);
        if (ra != rb) p[rb] = ra;
    }
}
