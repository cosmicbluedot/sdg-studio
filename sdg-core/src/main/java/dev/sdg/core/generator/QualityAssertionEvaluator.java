package dev.sdg.core.generator;

import dev.sdg.core.config.ProjectConfig;

import java.util.ArrayList;
import java.util.List;

/**
 * Evaluates configured post-generation quality gates (row counts, null rates, distinct cardinalities)
 * against the generated {@link QualityReport.TableQualityStats}.
 */
final class QualityAssertionEvaluator {

    private QualityAssertionEvaluator() {}

    static List<QualityReport.AssertionResult> evaluate(
            List<ProjectConfig.AssertionConfig> assertions,
            List<QualityReport.TableQualityStats> tableStats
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
            if (failures.isEmpty()) {
                results.add(new QualityReport.AssertionResult(label, stats.table(), true,
                        "Passed (" + stats.rowsGenerated() + " rows)"));
            } else {
                results.add(new QualityReport.AssertionResult(label, stats.table(), false, String.join("; ", failures)));
            }
        }
        return List.copyOf(results);
    }
}
