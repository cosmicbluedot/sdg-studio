package dev.sdg.core.generator;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.*;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.ShardPlanner;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.*;
import dev.sdg.core.stats.ConditionalGaussianCopula;
import dev.sdg.core.stats.StatisticalFidelityMonitor;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.random.RandomGenerator;

/**
 * Deterministic, constraint-aware synthetic data generator supporting multi-schema tables,
 * composite PK/UK/FKs, conditional parent-child cardinalities, ordered lifecycle chains,
 * sibling splits, exclusive-arc XOR groups, logical/filtered unique keys, self-referencing
 * depth-bounded hierarchies, multi-level cascading parent rollups, cross-table {@code #parent}/{@code #fk}
 * context with automatic pool eviction, QA scenarios, and streaming {@link QualityReport} invariants.
 */
@PublicApi
public final class SyntheticDataGenerator {

    private static final int MAX_PARALLEL_WAVE_ROWS = 50_000;
    private static final RowSink NO_OP_SINK = row -> {};

    private final DependencyPlanner planner = new DependencyPlanner();
    private final ColumnValueGenerator valueGenerator = new ColumnValueGenerator();
    private final RowGenerationPipeline rowPipeline = new RowGenerationPipeline(valueGenerator);
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();

    public QualityReport generate(SchemaModel schema, ProjectConfig config, RowSink sink) throws IOException {
        return generate(schema, config, sink, null, ExistingKeyProvider.EMPTY);
    }

    public QualityReport generate(
            SchemaModel schema,
            ProjectConfig config,
            RowSink sink,
            Path workspaceDir,
            ExistingKeyProvider existingKeyProvider
    ) throws IOException {
        return generate(schema, config, sink, workspaceDir, existingKeyProvider, () -> false);
    }

    public QualityReport generate(
            SchemaModel schema,
            ProjectConfig config,
            RowSink sink,
            Path workspaceDir,
            ExistingKeyProvider existingKeyProvider,
            BooleanSupplier cancelled
    ) throws IOException {
        BooleanSupplier isCancelled = cancelled != null ? cancelled : () -> false;
        List<String> issues = configLoader.validate(schema, config);
        if (!issues.isEmpty()) {
            throw new IllegalArgumentException("Invalid project configuration:\n - " + String.join("\n - ", issues));
        }

        Instant startedAt = Instant.now();
        long startNanos = System.nanoTime();
        LocalDateTime runReferenceTime = TableGenerationPlanner.resolveReferenceDateTime(config);

        GenerationPlan fullPlan = planner.plan(schema, config);
        Map<TableId, Integer> tableOrdinals = buildTableOrdinals(fullPlan);
        ShardPlanner.ShardPlan shardPlan = ShardPlanner.planForShard(fullPlan, config);
        GenerationPlan plan = shardPlan.scopedPlan();
        boolean hasShardedSlices = !shardPlan.slicesByTable().isEmpty();
        ChaosInjectorRowSink chaosSink = (config.getChaos() != null && config.getChaos().isEnabled())
                ? new ChaosInjectorRowSink(sink, schema, config.getChaos(), config.getSeed()) : null;
        RowSink activeSink = chaosSink != null ? chaosSink : sink;

        int configuredWorkers = config.getWorkers() != null ? config.getWorkers() : 0;
        int resolvedWorkers = configuredWorkers > 0
                ? configuredWorkers
                : Math.min(Runtime.getRuntime().availableProcessors(), 8);

        if (plan.components().size() >= 2 && resolvedWorkers > 1 && activeSink.supportsParallelComponents() && !hasShardedSlices) {
            ComponentParallelExecutor.ParallelRunOutcome outcome = ComponentParallelExecutor.execute(
                    plan, tableOrdinals, config, activeSink, workspaceDir, existingKeyProvider,
                    runReferenceTime, rowPipeline, resolvedWorkers, isCancelled);
            activeSink.flush();
            long durationMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
            double rps = (outcome.totalRows() * 1000.0) / durationMs;
            List<QualityReport.TableQualityStats> tableStats = outcome.reportAccumulators().values().stream()
                    .map(QualityReport.Accumulator::build)
                    .toList();
            StatisticalFidelityMonitor.FidelitySummary fidelitySummary = outcome.fidelityMonitor().summarize();
            List<QualityReport.AssertionResult> assertionResults = new ArrayList<>(
                    QualityAssertionEvaluator.evaluate(config.getAssertions(), tableStats, fidelitySummary));
            assertionResults.addAll(outcome.invariantAssertions());
            boolean allAssertionsPassed = assertionResults.stream().allMatch(QualityReport.AssertionResult::passed);
            return new QualityReport(
                    config.getName(),
                    config.getSeed(),
                    startedAt,
                    durationMs,
                    outcome.totalRows(),
                    rps,
                    true,
                    tableStats,
                    List.copyOf(assertionResults),
                    allAssertionsPassed,
                    fidelitySummary.isEmpty() ? null : fidelitySummary,
                    chaosSink != null ? chaosSink.buildManifest() : null
            );
        }

        ParentProjectionAnalyzer.ProjectionPlan projectionPlan = ParentProjectionAnalyzer.analyze(plan, config);
        Map<TableId, Set<String>> retainedColumnsByTable = projectionPlan.retainedColumnsByTable();
        RollupTracker rollupTracker = new RollupTracker(plan, config, retainedColumnsByTable);
        List<BusinessInvariantConfig> scopedInvariants = (config.getSharding() != null && config.getSharding().isActive())
                ? filterInvariantsForPlan(plan, config.getInvariants())
                : config.getInvariants();
        InvariantEvaluator invariantEvaluator = new InvariantEvaluator(plan, config, scopedInvariants);
        StatisticalFidelityMonitor fidelityMonitor = new StatisticalFidelityMonitor(config.getSeed());
        Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsByTable = new HashMap<>();

        Map<TableId, List<Map<String, Object>>> parentPools = new LinkedHashMap<>();
        Map<TableId, QualityReport.Accumulator> reportAccumulators = new LinkedHashMap<>();
        Map<TableId, List<RowGenerationPipeline.DeferredRowRef>> deferredRowsByTable = new LinkedHashMap<>();
        long totalRows = 0;

        List<TablePlan> insertOrder = plan.insertOrder();
        Map<Integer, List<ForeignKeyDef>> deferredCyclesByReadyStep = indexDeferredCyclesByReadyStep(plan);
        Map<TableId, Integer> remainingDeferredCountBySource = countDeferredBySource(plan);
        List<DagWavePlanner.Wave> waves = DagWavePlanner.partition(insertOrder, config);
        for (DagWavePlanner.Wave wave : waves) {
            if (isCancelled.getAsBoolean()) {
                throw new RunCancelledException();
            }
            if (!hasShardedSlices && canParallelizeWave(wave, config, rollupTracker)) {
                totalRows += executeParallelWave(
                        wave, tableOrdinals, config, workspaceDir, runReferenceTime, projectionPlan,
                        parentPools, marginalsByTable, deferredRowsByTable, rollupTracker,
                        invariantEvaluator, fidelityMonitor, activeSink, reportAccumulators, isCancelled);
            } else {
                for (int i = 0; i < wave.tables().size(); i++) {
                    if (isCancelled.getAsBoolean()) {
                        throw new RunCancelledException();
                    }
                    TablePlan tp = wave.tables().get(i);
                    TableDef table = tp.table();
                    TableConfig tc = config.findTableConfig(table.id()).orElse(new TableConfig());
                    ShardPlanner.TableShardSlice shardSlice = shardPlan.sliceFor(table.id());
                    RowSink tableSink = shardSlice.suppressSink() ? NO_OP_SINK : activeSink;
                    QualityReport.Accumulator acc = new QualityReport.Accumulator(table.id(), tp.mode());
                    reportAccumulators.put(table.id(), acc);

                    tableSink.onTableStart(table, tp.mode());

                    if (tp.mode() == TableMode.SKIP) {
                        tableSink.onTableEnd(table, 0);
                    } else if (tp.mode() == TableMode.EXISTING_DB) {
                        Set<String> needed = retainedColumnsByTable.getOrDefault(table.id(), Set.copyOf(table.primaryKeyColumns()));
                        List<Map<String, Object>> existing = existingKeyProvider.loadExistingKeys(table, needed);
                        ColumnarRowPool existingPool = new ColumnarRowPool(table, needed);
                        for (Map<String, Object> row : existing) existingPool.addProjected(row);
                        parentPools.put(table.id(), existingPool);
                        tableSink.onTableEnd(table, 0);
                    } else if (tp.mode() == TableMode.SEED_FILE) {
                        long seededRows = streamSeedFileTable(
                                table, tc, workspaceDir, retainedColumnsByTable, tableSink, acc, parentPools,
                                rollupTracker, invariantEvaluator, isCancelled);
                        if (!shardSlice.suppressSink()) totalRows += seededRows;
                    } else {
                        int tableOrdinal = tableOrdinals.getOrDefault(table.id(), 0);
                        totalRows += rowPipeline.generateTableRows(
                                tableOrdinal, tp, tc, config, workspaceDir, runReferenceTime,
                                retainedColumnsByTable, parentPools, marginalsByTable, deferredRowsByTable,
                                rollupTracker, invariantEvaluator, fidelityMonitor, tableSink, acc, isCancelled,
                                shardSlice, projectionPlan);
                    }

                    // Finalize per-table column distinct buffers, flush ready rollups & deferred cycles,
                    // and retire completed invariant monitors immediately for O(1)-per-pod peak heap.
                    int completedStepIdx = wave.startStepIndex() + i;
                    acc.sealColumns();
                    flushDeferredCyclesAtStep(
                            completedStepIdx, deferredCyclesByReadyStep, remainingDeferredCountBySource,
                            config, parentPools, deferredRowsByTable, tableSink, reportAccumulators);
                    rollupTracker.onTableComplete(table.id(), tableSink, reportAccumulators, invariantEvaluator);
                    invariantEvaluator.onStepComplete(completedStepIdx);

                    // Free parent pools & copula marginals whose final consumer table has now completed (bounded RAM on 50–3,000+ tables)
                    evictFinishedParentPools(parentPools, marginalsByTable, projectionPlan, completedStepIdx);
                }
            }
            evictFinishedParentPools(parentPools, marginalsByTable, projectionPlan, wave.startStepIndex() + wave.tables().size() - 1);
        }

        // Safety sweep for any deferred cycle or rollup not already flushed incrementally
        for (List<ForeignKeyDef> remaining : deferredCyclesByReadyStep.values()) {
            for (ForeignKeyDef defFk : remaining) {
                emitSingleDeferredCycleUpdate(defFk, config, parentPools, deferredRowsByTable, activeSink, reportAccumulators);
            }
        }
        deferredCyclesByReadyStep.clear();
        deferredRowsByTable.clear();
        rollupTracker.emitDeferredUpdates(activeSink, reportAccumulators, invariantEvaluator);
        activeSink.flush();

        long durationMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        double rps = (totalRows * 1000.0) / durationMs;
        List<QualityReport.TableQualityStats> tableStats = reportAccumulators.values().stream()
                .map(QualityReport.Accumulator::build)
                .toList();

        StatisticalFidelityMonitor.FidelitySummary fidelitySummary = fidelityMonitor.summarize();
        List<QualityReport.AssertionResult> assertionResults = new ArrayList<>(
                QualityAssertionEvaluator.evaluate(config.getAssertions(), tableStats, fidelitySummary));
        assertionResults.addAll(invariantEvaluator.evaluate());
        boolean allAssertionsPassed = assertionResults.stream().allMatch(QualityReport.AssertionResult::passed);

        return new QualityReport(
                config.getName(),
                config.getSeed(),
                startedAt,
                durationMs,
                totalRows,
                rps,
                true,
                tableStats,
                List.copyOf(assertionResults),
                allAssertionsPassed,
                fidelitySummary.isEmpty() ? null : fidelitySummary,
                chaosSink != null ? chaosSink.buildManifest() : null
        );
    }

    /**
     * Generates a small in-memory preview for UI instant feedback without running a full dataset.
     */
    public List<GeneratedRow> previewTable(
            SchemaModel schema,
            ProjectConfig baseConfig,
            TableId targetTable,
            int sampleSize,
            Path workspaceDir
    ) throws IOException {
        ProjectConfig previewCfg = TableGenerationPlanner.copyForPreview(configLoader, baseConfig, targetTable, sampleSize);
        RowSink.InMemory sink = new RowSink.InMemory();
        generate(schema, previewCfg, sink, workspaceDir, ExistingKeyProvider.EMPTY);
        List<GeneratedRow> rows = sink.rowsFor(targetTable);
        return rows.size() <= sampleSize ? rows : rows.subList(0, sampleSize);
    }

    private static boolean canParallelizeWave(
            DagWavePlanner.Wave wave,
            ProjectConfig config,
            RollupTracker rollupTracker
    ) {
        if (wave.tables().size() < 2) return false;
        if (config.getInvariants() != null && !config.getInvariants().isEmpty()) return false;
        long totalRows = 0;
        for (TablePlan tp : wave.tables()) {
            if (tp.mode() != TableMode.GENERATE || !tp.deferredForeignKeys().isEmpty()) return false;
            if (rollupTracker.isInvolved(tp.table().id())) return false;
            TableConfig tc = config.findTableConfig(tp.table().id()).orElse(null);
            if (tc != null) {
                if (!tc.getLinkedColumns().isEmpty()
                        || !tc.getNullGroups().isEmpty()
                        || !tc.getTimeSeriesDrifts().isEmpty()
                        || !tc.getCategoricalDependencies().isEmpty()
                        || !tc.getExclusiveGroups().isEmpty()
                        || !tc.getParentCardinalityRules().isEmpty()
                        || !tc.getRowInvariants().isEmpty()
                        || tc.getLifecycleChain() != null
                        || tc.getStateMachine() != null) {
                    return false;
                }
            }
            totalRows += Math.max(0, tp.targetRows());
            if (totalRows > MAX_PARALLEL_WAVE_ROWS) return false;
        }
        return totalRows > 0;
    }

    private record ParallelTableResult(
            TablePlan plan,
            long emitted,
            QualityReport.Accumulator accumulator,
            List<GeneratedRow> rows,
            List<Map<String, Object>> ownPool,
            Map<String, ConditionalGaussianCopula.MarginalAdapter> marginals,
            StatisticalFidelityMonitor fidelityMonitor
    ) {}

    private long executeParallelWave(
            DagWavePlanner.Wave wave,
            Map<TableId, Integer> tableOrdinals,
            ProjectConfig config,
            Path workspaceDir,
            LocalDateTime runReferenceTime,
            ParentProjectionAnalyzer.ProjectionPlan projectionPlan,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsByTable,
            Map<TableId, List<RowGenerationPipeline.DeferredRowRef>> deferredRowsByTable,
            RollupTracker rollupTracker,
            InvariantEvaluator invariantEvaluator,
            StatisticalFidelityMonitor rootFidelity,
            RowSink sink,
            Map<TableId, QualityReport.Accumulator> reportAccumulators,
            BooleanSupplier isCancelled
    ) throws IOException {
        Map<TableId, Set<String>> retainedColumnsByTable = projectionPlan.retainedColumnsByTable();
        Map<TableId, List<Map<String, Object>>> parentsSnapshot = Map.copyOf(parentPools);
        Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsSnapshot = Map.copyOf(marginalsByTable);
        List<Future<ParallelTableResult>> futures = new ArrayList<>(wave.tables().size());

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (TablePlan tp : wave.tables()) {
                futures.add(pool.submit(() -> {
                    TableDef table = tp.table();
                    TableConfig tc = config.findTableConfig(table.id()).orElse(new TableConfig());
                    QualityReport.Accumulator acc = new QualityReport.Accumulator(table.id(), tp.mode());
                    RowSink.InMemory buffer = new RowSink.InMemory();
                    buffer.onTableStart(table, tp.mode());
                    Map<TableId, List<Map<String, Object>>> localParents = new HashMap<>(parentsSnapshot);
                    Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> localMarginals = new HashMap<>(marginalsSnapshot);
                    Map<TableId, List<RowGenerationPipeline.DeferredRowRef>> localDeferred = new HashMap<>();
                    StatisticalFidelityMonitor localFidelity = new StatisticalFidelityMonitor(config.getSeed());
                    int tableOrdinal = tableOrdinals.getOrDefault(table.id(), 0);
                    long emitted = rowPipeline.generateTableRows(
                            tableOrdinal, tp, tc, config, workspaceDir, runReferenceTime,
                            retainedColumnsByTable, localParents, localMarginals, localDeferred,
                            rollupTracker, invariantEvaluator, localFidelity, buffer, acc, isCancelled,
                            ShardPlanner.TableShardSlice.IDENTITY, projectionPlan);
                    return new ParallelTableResult(
                            tp, emitted, acc, buffer.rowsFor(table.id()),
                            localParents.getOrDefault(table.id(), List.of()),
                            localMarginals.getOrDefault(table.id(), Map.of()),
                            localFidelity);
                }));
            }

            List<ParallelTableResult> results = new ArrayList<>(futures.size());
            for (Future<ParallelTableResult> f : futures) {
                try {
                    results.add(f.get());
                } catch (InterruptedException ie) {
                    futures.forEach(other -> other.cancel(true));
                    Thread.currentThread().interrupt();
                    throw new RunCancelledException();
                } catch (java.util.concurrent.ExecutionException ee) {
                    futures.forEach(other -> other.cancel(true));
                    Throwable cause = ee.getCause();
                    if (cause instanceof RunCancelledException rce) throw rce;
                    if (cause instanceof IOException ioe) throw ioe;
                    if (cause instanceof RuntimeException re) throw re;
                    throw new RuntimeException(cause);
                }
            }

            // Replay strictly in topological insertOrder so every RowSink sees identical deterministic output
            long waveTotal = 0;
            for (ParallelTableResult res : results) {
                TableDef table = res.plan().table();
                res.accumulator().sealColumns();
                reportAccumulators.put(table.id(), res.accumulator());
                parentPools.put(table.id(), res.ownPool());
                marginalsByTable.put(table.id(), res.marginals());
                rootFidelity.mergeFrom(res.fidelityMonitor());
                sink.onTableStart(table, res.plan().mode());
                for (GeneratedRow row : res.rows()) {
                    sink.onRow(row);
                }
                sink.onTableEnd(table, res.emitted());
                waveTotal += res.emitted();
            }
            return waveTotal;
        }
    }

    static void evictFinishedParentPools(
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsByTable,
            ParentProjectionAnalyzer.ProjectionPlan projectionPlan,
            int completedStepIdx
    ) {
        if (parentPools.isEmpty()) return;
        Iterator<TableId> it = parentPools.keySet().iterator();
        while (it.hasNext()) {
            TableId parentId = it.next();
            if (projectionPlan.shouldEvictAfterStep(parentId, completedStepIdx)) {
                it.remove();
                marginalsByTable.remove(parentId);
            }
        }
    }

    static long streamSeedFileTable(
            TableDef table,
            TableConfig tc,
            Path workspaceDir,
            Map<TableId, Set<String>> retainedColumnsByTable,
            RowSink sink,
            QualityReport.Accumulator acc,
            Map<TableId, List<Map<String, Object>>> parentPools,
            RollupTracker rollupTracker,
            InvariantEvaluator invariantEvaluator,
            BooleanSupplier isCancelled
    ) throws IOException {
        if (tc.getSeedFile() == null || tc.getSeedFile().isBlank()) {
            throw new IllegalArgumentException("Table " + table.id() + " has mode SEED_FILE but no seedFile configured");
        }
        Path seedPath = (workspaceDir != null) ? workspaceDir.resolve(tc.getSeedFile()) : Path.of(tc.getSeedFile());
        List<Map<String, Object>> seeded = SeedFileLoader.loadCsv(seedPath, table);
        Set<String> retained = retainedColumnsByTable.getOrDefault(table.id(), Set.of());
        ColumnarRowPool pool = retained.isEmpty() ? null : new ColumnarRowPool(table, retained);
        long idx = 0;
        for (Map<String, Object> rawRow : seeded) {
            if (isCancelled.getAsBoolean()) {
                throw new RunCancelledException();
            }
            GeneratedRow row = new GeneratedRow(table.id(), idx++, rawRow, null);
            sink.onRow(row);
            acc.recordRow(row, Set.of());
            rollupTracker.recordRow(table, rawRow);
            invariantEvaluator.recordRow(table, rawRow, ParentContext.EMPTY);
            if (pool != null) {
                pool.addProjected(rawRow);
            }
        }
        parentPools.put(table.id(), pool != null ? pool : List.of());
        sink.onTableEnd(table, idx);
        return idx;
    }

    static Map<Integer, List<ForeignKeyDef>> indexDeferredCyclesByReadyStep(GenerationPlan plan) {
        if (plan.deferredCycleUpdates().isEmpty()) return new HashMap<>();
        Map<TableId, Integer> stepById = new HashMap<>(plan.insertOrder().size() * 2);
        for (int i = 0; i < plan.insertOrder().size(); i++) {
            stepById.put(plan.insertOrder().get(i).table().id(), i);
        }
        Map<Integer, List<ForeignKeyDef>> byStep = new LinkedHashMap<>();
        for (ForeignKeyDef fk : plan.deferredCycleUpdates()) {
            int sStep = stepById.getOrDefault(fk.sourceTable(), Integer.MAX_VALUE);
            int tStep = stepById.getOrDefault(fk.targetTable(), Integer.MAX_VALUE);
            byStep.computeIfAbsent(Math.max(sStep, tStep), _ -> new ArrayList<>(2)).add(fk);
        }
        return byStep;
    }

    static Map<TableId, Integer> countDeferredBySource(GenerationPlan plan) {
        Map<TableId, Integer> counts = new HashMap<>();
        for (ForeignKeyDef fk : plan.deferredCycleUpdates()) {
            counts.merge(fk.sourceTable(), 1, Integer::sum);
        }
        return counts;
    }

    static void flushDeferredCyclesAtStep(
            int completedStepIdx,
            Map<Integer, List<ForeignKeyDef>> deferredCyclesByReadyStep,
            Map<TableId, Integer> remainingDeferredCountBySource,
            ProjectConfig config,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, List<RowGenerationPipeline.DeferredRowRef>> deferredRowsByTable,
            RowSink sink,
            Map<TableId, QualityReport.Accumulator> reportAccumulators
    ) {
        List<ForeignKeyDef> ready = deferredCyclesByReadyStep.remove(completedStepIdx);
        if (ready == null) return;
        for (ForeignKeyDef defFk : ready) {
            emitSingleDeferredCycleUpdate(defFk, config, parentPools, deferredRowsByTable, sink, reportAccumulators);
            int left = remainingDeferredCountBySource.merge(defFk.sourceTable(), -1, Integer::sum);
            if (left <= 0) {
                deferredRowsByTable.remove(defFk.sourceTable());
            }
        }
    }

    static void emitSingleDeferredCycleUpdate(
            ForeignKeyDef defFk,
            ProjectConfig config,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, List<RowGenerationPipeline.DeferredRowRef>> deferredRowsByTable,
            RowSink sink,
            Map<TableId, QualityReport.Accumulator> reportAccumulators
    ) {
        List<RowGenerationPipeline.DeferredRowRef> childRows = deferredRowsByTable.getOrDefault(defFk.sourceTable(), List.of());
        List<Map<String, Object>> targetPool = parentPools.getOrDefault(defFk.targetTable(), List.of());
        if (targetPool.isEmpty() || childRows.isEmpty()) return;

        RandomGenerator updateRng = new SplittableRandom(
                TableGenerationPlanner.deriveSeed(config.getSeed(), "DEFERRED::" + defFk.name()));
        QualityReport.Accumulator acc = reportAccumulators.get(defFk.sourceTable());
        for (RowGenerationPipeline.DeferredRowRef ref : childRows) {
            Map<String, Object> parentRow = targetPool.get(updateRng.nextInt(targetPool.size()));
            Map<String, Object> fkUpdates = new LinkedHashMap<>();
            for (int i = 0; i < defFk.sourceColumns().size(); i++) {
                fkUpdates.put(defFk.sourceColumns().get(i), CaseInsensitiveRowView.getCI(parentRow, defFk.targetColumns().get(i)));
            }
            sink.onDeferredUpdate(defFk.sourceTable(), ref.pkValues(), fkUpdates);
            if (acc != null) acc.incrementDeferredUpdates();
        }
    }

    static List<BusinessInvariantConfig> filterInvariantsForPlan(
            GenerationPlan plan, List<BusinessInvariantConfig> invariants
    ) {
        if (invariants == null || invariants.isEmpty()) return List.of();
        Set<String> namesUpper = HashSet.newHashSet(plan.insertOrder().size() * 3);
        for (TablePlan tp : plan.insertOrder()) {
            TableId id = tp.table().id();
            namesUpper.add(id.qualifiedName().toUpperCase(Locale.ROOT));
            namesUpper.add(id.sqlName().toUpperCase(Locale.ROOT));
            namesUpper.add(id.name().toUpperCase(Locale.ROOT));
        }
        List<BusinessInvariantConfig> filtered = new ArrayList<>();
        for (BusinessInvariantConfig inv : invariants) {
            if (inv == null || inv.getTable() == null) continue;
            String key = inv.getTable().trim().toUpperCase(Locale.ROOT);
            int dot = key.lastIndexOf('.');
            String bare = (dot > 0 && dot < key.length() - 1) ? key.substring(dot + 1) : key;
            if (namesUpper.contains(key) || namesUpper.contains(bare)) {
                filtered.add(inv);
            }
        }
        return filtered;
    }

    static Map<TableId, Integer> buildTableOrdinals(GenerationPlan fullPlan) {
        List<TablePlan> order = fullPlan.insertOrder();
        Map<TableId, Integer> map = HashMap.newHashMap(order.size() * 2);
        for (int i = 0; i < order.size(); i++) {
            map.put(order.get(i).table().id(), i);
        }
        return map;
    }
}
