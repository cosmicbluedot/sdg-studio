package dev.sdg.core.generator;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.*;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.SubsetGraphPlanner;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Bounded, deterministic, zero-JDBC in-memory preview engine for instant UI feedback.
 * <p>
 * Shallow-clones {@link ProjectConfig} via {@link PreviewConfigCloner} without YAML round-trips,
 * scopes generation to a focus table and its mandatory FK ancestor chain when requested,
 * clamps row counts and cardinalities, proportionally scales QA scenarios, converts
 * {@link TableMode#EXISTING_DB} tables to in-memory synthesis with warnings, enforces a
 * cooperative deadline timeout, and inspects captured raw rows via {@link PreviewViolationInspector}.
 */
@PublicApi
public final class InMemoryPreviewRunner {

    private static final int DEFAULT_MAX_ROWS = 25;
    private static final int MIN_MAX_ROWS = 1;
    private static final int MAX_MAX_ROWS = 50;
    private static final int DEFAULT_MICRO_ROWS = 5;
    private static final int MAX_MICRO_ROWS = 25;
    private static final long DEFAULT_TIMEOUT_MILLIS = 5_000L;
    private static final long MIN_TIMEOUT_MILLIS = 500L;
    private static final long MAX_TIMEOUT_MILLIS = 15_000L;

    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();
    private final DependencyPlanner planner = new DependencyPlanner();

    /** Execution controls for an in-memory preview run. */
    public record PreviewOptions(
            String focusTable,
            Long seedOverride,
            int maxRowsPerTable,
            long timeoutMillis,
            List<String> subsetTables,
            boolean includeChildTables
    ) {
        public PreviewOptions {
            focusTable = (focusTable == null || focusTable.isBlank()) ? null : focusTable.trim();
            maxRowsPerTable = maxRowsPerTable <= 0
                    ? DEFAULT_MAX_ROWS : Math.clamp(maxRowsPerTable, MIN_MAX_ROWS, MAX_MAX_ROWS);
            timeoutMillis = timeoutMillis <= 0L
                    ? DEFAULT_TIMEOUT_MILLIS : Math.clamp(timeoutMillis, MIN_TIMEOUT_MILLIS, MAX_TIMEOUT_MILLIS);
            subsetTables = subsetTables == null ? List.of() : subsetTables.stream()
                    .filter(Objects::nonNull).map(String::trim).filter(s -> !s.isBlank()).toList();
        }

        public PreviewOptions(String focusTable, Long seedOverride, int maxRowsPerTable, long timeoutMillis) {
            this(focusTable, seedOverride, maxRowsPerTable, timeoutMillis, List.of(), false);
        }

        public static PreviewOptions defaults() {
            return new PreviewOptions(null, null, DEFAULT_MAX_ROWS, DEFAULT_TIMEOUT_MILLIS, List.of(), false);
        }
    }

    /** Execution controls for a sub-50 ms single-table micro-diff preview. */
    public record MicroPreviewOptions(
            String focusTable,
            TableConfig tableConfigOverride,
            boolean includeSavedBaseline,
            Long seedOverride,
            int rows,
            long timeoutMillis
    ) {
        public MicroPreviewOptions {
            focusTable = (focusTable == null || focusTable.isBlank()) ? null : focusTable.trim();
            rows = rows <= 0 ? DEFAULT_MICRO_ROWS : Math.clamp(rows, MIN_MAX_ROWS, MAX_MICRO_ROWS);
            timeoutMillis = timeoutMillis <= 0L
                    ? DEFAULT_TIMEOUT_MILLIS : Math.clamp(timeoutMillis, MIN_TIMEOUT_MILLIS, MAX_TIMEOUT_MILLIS);
        }
    }

    /** Rule and constraint metadata badges for a single preview column. */
    public record ColumnRuleHighlight(
            String column, String generatorType, boolean foreignKey,
            boolean primaryKey, boolean hasMask, boolean hasCheckConstraint
    ) {}

    /** Bounded preview snapshot of one table with JSON-safe row maps. */
    public record TablePreviewData(
            String table, String mode, List<String> columns, List<ColumnRuleHighlight> columnHighlights,
            List<Map<String, Object>> rows, long totalGenerated, boolean truncated
    ) {
        public TablePreviewData {
            columns = columns == null ? List.of() : List.copyOf(columns);
            columnHighlights = columnHighlights == null ? List.of() : List.copyOf(columnHighlights);
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    /** Status entry for one quality assertion or business invariant evaluated during preview. */
    public record AssertionPreviewStatus(String name, String table, String column, boolean passed, String detail) {}

    /** Exact row/column violation coordinate with optional matched FK parent row lineage. */
    public record PreviewViolation(
            String table,
            int rowIndex,
            String column,
            String ruleId,
            String ruleKind,
            String message,
            String fkParentTable,
            Integer fkParentRowIndex
    ) {}

    /** Complete result payload returned by {@link #preview(SchemaModel, ProjectConfig, PreviewOptions)}. */
    public record PreviewResult(
            long seed, long durationMs, boolean timedOut, List<String> warnings,
            List<TablePreviewData> tables, List<AssertionPreviewStatus> assertions,
            int totalInvariantsChecked, long totalInvariantViolations,
            List<PreviewViolation> violations
    ) {
        public PreviewResult {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
            tables = tables == null ? List.of() : List.copyOf(tables);
            assertions = assertions == null ? List.of() : List.copyOf(assertions);
            violations = violations == null ? List.of() : List.copyOf(violations);
        }

        public PreviewResult(
                long seed, long durationMs, boolean timedOut, List<String> warnings,
                List<TablePreviewData> tables, List<AssertionPreviewStatus> assertions,
                int totalInvariantsChecked, long totalInvariantViolations
        ) {
            this(seed, durationMs, timedOut, warnings, tables, assertions,
                    totalInvariantsChecked, totalInvariantViolations, List.of());
        }
    }

    /** Compact Before -> After diff payload returned by {@link #microPreview}. */
    public record MicroPreviewResult(
            String focusTable,
            long seed,
            long durationMs,
            List<String> columns,
            List<ColumnRuleHighlight> columnHighlights,
            List<Map<String, Object>> beforeRows,
            List<Map<String, Object>> afterRows,
            List<String> changedColumns,
            List<PreviewViolation> violations,
            List<AssertionPreviewStatus> assertions,
            List<String> warnings
    ) {
        public MicroPreviewResult {
            columns = columns == null ? List.of() : List.copyOf(columns);
            columnHighlights = columnHighlights == null ? List.of() : List.copyOf(columnHighlights);
            beforeRows = beforeRows == null ? List.of() : List.copyOf(beforeRows);
            afterRows = afterRows == null ? List.of() : List.copyOf(afterRows);
            changedColumns = changedColumns == null ? List.of() : List.copyOf(changedColumns);
            violations = violations == null ? List.of() : List.copyOf(violations);
            assertions = assertions == null ? List.of() : List.copyOf(assertions);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    /** Executes a bounded, deterministic in-memory preview without external DB connections. */
    public PreviewResult preview(SchemaModel schema, ProjectConfig baseConfig, PreviewOptions options) {
        return preview(schema, baseConfig, options, null);
    }

    /** Executes a bounded in-memory preview with an optional workspace directory for seed/lookup CSVs. */
    public PreviewResult preview(
            SchemaModel schema, ProjectConfig baseConfig, PreviewOptions options, Path workspaceDir
    ) {
        return previewInternal(schema, baseConfig, options, workspaceDir, null);
    }

    /** Executes a sub-50 ms single-table Before -> After micro-diff preview on a shallow subgraph copy. */
    public MicroPreviewResult microPreview(
            SchemaModel schema, ProjectConfig savedConfig, MicroPreviewOptions options, Path workspaceDir
    ) {
        Objects.requireNonNull(schema, "schema must not be null");
        if (options == null || options.focusTable() == null) {
            throw new IllegalArgumentException("focusTable is required for micro-preview");
        }
        long startNanos = System.nanoTime();
        TableDef focusDef = resolveFocusTable(schema, options.focusTable());
        long seed = options.seedOverride() != null
                ? options.seedOverride() : (savedConfig != null ? savedConfig.getSeed() : 42L);

        Set<TableId> subgraphIds = PreviewConfigCloner.extractSubgraphTableIds(
                schema, savedConfig, Set.of(focusDef.id()), false);
        if (options.tableConfigOverride() != null && options.tableConfigOverride().getPolymorphicForeignKeys() != null) {
            for (TableConfig.PolymorphicForeignKeyConfig pfk : options.tableConfigOverride().getPolymorphicForeignKeys()) {
                if (pfk == null || pfk.getTargets() == null) continue;
                for (TableConfig.PolymorphicTarget pt : pfk.getTargets().values()) {
                    if (pt == null || pt.getTable() == null) continue;
                    schema.findTable(pt.getTable()).ifPresent(p -> subgraphIds.addAll(
                            PreviewConfigCloner.extractSubgraphTableIds(schema, savedConfig, Set.of(p.id()), false)));
                }
            }
        }

        List<Map<String, Object>> beforeRows = List.of();
        LinkedHashSet<String> mergedWarnings = new LinkedHashSet<>();
        if (options.includeSavedBaseline()) {
            ProjectConfig baseCfg = PreviewConfigCloner.shallowCloneForSubgraph(schema, savedConfig, subgraphIds);
            baseCfg.setSeed(seed);
            baseCfg.setSubsetTables(List.of(focusDef.id().qualifiedName()));
            baseCfg.setIncludeChildTables(false);
            PreviewResult baseline = executePrepared(
                    schema, baseCfg, focusDef, options.rows(), options.timeoutMillis(), workspaceDir, null);
            mergedWarnings.addAll(baseline.warnings());
            TablePreviewData beforeTbl = findTableResult(baseline.tables(), focusDef.id().qualifiedName());
            if (beforeTbl != null) beforeRows = beforeTbl.rows();
        }

        ProjectConfig candidateCfg = PreviewConfigCloner.shallowCloneForSubgraph(schema, savedConfig, subgraphIds);
        candidateCfg.setSeed(seed);
        candidateCfg.setSubsetTables(List.of(focusDef.id().qualifiedName()));
        candidateCfg.setIncludeChildTables(false);
        if (options.tableConfigOverride() != null) {
            candidateCfg.getTables().put(
                    focusDef.id().qualifiedName(),
                    PreviewConfigCloner.cloneTableConfig(options.tableConfigOverride()));
        }

        PreviewResult candidate = executePrepared(
                schema, candidateCfg, focusDef, options.rows(), options.timeoutMillis(), workspaceDir, null);
        mergedWarnings.addAll(candidate.warnings());

        TablePreviewData afterTbl = findTableResult(candidate.tables(), focusDef.id().qualifiedName());
        List<String> columns = afterTbl != null ? afterTbl.columns()
                : focusDef.generatableColumns().stream().map(ColumnDef::name).toList();
        List<ColumnRuleHighlight> highlights = afterTbl != null ? afterTbl.columnHighlights() : List.of();
        List<Map<String, Object>> afterRows = afterTbl != null ? afterTbl.rows() : List.of();
        List<String> changedColumns = options.includeSavedBaseline()
                ? computeChangedColumns(columns, beforeRows, afterRows) : List.of();
        long durationMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));

        return new MicroPreviewResult(
                focusDef.id().qualifiedName(), seed, durationMs, columns, highlights,
                beforeRows, afterRows, changedColumns, candidate.violations(),
                candidate.assertions(), List.copyOf(mergedWarnings));
    }

    PreviewResult previewInternal(
            SchemaModel schema, ProjectConfig baseConfig, PreviewOptions options,
            Path workspaceDir, BooleanSupplier extraCancel
    ) {
        Objects.requireNonNull(schema, "schema must not be null");
        PreviewOptions opts = options == null ? PreviewOptions.defaults() : options;
        TableDef focusDef = resolveFocusTable(schema, opts.focusTable());
        boolean hasExplicitSlice = focusDef == null && !opts.subsetTables().isEmpty();

        Set<TableId> subgraphIds = null;
        List<String> resolvedSubset = null;
        if (focusDef != null) {
            subgraphIds = PreviewConfigCloner.extractSubgraphTableIds(schema, baseConfig, Set.of(focusDef.id()), false);
            resolvedSubset = List.of(focusDef.id().qualifiedName());
        } else if (hasExplicitSlice) {
            resolvedSubset = resolveSubsetTables(schema, opts.subsetTables());
            Set<TableId> seeds = new LinkedHashSet<>(resolvedSubset.size());
            for (String name : resolvedSubset) schema.findTable(name).ifPresent(t -> seeds.add(t.id()));
            subgraphIds = PreviewConfigCloner.extractSubgraphTableIds(schema, baseConfig, seeds, opts.includeChildTables());
        }

        ProjectConfig previewConfig = PreviewConfigCloner.shallowCloneForSubgraph(schema, baseConfig, subgraphIds);
        if (opts.seedOverride() != null) previewConfig.setSeed(opts.seedOverride());
        if (focusDef != null) {
            previewConfig.setSubsetTables(resolvedSubset);
            previewConfig.setIncludeChildTables(false);
        } else if (hasExplicitSlice) {
            previewConfig.setSubsetTables(resolvedSubset);
            previewConfig.setIncludeChildTables(opts.includeChildTables());
        }
        return executePrepared(
                schema, previewConfig, focusDef, opts.maxRowsPerTable(), opts.timeoutMillis(), workspaceDir, extraCancel);
    }

    private PreviewResult executePrepared(
            SchemaModel schema, ProjectConfig previewConfig, TableDef focusDef,
            int maxRowsPerTable, long timeoutMillis, Path workspaceDir, BooleanSupplier extraCancel
    ) {
        long startNanos = System.nanoTime();
        SchemaModel enrichedSchema = DependencyPlanner.enrichWithLogicalForeignKeys(schema, previewConfig);
        GenerationPlan plan = planner.plan(enrichedSchema, previewConfig);
        Set<TableId> plannedIds = HashSet.newHashSet(plan.insertOrder().size());
        plan.insertOrder().forEach(tp -> plannedIds.add(tp.table().id()));

        List<String> warnings = new ArrayList<>();
        PreviewConfigCloner.clampAndPrepareConfig(previewConfig, plan, maxRowsPerTable, warnings);
        if ((previewConfig.getSubsetTables() != null && !previewConfig.getSubsetTables().isEmpty())) {
            PreviewConfigCloner.filterChecksToPlannedTables(enrichedSchema, previewConfig, plannedIds);
        }

        long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        BooleanSupplier deadlineExceeded = extraCancel == null
                ? () -> (System.nanoTime() - startNanos) > timeoutNanos
                : () -> (System.nanoTime() - startNanos) > timeoutNanos || extraCancel.getAsBoolean();

        BoundedPreviewSink sink = new BoundedPreviewSink(maxRowsPerTable);
        boolean timedOut = false;
        QualityReport report = null;
        try {
            report = generator.generate(
                    schema, previewConfig, sink, workspaceDir, ExistingKeyProvider.EMPTY, deadlineExceeded);
        } catch (RunCancelledException ex) {
            timedOut = true;
            warnings.add("Preview timed out after " + timeoutMillis
                    + " ms; returning partial rows collected before deadline.");
        } catch (IOException ex) {
            throw new UncheckedIOException("In-memory preview failed while reading workspace data", ex);
        }

        List<TablePlan> orderedPlans = orderPlansForPreview(plan.insertOrder(), focusDef);
        List<TablePreviewData> previewTables = BoundedPreviewSink.buildTablePreviews(orderedPlans, previewConfig, sink);
        AssertionSummary summary = buildAssertionSummary(previewConfig, report);
        List<PreviewViolation> violations = timedOut
                ? List.of() : PreviewViolationInspector.inspect(enrichedSchema, previewConfig, orderedPlans, sink);
        long durationMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));

        return new PreviewResult(
                previewConfig.getSeed(), durationMs, timedOut, warnings, previewTables,
                summary.statuses(), summary.invariantsChecked(), summary.invariantViolations(), violations
        );
    }

    private static List<String> computeChangedColumns(
            List<String> columns, List<Map<String, Object>> beforeRows, List<Map<String, Object>> afterRows
    ) {
        int maxRows = Math.max(beforeRows.size(), afterRows.size());
        List<String> changed = new ArrayList<>();
        for (String col : columns) {
            for (int r = 0; r < maxRows; r++) {
                Object bv = r < beforeRows.size() ? beforeRows.get(r).get(col) : null;
                Object av = r < afterRows.size() ? afterRows.get(r).get(col) : null;
                if (!Objects.equals(bv, av)) {
                    changed.add(col);
                    break;
                }
            }
        }
        return changed;
    }

    private static TablePreviewData findTableResult(List<TablePreviewData> tables, String qualifiedName) {
        for (TablePreviewData t : tables) {
            if (t.table().equalsIgnoreCase(qualifiedName)) return t;
        }
        return null;
    }

    private static TableDef resolveFocusTable(SchemaModel schema, String focusTable) {
        if (focusTable == null) return null;
        TableDef matched = SubsetGraphPlanner.findTable(schema.allTables(), focusTable);
        if (matched == null) throw new IllegalArgumentException("Focus table not found in schema: " + focusTable);
        return matched;
    }

    private static List<String> resolveSubsetTables(SchemaModel schema, List<String> subsetTables) {
        List<String> resolved = new ArrayList<>(subsetTables.size());
        for (String name : subsetTables) {
            TableDef matched = SubsetGraphPlanner.findTable(schema.allTables(), name);
            if (matched == null) throw new IllegalArgumentException("Subset table not found in schema: " + name);
            resolved.add(matched.id().qualifiedName());
        }
        return resolved;
    }

    private static List<TablePlan> orderPlansForPreview(List<TablePlan> insertOrder, TableDef focusDef) {
        if (focusDef == null) return insertOrder;
        List<TablePlan> ordered = new ArrayList<>(insertOrder.size());
        insertOrder.stream().filter(tp -> tp.table().id().equals(focusDef.id())).findFirst().ifPresent(ordered::add);
        insertOrder.stream().filter(tp -> !tp.table().id().equals(focusDef.id())).forEach(ordered::add);
        return ordered;
    }

    private record AssertionSummary(List<AssertionPreviewStatus> statuses, int invariantsChecked, long invariantViolations) {}

    private static AssertionSummary buildAssertionSummary(ProjectConfig config, QualityReport report) {
        if (report == null || report.assertions().isEmpty()) return new AssertionSummary(List.of(), 0, 0L);
        List<ProjectConfig.AssertionConfig> configuredAssertions = config.getAssertions();
        List<BusinessInvariantConfig> configuredInvariants = config.getInvariants();
        int assertionCount = configuredAssertions.size();

        List<AssertionPreviewStatus> statuses = new ArrayList<>(report.assertions().size());
        int invariantsChecked = 0;
        long invariantViolations = 0L;

        for (int i = 0; i < report.assertions().size(); i++) {
            QualityReport.AssertionResult ar = report.assertions().get(i);
            String column = null;
            if (i < assertionCount) {
                column = configuredAssertions.get(i).getColumn();
            } else {
                invariantsChecked++;
                int invIdx = i - assertionCount;
                if (invIdx < configuredInvariants.size()) column = resolveInvariantColumn(configuredInvariants.get(invIdx));
                if (!ar.passed()) invariantViolations += parseViolationCount(ar.details());
            }
            statuses.add(new AssertionPreviewStatus(ar.name(), ar.table(), column, ar.passed(), ar.details()));
        }
        return new AssertionSummary(statuses, invariantsChecked, invariantViolations);
    }

    private static String resolveInvariantColumn(BusinessInvariantConfig inv) {
        return switch (inv.getType()) {
            case SIBLING_SUM -> inv.getSumColumn();
            case STATE_MACHINE -> inv.getStateColumn();
            case NON_OVERLAPPING_RANGE -> inv.getStartColumn();
            case SCOPED_FK -> inv.getLocalColumn();
            case LOGICAL_UNIQUE, EXCLUSIVE_GROUP -> inv.getColumns().isEmpty() ? null : String.join(", ", inv.getColumns());
            case LIFECYCLE_ORDER -> inv.getOrderByColumn() != null ? inv.getOrderByColumn() : inv.getMonotonicDateColumn();
            case ROW_PREDICATE, PARENT_CHILD_CARDINALITY -> null;
        };
    }

    private static long parseViolationCount(String details) {
        if (details == null || details.isBlank()) return 1L;
        String trimmed = details.trim();
        int end = 0;
        while (end < trimmed.length() && Character.isDigit(trimmed.charAt(end))) end++;
        if (end == 0) return 1L;
        try {
            return Math.max(1L, Long.parseLong(trimmed.substring(0, end)));
        } catch (NumberFormatException ex) {
            return 1L;
        }
    }
}
