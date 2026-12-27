package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.planner.ShardPlanner;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.*;
import dev.sdg.core.stats.ConditionalGaussianCopula;
import dev.sdg.core.stats.HolidayCalendarBitset;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import net.datafaker.Faker;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Supplier;

/**
 * Cold per-table compilation and execution state extracted out of {@link RowGenerationPipeline}
 * so HotSpot C2 compiles the per-row inner loop cleanly with full escape analysis and inlining.
 */
final class TableExecutionContext {

    static final long RETRY_STRIDE = 1_000_000_000_000L;
    static final long FAKER_SALT = 0xF1357AEA2E62A9C5L;

    static final long FM_ASSIGNMENT_OVERRIDES  = 1L << 0;
    static final long FM_SCENARIOS             = 1L << 1;
    static final long FM_EXCLUSIVE_GROUPS      = 1L << 2;
    static final long FM_NULL_GROUPS           = 1L << 3;
    static final long FM_CORRELATED_GROUPS     = 1L << 4;
    static final long FM_LOOKUP_GROUPS         = 1L << 5;
    static final long FM_SCD2                  = 1L << 6;
    static final long FM_SELF_REF_FKS          = 1L << 7;
    static final long FM_DEFERRED_FKS          = 1L << 8;
    static final long FM_SCOPED_FKS            = 1L << 9;
    static final long FM_POLYMORPHIC_FKS       = 1L << 10;
    static final long FM_INTERVALS             = 1L << 11;
    static final long FM_COPULAS               = 1L << 12;
    static final long FM_DRIFT                 = 1L << 13;
    static final long FM_CAT_DEPS              = 1L << 14;
    static final long FM_ROW_INVARIANTS        = 1L << 15;
    static final long FM_NEEDS_PARENT_CONTEXT  = 1L << 16;
    static final long FM_NON_MONOTONIC_UNIQUE  = 1L << 17;
    static final long FM_ROLLUP_OR_INVARIANTS  = 1L << 18;
    static final long FM_PRE_POPULATED         = 1L << 19;
    static final long FM_OVERFLOW_EDGE_COLS    = 1L << 20;
    static final long FM_STATE_ACCUMULATORS    = 1L << 21;
    static final long FM_DAG_EDGES             = 1L << 22;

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
                TableDef table, TableColumnLayout layout, ForeignKeyDef fk,
                boolean scoped, boolean zipf, List<Map<String, Object>> targetPool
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

    final int tableOrdinal;
    final TablePlan tp;
    final TableDef table;
    final TableId tableId;
    final TableConfig tc;
    final ProjectConfig config;
    final LocalDateTime runReferenceTime;
    final long tableSeed;
    final String tableQualifiedName;
    final double edgeCaseRate;
    final ColumnValueGenerator valueGenerator;
    final Map<TableId, List<Map<String, Object>>> parentPools;
    final RollupTracker rollupTracker;
    final InvariantEvaluator invariantEvaluator;
    final StatisticalFidelityMonitor fidelityMonitor;

    final CounterRng rowRng = new CounterRng();
    final CounterRng fakerRng = new CounterRng();
    final ReseedableCounterRandom fakerRandom = new ReseedableCounterRandom(fakerRng);
    final TableColumnLayout layout;
    final ShardPlanner.TableShardSlice shardSlice;
    final boolean suppressSink;
    final RowAssignmentStream assignmentStream;
    final long scenarioRowsTotal;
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
    final HolidayCalendarBitset holidayCalendar;
    final MultiHopPathResolver multiHopResolver;
    final PolymorphicFkIndex polyFkIndex;
    final LedgerAccumulatorEngine ledgerEngine;
    final DagEdgeEnforcer dagEnforcer;

    final Set<String> retained;
    final ParentRowPool ownPool;
    final int[] ownPoolLayoutIndices;
    final List<RowGenerationPipeline.DeferredRowRef> ownDeferred;

    final CompiledColumnPlan[] compiledCols;
    final CompiledColumnPlan[] nonFkCompiledCols;
    final boolean[] orderedIsFkBound;
    final Map<String, ColumnRuleConfig> baseRules;
    final Set<String> fkBoundCols;
    final CompiledFkPlan[] activeFkPlans;
    final boolean hasActiveFks;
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
    final boolean usesFaker;
    final boolean tracksFidelity;
    final long featureMask;
    final boolean fastStatelessPath;
    final RowStageExecutor.RowStage[] stages;
    final int maxRetries;

    private final Locale locale;
    private Faker lazyFaker;
    final Supplier<Faker> fakerSupplier = this::faker;

    TableExecutionContext(
            int tableOrdinal,
            TablePlan tp,
            TableConfig tc,
            ProjectConfig config,
            Path workspaceDir,
            LocalDateTime runReferenceTime,
            Map<TableId, Set<String>> retainedColumnsByTable,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsByTable,
            RollupTracker rollupTracker,
            InvariantEvaluator invariantEvaluator,
            StatisticalFidelityMonitor fidelityMonitor,
            ColumnValueGenerator valueGenerator,
            int maxRetries,
            ShardPlanner.TableShardSlice shardSlice
    ) throws IOException {
        this(tableOrdinal, tp, tc, config, workspaceDir, runReferenceTime, retainedColumnsByTable,
                parentPools, marginalsByTable, rollupTracker, invariantEvaluator, fidelityMonitor,
                valueGenerator, maxRetries, shardSlice, null);
    }

    TableExecutionContext(
            int tableOrdinal,
            TablePlan tp,
            TableConfig tc,
            ProjectConfig config,
            Path workspaceDir,
            LocalDateTime runReferenceTime,
            Map<TableId, Set<String>> retainedColumnsByTable,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsByTable,
            RollupTracker rollupTracker,
            InvariantEvaluator invariantEvaluator,
            StatisticalFidelityMonitor fidelityMonitor,
            ColumnValueGenerator valueGenerator,
            int maxRetries,
            ShardPlanner.TableShardSlice shardSlice,
            ParentProjectionAnalyzer.ProjectionPlan projectionPlan
    ) throws IOException {
        this.tableOrdinal = tableOrdinal;
        this.tp = tp;
        this.table = tp.table();
        this.tableId = this.table.id();
        this.tc = tc;
        this.config = config;
        this.runReferenceTime = runReferenceTime;
        this.tableSeed = TableGenerationPlanner.deriveSeed(config.getSeed(), table.id().canonicalKey());
        this.tableQualifiedName = table.id().qualifiedName();
        this.edgeCaseRate = config.getEdgeCaseRate();
        this.valueGenerator = valueGenerator;
        this.parentPools = parentPools;
        this.rollupTracker = rollupTracker;
        this.invariantEvaluator = invariantEvaluator;
        this.fidelityMonitor = fidelityMonitor;
        this.locale = Locale.forLanguageTag(config.getLocale());
        this.maxRetries = maxRetries;
        this.shardSlice = shardSlice != null ? shardSlice : ShardPlanner.TableShardSlice.IDENTITY;
        this.suppressSink = this.shardSlice.suppressSink();

        CounterRng tableRng = new CounterRng(tableSeed);
        this.layout = TableColumnLayout.forTable(table);
        this.holidayCalendar = HolidayCalendarBitset.fromConfig(config.getHolidayCalendar());

        this.assignmentStream = RowAssignmentStream.create(
                tp, tc, parentPools, runReferenceTime, tableRng, fidelityMonitor,
                this.shardSlice.localRowLimit(), this.tableSeed, this.holidayCalendar);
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
        this.scenarioSchedule = TableGenerationPlanner.buildScenarioSchedule(scenarios, globalMaxRow);

        Map<TableId, TablePlan> plansById = projectionPlan != null ? projectionPlan.tablePlansById() : Map.of();
        ForeignKeyDef drivingFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, tc);
        Set<String> multiHopPaths = projectionPlan != null
                ? projectionPlan.multiHopPathsByTable().getOrDefault(tableId, Set.of()) : Set.of();

        this.uniqueGuard = new UniqueConstraintGuard(table, tc.getLogicalUniqueKeys(), layout);
        this.hierarchyTracker = new SelfReferenceHierarchyTracker(tc.getSelfRefHierarchy());
        this.multiHopResolver = MultiHopPathResolver.buildForPaths(tp, drivingFk, multiHopPaths, plansById, parentPools);
        this.scopedFkIndex = ScopedForeignKeyIndex.build(tp, tc, parentPools, plansById);
        this.polyFkIndex = PolymorphicFkIndex.build(table, tc, parentPools);
        this.intervalPlanner = IntervalSchedulePlanner.create(table, tc.getNonOverlappingRanges(), this.holidayCalendar);
        this.intervalPartitionColsUpper = intervalPlanner.requiredPartitionColumnsUpper();
        this.copulaRuntime = TableCopulaRuntime.build(
                tp, tc, config, runReferenceTime, parentPools, marginalsByTable, fidelityMonitor, this.holidayCalendar);
        marginalsByTable.put(table.id(), copulaRuntime.explicitMarginals());
        TableFeatureHelper.initMultivariateFidelity(this);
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
            long lineageSalt = ((long) tableOrdinal) << 32;
            this.ownPool = new VirtualSequencePool(
                    table, pkCol, lineageSalt, this.shardSlice.globalStart(), this.shardSlice.globalStride());
        } else {
            this.ownPool = new ColumnarRowPool(table, colsToKeep);
        }
        this.ownPoolLayoutIndices = ownPool != null ? ownPool.mapLayoutIndices(layout) : null;
        this.ownDeferred = tp.deferredForeignKeys().isEmpty() ? List.of() : new ArrayList<>();

        List<ColumnDef> orderedCols = TableGenerationPlanner.orderColumnsForGeneration(table, config, catDepSampler);
        this.fkBoundCols = TableGenerationPlanner.collectFkColumns(tp, tc, config);
        this.baseRules = HashMap.newHashMap(orderedCols.size());
        this.compiledCols = new CompiledColumnPlan[orderedCols.size()];
        this.orderedIsFkBound = new boolean[orderedCols.size()];
        List<CompiledColumnPlan> nonFkList = new ArrayList<>(orderedCols.size());
        for (int ci = 0; ci < orderedCols.size(); ci++) {
            ColumnDef col = orderedCols.get(ci);
            ColumnRuleConfig resolved = config.resolveColumnRule(table.id(), col.name()).orElse(null);
            if (resolved != null) baseRules.put(col.name(), resolved);
            CompiledColumnPlan plan = ColumnPlanCompiler.compile(
                    table, layout, col, resolved, config.getEdgeCaseRate(), runReferenceTime,
                    valueGenerator, this.holidayCalendar);
            this.compiledCols[ci] = plan;
            boolean fkBound = fkBoundCols.contains(col.name().toUpperCase(Locale.ROOT));
            this.orderedIsFkBound[ci] = fkBound;
            if (!fkBound) {
                nonFkList.add(plan);
            }
        }
        this.nonFkCompiledCols = nonFkList.toArray(CompiledColumnPlan[]::new);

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
        this.hasActiveFks = this.activeFkPlans.length > 0;
        this.ledgerEngine = LedgerAccumulatorEngine.create(tp, tc, config, layout, activeFkPlans, parentPools);
        this.dagEnforcer = DagEdgeEnforcer.create(tp, tc, activeFkPlans, scopedFkIndex, plansById, parentPools);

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
        this.needsParentContext = TableFeatureHelper.computeNeedsParentContext(this, invariantEvaluator);
        this.usesFaker = TableFeatureHelper.computeUsesFaker(this);
        this.tracksFidelity = fidelityMonitor != null && fidelityMonitor.tracksTable(tableQualifiedName);
        this.featureMask = TableFeatureHelper.computeFeatureMask(this, rollupTracker, invariantEvaluator);
        this.fastStatelessPath = this.featureMask == 0L;
        this.stages = this.fastStatelessPath ? new RowStageExecutor.RowStage[0] : RowStageExecutor.compileStages(this);
    }

    Faker faker() {
        if (lazyFaker == null) lazyFaker = new Faker(locale, fakerRandom);
        return lazyFaker;
    }

    void reseedFaker(long lineageUid) {
        fakerRng.reseed(tableSeed ^ FAKER_SALT, lineageUid, 0L, 0);
    }

    void retainInPool(IndexedRow rowValues, long lineageUid) {
        ownPool.addProjected(rowValues, ownPoolLayoutIndices, lineageUid);
    }

    void recordStatelessFidelity(IndexedRow rowValues) {
        copulaRuntime.recordRowForFidelity(rowValues, ParentContext.EMPTY, fidelityMonitor);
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
            if (!ok) return rowInvariantNames[i];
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
                if (e.getKey().equalsIgnoreCase(col.name())) { rule = e.getValue().mergeOver(rule); break; }
            }
        }
        if (activeScenario != null && activeScenario.getColumnOverrides() != null) {
            for (Map.Entry<String, ColumnRuleConfig> e : activeScenario.getColumnOverrides().entrySet()) {
                if (e.getKey().equalsIgnoreCase(col.name())) { rule = e.getValue().mergeOver(rule); break; }
            }
        }
        return rule;
    }
}
