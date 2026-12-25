package dev.sdg.core.profiler;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.profiler.StatisticalProfile.ColumnStatProfile;
import dev.sdg.core.profiler.StatisticalProfile.PiiFinding;
import dev.sdg.core.profiler.StatisticalProfile.PrivacySettings;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.DiscreteGaussianSampler.EntropySource;
import dev.sdg.core.stats.DistributionFitter;
import dev.sdg.core.stats.EmpiricalQuantileDistribution;
import dev.sdg.core.stats.ZcdpBudgetLedger;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Finalizes a single {@link ColumnAccumulator} into a zero-PII {@link ColumnStatProfile},
 * performing hybrid PII classification, numeric quantile extraction and distribution fitting,
 * temporal seasonality profiling, categorical histogram suppression/privatization, and immediate
 * disposal of raw sample buffers.
 */
final class ColumnProfileBuilder {

    private static final double[] QUANTILE_GRID = {
            0.0, 0.01, 0.05, 0.10, 0.20, 0.30, 0.40, 0.50, 0.60, 0.70, 0.80, 0.90, 0.95, 0.99, 1.0
    };

    record ColumnBuildResult(
            ColumnStatProfile profile,
            PiiFinding piiFinding,
            boolean piiHistogramSuppressed
    ) {}

    private record NumericSummary(
            Double zeroRate,
            Double min,
            Double max,
            Double mean,
            Double stdDev,
            List<ColumnRuleConfig.QuantilePoint> quantiles,
            String recDist,
            Double fitScore
    ) {
        static final NumericSummary EMPTY = new NumericSummary(null, null, null, null, null, null, null, null);
    }

    private record TemporalSummary(
            String minDate,
            String maxDate,
            List<Double> dowWeights,
            List<Double> monthWeights,
            List<Double> hourWeights
    ) {
        static final TemporalSummary EMPTY = new TemporalSummary(null, null, null, null, null);
    }

    private record CategoricalSummary(
            Map<String, Long> categoryCounts,
            boolean histSuppressed,
            boolean piiSuppressed
    ) {
        static final CategoricalSummary EMPTY = new CategoricalSummary(null, false, false);
    }

    private final TableDef table;
    private final PrivacySettings privacy;
    private final ZcdpBudgetLedger ledger;
    private final EntropySource entropy;

    ColumnProfileBuilder(TableDef table, PrivacySettings privacy, ZcdpBudgetLedger ledger, EntropySource entropy) {
        this.table = table;
        this.privacy = privacy;
        this.ledger = ledger;
        this.entropy = entropy;
    }

    ColumnBuildResult build(
            ColumnAccumulator st,
            long observedRows,
            long releasedRowCount,
            int reservoirSize,
            double colRho
    ) {
        Optional<PiiFinding> maybePii = PiiClassifier.classifyColumn(table, st.col(), st.piiSamples());
        // Immediately discard raw in-memory PII samples after classification
        st.clearPiiSamples();

        PiiFinding finding = maybePii.orElse(null);
        DataMasker.MaskStrategy piiStrategy = finding != null ? finding.strategy() : null;

        boolean dp = privacy.differentialPrivacyEnabled();
        String colPrefix = table.id().qualifiedName() + "." + st.col().name();

        long releasedNonNull = dp
                ? Math.min(releasedRowCount, PrivacyReleaseSupport.noisedCount(
                        st.nonNull(), ledger, colRho * 0.10, colPrefix + ".nonNull", entropy))
                : st.nonNull();
        double rawNullRate = observedRows > 0 ? (double) (observedRows - st.nonNull()) / observedRows : 0.0;
        double nullRate = PrivacyReleaseSupport.releaseRate(
                rawNullRate, observedRows, dp, ledger, colRho * 0.10, colPrefix + ".nullRate", entropy);

        long rawDistinct = st.distinctCount();
        long releasedDistinct = dp
                ? PrivacyReleaseSupport.noisedCount(rawDistinct, ledger, colRho * 0.10, colPrefix + ".distinct", entropy)
                : rawDistinct;
        st.clearDistinct();

        NumericSummary num = NumericSummary.EMPTY;
        TemporalSummary temp = TemporalSummary.EMPTY;
        CategoricalSummary cat = CategoricalSummary.EMPTY;

        if (st.isNumeric() && st.nonNull() > 0 && st.numericReservoir() != null) {
            num = buildNumericSummary(st, reservoirSize, colPrefix, colRho);
        } else if (st.isTemporal() && st.nonNull() > 0 && st.minDate() != null && st.maxDate() != null) {
            temp = buildTemporalSummary(st, piiStrategy, colPrefix, colRho);
        } else if ((st.isText() || st.isBooleanCol()) && st.nonNull() > 0) {
            cat = buildCategoricalSummary(st, piiStrategy != null, colPrefix, colRho);
        }

        ColumnStatProfile profile = new ColumnStatProfile(
                st.col().name(),
                st.col().logicalType().name(),
                releasedNonNull,
                nullRate,
                releasedDistinct,
                num.zeroRate(),
                num.min(), num.max(), num.mean(), num.stdDev(),
                num.quantiles(),
                num.recDist(), num.fitScore(),
                cat.categoryCounts(),
                temp.minDate(), temp.maxDate(),
                temp.dowWeights(), temp.monthWeights(), temp.hourWeights(),
                piiStrategy != null ? piiStrategy.name() : null,
                cat.histSuppressed()
        );
        return new ColumnBuildResult(profile, finding, cat.piiSuppressed());
    }

    private NumericSummary buildNumericSummary(
            ColumnAccumulator st,
            int reservoirSize,
            String colPrefix,
            double colRho
    ) {
        boolean dp = privacy.differentialPrivacyEnabled();
        int k = privacy.kAnonymityThreshold();

        double[] sample = extractFinite(st.numericReservoir(), reservoirSize);
        double rawZeroRate = (double) st.zeros() / st.nonNull();
        double zeroRate = PrivacyReleaseSupport.releaseRate(
                rawZeroRate, st.nonNull(), dp, ledger, colRho * 0.15, colPrefix + ".zeroRate", entropy);

        if (sample.length >= 2) {
            boolean hurdle = rawZeroRate >= 0.15 && rawZeroRate < 1.0;
            double[] active = hurdle ? Arrays.stream(sample).filter(v -> v != 0.0).sorted().toArray() : sample;
            Arrays.sort(sample);
            if (active.length >= 2) {
                double[] qVals;
                if (dp) {
                    qVals = PrivacyReleaseSupport.privatizeQuantiles(
                            active, QUANTILE_GRID, false, k, ledger, colRho * 0.55, colPrefix + ".quantiles", entropy);
                } else {
                    qVals = new double[QUANTILE_GRID.length];
                    for (int qi = 0; qi < QUANTILE_GRID.length; qi++) {
                        qVals[qi] = sortedPercentile(active, QUANTILE_GRID[qi]);
                    }
                }
                List<ColumnRuleConfig.QuantilePoint> qList = new ArrayList<>(QUANTILE_GRID.length);
                for (int qi = 0; qi < QUANTILE_GRID.length; qi++) {
                    qList.add(new ColumnRuleConfig.QuantilePoint(QUANTILE_GRID[qi], PrivacyReleaseSupport.round4(qVals[qi])));
                }

                double min, max, mean, stdDev;
                if (dp) {
                    min = PrivacyReleaseSupport.round4(qVals[0]);
                    max = PrivacyReleaseSupport.round4(qVals[qVals.length - 1]);
                    double sum = 0.0, sumSq = 0.0;
                    for (double v : qVals) { sum += v; sumSq += v * v; }
                    double m = sum / qVals.length;
                    double sd = Math.sqrt(Math.max(0.0, sumSq / qVals.length - m * m));
                    mean = PrivacyReleaseSupport.round4(m);
                    stdDev = PrivacyReleaseSupport.round4(sd);
                } else {
                    min = PrivacyReleaseSupport.round4(st.rawMin());
                    max = PrivacyReleaseSupport.round4(st.rawMax());
                    mean = PrivacyReleaseSupport.round4(st.welfordMean());
                    stdDev = PrivacyReleaseSupport.round4(
                            st.nonNull() > 1 ? Math.sqrt(st.welfordM2() / (st.nonNull() - 1)) : 0.0
                    );
                }

                // Fit curve from privatized quantiles when DP enabled so fit cannot leak raw outliers
                DistributionFitter.FitResult fit;
                if (dp) {
                    List<EmpiricalQuantileDistribution.Quantile> eqs = new ArrayList<>(qList.size());
                    for (ColumnRuleConfig.QuantilePoint qp : qList) {
                        eqs.add(new EmpiricalQuantileDistribution.Quantile(qp.getP(), qp.getValue()));
                    }
                    fit = DistributionFitter.fitFromQuantiles(eqs, hurdle ? zeroRate : 0.0);
                } else {
                    fit = DistributionFitter.fitFromSamples(sample, false);
                }
                return new NumericSummary(
                        zeroRate, min, max, mean, stdDev, qList,
                        fit.recommendedDistribution(), fit.fitScorePct()
                );
            }
        }
        if (!dp) {
            return new NumericSummary(
                    zeroRate,
                    PrivacyReleaseSupport.round4(st.rawMin()),
                    PrivacyReleaseSupport.round4(st.rawMax()),
                    PrivacyReleaseSupport.round4(st.welfordMean()),
                    0.0,
                    null,
                    "UNIFORM",
                    100.0
            );
        }
        return new NumericSummary(zeroRate, null, null, null, null, null, null, null);
    }

    private TemporalSummary buildTemporalSummary(
            ColumnAccumulator st,
            DataMasker.MaskStrategy piiStrategy,
            String colPrefix,
            double colRho
    ) {
        boolean dp = privacy.differentialPrivacyEnabled();

        LocalDate dMin = st.minDate();
        LocalDate dMax = st.maxDate();
        if (piiStrategy == DataMasker.MaskStrategy.DATE_SHIFT) {
            // Coarsen DOB bounds to full year boundaries so individual birthdays never leak
            dMin = LocalDate.of(dMin.getYear(), 1, 1);
            dMax = LocalDate.of(dMax.getYear(), 12, 31);
        } else if (dp) {
            long s1 = PrivacyReleaseSupport.noisedDayShift(ledger, colRho * 0.125, colPrefix + ".minDate", entropy);
            long s2 = PrivacyReleaseSupport.noisedDayShift(ledger, colRho * 0.125, colPrefix + ".maxDate", entropy);
            dMin = dMin.plusDays(s1);
            dMax = dMax.plusDays(s2);
            if (dMax.isBefore(dMin)) dMax = dMin;
        }
        List<Double> dowW = null;
        List<Double> monthW = null;
        List<Double> hourW = null;
        if (st.nonNull() >= 50) {
            dowW = PrivacyReleaseSupport.normalizeSeasonal(
                    st.dowCounts(), dp, ledger, colRho * 0.15, colPrefix + ".dow", 1.25, entropy);
            monthW = PrivacyReleaseSupport.normalizeSeasonal(
                    st.monthCounts(), dp, ledger, colRho * 0.15, colPrefix + ".month", 1.25, entropy);
            if (st.hasTimeComponent()) {
                hourW = PrivacyReleaseSupport.normalizeSeasonal(
                        st.hourCounts(), dp, ledger, colRho * 0.15, colPrefix + ".hour", 1.35, entropy);
            }
        }
        return new TemporalSummary(dMin.toString(), dMax.toString(), dowW, monthW, hourW);
    }

    private CategoricalSummary buildCategoricalSummary(
            ColumnAccumulator st,
            boolean isPii,
            String colPrefix,
            double colRho
    ) {
        boolean dp = privacy.differentialPrivacyEnabled();
        int k = privacy.kAnonymityThreshold();
        int maxEnum = privacy.maxEnumCardinality();

        Map<String, Long> categoryCounts = null;
        boolean histSuppressed = false;
        boolean piiSuppressed = false;

        if (isPii && privacy.suppressPiiHistograms()) {
            histSuppressed = true;
            piiSuppressed = true;
        } else if (!st.freqOverflow() && !st.freq().isEmpty() && st.freq().size() <= maxEnum) {
            Map<String, Long> privatized = PrivacyReleaseSupport.privatizeCounts(
                    st.freq(), dp, ledger, colRho * 0.70, colPrefix + ".categories", k, entropy);
            if (!privatized.isEmpty()) {
                categoryCounts = privatized;
            }
        } else if (st.freqOverflow() || st.freq().size() > maxEnum) {
            // High-cardinality text — never emit raw values
            histSuppressed = true;
        }
        st.clearFrequencies();
        return new CategoricalSummary(categoryCounts, histSuppressed, piiSuppressed);
    }

    private static double[] extractFinite(double[] src, int len) {
        double[] tmp = new double[len];
        int n = 0;
        for (int i = 0; i < len; i++) {
            if (Double.isFinite(src[i])) tmp[n++] = src[i];
        }
        return Arrays.copyOf(tmp, n);
    }

    private static double sortedPercentile(double[] sorted, double p) {
        if (sorted.length == 0) return 0.0;
        if (sorted.length == 1) return sorted[0];
        double clamped = Math.clamp(p, 0.0, 1.0);
        double pos = clamped * (sorted.length - 1);
        int lo = (int) Math.floor(pos);
        int hi = Math.min(sorted.length - 1, lo + 1);
        double frac = pos - lo;
        return sorted[lo] * (1.0 - frac) + sorted[hi] * frac;
    }
}
