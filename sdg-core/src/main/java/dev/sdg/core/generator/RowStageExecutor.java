package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.ScopedForeignKeyConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.StatisticalFidelityMonitor;

import java.util.*;
import java.util.function.BooleanSupplier;

/**
 * Compiled per-row stage pipeline for stateful / retry-enabled tables ({@code featureMask != 0L}),
 * keeping {@link RowGenerationPipeline#generateStatelessRow} strictly under {@code 200B} bytecode
 * for HotSpot C2 scalar replacement and inlining.
 */
final class RowStageExecutor {

    @FunctionalInterface
    interface RowStage {
        void execute(
                TableExecutionContext ctx,
                RowAttemptState state,
                long globalRowIdx,
                long attemptRowIdx,
                long effectiveLineageUid,
                TableConfig.ScenarioConfig activeScenario,
                RowAssignmentPlanner.RowAssignment assignment,
                Scd2PlanManager.Slot scd2Slot,
                IndexedRow rowValues
        );
    }

    static final class RowAttemptState {
        final int[] pickedParentOrdinals;
        final Set<String> overflowEdgeCols;
        ExclusiveGroupEnforcer.Selection xorSelection = ExclusiveGroupEnforcer.Selection.EMPTY;
        ParentContext parentCtx = ParentContext.EMPTY;
        IntervalSchedulePlanner.PendingSlots pendingIntervals = IntervalSchedulePlanner.PendingSlots.EMPTY;
        TimeSeriesDriftTracker.PendingUpdates pendingDrift = TimeSeriesDriftTracker.PendingUpdates.EMPTY;
        LedgerAccumulatorEngine.PendingUpdates pendingLedger = LedgerAccumulatorEngine.PendingUpdates.EMPTY;
        DagEdgeEnforcer.PendingUpdates pendingDag = DagEdgeEnforcer.PendingUpdates.EMPTY;
        int chosenSelfParentIdx = -1;
        long edgeMask;
        int attemptsUsed;

        RowAttemptState(TableExecutionContext ctx) {
            this.pickedParentOrdinals = new int[ctx.activeFkPlans.length];
            this.overflowEdgeCols = ctx.layout.size() > 64 ? new HashSet<>(4) : null;
        }

        void resetForAttempt() {
            Arrays.fill(pickedParentOrdinals, -1);
            if (overflowEdgeCols != null && !overflowEdgeCols.isEmpty()) {
                overflowEdgeCols.clear();
            }
            xorSelection = ExclusiveGroupEnforcer.Selection.EMPTY;
            parentCtx = ParentContext.EMPTY;
            pendingIntervals = IntervalSchedulePlanner.PendingSlots.EMPTY;
            pendingDrift = TimeSeriesDriftTracker.PendingUpdates.EMPTY;
            pendingLedger = LedgerAccumulatorEngine.PendingUpdates.EMPTY;
            pendingDag = DagEdgeEnforcer.PendingUpdates.EMPTY;
            chosenSelfParentIdx = -1;
            edgeMask = 0L;
        }
    }

    private RowStageExecutor() {}

    static RowStage[] compileStages(TableExecutionContext ctx) {
        List<RowStage> list = new ArrayList<>(9);
        if ((ctx.featureMask & TableExecutionContext.FM_PRE_POPULATED) != 0L) {
            list.add(RowStageExecutor::stagePrePopulated);
        }
        if (ctx.hasExclusiveGroups || ctx.nullGroupEnforcer.hasUnconditional()) {
            list.add(RowStageExecutor::stageXorAndUnconditionalNull);
        }
        if (ctx.hasCorrelatedGroups || !ctx.lookupGroups.isEmpty() || ctx.scd2Manager != null) {
            list.add(RowStageExecutor::stageGroupsAndScd2);
        }
        if (ctx.hasActiveFks || ctx.hasScopedFks || ctx.hasSelfRefFks || ctx.hasDeferredFks
                || ctx.hasPolymorphicFks || ctx.needsParentContext
                || ctx.hasExclusiveGroups || ctx.nullGroupEnforcer.hasUnconditional()) {
            list.add(RowStageExecutor::stageForeignKeys);
        }
        if (!ctx.dagEnforcer.isEmpty()) {
            list.add(RowStageExecutor::stageDagEdges);
        }
        if (!ctx.intervalPlanner.isEmpty()) {
            list.add(RowStageExecutor::stageIntervals);
        }
        if (ctx.copulaRuntime.hasCopulas()) {
            list.add(RowStageExecutor::stageCopulas);
        }
        if (!ctx.driftTracker.isEmpty()) {
            list.add(RowStageExecutor::stageTimeSeriesDrift);
        }
        list.add(RowStageExecutor::stageRemainingColumns);
        if (!ctx.ledgerEngine.isEmpty()) {
            list.add(RowStageExecutor::stageLedgerAccumulators);
        }
        if (ctx.nullGroupEnforcer.hasConditional()) {
            list.add(RowStageExecutor::stageConditionalNullGroups);
        }
        return list.toArray(RowStage[]::new);
    }

    static void generateStatefulRow(
            TableExecutionContext ctx,
            RowAttemptState state,
            long r,
            long globalRowIdx,
            long effectiveLineageUid,
            TableConfig.ScenarioConfig activeScenario,
            RowAssignmentPlanner.RowAssignment assignment,
            Scd2PlanManager.Slot scd2Slot,
            IndexedRow rowValues,
            RowSink sink,
            QualityReport.Accumulator acc,
            BooleanSupplier isCancelled
    ) {
        RowStage[] stages = ctx.stages;
        for (int attempt = 0; attempt <= ctx.maxRetries; attempt++) {
            if (isCancelled.getAsBoolean()) {
                throw new RunCancelledException();
            }
            state.attemptsUsed = attempt + 1;
            rowValues.clear();
            state.resetForAttempt();

            ctx.rowRng.reseed(ctx.tableSeed, effectiveLineageUid, 0L, attempt);
            if (ctx.usesFaker) {
                ctx.fakerRng.reseed(ctx.tableSeed ^ TableExecutionContext.FAKER_SALT, effectiveLineageUid, 0L, attempt);
            }

            long attemptRowIdx = globalRowIdx + (long) attempt * TableExecutionContext.RETRY_STRIDE;
            for (int s = 0; s < stages.length; s++) {
                stages[s].execute(ctx, state, r, attemptRowIdx, effectiveLineageUid, activeScenario, assignment, scd2Slot, rowValues);
            }

            boolean uniqueOk = ctx.uniqueGuard.allSatisfied(rowValues);
            String failedInvariant = ctx.hasRowInvariants
                    ? ctx.findFirstFailedRowInvariant(rowValues, state.parentCtx)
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
                    String postFallbackFailure = ctx.findFirstFailedRowInvariant(rowValues, state.parentCtx);
                    if (postFallbackFailure != null) {
                        ctx.invariantEvaluator.recordRowInvariantExhausted(ctx.tableId, postFallbackFailure);
                    }
                }
            }
        }

        if (!ctx.intervalPlanner.isEmpty()) {
            ctx.intervalPlanner.commit(state.pendingIntervals);
        }
        if (!ctx.driftTracker.isEmpty()) {
            ctx.driftTracker.commit(state.pendingDrift);
        }
        if (!ctx.dagEnforcer.isEmpty()) {
            ctx.dagEnforcer.commit(state.pendingDag);
        }
        if (!ctx.ledgerEngine.isEmpty()) {
            ctx.ledgerEngine.commit(state.pendingLedger);
        }
        if (scd2Slot != null) {
            ctx.scd2Manager.recordFirstVersionState(ctx.tp, scd2Slot, rowValues);
        }

        FrozenIndexedRow frozen = rowValues.freeze();
        GeneratedRow genRow = new GeneratedRow(
                ctx.tableId, globalRowIdx, frozen,
                activeScenario != null ? activeScenario.getName() : null);
        sink.onRow(genRow);
        if (!ctx.suppressSink) {
            acc.recordFrozenRow(genRow, frozen, state.edgeMask, state.overflowEdgeCols);
        }

        if (ctx.ownPool != null) {
            if (ctx.hasSelfRefFks) {
                ctx.hierarchyTracker.recordNode(ctx.ownPool.size(), state.chosenSelfParentIdx);
            }
            ctx.ownPool.addProjected(rowValues, ctx.ownPoolLayoutIndices, effectiveLineageUid);
        }
        if (ctx.hasDeferredFks) {
            ctx.ownDeferred.add(new RowGenerationPipeline.DeferredRowRef(
                    (int) r, TableGenerationPlanner.projectColumns(rowValues, Set.copyOf(ctx.table.primaryKeyColumns()))));
        }
        ctx.rollupTracker.recordRow(ctx.table, rowValues);
        ctx.invariantEvaluator.recordRow(ctx.table, rowValues, state.parentCtx);
        ctx.copulaRuntime.recordRowForFidelity(rowValues, state.parentCtx, ctx.fidelityMonitor);
        ctx.nullGroupEnforcer.recordCommitted(rowValues, state.parentCtx);
        ctx.catDepSampler.recordCommitted(rowValues, state.parentCtx);
        ctx.xorSummary.recordCommitted(rowValues);
        ctx.fidelityMonitor.recordRowAttempts(ctx.tableQualifiedName, state.attemptsUsed);
    }

    private static void stagePrePopulated(
            TableExecutionContext ctx, RowAttemptState state, long r, long attemptRowIdx, long uid,
            TableConfig.ScenarioConfig activeScenario, RowAssignmentPlanner.RowAssignment assignment,
            Scd2PlanManager.Slot scd2Slot, IndexedRow rowValues
    ) {
        if (!assignment.prePopulatedValues().isEmpty()) {
            rowValues.putAll(assignment.prePopulatedValues());
        }
    }

    private static void stageXorAndUnconditionalNull(
            TableExecutionContext ctx, RowAttemptState state, long r, long attemptRowIdx, long uid,
            TableConfig.ScenarioConfig activeScenario, RowAssignmentPlanner.RowAssignment assignment,
            Scd2PlanManager.Slot scd2Slot, IndexedRow rowValues
    ) {
        ExclusiveGroupEnforcer.Selection xorSelection = ctx.hasExclusiveGroups
                ? ExclusiveGroupEnforcer.selectForRow(ctx.table, ctx.tc.getExclusiveGroups(), ctx.rowRng)
                : ExclusiveGroupEnforcer.Selection.EMPTY;
        if (ctx.nullGroupEnforcer.hasUnconditional()) {
            xorSelection = ctx.nullGroupEnforcer.mergeUnconditional(xorSelection, ctx.rowRng);
        }
        state.xorSelection = xorSelection;
    }

    private static void stageGroupsAndScd2(
            TableExecutionContext ctx, RowAttemptState state, long r, long attemptRowIdx, long uid,
            TableConfig.ScenarioConfig activeScenario, RowAssignmentPlanner.RowAssignment assignment,
            Scd2PlanManager.Slot scd2Slot, IndexedRow rowValues
    ) {
        if (ctx.hasCorrelatedGroups) {
            List<TableConfig.CorrelatedGroupConfig> groups = ctx.tc.getCorrelatedGroups();
            int attempt = state.attemptsUsed - 1;
            for (int i = 0; i < groups.size(); i++) {
                TableConfig.CorrelatedGroupConfig g = groups.get(i);
                TableFeatureHelper.populateLocaleCountryIfExplicit(
                        ctx, g, attemptRowIdx, activeScenario, assignment, rowValues);
                CorrelatedGroupGenerator.populateGroup(
                        g, ctx.table, (int) r, attempt, ctx.rowRng, ctx.faker(), rowValues);
            }
        }
        for (int i = 0; i < ctx.lookupGroups.size(); i++) {
            ctx.lookupGroups.get(i).populateRow(ctx.rowRng, rowValues);
        }
        if (scd2Slot != null) {
            ctx.scd2Manager.applyPreFields(scd2Slot, rowValues);
        }
    }

    private static void stageForeignKeys(
            TableExecutionContext ctx, RowAttemptState state, long r, long attemptRowIdx, long uid,
            TableConfig.ScenarioConfig activeScenario, RowAssignmentPlanner.RowAssignment assignment,
            Scd2PlanManager.Slot scd2Slot, IndexedRow rowValues
    ) {
        ParentContext.Builder parentCtxBuilder = ctx.needsParentContext ? ParentContext.builder() : null;
        if (parentCtxBuilder != null) {
            if (!ctx.multiHopResolver.isEmpty()) {
                parentCtxBuilder.multiHopResolver(ctx.multiHopResolver);
            }
            if (assignment.drivingParentRow() != null) {
                parentCtxBuilder.drivingParent(assignment.drivingParentRow());
            }
            if (!assignment.stepMetadata().isEmpty()) {
                parentCtxBuilder.stepMetadata(assignment.stepMetadata());
            }
        }

        ExclusiveGroupEnforcer.Selection xorSelection = state.xorSelection;
        if (scd2Slot == null || !ctx.scd2Manager.applySharedEntityFksIfSubsequent(scd2Slot, rowValues)) {
            TableExecutionContext.CompiledFkPlan[] plans = ctx.activeFkPlans;
            for (int i = 0; i < plans.length; i++) {
                TableExecutionContext.CompiledFkPlan plan = plans[i];
                if (plan.scoped) continue;
                if (ForeignKeyRowPopulator.isFkSuppressedByXor(plan, xorSelection)) {
                    ForeignKeyRowPopulator.clearFkColumns(plan, rowValues);
                    continue;
                }
                int pickedIdx = ForeignKeyRowPopulator.populateCompiledFkOrdinal(
                        ctx.table, plan, assignment, ctx.rowRng, rowValues);
                state.pickedParentOrdinals[i] = pickedIdx;
                if (parentCtxBuilder != null && pickedIdx >= 0) {
                    Map<String, Object> chosenParent = (assignment != null && assignment.drivingFk() != null
                            && assignment.drivingFk().equals(plan.fk) && assignment.drivingParentRow() != null)
                            ? assignment.drivingParentRow()
                            : (pickedIdx < plan.targetPool.size() ? plan.targetPool.get(pickedIdx) : null);
                    if (chosenParent != null) {
                        parentCtxBuilder.registerFkParent(plan.fk, chosenParent);
                    }
                }
            }

            if (ctx.hasScopedFks) {
                populateScopedFks(ctx, state, attemptRowIdx, activeScenario, assignment, rowValues, parentCtxBuilder);
            }
        }

        if (ctx.hasSelfRefFks) {
            List<ForeignKeyDef> selfFks = ctx.tp.selfReferencingForeignKeys();
            for (int i = 0; i < selfFks.size(); i++) {
                state.chosenSelfParentIdx = ForeignKeyRowPopulator.populateSelfRefFk(
                        ctx.table, selfFks.get(i), ctx.ownPool, ctx.hierarchyTracker, (int) r, ctx.rowRng, rowValues);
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
        if (ctx.hasPolymorphicFks) {
            ParentContext polyCtx = parentCtxBuilder != null ? parentCtxBuilder.build() : ParentContext.EMPTY;
            TableFeatureHelper.populatePolymorphicFks(
                    ctx, state, attemptRowIdx, activeScenario, assignment, polyCtx, rowValues);
        }
        if (!xorSelection.suppressedColumnsUpper().isEmpty()) {
            for (String supUpper : xorSelection.suppressedColumnsUpper()) {
                int idx = ctx.layout.indexOf(supUpper);
                if (idx >= 0) rowValues.putByIndex(idx, null);
            }
        }
        state.parentCtx = parentCtxBuilder != null ? parentCtxBuilder.build() : ParentContext.EMPTY;
    }

    private static void populateScopedFks(
            TableExecutionContext ctx,
            RowAttemptState state,
            long attemptRowIdx,
            TableConfig.ScenarioConfig activeScenario,
            RowAssignmentPlanner.RowAssignment assignment,
            IndexedRow rowValues,
            ParentContext.Builder parentCtxBuilder
    ) {
        ParentContext interimCtx = parentCtxBuilder != null ? parentCtxBuilder.build() : ParentContext.EMPTY;
        List<ScopedForeignKeyConfig> sfks = ctx.tc.getScopedForeignKeys();
        for (int i = 0; i < sfks.size(); i++) {
            String localCol = sfks.get(i).getLocalColumn();
            if (localCol == null || localCol.isBlank() || TableFeatureHelper.isCrossTableRef(localCol)) continue;
            String canon = TableGenerationPlanner.canonicalName(ctx.table, localCol);
            int idx = ctx.layout.indexOf(canon);
            if (idx >= 0 && !rowValues.isSet(idx) && !ctx.fkBoundCols.contains(canon.toUpperCase(Locale.ROOT))) {
                ColumnDef localColDef = ctx.table.findColumn(canon).orElse(null);
                if (localColDef != null) {
                    ColumnRuleConfig rule = TableExecutionContext.resolveEffectiveRule(
                            localColDef, ctx.baseRules.get(localColDef.name()), assignment, activeScenario);
                    ColumnValueGenerator.GeneratedValue gv = ctx.valueGenerator.generate(
                            ctx.table, localColDef, rule, attemptRowIdx, ctx.rowRng, ctx.faker(),
                            rowValues, ctx.edgeCaseRate, ctx.runReferenceTime,
                            interimCtx, state.xorSelection.isRequiredNonNull(localColDef.name()), ctx.holidayCalendar);
                    rowValues.putByIndex(idx, gv.value());
                    if (gv.edgeCase()) {
                        state.edgeMask = markEdge(idx, localColDef.name(), state.edgeMask, state.overflowEdgeCols);
                    }
                }
            }
        }
        TableExecutionContext.CompiledFkPlan[] plans = ctx.activeFkPlans;
        for (int i = 0; i < plans.length; i++) {
            TableExecutionContext.CompiledFkPlan plan = plans[i];
            if (!plan.scoped) continue;
            if (ForeignKeyRowPopulator.isFkSuppressedByXor(plan, state.xorSelection)) {
                ForeignKeyRowPopulator.clearFkColumns(plan, rowValues);
                continue;
            }
            state.pickedParentOrdinals[i] = ForeignKeyRowPopulator.populateScopedFk(
                    ctx, plan, rowValues, interimCtx, parentCtxBuilder);
        }
    }

    private static void stageIntervals(
            TableExecutionContext ctx, RowAttemptState state, long r, long attemptRowIdx, long uid,
            TableConfig.ScenarioConfig activeScenario, RowAssignmentPlanner.RowAssignment assignment,
            Scd2PlanManager.Slot scd2Slot, IndexedRow rowValues
    ) {
        populatePartitionCols(ctx, state, ctx.intervalPartitionColsUpper, attemptRowIdx, activeScenario, assignment, rowValues);
        state.pendingIntervals = ctx.intervalPlanner.previewForRow(
                rowValues, state.parentCtx, ctx.runReferenceTime, ctx.rowRng);
    }

    private static void stageCopulas(
            TableExecutionContext ctx, RowAttemptState state, long r, long attemptRowIdx, long uid,
            TableConfig.ScenarioConfig activeScenario, RowAssignmentPlanner.RowAssignment assignment,
            Scd2PlanManager.Slot scd2Slot, IndexedRow rowValues
    ) {
        ctx.copulaRuntime.populateRow(
                rowValues, state.parentCtx, assignment, activeScenario,
                state.xorSelection, ctx.fkBoundCols, ctx.tableSeed, ctx.rowRng, state.pickedParentOrdinals);
    }

    private static void stageTimeSeriesDrift(
            TableExecutionContext ctx, RowAttemptState state, long r, long attemptRowIdx, long uid,
            TableConfig.ScenarioConfig activeScenario, RowAssignmentPlanner.RowAssignment assignment,
            Scd2PlanManager.Slot scd2Slot, IndexedRow rowValues
    ) {
        populatePartitionCols(ctx, state, ctx.driftPartitionColsUpper, attemptRowIdx, activeScenario, assignment, rowValues);
        state.pendingDrift = ctx.driftTracker.previewForRow(rowValues, state.parentCtx, ctx.rowRng);
    }

    private static void stageRemainingColumns(
            TableExecutionContext ctx, RowAttemptState state, long r, long attemptRowIdx, long uid,
            TableConfig.ScenarioConfig activeScenario, RowAssignmentPlanner.RowAssignment assignment,
            Scd2PlanManager.Slot scd2Slot, IndexedRow rowValues
    ) {
        CompiledColumnPlan[] cols = ctx.nonFkCompiledCols;
        boolean hasCpt = !ctx.catDepSampler.isEmpty();
        boolean hasOverrides = !assignment.ruleOverrides().isEmpty()
                || (activeScenario != null && activeScenario.getColumnOverrides() != null
                && !activeScenario.getColumnOverrides().isEmpty());
        for (int ci = 0; ci < cols.length; ci++) {
            CompiledColumnPlan plan = cols[ci];
            if (rowValues.isSet(plan.layoutIndex)) continue;
            if (hasCpt && ctx.catDepSampler.tryPopulateColumn(
                    plan.column, rowValues, state.parentCtx, ctx.runReferenceTime, ctx.rowRng)) {
                continue;
            }
            boolean forceNonNull = state.xorSelection.isRequiredNonNull(plan.column.name());
            if (!hasOverrides) {
                boolean isEdge = plan.populateDirect(
                        ctx.table, rowValues, attemptRowIdx, ctx.rowRng, ctx.fakerSupplier,
                        ctx.edgeCaseRate, ctx.runReferenceTime, state.parentCtx,
                        forceNonNull, ctx.valueGenerator);
                if (isEdge) {
                    state.edgeMask = markEdge(plan.layoutIndex, plan.column.name(), state.edgeMask, state.overflowEdgeCols);
                }
            } else {
                populateSingleColumn(ctx, state, plan, attemptRowIdx, activeScenario, assignment, rowValues);
            }
        }
    }

    private static void stageConditionalNullGroups(
            TableExecutionContext ctx, RowAttemptState state, long r, long attemptRowIdx, long uid,
            TableConfig.ScenarioConfig activeScenario, RowAssignmentPlanner.RowAssignment assignment,
            Scd2PlanManager.Slot scd2Slot, IndexedRow rowValues
    ) {
        ctx.nullGroupEnforcer.applyConditional(rowValues, state.parentCtx, ctx.rowRng, col -> {
            if (!ctx.catDepSampler.isEmpty()
                    && ctx.catDepSampler.tryPopulateColumn(col, rowValues, state.parentCtx, ctx.runReferenceTime, ctx.rowRng)) {
                Object picked = rowValues.get(col.name());
                if (picked != null) return picked;
            }
            ColumnRuleConfig rule = TableExecutionContext.resolveEffectiveRule(
                    col, ctx.baseRules.get(col.name()), assignment, activeScenario);
            return ctx.valueGenerator.generate(
                    ctx.table, col, rule, attemptRowIdx, ctx.rowRng, ctx.faker(), rowValues,
                    ctx.edgeCaseRate, ctx.runReferenceTime, state.parentCtx, true, ctx.holidayCalendar).value();
        });
    }

    private static void stageDagEdges(
            TableExecutionContext ctx, RowAttemptState state, long r, long attemptRowIdx, long uid,
            TableConfig.ScenarioConfig activeScenario, RowAssignmentPlanner.RowAssignment assignment,
            Scd2PlanManager.Slot scd2Slot, IndexedRow rowValues
    ) {
        state.pendingDag = ctx.dagEnforcer.previewForRow(
                rowValues, state.parentCtx, state.pickedParentOrdinals, ctx.rowRng);
    }

    private static void stageLedgerAccumulators(
            TableExecutionContext ctx, RowAttemptState state, long r, long attemptRowIdx, long uid,
            TableConfig.ScenarioConfig activeScenario, RowAssignmentPlanner.RowAssignment assignment,
            Scd2PlanManager.Slot scd2Slot, IndexedRow rowValues
    ) {
        state.pendingLedger = ctx.ledgerEngine.previewForRow(
                rowValues, state.parentCtx, state.pickedParentOrdinals, ctx.rowRng);
    }

    private static void populatePartitionCols(
            TableExecutionContext ctx,
            RowAttemptState state,
            Set<String> partitionColsUpper,
            long attemptRowIdx,
            TableConfig.ScenarioConfig activeScenario,
            RowAssignmentPlanner.RowAssignment assignment,
            IndexedRow rowValues
    ) {
        CompiledColumnPlan[] cols = ctx.nonFkCompiledCols;
        for (int ci = 0; ci < cols.length; ci++) {
            CompiledColumnPlan plan = cols[ci];
            if (!rowValues.isSet(plan.layoutIndex)
                    && partitionColsUpper.contains(plan.column.name().toUpperCase(Locale.ROOT))) {
                populateSingleColumn(ctx, state, plan, attemptRowIdx, activeScenario, assignment, rowValues);
            }
        }
    }

    private static void populateSingleColumn(
            TableExecutionContext ctx,
            RowAttemptState state,
            CompiledColumnPlan plan,
            long attemptRowIdx,
            TableConfig.ScenarioConfig activeScenario,
            RowAssignmentPlanner.RowAssignment assignment,
            IndexedRow rowValues
    ) {
        boolean forceNonNull = state.xorSelection.isRequiredNonNull(plan.column.name());
        ColumnRuleConfig rule = TableExecutionContext.resolveEffectiveRule(
                plan.column, plan.baseRule, assignment, activeScenario);
        boolean isEdge;
        if (rule == plan.baseRule) {
            isEdge = plan.populateDirect(
                    ctx.table, rowValues, attemptRowIdx, ctx.rowRng, ctx.fakerSupplier,
                    ctx.edgeCaseRate, ctx.runReferenceTime, state.parentCtx,
                    forceNonNull, ctx.valueGenerator);
        } else {
            ColumnValueGenerator.GeneratedValue gv = ctx.valueGenerator.generate(
                    ctx.table, plan.column, rule, attemptRowIdx, ctx.rowRng, ctx.faker(),
                    rowValues, ctx.edgeCaseRate, ctx.runReferenceTime, state.parentCtx, forceNonNull, ctx.holidayCalendar);
            rowValues.putByIndex(plan.layoutIndex, gv.value());
            isEdge = gv.edgeCase();
        }
        if (isEdge) {
            state.edgeMask = markEdge(plan.layoutIndex, plan.column.name(), state.edgeMask, state.overflowEdgeCols);
        }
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
}
