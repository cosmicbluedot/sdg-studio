package dev.sdg.core.generator;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.stats.StatisticalFidelityMonitor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Evaluates configured post-generation quality gates (row counts, null rates, distinct cardinalities,
 * and multivariate Sliced Wasserstein-2 thresholds) against {@link QualityReport.TableQualityStats}
 * and {@link StatisticalFidelityMonitor.FidelitySummary}.
 */
final class QualityAssertionEvaluator {

    private QualityAssertionEvaluator() {}

    static List<QualityReport.AssertionResult> evaluate(
            List<ProjectConfig.AssertionConfig> assertions,
            List<QualityReport.TableQualityStats> tableStats
    ) {
        return evaluate(assertions, tableStats, null);
    }

    static List<QualityReport.AssertionResult> evaluate(
            List<ProjectConfig.AssertionConfig> assertions,
            List<QualityReport.TableQualityStats> tableStats,
            StatisticalFidelityMonitor.FidelitySummary fidelitySummary
    ) {
        if (assertions == null || assertions.isEmpty()) return List.of();
        List<QualityReport.AssertionResult> results = new ArrayList<>();
        for (ProjectConfig.AssertionConfig a : assertions) {
            String label = (a.getName() != null && !a.getName().isBlank()) ? a.getName() : "Assertion on " + a.getTable();
            QualityReport.TableQualityStats stats = tableStats.stream()
                    .filter(ts -> a.getTable() != null && (ts.table().equalsIgnoreCase(a.getTable())
                            || ts.table().endsWith("::" + a.getTable())
                            || ts.table().endsWith("." + a.getTable())))
                    .findFirst()
                    .orElse(null);
            if (stats == null) {
                results.add(new QualityReport.AssertionResult(label, String.valueOf(a.getTable()), false, "Table not found in generated run"));
                continue;
            }
            List<String> failures = new ArrayList<>();
            List<String> notes = new ArrayList<>();
            if (a.getMinRows() != null && stats.rowsGenerated() < a.getMinRows()) {
                failures.add("rows=" + stats.rowsGenerated() + " < minRows=" + a.getMinRows());
            }
            if (a.getMaxRows() != null && stats.rowsGenerated() > a.getMaxRows()) {
                failures.add("rows=" + stats.rowsGenerated() + " > maxRows=" + a.getMaxRows());
            }
            if (a.getColumn() != null && !a.getColumn().isBlank()) {
                QualityReport.ColumnQualityStats col = stats.columns().stream()
                        .filter(c -> c.column().equalsIgnoreCase(a.getColumn()))
                        .findFirst()
                        .orElse(null);
                if (col == null) {
                    failures.add("column '" + a.getColumn() + "' not found");
                } else {
                    if (a.getMaxNullRate() != null && col.nullRate() > a.getMaxNullRate()) {
                        failures.add(a.getColumn() + " nullRate=" + col.nullRate() + " > maxNullRate=" + a.getMaxNullRate());
                    }
                    if (a.getMinDistinct() != null && col.distinctCount() < a.getMinDistinct()) {
                        failures.add(a.getColumn() + " distinct=" + col.distinctCount() + " < minDistinct=" + a.getMinDistinct());
                    }
                }
            }
            if (a.getMaxSlicedWasserstein() != null) {
                StatisticalFidelityMonitor.SlicedWassersteinFidelity sw = findMultivariateFidelity(
                        fidelitySummary, stats.table(), a.getTable());
                if (sw == null || sw.columns().size() < 2 || "SKIPPED".equals(sw.status())) {
                    notes.add("< 2 numeric columns; skipped SW2");
                } else if (sw.sw2Distance() > a.getMaxSlicedWasserstein()) {
                    failures.add(String.format(Locale.ROOT,
                            "sw2Distance=%.4f > maxSlicedWasserstein=%.4f",
                            sw.sw2Distance(), a.getMaxSlicedWasserstein()));
                } else {
                    notes.add(String.format(Locale.ROOT,
                            "sw2Distance=%.4f <= maxSlicedWasserstein=%.4f",
                            sw.sw2Distance(), a.getMaxSlicedWasserstein()));
                }
            }
            if (failures.isEmpty()) {
                String details = notes.isEmpty()
                        ? "Passed (" + stats.rowsGenerated() + " rows)"
                        : "Passed (" + stats.rowsGenerated() + " rows; " + String.join("; ", notes) + ")";
                results.add(new QualityReport.AssertionResult(label, stats.table(), true, details));
            } else {
                results.add(new QualityReport.AssertionResult(label, stats.table(), false, String.join("; ", failures)));
            }
        }
        return List.copyOf(results);
    }

    private static StatisticalFidelityMonitor.SlicedWassersteinFidelity findMultivariateFidelity(
            StatisticalFidelityMonitor.FidelitySummary summary,
            String qualifiedTable,
            String configuredTable
    ) {
        if (summary == null || summary.multivariateFidelity().isEmpty()) {
            return null;
        }
        for (StatisticalFidelityMonitor.SlicedWassersteinFidelity sw : summary.multivariateFidelity()) {
            if (sw.table() != null && (sw.table().equalsIgnoreCase(qualifiedTable)
                    || (configuredTable != null && (sw.table().equalsIgnoreCase(configuredTable)
                    || sw.table().endsWith("::" + configuredTable)
                    || sw.table().endsWith("." + configuredTable))))) {
                return sw;
            }
        }
        return null;
    }
}
