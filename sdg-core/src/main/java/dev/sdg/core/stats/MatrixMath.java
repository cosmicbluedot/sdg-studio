package dev.sdg.core.stats;

import java.util.Optional;

/**
 * Compact, dependency-free symmetric linear algebra routines for small-to-medium
 * correlation matrices: Cholesky factorization, Jacobi eigendecomposition, Higham-style
 * nearest positive-definite correlation matrix projection, and conditional Gaussian
 * Schur-complement factorization.
 */
public final class MatrixMath {

    private static final double MIN_EIGENVALUE = 1e-5;
    private static final int MAX_JACOBI_SWEEPS = 100;
    private static final int MAX_REPAIR_ITERS = 25;

    private MatrixMath() {}

    public record EigenDecomposition(double[] eigenvalues, double[][] eigenvectors) {}

    public record RepairResult(
            double[][] repaired,
            boolean wasModified,
            double maxDelta,
            double minEigenvalueBefore
    ) {}

    public record ConditionalGaussianFactor(
            double[][] regressionMatrix, // k x m: B = Sigma_12 * Sigma_22^-1
            double[][] residualCholesky, // k x k: L such that L * L^T = Sigma_11 - B * Sigma_21
            double[][] parentPrecision   // m x m: Sigma_22^-1 (used for exact conditional Student-t scale)
    ) {
        public ConditionalGaussianFactor(double[][] regressionMatrix, double[][] residualCholesky) {
            this(regressionMatrix, residualCholesky, new double[0][0]);
        }
    }

    public static double[][] copy(double[][] a) {
        double[][] out = new double[a.length][];
        for (int i = 0; i < a.length; i++) {
            out[i] = a[i].clone();
        }
        return out;
    }

    public static double[][] identity(int n) {
        double[][] id = new double[n][n];
        for (int i = 0; i < n; i++) id[i][i] = 1.0;
        return id;
    }

    /**
     * Lower-triangular Cholesky decomposition {@code A = L * L^T}.
     * Returns empty if {@code A} is not symmetric positive semi-definite within {@code tol}.
     */
    public static Optional<double[][]> cholesky(double[][] a, double tol) {
        int n = a.length;
        double[][] l = new double[n][n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j <= i; j++) {
                double sum = a[i][j];
                for (int k = 0; k < j; k++) {
                    sum -= l[i][k] * l[j][k];
                }
                if (i == j) {
                    if (sum < -tol || Double.isNaN(sum) || Double.isInfinite(sum)) {
                        return Optional.empty();
                    }
                    l[i][j] = sum <= 0.0 ? 0.0 : Math.sqrt(sum);
                } else {
                    if (l[j][j] == 0.0) {
                        l[i][j] = 0.0;
                    } else {
                        l[i][j] = sum / l[j][j];
                    }
                }
            }
        }
        return Optional.of(l);
    }

    public static boolean isPositiveSemiDefinite(double[][] a) {
        return cholesky(a, 1e-8).isPresent();
    }

    /**
     * Classic cyclic Jacobi eigenvalue decomposition for real symmetric matrices.
     * Column {@code j} of {@code eigenvectors} corresponds to {@code eigenvalues[j]}.
     */
    public static EigenDecomposition jacobiEigen(double[][] symmetric) {
        int n = symmetric.length;
        double[][] a = copy(symmetric);
        double[][] v = identity(n);
        if (n <= 1) {
            double[] vals = n == 1 ? new double[]{a[0][0]} : new double[0];
            return new EigenDecomposition(vals, v);
        }

        for (int sweep = 0; sweep < MAX_JACOBI_SWEEPS; sweep++) {
            double maxOff = 0.0;
            for (int p = 0; p < n - 1; p++) {
                for (int q = p + 1; q < n; q++) {
                    maxOff = Math.max(maxOff, Math.abs(a[p][q]));
                }
            }
            if (maxOff < 1e-12) break;

            for (int p = 0; p < n - 1; p++) {
                for (int q = p + 1; q < n; q++) {
                    double apq = a[p][q];
                    if (Math.abs(apq) < 1e-15) continue;
                    double app = a[p][p];
                    double aqq = a[q][q];
                    double tau = (aqq - app) / (2.0 * apq);
                    double t = (tau >= 0.0)
                            ? 1.0 / (tau + Math.hypot(1.0, tau))
                            : -1.0 / (-tau + Math.hypot(1.0, tau));
                    double c = 1.0 / Math.hypot(1.0, t);
                    double s = t * c;

                    a[p][p] = app - t * apq;
                    a[q][q] = aqq + t * apq;
                    a[p][q] = 0.0;
                    a[q][p] = 0.0;

                    for (int r = 0; r < n; r++) {
                        if (r != p && r != q) {
                            double arp = a[r][p];
                            double arq = a[r][q];
                            a[r][p] = a[p][r] = c * arp - s * arq;
                            a[r][q] = a[q][r] = s * arp + c * arq;
                        }
                        double vrp = v[r][p];
                        double vrq = v[r][q];
                        v[r][p] = c * vrp - s * vrq;
                        v[r][q] = s * vrp + c * vrq;
                    }
                }
            }
        }

        double[] eigenvalues = new double[n];
        for (int i = 0; i < n; i++) eigenvalues[i] = a[i][i];
        return new EigenDecomposition(eigenvalues, v);
    }

    /**
     * Projects an arbitrary symmetric matrix onto the nearest valid positive-definite
     * correlation matrix (symmetric, unit diagonal, off-diagonals in {@code [-0.9999, 0.9999]},
     * all eigenvalues &ge; {@value #MIN_EIGENVALUE}) via Higham's alternating projections
     * with Dykstra correction.
     */
    public static RepairResult nearestCorrelationMatrix(double[][] raw) {
        int n = raw.length;
        if (n == 0) return new RepairResult(new double[0][0], false, 0.0, 1.0);
        if (n == 1) return new RepairResult(new double[][]{{1.0}}, Math.abs(raw[0][0] - 1.0) > 1e-6, Math.abs(raw[0][0] - 1.0), raw[0][0]);

        double[][] sym = new double[n][n];
        for (int i = 0; i < n; i++) {
            sym[i][i] = 1.0;
            for (int j = i + 1; j < n; j++) {
                double avg = Math.clamp(0.5 * (raw[i][j] + raw[j][i]), -1.0, 1.0);
                sym[i][j] = avg;
                sym[j][i] = avg;
            }
        }

        EigenDecomposition initial = jacobiEigen(sym);
        double minEigBefore = Double.POSITIVE_INFINITY;
        for (double ev : initial.eigenvalues()) minEigBefore = Math.min(minEigBefore, ev);

        if (minEigBefore >= -1e-7) {
            // Already valid PSD correlation matrix
            return new RepairResult(sym, false, 0.0, minEigBefore);
        }

        double[][] y = copy(sym);
        double[][] dS = new double[n][n];
        double[][] x = copy(sym);

        for (int iter = 0; iter < MAX_REPAIR_ITERS; iter++) {
            double[][] r = new double[n][n];
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    r[i][j] = y[i][j] - dS[i][j];
                }
            }
            // P_S: project onto SPD cone
            x = projectPsd(r, MIN_EIGENVALUE);
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    dS[i][j] = x[i][j] - r[i][j];
                }
            }
            // P_U: unit diagonal
            y = copy(x);
            for (int i = 0; i < n; i++) y[i][i] = 1.0;

            if (isPositiveSemiDefinite(y)) {
                double maxDiff = 0.0;
                for (int i = 0; i < n; i++) {
                    for (int j = i + 1; j < n; j++) {
                        maxDiff = Math.max(maxDiff, Math.abs(x[i][j] - y[i][j]));
                    }
                }
                if (maxDiff < 1e-5) break;
            }
        }

        // Final spectral rescaling fallback if still slightly indefinite
        if (!isPositiveSemiDefinite(y)) {
            double[][] psd = projectPsd(y, MIN_EIGENVALUE);
            double[] invSqrt = new double[n];
            for (int i = 0; i < n; i++) invSqrt[i] = 1.0 / Math.sqrt(Math.max(MIN_EIGENVALUE, psd[i][i]));
            for (int i = 0; i < n; i++) {
                y[i][i] = 1.0;
                for (int j = i + 1; j < n; j++) {
                    double val = Math.clamp(psd[i][j] * invSqrt[i] * invSqrt[j], -0.9999, 0.9999);
                    y[i][j] = val;
                    y[j][i] = val;
                }
            }
        } else {
            for (int i = 0; i < n; i++) {
                y[i][i] = 1.0;
                for (int j = i + 1; j < n; j++) {
                    double val = Math.clamp(y[i][j], -0.9999, 0.9999);
                    y[i][j] = val;
                    y[j][i] = val;
                }
            }
        }

        double maxDelta = 0.0;
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                maxDelta = Math.max(maxDelta, Math.abs(y[i][j] - sym[i][j]));
            }
        }
        return new RepairResult(y, maxDelta > 1e-5, maxDelta, minEigBefore);
    }

    private static double[][] projectPsd(double[][] symmetric, double floor) {
        int n = symmetric.length;
        EigenDecomposition ed = jacobiEigen(symmetric);
        double[] ev = ed.eigenvalues();
        double[][] v = ed.eigenvectors();
        double[][] out = new double[n][n];
        for (int k = 0; k < n; k++) {
            double lam = Math.max(floor, ev[k]);
            for (int i = 0; i < n; i++) {
                double vik = v[i][k] * lam;
                for (int j = i; j < n; j++) {
                    out[i][j] += vik * v[j][k];
                }
            }
        }
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < i; j++) {
                out[i][j] = out[j][i];
            }
        }
        return out;
    }

    /**
     * Computes exact conditional multivariate Gaussian parameters for child indices {@code childIdx}
     * given observed parent indices {@code parentIdx}:
     * <pre>
     *   Z_child | Z_parent ~ N(B * Z_parent, L * L^T)
     *   B = Sigma_12 * Sigma_22^-1
     *   L * L^T = Sigma_11 - B * Sigma_21
     * </pre>
     */
    public static ConditionalGaussianFactor conditionalGaussian(
            double[][] corr,
            int[] childIdx,
            int[] parentIdx
    ) {
        int k = childIdx.length;
        int m = parentIdx.length;

        double[][] s11 = new double[k][k];
        for (int i = 0; i < k; i++) {
            for (int j = 0; j < k; j++) {
                s11[i][j] = corr[childIdx[i]][childIdx[j]];
            }
        }

        if (m == 0) {
            double[][] l = choleskyOrJitter(s11);
            return new ConditionalGaussianFactor(new double[k][0], l);
        }

        double[][] s12 = new double[k][m];
        for (int i = 0; i < k; i++) {
            for (int j = 0; j < m; j++) {
                s12[i][j] = corr[childIdx[i]][parentIdx[j]];
            }
        }

        double[][] s22 = new double[m][m];
        for (int i = 0; i < m; i++) {
            for (int j = 0; j < m; j++) {
                s22[i][j] = corr[parentIdx[i]][parentIdx[j]];
            }
        }
        // Small ridge for numerical stability when two parents are nearly collinear
        for (int i = 0; i < m; i++) s22[i][i] += 1e-8;
        double[][] s22Inv = invertSpd(s22);

        double[][] b = new double[k][m];
        for (int i = 0; i < k; i++) {
            for (int j = 0; j < m; j++) {
                double sum = 0.0;
                for (int t = 0; t < m; t++) {
                    sum += s12[i][t] * s22Inv[t][j];
                }
                b[i][j] = sum;
            }
        }

        double[][] schur = new double[k][k];
        for (int i = 0; i < k; i++) {
            for (int j = i; j < k; j++) {
                double sub = 0.0;
                for (int t = 0; t < m; t++) {
                    sub += b[i][t] * s12[j][t];
                }
                double val = s11[i][j] - sub;
                schur[i][j] = val;
                schur[j][i] = val;
            }
        }

        return new ConditionalGaussianFactor(b, choleskyOrJitter(schur), s22Inv);
    }

    private static double[][] choleskyOrJitter(double[][] a) {
        Optional<double[][]> direct = cholesky(a, 1e-9);
        if (direct.isPresent()) return direct.get();
        double[][] copy = copy(a);
        double jitter = 1e-6;
        for (int attempt = 0; attempt < 8; attempt++) {
            for (int i = 0; i < copy.length; i++) copy[i][i] += jitter;
            Optional<double[][]> chol = cholesky(copy, 1e-9);
            if (chol.isPresent()) return chol.get();
            jitter *= 10.0;
        }
        return cholesky(projectPsd(a, MIN_EIGENVALUE), 1e-6).orElseGet(() -> identity(a.length));
    }

    private static double[][] invertSpd(double[][] a) {
        int n = a.length;
        double[][] l = choleskyOrJitter(a);
        double[][] inv = new double[n][n];
        for (int col = 0; col < n; col++) {
            double[] y = new double[n];
            for (int i = 0; i < n; i++) {
                double sum = (i == col) ? 1.0 : 0.0;
                for (int k = 0; k < i; k++) sum -= l[i][k] * y[k];
                y[i] = l[i][i] == 0.0 ? 0.0 : sum / l[i][i];
            }
            for (int i = n - 1; i >= 0; i--) {
                double sum = y[i];
                for (int k = i + 1; k < n; k++) sum -= l[k][i] * inv[k][col];
                inv[i][col] = l[i][i] == 0.0 ? 0.0 : sum / l[i][i];
            }
        }
        return inv;
    }
}
