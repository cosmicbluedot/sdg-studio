package dev.sdg.core.generator;

import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.ConditionalGaussianCopula;
import dev.sdg.core.stats.StatisticalFidelityMonitor;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Deterministic multi-core component executor running disjoint weakly-connected schema components
 * concurrently across a bounded platform-thread pool ({@code min(workers, cores)}) while keeping
 * per-component parent pools, rollups, deferred cycles, invariants, and statistical fidelity
 * completely isolated and merging results back in canonical component order {@code 0..C-1}.
 */
final class ComponentParallelExecutor {

    record ParallelRunOutcome(
            long totalRows,
            Map<TableId, QualityReport.Accumulator> reportAccumulators,
            List<QualityReport.AssertionResult> invariantAssertions,
            StatisticalFidelityMonitor fidelityMonitor
    ) {}

    private record IndexedInvariant(int originalIndex, BusinessInvariantConfig config) {}

    private record ComponentResult(
            int componentIndex,
            long rowsGenerated,
            Map<TableId, QualityReport.Accumulator> accumulators,
            List<IndexedInvariant> assignedInvariants,
            List<QualityReport.AssertionResult> invariantResults,
            StatisticalFidelityMonitor fidelityMonitor
    ) {}

    private ComponentParallelExecutor() {}

    static ParallelRunOutcome execute(
            GenerationPlan fullPlan,
            ProjectConfig config,
            RowSink rootSink,
            Path workspaceDir,
            ExistingKeyProvider existingKeyProvider,
            LocalDateTime runReferenceTime,
            RowGenerationPipeline rowPipeline,
            int workerCount,
            BooleanSupplier isCancelled
    ) throws IOException {
        return execute(
                fullPlan, SyntheticDataGenerator.buildTableOrdinals(fullPlan),
                config, rootSink, workspaceDir, existingKeyProvider,
                runReferenceTime, rowPipeline, workerCount, isCancelled);
    }

    static ParallelRunOutcome execute(
            GenerationPlan fullPlan,
            Map<TableId, Integer> tableOrdinals,
            ProjectConfig config,
            RowSink rootSink,
            Path workspaceDir,
            ExistingKeyProvider existingKeyProvider,
            LocalDateTime runReferenceTime,
            RowGenerationPipeline rowPipeline,
            int workerCount,
            BooleanSupplier isCancelled
    ) throws IOException {
        List<List<TablePlan>> components = fullPlan.components();
        int compCount = components.size();

        // Partition deferred cycle updates and business invariants by component
        Map<TableId, Integer> compByTable = HashMap.newHashMap(fullPlan.insertOrder().size());
        Map<String, Integer> compByNameUpper = HashMap.newHashMap(fullPlan.insertOrder().size() * 3);
        for (int c = 0; c < compCount; c++) {
            for (TablePlan tp : components.get(c)) {
                TableId id = tp.table().id();
                compByTable.put(id, c);
                compByNameUpper.putIfAbsent(id.qualifiedName().toUpperCase(Locale.ROOT), c);
                compByNameUpper.putIfAbsent(id.sqlName().toUpperCase(Locale.ROOT), c);
                compByNameUpper.putIfAbsent(id.name().toUpperCase(Locale.ROOT), c);
            }
        }

        List<List<ForeignKeyDef>> deferredByComp = new ArrayList<>(compCount);
        List<List<IndexedInvariant>> invariantsByComp = new ArrayList<>(compCount);
        for (int c = 0; c < compCount; c++) {
            deferredByComp.add(new ArrayList<>());
            invariantsByComp.add(new ArrayList<>());
        }
        for (ForeignKeyDef defFk : fullPlan.deferredCycleUpdates()) {
            Integer c = compByTable.get(defFk.sourceTable());
            if (c != null) deferredByComp.get(c).add(defFk);
        }

        List<IndexedInvariant> unmatchedInvariants = new ArrayList<>();
        List<BusinessInvariantConfig> allInvariants = (config.getSharding() != null && config.getSharding().isActive())
                ? SyntheticDataGenerator.filterInvariantsForPlan(fullPlan, config.getInvariants())
                : config.getInvariants();
        for (int i = 0; i < allInvariants.size(); i++) {
            BusinessInvariantConfig inv = allInvariants.get(i);
            Integer c = lookupCompByName(compByNameUpper, inv.getTable());
            if (c != null) {
                invariantsByComp.get(c).add(new IndexedInvariant(i, inv));
            } else {
                unmatchedInvariants.add(new IndexedInvariant(i, inv));
            }
        }

        // LPT ordering: submit largest components first for balanced multi-core utilization
        Integer[] lptOrder = new Integer[compCount];
        long[] weights = new long[compCount];
        for (int c = 0; c < compCount; c++) {
            lptOrder[c] = c;
            long w = 0L;
            for (TablePlan tp : components.get(c)) {
                w += Math.max(1L, tp.targetRows());
            }
            weights[c] = w;
        }
        Arrays.sort(lptOrder, (a, b) -> Long.compare(weights[b], weights[a]));

        int poolSize = Math.max(1, Math.min(workerCount, compCount));
        AtomicBoolean failed = new AtomicBoolean(false);
        BooleanSupplier combinedCancelled = () -> failed.get() || isCancelled.getAsBoolean();

        ExecutorService pool = Executors.newFixedThreadPool(poolSize, r -> {
            Thread t = new Thread(r, "sdg-comp-worker");
            t.setDaemon(true);
            return t;
        });

        ComponentResult[] orderedResults = new ComponentResult[compCount];
        List<Future<ComponentResult>> futures = new ArrayList<>(compCount);
        try {
            for (int c : lptOrder) {
                final int compIdx = c;
                final List<TablePlan> compTables = components.get(compIdx);
                final List<ForeignKeyDef> compDeferred = deferredByComp.get(compIdx);
                final List<IndexedInvariant> compInvariants = invariantsByComp.get(compIdx);
                futures.add(pool.submit(() -> runSingleComponent(
                        compIdx, compTables, tableOrdinals, compDeferred, compInvariants,
                        config, rootSink, workspaceDir, existingKeyProvider,
                        runReferenceTime, rowPipeline, combinedCancelled)));
            }

            for (Future<ComponentResult> f : futures) {
                try {
                    ComponentResult res = f.get();
                    orderedResults[res.componentIndex()] = res;
                } catch (InterruptedException ie) {
                    failed.set(true);
                    futures.forEach(other -> other.cancel(true));
                    Thread.currentThread().interrupt();
                    throw new RunCancelledException();
                } catch (ExecutionException ee) {
                    failed.set(true);
                    futures.forEach(other -> other.cancel(true));
                    Throwable cause = ee.getCause();
                    if (cause instanceof RunCancelledException rce) throw rce;
                    if (cause instanceof IOException ioe) throw ioe;
                    if (cause instanceof RuntimeException re) throw re;
                    throw new RuntimeException(cause);
                }
            }
        } finally {
            pool.shutdownNow();
        }

        // Deterministic merge in canonical component order 0..C-1
        long totalRows = 0L;
        Map<TableId, QualityReport.Accumulator> mergedAccumulators = new LinkedHashMap<>(fullPlan.insertOrder().size() * 2);
        StatisticalFidelityMonitor mergedFidelity = new StatisticalFidelityMonitor(config.getSeed());
        QualityReport.AssertionResult[] orderedDeclaredAssertions = new QualityReport.AssertionResult[allInvariants.size()];
        List<QualityReport.AssertionResult> extraRowAssertions = new ArrayList<>();

        for (int c = 0; c < compCount; c++) {
            ComponentResult res = orderedResults[c];
            totalRows += res.rowsGenerated();
            mergedAccumulators.putAll(res.accumulators());
            mergedFidelity.mergeFrom(res.fidelityMonitor());
            int declaredCount = res.assignedInvariants().size();
            List<QualityReport.AssertionResult> invRes = res.invariantResults();
            for (int i = 0; i < Math.min(declaredCount, invRes.size()); i++) {
                orderedDeclaredAssertions[res.assignedInvariants().get(i).originalIndex()] = invRes.get(i);
            }
            for (int i = declaredCount; i < invRes.size(); i++) {
                extraRowAssertions.add(invRes.get(i));
            }
        }

        if (!unmatchedInvariants.isEmpty()) {
            List<BusinessInvariantConfig> unmatchedCfgs = new ArrayList<>(unmatchedInvariants.size());
            for (IndexedInvariant ii : unmatchedInvariants) unmatchedCfgs.add(ii.config());
            InvariantEvaluator unmatchedEval = new InvariantEvaluator(
                    new GenerationPlan(List.of(), List.of(), List.of()), config, unmatchedCfgs);
            List<QualityReport.AssertionResult> res = unmatchedEval.evaluate();
            for (int i = 0; i < Math.min(unmatchedInvariants.size(), res.size()); i++) {
                orderedDeclaredAssertions[unmatchedInvariants.get(i).originalIndex()] = res.get(i);
            }
        }

        List<QualityReport.AssertionResult> finalAssertions = new ArrayList<>(allInvariants.size() + extraRowAssertions.size());
        for (QualityReport.AssertionResult ar : orderedDeclaredAssertions) {
            if (ar != null) finalAssertions.add(ar);
        }
        finalAssertions.addAll(extraRowAssertions);

        return new ParallelRunOutcome(totalRows, mergedAccumulators, finalAssertions, mergedFidelity);
    }

    private static ComponentResult runSingleComponent(
            int compIdx,
            List<TablePlan> compTables,
            Map<TableId, Integer> tableOrdinals,
            List<ForeignKeyDef> compDeferred,
            List<IndexedInvariant> compInvariants,
            ProjectConfig config,
            RowSink rootSink,
            Path workspaceDir,
            ExistingKeyProvider existingKeyProvider,
            LocalDateTime runReferenceTime,
            RowGenerationPipeline rowPipeline,
            BooleanSupplier isCancelled
    ) throws Exception {
        GenerationPlan compPlan = new GenerationPlan(
                compTables, GenerationPlan.reverseOf(compTables), compDeferred, List.of(compTables));
        ParentProjectionAnalyzer.ProjectionPlan projectionPlan = ParentProjectionAnalyzer.analyze(compPlan, config);
        Map<TableId, Set<String>> retainedColumnsByTable = projectionPlan.retainedColumnsByTable();
        RollupTracker rollupTracker = new RollupTracker(compPlan, config, retainedColumnsByTable);
        List<BusinessInvariantConfig> scopedInvConfigs = new ArrayList<>(compInvariants.size());
        for (IndexedInvariant ii : compInvariants) scopedInvConfigs.add(ii.config());
        InvariantEvaluator invariantEvaluator = new InvariantEvaluator(compPlan, config, scopedInvConfigs);
        StatisticalFidelityMonitor fidelityMonitor = new StatisticalFidelityMonitor(config.getSeed());

        Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsByTable = new HashMap<>();
        Map<TableId, List<Map<String, Object>>> parentPools = new LinkedHashMap<>();
        Map<TableId, QualityReport.Accumulator> reportAccumulators = new LinkedHashMap<>(compTables.size() * 2);
        Map<TableId, List<RowGenerationPipeline.DeferredRowRef>> deferredRowsByTable = new LinkedHashMap<>();

        Map<Integer, List<ForeignKeyDef>> deferredCyclesByReadyStep =
                SyntheticDataGenerator.indexDeferredCyclesByReadyStep(compPlan);
        Map<TableId, Integer> remainingDeferredCountBySource =
                SyntheticDataGenerator.countDeferredBySource(compPlan);

        RowSink sink = rootSink.forkForComponent(compIdx);
        long totalRows = 0L;
        try {
            for (int i = 0; i < compTables.size(); i++) {
                if (isCancelled.getAsBoolean()) {
                    throw new RunCancelledException();
                }
                TablePlan tp = compTables.get(i);
                TableDef table = tp.table();
                TableConfig tc = config.findTableConfig(table.id()).orElse(new TableConfig());
                QualityReport.Accumulator acc = new QualityReport.Accumulator(table.id(), tp.mode());
                reportAccumulators.put(table.id(), acc);

                sink.onTableStart(table, tp.mode());

                if (tp.mode() == TableMode.SKIP) {
                    sink.onTableEnd(table, 0);
                } else if (tp.mode() == TableMode.EXISTING_DB) {
                    Set<String> needed = retainedColumnsByTable.getOrDefault(table.id(), Set.copyOf(table.primaryKeyColumns()));
                    List<Map<String, Object>> existing = existingKeyProvider.loadExistingKeys(table, needed);
                    ColumnarRowPool existingPool = new ColumnarRowPool(table, needed);
                    for (Map<String, Object> row : existing) existingPool.addProjected(row);
                    parentPools.put(table.id(), existingPool);
                    sink.onTableEnd(table, 0);
                } else if (tp.mode() == TableMode.SEED_FILE) {
                    totalRows += SyntheticDataGenerator.streamSeedFileTable(
                            table, tc, workspaceDir, retainedColumnsByTable, sink, acc, parentPools,
                            rollupTracker, invariantEvaluator, isCancelled);
                } else {
                    int tableOrdinal = tableOrdinals.getOrDefault(table.id(), 0);
                    totalRows += rowPipeline.generateTableRows(
                            tableOrdinal, tp, tc, config, workspaceDir, runReferenceTime,
                            retainedColumnsByTable, parentPools, marginalsByTable, deferredRowsByTable,
                            rollupTracker, invariantEvaluator, fidelityMonitor, sink, acc, isCancelled,
                            dev.sdg.core.planner.ShardPlanner.TableShardSlice.IDENTITY, projectionPlan);
                }

                acc.sealColumns();
                SyntheticDataGenerator.flushDeferredCyclesAtStep(
                        i, deferredCyclesByReadyStep, remainingDeferredCountBySource,
                        config, parentPools, deferredRowsByTable, sink, reportAccumulators);
                rollupTracker.onTableComplete(table.id(), sink, reportAccumulators, invariantEvaluator);
                invariantEvaluator.onStepComplete(i);
                SyntheticDataGenerator.evictFinishedParentPools(parentPools, marginalsByTable, projectionPlan, i);
            }

            for (List<ForeignKeyDef> remaining : deferredCyclesByReadyStep.values()) {
                for (ForeignKeyDef defFk : remaining) {
                    SyntheticDataGenerator.emitSingleDeferredCycleUpdate(
                            defFk, config, parentPools, deferredRowsByTable, sink, reportAccumulators);
                }
            }
            rollupTracker.emitDeferredUpdates(sink, reportAccumulators, invariantEvaluator);
            sink.flush();
        } finally {
            if (sink != rootSink && sink instanceof AutoCloseable ac) {
                ac.close();
            }
        }

        return new ComponentResult(
                compIdx, totalRows, reportAccumulators, compInvariants,
                invariantEvaluator.evaluate(), fidelityMonitor);
    }

    private static Integer lookupCompByName(Map<String, Integer> byNameUpper, String raw) {
        if (raw == null || raw.isBlank()) return null;
        String key = raw.trim().toUpperCase(Locale.ROOT);
        Integer exact = byNameUpper.get(key);
        if (exact != null) return exact;
        int dot = key.lastIndexOf('.');
        if (dot > 0 && dot < key.length() - 1) {
            return byNameUpper.get(key.substring(dot + 1));
        }
        return null;
    }
}
