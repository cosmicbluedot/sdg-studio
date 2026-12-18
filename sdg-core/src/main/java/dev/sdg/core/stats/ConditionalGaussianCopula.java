package dev.sdg.core.stats;

import dev.sdg.core.config.LinkedColumnsConfig;

import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Unified same-table, cross-table (parent &rarr; child), and multi-parent diamond
 * Conditional Gaussian Copula sampler with optional within-parent sibling consistency.
 * <p>
 * Preserves each column's exact univariate marginal curve (Normal, Log-Normal, Empirical,
 * Seasonal date, or Uniform) while coupling their latent ranks through a symmetric
 * positive-definite correlation matrix. When a parent column is {@code NULL} on a specific
 * row, that parent is dropped from the conditioning vector for that row via a cached
 * bitmask-indexed Schur complement — preserving exact marginals with zero errors.
 */
public final class ConditionalGaussianCopula {

    public record ScatterPoint(double x, double y) {}

    /**
     * Rank-preserving bridge connecting either a numeric {@link UnivariateDistribution}
     * or a temporal distribution (encoded as epoch days) into the copula.
     */
    public interface MarginalAdapter {
        double cdf(double value);
        double sampleFromUniform(double u);
    }

    public static MarginalAdapter ofDistribution(UnivariateDistribution dist) {
        return new MarginalAdapter() {
            @Override public double cdf(double value) { return dist.cdf(value); }
            @Override public double sampleFromUniform(double u) { return dist.sampleFromUniform(u); }
        };
    }

    private final List<String> childColumns;
    private final List<MarginalAdapter> childMarginals;
    private final List<String> parentRefs;
    private final List<MarginalAdapter> parentMarginals;
    private final double[][] correlationMatrix;
    private final double withinParentConsistency;
    private final Map<Integer, MatrixMath.ConditionalGaussianFactor> factorCache = new HashMap<>();

    public ConditionalGaussianCopula(
            List<String> childColumns,
            List<MarginalAdapter> childMarginals,
            List<String> parentRefs,
            List<MarginalAdapter> parentMarginals,
            double[][] rawCorrelationMatrix,
            double withinParentConsistency
    ) {
        if (childColumns.size() != childMarginals.size()) {
            throw new IllegalArgumentException("childColumns and childMarginals size mismatch");
        }
        if (parentRefs.size() != parentMarginals.size()) {
            throw new IllegalArgumentException("parentRefs and parentMarginals size mismatch");
        }
        int total = childColumns.size() + parentRefs.size();
        if (rawCorrelationMatrix.length != total) {
            throw new IllegalArgumentException("Correlation matrix dimension mismatch: expected " + total);
        }
        this.childColumns = List.copyOf(childColumns);
        this.childMarginals = List.copyOf(childMarginals);
        this.parentRefs = List.copyOf(parentRefs);
        this.parentMarginals = List.copyOf(parentMarginals);
        MatrixMath.RepairResult repaired = MatrixMath.nearestCorrelationMatrix(rawCorrelationMatrix);
        this.correlationMatrix = repaired.repaired();
        this.withinParentConsistency = Math.clamp(withinParentConsistency, 0.0, 0.99);
    }

    /**
     * Builds the raw (unrepaired) correlation matrix for a {@link LinkedColumnsConfig} given
     * the ordered variable list {@code [child0, ..., childK-1, parent0, ..., parentM-1]}.
     */
    public static double[][] buildRawMatrix(
            List<String> orderedVariables,
            List<LinkedColumnsConfig.CorrelationPair> pairs
    ) {
        int n = orderedVariables.size();
        double[][] m = MatrixMath.identity(n);
        Map<String, Integer> indexByLower = new HashMap<>(n * 2);
        for (int i = 0; i < n; i++) {
            indexByLower.put(orderedVariables.get(i).trim().toLowerCase(Locale.ROOT), i);
        }
        if (pairs != null) {
            for (LinkedColumnsConfig.CorrelationPair pair : pairs) {
                if (pair == null || pair.getColumnA() == null || pair.getColumnB() == null) continue;
                Integer i = indexByLower.get(pair.getColumnA().trim().toLowerCase(Locale.ROOT));
                Integer j = indexByLower.get(pair.getColumnB().trim().toLowerCase(Locale.ROOT));
                if (i == null || j == null || i.equals(j)) continue;
                double r = Math.clamp(pair.getR(), -1.0, 1.0);
                m[i][j] = r;
                m[j][i] = r;
            }
        }
        return m;
    }

    public List<String> childColumns() { return childColumns; }
    public List<String> parentRefs() { return parentRefs; }
    public double[][] correlationMatrix() { return MatrixMath.copy(correlationMatrix); }

    /**
     * Samples one coupled row of values for {@link #childColumns}, conditioned on any non-null
     * entries in {@code observedParentValues} (aligned with {@link #parentRefs}).
     *
     * @param observedParentValues length {@code parentRefs.size()} array; {@code NaN} or {@code null} entries are skipped
     * @param parentEntitySeed     optional deterministic seed representing the parent row PK (used when {@code withinParentConsistency > 0})
     * @param rng                  row-level deterministic RNG
     */
    public double[] sampleRow(Double[] observedParentValues, Long parentEntitySeed, RandomGenerator rng) {
        int k = childColumns.size();
        int m = parentRefs.size();

        int mask = 0;
        int obsCount = 0;
        boolean[] observed = new boolean[m];
        for (int j = 0; j < m; j++) {
            if (observedParentValues != null && j < observedParentValues.length
                    && observedParentValues[j] != null && Double.isFinite(observedParentValues[j])
                    && parentMarginals.get(j) != null) {
                observed[j] = true;
                obsCount++;
                if (j < 30) mask |= (1 << j);
            }
        }

        MatrixMath.ConditionalGaussianFactor factor;
        if (m <= 30) {
            factor = factorCache.get(mask);
            if (factor == null) {
                factor = computeFactor(observed, obsCount);
                factorCache.put(mask, factor);
            }
        } else {
            factor = computeFactor(observed, obsCount);
        }

        double[] zParent = new double[obsCount];
        int pCursor = 0;
        for (int j = 0; j < m; j++) {
            if (!observed[j]) continue;
            double u = Math.clamp(parentMarginals.get(j).cdf(observedParentValues[j]), 1e-6, 1.0 - 1e-6);
            zParent[pCursor++] = NormalMath.inverseCdf(u);
        }

        double[] eps = new double[k];
        if (withinParentConsistency > 0.0 && parentEntitySeed != null) {
            SplittableRandom entityRng = new SplittableRandom(parentEntitySeed ^ 0x517CC1B727220A95L);
            double wShared = Math.sqrt(withinParentConsistency);
            double wIdio = Math.sqrt(1.0 - withinParentConsistency);
            for (int i = 0; i < k; i++) {
                eps[i] = wShared * entityRng.nextGaussian() + wIdio * rng.nextGaussian();
            }
        } else {
            for (int i = 0; i < k; i++) {
                eps[i] = rng.nextGaussian();
            }
        }

        double[] out = new double[k];
        double[][] b = factor.regressionMatrix();
        double[][] l = factor.residualCholesky();
        for (int i = 0; i < k; i++) {
            double z = 0.0;
            for (int j = 0; j < obsCount; j++) {
                z += b[i][j] * zParent[j];
            }
            for (int j = 0; j <= i; j++) {
                z += l[i][j] * eps[j];
            }
            double u = Math.clamp(NormalMath.cdf(z), 1e-9, 1.0 - 1e-9);
            out[i] = childMarginals.get(i).sampleFromUniform(u);
        }
        return out;
    }

    private MatrixMath.ConditionalGaussianFactor computeFactor(boolean[] observed, int obsCount) {
        int k = childColumns.size();
        int[] childIdx = new int[k];
        for (int i = 0; i < k; i++) childIdx[i] = i;
        int[] parentIdx = new int[obsCount];
        int c = 0;
        for (int j = 0; j < observed.length; j++) {
            if (observed[j]) parentIdx[c++] = k + j;
        }
        return MatrixMath.conditionalGaussian(correlationMatrix, childIdx, parentIdx);
    }

    /** Generates a compact deterministic 2D scatter preview between any two distributions at correlation {@code r}. */
    public static List<ScatterPoint> previewBivariateScatter(
            UnivariateDistribution distX,
            UnivariateDistribution distY,
            double r,
            int count,
            long seed
    ) {
        int n = Math.clamp(count, 20, 400);
        double cr = Math.clamp(r, -0.999, 0.999);
        double orth = Math.sqrt(Math.max(0.0, 1.0 - cr * cr));
        SplittableRandom rng = new SplittableRandom(seed);
        List<ScatterPoint> pts = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            double z1 = rng.nextGaussian();
            double z2 = cr * z1 + orth * rng.nextGaussian();
            double x = distX.sampleFromUniform(NormalMath.cdf(z1));
            double y = distY.sampleFromUniform(NormalMath.cdf(z2));
            pts.add(new ScatterPoint(x, y));
        }
        return pts;
    }
}
