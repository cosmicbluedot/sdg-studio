package dev.sdg.core.view;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.ProjectConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable data models for SQL View-Driven Data Synthesis: view analysis AST summaries,
 * predicate enforcement classifications, compilation options, and preview synthesis plans.
 */
@PublicApi
public final class ViewSynthesisModels {

    private static final int DEFAULT_SCENARIO_COUNT = 20;
    private static final int DEFAULT_PREVIEW_ROWS = 20;
    private static final int MAX_PREVIEW_ROWS = 200;
    private static final long DEFAULT_SEED = 42L;

    private ViewSynthesisModels() {}

    /**
     * Enforcement classification for an extracted SQL view predicate or clause.
     */
    public enum PredicateStatus {
        /** Compiled directly into deterministic SDG column, invariant, or cardinality rules. */
        ENFORCED,
        /** Best-effort structural approximation (e.g., HAVING aggregate floors, partial OR/LIKE). */
        APPROXIMATED,
        /** Cannot be compiled automatically; surfaced transparently for manual authoring. */
        UNSUPPORTED_MANUAL
    }

    /**
     * Strategy for applying compiled view constraints to a {@link ProjectConfig}.
     */
    public enum ApplyMode {
        /** Merge derived column, invariant, and cardinality rules directly into project table rules. */
        MERGE_PROJECT_RULES,
        /** Preserve base column rules and append/replace a named ScenarioConfig per affected table. */
        SAVE_SCENARIO
    }

    /**
     * Relational join kind extracted from a SQL view definition.
     */
    public enum ViewJoinKind {
        INNER,
        LEFT,
        RIGHT,
        FULL,
        CROSS,
        /** {@code LEFT JOIN child ON ... WHERE child.key IS NULL} anti-join requiring zero matching children. */
        ANTI_LEFT
    }

    public record ViewJoinEdge(
            String leftTable,
            String leftColumn,
            String rightTable,
            String rightColumn,
            ViewJoinKind kind,
            String rawCondition
    ) {
        public ViewJoinEdge {
            kind = kind == null ? ViewJoinKind.INNER : kind;
            rawCondition = rawCondition == null ? "" : rawCondition;
        }
    }

    public record ViewProjection(
            String outputAlias,
            String sourceTable,
            String sourceColumn,
            String rawExpression
    ) {
        public ViewProjection {
            outputAlias = outputAlias == null ? "" : outputAlias;
            rawExpression = rawExpression == null ? "" : rawExpression;
        }
    }

    public record ViewPredicate(
            String rawSql,
            String targetTable,
            String targetColumn,
            String operator,
            List<String> literalValues,
            String rhsTable,
            String rhsColumn,
            PredicateStatus status,
            String compiledRuleSummary
    ) {
        public ViewPredicate {
            rawSql = rawSql == null ? "" : rawSql;
            operator = operator == null ? "" : operator;
            literalValues = literalValues == null ? List.of() : List.copyOf(literalValues);
            status = status == null ? PredicateStatus.UNSUPPORTED_MANUAL : status;
            compiledRuleSummary = compiledRuleSummary == null ? "" : compiledRuleSummary;
        }
    }

    public record ViewAnalysis(
            String viewName,
            List<String> referencedTables,
            List<String> unmappedTables,
            List<ViewJoinEdge> joins,
            List<ViewProjection> projections,
            List<ViewPredicate> predicates,
            List<String> groupByColumns,
            List<String> warnings
    ) {
        public ViewAnalysis {
            viewName = (viewName == null || viewName.isBlank()) ? "ad_hoc_view" : viewName.trim();
            referencedTables = referencedTables == null ? List.of() : List.copyOf(referencedTables);
            unmappedTables = unmappedTables == null ? List.of() : List.copyOf(unmappedTables);
            joins = joins == null ? List.of() : List.copyOf(joins);
            projections = projections == null ? List.of() : List.copyOf(projections);
            predicates = predicates == null ? List.of() : List.copyOf(predicates);
            groupByColumns = groupByColumns == null ? List.of() : List.copyOf(groupByColumns);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    public record ViewSynthesisOptions(
            ApplyMode applyMode,
            String scenarioName,
            int scenarioCount,
            int previewRows,
            long seed
    ) {
        public ViewSynthesisOptions {
            applyMode = applyMode == null ? ApplyMode.MERGE_PROJECT_RULES : applyMode;
            scenarioName = (scenarioName == null || scenarioName.isBlank()) ? null : scenarioName.trim();
            scenarioCount = scenarioCount <= 0 ? DEFAULT_SCENARIO_COUNT : scenarioCount;
            previewRows = previewRows <= 0 ? DEFAULT_PREVIEW_ROWS : Math.min(previewRows, MAX_PREVIEW_ROWS);
        }

        public static ViewSynthesisOptions defaults() {
            return new ViewSynthesisOptions(
                    ApplyMode.MERGE_PROJECT_RULES,
                    null,
                    DEFAULT_SCENARIO_COUNT,
                    DEFAULT_PREVIEW_ROWS,
                    DEFAULT_SEED
            );
        }

        public String effectiveScenarioName(String viewName) {
            if (scenarioName != null && !scenarioName.isBlank()) {
                return scenarioName;
            }
            return "view_" + sanitizeViewIdentifier(viewName);
        }

        private static String sanitizeViewIdentifier(String raw) {
            if (raw == null || raw.isBlank()) {
                return "ad_hoc_view";
            }
            String lower = raw.trim().toLowerCase(Locale.ROOT);
            StringBuilder sb = new StringBuilder(lower.length());
            boolean lastUnderscore = false;
            for (int i = 0; i < lower.length(); i++) {
                char c = lower.charAt(i);
                if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                    sb.append(c);
                    lastUnderscore = false;
                } else if (!lastUnderscore && !sb.isEmpty()) {
                    sb.append('_');
                    lastUnderscore = true;
                }
            }
            int end = sb.length();
            while (end > 0 && sb.charAt(end - 1) == '_') {
                end--;
            }
            return end == 0 ? "ad_hoc_view" : sb.substring(0, end);
        }
    }

    public record ViewSynthesisPlan(
            String viewName,
            ApplyMode applyMode,
            List<String> baseTables,
            List<String> requiredParentTables,
            ViewAnalysis analysis,
            ProjectConfig compiledConfig,
            List<String> validationIssues,
            List<String> appliedRuleSummaries,
            List<String> previewColumns,
            List<Map<String, Object>> previewViewRows,
            int matchedRows,
            int evaluatedRows,
            Map<String, List<Map<String, Object>>> previewBaseTableRows
    ) {
        public ViewSynthesisPlan {
            viewName = (viewName == null || viewName.isBlank()) ? "ad_hoc_view" : viewName.trim();
            applyMode = applyMode == null ? ApplyMode.MERGE_PROJECT_RULES : applyMode;
            baseTables = baseTables == null ? List.of() : List.copyOf(baseTables);
            requiredParentTables = requiredParentTables == null ? List.of() : List.copyOf(requiredParentTables);
            validationIssues = validationIssues == null ? List.of() : List.copyOf(validationIssues);
            appliedRuleSummaries = appliedRuleSummaries == null ? List.of() : List.copyOf(appliedRuleSummaries);
            previewColumns = previewColumns == null ? List.of() : List.copyOf(previewColumns);
            previewViewRows = copyRows(previewViewRows);
            previewBaseTableRows = copyTableRows(previewBaseTableRows);
        }

        private static List<Map<String, Object>> copyRows(List<Map<String, Object>> rows) {
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            List<Map<String, Object>> out = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) {
                out.add(row == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(row)));
            }
            return Collections.unmodifiableList(out);
        }

        private static Map<String, List<Map<String, Object>>> copyTableRows(
                Map<String, List<Map<String, Object>>> byTable
        ) {
            if (byTable == null || byTable.isEmpty()) {
                return Map.of();
            }
            Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>(byTable.size());
            for (Map.Entry<String, List<Map<String, Object>>> entry : byTable.entrySet()) {
                out.put(entry.getKey(), copyRows(entry.getValue()));
            }
            return Collections.unmodifiableMap(out);
        }
    }
}
