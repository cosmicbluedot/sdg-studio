package dev.sdg.core.generator;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.*;

/**
 * Structured Generation Quality & Audit Report emitted after every run for QA dashboards and CI/CD artifacts.
 */
@PublicApi
public record QualityReport(
        String projectName,
        long seed,
        Instant startedAt,
        long durationMs,
        long totalRowsGenerated,
        double rowsPerSecond,
        boolean allForeignKeysVerified,
        List<TableQualityStats> tables,
        List<AssertionResult> assertions,
        boolean allAssertionsPassed,
        StatisticalFidelityMonitor.FidelitySummary statisticalFidelity
) {
    public QualityReport(
            String projectName,
            long seed,
            Instant startedAt,
            long durationMs,
            long totalRowsGenerated,
            double rowsPerSecond,
            boolean allForeignKeysVerified,
            List<TableQualityStats> tables
    ) {
        this(projectName, seed, startedAt, durationMs, totalRowsGenerated, rowsPerSecond,
                allForeignKeysVerified, tables, List.of(), true, null);
    }

    public QualityReport(
            String projectName,
            long seed,
            Instant startedAt,
            long durationMs,
            long totalRowsGenerated,
            double rowsPerSecond,
            boolean allForeignKeysVerified,
            List<TableQualityStats> tables,
            List<AssertionResult> assertions,
            boolean allAssertionsPassed
    ) {
        this(projectName, seed, startedAt, durationMs, totalRowsGenerated, rowsPerSecond,
                allForeignKeysVerified, tables, assertions, allAssertionsPassed, null);
    }

    public QualityReport {
        tables = tables == null ? List.of() : List.copyOf(tables);
        assertions = assertions == null ? List.of() : List.copyOf(assertions);
    }

    public record AssertionResult(
            String name,
            String table,
            boolean passed,
            String details
    ) {}
    public record TableQualityStats(
            String table,
            TableMode mode,
            long rowsGenerated,
            long deferredUpdates,
            Map<String, Long> scenarioCounts,
            List<ColumnQualityStats> columns
    ) {}

    public record ColumnQualityStats(
            String column,
            long nonNullCount,
            long nullCount,
            double nullRate,
            long distinctCount,
            boolean distinctCapped,
            long edgeCaseCount,
            String minValue,
            String maxValue
    ) {}

    public String toJson() {
        ObjectMapper mapper = JsonMapper.builder()
                .enable(SerializationFeature.INDENT_OUTPUT)
                .build();
        return mapper.writeValueAsString(this);
    }

    public String toMarkdown() {
        StringBuilder sb = new StringBuilder();
        sb.append("# SDG Generation Quality Report\n\n");
        sb.append("- **Project**: ").append(projectName).append('\n');
        sb.append("- **Seed**: `").append(seed).append("`\n");
        sb.append("- **Total Rows**: ").append(totalRowsGenerated).append('\n');
        sb.append("- **Duration**: ").append(durationMs).append(" ms (")
                .append(String.format(Locale.ROOT, "%.0f", rowsPerSecond)).append(" rows/sec)\n");
        sb.append("- **FK Integrity Verified**: ").append(allForeignKeysVerified ? "PASS" : "FAIL").append("\n\n");

        sb.append("| Table | Mode | Rows | Deferred Updates | Scenarios |\n");
        sb.append("|---|---|---:|---:|---|\n");
        for (TableQualityStats t : tables) {
            sb.append("| `").append(t.table()).append("` | ")
                    .append(t.mode()).append(" | ")
                    .append(t.rowsGenerated()).append(" | ")
                    .append(t.deferredUpdates()).append(" | ")
                    .append(t.scenarioCounts().isEmpty() ? "-" : t.scenarioCounts()).append(" |\n");
        }
        if (!assertions.isEmpty()) {
            sb.append("\n## Quality-Gate Assertions (").append(allAssertionsPassed ? "ALL PASS" : "FAILED").append(")\n\n");
            for (AssertionResult ar : assertions) {
                sb.append("- [").append(ar.passed() ? "x" : " ").append("] **")
                        .append(ar.name()).append("** (`").append(ar.table()).append("`): ")
                        .append(ar.details()).append('\n');
            }
        }
        if (statisticalFidelity != null && !statisticalFidelity.isEmpty()) {
            boolean hasLowSample = statisticalFidelity.columnCurves().stream().anyMatch(c -> "LOW_SAMPLE".equals(c.status()))
                    || statisticalFidelity.correlations().stream().anyMatch(c -> "LOW_SAMPLE".equals(c.status()))
                    || statisticalFidelity.categoricals().stream().anyMatch(c -> "LOW_SAMPLE".equals(c.status()))
                    || statisticalFidelity.seasonals().stream().anyMatch(c -> "LOW_SAMPLE".equals(c.status()))
                    || statisticalFidelity.rules().stream().anyMatch(r -> "LOW_SAMPLE".equals(r.status()));
            String scoreLabel = statisticalFidelity.overallScorePct() != null
                    ? String.format(Locale.ROOT, "%.1f%%", statisticalFidelity.overallScorePct())
                    : (hasLowSample ? "LOW SAMPLE" : (!statisticalFidelity.rules().isEmpty() ? "RULE SUMMARY" : "DIAGNOSTICS"));
            sb.append("\n## Statistical Fidelity (").append(scoreLabel).append(")\n\n");
            if (!statisticalFidelity.columnCurves().isEmpty()) {
                sb.append("| Table.Column | Curve | Target Median | Observed Median | Target P10–P90 | Observed P10–P90 | Fidelity | Status |\n");
                sb.append("|---|---|---:|---:|---|---|---:|---|\n");
                for (var cf : statisticalFidelity.columnCurves()) {
                    sb.append(String.format(Locale.ROOT,
                            "| `%s.%s` | %s | %.2f | %.2f | %.2f–%.2f | %.2f–%.2f | %.1f%% | %s |%n",
                            cf.table(), cf.column(), cf.distribution(), cf.targetMedian(), cf.observedMedian(),
                            cf.targetP10(), cf.targetP90(), cf.observedP10(), cf.observedP90(),
                            cf.fidelityScorePct(), cf.status()));
                }
            }
            if (!statisticalFidelity.correlations().isEmpty()) {
                sb.append("\n| Table | Rule | Pair | Target r | Observed r | Fidelity | Status |\n");
                sb.append("|---|---|---|---:|---:|---:|---|\n");
                for (var cr : statisticalFidelity.correlations()) {
                    sb.append(String.format(Locale.ROOT,
                            "| `%s` | %s | `%s` ↔ `%s` | %.2f | %.2f | %.1f%% | %s |%n",
                            cr.table(), cr.ruleName(), cr.columnA(), cr.columnB(),
                            cr.targetR(), cr.observedR(), cr.fidelityScorePct(), cr.status()));
                }
            }
            if (!statisticalFidelity.categoricals().isEmpty()) {
                sb.append("\n| Table.Column | Top Expected | Top Observed | TVD | Fidelity | Status |\n");
                sb.append("|---|---|---|---:|---:|---|\n");
                for (var cf : statisticalFidelity.categoricals()) {
                    sb.append(String.format(Locale.ROOT,
                            "| `%s.%s` | %s | %s | %.3f | %.1f%% | %s |%n",
                            cf.table(), cf.column(), cf.topExpected(), cf.topObserved(),
                            cf.totalVariationDistance(), cf.fidelityScorePct(), cf.status()));
                }
            }
            if (!statisticalFidelity.seasonals().isEmpty()) {
                sb.append("\n| Table.Column | Pattern | Samples | TVD | Fidelity | Status |\n");
                sb.append("|---|---|---:|---:|---:|---|\n");
                for (var sf : statisticalFidelity.seasonals()) {
                    sb.append(String.format(Locale.ROOT,
                            "| `%s.%s` | %s | %d | %.3f | %.1f%% | %s |%n",
                            sf.table(), sf.column(), sf.distribution(), sf.sampleCount(),
                            sf.totalVariationDistance(), sf.fidelityScorePct(), sf.status()));
                }
            }
            if (!statisticalFidelity.rules().isEmpty()) {
                sb.append("\n### Business Rule Fidelity & Summary\n\n");
                sb.append("| Table | Type | Rule | Target | Observed | Samples | Match | Status |\n");
                sb.append("|---|---|---|---|---|---:|---:|---|\n");
                for (var rf : statisticalFidelity.rules()) {
                    String match = rf.fidelityScorePct() != null
                            ? String.format(Locale.ROOT, "%.1f%%", rf.fidelityScorePct())
                            : "-";
                    sb.append(String.format(Locale.ROOT,
                            "| `%s` | %s | %s | %s | %s | %d | %s | %s |%n",
                            rf.table(), rf.ruleType(), rf.ruleName(), rf.targetSummary(),
                            rf.observedSummary(), rf.sampleCount(), match, rf.status()));
                }
            }
            if (!statisticalFidelity.diagnostics().isEmpty()) {
                sb.append("\n### Diagnostics\n\n");
                for (String d : statisticalFidelity.diagnostics()) {
                    sb.append("- ").append(d).append('\n');
                }
            }
        }
        return sb.toString();
    }

    /**
     * Streaming accumulator used during generation so quality stats stay low-memory even at 100k+ rows.
     */
    static final class Accumulator {
        private static final int DISTINCT_CAP = 50_000;

        private final TableId tableId;
        private final TableMode mode;
        private long rows;
        private long deferredUpdates;
        private final Map<String, Long> scenarioCounts = new LinkedHashMap<>();
        private final Map<String, ColAcc> columns = new LinkedHashMap<>();
        private TableColumnLayout boundLayout;
        private ColAcc[] layoutColumns;
        private List<ColumnQualityStats> sealedColumns;

        Accumulator(TableId tableId, TableMode mode) {
            this.tableId = tableId;
            this.mode = mode;
        }

        void bindLayout(TableColumnLayout layout) {
            if (layout != null && boundLayout == null) {
                this.boundLayout = layout;
                this.layoutColumns = new ColAcc[layout.size()];
            }
        }

        void recordFrozenRow(GeneratedRow row, FrozenIndexedRow frozen, long edgeMask, Set<String> overflowEdgeCols) {
            rows++;
            if (row.scenarioName() != null) {
                scenarioCounts.merge(row.scenarioName(), 1L, Long::sum);
            }
            ColAcc[] cols = this.layoutColumns;
            int n = frozen.slotCount();
            for (int i = 0; i < n; i++) {
                if (!frozen.isSet(i)) continue;
                ColAcc acc = cols[i];
                if (acc == null) {
                    acc = new ColAcc();
                    cols[i] = acc;
                }
                boolean isEdge = i < 64
                        ? ((edgeMask & (1L << i)) != 0L)
                        : (overflowEdgeCols != null && overflowEdgeCols.contains(boundLayout.nameAt(i)));
                acc.record(frozen.getByIndex(i), isEdge);
            }
            Map<String, Object> overflow = frozen.overflow();
            if (overflow != null && !overflow.isEmpty()) {
                for (Map.Entry<String, Object> e : overflow.entrySet()) {
                    ColAcc acc = columns.computeIfAbsent(e.getKey(), _ -> new ColAcc());
                    acc.record(e.getValue(), overflowEdgeCols != null && overflowEdgeCols.contains(e.getKey()));
                }
            }
        }

        void recordRow(GeneratedRow row, Set<String> edgeCaseColumns) {
            rows++;
            if (row.scenarioName() != null) {
                scenarioCounts.merge(row.scenarioName(), 1L, Long::sum);
            }
            for (Map.Entry<String, Object> e : row.values().entrySet()) {
                ColAcc acc = columns.computeIfAbsent(e.getKey(), _ -> new ColAcc());
                acc.record(e.getValue(), edgeCaseColumns.contains(e.getKey()));
            }
        }

        void incrementDeferredUpdates() {
            deferredUpdates++;
        }

        /**
         * Finalizes column statistics and releases per-column {@code distinct} HashSet buffers
         * immediately after a table completes, preventing O(tables * columns * DISTINCT_CAP) heap growth.
         */
        void sealColumns() {
            if (sealedColumns != null) return;
            List<ColumnQualityStats> colStats = new ArrayList<>(
                    (layoutColumns != null ? layoutColumns.length : 0) + columns.size());
            if (layoutColumns != null) {
                for (int i = 0; i < layoutColumns.length; i++) {
                    if (layoutColumns[i] != null) {
                        colStats.add(layoutColumns[i].build(boundLayout.nameAt(i)));
                        layoutColumns[i] = null;
                    }
                }
                layoutColumns = null;
            }
            for (Map.Entry<String, ColAcc> e : columns.entrySet()) {
                colStats.add(e.getValue().build(e.getKey()));
            }
            sealedColumns = List.copyOf(colStats);
            columns.clear();
        }

        TableQualityStats build() {
            if (sealedColumns == null && layoutColumns != null) {
                sealColumns();
            }
            List<ColumnQualityStats> colStats = sealedColumns != null
                    ? sealedColumns
                    : columns.entrySet().stream()
                            .map(e -> e.getValue().build(e.getKey()))
                            .toList();
            return new TableQualityStats(
                    tableId.qualifiedName(), mode, rows, deferredUpdates,
                    Map.copyOf(scenarioCounts), colStats
            );
        }

        private static final class ColAcc {
            long nonNull;
            long nulls;
            long edgeCases;
            boolean capped;
            Set<Object> distinct = new HashSet<>();
            Comparable<Object> minComparable;
            Comparable<Object> maxComparable;
            String minStr;
            String maxStr;

            @SuppressWarnings("unchecked")
            void record(Object val, boolean isEdge) {
                if (isEdge) edgeCases++;
                if (val == null) {
                    nulls++;
                    return;
                }
                nonNull++;
                if (!capped) {
                    if (distinct.size() < DISTINCT_CAP) {
                        distinct.add(val);
                    } else {
                        capped = true;
                        distinct = null; // release 50k-entry distinct buffer immediately once capped
                    }
                }
                if (val instanceof Comparable<?> c) {
                    try {
                        Comparable<Object> comp = (Comparable<Object>) c;
                        if (minComparable == null || comp.compareTo(minComparable) < 0) {
                            minComparable = comp;
                            minStr = val.toString();
                        }
                        if (maxComparable == null || comp.compareTo(maxComparable) > 0) {
                            maxComparable = comp;
                            maxStr = val.toString();
                        }
                    } catch (ClassCastException ignored) {
                        // mixed types in column
                    }
                }
            }

            ColumnQualityStats build(String name) {
                long total = nonNull + nulls;
                double nullRate = total == 0 ? 0.0 : Math.round(((double) nulls / total) * 10000.0) / 10000.0;
                long distinctCount = capped ? DISTINCT_CAP : distinct.size();
                return new ColumnQualityStats(
                        name, nonNull, nulls, nullRate, distinctCount, capped, edgeCases, minStr, maxStr
                );
            }
        }
    }
}
