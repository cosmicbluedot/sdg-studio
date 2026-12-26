package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.SubsetGraphPlanner;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.util.*;

/**
 * Zero-YAML-round-trip shallow {@link ProjectConfig} cloner and FK-subgraph extractor for
 * sub-50 ms {@link InMemoryPreviewRunner} live and micro-diff previews.
 */
final class PreviewConfigCloner {

    private PreviewConfigCloner() {}

    static Set<TableId> extractSubgraphTableIds(
            SchemaModel rawSchema,
            ProjectConfig baseConfig,
            Set<TableId> seedTableIds,
            boolean includeChildren
    ) {
        if (seedTableIds == null || seedTableIds.isEmpty()) {
            return Set.of();
        }
        SchemaModel enriched = DependencyPlanner.enrichWithLogicalForeignKeys(rawSchema, baseConfig);
        Set<TableId> selected = new LinkedHashSet<>();
        Deque<TableId> queue = new ArrayDeque<>();
        for (TableId seed : seedTableIds) {
            if (enriched.findTable(seed).isPresent() && selected.add(seed)) {
                queue.add(seed);
            }
        }
        while (!queue.isEmpty()) {
            TableId cur = queue.poll();
            TableDef def = enriched.requireTable(cur);
            for (ForeignKeyDef fk : def.foreignKeys()) {
                if (enriched.findTable(fk.targetTable()).isPresent() && selected.add(fk.targetTable())) {
                    queue.add(fk.targetTable());
                }
            }
            if (baseConfig != null) {
                baseConfig.findTableConfig(cur).ifPresent(tc -> {
                    List<TableConfig.PolymorphicForeignKeyConfig> pfks = tc.getPolymorphicForeignKeys();
                    if (pfks != null) {
                        for (TableConfig.PolymorphicForeignKeyConfig pfk : pfks) {
                            if (pfk == null || pfk.getTargets() == null) continue;
                            for (TableConfig.PolymorphicTarget pt : pfk.getTargets().values()) {
                                if (pt == null || pt.getTable() == null) continue;
                                enriched.findTable(pt.getTable()).ifPresent(parent -> {
                                    if (selected.add(parent.id())) queue.add(parent.id());
                                });
                            }
                        }
                    }
                    List<ScopedForeignKeyConfig> sfks = tc.getScopedForeignKeys();
                    if (sfks != null) {
                        for (ScopedForeignKeyConfig sfk : sfks) {
                            if (sfk == null) continue;
                            for (ForeignKeyDef fk : def.foreignKeys()) {
                                if (matchesFkColumns(fk.sourceColumns(), sfk.getFkColumns())
                                        && enriched.findTable(fk.targetTable()).isPresent()
                                        && selected.add(fk.targetTable())) {
                                    queue.add(fk.targetTable());
                                }
                            }
                        }
                    }
                });
            }
            if (includeChildren) {
                for (ForeignKeyDef incoming : enriched.incomingForeignKeys(cur)) {
                    TableId childId = incoming.sourceTable();
                    if (enriched.findTable(childId).isPresent() && selected.add(childId)) {
                        queue.add(childId);
                    }
                }
            }
        }
        return selected;
    }

    static ProjectConfig shallowCloneForSubgraph(
            SchemaModel schema,
            ProjectConfig baseConfig,
            Set<TableId> subgraphIds
    ) {
        ProjectConfig copy = new ProjectConfig();
        if (baseConfig == null) {
            copy.setDialect(schema.dialect());
            return copy;
        }
        copy.setSchemaVersion(baseConfig.getSchemaVersion());
        copy.setName(baseConfig.getName());
        copy.setDialect(baseConfig.getDialect() != null ? baseConfig.getDialect() : schema.dialect());
        copy.setLocale(baseConfig.getLocale());
        copy.setReferenceDate(baseConfig.getReferenceDate());
        copy.setSeed(baseConfig.getSeed());
        copy.setDefaultRows(baseConfig.getDefaultRows());
        copy.setEdgeCaseRate(baseConfig.getEdgeCaseRate());
        copy.setChunkCommitSize(baseConfig.getChunkCommitSize());
        copy.setWorkers(baseConfig.getWorkers());
        copy.setDdlFiles(nonNullList(baseConfig.getDdlFiles()));
        copy.setDataSources(nonNullList(baseConfig.getDataSources()));
        copy.setProjectTables(nonNullList(baseConfig.getProjectTables()));
        copy.setSubsetTables(nonNullList(baseConfig.getSubsetTables()));
        copy.setIncludeChildTables(baseConfig.isIncludeChildTables());
        copy.setProtectedHostPatterns(nonNullList(baseConfig.getProtectedHostPatterns()));
        copy.setTemplates(baseConfig.getTemplates() != null
                ? new LinkedHashMap<>(baseConfig.getTemplates()) : new LinkedHashMap<>());
        copy.setTemplateColumnPatterns(baseConfig.getTemplateColumnPatterns() != null
                ? new LinkedHashMap<>(baseConfig.getTemplateColumnPatterns()) : new LinkedHashMap<>());
        copy.setLogicalForeignKeys(nonNullList(baseConfig.getLogicalForeignKeys()));
        copy.setMasking(cloneMasking(baseConfig.getMasking()));

        boolean scoped = subgraphIds != null && !subgraphIds.isEmpty();
        copy.setAssertions(filterAssertions(schema, baseConfig.getAssertions(), subgraphIds, scoped));
        copy.setInvariants(filterInvariants(schema, baseConfig.getInvariants(), subgraphIds, scoped));

        Map<String, TableConfig> clonedTables = new LinkedHashMap<>();
        if (scoped) {
            for (TableId id : subgraphIds) {
                baseConfig.findTableConfig(id).ifPresent(tc -> clonedTables.put(id.qualifiedName(), cloneTableConfig(tc)));
            }
        } else if (baseConfig.getTables() != null) {
            baseConfig.getTables().forEach((k, v) -> {
                if (v != null) clonedTables.put(k, cloneTableConfig(v));
            });
        }
        copy.setTables(clonedTables);
        return copy;
    }

    static TableConfig cloneTableConfig(TableConfig src) {
        if (src == null) return null;
        TableConfig dst = new TableConfig();
        dst.setMode(src.getMode());
        dst.setRows(src.getRows());
        dst.setParentTable(src.getParentTable());
        dst.setMinPerParent(src.getMinPerParent());
        dst.setMaxPerParent(src.getMaxPerParent());
        dst.setCardinalityDistribution(src.getCardinalityDistribution());
        dst.setCardinalityMean(src.getCardinalityMean());
        dst.setCardinalityDispersion(src.getCardinalityDispersion());
        dst.setFkDistribution(src.getFkDistribution());
        dst.setSeedFile(src.getSeedFile());
        dst.setCorrelatedGroups(nonNullList(src.getCorrelatedGroups()));
        dst.setScenarios(cloneScenarios(src.getScenarios()));
        dst.setFilteredForeignKeys(nonNullList(src.getFilteredForeignKeys()));
        dst.setPolymorphicForeignKeys(clonePolymorphicFks(src.getPolymorphicForeignKeys()));
        dst.setRollups(nonNullList(src.getRollups()));
        dst.setLookupGroups(nonNullList(src.getLookupGroups()));
        dst.setScd2(src.getScd2());
        dst.setParentCardinalityRules(cloneParentCardRules(src.getParentCardinalityRules()));
        dst.setLifecycleChain(cloneLifecycleChain(src.getLifecycleChain()));
        dst.setSiblingSplits(nonNullList(src.getSiblingSplits()));
        dst.setExclusiveGroups(nonNullList(src.getExclusiveGroups()));
        dst.setLogicalUniqueKeys(nonNullList(src.getLogicalUniqueKeys()));
        dst.setRowInvariants(nonNullList(src.getRowInvariants()));
        dst.setSelfRefHierarchy(src.getSelfRefHierarchy());
        dst.setScopedForeignKeys(nonNullList(src.getScopedForeignKeys()));
        dst.setStateMachine(cloneStateMachine(src.getStateMachine()));
        dst.setNonOverlappingRanges(nonNullList(src.getNonOverlappingRanges()));
        dst.setLinkedColumns(nonNullList(src.getLinkedColumns()));
        dst.setNullGroups(nonNullList(src.getNullGroups()));
        dst.setTimeSeriesDrifts(nonNullList(src.getTimeSeriesDrifts()));
        dst.setCategoricalDependencies(nonNullList(src.getCategoricalDependencies()));
        dst.setColumns(src.getColumns() != null ? new LinkedHashMap<>(src.getColumns()) : new LinkedHashMap<>());
        return dst;
    }

    private static List<TableConfig.ScenarioConfig> cloneScenarios(List<TableConfig.ScenarioConfig> src) {
        if (src == null || src.isEmpty()) return new ArrayList<>();
        List<TableConfig.ScenarioConfig> out = new ArrayList<>(src.size());
        for (TableConfig.ScenarioConfig sc : src) {
            if (sc == null) continue;
            TableConfig.ScenarioConfig c = new TableConfig.ScenarioConfig();
            c.setName(sc.getName());
            c.setCount(sc.getCount());
            c.setColumnOverrides(sc.getColumnOverrides() != null ? new LinkedHashMap<>(sc.getColumnOverrides()) : new LinkedHashMap<>());
            out.add(c);
        }
        return out;
    }

    private static List<TableConfig.PolymorphicForeignKeyConfig> clonePolymorphicFks(
            List<TableConfig.PolymorphicForeignKeyConfig> src
    ) {
        if (src == null || src.isEmpty()) return new ArrayList<>();
        List<TableConfig.PolymorphicForeignKeyConfig> out = new ArrayList<>(src.size());
        for (TableConfig.PolymorphicForeignKeyConfig pfk : src) {
            if (pfk == null || pfk.getDiscriminatorColumn() == null || pfk.getTargetColumn() == null) continue;
            TableConfig.PolymorphicForeignKeyConfig c = new TableConfig.PolymorphicForeignKeyConfig();
            c.setDiscriminatorColumn(pfk.getDiscriminatorColumn());
            c.setTargetColumn(pfk.getTargetColumn());
            c.setTargets(pfk.getTargets() != null ? new LinkedHashMap<>(pfk.getTargets()) : new LinkedHashMap<>());
            out.add(c);
        }
        return out;
    }

    private static List<ParentCardinalityRuleConfig> cloneParentCardRules(List<ParentCardinalityRuleConfig> src) {
        if (src == null || src.isEmpty()) return new ArrayList<>();
        List<ParentCardinalityRuleConfig> out = new ArrayList<>(src.size());
        for (ParentCardinalityRuleConfig r : src) {
            if (r == null) continue;
            ParentCardinalityRuleConfig c = new ParentCardinalityRuleConfig();
            c.setName(r.getName());
            c.setWhen(r.getWhen());
            c.setMinPerParent(r.getMinPerParent());
            c.setMaxPerParent(r.getMaxPerParent());
            c.setCardinalityDistribution(r.getCardinalityDistribution());
            c.setCardinalityMean(r.getCardinalityMean());
            c.setCardinalityDispersion(r.getCardinalityDispersion());
            c.setColumnOverrides(r.getColumnOverrides() != null ? new LinkedHashMap<>(r.getColumnOverrides()) : new LinkedHashMap<>());
            out.add(c);
        }
        return out;
    }

    private static LifecycleChainConfig cloneLifecycleChain(LifecycleChainConfig src) {
        if (src == null) return null;
        LifecycleChainConfig c = new LifecycleChainConfig();
        c.setParentTable(src.getParentTable());
        c.setSequenceColumn(src.getSequenceColumn());
        c.setDateColumn(src.getDateColumn());
        c.setAnchorDateExpression(src.getAnchorDateExpression());
        c.setBusinessDaysOnly(src.getBusinessDaysOnly());
        List<LifecycleChainConfig.LifecycleStepConfig> rawSteps = src.getSteps();
        List<LifecycleChainConfig.LifecycleStepConfig> steps = new ArrayList<>(rawSteps != null ? rawSteps.size() : 0);
        if (rawSteps != null) {
            for (LifecycleChainConfig.LifecycleStepConfig st : rawSteps) {
                if (st == null) continue;
                LifecycleChainConfig.LifecycleStepConfig sc = new LifecycleChainConfig.LifecycleStepConfig();
                sc.setName(st.getName());
                sc.setWhen(st.getWhen());
                sc.setMinCount(st.getMinCount());
                sc.setMaxCount(st.getMaxCount());
                sc.setProbability(st.getProbability());
                sc.setDayGapMin(st.getDayGapMin());
                sc.setDayGapMax(st.getDayGapMax());
                sc.setDayGapDistribution(st.getDayGapDistribution());
                sc.setDayGapMedian(st.getDayGapMedian());
                sc.setDayGapP90(st.getDayGapP90());
                sc.setColumnOverrides(st.getColumnOverrides() != null ? new LinkedHashMap<>(st.getColumnOverrides()) : new LinkedHashMap<>());
                steps.add(sc);
            }
        }
        if (steps.isEmpty()) return null;
        c.setSteps(steps);
        return c;
    }

    private static StateMachineConfig cloneStateMachine(StateMachineConfig src) {
        if (src == null) return null;
        StateMachineConfig c = new StateMachineConfig();
        c.setName(src.getName());
        c.setParentTable(src.getParentTable());
        c.setStateColumn(src.getStateColumn());
        c.setSequenceColumn(src.getSequenceColumn());
        c.setDateColumn(src.getDateColumn());
        c.setAnchorDateExpression(src.getAnchorDateExpression());
        c.setBusinessDaysOnly(src.getBusinessDaysOnly());
        c.setInitialState(src.getInitialState());
        c.setMaxTransitions(src.getMaxTransitions());
        c.setMaxVisitsPerState(src.getMaxVisitsPerState());
        c.setStates(nonNullList(src.getStates()));
        return c;
    }

    private static MaskingConfig cloneMasking(MaskingConfig src) {
        if (src == null) return null;
        MaskingConfig c = new MaskingConfig();
        c.setFkMode(src.getFkMode());
        c.setRevalidateConstraints(src.isRevalidateConstraints());
        c.setPreserveSourceIds(src.isPreserveSourceIds());
        c.setDefaultMaxRowsPerTable(src.getDefaultMaxRowsPerTable());
        c.setBatchCommitSize(src.getBatchCommitSize());
        c.setParallelism(src.getParallelism());
        c.setSeed(src.getSeed());
        c.setIncludedTables(nonNullList(src.getIncludedTables()));
        c.setTableWhereClauses(src.getTableWhereClauses() != null ? new LinkedHashMap<>(src.getTableWhereClauses()) : new LinkedHashMap<>());
        c.setTableRowLimits(src.getTableRowLimits() != null ? new LinkedHashMap<>(src.getTableRowLimits()) : new LinkedHashMap<>());
        c.setTables(src.getTables() != null ? new LinkedHashMap<>(src.getTables()) : new LinkedHashMap<>());
        c.setFpeOptions(src.getFpeOptions() != null ? new LinkedHashMap<>(src.getFpeOptions()) : new LinkedHashMap<>());
        c.setExemptions(src.getExemptions() != null ? new LinkedHashMap<>(src.getExemptions()) : new LinkedHashMap<>());
        c.setSubset(src.getSubset());
        return c;
    }

    private static List<ProjectConfig.AssertionConfig> filterAssertions(
            SchemaModel schema, List<ProjectConfig.AssertionConfig> list, Set<TableId> ids, boolean scoped
    ) {
        if (list == null || list.isEmpty()) return new ArrayList<>();
        if (!scoped) return nonNullList(list);
        List<ProjectConfig.AssertionConfig> out = new ArrayList<>();
        for (ProjectConfig.AssertionConfig a : list) {
            if (a == null) continue;
            TableDef tbl = SubsetGraphPlanner.findTable(schema.allTables(), a.getTable());
            if (tbl != null && ids.contains(tbl.id())) out.add(a);
        }
        return out;
    }

    private static List<BusinessInvariantConfig> filterInvariants(
            SchemaModel schema, List<BusinessInvariantConfig> list, Set<TableId> ids, boolean scoped
    ) {
        if (list == null || list.isEmpty()) return new ArrayList<>();
        if (!scoped) return nonNullList(list);
        List<BusinessInvariantConfig> out = new ArrayList<>();
        for (BusinessInvariantConfig inv : list) {
            if (inv == null) continue;
            TableDef primary = SubsetGraphPlanner.findTable(schema.allTables(), inv.getTable());
            if (primary == null || !ids.contains(primary.id())) continue;
            if (inv.getChildTable() != null && !inv.getChildTable().isBlank()) {
                TableDef child = SubsetGraphPlanner.findTable(schema.allTables(), inv.getChildTable());
                if (child == null || !ids.contains(child.id())) continue;
            }
            out.add(inv);
        }
        return out;
    }

    private static <T> List<T> nonNullList(List<T> src) {
        if (src == null || src.isEmpty()) return new ArrayList<>();
        List<T> out = new ArrayList<>(src.size());
        for (T item : src) {
            if (item != null) out.add(item);
        }
        return out;
    }

    private static boolean matchesFkColumns(List<String> a, List<String> b) {
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).equalsIgnoreCase(b.get(i))) return false;
        }
        return true;
    }

    static void clampAndPrepareConfig(
            ProjectConfig config, dev.sdg.core.planner.GenerationPlan plan, int maxRows, List<String> warnings
    ) {
        int rawDefault = config.getDefaultRows();
        int origDefault = rawDefault > 0 ? rawDefault : maxRows;
        config.setDefaultRows(Math.min(origDefault, maxRows));

        for (TableConfig tc : config.getTables().values()) {
            if (tc != null) clampTableConfig(tc, origDefault, config.getDefaultRows(), maxRows);
        }
        for (dev.sdg.core.planner.TablePlan tp : plan.insertOrder()) {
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
            tc.getStateMachine().setMaxTransitions(Math.min(tc.getStateMachine().getMaxTransitions(), 6));
        }
        scaleScenarios(tc.getScenarios(), originalRows, previewRows);
    }

    private static int clampMinChild(int origMin) {
        return origMin >= 1 ? Math.clamp(origMin, 1, 3) : 0;
    }

    private static int clampMaxChild(int floor, int origMax) {
        return Math.max(floor, Math.min(origMax, 3));
    }

    private static void scaleScenarios(List<TableConfig.ScenarioConfig> scenarios, int originalRows, int previewRows) {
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

    static void filterChecksToPlannedTables(SchemaModel schema, ProjectConfig config, Set<TableId> plannedIds) {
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
}
