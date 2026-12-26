package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.planner.ShardPlanner;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.*;
import dev.sdg.core.stats.ConditionalGaussianCopula;
import dev.sdg.core.stats.StatisticalFidelityMonitor;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.BooleanSupplier;

/**
 * Per-table row generation pipeline executed by {@link SyntheticDataGenerator}, dispatching
 * zero-feature tables onto the {@code <200B} {@link #generateStatelessRow} C2 fast path and
 * stateful/retry tables onto {@link RowStageExecutor}.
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
        return generateTableRows(
                0, tp, tc, config, workspaceDir, runReferenceTime,
                retainedColumnsByTable, parentPools, marginalsByTable, deferredRowsByTable,
                rollupTracker, invariantEvaluator, fidelityMonitor, sink, acc, isCancelled, shardSlice, null);
    }

    long generateTableRows(
            int tableOrdinal,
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
        return generateTableRows(
                tableOrdinal, tp, tc, config, workspaceDir, runReferenceTime,
                retainedColumnsByTable, parentPools, marginalsByTable, deferredRowsByTable,
                rollupTracker, invariantEvaluator, fidelityMonitor, sink, acc, isCancelled, shardSlice, null);
    }

    long generateTableRows(
            int tableOrdinal,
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
            ShardPlanner.TableShardSlice shardSlice,
            ParentProjectionAnalyzer.ProjectionPlan projectionPlan
    ) throws IOException {
        TableExecutionContext ctx = new TableExecutionContext(
                tableOrdinal, tp, tc, config, workspaceDir, runReferenceTime,
                retainedColumnsByTable, parentPools, marginalsByTable,
                rollupTracker, invariantEvaluator, fidelityMonitor, valueGenerator, resolveMaxRetries(tc),
                shardSlice, projectionPlan);
        acc.bindLayout(ctx.layout);

        IndexedRow scratchRow = new IndexedRow(ctx.layout);
        RowAssignmentStream stream = ctx.assignmentStream;
        long r = 0L;

        if (ctx.fastStatelessPath) {
            while (stream.hasNext()) {
                if (isCancelled.getAsBoolean()) {
                    throw new RunCancelledException();
                }
                long globalRowIdx = ctx.shardSlice.toGlobalRowIndex(r);
                RowAssignmentPlanner.RowAssignment assignment = stream.next();
                long uid = assignment.lineageUid();
                long lineageUid = (uid != 0L)
                        ? uid
                        : CounterRng.mix64((((long) ctx.tableOrdinal) << 32) ^ globalRowIdx);
                generateStatelessRow(ctx, globalRowIdx, lineageUid, assignment, scratchRow, sink, acc);
                r++;
            }
            for (long k = 0L; k < r; k++) {
                fidelityMonitor.recordRowAttempts(ctx.tableQualifiedName, 1);
            }
        } else {
            RowStageExecutor.RowAttemptState attemptState = new RowStageExecutor.RowAttemptState(ctx);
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
                long uid = assignment.lineageUid();
                long effectiveLineageUid = (uid != 0L)
                        ? uid
                        : CounterRng.mix64((((long) ctx.tableOrdinal) << 32) ^ globalRowIdx);

                RowStageExecutor.generateStatefulRow(
                        ctx, attemptState, r, globalRowIdx, effectiveLineageUid,
                        activeScenario, assignment, scd2Slot, scratchRow, sink, acc, isCancelled);
                r++;
            }
        }

        ctx.xorSummary.emitTo(ctx.tableQualifiedName, fidelityMonitor);
        parentPools.put(ctx.tableId, (!ctx.retained.isEmpty() && ctx.ownPool != null) ? ctx.ownPool : List.of());
        if (!ctx.ownDeferred.isEmpty()) {
            deferredRowsByTable.put(ctx.tableId, ctx.ownDeferred);
        }
        sink.onTableEnd(ctx.table, r);
        return ctx.suppressSink ? 0L : r;
    }

    private static void generateStatelessRow(
            TableExecutionContext ctx,
            long globalRowIdx,
            long lineageUid,
            RowAssignmentPlanner.RowAssignment assignment,
            IndexedRow scratchRow,
            RowSink sink,
            QualityReport.Accumulator acc
    ) {
        scratchRow.clear();
        CounterRng rng = ctx.rowRng;
        rng.reseed(ctx.tableSeed, lineageUid, 0L, 0);
        if (ctx.usesFaker) {
            ctx.reseedFaker(lineageUid);
        }
        if (ctx.hasActiveFks) {
            ForeignKeyRowPopulator.populateAllFast(ctx, assignment, rng, scratchRow);
        }
        long edgeMask = 0L;
        for (CompiledColumnPlan plan : ctx.nonFkCompiledCols) {
            if (plan.populateStateless(ctx, scratchRow, globalRowIdx, rng)) {
                edgeMask |= (1L << plan.layoutIndex);
            }
        }
        FrozenIndexedRow frozen = scratchRow.freeze();
        GeneratedRow genRow = new GeneratedRow(ctx.tableId, globalRowIdx, frozen, null);
        sink.onRow(genRow);
        if (!ctx.suppressSink) {
            acc.recordFrozenRow(genRow, frozen, edgeMask, null);
        }
        if (ctx.tracksFidelity) {
            ctx.recordStatelessFidelity(scratchRow);
        }
        if (ctx.ownPool != null) {
            ctx.retainInPool(scratchRow, lineageUid);
        }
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
