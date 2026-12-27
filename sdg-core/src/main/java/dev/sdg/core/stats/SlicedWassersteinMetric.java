package dev.sdg.core.stats;

import dev.sdg.core.api.PublicApi;

import java.util.Arrays;
import java.util.Objects;
import java.util.SplittableRandom;

/**
 * Deterministic Sliced Wasserstein-2 ({@code SW2}) multivariate distance metric over
 * z-score standardized numeric columns using {@value #DEFAULT_PROJECTIONS} unit-sphere projections
 * and exact 1D sorted quantile integration.
 */
@PublicApi
public final class SlicedWassersteinMetric {

    public static final int DEFAULT_PROJECTIONS = 64;
    private static final long DEFAULT_SEED = 0x517CC1B727220A95L;

    private SlicedWassersteinMetric() {}

    public static double compute(double[][] referenceRows, double[][] generatedRows) {
        return compute(referenceRows, generatedRows, DEFAULT_PROJECTIONS, DEFAULT_SEED);
    }

    public static double compute(double[][] referenceRows, double[][] generatedRows, long seed) {
        return compute(referenceRows, generatedRows, DEFAULT_PROJECTIONS, seed);
    }

    public static double compute(
            double[][] referenceRows,
            double[][] generatedRows,
            int projectionCount,
            long seed
    ) {
        Objects.requireNonNull(referenceRows, "referenceRows must not be null");
        Objects.requireNonNull(generatedRows, "generatedRows must not be null");
        if (projectionCount <= 0) {
            throw new IllegalArgumentException("projectionCount must be > 0");
        }
        if (referenceRows.length == 0 || generatedRows.length == 0) {
            return 0.0;
        }
        int dims = referenceRows[0] != null ? referenceRows[0].length : 0;
        if (dims == 0) {
            return 0.0;
        }

        double[][] refFinite = filterFiniteRows(referenceRows, dims);
        double[][] genFinite = filterFiniteRows(generatedRows, dims);
        if (refFinite.length == 0 || genFinite.length == 0) {
            return 0.0;
        }

        double[] means = new double[dims];
        double[] stds = new double[dims];
        computeReferenceStandardization(refFinite, genFinite, dims, means, stds);

        double[][] refStd = standardize(refFinite, dims, means, stds);
        double[][] genStd = standardize(genFinite, dims, means, stds);

        SplittableRandom rng = new SplittableRandom(seed ^ 0x9E3779B97F4A7C15L);
        double[] theta = new double[dims];
        double[] projRef = new double[refStd.length];
        double[] projGen = new double[genStd.length];

        double sumW2Sq = 0.0;
        for (int l = 0; l < projectionCount; l++) {
            sampleUnitSphereDirection(dims, rng, theta);
            project(refStd, theta, projRef);
            project(genStd, theta, projGen);
            Arrays.sort(projRef);
            Arrays.sort(projGen);
            sumW2Sq += wasserstein2Squared1DSorted(projRef, projGen);
        }
        return Math.sqrt(sumW2Sq / projectionCount);
    }

    static double wasserstein2Squared1DSorted(double[] sortedP, double[] sortedQ) {
        int nP = sortedP.length;
        int nQ = sortedQ.length;
        if (nP == 0 || nQ == 0) {
            return 0.0;
        }
        if (nP == nQ) {
            double sum = 0.0;
            for (int i = 0; i < nP; i++) {
                double d = sortedP[i] - sortedQ[i];
                sum += d * d;
            }
            return sum / nP;
        }
        int i = 0;
        int j = 0;
        double u = 0.0;
        double sum = 0.0;
        while (i < nP && j < nQ) {
            double nextP = (i + 1.0) / nP;
            double nextQ = (j + 1.0) / nQ;
            double nextU = Math.min(nextP, nextQ);
            double du = nextU - u;
            if (du > 0.0) {
                double diff = sortedP[i] - sortedQ[j];
                sum += du * diff * diff;
                u = nextU;
            }
            if (nextP <= nextQ + 1e-15) {
                i++;
            }
            if (nextQ <= nextP + 1e-15) {
                j++;
            }
        }
        return sum;
    }

    private static double[][] filterFiniteRows(double[][] rows, int dims) {
        int valid = 0;
        for (double[] r : rows) {
            if (isFiniteRow(r, dims)) {
                valid++;
            }
        }
        if (valid == rows.length) {
            return rows;
        }
        double[][] out = new double[valid][];
        int idx = 0;
        for (double[] r : rows) {
            if (isFiniteRow(r, dims)) {
                out[idx++] = r;
            }
        }
        return out;
    }

    private static boolean isFiniteRow(double[] row, int dims) {
        if (row == null || row.length < dims) {
            return false;
        }
        for (int j = 0; j < dims; j++) {
            if (!Double.isFinite(row[j])) {
                return false;
            }
        }
        return true;
    }

    private static void computeReferenceStandardization(
            double[][] refRows,
            double[][] genRows,
            int dims,
            double[] means,
            double[] stds
    ) {
        int n = refRows.length;
        for (double[] r : refRows) {
            for (int j = 0; j < dims; j++) {
                means[j] += r[j];
            }
        }
        for (int j = 0; j < dims; j++) {
            means[j] /= n;
        }
        for (double[] r : refRows) {
            for (int j = 0; j < dims; j++) {
                double d = r[j] - means[j];
                stds[j] += d * d;
            }
        }
        for (int j = 0; j < dims; j++) {
            double sd = n > 1 ? Math.sqrt(stds[j] / (n - 1.0)) : 0.0;
            if (sd <= 1e-12) {
                double genVar = 0.0;
                for (double[] r : genRows) {
                    double d = r[j] - means[j];
                    genVar += d * d;
                }
                sd = genRows.length > 0 ? Math.sqrt(genVar / genRows.length) : 0.0;
            }
            stds[j] = sd > 1e-12 ? sd : 1.0;
        }
    }

    private static double[][] standardize(double[][] rows, int dims, double[] means, double[] stds) {
        double[][] out = new double[rows.length][dims];
        for (int i = 0; i < rows.length; i++) {
            double[] src = rows[i];
            double[] dst = out[i];
            for (int j = 0; j < dims; j++) {
                dst[j] = (src[j] - means[j]) / stds[j];
            }
        }
        return out;
    }

    private static void sampleUnitSphereDirection(int dims, SplittableRandom rng, double[] theta) {
        double normSq = 0.0;
        for (int j = 0; j < dims; j++) {
            double g = rng.nextGaussian();
            theta[j] = g;
            normSq += g * g;
        }
        if (normSq <= 1e-24) {
            Arrays.fill(theta, 0.0);
            theta[0] = 1.0;
            return;
        }
        double invNorm = 1.0 / Math.sqrt(normSq);
        for (int j = 0; j < dims; j++) {
            theta[j] *= invNorm;
        }
    }

    private static void project(double[][] rows, double[] theta, double[] out) {
        int dims = theta.length;
        for (int i = 0; i < rows.length; i++) {
            double[] r = rows[i];
            double dot = 0.0;
            for (int j = 0; j < dims; j++) {
                dot += r[j] * theta[j];
            }
            out[i] = dot;
        }
    }
}
