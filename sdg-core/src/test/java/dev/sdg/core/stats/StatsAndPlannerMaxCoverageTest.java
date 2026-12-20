package dev.sdg.core.stats;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.planner.*;
import dev.sdg.core.schema.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class StatsAndPlannerMaxCoverageTest {

    // ---------------------------------------------------------------------
    // ConditionalGaussianCopula
    // ---------------------------------------------------------------------

    @Test
    void conditionalGaussianCopulaCoversValidationAccessorsManyParentsAndScatterPreview() {
        NormalDistribution n1 = new NormalDistribution(0, 100, 50, 15, 0);
        NormalDistribution n2 = new NormalDistribution(0, 200, 100, 30, 0);
        ConditionalGaussianCopula.MarginalAdapter m1 = ConditionalGaussianCopula.ofDistribution(n1);
        ConditionalGaussianCopula.MarginalAdapter m2 = ConditionalGaussianCopula.ofDistribution(n2);

        // Dimension mismatch guards
        assertThatThrownBy(() -> new ConditionalGaussianCopula(
                List.of("a", "b"), List.of(m1), List.of(), List.of(), MatrixMath.identity(2), 0.0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("childColumns");
        assertThatThrownBy(() -> new ConditionalGaussianCopula(
                List.of("a"), List.of(m1), List.of("parent.p1", "parent.p2"), List.of(m2), MatrixMath.identity(3), 0.0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("parentRefs");
        assertThatThrownBy(() -> new ConditionalGaussianCopula(
                List.of("a"), List.of(m1), List.of("parent.p1"), List.of(m2), MatrixMath.identity(3), 0.0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dimension mismatch");

        // 6-arg constructor, accessors, defensive matrix copy
        double[][] raw = ConditionalGaussianCopula.buildRawMatrix(
                List.of("a", "parent.p1"),
                Arrays.asList(
                        null,
                        new LinkedColumnsConfig.CorrelationPair(null, "a", 0.5),
                        new LinkedColumnsConfig.CorrelationPair("a", null, 0.5),
                        new LinkedColumnsConfig.CorrelationPair("unknown", "a", 0.5),
                        new LinkedColumnsConfig.CorrelationPair("a", "a", 0.5),
                        new LinkedColumnsConfig.CorrelationPair("a", "parent.p1", 1.5)
                )
        );
        assertThat(raw[0][1]).isEqualTo(1.0);
        assertThat(ConditionalGaussianCopula.buildRawMatrix(List.of("a", "b"), null)[0][1]).isEqualTo(0.0);

        ConditionalGaussianCopula cop6 = new ConditionalGaussianCopula(
                List.of("a"), List.of(m1), List.of("parent.p1"), List.of(m2), raw, 0.5
        );
        assertThat(cop6.childColumns()).containsExactly("a");
        assertThat(cop6.parentRefs()).containsExactly("parent.p1");
        double[][] copyMat = cop6.correlationMatrix();
        copyMat[0][0] = 999.0;
        assertThat(cop6.correlationMatrix()[0][0]).isCloseTo(1.0, within(1e-6));

        // sampleRow with null array, NaN/null entries, with and without parentEntitySeed
        SplittableRandom rng = new SplittableRandom(77L);
        assertThat(cop6.sampleRow(null, null, rng)[0]).isBetween(0.0, 100.0);
        assertThat(cop6.sampleRow(new Double[0], 123L, rng)[0]).isBetween(0.0, 100.0);
        assertThat(cop6.sampleRow(new Double[]{null}, 123L, rng)[0]).isBetween(0.0, 100.0);
        assertThat(cop6.sampleRow(new Double[]{Double.NaN}, null, rng)[0]).isBetween(0.0, 100.0);
        assertThat(cop6.sampleRow(new Double[]{150.0}, 123L, rng)[0]).isBetween(0.0, 100.0);

        // Student-t copula & out-of-range tailDegreesOfFreedom fallbacks
        ConditionalGaussianCopula studentT = new ConditionalGaussianCopula(
                List.of("a"), List.of(m1), List.of("parent.p1"), List.of(m2),
                new double[][]{{1.0, 0.7}, {0.7, 1.0}}, 0.0, 4.0);
        assertThat(studentT.sampleRow(new Double[]{140.0}, null, rng)[0]).isBetween(0.0, 100.0);

        for (Double invalidNu : Arrays.asList(Double.NaN, 1.5, 250.0)) {
            ConditionalGaussianCopula fallback = new ConditionalGaussianCopula(
                    List.of("a"), List.of(m1), List.of("parent.p1"), List.of(m2),
                    new double[][]{{1.0, 0.5}, {0.5, 1.0}}, 0.0, invalidNu);
            assertThat(fallback.sampleRow(new Double[]{100.0}, null, rng)[0]).isBetween(0.0, 100.0);
        }

        // > 30 parents bypasses bitmask cache (exercises direct computeFactor path)
        int manyParents = 31;
        List<String> pRefs = new ArrayList<>();
        List<ConditionalGaussianCopula.MarginalAdapter> pMargs = new ArrayList<>();
        Double[] pVals = new Double[manyParents];
        for (int i = 0; i < manyParents; i++) {
            pRefs.add("parent.p" + i);
            pMargs.add(m1);
            pVals[i] = 50.0 + (i % 10);
        }
        ConditionalGaussianCopula wide = new ConditionalGaussianCopula(
                List.of("a"), List.of(m1), pRefs, pMargs, MatrixMath.identity(manyParents + 1), 0.0, null);
        assertThat(wide.sampleRow(pVals, null, rng)[0]).isBetween(0.0, 100.0);

        // previewBivariateScatter (5-arg Gaussian, 6-arg Student-t, clamping count)
        List<ConditionalGaussianCopula.ScatterPoint> gPts =
                ConditionalGaussianCopula.previewBivariateScatter(n1, n2, 0.8, 5, 42L);
        assertThat(gPts).hasSize(20);
        assertThat(gPts).allSatisfy(pt -> {
            assertThat(pt.x()).isBetween(0.0, 100.0);
            assertThat(pt.y()).isBetween(0.0, 200.0);
        });

        List<ConditionalGaussianCopula.ScatterPoint> tPts =
                ConditionalGaussianCopula.previewBivariateScatter(n1, n2, -0.7, 500, 42L, 4.0);
        assertThat(tPts).hasSize(400);
        List<ConditionalGaussianCopula.ScatterPoint> gFallbackPts =
                ConditionalGaussianCopula.previewBivariateScatter(n1, n2, 0.5, 30, 42L, 250.0);
        assertThat(gFallbackPts).hasSize(30);
    }

    // ---------------------------------------------------------------------
    // MatrixMath
    // ---------------------------------------------------------------------

    @Test
    void matrixMathCoversDegenerateCholeskyJacobiRepairAndJitterFallbacks() {
        // Zero-diagonal PSD matrix exercises l[j][j] == 0.0 branch
        Optional<double[][]> zeroDiag = MatrixMath.cholesky(new double[][]{{0.0, 0.0}, {0.0, 1.0}}, 1e-8);
        assertThat(zeroDiag).isPresent();
        assertThat(zeroDiag.orElseThrow()[1][0]).isEqualTo(0.0);

        // Slightly negative diagonal within tol -> clamped to 0.0
        assertThat(MatrixMath.cholesky(new double[][]{{-1e-10}}, 1e-8)).isPresent();
        // NaN / Infinity rejected
        assertThat(MatrixMath.cholesky(new double[][]{{Double.NaN}}, 1e-8)).isEmpty();
        assertThat(MatrixMath.cholesky(new double[][]{{Double.POSITIVE_INFINITY}}, 1e-8)).isEmpty();

        // Jacobi eigen for 0x0 and 1x1
        assertThat(MatrixMath.jacobiEigen(new double[0][0]).eigenvalues()).isEmpty();
        assertThat(MatrixMath.jacobiEigen(new double[][]{{3.5}}).eigenvalues()).containsExactly(3.5);

        // nearestCorrelationMatrix 0x0, 1x1 unchanged & modified, and non-PSD repair
        assertThat(MatrixMath.nearestCorrelationMatrix(new double[0][0]).wasModified()).isFalse();
        assertThat(MatrixMath.nearestCorrelationMatrix(new double[][]{{1.0}}).wasModified()).isFalse();
        assertThat(MatrixMath.nearestCorrelationMatrix(new double[][]{{2.5}}).wasModified()).isTrue();

        double[][] nonPsd = {
                {1.0, 0.95, 0.95},
                {0.95, 1.0, -0.95},
                {0.95, -0.95, 1.0}
        };
        MatrixMath.RepairResult rep = MatrixMath.nearestCorrelationMatrix(nonPsd);
        assertThat(rep.wasModified()).isTrue();
        assertThat(MatrixMath.isPositiveSemiDefinite(rep.repaired())).isTrue();

        // Unrepaired non-PSD Schur complement triggers choleskyOrJitter incremental jitter loop
        double[][] badSchur = {
                {1.0, 0.0, 0.95},
                {0.0, 1.0, 0.95},
                {0.95, 0.95, 1.0}
        };
        MatrixMath.ConditionalGaussianFactor fJitter = MatrixMath.conditionalGaussian(
                badSchur, new int[]{0, 1}, new int[]{2});
        assertThat(fJitter.residualCholesky()).hasDimensions(2, 2);

        // Extreme unrepaired matrix exhausts jitter attempts and triggers projectPsd fallback
        double[][] extremeSchur = {
                {1.0, 0.0, 100.0},
                {0.0, 1.0, 100.0},
                {100.0, 100.0, 1.0}
        };
        MatrixMath.ConditionalGaussianFactor fProj = MatrixMath.conditionalGaussian(
                extremeSchur, new int[]{0, 1}, new int[]{2});
        assertThat(fProj.residualCholesky()).hasDimensions(2, 2);

        // m == 0 conditional Gaussian uses 2-arg record constructor
        MatrixMath.ConditionalGaussianFactor fNoParents = MatrixMath.conditionalGaussian(
                MatrixMath.identity(2), new int[]{0, 1}, new int[0]);
        assertThat(fNoParents.parentPrecision()).isEmpty();
    }

    // ---------------------------------------------------------------------
    // DistributionFitter
    // ---------------------------------------------------------------------

    @Test
    void distributionFitterCoversEdgeCasesParetoBetaDiscreteAndToSuggestedRule() {
        // Empty / null / non-finite / constant samples
        assertThat(DistributionFitter.fitFromSamples(null).recommendedDistribution()).isEqualTo("UNIFORM");
        assertThat(DistributionFitter.fitFromSamples(new double[0]).recommendedDistribution()).isEqualTo("UNIFORM");
        assertThat(DistributionFitter.fitFromSamples(new double[]{Double.NaN, Double.POSITIVE_INFINITY})
                .recommendedDistribution()).isEqualTo("UNIFORM");
        assertThat(DistributionFitter.fitFromSamples(new double[]{7.0, 7.0, 7.0, 7.0})
                .explanation()).contains("Constant value");

        // Zero-inflated hurdle samples (>= 15% zeros) and all-zeros
        double[] hurdle = new double[100];
        for (int i = 0; i < 30; i++) hurdle[i] = 0.0;
        for (int i = 30; i < 100; i++) hurdle[i] = 10.0 + (i - 30) * 2.0;
        DistributionFitter.FitResult hurdleFit = DistributionFitter.fitFromSamples(hurdle);
        assertThat(hurdleFit.distribution().zeroRate()).isCloseTo(0.30, within(0.01));

        // Exact Pareto quantiles -> selects PARETO
        ParetoDistribution paretoSrc = new ParetoDistribution(10.0, 10_000.0, 1.16, 0.0);
        List<EmpiricalQuantileDistribution.Quantile> paretoQs = new ArrayList<>();
        for (int i = 0; i <= 40; i++) {
            double p = i / 40.0;
            paretoQs.add(new EmpiricalQuantileDistribution.Quantile(p, paretoSrc.inverseCdfContinuous(p)));
        }
        DistributionFitter.FitResult paretoFit = DistributionFitter.fitFromQuantiles(paretoQs, 0.0);
        assertThat(paretoFit.recommendedDistribution()).isEqualTo("PARETO");

        // Exact Beta shapes: left-skewed, right-skewed, and U-shaped (bounded)
        for (double[] ab : new double[][]{{6.0, 1.5}, {1.5, 6.0}, {0.4, 0.4}}) {
            BetaDistribution betaSrc = new BetaDistribution(0.0, 100.0, ab[0], ab[1], 0.0);
            List<EmpiricalQuantileDistribution.Quantile> qs = new ArrayList<>();
            for (int i = 0; i <= 20; i++) {
                double p = i / 20.0;
                qs.add(new EmpiricalQuantileDistribution.Quantile(p, betaSrc.inverseCdfContinuous(p)));
            }
            DistributionFitter.FitResult bf = DistributionFitter.fitFromQuantiles(qs, 0.0);
            assertThat(bf.recommendedDistribution()).isIn("BETA", "LOG_NORMAL", "NORMAL", "EMPIRICAL");
        }

        // Quantiles with p10 == 0.0 and p90 == p50 edge cases
        DistributionFitter.FitResult zeroP10 = DistributionFitter.fitFromQuantiles(List.of(
                new EmpiricalQuantileDistribution.Quantile(0.0, 0.0),
                new EmpiricalQuantileDistribution.Quantile(0.10, 0.0),
                new EmpiricalQuantileDistribution.Quantile(0.50, 10.0),
                new EmpiricalQuantileDistribution.Quantile(0.90, 10.0),
                new EmpiricalQuantileDistribution.Quantile(1.0, 20.0)
        ), 0.0);
        assertThat(zeroP10.distribution()).isNotNull();

        // fitFromSamples(samples, discreteHint) edge cases
        assertThat(DistributionFitter.fitFromSamples(null, true).recommendedDistribution()).isEqualTo("UNIFORM");
        assertThat(DistributionFitter.fitFromSamples(new double[]{1, 2, 3}, true).recommendedDistribution()).isNotNull();
        assertThat(DistributionFitter.fitFromSamples(new double[]{Double.NaN, -1, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10}, true)).isNotNull();
        assertThat(DistributionFitter.fitFromSamples(new double[]{0, 50, 100, 150, 200, 250, 300, 350, 400, 450}, false)).isNotNull();

        SplittableRandom rng = new SplittableRandom(99L);
        PoissonDistribution poisSrc = new PoissonDistribution(0, 30, 4.0, 0.0);
        double[] poisSamples = new double[500];
        for (int i = 0; i < poisSamples.length; i++) poisSamples[i] = poisSrc.sample(rng);
        assertThat(DistributionFitter.fitFromSamples(poisSamples, true).recommendedDistribution()).isEqualTo("POISSON");

        NegativeBinomialDistribution nbSrc = new NegativeBinomialDistribution(0, 100, 6.0, 0.8, 0.0);
        double[] nbSamples = new double[500];
        for (int i = 0; i < nbSamples.length; i++) nbSamples[i] = nbSrc.sample(rng);
        assertThat(DistributionFitter.fitFromSamples(nbSamples, true).recommendedDistribution())
                .isEqualTo("NEGATIVE_BINOMIAL");

        // toSuggestedRule across ALL distribution switch arms
        List<DistributionFitter.FitResult> allFits = List.of(
                new DistributionFitter.FitResult("NORMAL", new NormalDistribution(0, 100, 50, 10, 0.1), 0.01, 99.0, "n"),
                new DistributionFitter.FitResult("LOG_NORMAL", new LogNormalDistribution(1, 1000, 0, Math.log(50), 0.7, 0.0), 0.01, 99.0, "ln"),
                new DistributionFitter.FitResult("BETA", new BetaDistribution(0, 100, 5, 2, 0.0), 0.01, 99.0, "b"),
                new DistributionFitter.FitResult("PARETO", paretoSrc, 0.01, 99.0, "pa"),
                new DistributionFitter.FitResult("POISSON", poisSrc, 0.01, 99.0, "po"),
                new DistributionFitter.FitResult("NEGATIVE_BINOMIAL", nbSrc, 0.01, 99.0, "nb"),
                new DistributionFitter.FitResult("EMPIRICAL", EmpiricalQuantileDistribution.fromSamples(hurdle), 0.0, 100.0, "emp"),
                new DistributionFitter.FitResult("UNIFORM", new UniformDistribution(0, 10, 0), 0.0, 100.0, "u")
        );
        for (DistributionFitter.FitResult fit : allFits) {
            ColumnRuleConfig suggested = DistributionFitter.toSuggestedRule(fit);
            assertThat(suggested.getDistribution()).isEqualTo(fit.recommendedDistribution());
            assertThat(suggested.getMin()).isNotNull();
            assertThat(suggested.getMax()).isNotNull();
        }
    }

    // ---------------------------------------------------------------------
    // TimeSeriesMath & SeasonalTemporalDistribution
    // ---------------------------------------------------------------------

    @Test
    void timeSeriesMathAndSeasonalTemporalDistributionCoverAllBranches() {
        // TimeSeriesMath.reflect edge cases
        assertThat(TimeSeriesMath.reflect(Double.NaN, 0, 10)).isEqualTo(0.0);
        assertThat(TimeSeriesMath.reflect(5.0, 10, 10)).isEqualTo(10.0);
        assertThat(TimeSeriesMath.reflect(5.0, 10, 0)).isEqualTo(5.0);
        assertThat(TimeSeriesMath.reflect(13.0, 0, 10)).isCloseTo(7.0, within(1e-9));
        assertThat(TimeSeriesMath.reflect(-3.0, 0, 10)).isCloseTo(3.0, within(1e-9));
        assertThat(TimeSeriesMath.reflect(27.0, 0, 10)).isCloseTo(7.0, within(1e-9));

        SplittableRandom rng = new SplittableRandom(11L);
        double rwStep = TimeSeriesMath.step(50.0, 10.0, 1.0, 1.0, 0.01, 2.0, 0.0, 100.0, rng);
        double arStep = TimeSeriesMath.step(50.0, 10.0, 0.7, 0.0, 0.0, 2.0, 0.0, 100.0, rng);
        assertThat(rwStep).isBetween(0.0, 100.0);
        assertThat(arStep).isBetween(0.0, 100.0);

        List<double[]> p1 = TimeSeriesMath.simulatePaths(0, 2, 50, 50, Double.NaN, 0.5, 0.0, 5.0, 0, 100, 42L);
        List<double[]> p2 = TimeSeriesMath.simulatePaths(10, 100, 150, 50, 1.0, -0.5, 0.01, 3.0, 100, 0, 42L);
        assertThat(p1).hasSize(1);
        assertThat(p1.getFirst()).hasSize(4);
        assertThat(p2).hasSize(6);
        assertThat(p2.getFirst()).hasSize(64);

        // SeasonalTemporalDistribution: all presets, swapped bounds, null config/ref, bad anomaly, zero weights
        LocalDate d1 = LocalDate.of(2025, 1, 1);
        LocalDate d2 = LocalDate.of(2025, 12, 31);
        for (String preset : List.of("CUSTOM", "BUSINESS_HOURS", "WEEKEND_HEAVY", "Q4_RETAIL", "GROWTH_TREND", "MONTH_END_SURGE", "UNKNOWN")) {
            SeasonalPatternConfig spc = new SeasonalPatternConfig();
            spc.setPreset(preset);
            SeasonalTemporalDistribution dist = SeasonalTemporalDistribution.create(d1, d2, spc, false, d1);
            assertThat(dist.start()).isEqualTo(d1);
            assertThat(dist.end()).isEqualTo(d2);
            assertThat(dist.sampleDateTime(rng).toLocalDate()).isBetween(d1, d2);
            assertThat(dist.previewBuckets(12)).hasSize(12);
        }

        // Swapped start/end, null config, null referenceDate
        SeasonalTemporalDistribution swapped = SeasonalTemporalDistribution.create(d2, d1, null, true, null);
        assertThat(swapped.start()).isEqualTo(d1);
        assertThat(swapped.end()).isEqualTo(d2);
        assertThat(swapped.cdf(null)).isEqualTo(0.5);
        assertThat(swapped.cdf(d1.minusDays(5))).isEqualTo(0.0);
        assertThat(swapped.cdf(d2.plusDays(5))).isEqualTo(1.0);
        assertThat(swapped.cdf(d1)).isBetween(0.0, 0.1);
        assertThat(swapped.cdf(LocalDate.of(2025, 6, 15))).isBetween(0.2, 0.8);

        // Single-day span
        SeasonalTemporalDistribution oneDay = SeasonalTemporalDistribution.create(d1, d1, null, false, d1);
        assertThat(oneDay.inverseCdfDate(0.5)).isEqualTo(d1);
        assertThat(oneDay.cdf(d1)).isEqualTo(0.5);

        // Zero-sum day & hour weights + malformed anomaly windows + bad weight overrides
        SeasonalPatternConfig zeroCfg = new SeasonalPatternConfig();
        zeroCfg.setDayOfWeekWeights(Arrays.asList(0.0, 0.0, 0.0, 0.0, 0.0, -1.0, null));
        zeroCfg.setHourOfDayWeights(Collections.nCopies(24, 0.0));
        zeroCfg.setMonthOfYearWeights(List.of(1.0)); // wrong length -> ignored
        zeroCfg.setTrendPerYear(Double.NaN);
        zeroCfg.setMonthEndBoost(Double.POSITIVE_INFINITY);
        zeroCfg.setAnomalyWindows(Arrays.asList(
                null,
                new SeasonalPatternConfig.AnomalyWindow("no-start", null, "2025-05-01", 2.0),
                new SeasonalPatternConfig.AnomalyWindow("no-end", "2025-05-01", null, 2.0),
                new SeasonalPatternConfig.AnomalyWindow("bad-date", "not-a-date", "2025-05-01", 2.0),
                new SeasonalPatternConfig.AnomalyWindow("swapped", "2025-05-10", "2025-05-01", 3.0)
        ));
        SeasonalTemporalDistribution zeroDist = SeasonalTemporalDistribution.create(d1, d2, zeroCfg, false, d1);
        assertThat(zeroDist.sampleDateTime(rng).toLocalDate()).isBetween(d1, d2);

        // > 100-year span exercises bucketed slots (4000 slots)
        LocalDate oldStart = LocalDate.of(1900, 1, 1);
        LocalDate farEnd = LocalDate.of(2150, 1, 1);
        SeasonalTemporalDistribution bucketed = SeasonalTemporalDistribution.create(oldStart, farEnd, null, false, d1);
        assertThat(bucketed.inverseCdfDate(0.5)).isBetween(oldStart, farEnd);
        assertThat(bucketed.inverseCdfDate(0.0)).isBetween(oldStart, farEnd);
        assertThat(bucketed.cdf(LocalDate.of(2025, 1, 1))).isBetween(0.3, 0.7);
        assertThat(bucketed.cdf(oldStart)).isBetween(0.0, 0.01);

        // hasAtLeastOneBusinessDay
        LocalDate sat = LocalDate.of(2026, 6, 13);
        LocalDate sun = LocalDate.of(2026, 6, 14);
        LocalDate mon = LocalDate.of(2026, 6, 15);
        assertThat(SeasonalTemporalDistribution.hasAtLeastOneBusinessDay(sat, sun)).isFalse();
        assertThat(SeasonalTemporalDistribution.hasAtLeastOneBusinessDay(sun, sat)).isFalse();
        assertThat(SeasonalTemporalDistribution.hasAtLeastOneBusinessDay(sat, mon)).isTrue();
        assertThat(SeasonalTemporalDistribution.hasAtLeastOneBusinessDay(mon, mon)).isTrue();
        assertThat(SeasonalTemporalDistribution.hasAtLeastOneBusinessDay(sun, sun)).isFalse();
    }

    // ---------------------------------------------------------------------
    // StatisticalFidelityMonitor, ColumnFidelityTrackers & RuleFidelityTrackers
    // ---------------------------------------------------------------------

    @Test
    void fidelityMonitorAndAllTrackersCoverReservoirOverflowLowSampleDriftAndRules() {
        // Record constructors & FidelitySummary.isEmpty()
        StatisticalFidelityMonitor.CorrelationFidelity cf9 =
                new StatisticalFidelityMonitor.CorrelationFidelity("t", "r", "a", "b", 50, 0.5, 0.48, 99.0, "PASS");
        assertThat(cf9.tailDegreesOfFreedom()).isNull();
        StatisticalFidelityMonitor.FidelitySummary fs4 =
                new StatisticalFidelityMonitor.FidelitySummary(null, null, null, null);
        assertThat(fs4.isEmpty()).isTrue();
        StatisticalFidelityMonitor.FidelitySummary fs6 =
                new StatisticalFidelityMonitor.FidelitySummary(95.0, List.of(), List.of(), List.of(), List.of(), List.of("diag"));
        assertThat(fs6.isEmpty()).isFalse();

        // estimateGaussianCorrelation edge cases
        assertThat(StatisticalFidelityMonitor.estimateGaussianCorrelation(new double[]{1, 2}, new double[]{1, 2}, 2)).isEqualTo(0.0);
        assertThat(StatisticalFidelityMonitor.estimateGaussianCorrelation(new double[]{5, 5, 5, 5}, new double[]{1, 2, 3, 4}, 4)).isEqualTo(0.0);
        assertThat(StatisticalFidelityMonitor.estimateGaussianCorrelation(new double[]{1, 2, 3, 4}, new double[]{5, 5, 5, 5}, 4)).isEqualTo(0.0);

        // toNumeric variants
        assertThat(StatisticalFidelityMonitor.toNumeric(null)).isNaN();
        assertThat(StatisticalFidelityMonitor.toNumeric("text")).isNaN();
        assertThat(StatisticalFidelityMonitor.toNumeric(LocalDate.of(2025, 1, 1))).isEqualTo(LocalDate.of(2025, 1, 1).toEpochDay());
        assertThat(StatisticalFidelityMonitor.toNumeric(LocalDateTime.of(2025, 1, 1, 12, 0)))
                .isCloseTo(LocalDate.of(2025, 1, 1).toEpochDay() + 0.5, within(1e-6));

        StatisticalFidelityMonitor mon = new StatisticalFidelityMonitor(123L);
        assertThat(mon.tracksTable("orders")).isFalse();

        // Ignored invalid registrations
        mon.registerCategorical("orders", "bad_cat", null);
        mon.registerCategorical("orders", "bad_cat2", Map.of());
        mon.registerSeasonal("orders", "bad_s1", "S", 10, 20, null);
        mon.registerSeasonal("orders", "bad_s2", "S", 10, 20, new double[]{1.0});
        mon.registerSeasonal("orders", "bad_s3", "S", 20, 10, new double[]{0.5, 0.5});
        mon.addRuleFidelity(null);

        // Static rule fidelities (PASS, DRIFT, INFO)
        mon.addRuleFidelity(new StatisticalFidelityMonitor.RuleFidelity("orders", "XOR_SPLIT", "xor", "t", "o", 100, 98.0, "PASS"));
        mon.addRuleFidelity(new StatisticalFidelityMonitor.RuleFidelity("orders", "XOR_SPLIT", "xor2", "t", "o", 100, 40.0, "DRIFT"));
        mon.addRuleFidelity(new StatisticalFidelityMonitor.RuleFidelity("orders", "LIFECYCLE", "lc", "t", "o", 100, null, "INFO"));

        // Column trackers: zero-inflated + WhatIfOverlay + reservoir overflow (> 2048) + LOW_SAMPLE + empty
        NormalDistribution ziNorm = new NormalDistribution(0, 100, 50, 10, 0.25);
        WhatIfOverlayDistribution wiDist = new WhatIfOverlayDistribution(new UniformDistribution(0, 100, 0), 0.1, 1.0, 0.05, 1.5, 2.0);
        mon.registerColumn("orders", "amt", ziNorm);
        mon.registerColumn("orders", "stressed", wiDist);
        mon.registerColumn("orders", "low_col", new UniformDistribution(0, 10, 0));
        mon.registerColumn("orders", "empty_col", new UniformDistribution(0, 10, 0));
        assertThat(mon.tracksTable("orders")).isTrue();

        // recordColumnValue edge cases: unknown table, non-finite, matching & non-matching col
        mon.recordColumnValue("unknown_tbl", "amt", 10.0);
        mon.recordColumnValue("orders", "amt", "not-a-number");
        mon.recordColumnValue("orders", "amt", 0.0);
        mon.recordColumnValue("orders", "stressed", 0.0);
        mon.recordColumnValue("orders", "stressed", 100.0);

        SplittableRandom rng = new SplittableRandom(55L);
        for (int i = 0; i < StatisticalFidelityMonitor.RESERVOIR_CAP + 120; i++) {
            mon.recordColumnValue("orders", "amt", ziNorm.sample(rng));
            mon.recordColumnValue("orders", "stressed", wiDist.sample(rng));
        }
        for (int i = 0; i < 10; i++) {
            mon.recordColumnValue("orders", "low_col", i);
        }

        // Pair trackers: 5-arg overload, Student-t pos/neg targetR, reservoir overflow, LOW_SAMPLE, empty
        mon.registerCorrelationPair("pairs_tbl", "r1", "x", "y", 0.7);
        mon.registerCorrelationPair("pairs_tbl", "r2", "x", "z", -0.6, 4.0);
        mon.registerCorrelationPair("pairs_tbl", "r_low", "lx", "ly", 0.5, 4.0);
        mon.registerCorrelationPair("pairs_tbl", "r_empty", "ex", "ey", 0.5, 1.0);
        assertThat(mon.tracksTable("pairs_tbl")).isTrue();
        for (int i = 0; i < StatisticalFidelityMonitor.RESERVOIR_CAP + 80; i++) {
            double x = rng.nextGaussian();
            mon.recordTableRow("pairs_tbl", Map.of("x", x, "y", x + 0.3 * rng.nextGaussian(), "z", -x + 0.3 * rng.nextGaussian()));
        }
        mon.recordTableRow("pairs_tbl", Map.of("x", Double.NaN, "y", 1.0));
        for (int i = 0; i < 10; i++) {
            mon.recordTableRow("pairs_tbl", Map.of("lx", (double) i, "ly", (double) i));
        }

        // Categorical trackers: zero-sum weights, > 256 distinct values (__OTHER__), LOW_SAMPLE, empty
        mon.registerCategorical("cat_tbl", "code", Map.of("A", 0.0, "B", 0.0));
        mon.registerCategorical("cat_tbl", "low_code", Map.of("X", 1.0));
        mon.registerCategorical("cat_tbl", "empty_code", Map.of("X", 1.0));
        assertThat(mon.tracksTable("cat_tbl")).isTrue();
        for (int i = 0; i < 270; i++) {
            mon.recordCategoricalAndSeasonal("cat_tbl", Map.of("code", "V" + i));
        }
        mon.recordCategoricalAndSeasonal("cat_tbl", Map.of("low_code", "X"));

        // Seasonal trackers: zero-sum probs, out-of-range days, LOW_SAMPLE, PASS/DRIFT, empty
        long epStart = LocalDate.of(2025, 1, 1).toEpochDay();
        long epEnd = LocalDate.of(2025, 1, 31).toEpochDay();
        mon.registerSeasonal("seas_tbl", "dt", "CUSTOM", epStart, epEnd, new double[]{0.0, 0.0, 0.0});
        mon.registerSeasonal("seas_tbl", "low_dt", "CUSTOM", epStart, epEnd, new double[]{0.5, 0.5});
        mon.registerSeasonal("seas_tbl", "empty_dt", "CUSTOM", epStart, epEnd, new double[]{0.5, 0.5});
        assertThat(mon.tracksTable("seas_tbl")).isTrue();
        mon.recordCategoricalAndSeasonal("seas_tbl", Map.of("dt", "not-a-date"));
        mon.recordCategoricalAndSeasonal("seas_tbl", Map.of("dt", LocalDate.of(2024, 1, 1)));
        mon.recordCategoricalAndSeasonal("seas_tbl", Map.of("dt", LocalDate.of(2026, 1, 1)));
        for (int i = 0; i < 50; i++) {
            mon.recordCategoricalAndSeasonal("seas_tbl", Map.of("dt", LocalDate.of(2025, 1, 1 + (i % 30))));
        }
        for (int i = 0; i < 5; i++) {
            mon.recordCategoricalAndSeasonal("seas_tbl", Map.of("low_dt", LocalDate.of(2025, 1, 5)));
        }

        // Rule trackers: NullGroup
        var ngEmpty = mon.registerNullGroup("t", "ng_empty", "50%", 0.5);
        ngEmpty.record(true, 1, 1, false); // totalCols < 2 ignored
        var ngLow = mon.registerNullGroup("t", "ng_low", "50%", 0.5);
        for (int i = 0; i < 5; i++) ngLow.record(true, 2, 2, false);
        var ngPartial = mon.registerNullGroup("t", "ng_partial", "50%", 0.5);
        ngPartial.record(true, 1, 2, false);
        var ngInv = mon.registerNullGroup("t", "ng_inv", "0%", 0.0);
        ngInv.record(false, 1, 2, true);
        var ngExtreme = mon.registerNullGroup("t", "ng_ext", "100%", 1.0);
        for (int i = 0; i < 25; i++) ngExtreme.record(true, 0, 2, false);

        // Rule trackers: TimeSeries (empty, LOW_SAMPLE, random walk zero-var, stationary zero-var, driftPctPerStep, driftPerStep)
        var tsEmpty = mon.registerTimeSeries("t", "ts_empty", 0.8, 0.0, 0.0);
        tsEmpty.recordCommitted("p1", Double.NaN, 10.0);
        var tsLow = mon.registerTimeSeries("t", "ts_low", 1.0, 0.0, 0.05);
        for (int i = 0; i < 5; i++) tsLow.recordCommitted("p1", 10.0, 10.0);
        var tsPctNeg = mon.registerTimeSeries("t", "ts_pct_neg", 0.8, 0.0, -0.02);
        for (int i = 0; i < 25; i++) tsPctNeg.recordCommitted("p1", 10.0, 10.0);
        var tsAddNeg = mon.registerTimeSeries("t", "ts_add_neg", 0.85, -1.5, 0.0);
        for (int i = 0; i < 30; i++) tsAddNeg.recordCommitted("p1", 100.0 - i * 1.5, 50.0);

        // Rule trackers: CategoricalDep (empty, LOW_SAMPLE, >64 values __OTHER__, >64 buckets cap)
        Map<String, Map<String, Double>> bigCpt = new LinkedHashMap<>();
        for (int b = 0; b < 70; b++) bigCpt.put("K" + b, Map.of("V0", 1.0));
        var cdEmpty = mon.registerCategoricalDep("t", "cd_empty", "a->b", bigCpt);
        cdEmpty.record(null, "V0");
        cdEmpty.record("K0", null);
        cdEmpty.record("UNKNOWN", "V0");
        var cdBig = mon.registerCategoricalDep("t", "cd_big", "a->b", bigCpt);
        for (int b = 0; b < 68; b++) cdBig.record("K" + b, "V0");
        for (int v = 0; v < 70; v++) cdBig.record("K0", "VAL_" + v);
        var cdLow = mon.registerCategoricalDep("t", "cd_low", "a->b", Map.of("K0", Map.of("A", 1.0)));
        cdLow.record("K0", "A");

        // Rule trackers: CountCurve (empty, n=1, reservoir overflow > 2048)
        mon.registerCountCurve("t", "cc_empty", "P(4)", new PoissonDistribution(0, 20, 4, 0));
        var ccOne = mon.registerCountCurve("t", "cc_one", "P(4)", new PoissonDistribution(0, 20, 4, 0));
        ccOne.record(0);
        var ccFull = mon.registerCountCurve("t", "cc_full", "P(4)", new PoissonDistribution(0, 20, 4, 0));
        for (int i = 0; i < StatisticalFidelityMonitor.RESERVOIR_CAP + 50; i++) ccFull.record(i % 10);

        // Rule trackers: DayLag (empty, LOW_SAMPLE, reservoir overflow > 2048)
        mon.registerDayLag("t", "dl_empty", 1, 10, "UNIFORM", null, null);
        var dlLow = mon.registerDayLag("t", "dl_low", 1, 10, "EXPONENTIAL", 3.0, null);
        dlLow.record(2);
        var dlFull = mon.registerDayLag("t", "dl_full", 1, 10, "LOG_NORMAL", 3.0, 8.0);
        for (int i = 0; i < StatisticalFidelityMonitor.RESERVOIR_CAP + 50; i++) dlFull.record(1 + (i % 10));

        // Retry diagnostics
        mon.recordRowAttempts("orders", 0);
        for (int i = 0; i < 25; i++) mon.recordRowAttempts("orders", i < 5 ? 3 : 1);

        StatisticalFidelityMonitor.FidelitySummary summary = mon.summarize();
        assertThat(summary.isEmpty()).isFalse();
        assertThat(summary.overallScorePct()).isNotNull();
        assertThat(summary.columnCurves()).hasSize(3);
        assertThat(summary.correlations()).hasSize(3);
        assertThat(summary.categoricals()).hasSize(2);
        assertThat(summary.seasonals()).hasSize(2);
        assertThat(summary.rules()).isNotEmpty();
        assertThat(summary.diagnostics()).hasSize(1);
    }

    // ---------------------------------------------------------------------
    // Distributions, DistributionFactory, GammaMath, NormalMath & DifferentialPrivacy
    // ---------------------------------------------------------------------

    @Test
    void distributionsFactoryMathAndDifferentialPrivacyCoverEdgeBranches() {
        SplittableRandom rng = new SplittableRandom(7L);

        // NormalMath & GammaMath edges
        assertThat(NormalMath.pdf(0.0)).isCloseTo(NormalMath.INV_SQRT_2PI, within(1e-12));
        assertThat(NormalMath.erf(Double.NaN)).isNaN();
        assertThat(NormalMath.erf(9.0)).isEqualTo(1.0);
        assertThat(NormalMath.erf(-9.0)).isEqualTo(-1.0);
        assertThat(NormalMath.cdf(Double.NaN)).isEqualTo(0.5);
        assertThat(NormalMath.inverseCdf(Double.NaN)).isEqualTo(0.0);

        assertThat(GammaMath.regularizedIncompleteBeta(Double.NaN, 2, 2)).isNaN();
        assertThat(GammaMath.regularizedIncompleteBeta(0.5, 0, 2)).isNaN();
        assertThat(GammaMath.regularizedIncompleteBeta(0.5, 2, 0)).isNaN();
        assertThat(GammaMath.regularizedIncompleteBeta(-0.1, 2, 2)).isEqualTo(0.0);
        assertThat(GammaMath.regularizedIncompleteBeta(1.1, 2, 2)).isEqualTo(1.0);
        assertThat(GammaMath.studentTCdf(1.0, 250.0)).isCloseTo(NormalMath.cdf(1.0), within(1e-9));
        assertThat(GammaMath.studentTInverseCdf(0.8, 250.0)).isCloseTo(NormalMath.inverseCdf(0.8), within(1e-9));
        assertThat(GammaMath.sampleGamma(0.0, 1.0, rng)).isEqualTo(0.0);
        assertThat(GammaMath.sampleGamma(1.0, 0.0, rng)).isEqualTo(0.0);
        assertThat(GammaMath.sampleGamma(0.35, 2.0, rng)).isPositive();

        // DifferentialPrivacy edge cases
        assertThatThrownBy(() -> DifferentialPrivacy.laplaceNoise(-1.0, 1.0, rng)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DifferentialPrivacy.laplaceNoise(Double.NaN, 1.0, rng)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DifferentialPrivacy.laplaceNoise(1.0, 0.0, rng)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DifferentialPrivacy.laplaceNoise(1.0, Double.NaN, rng)).isInstanceOf(IllegalArgumentException.class);
        assertThat(DifferentialPrivacy.laplaceNoise(0.0, 1.0, rng)).isEqualTo(0.0);

        Map<String, Long> hist = new LinkedHashMap<>();
        hist.put("COMMON", 50L);
        hist.put("RARE1", 2L);
        hist.put("RARE2", 3L);
        hist.put("NULL_VAL", null);
        assertThat(DifferentialPrivacy.privatizeHistogram(hist, 2.0, 5, "OTHER", rng)).containsKey("COMMON");
        assertThat(DifferentialPrivacy.privatizeHistogram(hist, 2.0, 5, "  ", rng)).doesNotContainKey("  ");
        assertThat(DifferentialPrivacy.privatizeHistogram(hist, 2.0, 5, null, rng)).doesNotContainKey("OTHER");

        assertThat(DifferentialPrivacy.privatizeQuantiles(new double[0], 1.0, 1.0, 0, 10, rng)).isEmpty();
        assertThatThrownBy(() -> DifferentialPrivacy.privatizeQuantiles(new double[]{1, 2}, 1.0, 0.0, 0, 10, rng))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DifferentialPrivacy.privatizeQuantiles(new double[]{1, 2}, 1.0, Double.NaN, 0, 10, rng))
                .isInstanceOf(IllegalArgumentException.class);

        // EmpiricalQuantileDistribution interpolation between breakpoints & edge cases
        EmpiricalQuantileDistribution emp = new EmpiricalQuantileDistribution(0, 100, Arrays.asList(
                null,
                new EmpiricalQuantileDistribution.Quantile(Double.NaN, 5),
                new EmpiricalQuantileDistribution.Quantile(0.2, 40),
                new EmpiricalQuantileDistribution.Quantile(0.5, 20), // clamped up to 40 (non-decreasing)
                new EmpiricalQuantileDistribution.Quantile(0.8, 80)
        ), 0.0);
        assertThat(emp.cdfContinuous(60.0)).isCloseTo(0.65, within(1e-6)); // strictly between 40 and 80
        assertThat(emp.cdfContinuous(40.0)).isCloseTo(0.35, within(1e-6)); // flat plateau midpoint
        assertThat(EmpiricalQuantileDistribution.fromSamples(null).min()).isEqualTo(0.0);
        assertThat(EmpiricalQuantileDistribution.fromSamples(new double[]{Double.NaN}).max()).isEqualTo(1.0);
        assertThat(EmpiricalQuantileDistribution.percentileSorted(new double[0], 0.5)).isNaN();
        assertThat(EmpiricalQuantileDistribution.percentileSorted(new double[]{42.0}, 0.5)).isEqualTo(42.0);
        EmpiricalQuantileDistribution degEmp = new EmpiricalQuantileDistribution(5, 5, List.of(), 0);
        assertThat(degEmp.cdfContinuous(4)).isEqualTo(0.0);
        assertThat(degEmp.cdfContinuous(5)).isEqualTo(1.0);
        assertThat(degEmp.inverseCdfContinuous(0.5)).isEqualTo(5.0);
        assertThat(degEmp.previewDensity(10)).hasSize(1);

        // Individual distribution edge cases & names
        PoissonDistribution pSmall = new PoissonDistribution(2, 10, -1, 0);
        assertThat(pSmall.name()).isEqualTo("POISSON");
        assertThat(pSmall.cdfContinuous(1)).isEqualTo(0.0);
        assertThat(pSmall.cdfContinuous(11)).isEqualTo(1.0);
        PoissonDistribution pBig = new PoissonDistribution(0, 6000, 600, 0);
        assertThat(pBig.inverseCdfContinuous(0.5)).isBetween(0.0, 6000.0);

        NegativeBinomialDistribution nbSmall = new NegativeBinomialDistribution(2, 10, -1, 0.01, 0);
        assertThat(nbSmall.name()).isEqualTo("NEGATIVE_BINOMIAL");
        assertThat(nbSmall.cdfContinuous(1)).isEqualTo(0.0);
        assertThat(nbSmall.cdfContinuous(11)).isEqualTo(1.0);
        NegativeBinomialDistribution nbBig = new NegativeBinomialDistribution(0, 6000, 50, 2.0, 0);
        assertThat(nbBig.inverseCdfContinuous(0.5)).isBetween(0.0, 6000.0);

        LogNormalDistribution lnDeg = new LogNormalDistribution(10, 20, 25, 0.0, -1.0, 0.0);
        assertThat(lnDeg.muLog()).isEqualTo(0.0);
        assertThat(lnDeg.cdfContinuous(15)).isCloseTo(0.5, within(1e-6));
        assertThat(lnDeg.inverseCdfContinuous(0.5)).isCloseTo(15.0, within(1e-6));
        LogNormalDistribution lnConst = new LogNormalDistribution(5, 5, 0, 1.0, 0.5, 0.0);
        assertThat(lnConst.cdfContinuous(4)).isEqualTo(0.0);
        assertThat(lnConst.cdfContinuous(5)).isEqualTo(1.0);

        ParetoDistribution parDeg = new ParetoDistribution(5, 5, -1.0, 0.0);
        assertThat(parDeg.name()).isEqualTo("PARETO");
        assertThat(parDeg.cdfContinuous(4)).isEqualTo(0.0);
        assertThat(parDeg.cdfContinuous(5)).isEqualTo(1.0);
        assertThat(parDeg.inverseCdfContinuous(0.5)).isEqualTo(5.0);

        BetaDistribution betaDeg = new BetaDistribution(5, 5, -1, -1, 0);
        assertThat(betaDeg.name()).isEqualTo("BETA");
        assertThat(betaDeg.cdfContinuous(4)).isEqualTo(0.0);
        assertThat(betaDeg.cdfContinuous(5)).isEqualTo(1.0);
        BetaDistribution betaNorm = new BetaDistribution(0, 100, 2, 5, 0);
        assertThat(betaNorm.inverseCdfContinuous(0.0)).isEqualTo(0.0);
        assertThat(betaNorm.inverseCdfContinuous(1.0)).isEqualTo(100.0);

        // WhatIfOverlayDistribution: outlierRate == 0, negative center, NaN params, degenerate base
        WhatIfOverlayDistribution wiNoOut = new WhatIfOverlayDistribution(
                new UniformDistribution(-100, 0, 0), Double.NaN, Double.NaN, Double.NaN, 2.0, 3.0);
        assertThat(wiNoOut.inverseCdfContinuous(0.5)).isCloseTo(-50.0, within(1e-6));
        assertThat(wiNoOut.cdfContinuous(-50.0)).isCloseTo(0.5, within(1e-6));
        WhatIfOverlayDistribution wiDeg = new WhatIfOverlayDistribution(new UniformDistribution(5, 5, 0), 0.1, 1.0, 0.1, 2.0, 3.0);
        assertThat(wiDeg.cdfContinuous(4)).isEqualTo(0.0);
        assertThat(wiDeg.cdfContinuous(5)).isEqualTo(1.0);
        WhatIfOverlayDistribution wiWithOut = new WhatIfOverlayDistribution(new UniformDistribution(0, 100, 0), 0.0, 1.0, 0.1, 1.5, 1.8);
        assertThat(wiWithOut.cdfContinuous(50.0)).isBetween(0.0, 1.0);
        assertThat(wiWithOut.cdfContinuous(82.0)).isBetween(0.0, 1.0);
        assertThat(wiWithOut.cdfContinuous(95.0)).isBetween(0.0, 1.0);

        // DistributionFactory branches
        ColumnRuleConfig overlayRule = new ColumnRuleConfig();
        overlayRule.setDistribution("UNIFORM");
        overlayRule.setZeroRate(0.15);
        ColumnRuleConfig.WhatIfOverlay ov = new ColumnRuleConfig.WhatIfOverlay();
        ov.setEnabled(true);
        ov.setShiftPct(0.0);
        ov.setSpreadMultiplier(1.0);
        ov.setOutlierRate(0.05);
        ov.setOutlierMinMultiplier(3.0);
        ov.setOutlierMaxMultiplier(6.0);
        overlayRule.setWhatIf(ov);
        assertThat(DistributionFactory.isStatisticalNumericCurve(overlayRule)).isTrue();
        assertThat(DistributionFactory.fromRule(overlayRule, 0, 100)).isInstanceOf(WhatIfOverlayDistribution.class);

        ov.setEnabled(false);
        assertThat(DistributionFactory.isStatisticalNumericCurve(overlayRule)).isTrue(); // zeroRate > 0
        overlayRule.setZeroRate(0.0);
        assertThat(DistributionFactory.isStatisticalNumericCurve(overlayRule)).isFalse();

        // resolveEffectiveNumericBounds with check tightening, quantile fallback, inverted bounds
        TableDef chkTable = new TableDef(
                TableId.of("t"),
                List.of(ColumnDef.builder("x", LogicalType.DECIMAL).build()),
                List.of(), List.of(), List.of(),
                List.of(new CheckConstraintDef("ck", "x BETWEEN 10 AND 50", "x", List.of(), BigDecimal.TEN, BigDecimal.valueOf(50)))
        );
        ColumnRuleConfig wideRule = new ColumnRuleConfig();
        wideRule.setMin(BigDecimal.ZERO);
        wideRule.setMax(BigDecimal.valueOf(100));
        assertThat(DistributionFactory.resolveEffectiveNumericBounds(chkTable, chkTable.columns().getFirst(), wideRule))
                .containsExactly(10.0, 50.0);

        ColumnRuleConfig qRule = new ColumnRuleConfig();
        qRule.setQuantiles(Arrays.asList(
                null,
                new ColumnRuleConfig.QuantilePoint(0.0, 5.0),
                new ColumnRuleConfig.QuantilePoint(1.0, 25.0)
        ));
        assertThat(DistributionFactory.resolveEffectiveNumericBounds(null, null, qRule)).containsExactly(5.0, 25.0);

        // Day-gap helpers & count distribution builders
        assertThat(DistributionFactory.sampleDayGap(5, 5, "EXPONENTIAL", null, null, rng)).isEqualTo(5);
        assertThat(DistributionFactory.sampleDayGap(0, 30, "EXPONENTIAL", 4.0, null, rng)).isBetween(0, 30);
        assertThat(DistributionFactory.sampleDayGap(0, 30, "EXPONENTIAL", null, null, rng)).isBetween(0, 30);
        assertThat(DistributionFactory.sampleDayGap(0, 30, "LOG_NORMAL", 5.0, 20.0, rng)).isBetween(0, 30);
        assertThat(DistributionFactory.dayGapCdfMid(-1, 0, 10, "EXPONENTIAL", 2.0, null)).isEqualTo(0.0);
        assertThat(DistributionFactory.dayGapCdfMid(11, 0, 10, "EXPONENTIAL", 2.0, null)).isEqualTo(1.0);
        assertThat(DistributionFactory.dayGapCdfMid(5, 5, 5, "EXPONENTIAL", null, null)).isEqualTo(0.5);
        assertThat(DistributionFactory.dayGapCdfMid(3, 0, 10, "EXPONENTIAL", null, null)).isBetween(0.0, 1.0);
        assertThat(DistributionFactory.dayGapCdfMid(3, 0, 10, "NORMAL", 5.0, 8.0)).isBetween(0.0, 1.0);
        assertThat(DistributionFactory.dayGapTargetQuantiles(5, 5, "EXPONENTIAL", null, null)).containsExactly(5.0, 5.0);
        assertThat(DistributionFactory.dayGapTargetQuantiles(0, 30, "EXPONENTIAL", 4.0, null)).hasSize(2);
        assertThat(DistributionFactory.dayGapTargetQuantiles(0, 30, "EXPONENTIAL", null, null)).hasSize(2);
        assertThat(DistributionFactory.dayGapTargetQuantiles(0, 30, "NORMAL", 15.0, 25.0)).hasSize(2);

        assertThat(DistributionFactory.buildCountDistribution(5, 5, "POISSON", 2.0, null)).isNull();
        assertThat(DistributionFactory.buildCountDistribution(0, 10, "UNIFORM", 2.0, null)).isNull();
        assertThat(DistributionFactory.buildCountDistribution(0, 10, "POISSON", null, null)).isInstanceOf(PoissonDistribution.class);
        assertThat(DistributionFactory.buildCountDistribution(0, 10, "NEGATIVE_BINOMIAL", 3.0, null))
                .isInstanceOf(NegativeBinomialDistribution.class);

        // Parameter inference branches for Normal, LogNormal, Poisson, NegBin, Beta, Pareto
        ColumnRuleConfig normP90Only = new ColumnRuleConfig();
        normP90Only.setDistribution("NORMAL");
        normP90Only.setP90(BigDecimal.valueOf(80));
        assertThat(DistributionFactory.fromRule(normP90Only, 0, 100)).isInstanceOf(NormalDistribution.class);

        ColumnRuleConfig normP10Only = new ColumnRuleConfig();
        normP10Only.setDistribution("NORMAL");
        normP10Only.setP10(BigDecimal.valueOf(20));
        assertThat(DistributionFactory.fromRule(normP10Only, 0, 100)).isInstanceOf(NormalDistribution.class);

        ColumnRuleConfig lnP10Only = new ColumnRuleConfig();
        lnP10Only.setDistribution("LOG_NORMAL");
        lnP10Only.setMedian(BigDecimal.valueOf(50));
        lnP10Only.setP10(BigDecimal.valueOf(10));
        assertThat(DistributionFactory.fromRule(lnP10Only, 0, 200)).isInstanceOf(LogNormalDistribution.class);

        ColumnRuleConfig lnMeanStd = new ColumnRuleConfig();
        lnMeanStd.setDistribution("LOG_NORMAL");
        lnMeanStd.setMean(BigDecimal.valueOf(50));
        lnMeanStd.setStdDev(BigDecimal.valueOf(25));
        assertThat(DistributionFactory.fromRule(lnMeanStd, -10, 200)).isInstanceOf(LogNormalDistribution.class);

        ColumnRuleConfig poisMed = new ColumnRuleConfig();
        poisMed.setDistribution("POISSON");
        poisMed.setMedian(BigDecimal.valueOf(3));
        assertThat(DistributionFactory.fromRule(poisMed, 0, 20)).isInstanceOf(PoissonDistribution.class);

        ColumnRuleConfig nbStd = new ColumnRuleConfig();
        nbStd.setDistribution("NEGATIVE_BINOMIAL");
        nbStd.setMedian(BigDecimal.valueOf(4));
        nbStd.setStdDev(BigDecimal.valueOf(6));
        assertThat(DistributionFactory.fromRule(nbStd, 0, 50)).isInstanceOf(NegativeBinomialDistribution.class);

        ColumnRuleConfig betaMedOnly = new ColumnRuleConfig();
        betaMedOnly.setDistribution("BETA");
        betaMedOnly.setMedian(BigDecimal.valueOf(70));
        assertThat(DistributionFactory.fromRule(betaMedOnly, 0, 100)).isInstanceOf(BetaDistribution.class);

        ColumnRuleConfig betaMeanStd = new ColumnRuleConfig();
        betaMeanStd.setDistribution("BETA");
        betaMeanStd.setMean(BigDecimal.valueOf(70));
        betaMeanStd.setStdDev(BigDecimal.valueOf(10));
        assertThat(DistributionFactory.fromRule(betaMeanStd, 0, 100)).isInstanceOf(BetaDistribution.class);

        ColumnRuleConfig paretoDef = new ColumnRuleConfig();
        paretoDef.setDistribution("PARETO");
        assertThat(DistributionFactory.fromRule(paretoDef, 1, 1000)).isInstanceOf(ParetoDistribution.class);
    }

    // ---------------------------------------------------------------------
    // Planner: GenerationPlan, DependencyPlanner, SubsetGraphPlanner, CompositeKey
    // ---------------------------------------------------------------------

    @Test
    void plannerExecutionWavesDependencyPlannerSubsetGraphAndCompositeKey() {
        TableId rootAId = TableId.of("app", "root_a");
        TableId rootBId = TableId.of("app", "root_b");
        TableId polyRootId = TableId.of("app", "poly_root");
        TableId midId = TableId.of("app", "mid");
        TableId leafId = TableId.of("app", "leaf");
        TableId missingExt = TableId.of("app", "external_missing");

        TableDef rootA = new TableDef(rootAId, List.of(ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of());
        TableDef rootB = new TableDef(rootBId, List.of(ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of());
        TableDef polyRoot = new TableDef(polyRootId, List.of(ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of());
        TableDef mid = new TableDef(
                midId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("a_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("b_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("parent_mid_id", LogicalType.BIGINT).nullable(true).build(),
                        ColumnDef.builder("ext_id", LogicalType.BIGINT).nullable(true).build()
                ),
                List.of("id"),
                List.of(),
                List.of(
                        new ForeignKeyDef("fk_mid_a1", midId, List.of("a_id"), rootAId, List.of("id"), false),
                        new ForeignKeyDef("fk_mid_a2", midId, List.of("a_id"), rootAId, List.of("id"), false), // duplicate pair edge
                        new ForeignKeyDef("fk_mid_b", midId, List.of("b_id"), rootBId, List.of("id"), false),
                        new ForeignKeyDef("fk_mid_self", midId, List.of("parent_mid_id"), midId, List.of("id"), false),
                        new ForeignKeyDef("fk_mid_ext", midId, List.of("ext_id"), missingExt, List.of("id"), false) // absent target
                ),
                List.of()
        );
        TableDef leaf = new TableDef(
                leafId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("mid_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("poly_type", LogicalType.STRING).nullable(false).build(),
                        ColumnDef.builder("poly_id", LogicalType.BIGINT).nullable(false).build()
                ),
                List.of("id"),
                List.of(),
                List.of(new ForeignKeyDef("fk_leaf_mid", leafId, List.of("mid_id"), midId, List.of("id"), false)),
                List.of()
        );

        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(rootA, rootB, polyRoot, mid, leaf));

        // 1. DependencyPlanner + GenerationPlan.executionWaves() + TableModes + Polymorphic subset + includeChildTables
        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(50);
        cfg.setSubsetTables(List.of("app.mid", "app.mid")); // duplicate subset entry
        cfg.setIncludeChildTables(true);

        TableConfig leafTc = new TableConfig();
        leafTc.setMode(TableMode.EXISTING_DB);
        TableConfig.PolymorphicForeignKeyConfig pfk = new TableConfig.PolymorphicForeignKeyConfig();
        pfk.setDiscriminatorColumn("poly_type");
        pfk.setTargetColumn("poly_id");
        pfk.setTargets(Map.of(
                "A", new TableConfig.PolymorphicTarget("app.root_a", "id"),
                "P", new TableConfig.PolymorphicTarget("app.poly_root", "id")
        ));
        leafTc.setPolymorphicForeignKeys(List.of(pfk));
        cfg.getTables().put("app.leaf", leafTc);

        TableConfig rootBTc = new TableConfig();
        rootBTc.setMode(TableMode.SEED_FILE);
        cfg.getTables().put("app.root_b", rootBTc);

        // enrichWithLogicalForeignKeys null / missing table edges
        assertThat(DependencyPlanner.enrichWithLogicalForeignKeys(schema, null)).isSameAs(schema);
        ProjectConfig.LogicalForeignKeyConfig badLfk = new ProjectConfig.LogicalForeignKeyConfig();
        badLfk.setSourceTable("app.leaf");
        badLfk.setTargetTable("app.does_not_exist");
        cfg.setLogicalForeignKeys(List.of(badLfk));

        DependencyPlanner planner = new DependencyPlanner();
        GenerationPlan plan = planner.plan(schema, cfg);
        assertThat(plan.insertOrder()).hasSize(5);
        assertThat(plan.insertOrder().stream().filter(tp -> tp.table().id().equals(leafId)).findFirst().orElseThrow().targetRows())
                .isEqualTo(0);
        assertThat(plan.insertOrder().stream().filter(tp -> tp.table().id().equals(rootBId)).findFirst().orElseThrow().targetRows())
                .isEqualTo(0);

        List<List<TablePlan>> waves = plan.executionWaves();
        assertThat(waves).hasSize(3);
        assertThat(waves.get(0)).extracting(tp -> tp.table().id()).containsExactlyInAnyOrder(rootAId, rootBId, polyRootId);
        assertThat(waves.get(1)).extracting(tp -> tp.table().id()).containsExactly(midId);
        assertThat(waves.get(2)).extracting(tp -> tp.table().id()).containsExactly(leafId);

        assertThat(new GenerationPlan(List.of(), List.of(), List.of()).executionWaves()).isEmpty();

        // 2. Cycle with TWO nullable FKs from A -> B so stillHasOtherEdge is true on pass 1 and false on pass 2
        TableId cycAId = TableId.of("app", "cyc_a");
        TableId cycBId = TableId.of("app", "cyc_b");
        TableDef cycA = new TableDef(
                cycAId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("b1", LogicalType.BIGINT).nullable(true).build(),
                        ColumnDef.builder("b2", LogicalType.BIGINT).nullable(true).build()
                ),
                List.of("id"), List.of(),
                List.of(
                        new ForeignKeyDef("fk_a_b1", cycAId, List.of("b1"), cycBId, List.of("id"), false),
                        new ForeignKeyDef("fk_a_b2", cycAId, List.of("b2"), cycBId, List.of("id"), false)
                ),
                List.of()
        );
        TableDef cycB = new TableDef(
                cycBId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("a_id", LogicalType.BIGINT).nullable(false).build()
                ),
                List.of("id"), List.of(),
                List.of(new ForeignKeyDef("fk_b_a", cycBId, List.of("a_id"), cycAId, List.of("id"), false)),
                List.of()
        );
        GenerationPlan cycPlan = planner.plan(new SchemaModel(DialectType.POSTGRESQL, List.of(cycA, cycB)), new ProjectConfig());
        assertThat(cycPlan.deferredCycleUpdates()).hasSize(2);

        // 3. SubsetGraphPlanner validation, datasource filtering, modes & traversal flags
        assertThatThrownBy(() -> SubsetGraphPlanner.plan(schema, cfg, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SubsetGraphPlanner.plan(schema, cfg, new SubsetConfig(), null))
                .isInstanceOf(IllegalArgumentException.class);
        SubsetConfig unknownAnchor = new SubsetConfig();
        unknownAnchor.setAnchorTable("app.missing");
        assertThatThrownBy(() -> SubsetGraphPlanner.plan(schema, cfg, unknownAnchor, null))
                .isInstanceOf(IllegalArgumentException.class);

        // Multi-datasource filtering
        SchemaModel multiDs = SchemaModel.merge(DialectType.POSTGRESQL, Map.of(
                "ds1", schema,
                "ds2", new SchemaModel(DialectType.MYSQL, List.of(rootA))
        ));
        SubsetConfig sc = new SubsetConfig();
        sc.setAnchorTable("mid");
        sc.setMode(SubsetConfig.SampleMode.ROW_COUNT);
        sc.setRowCount(25);
        sc.setWhereClause("id > 0");
        sc.setExcludedTables(List.of("mid", "unknown_excl")); // anchor cannot be excluded
        sc.setFullCopyTables(List.of("root_b", "unknown_fc"));
        sc.setIncludeDownward(true);
        sc.setIncludeUpward(true);
        sc.setIncludeSelfRefAncestors(true);

        SubsetGraphPlanner.StaticSubsetPlan subPlan = SubsetGraphPlanner.plan(multiDs, null, sc, "ds1");
        assertThat(subPlan.anchorTable()).isEqualTo("ds1::app.mid");
        assertThat(subPlan.hasSelfReferences()).isTrue();
        assertThat(subPlan.tables()).allSatisfy(pt -> assertThat(pt.table()).startsWith("ds1::"));

        // includeUpward=false, includeSelfRefAncestors=true, WHERE_ONLY with maxAnchorRows=0
        SubsetConfig scWhere = new SubsetConfig();
        scWhere.setAnchorTable("mid");
        scWhere.setMode(SubsetConfig.SampleMode.WHERE_ONLY);
        scWhere.setMaxAnchorRows(0);
        scWhere.setIncludeDownward(false);
        scWhere.setIncludeUpward(false);
        scWhere.setIncludeSelfRefAncestors(true);
        SubsetGraphPlanner.StaticSubsetPlan selfOnly = SubsetGraphPlanner.plan(schema, null, scWhere, null);
        assertThat(selfOnly.hasSelfReferences()).isTrue();
        assertThat(selfOnly.tables()).hasSize(1);

        // PERCENT with whereClause and includeUpward=false, includeSelfRefAncestors=false
        SubsetConfig scPct = new SubsetConfig();
        scPct.setAnchorTable("mid");
        scPct.setMode(SubsetConfig.SampleMode.PERCENT);
        scPct.setWhereClause("a_id > 10");
        scPct.setIncludeDownward(false);
        scPct.setIncludeUpward(false);
        scPct.setIncludeSelfRefAncestors(false);
        SubsetGraphPlanner.StaticSubsetPlan pctPlan = SubsetGraphPlanner.plan(schema, null, scPct, null);
        assertThat(pctPlan.hasSelfReferences()).isFalse();
        assertThat(pctPlan.tables().getFirst().reason()).contains("filtered");

        assertThat(SubsetGraphPlanner.findTable(schema.allTables(), null)).isNull();
        assertThat(SubsetGraphPlanner.findTable(schema.allTables(), "  ")).isNull();

        // 4. CompositeKey equals branch check
        CompositeKey k1 = CompositeKey.of(List.of(1, "A"));
        CompositeKey k2 = CompositeKey.of(List.of(1L, " A "));
        CompositeKey k3 = CompositeKey.of(List.of(2L, "B"));
        assertThat(k1).isEqualTo(k2).isNotEqualTo(k3).isNotEqualTo("other");
    }
}
