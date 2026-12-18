package dev.sdg.core.stats;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.SeasonalPatternConfig;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.*;

class StatisticalModelingTest {

    @Test
    void normalMathCdfAndInverseRoundTrip() {
        double[] ps = {1e-5, 0.001, 0.01, 0.1, 0.25, 0.5, 0.75, 0.9, 0.99, 0.999, 1.0 - 1e-5};
        for (double p : ps) {
            double z = NormalMath.inverseCdf(p);
            double back = NormalMath.cdf(z);
            assertEquals(p, back, 1e-6, "round-trip failed for p=" + p);
        }
        for (double r : new double[]{-0.95, -0.5, 0.0, 0.4, 0.85, 0.99}) {
            assertEquals(r, NormalMath.spearmanToGaussianR(NormalMath.gaussianRToSpearman(r)), 1e-9);
        }
    }

    @Test
    void nearestCorrelationMatrixRepairsImpossibleTriangle() {
        double[][] bad = {
                {1.0, 0.95, -0.95},
                {0.95, 1.0, 0.95},
                {-0.95, 0.95, 1.0}
        };
        assertFalse(MatrixMath.isPositiveSemiDefinite(bad));

        MatrixMath.RepairResult res = MatrixMath.nearestCorrelationMatrix(bad);
        assertTrue(res.wasModified());
        assertTrue(res.minEigenvalueBefore() < 0);
        assertTrue(MatrixMath.isPositiveSemiDefinite(res.repaired()));
        for (int i = 0; i < 3; i++) {
            assertEquals(1.0, res.repaired()[i][i], 1e-9);
            for (int j = 0; j < 3; j++) {
                assertEquals(res.repaired()[i][j], res.repaired()[j][i], 1e-9);
                assertTrue(res.repaired()[i][j] >= -1.0 && res.repaired()[i][j] <= 1.0);
            }
        }

        MatrixMath.RepairResult alreadyValid = MatrixMath.nearestCorrelationMatrix(res.repaired());
        assertFalse(alreadyValid.wasModified());
    }

    @Test
    void truncatedNormalAvoidsBoundaryClampingSpikes() {
        NormalDistribution dist = new NormalDistribution(300, 850, 700, 180, 0.0);
        SplittableRandom rng = new SplittableRandom(7);
        int atBoundary = 0;
        for (int i = 0; i < 5000; i++) {
            double v = dist.sample(rng);
            assertTrue(v >= 300.0 && v <= 850.0);
            if (v <= 300.001 || v >= 849.999) atBoundary++;
        }
        // Naive clamping of N(700, 180) at 850 would pile ~20% (~1000 rows) right onto 850.0
        assertTrue(atBoundary < 10, "Expected smooth truncation without boundary spike, got " + atBoundary);
    }

    @Test
    void logNormalFromMedianAndP90MatchesTargetQuantiles() {
        ColumnRuleConfig rule = new ColumnRuleConfig();
        rule.setDistribution("LOG_NORMAL");
        rule.setMin(BigDecimal.ZERO);
        rule.setMax(BigDecimal.valueOf(100_000));
        rule.setMedian(BigDecimal.valueOf(500));
        rule.setP90(BigDecimal.valueOf(2000));

        UnivariateDistribution dist = DistributionFactory.fromRule(rule, 0, 100_000);
        double[] samples = new double[8000];
        SplittableRandom rng = new SplittableRandom(99);
        for (int i = 0; i < samples.length; i++) samples[i] = dist.sample(rng);
        Arrays.sort(samples);

        double med = EmpiricalQuantileDistribution.percentileSorted(samples, 0.50);
        double p90 = EmpiricalQuantileDistribution.percentileSorted(samples, 0.90);
        assertEquals(500.0, med, 40.0);
        assertEquals(2000.0, p90, 180.0);
    }

    @Test
    void empiricalDistributionPreservesBimodalTwoPeaksAndZeroInflation() {
        List<EmpiricalQuantileDistribution.Quantile> qs = List.of(
                new EmpiricalQuantileDistribution.Quantile(0.0, 0),
                new EmpiricalQuantileDistribution.Quantile(0.45, 25),
                new EmpiricalQuantileDistribution.Quantile(0.55, 480),
                new EmpiricalQuantileDistribution.Quantile(1.0, 500)
        );
        EmpiricalQuantileDistribution bimodal = new EmpiricalQuantileDistribution(0, 500, qs, 0.0);
        SplittableRandom rng = new SplittableRandom(123);
        int lowPeak = 0, valley = 0, highPeak = 0;
        for (int i = 0; i < 4000; i++) {
            double v = bimodal.sample(rng);
            if (v <= 50) lowPeak++;
            else if (v >= 450) highPeak++;
            else valley++;
        }
        assertTrue(lowPeak > 1500 && highPeak > 1500, "Both peaks must be populated");
        assertTrue(valley < 600, "Middle valley should be sparse, got " + valley);

        NormalDistribution zeroInflated = new NormalDistribution(0, 100, 40, 15, 0.70);
        int zeros = 0;
        for (int i = 0; i < 4000; i++) {
            if (zeroInflated.sample(rng) == 0.0) zeros++;
        }
        assertEquals(0.70, zeros / 4000.0, 0.03);
    }

    @Test
    void distributionFitterSelectsMatchingCurveFamily() {
        SplittableRandom rng = new SplittableRandom(55);
        double[] normalSamples = new double[4000];
        NormalDistribution n = new NormalDistribution(300, 850, 680, 60, 0);
        for (int i = 0; i < normalSamples.length; i++) normalSamples[i] = n.sample(rng);
        assertEquals("NORMAL", DistributionFitter.fitFromSamples(normalSamples).recommendedDistribution());

        double[] lnSamples = new double[4000];
        LogNormalDistribution ln = new LogNormalDistribution(1, 50_000, 0, Math.log(200), 1.0, 0);
        for (int i = 0; i < lnSamples.length; i++) lnSamples[i] = ln.sample(rng);
        assertEquals("LOG_NORMAL", DistributionFitter.fitFromSamples(lnSamples).recommendedDistribution());

        double[] bimodalSamples = new double[4000];
        for (int i = 0; i < bimodalSamples.length; i++) {
            bimodalSamples[i] = (i % 2 == 0) ? 10.0 + rng.nextGaussian() * 2.0 : 500.0 + rng.nextGaussian() * 15.0;
        }
        assertEquals("EMPIRICAL", DistributionFitter.fitFromSamples(bimodalSamples).recommendedDistribution());
    }

    @Test
    void seasonalTemporalHonorsPresetsBusinessDaysAndAnomalySpikes() {
        LocalDate start = LocalDate.of(2025, 1, 1);
        LocalDate end = LocalDate.of(2025, 12, 31);
        SplittableRandom rng = new SplittableRandom(321);

        SeasonalPatternConfig q4 = new SeasonalPatternConfig();
        q4.setPreset("Q4_RETAIL");
        SeasonalTemporalDistribution q4Dist = SeasonalTemporalDistribution.create(start, end, q4, false, end);
        int q4Count = 0, q1Count = 0;
        for (int i = 0; i < 6000; i++) {
            int m = q4Dist.sampleDate(rng).getMonthValue();
            if (m >= 10) q4Count++;
            else if (m <= 3) q1Count++;
        }
        assertTrue(q4Count > q1Count * 2.0, "Q4 retail should vastly outweigh Q1: " + q4Count + " vs " + q1Count);

        SeasonalPatternConfig biz = new SeasonalPatternConfig();
        biz.setPreset("BUSINESS_HOURS");
        biz.setAnomalyWindows(List.of(new SeasonalPatternConfig.AnomalyWindow("Spike", "2025-06-16", "2025-06-20", 15.0)));
        SeasonalTemporalDistribution bizDist = SeasonalTemporalDistribution.create(start, end, biz, true, end);
        int workHours = 0, nightHours = 0, spikeHits = 0;
        LocalDate spikeStart = LocalDate.of(2025, 6, 16);
        LocalDate spikeEnd = LocalDate.of(2025, 6, 20);
        for (int i = 0; i < 5000; i++) {
            LocalDateTime dt = bizDist.sampleDateTime(rng);
            assertNotEquals(DayOfWeek.SATURDAY, dt.getDayOfWeek());
            assertNotEquals(DayOfWeek.SUNDAY, dt.getDayOfWeek());
            if (dt.getHour() >= 9 && dt.getHour() <= 17) workHours++;
            if (dt.getHour() >= 1 && dt.getHour() <= 4) nightHours++;
            if (!dt.toLocalDate().isBefore(spikeStart) && !dt.toLocalDate().isAfter(spikeEnd)) spikeHits++;
        }
        assertTrue(workHours > nightHours * 10, "Business hours should dominate 1-4 AM");
        assertTrue(spikeHits > 400, "15x anomaly window should pull heavy volume, got " + spikeHits);
    }
}
