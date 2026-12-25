package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.planner.ShardPlanner;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.*;
import dev.sdg.core.stats.ConditionalGaussianCopula;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import net.datafaker.Faker;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * Cold per-table compilation and execution state extracted out of {@link RowGenerationPipeline}
 * so HotSpot C2 compiles the per-row inner loop cleanly with full escape analysis and inlining.
 */
final class TableExecutionContext {

    static final class CompiledFkPlan {
        final ForeignKeyDef fk;
        final boolean scoped;
        final boolean nullable;
        final boolean zipf;
        final int[] srcColIndices;
        final String[] srcColNames;
        final String[] targetColNames;
        final List<Map<String, Object>> targetPool;
        final ParentRowPool columnarPool;
        final int[] columnarTargetIndices;

        CompiledFkPlan(
                TableDef table,
                TableColumnLayout layout,
                ForeignKeyDef fk,
                boolean scoped,
                boolean zipf,
                List<Map<String, Object>> targetPool
        ) {
            this.fk = fk;
            this.scoped = scoped;
            this.nullable = table.isForeignKeyNullable(fk);
            this.zipf = zipf;
            int n = fk.sourceColumns().size();
            this.srcColIndices = new int[n];
            this.srcColNames = new String[n];
            this.targetColNames = new String[n];
            for (int i = 0; i < n; i++) {
                String canon = TableGenerationPlanner.canonicalName(table, fk.sourceColumns().get(i));
                this.srcColNames[i] = canon;
                this.srcColIndices[i] = layout.indexOf(canon);
                this.targetColNames[i] = fk.targetColumns().get(i);
            }
            this.targetPool = targetPool;
            if (targetPool instanceof ParentRowPool cp) {
                int[] tIdx = new int[n];
                boolean allFound = true;
                for (int i = 0; i < n; i++) {
                    tIdx[i] = cp.columnIndex(this.targetColNames[i]);
                    if (tIdx[i] < 0) allFound = false;
                }
                this.columnarPool = allFound ? cp : null;
                this.columnarTargetIndices = allFound ? tIdx : null;
            } else {
                this.columnarPool = null;
                this.columnarTargetIndices = null;
            }
        }
    }

    final TablePlan tp;
    final TableDef table;
    final TableConfig tc;
    final ProjectConfig config;
    final LocalDateTime runReferenceTime;
    final long tableSeed;
    final String tableQualifiedName;

    final TableColumnLayout layout;
    final ShardPlanner.TableShardSlice shardSlice;
    final RowAssignmentStream assignmentStream;
    final long scenarioRowsTotal;
    final long retryStrideRows;
    final TableGenerationPlanner.ScenarioSchedule scenarioSchedule;
    final UniqueConstraintGuard uniqueGuard;
    final SelfReferenceHierarchyTracker hierarchyTracker;
    final ScopedForeignKeyIndex scopedFkIndex;
    final IntervalSchedulePlanner intervalPlanner;
    final Set<String> intervalPartitionColsUpper;
    final TableCopulaRuntime copulaRuntime;
    final NullGroupEnforcer nullGroupEnforcer;
    final TimeSeriesDriftTracker driftTracker;
    final Set<String> driftPartitionColsUpper;
    final CategoricalDependencySampler catDepSampler;
    final ExclusiveGroupEnforcer.SummaryTracker xorSummary;

    final Set<String> retained;
    final ParentRowPool ownPool;
    final int[] ownPoolLayoutIndices;
    final List<RowGenerationPipeline.DeferredRowRef> ownDeferred;

    final CompiledColumnPlan[] compiledCols;
    final boolean[] orderedIsFkBound;
    final Map<String, ColumnRuleConfig> baseRules;
    final Set<String> fkBoundCols;
    final CompiledFkPlan[] activeFkPlans;
    final int[][] deferredFkColIndices;
    final List<LookupGroupSampler> lookupGroups;
    final Scd2PlanManager scd2Manager;
    final FastSpelCompiler.FastEvaluator[] rowInvariantFastEvals;
    final String[] rowInvariantNames;
    final boolean needsParentContext;
    final boolean hasCorrelatedGroups;
    final boolean hasScopedFks;
    final boolean hasPolymorphicFks;
    final boolean hasSelfRefFks;
    final boolean hasDeferredFks;
    final boolean hasExclusiveGroups;
    final boolean hasRowInvariants;
    final int maxRetries;

    private final Supplier<Faker> fakerFactory;
    private Faker lazyFaker;
    final Supplier<Faker> fakerSupplier = this::faker;

    TableExecutionContext(
            TablePlan tp,
            TableConfig tc,
            ProjectConfig config,
            Path workspaceDir,
            LocalDateTime runReferenceTime,
            Map<TableId, Set<String>> retainedColumnsByTable,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsByTable,
            InvariantEvaluator invariantEvaluator,
            StatisticalFidelityMonitor fidelityMonitor,
            ColumnValueGenerator valueGenerator,
            int maxRetries,
            Supplier<Faker> fakerFactory,
            ShardPlanner.TableShardSlice shardSlice
    ) throws IOException {
        this.tp = tp;
        this.table = tp.table();
        this.tc = tc;
        this.config = config;
        this.runReferenceTime = runReferenceTime;
        this.tableSeed = TableGenerationPlanner.deriveSeed(config.getSeed(), table.id().canonicalKey());
        this.tableQualifiedName = table.id().qualifiedName();
        this.fakerFactory = fakerFactory;
        this.maxRetries = maxRetries;
        this.shardSlice = shardSlice != null ? shardSlice : ShardPlanner.TableShardSlice.IDENTITY;

        RandomGenerator tableRng = new SplittableRandom(tableSeed);
        this.layout = TableColumnLayout.forTable(table);

        this.assignmentStream = RowAssignmentStream.create(
                tp, tc, parentPools, runReferenceTime, tableRng, fidelityMonitor, this.shardSlice.localRowLimit());
        long scenTotal = 0L;
        List<TableConfig.ScenarioConfig> scenarios = tc.getScenarios();
        for (int i = 0; i < scenarios.size(); i++) {
            scenTotal += scenarios.get(i).getCount();
        }
        this.scenarioRowsTotal = this.shardSlice.localRowLimit() >= 0L ? 0L : scenTotal;
        long knownTotal = assignmentStream.knownTotalRows();
        long globalMaxRow = this.shardSlice.localRowLimit() >= 0L
                ? Math.max(tp.targetRows(), scenTotal)
                : (knownTotal >= 0L ? Math.max(knownTotal, scenTotal) : Long.MAX_VALUE);
        this.retryStrideRows = (knownTotal >= 0L && this.shardSlice.globalStride() == 1L)
                ? Math.max(1L, Math.max(knownTotal, scenTotal))
                : Math.max(1_000_000_000L, globalMaxRow * this.shardSlice.globalStride());
        this.scenarioSchedule = TableGenerationPlanner.buildScenarioSchedule(scenarios, globalMaxRow);

        this.uniqueGuard = new UniqueConstraintGuard(table, tc.getLogicalUniqueKeys(), layout);
        this.hierarchyTracker = new SelfReferenceHierarchyTracker(tc.getSelfRefHierarchy());
        this.scopedFkIndex = ScopedForeignKeyIndex.build(tp, tc, parentPools);
        this.intervalPlanner = IntervalSchedulePlanner.create(table, tc.getNonOverlappingRanges());
        this.intervalPartitionColsUpper = intervalPlanner.requiredPartitionColumnsUpper();
        this.copulaRuntime = TableCopulaRuntime.build(
                tp, tc, config, runReferenceTime, parentPools, marginalsByTable, fidelityMonitor);
        marginalsByTable.put(table.id(), copulaRuntime.explicitMarginals());
        ForeignKeyDef drivingFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, tc);
        this.nullGroupEnforcer = NullGroupEnforcer.create(table, tc.getNullGroups(), fidelityMonitor);
        this.driftTracker = TimeSeriesDriftTracker.create(table, tc.getTimeSeriesDrifts(), config, drivingFk, fidelityMonitor);
        this.driftPartitionColsUpper = driftTracker.requiredLocalPartitionColumnsUpper();
        this.catDepSampler = CategoricalDependencySampler.create(table, tc.getCategoricalDependencies(), fidelityMonitor);
        this.xorSummary = ExclusiveGroupEnforcer.SummaryTracker.create(table, tc.getExclusiveGroups());

        this.retained = retainedColumnsByTable.getOrDefault(table.id(), Set.of());
        boolean keepOwnPool = !retained.isEmpty() || !tp.selfReferencingForeignKeys().isEmpty();
        Set<String> colsToKeep = keepOwnPool ? new LinkedHashSet<>(retained) : Set.of();
        if (keepOwnPool) {
            for (int i = 0; i < tp.selfReferencingForeignKeys().size(); i++) {
                colsToKeep.addAll(tp.selfReferencingForeignKeys().get(i).targetColumns());
            }
        }
        if (!keepOwnPool) {
            this.ownPool = null;
        } else if (VirtualSequencePool.isEligible(table, colsToKeep, !tp.selfReferencingForeignKeys().isEmpty())) {
            ColumnDef pkCol = table.findColumn(colsToKeep.iterator().next()).orElseThrow();
            this.ownPool = new VirtualSequencePool(table, pkCol);
        } else {
            this.ownPool = new ColumnarRowPool(table, colsToKeep);
        }
        this.ownPoolLayoutIndices = ownPool != null ? ownPool.mapLayoutIndices(layout) : null;
        this.ownDeferred = tp.deferredForeignKeys().isEmpty() ? List.of() : new ArrayList<>();

        List<ColumnDef> orderedCols = TableGenerationPlanner.orderColumnsForGeneration(table, config, catDepSampler);
        this.fkBoundCols = TableGenerationPlanner.collectFkColumns(tp, tc);
        this.baseRules = HashMap.newHashMap(orderedCols.size());
        this.compiledCols = new CompiledColumnPlan[orderedCols.size()];
        this.orderedIsFkBound = new boolean[orderedCols.size()];
        for (int ci = 0; ci < orderedCols.size(); ci++) {
            ColumnDef col = orderedCols.get(ci);
            ColumnRuleConfig resolved = config.resolveColumnRule(table.id(), col.name()).orElse(null);
            if (resolved != null) baseRules.put(col.name(), resolved);
            this.compiledCols[ci] = ColumnPlanCompiler.compile(
                    table, layout, col, resolved, config.getEdgeCaseRate(), runReferenceTime, valueGenerator);
            this.orderedIsFkBound[ci] = fkBoundCols.contains(col.name().toUpperCase(Locale.ROOT));
        }

        Map<ForeignKeyDef, List<Map<String, Object>>> filteredFkPools =
                ForeignKeyRowPopulator.precomputeFilteredFkPools(tp, tc, parentPools);
        boolean zipf = "ZIPF".equalsIgnoreCase(tc.getFkDistribution());
        List<ForeignKeyDef> activeFks = tp.activeForeignKeys();
        this.activeFkPlans = new CompiledFkPlan[activeFks.size()];
        for (int i = 0; i < activeFks.size(); i++) {
            ForeignKeyDef fk = activeFks.get(i);
            List<Map<String, Object>> pool = filteredFkPools.containsKey(fk)
                    ? filteredFkPools.get(fk)
                    : parentPools.getOrDefault(fk.targetTable(), List.of());
            this.activeFkPlans[i] = new CompiledFkPlan(table, layout, fk, scopedFkIndex.isScoped(fk), zipf, pool);
        }

        List<ForeignKeyDef> defFks = tp.deferredForeignKeys();
        this.deferredFkColIndices = new int[defFks.size()][];
        for (int i = 0; i < defFks.size(); i++) {
            List<String> srcCols = defFks.get(i).sourceColumns();
            int[] idx = new int[srcCols.size()];
            for (int j = 0; j < srcCols.size(); j++) {
                idx[j] = layout.indexOf(TableGenerationPlanner.canonicalName(table, srcCols.get(j)));
            }
            this.deferredFkColIndices[i] = idx;
        }

        this.lookupGroups = LookupGroupSampler.loadForTable(tc, table, workspaceDir);
        int scd2Rows = knownTotal >= 0L ? (int) Math.min(Integer.MAX_VALUE, Math.max(knownTotal, scenTotal)) : 0;
        this.scd2Manager = Scd2PlanManager.createIfConfigured(
                tc.getScd2(), table, scd2Rows, assignmentStream.materializedOrEmpty(), runReferenceTime.toLocalDate(), tableRng);

        List<RowInvariantConfig> rowInvariants = tc.getRowInvariants();
        this.rowInvariantFastEvals = new FastSpelCompiler.FastEvaluator[rowInvariants.size()];
        this.rowInvariantNames = new String[rowInvariants.size()];
        for (int i = 0; i < rowInvariants.size(); i++) {
            RowInvariantConfig ri = rowInvariants.get(i);
            this.rowInvariantFastEvals[i] = FastSpelCompiler.tryCompileForLayout(ri.getExpression(), layout);
            this.rowInvariantNames[i] = (ri.getName() != null && !ri.getName().isBlank())
                    ? ri.getName()
                    : "rowInvariant #" + (i + 1);
        }

        this.hasCorrelatedGroups = !tc.getCorrelatedGroups().isEmpty();
        this.hasScopedFks = !tc.getScopedForeignKeys().isEmpty();
        this.hasPolymorphicFks = !tc.getPolymorphicForeignKeys().isEmpty();
        this.hasSelfRefFks = !tp.selfReferencingForeignKeys().isEmpty();
        this.hasDeferredFks = !defFks.isEmpty();
        this.hasExclusiveGroups = !tc.getExclusiveGroups().isEmpty();
        this.hasRowInvariants = !rowInvariants.isEmpty();
        this.needsParentContext = computeNeedsParentContext(invariantEvaluator);
    }

    Faker faker() {
        if (lazyFaker == null) {
            lazyFaker = fakerFactory.get();
        }
        return lazyFaker;
    }

    String findFirstFailedRowInvariant(IndexedRow rowValues, ParentContext parentCtx) {
        List<RowInvariantConfig> invariants = tc.getRowInvariants();
        for (int i = 0; i < invariants.size(); i++) {
            FastSpelCompiler.FastEvaluator fast = rowInvariantFastEvals[i];
            boolean ok;
            if (fast != null) {
                try {
                    Object val = fast.eval(rowValues, parentCtx);
                    if (val instanceof Boolean b) ok = b;
                    else if (val instanceof Number n) ok = n.doubleValue() != 0.0;
                    else if (val instanceof String s) ok = Boolean.parseBoolean(s.trim());
                    else ok = false;
                } catch (RuntimeException ex) {
                    ok = false;
                }
            } else {
                ok = SpelExpressionEvaluator.SHARED.evaluateBoolean(
                        invariants.get(i).getExpression(), rowValues, parentCtx);
            }
            if (!ok) {
                return rowInvariantNames[i];
            }
        }
        return null;
    }

    static ColumnRuleConfig resolveEffectiveRule(
            ColumnDef col, ColumnRuleConfig baseRule,
            RowAssignmentPlanner.RowAssignment assignment, TableConfig.ScenarioConfig activeScenario
    ) {
        ColumnRuleConfig rule = baseRule;
        if (assignment != null && !assignment.ruleOverrides().isEmpty()) {
            for (Map.Entry<String, ColumnRuleConfig> e : assignment.ruleOverrides().entrySet()) {
                if (e.getKey().equalsIgnoreCase(col.name())) {
                    rule = e.getValue().mergeOver(rule);
                    break;
                }
            }
        }
        if (activeScenario != null && activeScenario.getColumnOverrides() != null) {
            for (Map.Entry<String, ColumnRuleConfig> e : activeScenario.getColumnOverrides().entrySet()) {
                if (e.getKey().equalsIgnoreCase(col.name())) {
                    rule = e.getValue().mergeOver(rule);
                    break;
                }
            }
        }
        return rule;
    }

    private boolean computeNeedsParentContext(InvariantEvaluator invariantEvaluator) {
        if (invariantEvaluator.hasMonitorsForTable(table.id())
                || copulaRuntime.hasCopulas()
                || !intervalPlanner.isEmpty()
                || !driftTracker.isEmpty()
                || !catDepSampler.isEmpty()
                || nullGroupEnforcer.hasConditional()
                || hasRowInvariants
                || !tc.getScenarios().isEmpty()
                || !tc.getParentCardinalityRules().isEmpty()
                || tc.getLifecycleChain() != null
                || tc.getStateMachine() != null) {
            return true;
        }
        for (int i = 0; i < compiledCols.length; i++) {
            ColumnRuleConfig r = compiledCols[i].baseRule;
            if (r == null) continue;
            GeneratorType t = r.getType();
            if (t == GeneratorType.COMPUTED || t == GeneratorType.CONDITIONAL
                    || t == GeneratorType.WEIGHTED_MIX || t == GeneratorType.PAYLOAD) {
                return true;
            }
            if (t == GeneratorType.RELATIVE_DATE && r.getAfterColumn() != null) {
                String after = r.getAfterColumn().toLowerCase(Locale.ROOT);
                if (after.startsWith("parent.") || after.startsWith("fk.")) return true;
            }
            if (SpelExpressionEvaluator.looksLikeSpel(r.getStartDate())
                    || SpelExpressionEvaluator.looksLikeSpel(r.getEndDate())) {
                return true;
            }
        }
        return false;
    }
}
