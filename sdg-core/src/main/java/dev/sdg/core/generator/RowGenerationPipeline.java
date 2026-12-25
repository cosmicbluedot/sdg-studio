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
import java.util.function.BooleanSupplier;
import java.util.random.RandomGenerator;

/**
 * Per-table row generation pipeline executed by {@link SyntheticDataGenerator}, handling
 * constructive row assignments, XOR/null groups, FK resolution, copulas, time-series drift,
 * CPTs, uniqueness/invariant retries, columnar pool retention, and fidelity recording.
 */
final class RowGenerationPipeline {

    private static final int MAX_UNIQUE_RETRIES = 25;

    private final ColumnValueGenerator valueGenerator;

    record DeferredRowRef(int rowIndex, Map<String, Object> pkValues) {}

    RowGenerationPipeline(ColumnValueGenerator valueGenerator) {
        this.valueGenerator = valueGenerator;
    }

    long generateTableRows(
            TablePlan tp,
            TableConfig tc,
            ProjectConfig config,
            Path workspaceDir,
            LocalDateTime runReferenceTime,
            Map<TableId, Set<String>> retainedColumnsByTable,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsByTable,
            Map<TableId, List<DeferredRowRef>> deferredRowsByTable,
            RollupTracker rollupTracker,
            InvariantEvaluator invariantEvaluator,
            StatisticalFidelityMonitor fidelityMonitor,
            RowSink sink,
            QualityReport.Accumulator acc,
            BooleanSupplier isCancelled,
            ShardPlanner.TableShardSlice shardSlice
    ) throws IOException {
        long tableSeed = TableGenerationPlanner.deriveSeed(config.getSeed(), tp.table().id().canonicalKey());
        Locale locale = Locale.forLanguageTag(config.getLocale());
        TableExecutionContext ctx = new TableExecutionContext(
                tp, tc, config, workspaceDir, runReferenceTime,
                retainedColumnsByTable, parentPools, marginalsByTable,
                invariantEvaluator, fidelityMonitor, valueGenerator, resolveMaxRetries(tc),
                () -> new Faker(locale, new Random(tableSeed)), shardSlice);
        acc.bindLayout(ctx.layout);

        IndexedRow scratchRow = new IndexedRow(ctx.layout);
        Set<String> overflowEdgeCols = ctx.layout.size() > 64 ? new HashSet<>(4) : null;
        RowAssignmentStream stream = ctx.assignmentStream;
        long r = 0L;

        while (stream.hasNext() || r < ctx.scenarioRowsTotal) {
            if (isCancelled.getAsBoolean()) {
                throw new RunCancelledException();
            }
            long globalRowIdx = ctx.shardSlice.toGlobalRowIndex(r);
            TableConfig.ScenarioConfig activeScenario = ctx.scenarioSchedule.forRow(globalRowIdx);
            RowAssignmentPlanner.RowAssignment assignment = stream.hasNext()
                    ? stream.next()
                    : RowAssignmentPlanner.RowAssignment.UNASSIGNED;
            Scd2PlanManager.Slot scd2Slot = ctx.scd2Manager != null ? ctx.scd2Manager.slotForRow((int) r) : null;

            generateSingleRow(
                    ctx, r, globalRowIdx, activeScenario, assignment, scd2Slot,
                    scratchRow, overflowEdgeCols, parentPools,
                    rollupTracker, invariantEvaluator, fidelityMonitor, sink, acc, isCancelled);
            r++;
        }

        ctx.xorSummary.emitTo(ctx.tableQualifiedName, fidelityMonitor);
        parentPools.put(ctx.table.id(), (!ctx.retained.isEmpty() && ctx.ownPool != null) ? ctx.ownPool : List.of());
        if (!ctx.ownDeferred.isEmpty()) {
            deferredRowsByTable.put(ctx.table.id(), ctx.ownDeferred);
        }
        sink.onTableEnd(ctx.table, r);
        return ctx.shardSlice.suppressSink() ? 0L : r;
    }

    private void generateSingleRow(
            TableExecutionContext ctx,
            long r,
            long globalRowIdx,
            TableConfig.ScenarioConfig activeScenario,
            RowAssignmentPlanner.RowAssignment assignment,
            Scd2PlanManager.Slot scd2Slot,
            IndexedRow rowValues,
            Set<String> overflowEdgeCols,
            Map<TableId, List<Map<String, Object>>> parentPools,
            RollupTracker rollupTracker,
            InvariantEvaluator invariantEvaluator,
            StatisticalFidelityMonitor fidelityMonitor,
            RowSink sink,
            QualityReport.Accumulator acc,
            BooleanSupplier isCancelled
    ) {
        long rowSeed = TableGenerationPlanner.deriveSeed(ctx.tableSeed, globalRowIdx);
        RandomGenerator rowRng = new SplittableRandom(rowSeed);
        ParentContext finalParentCtx = ParentContext.EMPTY;
        IntervalSchedulePlanner.PendingSlots finalPendingIntervals = IntervalSchedulePlanner.PendingSlots.EMPTY;
        TimeSeriesDriftTracker.PendingUpdates finalPendingDrift = TimeSeriesDriftTracker.PendingUpdates.EMPTY;
        int chosenSelfParentIdx = -1;
        int attemptsUsed = 0;
        long edgeMask = 0L;

        for (int attempt = 0; attempt <= ctx.maxRetries; attempt++) {
            if (isCancelled.getAsBoolean()) {
                throw new RunCancelledException();
            }
            attemptsUsed = attempt + 1;
            rowValues.clear();
            edgeMask = 0L;
            if (overflowEdgeCols != null && !overflowEdgeCols.isEmpty()) {
                overflowEdgeCols.clear();
            }
            chosenSelfParentIdx = -1;
            finalPendingIntervals = IntervalSchedulePlanner.PendingSlots.EMPTY;
            finalPendingDrift = TimeSeriesDriftTracker.PendingUpdates.EMPTY;
            RandomGenerator attemptRng = (attempt == 0)
                    ? rowRng
                    : new SplittableRandom(TableGenerationPlanner.deriveSeed(rowSeed, attempt * 31L + 7));

            // 1. Pre-populate constructive lifecycle & sibling-split values
            if (!assignment.prePopulatedValues().isEmpty()) {
                rowValues.putAll(assignment.prePopulatedValues());
            }

            // 2. XOR exclusive-group winner & unconditional "Blank Together" null groups
            ExclusiveGroupEnforcer.Selection xorSelection = ctx.hasExclusiveGroups
                    ? ExclusiveGroupEnforcer.selectForRow(ctx.table, ctx.tc.getExclusiveGroups(), attemptRng)
                    : ExclusiveGroupEnforcer.Selection.EMPTY;
            if (ctx.nullGroupEnforcer.hasUnconditional()) {
                xorSelection = ctx.nullGroupEnforcer.mergeUnconditional(xorSelection, attemptRng);
            }

            // 3. Correlated groups, custom lookup CSVs, and SCD2 pre-fields
            if (ctx.hasCorrelatedGroups) {
                List<TableConfig.CorrelatedGroupConfig> groups = ctx.tc.getCorrelatedGroups();
                for (int i = 0; i < groups.size(); i++) {
                    CorrelatedGroupGenerator.populateGroup(
                            groups.get(i), ctx.table, (int) r, attempt, attemptRng, ctx.faker(), rowValues);
                }
            }
            for (int i = 0; i < ctx.lookupGroups.size(); i++) {
                ctx.lookupGroups.get(i).populateRow(attemptRng, rowValues);
            }
            if (scd2Slot != null) {
                ctx.scd2Manager.applyPreFields(scd2Slot, rowValues);
            }

            // 4. Populate active, polymorphic, self-ref, and deferred FKs
            ParentContext.Builder parentCtxBuilder = ctx.needsParentContext ? ParentContext.builder() : null;
            if (parentCtxBuilder != null) {
                if (assignment.drivingParentRow() != null) {
                    parentCtxBuilder.drivingParent(assignment.drivingParentRow());
                }
                if (!assignment.stepMetadata().isEmpty()) {
                    parentCtxBuilder.stepMetadata(assignment.stepMetadata());
                }
            }

            long attemptRowIdx = globalRowIdx + (long) attempt * ctx.retryStrideRows;
            edgeMask = populateForeignKeys(
                    ctx, attemptRowIdx, activeScenario, assignment, scd2Slot,
                    xorSelection, attemptRng, rowValues, parentCtxBuilder, parentPools,
                    edgeMask, overflowEdgeCols);
            if (ctx.hasSelfRefFks) {
                List<ForeignKeyDef> selfFks = ctx.tp.selfReferencingForeignKeys();
                for (int i = 0; i < selfFks.size(); i++) {
                    chosenSelfParentIdx = ForeignKeyRowPopulator.populateSelfRefFk(
                            ctx.table, selfFks.get(i), ctx.ownPool, ctx.hierarchyTracker, (int) r, attemptRng, rowValues);
                }
            }
            if (ctx.hasDeferredFks) {
                for (int i = 0; i < ctx.deferredFkColIndices.length; i++) {
                    int[] cols = ctx.deferredFkColIndices[i];
                    for (int j = 0; j < cols.length; j++) {
                        if (cols[j] >= 0) rowValues.putByIndex(cols[j], null);
                    }
                }
            }
            if (!xorSelection.suppressedColumnsUpper().isEmpty()) {
                for (String supUpper : xorSelection.suppressedColumnsUpper()) {
                    int idx = ctx.layout.indexOf(supUpper);
                    if (idx >= 0) rowValues.putByIndex(idx, null);
                }
            }

            ParentContext parentCtx = parentCtxBuilder != null ? parentCtxBuilder.build() : ParentContext.EMPTY;
            finalParentCtx = parentCtx;

            // 4b. Non-Overlapping Date Intervals
            if (!ctx.intervalPlanner.isEmpty()) {
                edgeMask = populatePartitionCols(
                        ctx, ctx.intervalPartitionColsUpper, attemptRowIdx, activeScenario, assignment,
                        xorSelection, parentCtx, attemptRng, rowValues, edgeMask, overflowEdgeCols);
                finalPendingIntervals = ctx.intervalPlanner.previewForRow(
                        rowValues, parentCtx, ctx.runReferenceTime, attemptRng);
            }

            // 4c. Unified same-table & cross-table Conditional Copula
            if (ctx.copulaRuntime.hasCopulas()) {
                ctx.copulaRuntime.populateRow(
                        rowValues, parentCtx, assignment, activeScenario,
                        xorSelection, ctx.fkBoundCols, ctx.tableSeed, attemptRng);
            }

            // 4d. Sequential AR(1) / Random-Walk time-series drift
            if (!ctx.driftTracker.isEmpty()) {
                edgeMask = populatePartitionCols(
                        ctx, ctx.driftPartitionColsUpper, attemptRowIdx, activeScenario, assignment,
                        xorSelection, parentCtx, attemptRng, rowValues, edgeMask, overflowEdgeCols);
                finalPendingDrift = ctx.driftTracker.previewForRow(rowValues, parentCtx, attemptRng);
            }

            // 5. Generate remaining columns in dependency order
            edgeMask = populateRemainingColumns(
                    ctx, attemptRowIdx, activeScenario, assignment,
                    xorSelection, parentCtx, attemptRng, rowValues, edgeMask, overflowEdgeCols);

            // 5b. Conditional "Blank Together" null groups
            if (ctx.nullGroupEnforcer.hasConditional()) {
                applyConditionalNullGroups(
                        ctx, attemptRowIdx, activeScenario, assignment, parentCtx, attemptRng, rowValues);
            }

            // 6. Verify PK/UNIQUE/logicalUniqueKeys AND generation-time rowInvariants
            boolean uniqueOk = ctx.uniqueGuard.allSatisfied(rowValues);
            String failedInvariant = ctx.hasRowInvariants
                    ? ctx.findFirstFailedRowInvariant(rowValues, parentCtx)
                    : null;

            if (uniqueOk && failedInvariant == null) {
                ctx.uniqueGuard.record(rowValues);
                break;
            } else if (attempt == ctx.maxRetries) {
                if (!uniqueOk) {
                    ctx.uniqueGuard.applyFallback(ctx.table, rowValues, globalRowIdx);
                }
                ctx.uniqueGuard.record(rowValues);
                if (ctx.hasRowInvariants) {
                    String postFallbackFailure = ctx.findFirstFailedRowInvariant(rowValues, parentCtx);
                    if (postFallbackFailure != null) {
                        invariantEvaluator.recordRowInvariantExhausted(ctx.table.id(), postFallbackFailure);
                    }
                }
            }
        }

        if (!ctx.intervalPlanner.isEmpty()) {
            ctx.intervalPlanner.commit(finalPendingIntervals);
        }
        if (!ctx.driftTracker.isEmpty()) {
            ctx.driftTracker.commit(finalPendingDrift);
        }
        if (scd2Slot != null) {
            ctx.scd2Manager.recordFirstVersionState(ctx.tp, scd2Slot, rowValues);
        }

        FrozenIndexedRow frozen = rowValues.freeze();
        GeneratedRow genRow = new GeneratedRow(
                ctx.table.id(), globalRowIdx, frozen,
                activeScenario != null ? activeScenario.getName() : null);
        sink.onRow(genRow);
        if (!ctx.shardSlice.suppressSink()) {
            acc.recordFrozenRow(genRow, frozen, edgeMask, overflowEdgeCols);
        }

        if (ctx.ownPool != null) {
            if (ctx.hasSelfRefFks) {
                ctx.hierarchyTracker.recordNode(ctx.ownPool.size(), chosenSelfParentIdx);
            }
            ctx.ownPool.addProjected(rowValues, ctx.ownPoolLayoutIndices);
        }
        if (ctx.hasDeferredFks) {
            ctx.ownDeferred.add(new DeferredRowRef(
                    (int) r, TableGenerationPlanner.projectColumns(rowValues, Set.copyOf(ctx.table.primaryKeyColumns()))));
        }
        rollupTracker.recordRow(ctx.table, rowValues);
        invariantEvaluator.recordRow(ctx.table, rowValues, finalParentCtx);
        ctx.copulaRuntime.recordRowForFidelity(rowValues, finalParentCtx, fidelityMonitor);
        ctx.nullGroupEnforcer.recordCommitted(rowValues, finalParentCtx);
        ctx.catDepSampler.recordCommitted(rowValues, finalParentCtx);
        ctx.xorSummary.recordCommitted(rowValues);
        fidelityMonitor.recordRowAttempts(ctx.tableQualifiedName, attemptsUsed);
    }

    private long populateForeignKeys(
            TableExecutionContext ctx,
            long attemptRowIdx,
            TableConfig.ScenarioConfig activeScenario,
            RowAssignmentPlanner.RowAssignment assignment,
            Scd2PlanManager.Slot scd2Slot,
            ExclusiveGroupEnforcer.Selection xorSelection,
            RandomGenerator attemptRng,
            IndexedRow rowValues,
            ParentContext.Builder parentCtxBuilder,
            Map<TableId, List<Map<String, Object>>> parentPools,
            long edgeMask,
            Set<String> overflowEdgeCols
    ) {
        if (scd2Slot == null || !ctx.scd2Manager.applySharedEntityFksIfSubsequent(scd2Slot, rowValues)) {
            TableExecutionContext.CompiledFkPlan[] plans = ctx.activeFkPlans;
            for (int i = 0; i < plans.length; i++) {
                TableExecutionContext.CompiledFkPlan plan = plans[i];
                if (plan.scoped) continue;
                if (ForeignKeyRowPopulator.isFkSuppressedByXor(plan, xorSelection)) {
                    ForeignKeyRowPopulator.clearFkColumns(plan, rowValues);
                    continue;
                }
                Map<String, Object> chosenParent = ForeignKeyRowPopulator.populateCompiledFk(
                        ctx.table, plan, assignment, attemptRng, rowValues, parentCtxBuilder != null);
                if (parentCtxBuilder != null && chosenParent != null) {
                    parentCtxBuilder.registerFkParent(plan.fk, chosenParent);
                }
            }

            if (ctx.hasScopedFks) {
                ParentContext interimCtx = parentCtxBuilder != null ? parentCtxBuilder.build() : ParentContext.EMPTY;
                List<ScopedForeignKeyConfig> sfks = ctx.tc.getScopedForeignKeys();
                for (int i = 0; i < sfks.size(); i++) {
                    String localCol = sfks.get(i).getLocalColumn();
                    if (localCol == null || localCol.isBlank()) continue;
                    String canon = TableGenerationPlanner.canonicalName(ctx.table, localCol);
                    int idx = ctx.layout.indexOf(canon);
                    if (idx >= 0 && !rowValues.isSet(idx) && !ctx.fkBoundCols.contains(canon.toUpperCase(Locale.ROOT))) {
                        ColumnDef localColDef = ctx.table.findColumn(canon).orElse(null);
                        if (localColDef != null) {
                            ColumnRuleConfig rule = TableExecutionContext.resolveEffectiveRule(
                                    localColDef, ctx.baseRules.get(localColDef.name()), assignment, activeScenario);
                            ColumnValueGenerator.GeneratedValue gv = valueGenerator.generate(
                                    ctx.table, localColDef, rule, attemptRowIdx, attemptRng, ctx.faker(),
                                    rowValues, ctx.config.getEdgeCaseRate(), ctx.runReferenceTime,
                                    interimCtx, xorSelection.isRequiredNonNull(localColDef.name()));
                            rowValues.putByIndex(idx, gv.value());
                            if (gv.edgeCase()) edgeMask = markEdge(idx, localColDef.name(), edgeMask, overflowEdgeCols);
                        }
                    }
                }
                for (int i = 0; i < plans.length; i++) {
                    TableExecutionContext.CompiledFkPlan plan = plans[i];
                    if (!plan.scoped) continue;
                    if (ForeignKeyRowPopulator.isFkSuppressedByXor(plan, xorSelection)) {
                        ForeignKeyRowPopulator.clearFkColumns(plan, rowValues);
                        continue;
                    }
                    Map<String, Object> chosenParent = ctx.scopedFkIndex.resolveScopedParent(
                            ctx.table, plan.fk, ctx.tc, rowValues, attemptRng);
                    if (chosenParent == null) {
                        ForeignKeyRowPopulator.clearFkColumns(plan, rowValues);
                    } else {
                        for (int c = 0; c < plan.srcColIndices.length; c++) {
                            Object val = CaseInsensitiveRowView.getCI(chosenParent, plan.targetColNames[c]);
                            if (plan.srcColIndices[c] >= 0) rowValues.putByIndex(plan.srcColIndices[c], val);
                            else rowValues.put(plan.srcColNames[c], val);
                        }
                        if (parentCtxBuilder != null) {
                            parentCtxBuilder.registerFkParent(plan.fk, chosenParent);
                        }
                    }
                }
            }
        }

        if (ctx.hasPolymorphicFks) {
            List<TableConfig.PolymorphicForeignKeyConfig> pfks = ctx.tc.getPolymorphicForeignKeys();
            for (int i = 0; i < pfks.size(); i++) {
                TableConfig.PolymorphicForeignKeyConfig pfk = pfks.get(i);
                if (xorSelection.isSuppressed(pfk.getTargetColumn())) {
                    rowValues.put(TableGenerationPlanner.canonicalName(ctx.table, pfk.getDiscriminatorColumn()), null);
                    rowValues.put(TableGenerationPlanner.canonicalName(ctx.table, pfk.getTargetColumn()), null);
                    continue;
                }
                ForeignKeyRowPopulator.populatePolymorphicFk(ctx.table, pfk, parentPools, attemptRng, rowValues);
            }
        }
        return edgeMask;
    }

    private long populatePartitionCols(
            TableExecutionContext ctx,
            Set<String> partitionColsUpper,
            long attemptRowIdx,
            TableConfig.ScenarioConfig activeScenario,
            RowAssignmentPlanner.RowAssignment assignment,
            ExclusiveGroupEnforcer.Selection xorSelection,
            ParentContext parentCtx,
            RandomGenerator attemptRng,
            IndexedRow rowValues,
            long edgeMask,
            Set<String> overflowEdgeCols
    ) {
        CompiledColumnPlan[] cols = ctx.compiledCols;
        for (int ci = 0; ci < cols.length; ci++) {
            if (ctx.orderedIsFkBound[ci]) continue;
            CompiledColumnPlan plan = cols[ci];
            if (!rowValues.isSet(plan.layoutIndex)
                    && partitionColsUpper.contains(plan.column.name().toUpperCase(Locale.ROOT))) {
                edgeMask = populateSingleColumn(
                        ctx, plan, attemptRowIdx, activeScenario, assignment,
                        xorSelection, parentCtx, attemptRng, rowValues, edgeMask, overflowEdgeCols);
            }
        }
        return edgeMask;
    }

    private long populateRemainingColumns(
            TableExecutionContext ctx,
            long attemptRowIdx,
            TableConfig.ScenarioConfig activeScenario,
            RowAssignmentPlanner.RowAssignment assignment,
            ExclusiveGroupEnforcer.Selection xorSelection,
            ParentContext parentCtx,
            RandomGenerator attemptRng,
            IndexedRow rowValues,
            long edgeMask,
            Set<String> overflowEdgeCols
    ) {
        CompiledColumnPlan[] cols = ctx.compiledCols;
        boolean hasCpt = !ctx.catDepSampler.isEmpty();
        boolean hasOverrides = !assignment.ruleOverrides().isEmpty()
                || (activeScenario != null && activeScenario.getColumnOverrides() != null
                && !activeScenario.getColumnOverrides().isEmpty());
        for (int ci = 0; ci < cols.length; ci++) {
            if (ctx.orderedIsFkBound[ci]) continue;
            CompiledColumnPlan plan = cols[ci];
            if (rowValues.isSet(plan.layoutIndex)) continue;
            if (hasCpt && ctx.catDepSampler.tryPopulateColumn(
                    plan.column, rowValues, parentCtx, ctx.runReferenceTime, attemptRng)) {
                continue;
            }
            boolean forceNonNull = xorSelection.isRequiredNonNull(plan.column.name());
            if (!hasOverrides) {
                boolean isEdge = plan.populateDirect(
                        ctx.table, rowValues, attemptRowIdx, attemptRng, ctx.fakerSupplier,
                        ctx.config.getEdgeCaseRate(), ctx.runReferenceTime, parentCtx,
                        forceNonNull, valueGenerator);
                if (isEdge) edgeMask = markEdge(plan.layoutIndex, plan.column.name(), edgeMask, overflowEdgeCols);
            } else {
                edgeMask = populateSingleColumn(
                        ctx, plan, attemptRowIdx, activeScenario, assignment,
                        xorSelection, parentCtx, attemptRng, rowValues, edgeMask, overflowEdgeCols);
            }
        }
        return edgeMask;
    }

    private long populateSingleColumn(
            TableExecutionContext ctx,
            CompiledColumnPlan plan,
            long attemptRowIdx,
            TableConfig.ScenarioConfig activeScenario,
            RowAssignmentPlanner.RowAssignment assignment,
            ExclusiveGroupEnforcer.Selection xorSelection,
            ParentContext parentCtx,
            RandomGenerator attemptRng,
            IndexedRow rowValues,
            long edgeMask,
            Set<String> overflowEdgeCols
    ) {
        boolean forceNonNull = xorSelection.isRequiredNonNull(plan.column.name());
        ColumnRuleConfig rule = TableExecutionContext.resolveEffectiveRule(
                plan.column, plan.baseRule, assignment, activeScenario);
        if (rule == plan.baseRule) {
            boolean isEdge = plan.populateDirect(
                    ctx.table, rowValues, attemptRowIdx, attemptRng, ctx.fakerSupplier,
                    ctx.config.getEdgeCaseRate(), ctx.runReferenceTime, parentCtx,
                    forceNonNull, valueGenerator);
            return isEdge ? markEdge(plan.layoutIndex, plan.column.name(), edgeMask, overflowEdgeCols) : edgeMask;
        }
        ColumnValueGenerator.GeneratedValue gv = valueGenerator.generate(
                ctx.table, plan.column, rule, attemptRowIdx, attemptRng, ctx.faker(),
                rowValues, ctx.config.getEdgeCaseRate(), ctx.runReferenceTime, parentCtx, forceNonNull);
        rowValues.putByIndex(plan.layoutIndex, gv.value());
        return gv.edgeCase() ? markEdge(plan.layoutIndex, plan.column.name(), edgeMask, overflowEdgeCols) : edgeMask;
    }

    private void applyConditionalNullGroups(
            TableExecutionContext ctx,
            long attemptRowIdx,
            TableConfig.ScenarioConfig activeScenario,
            RowAssignmentPlanner.RowAssignment assignment,
            ParentContext parentCtx,
            RandomGenerator attemptRng,
            IndexedRow rowValues
    ) {
        ctx.nullGroupEnforcer.applyConditional(rowValues, parentCtx, attemptRng, col -> {
            if (!ctx.catDepSampler.isEmpty()
                    && ctx.catDepSampler.tryPopulateColumn(col, rowValues, parentCtx, ctx.runReferenceTime, attemptRng)) {
                Object picked = rowValues.get(col.name());
                if (picked != null) return picked;
            }
            ColumnRuleConfig rule = TableExecutionContext.resolveEffectiveRule(
                    col, ctx.baseRules.get(col.name()), assignment, activeScenario);
            return valueGenerator.generate(
                    ctx.table, col, rule, attemptRowIdx, attemptRng, ctx.faker(), rowValues,
                    ctx.config.getEdgeCaseRate(), ctx.runReferenceTime, parentCtx, true).value();
        });
    }

    private static long markEdge(int colIdx, String colName, long edgeMask, Set<String> overflowEdgeCols) {
        if (colIdx >= 0 && colIdx < 64) {
            return edgeMask | (1L << colIdx);
        }
        if (overflowEdgeCols != null) {
            overflowEdgeCols.add(colName);
        }
        return edgeMask;
    }

    private static int resolveMaxRetries(TableConfig tc) {
        int max = MAX_UNIQUE_RETRIES;
        List<RowInvariantConfig> invariants = tc.getRowInvariants();
        for (int i = 0; i < invariants.size(); i++) {
            RowInvariantConfig ri = invariants.get(i);
            if (ri.getMaxRetries() != null && ri.getMaxRetries() > max) {
                max = ri.getMaxRetries();
            }
        }
        return max;
    }
}
