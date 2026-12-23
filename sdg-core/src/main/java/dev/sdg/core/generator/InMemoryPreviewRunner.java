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
 * Deep-clones {@link ProjectConfig} via Jackson 3 YAML round-trip so the caller's config is never
 * mutated, scopes generation to a focus table and its mandatory FK ancestor chain when requested,
 * clamps row counts and cardinalities, proportionally scales QA scenarios, converts
 * {@link TableMode#EXISTING_DB} tables to in-memory synthesis with warnings, and enforces a
 * cooperative deadline timeout returning partial collected rows cleanly.
 */
@PublicApi
public final class InMemoryPreviewRunner {

    private static final int DEFAULT_MAX_ROWS = 25;
    private static final int MIN_MAX_ROWS = 1;
    private static final int MAX_MAX_ROWS = 50;
    private static final long DEFAULT_TIMEOUT_MILLIS = 5_000L;
    private static final long MIN_TIMEOUT_MILLIS = 500L;
    private static final long MAX_TIMEOUT_MILLIS = 15_000L;
    private static final int MAX_PREVIEW_CHILDREN = 3;
    private static final int MAX_PREVIEW_TRANSITIONS = 6;

    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();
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

    /** Complete result payload returned by {@link #preview(SchemaModel, ProjectConfig, PreviewOptions)}. */
    public record PreviewResult(
            long seed, long durationMs, boolean timedOut, List<String> warnings,
            List<TablePreviewData> tables, List<AssertionPreviewStatus> assertions,
            int totalInvariantsChecked, long totalInvariantViolations
    ) {
        public PreviewResult {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
            tables = tables == null ? List.of() : List.copyOf(tables);
            assertions = assertions == null ? List.of() : List.copyOf(assertions);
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

    PreviewResult previewInternal(
            SchemaModel schema, ProjectConfig baseConfig, PreviewOptions options,
            Path workspaceDir, BooleanSupplier extraCancel
    ) {
        Objects.requireNonNull(schema, "schema must not be null");
        PreviewOptions opts = options == null ? PreviewOptions.defaults() : options;
        long startNanos = System.nanoTime();

        ProjectConfig previewConfig = cloneConfig(schema, baseConfig);
        if (opts.seedOverride() != null) previewConfig.setSeed(opts.seedOverride());

        TableDef focusDef = resolveFocusTable(schema, opts.focusTable());
        boolean hasExplicitSlice = focusDef == null && !opts.subsetTables().isEmpty();
        if (focusDef != null) {
            previewConfig.setSubsetTables(List.of(focusDef.id().qualifiedName()));
            previewConfig.setIncludeChildTables(false);
        } else if (hasExplicitSlice) {
            previewConfig.setSubsetTables(resolveSubsetTables(schema, opts.subsetTables()));
            previewConfig.setIncludeChildTables(opts.includeChildTables());
        }

        SchemaModel enrichedSchema = DependencyPlanner.enrichWithLogicalForeignKeys(schema, previewConfig);
        GenerationPlan plan = planner.plan(enrichedSchema, previewConfig);
        Set<TableId> plannedIds = new HashSet<>(plan.insertOrder().size());
        plan.insertOrder().forEach(tp -> plannedIds.add(tp.table().id()));

        List<String> warnings = new ArrayList<>();
        clampAndPrepareConfig(previewConfig, plan, opts.maxRowsPerTable(), warnings);
        if (focusDef != null || hasExplicitSlice) filterChecksToPlannedTables(enrichedSchema, previewConfig, plannedIds);

        long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(opts.timeoutMillis());
        BooleanSupplier deadlineExceeded = extraCancel == null
                ? () -> (System.nanoTime() - startNanos) > timeoutNanos
                : () -> (System.nanoTime() - startNanos) > timeoutNanos || extraCancel.getAsBoolean();

        BoundedPreviewSink sink = new BoundedPreviewSink(opts.maxRowsPerTable());
        boolean timedOut = false;
        QualityReport report = null;
        try {
            report = generator.generate(
                    schema, previewConfig, sink, workspaceDir, ExistingKeyProvider.EMPTY, deadlineExceeded);
        } catch (RunCancelledException ex) {
            timedOut = true;
            warnings.add("Preview timed out after " + opts.timeoutMillis()
                    + " ms; returning partial rows collected before deadline.");
        } catch (IOException ex) {
            throw new UncheckedIOException("In-memory preview failed while reading workspace data", ex);
        }

        List<TablePlan> orderedPlans = orderPlansForPreview(plan.insertOrder(), focusDef);
        List<TablePreviewData> previewTables = buildTablePreviews(orderedPlans, previewConfig, sink);
        AssertionSummary summary = buildAssertionSummary(previewConfig, report);
        long durationMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));

        return new PreviewResult(
                previewConfig.getSeed(), durationMs, timedOut, warnings, previewTables,
                summary.statuses(), summary.invariantsChecked(), summary.invariantViolations()
        );
    }

    private ProjectConfig cloneConfig(SchemaModel schema, ProjectConfig baseConfig) {
        if (baseConfig == null) {
            ProjectConfig fresh = new ProjectConfig();
            fresh.setDialect(schema.dialect());
            return fresh;
        }
        return configLoader.parseYaml(configLoader.toYaml(baseConfig));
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

    private static void clampAndPrepareConfig(
            ProjectConfig config, GenerationPlan plan, int maxRows, List<String> warnings
    ) {
        int rawDefault = config.getDefaultRows();
        int origDefault = rawDefault > 0 ? rawDefault : maxRows;
        config.setDefaultRows(Math.min(origDefault, maxRows));

        for (TableConfig tc : config.getTables().values()) {
            if (tc != null) clampTableConfig(tc, origDefault, config.getDefaultRows(), maxRows);
        }
        for (TablePlan tp : plan.insertOrder()) {
            TableId id = tp.table().id();
            TableConfig tc = config.findTableConfig(id).orElse(null);
            if (tc != null && tc.getMode() == TableMode.EXISTING_DB) {
                tc.setMode(TableMode.GENERATE);
                if (tc.getRows() != null && tc.getRows() <= 0) tc.setRows(config.getDefaultRows());
                warnings.add("Table " + id.qualifiedName()
                        + " uses EXISTING_DB mode; synthesized placeholder parent keys in memory"
                        + " without connecting to an external database.");
            }
        }
    }

    private static void clampTableConfig(TableConfig tc, int origDefault, int clampedDefault, int maxRows) {
        int originalRows = (tc.getRows() != null && tc.getRows() > 0) ? tc.getRows() : origDefault;
        if (tc.getRows() != null && tc.getRows() > maxRows) tc.setRows(maxRows);
        int previewRows = (tc.getRows() != null && tc.getRows() > 0) ? tc.getRows() : clampedDefault;

        if (tc.getMinPerParent() != null) tc.setMinPerParent(clampMinChild(tc.getMinPerParent()));
        if (tc.getMaxPerParent() != null) {
            int floor = tc.getMinPerParent() != null ? tc.getMinPerParent() : 0;
            tc.setMaxPerParent(clampMaxChild(floor, tc.getMaxPerParent()));
        }
        for (ParentCardinalityRuleConfig pcr : tc.getParentCardinalityRules()) {
            int lo = clampMinChild(pcr.getMinPerParent());
            pcr.setMinPerParent(lo);
            pcr.setMaxPerParent(clampMaxChild(lo, pcr.getMaxPerParent()));
        }
        if (tc.getLifecycleChain() != null) {
            for (LifecycleChainConfig.LifecycleStepConfig step : tc.getLifecycleChain().getSteps()) {
                int lo = clampMinChild(step.getMinCount());
                step.setMinCount(lo);
                step.setMaxCount(clampMaxChild(lo, step.getMaxCount()));
            }
        }
        if (tc.getStateMachine() != null) {
            tc.getStateMachine().setMaxTransitions(
                    Math.min(tc.getStateMachine().getMaxTransitions(), MAX_PREVIEW_TRANSITIONS));
        }
        scaleScenarios(tc.getScenarios(), originalRows, previewRows);
    }

    private static int clampMinChild(int origMin) {
        return origMin >= 1 ? Math.clamp(origMin, 1, MAX_PREVIEW_CHILDREN) : 0;
    }

    private static int clampMaxChild(int floor, int origMax) {
        return Math.max(floor, Math.min(origMax, MAX_PREVIEW_CHILDREN));
    }

    private static void scaleScenarios(
            List<TableConfig.ScenarioConfig> scenarios, int originalRows, int previewRows
    ) {
        if (scenarios == null || scenarios.isEmpty()) return;
        int totalOrigScenarioRows = 0;
        int positiveCount = 0;
        for (TableConfig.ScenarioConfig sc : scenarios) {
            int count = Math.max(0, sc.getCount());
            totalOrigScenarioRows += count;
            if (count > 0) positiveCount++;
        }
        int denom = Math.max(originalRows, totalOrigScenarioRows);
        if (denom <= previewRows || positiveCount == 0) return;

        int remainingBudget = Math.max(1, previewRows);
        int remainingPositive = positiveCount;
        for (TableConfig.ScenarioConfig sc : scenarios) {
            int orig = sc.getCount();
            if (orig <= 0) continue;
            if (remainingBudget <= 0) {
                sc.setCount(0);
            } else {
                int proportional = (int) Math.round(((double) orig / denom) * previewRows);
                int maxForThis = Math.max(1, remainingBudget - (remainingPositive - 1));
                int assigned = Math.min(remainingBudget, Math.clamp(proportional, 1, maxForThis));
                sc.setCount(assigned);
                remainingBudget -= assigned;
            }
            remainingPositive--;
        }
    }

    private static void filterChecksToPlannedTables(
            SchemaModel schema, ProjectConfig config, Set<TableId> plannedIds
    ) {
        if (!config.getAssertions().isEmpty()) {
            config.setAssertions(config.getAssertions().stream().filter(a -> {
                TableDef tbl = SubsetGraphPlanner.findTable(schema.allTables(), a.getTable());
                return tbl != null && plannedIds.contains(tbl.id());
            }).toList());
        }
        if (!config.getInvariants().isEmpty()) {
            config.setInvariants(config.getInvariants().stream().filter(inv -> {
                TableDef primary = SubsetGraphPlanner.findTable(schema.allTables(), inv.getTable());
                if (primary == null || !plannedIds.contains(primary.id())) return false;
                if (inv.getChildTable() != null && !inv.getChildTable().isBlank()) {
                    TableDef child = SubsetGraphPlanner.findTable(schema.allTables(), inv.getChildTable());
                    return child != null && plannedIds.contains(child.id());
                }
                return true;
            }).toList());
        }
    }

    private static List<TablePlan> orderPlansForPreview(List<TablePlan> insertOrder, TableDef focusDef) {
        if (focusDef == null) return insertOrder;
        List<TablePlan> ordered = new ArrayList<>(insertOrder.size());
        insertOrder.stream().filter(tp -> tp.table().id().equals(focusDef.id())).findFirst().ifPresent(ordered::add);
        insertOrder.stream().filter(tp -> !tp.table().id().equals(focusDef.id())).forEach(ordered::add);
        return ordered;
    }

    private static List<TablePreviewData> buildTablePreviews(
            List<TablePlan> orderedPlans, ProjectConfig config, BoundedPreviewSink sink
    ) {
        List<TablePreviewData> tables = new ArrayList<>(orderedPlans.size());
        for (TablePlan tp : orderedPlans) {
            TableDef table = tp.table();
            TableBucket bucket = sink.bucketFor(table.id());
            if (bucket == null) continue;
            List<ColumnDef> genCols = table.generatableColumns();
            List<String> colNames = genCols.stream().map(ColumnDef::name).toList();
            List<ColumnRuleHighlight> highlights = buildHighlights(table, genCols, config);
            List<Map<String, Object>> immutableRows = bucket.rows.stream()
                    .map(r -> Collections.unmodifiableMap(new LinkedHashMap<>(r))).toList();
            tables.add(new TablePreviewData(
                    table.id().qualifiedName(), bucket.mode.name(), colNames, highlights,
                    immutableRows, bucket.totalGenerated, bucket.totalGenerated > bucket.rows.size()
            ));
        }
        return tables;
    }

    private static List<ColumnRuleHighlight> buildHighlights(
            TableDef table, List<ColumnDef> columns, ProjectConfig config
    ) {
        Set<String> fkColsUpper = new HashSet<>();
        table.foreignKeys().forEach(fk -> fk.sourceColumns().forEach(c -> fkColsUpper.add(c.toUpperCase(Locale.ROOT))));
        config.findTableConfig(table.id()).ifPresent(tc -> {
            for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                if (pfk.getDiscriminatorColumn() != null) fkColsUpper.add(pfk.getDiscriminatorColumn().toUpperCase(Locale.ROOT));
                if (pfk.getTargetColumn() != null) fkColsUpper.add(pfk.getTargetColumn().toUpperCase(Locale.ROOT));
            }
        });

        List<ColumnRuleHighlight> highlights = new ArrayList<>(columns.size());
        for (ColumnDef col : columns) {
            String genType = config.resolveColumnRule(table.id(), col.name())
                    .map(ColumnRuleConfig::getType).map(Enum::name).orElse(GeneratorType.AUTO.name());
            highlights.add(new ColumnRuleHighlight(
                    col.name(), genType,
                    fkColsUpper.contains(col.name().toUpperCase(Locale.ROOT)),
                    table.isPrimaryKeyColumn(col.name()),
                    hasMaskingPolicy(config.getMasking(), table.id(), col.name()),
                    hasCheckConstraint(table, col.name())
            ));
        }
        return highlights;
    }

    private static boolean hasCheckConstraint(TableDef table, String columnName) {
        return !table.checkConstraintsForColumn(columnName).isEmpty()
                || table.checkConstraints().stream()
                .anyMatch(ck -> ck.comparedColumn() != null && ck.comparedColumn().equalsIgnoreCase(columnName));
    }

    private static boolean hasMaskingPolicy(MaskingConfig masking, TableId tableId, String columnName) {
        return masking != null
                && (matchesTableColumnMap(masking.getTables(), tableId, columnName)
                || matchesTableColumnMap(masking.getFpeOptions(), tableId, columnName));
    }

    private static <V> boolean matchesTableColumnMap(
            Map<String, Map<String, V>> tableMap, TableId tableId, String columnName
    ) {
        if (tableMap == null || tableMap.isEmpty()) return false;
        for (Map.Entry<String, Map<String, V>> te : tableMap.entrySet()) {
            String key = te.getKey();
            Map<String, V> colMap = te.getValue();
            if (colMap == null || (!key.equalsIgnoreCase(tableId.qualifiedName())
                    && !key.equalsIgnoreCase(tableId.sqlName()) && !key.equalsIgnoreCase(tableId.name()))) {
                continue;
            }
            for (Map.Entry<String, V> ce : colMap.entrySet()) {
                if (ce.getKey().equalsIgnoreCase(columnName) && ce.getValue() != null) return true;
            }
        }
        return false;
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

    private static Object toJsonSafe(Object value) {
        if (value == null || value instanceof String || value instanceof Boolean) return value;
        if (value instanceof Double d) return Double.isFinite(d) ? d : d.toString();
        if (value instanceof Float f) return Float.isFinite(f) ? f : f.toString();
        if (value instanceof Number) return value;
        if (value instanceof byte[] bytes) return Base64.getEncoder().encodeToString(bytes);
        if (value instanceof Enum<?> e) return e.name();
        return value.toString();
    }

    private static final class TableBucket {
        final TableMode mode;
        final List<Map<String, Object>> rows = new ArrayList<>();
        long totalGenerated;

        TableBucket(TableMode mode) { this.mode = mode; }
    }

    private static final class BoundedPreviewSink implements RowSink {
        private final int maxRows;
        private final Map<TableId, TableBucket> buckets = new LinkedHashMap<>();

        BoundedPreviewSink(int maxRows) { this.maxRows = maxRows; }

        @Override
        public void onTableStart(TableDef table, TableMode mode) {
            buckets.put(table.id(), new TableBucket(mode));
        }

        @Override
        public void onRow(GeneratedRow row) {
            TableBucket bucket = buckets.computeIfAbsent(row.tableId(), _ -> new TableBucket(TableMode.GENERATE));
            bucket.totalGenerated++;
            if (bucket.rows.size() < maxRows) {
                Map<String, Object> safeRow = new LinkedHashMap<>(row.values().size());
                row.values().forEach((k, v) -> safeRow.put(k, toJsonSafe(v)));
                bucket.rows.add(safeRow);
            }
        }

        @Override
        public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {
            TableBucket bucket = buckets.get(tableId);
            if (bucket == null || pkValues.isEmpty() || fkUpdates.isEmpty()) return;
            for (Map<String, Object> row : bucket.rows) {
                if (matchesPrimaryKey(row, pkValues)) {
                    for (Map.Entry<String, Object> upd : fkUpdates.entrySet()) {
                        String key = findKeyIgnoreCase(row, upd.getKey());
                        row.put(key != null ? key : upd.getKey(), toJsonSafe(upd.getValue()));
                    }
                    break;
                }
            }
        }

        TableBucket bucketFor(TableId tableId) { return buckets.get(tableId); }

        private static boolean matchesPrimaryKey(Map<String, Object> row, Map<String, Object> pkValues) {
            for (Map.Entry<String, Object> pk : pkValues.entrySet()) {
                String key = findKeyIgnoreCase(row, pk.getKey());
                if (key == null || !Objects.equals(row.get(key), toJsonSafe(pk.getValue()))) return false;
            }
            return true;
        }

        private static String findKeyIgnoreCase(Map<String, Object> row, String target) {
            if (row.containsKey(target)) return target;
            for (String key : row.keySet()) {
                if (key.equalsIgnoreCase(target)) return key;
            }
            return null;
        }
    }
}
