package dev.sdg.core.stats;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class StatisticalDistributionsTest {

    @Test
    void gammaMathSpecialFunctionsAndStudentTRoundTrip() {
        // logGamma(6) = ln(5!) = ln(120)
        assertEquals(Math.log(120.0), GammaMath.logGamma(6.0), 1e-11);
        // Gamma(0.5) = sqrt(pi)
        assertEquals(0.5 * Math.log(Math.PI), GammaMath.logGamma(0.5), 1e-11);

        // Regularized incomplete beta round-trip across shapes
        double[] ps = {0.01, 0.10, 0.25, 0.50, 0.75, 0.90, 0.99};
        for (double[] ab : new double[][]{{5.0, 1.5}, {1.5, 5.0}, {0.5, 0.5}, {2.0, 3.0}}) {
            for (double p : ps) {
                double x = GammaMath.inverseRegularizedIncompleteBeta(p, ab[0], ab[1]);
                assertEquals(p, GammaMath.regularizedIncompleteBeta(x, ab[0], ab[1]), 1e-8);
            }
        }

        // Student-t CDF / inverse round-trip and known symmetry / Cauchy (df=1)
        assertEquals(0.5, GammaMath.studentTCdf(0.0, 3.0), 1e-12);
        assertEquals(0.75, GammaMath.studentTCdf(1.0, 1.0), 1e-9);
        for (double df : new double[]{2.5, 3.0, 6.0, 30.0}) {
            for (double p : ps) {
                double t = GammaMath.studentTInverseCdf(p, df);
                assertEquals(p, GammaMath.studentTCdf(t, df), 1e-7);
            }
        }
    }

    @Test
    void poissonNegativeBinomialBetaAndParetoProperties() {
        SplittableRandom rng = new SplittableRandom(101L);
        int n = 20_000;

        // Poisson(lambda=4.0) on [0, 30]
        PoissonDistribution pois = new PoissonDistribution(0, 30, 4.0, 0.0);
        double pSum = 0.0, pSq = 0.0;
        for (int i = 0; i < n; i++) {
            double v = pois.sample(rng);
            assertEquals(Math.rint(v), v, "Poisson must emit exact integers");
            assertTrue(v >= 0 && v <= 30);
            pSum += v; pSq += v * v;
        }
        double pMean = pSum / n;
        double pVar = pSq / n - pMean * pMean;
        assertEquals(4.0, pMean, 0.15);
        assertEquals(4.0, pVar, 0.35);

        // Negative Binomial(mean=4.0, r=0.8) on [0, 100] -> Var ≈ 4 + 16/0.8 = 24 >> mean
        NegativeBinomialDistribution nb = new NegativeBinomialDistribution(0, 100, 4.0, 0.8, 0.0);
        double nbSum = 0.0, nbSq = 0.0;
        for (int i = 0; i < n; i++) {
            double v = nb.sample(rng);
            assertEquals(Math.rint(v), v);
            assertTrue(v >= 0 && v <= 100);
            nbSum += v; nbSq += v * v;
        }
        double nbMean = nbSum / n;
        double nbVar = nbSq / n - nbMean * nbMean;
        assertEquals(4.0, nbMean, 0.25);
        assertTrue(nbVar > nbMean * 3.5, "Negative Binomial must be strongly overdispersed, got var=" + nbVar);

        // Beta(5, 1.5) on [0, 1] -> strongly left-skewed, median > 0.75
        BetaDistribution beta = new BetaDistribution(0.0, 1.0, 5.0, 1.5, 0.0);
        assertTrue(beta.summary().median() > 0.75, "Expected left-skewed median > 0.75, got " + beta.summary().median());
        assertEquals(0.70, beta.cdfContinuous(beta.inverseCdfContinuous(0.70)), 0.01);

        // Pareto(alpha=1.16) starting at min=0 (shifted internally) -> top 20% holds majority of sum
        ParetoDistribution pareto = new ParetoDistribution(0.0, 1000.0, 1.16, 0.0);
        double[] draws = new double[n];
        double total = 0.0;
        for (int i = 0; i < n; i++) {
            double v = pareto.sample(rng);
            assertTrue(v >= 0.0 && v <= 1000.0);
            draws[i] = v;
            total += v;
        }
        Arrays.sort(draws);
        double top20 = 0.0;
        for (int i = (int) (n * 0.8); i < n; i++) top20 += draws[i];
        assertTrue(top20 / total > 0.55, "Pareto(1.16) should concentrate wealth in top 20%, got " + (top20 / total));
    }

    @Test
    void whatIfOverlayShiftsMedianInjectsOutliersAndRespectsBounds() {
        NormalDistribution base = new NormalDistribution(0.0, 1000.0, 100.0, 15.0, 0.0);
        WhatIfOverlayDistribution overlay = new WhatIfOverlayDistribution(base, 0.20, 1.5, 0.05, 5.0, 7.0);
        assertEquals("NORMAL+WHATIF", overlay.name());

        SplittableRandom rng = new SplittableRandom(77L);
        int n = 15_000;
        double[] vals = new double[n];
        int outliers = 0;
        for (int i = 0; i < n; i++) {
            double v = overlay.sample(rng);
            assertTrue(v >= 0.0 && v <= 1000.0, "Out of bounds: " + v);
            vals[i] = v;
            if (v >= 550.0) outliers++;
        }
        Arrays.sort(vals);
        double obsMed = EmpiricalQuantileDistribution.percentileSorted(vals, 0.50);
        // Base median 100 shifted +20% -> ~120 (slightly higher due to 5% upper outliers)
        assertEquals(121.0, obsMed, 4.0);
        double outFrac = (double) outliers / n;
        assertEquals(0.05, outFrac, 0.012);

        // CDF & inverse CDF stay consistent in interior
        double yMid = overlay.inverseCdfContinuous(0.40);
        assertEquals(0.40, overlay.cdfContinuous(yMid), 0.02);
    }

    @Test
    void distributionFitterSelectsBetaPoissonAndNegativeBinomial() {
        SplittableRandom rng = new SplittableRandom(404L);

        // Left-skewed Beta(6, 1.2) on [0, 100]
        BetaDistribution betaSrc = new BetaDistribution(0.0, 100.0, 6.0, 1.2, 0.0);
        double[] betaSamples = new double[4000];
        for (int i = 0; i < betaSamples.length; i++) betaSamples[i] = betaSrc.sample(rng);
        DistributionFitter.FitResult betaFit = DistributionFitter.fitFromSamples(betaSamples, false);
        assertEquals("BETA", betaFit.recommendedDistribution(), "Expected BETA, got " + betaFit);
        ColumnRuleConfig betaRule = DistributionFitter.toSuggestedRule(betaFit);
        assertEquals(GeneratorType.RANGE, betaRule.getType());
        assertNotNull(betaRule.getAlpha());
        assertNotNull(betaRule.getBeta());
        assertTrue(betaRule.getAlpha() > betaRule.getBeta());

        // Discrete Poisson(3.0)
        PoissonDistribution poisSrc = new PoissonDistribution(0, 25, 3.0, 0.0);
        double[] poisSamples = new double[4000];
        for (int i = 0; i < poisSamples.length; i++) poisSamples[i] = poisSrc.sample(rng);
        DistributionFitter.FitResult poisFit = DistributionFitter.fitFromSamples(poisSamples, true);
        assertEquals("POISSON", poisFit.recommendedDistribution(), "Expected POISSON, got " + poisFit);
        assertEquals(3.0, DistributionFitter.toSuggestedRule(poisFit).getMean().doubleValue(), 0.25);

        // Discrete overdispersed Negative Binomial(mean=4.0, r=0.7)
        NegativeBinomialDistribution nbSrc = new NegativeBinomialDistribution(0, 80, 4.0, 0.7, 0.0);
        double[] nbSamples = new double[4000];
        for (int i = 0; i < nbSamples.length; i++) nbSamples[i] = nbSrc.sample(rng);
        DistributionFitter.FitResult nbFit = DistributionFitter.fitFromSamples(nbSamples, true);
        assertEquals("NEGATIVE_BINOMIAL", nbFit.recommendedDistribution(), "Expected NEGATIVE_BINOMIAL, got " + nbFit);
        assertNotNull(DistributionFitter.toSuggestedRule(nbFit).getDispersion());
    }

    @Test
    void jointExpQuantilesPavaAndDiscreteGaussianMechanismProperties() {
        SplittableRandom rng = new SplittableRandom(999L);
        DiscreteGaussianSampler.EntropySource entropy = DiscreteGaussianSampler.EntropySource.fromRandomGenerator(rng);
        assertThrows(IllegalArgumentException.class, () -> DiscreteGaussianSampler.sampleForRho(1.0, 0.0, entropy));
        assertThrows(IllegalArgumentException.class, () -> DiscreteGaussianSampler.sampleForRho(1.0, -0.5, entropy));
        assertThrows(IllegalArgumentException.class, () -> DiscreteGaussianSampler.sampleForRho(-1.0, 1.0, entropy));

        double sum = 0.0;
        for (int i = 0; i < 4_000; i++) sum += DiscreteGaussianSampler.sampleForRho(1.0, 0.5, entropy);
        assertEquals(0.0, sum / 4_000.0, 0.1);

        // PAVA isotonic regression projects arbitrary vectors onto non-decreasing L2 optimum
        double[] projected = JointExpQuantiles.isotonicNonDecreasing(new double[]{50, 20, 30, 40, 10});
        assertEquals(5, projected.length);
        for (int i = 1; i < projected.length; i++) {
            assertTrue(projected[i] >= projected[i - 1], "PAVA output must be non-decreasing");
        }

        // JointExpQuantiles preserves monotonicity & bounds
        double[] data = new double[200];
        for (int i = 0; i < data.length; i++) data[i] = i * 0.5;
        double[] grid = {0.05, 0.20, 0.35, 0.50, 0.65, 0.80, 0.95};
        double[] noisy = JointExpQuantiles.estimate(data, grid, 0.0, 100.0, 0.25, rng);
        assertEquals(grid.length, noisy.length);
        for (int i = 0; i < noisy.length; i++) {
            assertTrue(noisy[i] >= 0.0 && noisy[i] <= 100.0);
            if (i > 0) assertTrue(noisy[i] >= noisy[i - 1], "Quantiles must be non-decreasing");
        }
    }

    @Test
    void studentTCopulaProducesHeavierJointTailsAndPreservesConditionalCorrelation() {
        UniformDistribution u01 = new UniformDistribution(0.0, 1.0, 0.0);
        double[][] corr = {{1.0, 0.0}, {0.0, 1.0}}; // r = 0 isolates pure tail dependence (Gaussian = 0.0025, t3 >> 0.0025)
        var gauss = new ConditionalGaussianCopula(
                List.of("a", "b"), List.of(ConditionalGaussianCopula.ofDistribution(u01), ConditionalGaussianCopula.ofDistribution(u01)),
                List.of(), List.of(), corr, 0.0, null);
        var t3 = new ConditionalGaussianCopula(
                List.of("a", "b"), List.of(ConditionalGaussianCopula.ofDistribution(u01), ConditionalGaussianCopula.ofDistribution(u01)),
                List.of(), List.of(), corr, 0.0, 3.0);

        SplittableRandom rngG = new SplittableRandom(123L);
        SplittableRandom rngT = new SplittableRandom(123L);
        int n = 40_000;
        int gaussBothHigh = 0;
        int tBothHigh = 0;
        for (int i = 0; i < n; i++) {
            double[] g = gauss.sampleRow(null, null, rngG);
            double[] t = t3.sampleRow(null, null, rngT);
            if (g[0] > 0.95 && g[1] > 0.95) gaussBothHigh++;
            if (t[0] > 0.95 && t[1] > 0.95) tBothHigh++;
        }
        assertTrue(tBothHigh > gaussBothHigh * 2.2,
                "Student-t(df=3) must produce far more joint tail events than Gaussian (t3=" + tBothHigh + ", gauss=" + gaussBothHigh + ")");

        // Conditional parent -> child Student-t(df=4) preserves target correlation & uniform marginals
        double[][] condCorr = {{1.0, 0.75}, {0.75, 1.0}};
        var condT = new ConditionalGaussianCopula(
                List.of("child"), List.of(ConditionalGaussianCopula.ofDistribution(u01)),
                List.of("parent.x"), List.of(ConditionalGaussianCopula.ofDistribution(u01)),
                condCorr, 0.0, 4.0);
        int m = 6_000;
        double[] px = new double[m];
        double[] cy = new double[m];
        double cSum = 0.0;
        for (int i = 0; i < m; i++) {
            px[i] = Math.clamp(rngT.nextDouble(), 1e-4, 1.0 - 1e-4);
            cy[i] = condT.sampleRow(new Double[]{px[i]}, null, rngT)[0];
            cSum += cy[i];
        }
        assertEquals(0.5, cSum / m, 0.03);
        double obsR = StatisticalFidelityMonitor.estimateGaussianCorrelation(px, cy, m);
        assertEquals(0.75, obsR, 0.08);
    }
}
