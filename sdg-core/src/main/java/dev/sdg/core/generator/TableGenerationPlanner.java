package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.*;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Pure table-planning, column-ordering, preview-config, and deterministic seed utilities
 * shared by {@link SyntheticDataGenerator} and {@link RowGenerationPipeline}.
 */
final class TableGenerationPlanner {

    private TableGenerationPlanner() {}

    static List<ColumnDef> orderColumnsForGeneration(
            TableDef table, ProjectConfig config, CategoricalDependencySampler catDepSampler
    ) {
        TableConfig tc = config.findTableConfig(table.id()).orElse(null);
        List<ColumnDef> baseCols = new ArrayList<>();
        List<ColumnDef> dependentCols = new ArrayList<>();
        Set<String> depColsUpper = new HashSet<>();
        for (ColumnDef col : table.generatableColumns()) {
            if (!catDepSampler.isEmpty() && catDepSampler.isTargetColumn(col.name())) {
                continue; // inserted in topological order below
            }
            GeneratorType type = config.resolveColumnRule(table.id(), col.name())
                    .map(ColumnRuleConfig::getType)
                    .orElse(GeneratorType.AUTO);
            boolean hasColComparisonCheck = table.checkConstraintsForColumn(col.name()).stream()
                    .anyMatch(CheckConstraintDef::hasColumnComparison);
            boolean hasDependentOverride = hasDependentOverride(tc, col.name());
            if (isDependentType(type) || hasColComparisonCheck || hasDependentOverride) {
                dependentCols.add(col);
                depColsUpper.add(col.name().toUpperCase(Locale.ROOT));
            } else {
                baseCols.add(col);
            }
        }
        if (!catDepSampler.isEmpty()) {
            List<ColumnDef> earlyCpt = new ArrayList<>();
            List<ColumnDef> lateCpt = new ArrayList<>();
            for (ColumnDef cptCol : catDepSampler.orderedTargetColumns()) {
                if (catDepSampler.dependsOnAny(cptCol.name(), depColsUpper)) lateCpt.add(cptCol);
                else earlyCpt.add(cptCol);
            }
            baseCols.addAll(earlyCpt);
            baseCols.addAll(orderDependentCols(dependentCols, table, config));
            baseCols.addAll(lateCpt);
            return baseCols;
        }
        baseCols.addAll(orderDependentCols(dependentCols, table, config));
        return baseCols;
    }

    private static List<ColumnDef> orderDependentCols(
            List<ColumnDef> dependentCols, TableDef table, ProjectConfig config
    ) {
        if (dependentCols.size() <= 1) return dependentCols;
        Map<String, Integer> idxByUpper = new HashMap<>(dependentCols.size() * 2);
        for (int i = 0; i < dependentCols.size(); i++) {
            idxByUpper.put(dependentCols.get(i).name().toUpperCase(Locale.ROOT), i);
        }
        int n = dependentCols.size();
        List<List<Integer>> adj = new ArrayList<>(n);
        int[] indeg = new int[n];
        for (int i = 0; i < n; i++) adj.add(new ArrayList<>());
        for (int i = 0; i < n; i++) {
            ColumnRuleConfig rule = config.resolveColumnRule(table.id(), dependentCols.get(i).name()).orElse(null);
            if (rule != null && rule.getInputColumn() != null && !rule.getInputColumn().isBlank()) {
                Integer depIdx = idxByUpper.get(rule.getInputColumn().trim().toUpperCase(Locale.ROOT));
                if (depIdx != null && depIdx != i) {
                    adj.get(depIdx).add(i);
                    indeg[i]++;
                }
            }
        }
        PriorityQueue<Integer> q = new PriorityQueue<>();
        for (int i = 0; i < n; i++) {
            if (indeg[i] == 0) q.add(i);
        }
        List<ColumnDef> sorted = new ArrayList<>(n);
        while (!q.isEmpty()) {
            int u = q.poll();
            sorted.add(dependentCols.get(u));
            for (int v : adj.get(u)) {
                if (--indeg[v] == 0) q.add(v);
            }
        }
        if (sorted.size() < n) {
            for (int i = 0; i < n; i++) {
                if (!sorted.contains(dependentCols.get(i))) sorted.add(dependentCols.get(i));
            }
        }
        return sorted;
    }

    private static boolean isDependentType(GeneratorType type) {
        return type == GeneratorType.RELATIVE_DATE || type == GeneratorType.COMPUTED
                || type == GeneratorType.CONDITIONAL || type == GeneratorType.WEIGHTED_MIX
                || type == GeneratorType.PAYLOAD || type == GeneratorType.TIERED_BRACKET;
    }

    private static boolean hasDependentOverride(TableConfig tc, String colName) {
        if (tc == null) return false;
        for (ParentCardinalityRuleConfig pcr : tc.getParentCardinalityRules()) {
            if (hasDependentInMap(pcr.getColumnOverrides(), colName)) return true;
        }
        if (tc.getLifecycleChain() != null) {
            for (LifecycleChainConfig.LifecycleStepConfig step : tc.getLifecycleChain().getSteps()) {
                if (hasDependentInMap(step.getColumnOverrides(), colName)) return true;
            }
        }
        if (tc.getStateMachine() != null) {
            for (StateMachineConfig.StateConfig st : tc.getStateMachine().getStates()) {
                if (hasDependentInMap(st.getColumnOverrides(), colName)) return true;
            }
        }
        return false;
    }

    private static boolean hasDependentInMap(Map<String, ColumnRuleConfig> map, String colName) {
        if (map == null || map.isEmpty()) return false;
        for (Map.Entry<String, ColumnRuleConfig> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(colName) && e.getValue() != null && isDependentType(e.getValue().getType())) {
                return true;
            }
        }
        return false;
    }

    static Set<String> collectFkColumns(TablePlan tp, TableConfig tc) {
        return collectFkColumns(tp, tc, null);
    }

    static Set<String> collectFkColumns(TablePlan tp, TableConfig tc, ProjectConfig config) {
        Set<String> cols = new HashSet<>();
        tp.activeForeignKeys().forEach(fk -> fk.sourceColumns().forEach(c -> cols.add(c.toUpperCase(Locale.ROOT))));
        tp.selfReferencingForeignKeys().forEach(fk -> fk.sourceColumns().forEach(c -> cols.add(c.toUpperCase(Locale.ROOT))));
        tp.deferredForeignKeys().forEach(fk -> fk.sourceColumns().forEach(c -> cols.add(c.toUpperCase(Locale.ROOT))));
        if (tc != null) {
            for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                String disc = pfk.getDiscriminatorColumn();
                boolean hasExplicitRule = disc != null && config != null
                        && config.resolveColumnRule(tp.table().id(), disc)
                        .map(r -> r.getType() != null && r.getType() != GeneratorType.AUTO)
                        .orElse(false);
                if (disc != null && !hasExplicitRule) {
                    cols.add(disc.toUpperCase(Locale.ROOT));
                }
                if (pfk.getTargetColumn() != null) {
                    cols.add(pfk.getTargetColumn().toUpperCase(Locale.ROOT));
                }
            }
        }
        return cols;
    }

    /**
     * O(1)-memory prefix-range scenario schedule replacing O(totalRows) {@code List} allocations.
     */
    static final class ScenarioSchedule {
        static final ScenarioSchedule EMPTY = new ScenarioSchedule(new long[0], new TableConfig.ScenarioConfig[0]);

        private final long[] endOffsets;
        private final TableConfig.ScenarioConfig[] scenarios;

        private ScenarioSchedule(long[] endOffsets, TableConfig.ScenarioConfig[] scenarios) {
            this.endOffsets = endOffsets;
            this.scenarios = scenarios;
        }

        static ScenarioSchedule build(List<TableConfig.ScenarioConfig> configs, long totalRows) {
            if (configs == null || configs.isEmpty() || totalRows <= 0L) return EMPTY;
            List<TableConfig.ScenarioConfig> active = new ArrayList<>(configs.size());
            long[] ends = new long[configs.size()];
            int n = 0;
            long cursor = 0L;
            for (int i = 0; i < configs.size() && cursor < totalRows; i++) {
                TableConfig.ScenarioConfig sc = configs.get(i);
                int cnt = sc.getCount();
                if (cnt <= 0) continue;
                cursor = Math.min(totalRows, cursor + cnt);
                ends[n] = cursor;
                active.add(sc);
                n++;
            }
            if (n == 0) return EMPTY;
            return new ScenarioSchedule(Arrays.copyOf(ends, n), active.toArray(TableConfig.ScenarioConfig[]::new));
        }

        TableConfig.ScenarioConfig forRow(long rowIndex) {
            if (scenarios.length == 0 || rowIndex >= endOffsets[endOffsets.length - 1]) {
                return null;
            }
            for (int i = 0; i < endOffsets.length; i++) {
                if (rowIndex < endOffsets[i]) {
                    return scenarios[i];
                }
            }
            return null;
        }
    }

    static ScenarioSchedule buildScenarioSchedule(List<TableConfig.ScenarioConfig> scenarios, long totalRows) {
        return ScenarioSchedule.build(scenarios, totalRows);
    }

    static ProjectConfig copyForPreview(
            ProjectConfigLoader configLoader, ProjectConfig src, TableId targetTable, int sampleSize
    ) {
        ProjectConfig copy = configLoader.parseYaml(configLoader.toYaml(src));
        copy.setDefaultRows(Math.min(sampleSize, 25));
        copy.setSubsetTables(List.of(targetTable.qualifiedName()));
        copy.setIncludeChildTables(false);
        for (TableConfig tc : copy.getTables().values()) {
            if (tc.getRows() != null) tc.setRows(Math.min(tc.getRows(), sampleSize));
            if (tc.getMaxPerParent() != null) tc.setMaxPerParent(Math.min(tc.getMaxPerParent(), 3));
            for (ParentCardinalityRuleConfig pcr : tc.getParentCardinalityRules()) {
                pcr.setMaxPerParent(Math.min(pcr.getMaxPerParent(), Math.max(pcr.getMinPerParent(), 3)));
            }
            if (tc.getLifecycleChain() != null) {
                for (LifecycleChainConfig.LifecycleStepConfig step : tc.getLifecycleChain().getSteps()) {
                    step.setMaxCount(Math.min(step.getMaxCount(), Math.max(step.getMinCount(), 3)));
                }
            }
            if (tc.getStateMachine() != null) {
                tc.getStateMachine().setMaxTransitions(Math.min(tc.getStateMachine().getMaxTransitions(), 6));
            }
            for (TableConfig.ScenarioConfig sc : tc.getScenarios()) {
                sc.setCount(Math.min(sc.getCount(), Math.max(1, sampleSize / 4)));
            }
        }
        return copy;
    }

    static String canonicalName(TableDef table, String colName) {
        return table.findColumn(colName).map(ColumnDef::name).orElse(colName);
    }

    static LocalDateTime resolveReferenceDateTime(ProjectConfig config) {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        if (config.getReferenceDate() != null && !config.getReferenceDate().isBlank()) {
            return DynamicDateParser.parseDateTime(config.getReferenceDate(), now, LocalTime.NOON);
        }
        return now;
    }

    static Map<String, Object> projectColumns(Map<String, Object> row, Set<String> cols) {
        Map<String, Object> projected = new LinkedHashMap<>();
        for (String col : cols) projected.put(col, CaseInsensitiveRowView.getCI(row, col));
        return projected;
    }

    static long deriveSeed(long baseSeed, String salt) {
        long h = baseSeed ^ 0x9E3779B97F4A7C15L;
        for (int i = 0; i < salt.length(); i++) {
            h = (h ^ salt.charAt(i)) * 0xBF58476D1CE4E5B9L;
        }
        return h ^ (h >>> 31);
    }

    static long deriveSeed(long baseSeed, long index) {
        long z = baseSeed + (index + 1L) * 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
