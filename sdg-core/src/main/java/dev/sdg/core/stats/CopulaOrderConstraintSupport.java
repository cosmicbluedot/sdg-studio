package dev.sdg.core.stats;

import dev.sdg.core.config.LinkedColumnsConfig;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * Topological planning, quantization-aware bound propagation, and rounding support for
 * truncated {@link ConditionalGaussianCopula} {@code orderConstraints}.
 */
final class CopulaOrderConstraintSupport {

    record CompiledConstraint(int lowerTopoIdx, int upperTopoIdx, boolean strict) {}

    record TopoPlan(
            int[] topoToCaller,
            List<CompiledConstraint> edges,
            List<List<CompiledConstraint>> incoming
    ) {}

    private CopulaOrderConstraintSupport() {}

    static TopoPlan buildTopoPlan(
            List<String> childColumns,
            List<LinkedColumnsConfig.OrderConstraint> constraints
    ) {
        int k = childColumns.size();
        int[] identity = new int[k];
        List<List<CompiledConstraint>> emptyIn = new ArrayList<>(k);
        for (int i = 0; i < k; i++) {
            identity[i] = i;
            emptyIn.add(List.of());
        }
        if (constraints == null || constraints.isEmpty()) {
            return new TopoPlan(identity, List.of(), emptyIn);
        }
        Map<String, Integer> idxByLower = new HashMap<>(k * 2);
        for (int i = 0; i < k; i++) {
            idxByLower.put(childColumns.get(i).trim().toLowerCase(Locale.ROOT), i);
        }
        List<List<Integer>> adj = new ArrayList<>(k);
        int[] indeg = new int[k];
        for (int i = 0; i < k; i++) adj.add(new ArrayList<>());

        record RawEdge(int lo, int hi, boolean strict) {}
        List<RawEdge> rawEdges = new ArrayList<>();
        for (LinkedColumnsConfig.OrderConstraint oc : constraints) {
            if (oc == null || oc.getLowerColumn() == null || oc.getUpperColumn() == null) continue;
            Integer lo = idxByLower.get(oc.getLowerColumn().trim().toLowerCase(Locale.ROOT));
            Integer hi = idxByLower.get(oc.getUpperColumn().trim().toLowerCase(Locale.ROOT));
            if (lo == null || hi == null) continue;
            if (lo.equals(hi)) {
                throw new IllegalArgumentException("Self-referential orderConstraint on " + oc.getLowerColumn());
            }
            rawEdges.add(new RawEdge(lo, hi, oc.isStrict()));
            adj.get(lo).add(hi);
            indeg[hi]++;
        }
        if (rawEdges.isEmpty()) {
            return new TopoPlan(identity, List.of(), emptyIn);
        }

        PriorityQueue<Integer> q = new PriorityQueue<>();
        for (int i = 0; i < k; i++) {
            if (indeg[i] == 0) q.add(i);
        }
        int[] topoToCaller = new int[k];
        int[] callerToTopo = new int[k];
        int cursor = 0;
        while (!q.isEmpty()) {
            int u = q.poll();
            topoToCaller[cursor] = u;
            callerToTopo[u] = cursor++;
            for (int v : adj.get(u)) {
                if (--indeg[v] == 0) q.add(v);
            }
        }
        if (cursor < k) {
            throw new IllegalArgumentException("Cyclic orderConstraints detected in ConditionalGaussianCopula");
        }

        List<CompiledConstraint> compiled = new ArrayList<>(rawEdges.size());
        List<List<CompiledConstraint>> incoming = new ArrayList<>(k);
        for (int i = 0; i < k; i++) incoming.add(new ArrayList<>());
        for (RawEdge re : rawEdges) {
            int loT = callerToTopo[re.lo()];
            int hiT = callerToTopo[re.hi()];
            CompiledConstraint cc = new CompiledConstraint(loT, hiT, re.strict());
            compiled.add(cc);
            incoming.get(hiT).add(cc);
        }
        return new TopoPlan(topoToCaller, List.copyOf(compiled), incoming);
    }

    static double[][] permuteChildMatrix(double[][] raw, int k, int m, int[] topoToCaller) {
        boolean isIdentity = true;
        for (int i = 0; i < k; i++) {
            if (topoToCaller[i] != i) {
                isIdentity = false;
                break;
            }
        }
        if (isIdentity) return raw;
        int total = k + m;
        int[] perm = new int[total];
        for (int i = 0; i < k; i++) perm[i] = topoToCaller[i];
        for (int j = 0; j < m; j++) perm[k + j] = k + j;
        double[][] out = new double[total][total];
        for (int i = 0; i < total; i++) {
            for (int j = 0; j < total; j++) {
                out[i][j] = raw[perm[i]][perm[j]];
            }
        }
        return out;
    }

    static void computeEffectiveBounds(
            int k,
            List<ConditionalGaussianCopula.ChildBounds> bounds,
            List<List<CompiledConstraint>> incoming,
            double[] effMin,
            double[] effMax
    ) {
        for (int i = 0; i < k; i++) {
            ConditionalGaussianCopula.ChildBounds b = bounds.get(i);
            effMin[i] = Double.isFinite(b.minValue()) ? advanceBound(b, b.minValue(), false) : b.minValue();
            effMax[i] = Double.isFinite(b.maxValue()) ? retreatBound(b, b.maxValue(), false) : b.maxValue();
        }
        for (int i = 0; i < k; i++) {
            List<CompiledConstraint> preds = incoming.get(i);
            for (int p = 0; p < preds.size(); p++) {
                CompiledConstraint cc = preds.get(p);
                double loMin = effMin[cc.lowerTopoIdx()];
                if (Double.isFinite(loMin)) {
                    effMin[i] = Math.max(effMin[i], advanceBound(bounds.get(i), loMin, cc.strict()));
                }
            }
        }
        for (int i = k - 1; i >= 0; i--) {
            double hiMax = effMax[i];
            if (!Double.isFinite(hiMax)) continue;
            List<CompiledConstraint> preds = incoming.get(i);
            for (int p = 0; p < preds.size(); p++) {
                CompiledConstraint cc = preds.get(p);
                int loIdx = cc.lowerTopoIdx();
                effMax[loIdx] = Math.min(effMax[loIdx], retreatBound(bounds.get(loIdx), hiMax, cc.strict()));
            }
        }
    }

    static double advanceBound(ConditionalGaussianCopula.ChildBounds targetBounds, double prevVal, boolean strict) {
        if (!Double.isFinite(prevVal)) return prevVal;
        double step = targetBounds.discreteStep();
        if (step <= 0.0) {
            return strict ? prevVal + Math.max(Math.ulp(prevVal) * 2.0, 1e-9) : prevVal;
        }
        if (step == 1.0) {
            double res = strict ? Math.floor(prevVal) + 1.0 : Math.ceil(prevVal);
            return res + 0.0;
        }
        int decScale = decimalPowerScale(step);
        if (decScale > 0) {
            BigDecimal bd = BigDecimal.valueOf(prevVal);
            if (strict) {
                return bd.setScale(decScale, RoundingMode.FLOOR)
                        .add(BigDecimal.ONE.movePointLeft(decScale))
                        .doubleValue();
            }
            return bd.setScale(decScale, RoundingMode.CEILING).doubleValue();
        }
        double q = prevVal / step;
        double cand = (strict ? Math.floor(q) + 1.0 : Math.ceil(q)) * step;
        for (int g = 0; g < 4 && (strict ? cand <= prevVal : cand < prevVal); g++) {
            cand += step;
        }
        return cand;
    }

    static double retreatBound(ConditionalGaussianCopula.ChildBounds loBounds, double hiVal, boolean strict) {
        if (!Double.isFinite(hiVal)) return hiVal;
        double step = loBounds.discreteStep();
        if (step <= 0.0) {
            return strict ? hiVal - Math.max(Math.ulp(hiVal) * 2.0, 1e-9) : hiVal;
        }
        if (step == 1.0) {
            double res = strict ? Math.ceil(hiVal) - 1.0 : Math.floor(hiVal);
            return res + 0.0;
        }
        int decScale = decimalPowerScale(step);
        if (decScale > 0) {
            BigDecimal bd = BigDecimal.valueOf(hiVal);
            if (strict) {
                return bd.setScale(decScale, RoundingMode.CEILING)
                        .subtract(BigDecimal.ONE.movePointLeft(decScale))
                        .doubleValue();
            }
            return bd.setScale(decScale, RoundingMode.FLOOR).doubleValue();
        }
        double q = hiVal / step;
        double cand = (strict ? Math.ceil(q) - 1.0 : Math.floor(q)) * step;
        for (int g = 0; g < 4 && (strict ? cand >= hiVal : cand > hiVal); g++) {
            cand -= step;
        }
        return cand;
    }

    static double quantizeToStep(double value, ConditionalGaussianCopula.ChildBounds bounds) {
        double step = bounds.discreteStep();
        if (!Double.isFinite(value) || step <= 0.0) return value;
        if (step == 1.0) {
            return Math.abs(value) < 9e15 ? (double) Math.round(value) : value;
        }
        int decScale = decimalPowerScale(step);
        if (decScale > 0) {
            return BigDecimal.valueOf(value).setScale(decScale, RoundingMode.HALF_UP).doubleValue();
        }
        double inv = 1.0 / step;
        return Math.round(value * inv) / inv;
    }

    private static int decimalPowerScale(double step) {
        if (step <= 0.0 || step >= 1.0) return -1;
        int scale = (int) Math.round(-Math.log10(step));
        if (scale >= 1 && scale <= 12 && Math.abs(Math.pow(10.0, -scale) - step) <= 1e-12 * step) {
            return scale;
        }
        return -1;
    }
}
