package dev.sdg.core.stats;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.SeasonalPatternConfig;
import dev.sdg.core.generator.ColumnValueGenerator;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import net.datafaker.Faker;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class DistributionFactoryExpandedTest {

    @Test
    void normalizesDistributionAliasesClassifiesTypesAndResolvesEffectiveBounds() {
        assertThat(DistributionFactory.normalizeName(null)).isEqualTo("UNIFORM");
        assertThat(DistributionFactory.normalizeName("  ")).isEqualTo("UNIFORM");
        assertThat(DistributionFactory.normalizeName("gaussian")).isEqualTo("NORMAL");
        assertThat(DistributionFactory.normalizeName("BELL")).isEqualTo("NORMAL");
        assertThat(DistributionFactory.normalizeName("lognormal")).isEqualTo("LOG_NORMAL");
        assertThat(DistributionFactory.normalizeName("skewed")).isEqualTo("LOG_NORMAL");
        assertThat(DistributionFactory.normalizeName("quantile")).isEqualTo("EMPIRICAL");
        assertThat(DistributionFactory.normalizeName("histogram")).isEqualTo("EMPIRICAL");
        assertThat(DistributionFactory.normalizeName("negbin")).isEqualTo("NEGATIVE_BINOMIAL");
        assertThat(DistributionFactory.normalizeName("nb")).isEqualTo("NEGATIVE_BINOMIAL");
        assertThat(DistributionFactory.normalizeName("power_law")).isEqualTo("PARETO");
        assertThat(DistributionFactory.normalizeName("zipf")).isEqualTo("PARETO");
        assertThat(DistributionFactory.normalizeName("left_skewed")).isEqualTo("BETA");
        assertThat(DistributionFactory.normalizeName("exp")).isEqualTo("EXPONENTIAL");
        assertThat(DistributionFactory.normalizeName("custom_dist")).isEqualTo("CUSTOM_DIST");

        // Type classification helpers
        assertThat(DistributionFactory.isTemporalType(LogicalType.DATE)).isTrue();
        assertThat(DistributionFactory.isTemporalType(LogicalType.TIMESTAMP)).isTrue();
        assertThat(DistributionFactory.isTemporalType(LogicalType.TIME)).isFalse();
        assertThat(DistributionFactory.isNumericType(LogicalType.INTEGER)).isTrue();
        assertThat(DistributionFactory.isNumericType(LogicalType.BIGINT)).isTrue();
        assertThat(DistributionFactory.isNumericType(LogicalType.DECIMAL)).isTrue();
        assertThat(DistributionFactory.isNumericType(LogicalType.DOUBLE)).isTrue();
        assertThat(DistributionFactory.isNumericType(LogicalType.STRING)).isFalse();
        assertThat(DistributionFactory.isCopulaEligible(LogicalType.DECIMAL)).isTrue();
        assertThat(DistributionFactory.isCopulaEligible(LogicalType.DATE)).isTrue();
        assertThat(DistributionFactory.isCopulaEligible(LogicalType.BOOLEAN)).isFalse();

        // isStatisticalNumericCurve
        assertThat(DistributionFactory.isStatisticalNumericCurve(null)).isFalse();
        ColumnRuleConfig plain = new ColumnRuleConfig();
        plain.setDistribution("UNIFORM");
        assertThat(DistributionFactory.isStatisticalNumericCurve(plain)).isFalse();

        for (String d : List.of("NORMAL", "LOG_NORMAL", "EMPIRICAL", "POISSON", "NEGATIVE_BINOMIAL", "BETA", "PARETO")) {
            ColumnRuleConfig r = new ColumnRuleConfig();
            r.setDistribution(d);
            assertThat(DistributionFactory.isStatisticalNumericCurve(r)).as(d).isTrue();
        }

        ColumnRuleConfig zeroInf = new ColumnRuleConfig();
        zeroInf.setZeroRate(0.15);
        assertThat(DistributionFactory.isStatisticalNumericCurve(zeroInf)).isTrue();

        ColumnRuleConfig withOverlay = new ColumnRuleConfig();
        ColumnRuleConfig.WhatIfOverlay ov = new ColumnRuleConfig.WhatIfOverlay();
        ov.setEnabled(true);
        ov.setShiftPct(0.0);
        ov.setSpreadMultiplier(1.0);
        ov.setOutlierRate(0.0);
        withOverlay.setWhatIf(ov);
        assertThat(DistributionFactory.isStatisticalNumericCurve(withOverlay)).isFalse();
        ov.setOutlierRate(0.05);
        assertThat(DistributionFactory.isStatisticalNumericCurve(withOverlay)).isTrue();
        ov.setEnabled(false);
        assertThat(DistributionFactory.isStatisticalNumericCurve(withOverlay)).isFalse();

        // resolveEffectiveNumericBounds: CHECK constraint tightening + quantile inference + inverted swap + defaults
        ColumnDef col = ColumnDef.builder("AMOUNT", LogicalType.DECIMAL).precision(10).scale(2).build();
        TableDef tbl = new TableDef(
                TableId.of("ORDERS"),
                List.of(col),
                List.of(), List.of(), List.of(),
                List.of(new CheckConstraintDef("CK_AMT", "AMOUNT BETWEEN 10 AND 500", "AMOUNT",
                        List.of(), BigDecimal.TEN, BigDecimal.valueOf(500)))
        );
        ColumnRuleConfig wideRule = new ColumnRuleConfig();
        wideRule.setMin(BigDecimal.ZERO);
        wideRule.setMax(BigDecimal.valueOf(1000));
        assertThat(DistributionFactory.resolveEffectiveNumericBounds(tbl, col, wideRule))
                .containsExactly(10.0, 500.0);

        ColumnRuleConfig quantRule = new ColumnRuleConfig();
        quantRule.setQuantiles(List.of(
                new ColumnRuleConfig.QuantilePoint(0.1, 25.0),
                new ColumnRuleConfig.QuantilePoint(0.9, 275.0)
        ));
        assertThat(DistributionFactory.resolveEffectiveNumericBounds(null, null, quantRule))
                .containsExactly(25.0, 275.0);

        ColumnRuleConfig inverted = new ColumnRuleConfig();
        inverted.setMin(BigDecimal.valueOf(300));
        inverted.setMax(BigDecimal.valueOf(100));
        assertThat(DistributionFactory.resolveEffectiveNumericBounds(null, null, inverted))
                .containsExactly(100.0, 300.0);

        assertThat(DistributionFactory.resolveEffectiveNumericBounds(null, null, null))
                .containsExactly(0.0, 10_000.0);
    }

    @Test
    void buildsAndDeterministicallySamplesAllSupportedDistributionFamiliesAndParamBranches() {
        // 1. UNIFORM (null rule + explicit rule with reversed bounds)
        UnivariateDistribution uNull = DistributionFactory.fromRule(null, 50.0, 10.0);
        assertThat(uNull.name()).isEqualTo("UNIFORM");
        assertThat(uNull.min()).isEqualTo(10.0);
        assertThat(uNull.max()).isEqualTo(50.0);
        assertDeterministicSamples(uNull, 500);

        // 2. NORMAL: all 5 parameter-inference branches
        ColumnRuleConfig nStd = rule("NORMAL");
        nStd.setMean(BigDecimal.valueOf(100));
        nStd.setStdDev(BigDecimal.valueOf(12));
        UnivariateDistribution dNormStd = DistributionFactory.fromRule(nStd, 0, 200);
        assertThat(dNormStd).isInstanceOf(NormalDistribution.class);
        assertThat(((NormalDistribution) dNormStd).mu()).isEqualTo(100.0);
        assertThat(((NormalDistribution) dNormStd).sigma()).isEqualTo(12.0);
        assertDeterministicSamples(dNormStd, 2_000);
        assertThat(sampleMean(dNormStd, 5_000, 11L)).isCloseTo(100.0, within(2.0));

        ColumnRuleConfig nP10P90 = rule("GAUSSIAN");
        nP10P90.setMedian(BigDecimal.valueOf(50));
        nP10P90.setP10(BigDecimal.valueOf(30));
        nP10P90.setP90(BigDecimal.valueOf(70));
        assertThat(((NormalDistribution) DistributionFactory.fromRule(nP10P90, 0, 100)).sigma())
                .isCloseTo(40.0 / (2.0 * NormalMath.Z_90), within(1e-6));

        ColumnRuleConfig nP90 = rule("NORMAL");
        nP90.setMean(BigDecimal.valueOf(50));
        nP90.setP90(BigDecimal.valueOf(75));
        assertThat(((NormalDistribution) DistributionFactory.fromRule(nP90, 0, 100)).sigma())
                .isCloseTo(25.0 / NormalMath.Z_90, within(1e-6));

        ColumnRuleConfig nP10 = rule("NORMAL");
        nP10.setMean(BigDecimal.valueOf(50));
        nP10.setP10(BigDecimal.valueOf(30));
        assertThat(((NormalDistribution) DistributionFactory.fromRule(nP10, 0, 100)).sigma())
                .isCloseTo(20.0 / NormalMath.Z_90, within(1e-6));

        ColumnRuleConfig nDefault = rule("BELL");
        assertThat(((NormalDistribution) DistributionFactory.fromRule(nDefault, 0, 60)).sigma())
                .isCloseTo(10.0, within(1e-6));

        // 3. LOG_NORMAL: default shape, p10+p90, p90-only, p10-only, mean+stdDev, negative shifted min
        UnivariateDistribution lnDefault = DistributionFactory.fromRule(rule("LOG_NORMAL"), 0, 1000);
        assertThat(lnDefault).isInstanceOf(LogNormalDistribution.class);
        assertDeterministicSamples(lnDefault, 1_000);

        ColumnRuleConfig lnP10P90 = rule("SKEWED");
        lnP10P90.setMedian(BigDecimal.valueOf(100));
        lnP10P90.setP10(BigDecimal.valueOf(40));
        lnP10P90.setP90(BigDecimal.valueOf(250));
        assertDeterministicSamples(DistributionFactory.fromRule(lnP10P90, 0, 2000), 500);

        ColumnRuleConfig lnP90 = rule("LOG_NORMAL");
        lnP90.setMedian(BigDecimal.valueOf(100));
        lnP90.setP90(BigDecimal.valueOf(300));
        assertDeterministicSamples(DistributionFactory.fromRule(lnP90, 0, 2000), 500);

        ColumnRuleConfig lnP10 = rule("LOG_NORMAL");
        lnP10.setMedian(BigDecimal.valueOf(100));
        lnP10.setP10(BigDecimal.valueOf(40));
        assertDeterministicSamples(DistributionFactory.fromRule(lnP10, 0, 2000), 500);

        ColumnRuleConfig lnMeanStd = rule("LOG_NORMAL");
        lnMeanStd.setMean(BigDecimal.valueOf(150));
        lnMeanStd.setStdDev(BigDecimal.valueOf(90));
        assertDeterministicSamples(DistributionFactory.fromRule(lnMeanStd, 0, 2000), 500);

        ColumnRuleConfig lnNegShift = rule("LOG_NORMAL");
        lnNegShift.setMedian(BigDecimal.valueOf(-10));
        LogNormalDistribution dLnNeg = (LogNormalDistribution) DistributionFactory.fromRule(lnNegShift, -100, 100);
        assertThat(dLnNeg.shift()).isLessThan(-100.0);
        assertThat(dLnNeg.sigmaLog()).isEqualTo(0.75);
        assertDeterministicSamples(dLnNeg, 500);

        // 4. EMPIRICAL (bimodal quantile mixture + empty quantiles fallback)
        ColumnRuleConfig emp = rule("EMPIRICAL");
        emp.setQuantiles(List.of(
                new ColumnRuleConfig.QuantilePoint(0.05, 10.0),
                new ColumnRuleConfig.QuantilePoint(0.25, 20.0),
                new ColumnRuleConfig.QuantilePoint(0.50, 25.0),
                new ColumnRuleConfig.QuantilePoint(0.75, 180.0),
                new ColumnRuleConfig.QuantilePoint(0.95, 195.0)
        ));
        UnivariateDistribution dEmp = DistributionFactory.fromRule(emp, 0, 200);
        assertThat(dEmp.name()).isEqualTo("EMPIRICAL");
        assertDeterministicSamples(dEmp, 1_000);
        UnivariateDistribution dEmpEmpty = DistributionFactory.fromRule(rule("QUANTILE"), 5, 15);
        assertThat(dEmpEmpty.inverseCdfContinuous(0.5)).isCloseTo(10.0, within(1e-6));

        // 5. POISSON (mean, median, default, and large-lambda Normal approximation)
        ColumnRuleConfig pMean = rule("POISSON");
        pMean.setMean(BigDecimal.valueOf(5));
        assertThat(((PoissonDistribution) DistributionFactory.fromRule(pMean, 0, 40)).lambda()).isEqualTo(5.0);

        ColumnRuleConfig pMed = rule("POISSON");
        pMed.setMedian(BigDecimal.valueOf(6));
        assertThat(((PoissonDistribution) DistributionFactory.fromRule(pMed, 0, 40)).lambda()).isCloseTo(6.33, within(1e-6));

        UnivariateDistribution pDef = DistributionFactory.fromRule(rule("POISSON"), 0, 20);
        assertDeterministicSamples(pDef, 500);

        PoissonDistribution pLarge = new PoissonDistribution(0, 10_000, 750.0, 0.0);
        assertThat(pLarge.cdfContinuous(750.0)).isCloseTo(0.5, within(0.05));
        assertDeterministicSamples(pLarge, 500);

        // 6. NEGATIVE_BINOMIAL (explicit dispersion, variance-inferred dispersion, median/default, large-span approx)
        ColumnRuleConfig nbDisp = rule("NEGATIVE_BINOMIAL");
        nbDisp.setMean(BigDecimal.valueOf(8));
        nbDisp.setDispersion(1.5);
        NegativeBinomialDistribution dNb = (NegativeBinomialDistribution) DistributionFactory.fromRule(nbDisp, 0, 100);
        assertThat(dNb.meanParam()).isEqualTo(8.0);
        assertThat(dNb.dispersion()).isEqualTo(1.5);
        assertDeterministicSamples(dNb, 500);

        ColumnRuleConfig nbStd = rule("NEGBIN");
        nbStd.setMean(BigDecimal.valueOf(10));
        nbStd.setStdDev(BigDecimal.valueOf(6)); // var=36 > 10*1.05 -> r = 100 / 26 ≈ 3.846
        assertThat(((NegativeBinomialDistribution) DistributionFactory.fromRule(nbStd, 0, 100)).dispersion())
                .isCloseTo(100.0 / 26.0, within(1e-6));

        ColumnRuleConfig nbMed = rule("NB");
        nbMed.setMedian(BigDecimal.valueOf(4));
        assertThat(((NegativeBinomialDistribution) DistributionFactory.fromRule(nbMed, 0, 50)).meanParam()).isEqualTo(4.0);

        NegativeBinomialDistribution nbLargeSpan = new NegativeBinomialDistribution(0, 20_000, 50.0, 2.0, 0.0);
        assertThat(nbLargeSpan.cdfContinuous(50.0)).isBetween(0.0, 1.0);
        assertDeterministicSamples(nbLargeSpan, 500);

        // 7. BETA (explicit alpha/beta, mean+stdDev, median-only, default 5/2)
        ColumnRuleConfig bExpl = rule("BETA");
        bExpl.setAlpha(2.0);
        bExpl.setBeta(5.0);
        BetaDistribution dBeta = (BetaDistribution) DistributionFactory.fromRule(bExpl, 0, 100);
        assertThat(dBeta.alpha()).isEqualTo(2.0);
        assertThat(dBeta.beta()).isEqualTo(5.0);
        assertDeterministicSamples(dBeta, 500);

        ColumnRuleConfig bMeanStd = rule("BETA");
        bMeanStd.setMean(BigDecimal.valueOf(70));
        bMeanStd.setStdDev(BigDecimal.valueOf(15));
        BetaDistribution dBetaMs = (BetaDistribution) DistributionFactory.fromRule(bMeanStd, 0, 100);
        assertThat(dBetaMs.alpha()).isGreaterThan(dBetaMs.beta());

        ColumnRuleConfig bMed = rule("BETA");
        bMed.setMedian(BigDecimal.valueOf(25));
        BetaDistribution dBetaMed = (BetaDistribution) DistributionFactory.fromRule(bMed, 0, 100);
        assertThat(dBetaMed.beta()).isGreaterThan(dBetaMed.alpha());

        BetaDistribution dBetaDef = (BetaDistribution) DistributionFactory.fromRule(rule("LEFT_SKEWED"), 0, 100);
        assertThat(dBetaDef.alpha()).isEqualTo(5.0);
        assertThat(dBetaDef.beta()).isEqualTo(2.0);

        // 8. PARETO (explicit alpha, default alpha, positive min vs zero min)
        ColumnRuleConfig parExpl = rule("PARETO");
        parExpl.setAlpha(2.5);
        ParetoDistribution dPar = (ParetoDistribution) DistributionFactory.fromRule(parExpl, 10, 1000);
        assertThat(dPar.alpha()).isEqualTo(2.5);
        assertDeterministicSamples(dPar, 500);
        ParetoDistribution dParDef = (ParetoDistribution) DistributionFactory.fromRule(rule("ZIPF"), 0, 500);
        assertThat(dParDef.alpha()).isEqualTo(1.16);

        // 9. WhatIfOverlay via fromRule (enabled + disabled + negative target center)
        ColumnRuleConfig wiRule = rule("NORMAL");
        wiRule.setMean(BigDecimal.valueOf(100));
        wiRule.setStdDev(BigDecimal.valueOf(10));
        ColumnRuleConfig.WhatIfOverlay ov = new ColumnRuleConfig.WhatIfOverlay();
        ov.setEnabled(true);
        ov.setShiftPct(0.25);
        ov.setSpreadMultiplier(1.3);
        ov.setOutlierRate(0.05);
        ov.setOutlierMinMultiplier(3.0);
        ov.setOutlierMaxMultiplier(5.0);
        wiRule.setWhatIf(ov);
        UnivariateDistribution dWi = DistributionFactory.fromRule(wiRule, 0, 1000);
        assertThat(dWi).isInstanceOf(WhatIfOverlayDistribution.class);
        assertThat(((WhatIfOverlayDistribution) dWi).base().name()).isEqualTo("NORMAL");
        assertDeterministicSamples(dWi, 500);

        WhatIfOverlayDistribution negOverlay = new WhatIfOverlayDistribution(
                new NormalDistribution(-100, 0, -50, 10, 0.0), 0.1, 1.2, 0.1, 2.0, 4.0);
        assertThat(negOverlay.cdfContinuous(-150)).isEqualTo(0.0);
        assertThat(negOverlay.cdfContinuous(50)).isEqualTo(1.0);
        assertThat(negOverlay.cdfContinuous(-5)).isBetween(0.0, 1.0);
        assertDeterministicSamples(negOverlay, 500);
    }

    @Test
    void exercisesDayGapAndCountDistributionHelpersAndCdfConsistency() {
        SplittableRandom rng1 = new SplittableRandom(777L);
        SplittableRandom rng2 = new SplittableRandom(777L);

        // Degenerate min == max
        assertThat(DistributionFactory.sampleDayGap(5, 5, "EXPONENTIAL", null, null, rng1)).isEqualTo(5);
        assertThat(DistributionFactory.dayGapCdfMid(4, 5, 5, "UNIFORM", null, null)).isEqualTo(0.0);
        assertThat(DistributionFactory.dayGapCdfMid(5, 5, 5, "UNIFORM", null, null)).isEqualTo(0.5);
        assertThat(DistributionFactory.dayGapCdfMid(6, 5, 5, "UNIFORM", null, null)).isEqualTo(1.0);
        assertThat(DistributionFactory.dayGapTargetQuantiles(5, 5, "UNIFORM", null, null)).containsExactly(5.0, 5.0);

        // UNIFORM, EXPONENTIAL (default & custom median), LOG_NORMAL, NORMAL
        for (String dist : List.of("UNIFORM", "EXPONENTIAL", "LOG_NORMAL", "NORMAL")) {
            Double med = "EXPONENTIAL".equals(dist) ? 7.0 : 10.0;
            Double p90 = "LOG_NORMAL".equals(dist) ? 24.0 : null;
            for (int i = 0; i < 200; i++) {
                int a = DistributionFactory.sampleDayGap(1, 30, dist, med, p90, rng1);
                int b = DistributionFactory.sampleDayGap(1, 30, dist, med, p90, rng2);
                assertThat(a).isEqualTo(b).isBetween(1, 30);
            }
            // Monotone mid-CDF across [1, 30]
            double prev = -1.0;
            for (int d = 1; d <= 30; d++) {
                double c = DistributionFactory.dayGapCdfMid(d, 1, 30, dist, med, p90);
                assertThat(c).isBetween(0.0, 1.0).isGreaterThanOrEqualTo(prev);
                prev = c;
            }
            double[] qs = DistributionFactory.dayGapTargetQuantiles(1, 30, dist, med, p90);
            assertThat(qs).hasSize(2);
            assertThat(qs[0]).isBetween(1.0, 30.0);
            assertThat(qs[1]).isBetween(qs[0], 30.0);
        }
        // Exponential with null median fallback
        double[] expDefaultQs = DistributionFactory.dayGapTargetQuantiles(0, 60, "EXP", null, null);
        assertThat(expDefaultQs[0]).isLessThan(expDefaultQs[1]);
        assertThat(DistributionFactory.sampleDayGap(0, 60, "EXP", null, null, rng1)).isBetween(0, 60);

        // buildCountDistribution
        assertThat(DistributionFactory.buildCountDistribution(5, 5, "POISSON", 2.0, null)).isNull();
        assertThat(DistributionFactory.buildCountDistribution(0, 10, "UNIFORM", 3.0, null)).isNull();
        UnivariateDistribution cPois = DistributionFactory.buildCountDistribution(0, 20, "POISSON", null, null);
        assertThat(cPois).isInstanceOf(PoissonDistribution.class);
        UnivariateDistribution cNb = DistributionFactory.buildCountDistribution(0, 30, "NEGATIVE_BINOMIAL", 4.0, 0.7);
        assertThat(cNb).isInstanceOf(NegativeBinomialDistribution.class);
        UnivariateDistribution cNbDefault = DistributionFactory.buildCountDistribution(0, 30, "NB", -1.0, 0.01);
        assertThat(cNbDefault).isInstanceOf(NegativeBinomialDistribution.class);
    }

    @Test
    void exercisesUnivariateDistributionZeroInflationPreviewSummaryCompactFormatAndDegenerateGuards() {
        // Zero-inflated hurdle CDF & sampling across negative, zero, and positive domain
        NormalDistribution hurdle = new NormalDistribution(-50.0, 50.0, 10.0, 8.0, 0.30);
        assertThat(hurdle.cdf(-10.0)).isLessThan(hurdle.cdf(0.0));
        assertThat(hurdle.cdf(0.0)).isLessThan(hurdle.cdf(10.0));
        assertThat(hurdle.sampleFromUniform(0.10)).isEqualTo(0.0);
        assertThat(hurdle.sampleFromUniform(0.80)).isGreaterThan(0.0);

        SplittableRandom rng = new SplittableRandom(99L);
        int zeros = 0;
        int n = 4_000;
        for (int i = 0; i < n; i++) {
            if (hurdle.sample(rng) == 0.0) zeros++;
        }
        assertThat((double) zeros / n).isCloseTo(0.30, within(0.03));

        // 100% zero-inflated hurdle
        UniformDistribution allZero = new UniformDistribution(-10.0, 10.0, 1.0);
        assertThat(allZero.cdf(-1.0)).isEqualTo(0.0);
        assertThat(allZero.cdf(0.0)).isEqualTo(0.5);
        assertThat(allZero.cdf(1.0)).isEqualTo(1.0);
        assertThat(allZero.sampleFromUniform(0.5)).isEqualTo(0.0);

        // previewDensity clamping (<8 -> 8, >80 -> 80) + degenerate single-point preview
        assertThat(hurdle.previewDensity(2)).hasSize(8);
        assertThat(hurdle.previewDensity(200)).hasSize(80);
        List<UnivariateDistribution.CurvePoint> pts = hurdle.previewDensity(20);
        assertThat(pts).hasSize(20);
        assertThat(pts).anySatisfy(p -> assertThat(p.density()).isEqualTo(1.0));

        UniformDistribution degU = new UniformDistribution(5.0, 5.0, 0.0);
        assertThat(degU.previewDensity(16)).singleElement().satisfies(p -> {
            assertThat(p.x()).isEqualTo(5.0);
            assertThat(p.density()).isEqualTo(1.0);
        });
        assertThat(degU.cdfContinuous(4.0)).isEqualTo(0.0);
        assertThat(degU.cdfContinuous(5.0)).isEqualTo(1.0);
        assertThat(degU.inverseCdfContinuous(0.5)).isEqualTo(5.0);

        // summary()
        UnivariateDistribution.SummaryStats stats = hurdle.summary();
        assertThat(stats.min()).isEqualTo(-50.0);
        assertThat(stats.max()).isEqualTo(50.0);
        assertThat(stats.p10()).isLessThanOrEqualTo(stats.median());
        assertThat(stats.median()).isLessThanOrEqualTo(stats.p90());
        assertThat(stats.stdDev()).isGreaterThan(0.0);
        assertThat(stats.zeroRate()).isEqualTo(0.30);

        // formatCompact across all formatting bands
        assertThat(UnivariateDistribution.formatCompact(2_500_000.0)).isEqualTo("2.5M");
        assertThat(UnivariateDistribution.formatCompact(25_000.0)).isEqualTo("25.0k");
        assertThat(UnivariateDistribution.formatCompact(42.0)).isEqualTo("42");
        assertThat(UnivariateDistribution.formatCompact(123.46)).isEqualTo("123.5");
        assertThat(UnivariateDistribution.formatCompact(12.346)).isEqualTo("12.35");

        // Degenerate / invalid parameter guards across distributions
        NormalDistribution extremeTail = new NormalDistribution(0.0, 10.0, 1000.0, 1.0, 0.0);
        assertThat(extremeTail.cdfContinuous(5.0)).isCloseTo(0.5, within(1e-6));
        assertThat(extremeTail.inverseCdfContinuous(0.5)).isCloseTo(5.0, within(1e-6));
        NormalDistribution badSigma = new NormalDistribution(0.0, 60.0, 30.0, -5.0, 0.0);
        assertThat(badSigma.sigma()).isCloseTo(10.0, within(1e-6));
        NormalDistribution degNorm = new NormalDistribution(7.0, 7.0, 7.0, 1.0, 0.0);
        assertThat(degNorm.cdfContinuous(7.0)).isEqualTo(1.0);
        assertThat(degNorm.inverseCdfContinuous(0.5)).isEqualTo(7.0);

        LogNormalDistribution degLn = new LogNormalDistribution(5.0, 5.0, 0.0, 1.0, -1.0, 0.0);
        assertThat(degLn.sigmaLog()).isEqualTo(0.75);
        assertThat(degLn.cdfContinuous(5.0)).isEqualTo(1.0);
        assertThat(degLn.inverseCdfContinuous(0.5)).isEqualTo(5.0);

        BetaDistribution degBeta = new BetaDistribution(3.0, 3.0, -1.0, Double.NaN, 0.0);
        assertThat(degBeta.alpha()).isEqualTo(2.0);
        assertThat(degBeta.beta()).isEqualTo(2.0);
        assertThat(degBeta.cdfContinuous(3.0)).isEqualTo(1.0);
        assertThat(degBeta.inverseCdfContinuous(0.5)).isEqualTo(3.0);

        ParetoDistribution degPar = new ParetoDistribution(4.0, 4.0, 0.01, 0.0);
        assertThat(degPar.alpha()).isEqualTo(1.16);
        assertThat(degPar.cdfContinuous(4.0)).isEqualTo(1.0);
        assertThat(degPar.inverseCdfContinuous(0.5)).isEqualTo(4.0);

        // EmpiricalQuantileDistribution edge cases: empty/NaN fromSamples, flat plateau midpoint rank
        assertThat(EmpiricalQuantileDistribution.fromSamples(null).max()).isEqualTo(1.0);
        assertThat(EmpiricalQuantileDistribution.fromSamples(new double[]{Double.NaN}).max()).isEqualTo(1.0);
        assertThat(EmpiricalQuantileDistribution.percentileSorted(new double[]{}, 0.5)).isNaN();
        assertThat(EmpiricalQuantileDistribution.percentileSorted(new double[]{42.0}, 0.5)).isEqualTo(42.0);

        EmpiricalQuantileDistribution plateau = new EmpiricalQuantileDistribution(0.0, 100.0, List.of(
                new EmpiricalQuantileDistribution.Quantile(0.2, 50.0),
                new EmpiricalQuantileDistribution.Quantile(0.6, 50.0),
                new EmpiricalQuantileDistribution.Quantile(0.8, 50.0)
        ), 0.0);
        assertThat(plateau.cdfContinuous(50.0)).isCloseTo(0.5, within(1e-6));
        assertThat(plateau.cdfContinuous(-1.0)).isEqualTo(0.0);
        assertThat(plateau.cdfContinuous(101.0)).isEqualTo(1.0);
        assertThat(plateau.inverseCdfContinuous(0.0)).isEqualTo(0.0);
        assertThat(plateau.inverseCdfContinuous(1.0)).isEqualTo(100.0);
    }

    @Test
    void exercisesDistributionSamplerPathsViaColumnValueGenerator() {
        ColumnValueGenerator gen = new ColumnValueGenerator();
        SplittableRandom rng = new SplittableRandom(2026L);
        Faker faker = new Faker(Locale.US, new Random(2026L));
        LocalDateTime refTime = LocalDateTime.of(2026, 6, 15, 12, 0, 0);

        // 1. Seasonal & Recent-Weighted & Business-Day snapping for DATE and TIMESTAMP
        ColumnDef dateCol = ColumnDef.builder("ORDER_DATE", LogicalType.DATE).nullable(false).build();
        ColumnDef tsCol = ColumnDef.builder("EVENT_TS", LogicalType.TIMESTAMP).nullable(false).build();

        SeasonalPatternConfig seasonalCfg = new SeasonalPatternConfig();
        seasonalCfg.setPreset("Q4_RETAIL");
        seasonalCfg.setDayOfWeekWeights(List.of(1.0, 1.0, 1.0, 1.0, 1.5, 2.0, 1.5));
        seasonalCfg.setHourOfDayWeights(Collections.nCopies(24, 1.0));
        seasonalCfg.setMonthOfYearWeights(List.of(1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 2.0, 3.0, 4.0));
        seasonalCfg.setTrendPerYear(0.15);
        seasonalCfg.setMonthEndBoost(2.0);
        seasonalCfg.setAnomalyWindows(List.of(new SeasonalPatternConfig.AnomalyWindow("BF", "2025-11-25", "2025-11-30", 5.0)));

        ColumnRuleConfig seasonalRule = new ColumnRuleConfig();
        seasonalRule.setType(GeneratorType.RANGE);
        seasonalRule.setDistribution("SEASONAL");
        seasonalRule.setStartDate("2025-01-01");
        seasonalRule.setEndDate("2025-12-31");
        seasonalRule.setSeasonalPattern(seasonalCfg);

        // Call twice to exercise both seasonal cache miss and cache hit
        LocalDate sd1 = (LocalDate) gen.generate(null, dateCol, seasonalRule, 0, rng, faker, Map.of(), 0.0, refTime).value();
        LocalDate sd2 = (LocalDate) gen.generate(null, dateCol, seasonalRule, 1, rng, faker, Map.of(), 0.0, refTime).value();
        assertThat(sd1).isBetween(LocalDate.of(2025, 1, 1), LocalDate.of(2025, 12, 31));
        assertThat(sd2).isBetween(LocalDate.of(2025, 1, 1), LocalDate.of(2025, 12, 31));

        LocalDateTime sts = (LocalDateTime) gen.generate(null, tsCol, seasonalRule, 0, rng, faker, Map.of(), 0.0, refTime).value();
        assertThat(sts.toLocalDate()).isBetween(LocalDate.of(2025, 1, 1), LocalDate.of(2025, 12, 31));

        // RECENT_WEIGHTED + businessDaysOnly snapping (including Mon..Sun and Sat..Mon where Friday < min -> Monday, and Sat..Sun fallback)
        ColumnRuleConfig recentRule = new ColumnRuleConfig();
        recentRule.setType(GeneratorType.RANGE);
        recentRule.setDistribution("RECENT_WEIGHTED");
        recentRule.setStartDate("2026-06-01"); // Monday
        recentRule.setEndDate("2026-06-14");   // Sunday
        recentRule.setBusinessDaysOnly(true);
        for (int i = 0; i < 40; i++) {
            LocalDate d = (LocalDate) gen.generate(null, dateCol, recentRule, i, rng, faker, Map.of(), 0.0, refTime).value();
            assertThat(d.getDayOfWeek()).isNotIn(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
        }
        LocalDateTime rts = (LocalDateTime) gen.generate(null, tsCol, recentRule, 0, rng, faker, Map.of(), 0.0, refTime).value();
        assertThat(rts.toLocalDate().getDayOfWeek()).isNotIn(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);

        ColumnRuleConfig satToMon = new ColumnRuleConfig();
        satToMon.setType(GeneratorType.RANGE);
        satToMon.setStartDate("2026-06-06"); // Saturday
        satToMon.setEndDate("2026-06-08");   // Monday -> Saturday/Sunday snap forward to Monday
        satToMon.setBusinessDaysOnly(true);
        for (int i = 0; i < 10; i++) {
            LocalDate d = (LocalDate) gen.generate(null, dateCol, satToMon, i, rng, faker, Map.of(), 0.0, refTime).value();
            assertThat(d).isEqualTo(LocalDate.of(2026, 6, 8));
        }

        ColumnRuleConfig weekendOnly = new ColumnRuleConfig();
        weekendOnly.setType(GeneratorType.RANGE);
        weekendOnly.setStartDate("2026-06-06"); // Saturday
        weekendOnly.setEndDate("2026-06-07");   // Sunday -> neither Friday nor Monday in range
        weekendOnly.setBusinessDaysOnly(true);
        LocalDate wd = (LocalDate) gen.generate(null, dateCol, weekendOnly, 0, rng, faker, Map.of(), 0.0, refTime).value();
        assertThat(wd).isIn(LocalDate.of(2026, 6, 6), LocalDate.of(2026, 6, 7));

        // 2. Degenerate numeric RANGE (min == max) + string-column numeric fallback
        ColumnRuleConfig fixedRange = new ColumnRuleConfig();
        fixedRange.setType(GeneratorType.RANGE);
        fixedRange.setMin(BigDecimal.valueOf(42));
        fixedRange.setMax(BigDecimal.valueOf(42));
        ColumnDef strCode = ColumnDef.builder("CODE", LogicalType.STRING).length(4).build();
        assertThat(gen.generate(null, strCode, fixedRange, 0, rng, faker, Map.of(), 0.0, refTime).value()).isEqualTo("42");

        // 3. Relative-to-column generation across DATE, TIMESTAMP, TIME, INTEGER, BIGINT, DECIMAL, DOUBLE and ops >, >=, <, <=
        verifyRelativeColumn(gen, rng, faker, refTime, LogicalType.DATE, LocalDate.of(2026, 6, 15), ">");
        verifyRelativeColumn(gen, rng, faker, refTime, LogicalType.DATE, LocalDate.of(2026, 6, 15), "<=");
        verifyRelativeColumn(gen, rng, faker, refTime, LogicalType.TIMESTAMP, refTime, ">=");
        verifyRelativeColumn(gen, rng, faker, refTime, LogicalType.TIMESTAMP, refTime, "<");
        verifyRelativeColumn(gen, rng, faker, refTime, LogicalType.TIME, LocalTime.of(12, 0), ">");
        verifyRelativeColumn(gen, rng, faker, refTime, LogicalType.TIME, LocalTime.of(12, 0), "<");
        verifyRelativeColumn(gen, rng, faker, refTime, LogicalType.INTEGER, 500, ">");
        verifyRelativeColumn(gen, rng, faker, refTime, LogicalType.INTEGER, 500, "<=");
        verifyRelativeColumn(gen, rng, faker, refTime, LogicalType.BIGINT, 5000L, ">=");
        verifyRelativeColumn(gen, rng, faker, refTime, LogicalType.BIGINT, 5000L, "<");
        verifyRelativeColumn(gen, rng, faker, refTime, LogicalType.DECIMAL, new BigDecimal("100.00"), ">");
        verifyRelativeColumn(gen, rng, faker, refTime, LogicalType.DECIMAL, new BigDecimal("100.00"), "<");
        verifyRelativeColumn(gen, rng, faker, refTime, LogicalType.DOUBLE, 50.5, ">");
        verifyRelativeColumn(gen, rng, faker, refTime, LogicalType.DOUBLE, 50.5, "<=");

        // 4. Coercion & fitLength via CONSTANT generator across every LogicalType
        assertConstantCoercion(gen, rng, faker, refTime, LogicalType.INTEGER, "123", 123);
        assertConstantCoercion(gen, rng, faker, refTime, LogicalType.INTEGER, 456L, 456);
        assertConstantCoercion(gen, rng, faker, refTime, LogicalType.BIGINT, "9876543210", 9876543210L);
        assertConstantCoercion(gen, rng, faker, refTime, LogicalType.BIGINT, 42, 42L);
        assertConstantCoercion(gen, rng, faker, refTime, LogicalType.DECIMAL, "19.995", new BigDecimal("20.00"));
        assertConstantCoercion(gen, rng, faker, refTime, LogicalType.DOUBLE, "3.14", 3.14d);
        assertConstantCoercion(gen, rng, faker, refTime, LogicalType.BOOLEAN, "true", Boolean.TRUE);
        assertConstantCoercion(gen, rng, faker, refTime, LogicalType.BOOLEAN, Boolean.FALSE, Boolean.FALSE);
        assertConstantCoercion(gen, rng, faker, refTime, LogicalType.DATE, "2026-06-15", LocalDate.of(2026, 6, 15));
        assertConstantCoercion(gen, rng, faker, refTime, LogicalType.DATE, LocalDate.of(2026, 6, 15), LocalDate.of(2026, 6, 15));
        assertConstantCoercion(gen, rng, faker, refTime, LogicalType.TIMESTAMP, "2026-06-15 10:20:30", LocalDateTime.of(2026, 6, 15, 10, 20, 30));
        assertConstantCoercion(gen, rng, faker, refTime, LogicalType.TIMESTAMP, refTime, refTime);

        ColumnRuleConfig longConst = new ColumnRuleConfig();
        longConst.setType(GeneratorType.CONSTANT);
        longConst.setConstantValue("ABCDEFGHIJ");
        assertThat(gen.generate(null, strCode, longConst, 0, rng, faker, Map.of(), 0.0, refTime).value()).isEqualTo("ABCD");

        ColumnRuleConfig nullConst = new ColumnRuleConfig();
        nullConst.setType(GeneratorType.CONSTANT);
        nullConst.setConstantValue(null);
        assertThat(gen.generate(null, strCode, nullConst, 0, rng, faker, Map.of(), 0.0, refTime).value()).isNull();
    }

    private static void verifyRelativeColumn(
            ColumnValueGenerator gen,
            SplittableRandom rng,
            Faker faker,
            LocalDateTime refTime,
            LogicalType type,
            Object baseVal,
            String op
    ) {
        ColumnDef baseCol = ColumnDef.builder("BASE_COL", type).scale(2).build();
        ColumnDef targetCol = ColumnDef.builder("TARGET_COL", type).scale(2).build();
        CheckConstraintDef ck = new CheckConstraintDef(
                "CK_REL", "TARGET_COL " + op + " BASE_COL", "TARGET_COL", List.of(), null, null, "BASE_COL", op);
        TableDef tbl = new TableDef(TableId.of("T"), List.of(baseCol, targetCol), List.of(), List.of(), List.of(), List.of(ck));
        Object val = gen.generate(tbl, targetCol, null, 0, rng, faker, Map.of("BASE_COL", baseVal), 0.0, refTime).value();
        assertThat(val).isNotNull();
        @SuppressWarnings("unchecked")
        int cmp = ((Comparable<Object>) val).compareTo(baseVal);
        switch (op) {
            case ">" -> assertThat(cmp).isGreaterThan(0);
            case ">=" -> assertThat(cmp).isGreaterThanOrEqualTo(0);
            case "<" -> assertThat(cmp).isLessThan(0);
            case "<=" -> assertThat(cmp).isLessThanOrEqualTo(0);
            default -> throw new AssertionError("Unexpected op " + op);
        }
    }

    private static void assertConstantCoercion(
            ColumnValueGenerator gen,
            SplittableRandom rng,
            Faker faker,
            LocalDateTime refTime,
            LogicalType type,
            Object rawConst,
            Object expected
    ) {
        ColumnDef col = ColumnDef.builder("C", type).scale(2).build();
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.CONSTANT);
        r.setConstantValue(rawConst);
        Object actual = gen.generate(null, col, r, 0, rng, faker, Map.of(), 0.0, refTime).value();
        assertThat(actual).isEqualTo(expected);
    }

    private static ColumnRuleConfig rule(String dist) {
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setDistribution(dist);
        return r;
    }

    private static void assertDeterministicSamples(UnivariateDistribution dist, int count) {
        SplittableRandom r1 = new SplittableRandom(12345L);
        SplittableRandom r2 = new SplittableRandom(12345L);
        for (int i = 0; i < count; i++) {
            double v1 = dist.sample(r1);
            double v2 = dist.sample(r2);
            assertThat(v1).isEqualTo(v2);
            assertThat(v1).isBetween(dist.min(), dist.max());
        }
    }

    private static double sampleMean(UnivariateDistribution dist, int count, long seed) {
        SplittableRandom rng = new SplittableRandom(seed);
        double sum = 0.0;
        for (int i = 0; i < count; i++) sum += dist.sample(rng);
        return sum / count;
    }
}
