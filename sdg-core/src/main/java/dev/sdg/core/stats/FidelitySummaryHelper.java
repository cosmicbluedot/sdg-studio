package dev.sdg.core.stats;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Package-private summary builder extracted from {@link StatisticalFidelityMonitor}
 * to keep {@link StatisticalFidelityMonitor} compact.
 */
final class FidelitySummaryHelper {

    private FidelitySummaryHelper() {}

    static StatisticalFidelityMonitor.FidelitySummary buildSummary(
            List<ColumnFidelityTrackers.ColumnTracker> columnTrackers,
            List<ColumnFidelityTrackers.PairTracker> pairTrackers,
            List<ColumnFidelityTrackers.CategoricalTracker> catTrackers,
            List<ColumnFidelityTrackers.SeasonalTracker> seasonalTrackers,
            List<StatisticalFidelityMonitor.RuleFidelitySupplier> ruleSuppliers,
            List<StatisticalFidelityMonitor.RuleFidelity> staticRules,
            List<MultivariateFidelityTracker> multivariateTrackers,
            Map<String, StatisticalFidelityMonitor.RetryTracker> retryTrackers
    ) {
        List<StatisticalFidelityMonitor.ColumnFidelity> colResults = new ArrayList<>();
        List<StatisticalFidelityMonitor.CorrelationFidelity> corrResults = new ArrayList<>();
        List<StatisticalFidelityMonitor.CategoricalFidelity> catResults = new ArrayList<>();
        List<StatisticalFidelityMonitor.SeasonalFidelity> seasonalResults = new ArrayList<>();
        List<StatisticalFidelityMonitor.RuleFidelity> ruleResults = new ArrayList<>();
        List<StatisticalFidelityMonitor.SlicedWassersteinFidelity> mvResults = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();
        double scoreSum = 0.0;
        int scoreCount = 0;

        for (ColumnFidelityTrackers.ColumnTracker ct : columnTrackers) {
            StatisticalFidelityMonitor.ColumnFidelity cf = ct.evaluate();
            if (cf != null) {
                colResults.add(cf);
                if (!"LOW_SAMPLE".equals(cf.status())) {
                    scoreSum += cf.fidelityScorePct();
                    scoreCount++;
                }
            }
        }
        for (ColumnFidelityTrackers.PairTracker pt : pairTrackers) {
            StatisticalFidelityMonitor.CorrelationFidelity cf = pt.evaluate();
            if (cf != null) {
                corrResults.add(cf);
                if (!"LOW_SAMPLE".equals(cf.status())) {
                    scoreSum += cf.fidelityScorePct();
                    scoreCount++;
                }
            }
        }
        for (ColumnFidelityTrackers.CategoricalTracker ct : catTrackers) {
            StatisticalFidelityMonitor.CategoricalFidelity cf = ct.evaluate();
            if (cf != null) {
                catResults.add(cf);
                if (!"LOW_SAMPLE".equals(cf.status())) {
                    scoreSum += cf.fidelityScorePct();
                    scoreCount++;
                }
            }
        }
        for (ColumnFidelityTrackers.SeasonalTracker st : seasonalTrackers) {
            StatisticalFidelityMonitor.SeasonalFidelity sf = st.evaluate();
            if (sf != null) {
                seasonalResults.add(sf);
                if (!"LOW_SAMPLE".equals(sf.status())) {
                    scoreSum += sf.fidelityScorePct();
                    scoreCount++;
                }
            }
        }
        for (StatisticalFidelityMonitor.RuleFidelitySupplier sup : ruleSuppliers) {
            StatisticalFidelityMonitor.RuleFidelity rf = sup.evaluate();
            if (rf != null) {
                ruleResults.add(rf);
                if (rf.fidelityScorePct() != null && ("PASS".equals(rf.status()) || "DRIFT".equals(rf.status()))) {
                    scoreSum += rf.fidelityScorePct();
                    scoreCount++;
                }
            }
        }
        for (StatisticalFidelityMonitor.RuleFidelity rf : staticRules) {
            ruleResults.add(rf);
            if (rf.fidelityScorePct() != null && ("PASS".equals(rf.status()) || "DRIFT".equals(rf.status()))) {
                scoreSum += rf.fidelityScorePct();
                scoreCount++;
            }
        }
        for (MultivariateFidelityTracker mv : multivariateTrackers) {
            StatisticalFidelityMonitor.SlicedWassersteinFidelity swf = mv.evaluate();
            if (swf != null) {
                mvResults.add(swf);
                if (!"LOW_SAMPLE".equals(swf.status()) && !"SKIPPED".equals(swf.status())) {
                    scoreSum += swf.fidelityScorePct();
                    scoreCount++;
                }
            }
        }
        for (Map.Entry<String, StatisticalFidelityMonitor.RetryTracker> e : retryTrackers.entrySet()) {
            StatisticalFidelityMonitor.RetryTracker rt = e.getValue();
            if (rt.totalRows >= 20 && rt.retriedRows > 0) {
                double retryPct = (rt.retriedRows * 100.0) / rt.totalRows;
                if (retryPct > 5.0) {
                    diagnostics.add(String.format(Locale.ROOT,
                            "%s: %.1f%% of rows required retry (%d/%d, avg %.2f attempts/row) — check whether a tight row check or unique key constraint conflicts with a column rule or curve.",
                            e.getKey(), retryPct, rt.retriedRows, rt.totalRows,
                            (double) rt.totalAttempts / rt.totalRows));
                }
            }
        }

        Double overall = scoreCount > 0 ? StatisticalFidelityMonitor.round1(scoreSum / scoreCount) : null;
        return new StatisticalFidelityMonitor.FidelitySummary(
                overall,
                List.copyOf(colResults),
                List.copyOf(corrResults),
                List.copyOf(catResults),
                List.copyOf(seasonalResults),
                List.copyOf(ruleResults),
                List.copyOf(mvResults),
                List.copyOf(diagnostics)
        );
    }
}
