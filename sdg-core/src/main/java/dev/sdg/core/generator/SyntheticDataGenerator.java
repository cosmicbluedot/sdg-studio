package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.*;
import dev.sdg.core.stats.ConditionalGaussianCopula;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import net.datafaker.Faker;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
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
public final class SyntheticDataGenerator {

    private static final int MAX_UNIQUE_RETRIES = 25;
    private static final int MAX_PARALLEL_WAVE_ROWS = 50_000;

    private final DependencyPlanner planner = new DependencyPlanner();
    private final ColumnValueGenerator valueGenerator = new ColumnValueGenerator();
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();

    private record DeferredRowRef(int rowIndex, Map<String, Object> pkValues) {}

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
        LocalDateTime runReferenceTime = resolveReferenceDateTime(config);

        GenerationPlan plan = planner.plan(schema, config);
        ParentProjectionAnalyzer.ProjectionPlan projectionPlan = ParentProjectionAnalyzer.analyze(plan, config);
        Map<TableId, Set<String>> retainedColumnsByTable = projectionPlan.retainedColumnsByTable();
        RollupTracker rollupTracker = new RollupTracker(plan, config, retainedColumnsByTable);
        InvariantEvaluator invariantEvaluator = new InvariantEvaluator(plan, config);
        StatisticalFidelityMonitor fidelityMonitor = new StatisticalFidelityMonitor(config.getSeed());
        Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsByTable = new HashMap<>();

        Map<TableId, List<Map<String, Object>>> parentPools = new LinkedHashMap<>();
        Map<TableId, QualityReport.Accumulator> reportAccumulators = new LinkedHashMap<>();
        Map<TableId, List<DeferredRowRef>> deferredRowsByTable = new LinkedHashMap<>();
        long totalRows = 0;

        List<TablePlan> insertOrder = plan.insertOrder();
        List<DagWavePlanner.Wave> waves = DagWavePlanner.partition(insertOrder, config);
        for (DagWavePlanner.Wave wave : waves) {
            if (isCancelled.getAsBoolean()) {
                throw new RunCancelledException();
            }
            if (canParallelizeWave(wave, config, rollupTracker)) {
                totalRows += executeParallelWave(
                        wave, config, workspaceDir, runReferenceTime, retainedColumnsByTable,
                        parentPools, marginalsByTable, deferredRowsByTable, rollupTracker,
                        invariantEvaluator, sink, reportAccumulators, isCancelled);
            } else {
                for (int i = 0; i < wave.tables().size(); i++) {
                    if (isCancelled.getAsBoolean()) {
                        throw new RunCancelledException();
                    }
                    TablePlan tp = wave.tables().get(i);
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
                        totalRows += streamSeedFileTable(
                                table, tc, workspaceDir, retainedColumnsByTable, sink, acc, parentPools,
                                rollupTracker, invariantEvaluator, isCancelled);
                    } else {
                        totalRows += generateTableRows(
                                tp, tc, config, workspaceDir, runReferenceTime,
                                retainedColumnsByTable, parentPools, marginalsByTable, deferredRowsByTable,
                                rollupTracker, invariantEvaluator, fidelityMonitor, sink, acc, isCancelled);
                    }

                    // Free parent pools whose final consumer table has now completed (bounded RAM on 50–1,000+ tables)
                    evictFinishedParentPools(parentPools, projectionPlan, wave.startStepIndex() + i);
                }
            }
            evictFinishedParentPools(parentPools, projectionPlan, wave.startStepIndex() + wave.tables().size() - 1);
        }

        applyDeferredCycleUpdates(plan, config, parentPools, deferredRowsByTable, sink, reportAccumulators);
        rollupTracker.emitDeferredUpdates(sink, reportAccumulators, invariantEvaluator);

        long durationMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        double rps = (totalRows * 1000.0) / durationMs;
        List<QualityReport.TableQualityStats> tableStats = reportAccumulators.values().stream()
                .map(QualityReport.Accumulator::build)
                .toList();

        List<QualityReport.AssertionResult> assertionResults = new ArrayList<>(
                QualityAssertionEvaluator.evaluate(config.getAssertions(), tableStats));
        assertionResults.addAll(invariantEvaluator.evaluate());
        boolean allAssertionsPassed = assertionResults.stream().allMatch(QualityReport.AssertionResult::passed);
        StatisticalFidelityMonitor.FidelitySummary fidelitySummary = fidelityMonitor.summarize();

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
                fidelitySummary.isEmpty() ? null : fidelitySummary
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
        ProjectConfig previewCfg = copyForPreview(baseConfig, targetTable, sampleSize);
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
            Map<String, ConditionalGaussianCopula.MarginalAdapter> marginals
    ) {}

    private long executeParallelWave(
            DagWavePlanner.Wave wave,
            ProjectConfig config,
            Path workspaceDir,
            LocalDateTime runReferenceTime,
            Map<TableId, Set<String>> retainedColumnsByTable,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsByTable,
            Map<TableId, List<DeferredRowRef>> deferredRowsByTable,
            RollupTracker rollupTracker,
            InvariantEvaluator invariantEvaluator,
            RowSink sink,
            Map<TableId, QualityReport.Accumulator> reportAccumulators,
            BooleanSupplier isCancelled
    ) throws IOException {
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
                    Map<TableId, List<DeferredRowRef>> localDeferred = new HashMap<>();
                    StatisticalFidelityMonitor localFidelity = new StatisticalFidelityMonitor(config.getSeed());
                    long emitted = generateTableRows(
                            tp, tc, config, workspaceDir, runReferenceTime,
                            retainedColumnsByTable, localParents, localMarginals, localDeferred,
                            rollupTracker, invariantEvaluator, localFidelity, buffer, acc, isCancelled);
                    return new ParallelTableResult(
                            tp, emitted, acc, buffer.rowsFor(table.id()),
                            localParents.getOrDefault(table.id(), List.of()),
                            localMarginals.getOrDefault(table.id(), Map.of()));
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
                reportAccumulators.put(table.id(), res.accumulator());
                parentPools.put(table.id(), res.ownPool());
                marginalsByTable.put(table.id(), res.marginals());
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

    private static void evictFinishedParentPools(
            Map<TableId, List<Map<String, Object>>> parentPools,
            ParentProjectionAnalyzer.ProjectionPlan projectionPlan,
            int completedStepIdx
    ) {
        if (parentPools.isEmpty()) return;
        parentPools.keySet().removeIf(parentId -> projectionPlan.shouldEvictAfterStep(parentId, completedStepIdx));
    }

    private long streamSeedFileTable(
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

    private long generateTableRows(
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
            BooleanSupplier isCancelled
    ) throws IOException {
        TableDef table = tp.table();
        long tableSeed = deriveSeed(config.getSeed(), table.id().canonicalKey());
        RandomGenerator tableRng = new SplittableRandom(tableSeed);
        Faker tableFaker = new Faker(Locale.forLanguageTag(config.getLocale()), new Random(tableSeed));

        List<RowAssignmentPlanner.RowAssignment> assignments =
                RowAssignmentPlanner.plan(tp, tc, parentPools, runReferenceTime, tableRng, fidelityMonitor);
        int scenarioRowsTotal = tc.getScenarios().stream().mapToInt(TableConfig.ScenarioConfig::getCount).sum();
        int totalTargetRows = Math.max(assignments.size(), scenarioRowsTotal);

        List<TableConfig.ScenarioConfig> scenarioByRow = buildScenarioSchedule(tc.getScenarios(), totalTargetRows);
        UniqueConstraintGuard uniqueGuard = new UniqueConstraintGuard(table, tc.getLogicalUniqueKeys());
        SelfReferenceHierarchyTracker hierarchyTracker = new SelfReferenceHierarchyTracker(tc.getSelfRefHierarchy());
        ScopedForeignKeyIndex scopedFkIndex = ScopedForeignKeyIndex.build(tp, tc, parentPools);
        IntervalSchedulePlanner intervalPlanner = IntervalSchedulePlanner.create(table, tc.getNonOverlappingRanges());
        Set<String> intervalPartitionColsUpper = intervalPlanner.requiredPartitionColumnsUpper();
        TableCopulaRuntime copulaRuntime = TableCopulaRuntime.build(
                tp, tc, config, runReferenceTime, parentPools, marginalsByTable, fidelityMonitor);
        marginalsByTable.put(table.id(), copulaRuntime.explicitMarginals());
        ForeignKeyDef drivingFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, tc);
        NullGroupEnforcer nullGroupEnforcer = NullGroupEnforcer.create(table, tc.getNullGroups(), fidelityMonitor);
        TimeSeriesDriftTracker driftTracker = TimeSeriesDriftTracker.create(table, tc.getTimeSeriesDrifts(), config, drivingFk, fidelityMonitor);
        Set<String> driftPartitionColsUpper = driftTracker.requiredLocalPartitionColumnsUpper();
        CategoricalDependencySampler catDepSampler = CategoricalDependencySampler.create(table, tc.getCategoricalDependencies(), fidelityMonitor);
        ExclusiveGroupEnforcer.SummaryTracker xorSummary = ExclusiveGroupEnforcer.SummaryTracker.create(table, tc.getExclusiveGroups());

        Set<String> retained = retainedColumnsByTable.getOrDefault(table.id(), Set.of());
        boolean keepOwnPool = !retained.isEmpty() || !tp.selfReferencingForeignKeys().isEmpty();
        Set<String> colsToKeep = keepOwnPool ? new LinkedHashSet<>(retained) : Set.of();
        if (keepOwnPool) {
            for (ForeignKeyDef sfk : tp.selfReferencingForeignKeys()) {
                colsToKeep.addAll(sfk.targetColumns());
            }
        }
        ColumnarRowPool ownPool = keepOwnPool ? new ColumnarRowPool(table, colsToKeep) : null;
        List<DeferredRowRef> ownDeferred = tp.deferredForeignKeys().isEmpty() ? List.of() : new ArrayList<>();

        List<ColumnDef> orderedCols = orderColumnsForGeneration(table, config, catDepSampler);
        Set<String> fkBoundCols = collectFkColumns(tp, tc);
        List<LookupGroupSampler> lookupGroups = LookupGroupSampler.loadForTable(tc, table, workspaceDir);
        Scd2PlanManager scd2Manager = Scd2PlanManager.createIfConfigured(
                tc.getScd2(), table, totalTargetRows, runReferenceTime.toLocalDate(), tableRng);

        int maxRetries = resolveMaxRetries(tc);

        for (int r = 0; r < totalTargetRows; r++) {
            if (isCancelled.getAsBoolean()) {
                throw new RunCancelledException();
            }
            long rowSeed = deriveSeed(tableSeed, r);
            RandomGenerator rowRng = new SplittableRandom(rowSeed);
            TableConfig.ScenarioConfig activeScenario = scenarioByRow.get(r);
            RowAssignmentPlanner.RowAssignment assignment = (r < assignments.size())
                    ? assignments.get(r)
                    : RowAssignmentPlanner.RowAssignment.UNASSIGNED;
            Scd2PlanManager.Slot scd2Slot = scd2Manager != null ? scd2Manager.slotForRow(r) : null;

            Map<String, Object> rowValues = new LinkedHashMap<>();
            Set<String> edgeCols = new HashSet<>();
            ParentContext finalParentCtx = ParentContext.EMPTY;
            IntervalSchedulePlanner.PendingSlots finalPendingIntervals = IntervalSchedulePlanner.PendingSlots.EMPTY;
            TimeSeriesDriftTracker.PendingUpdates finalPendingDrift = TimeSeriesDriftTracker.PendingUpdates.EMPTY;
            int chosenSelfParentIdx = -1;
            int attemptsUsed = 0;

            for (int attempt = 0; attempt <= maxRetries; attempt++) {
                if (isCancelled.getAsBoolean()) {
                    throw new RunCancelledException();
                }
                attemptsUsed = attempt + 1;
                rowValues.clear();
                edgeCols.clear();
                chosenSelfParentIdx = -1;
                finalPendingIntervals = IntervalSchedulePlanner.PendingSlots.EMPTY;
                finalPendingDrift = TimeSeriesDriftTracker.PendingUpdates.EMPTY;
                RandomGenerator attemptRng = (attempt == 0)
                        ? rowRng
                        : new SplittableRandom(deriveSeed(rowSeed, attempt * 31L + 7));

                // 1. Pre-populate constructive lifecycle & sibling-split values
                if (!assignment.prePopulatedValues().isEmpty()) {
                    rowValues.putAll(assignment.prePopulatedValues());
                }

                // 2. Determine XOR exclusive-group winner & unconditional "Blank Together" null groups
                ExclusiveGroupEnforcer.Selection xorSelection =
                        ExclusiveGroupEnforcer.selectForRow(table, tc.getExclusiveGroups(), attemptRng);
                if (nullGroupEnforcer.hasUnconditional()) {
                    xorSelection = nullGroupEnforcer.mergeUnconditional(xorSelection, attemptRng);
                }

                // 3. Correlated groups, custom lookup CSVs, and SCD2 pre-fields
                for (TableConfig.CorrelatedGroupConfig group : tc.getCorrelatedGroups()) {
                    CorrelatedGroupGenerator.populateGroup(group, table, r, attempt, attemptRng, tableFaker, rowValues);
                }
                for (LookupGroupSampler lg : lookupGroups) {
                    lg.populateRow(attemptRng, rowValues);
                }
                if (scd2Slot != null) {
                    scd2Manager.applyPreFields(scd2Slot, rowValues);
                }

                // 4. Populate active FKs & build cross-table ParentContext (#parent, #fk, #step)
                ParentContext.Builder parentCtxBuilder = ParentContext.builder();
                if (assignment.drivingParentRow() != null) {
                    parentCtxBuilder.drivingParent(assignment.drivingParentRow());
                }
                if (!assignment.stepMetadata().isEmpty()) {
                    parentCtxBuilder.stepMetadata(assignment.stepMetadata());
                }

                if (scd2Slot == null || !scd2Manager.applySharedEntityFksIfSubsequent(scd2Slot, rowValues)) {
                    // Pass 1: driving & unscoped FKs so local owner columns (e.g. org_id) are populated first
                    for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                        if (scopedFkIndex.isScoped(fk)) continue;
                        if (isFkSuppressedByXor(table, fk, xorSelection)) {
                            for (String col : fk.sourceColumns()) {
                                rowValues.put(canonicalName(table, col), null);
                            }
                            continue;
                        }
                        Map<String, Object> chosenParent = populateForeignKey(
                                table, fk, tc, assignment, parentPools, attemptRng, rowValues);
                        if (chosenParent != null) {
                            parentCtxBuilder.registerFkParent(fk, chosenParent);
                        }
                    }

                    // If any scoped FK matches on a non-FK local column not yet populated, generate it now
                    if (!tc.getScopedForeignKeys().isEmpty()) {
                        ParentContext interimCtx = parentCtxBuilder.build();
                        for (ScopedForeignKeyConfig sfk : tc.getScopedForeignKeys()) {
                            String localCol = sfk.getLocalColumn();
                            if (localCol == null || localCol.isBlank()) continue;
                            String canon = canonicalName(table, localCol);
                            if (!rowValues.containsKey(canon) && !fkBoundCols.contains(canon.toUpperCase(Locale.ROOT))) {
                                ColumnDef localColDef = table.findColumn(canon).orElse(null);
                                if (localColDef != null) {
                                    ColumnRuleConfig rule = resolveEffectiveRule(table, localColDef, config, assignment, activeScenario);
                                    ColumnValueGenerator.GeneratedValue gv = valueGenerator.generate(
                                            table, localColDef, rule, r + (long) attempt * Math.max(1, totalTargetRows),
                                            attemptRng, tableFaker, rowValues, config.getEdgeCaseRate(),
                                            runReferenceTime, interimCtx, xorSelection.isRequiredNonNull(localColDef.name())
                                    );
                                    rowValues.put(localColDef.name(), gv.value());
                                    if (gv.edgeCase()) edgeCols.add(localColDef.name());
                                }
                            }
                        }
                    }

                    // Pass 2: tenant-scoped / diamond-consistent ("same-owner") FKs resolved in O(1)
                    for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                        if (!scopedFkIndex.isScoped(fk)) continue;
                        if (isFkSuppressedByXor(table, fk, xorSelection)) {
                            for (String col : fk.sourceColumns()) {
                                rowValues.put(canonicalName(table, col), null);
                            }
                            continue;
                        }
                        Map<String, Object> chosenParent = scopedFkIndex.resolveScopedParent(
                                table, fk, tc, rowValues, attemptRng);
                        if (chosenParent == null) {
                            for (String col : fk.sourceColumns()) {
                                rowValues.put(canonicalName(table, col), null);
                            }
                        } else {
                            for (int i = 0; i < fk.sourceColumns().size(); i++) {
                                String srcCol = canonicalName(table, fk.sourceColumns().get(i));
                                rowValues.put(srcCol, CaseInsensitiveRowView.getCI(chosenParent, fk.targetColumns().get(i)));
                            }
                            parentCtxBuilder.registerFkParent(fk, chosenParent);
                        }
                    }
                }
                for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                    if (xorSelection.isSuppressed(pfk.getTargetColumn())) {
                        rowValues.put(canonicalName(table, pfk.getDiscriminatorColumn()), null);
                        rowValues.put(canonicalName(table, pfk.getTargetColumn()), null);
                        continue;
                    }
                    populatePolymorphicFk(table, pfk, parentPools, attemptRng, rowValues);
                }
                for (ForeignKeyDef selfFk : tp.selfReferencingForeignKeys()) {
                    chosenSelfParentIdx = populateSelfRefFk(
                            table, selfFk, ownPool, hierarchyTracker, r, attemptRng, rowValues);
                }
                for (ForeignKeyDef defFk : tp.deferredForeignKeys()) {
                    for (String col : defFk.sourceColumns()) {
                        rowValues.put(canonicalName(table, col), null);
                    }
                }

                // Enforce NULL on all non-selected XOR sibling columns
                for (String supUpper : xorSelection.suppressedColumnsUpper()) {
                    for (ColumnDef col : table.columns()) {
                        if (col.name().equalsIgnoreCase(supUpper)) {
                            rowValues.put(col.name(), null);
                        }
                    }
                }

                ParentContext parentCtx = parentCtxBuilder.build();
                finalParentCtx = parentCtx;

                // 4b. Pre-generate any non-FK partition columns needed for Non-Overlapping Date Intervals, then schedule
                if (!intervalPlanner.isEmpty()) {
                    for (ColumnDef col : orderedCols) {
                        if (intervalPartitionColsUpper.contains(col.name().toUpperCase(Locale.ROOT))
                                && !rowValues.containsKey(col.name())
                                && !fkBoundCols.contains(col.name().toUpperCase(Locale.ROOT))) {
                            ColumnRuleConfig rule = resolveEffectiveRule(table, col, config, assignment, activeScenario);
                            ColumnValueGenerator.GeneratedValue gv = valueGenerator.generate(
                                    table, col, rule, r + (long) attempt * Math.max(1, totalTargetRows),
                                    attemptRng, tableFaker, rowValues, config.getEdgeCaseRate(),
                                    runReferenceTime, parentCtx, xorSelection.isRequiredNonNull(col.name())
                            );
                            rowValues.put(col.name(), gv.value());
                            if (gv.edgeCase()) edgeCols.add(col.name());
                        }
                    }
                    finalPendingIntervals = intervalPlanner.previewForRow(rowValues, parentCtx, runReferenceTime, attemptRng);
                }

                // 4c. Sample linked numeric/date columns via unified same-table & cross-table Conditional Copula
                if (copulaRuntime.hasCopulas()) {
                    copulaRuntime.populateRow(
                            rowValues, parentCtx, assignment, activeScenario,
                            xorSelection, fkBoundCols, tableSeed, attemptRng);
                }

                // 4d. Sequential AR(1) / Random-Walk time-series drift (committed only after row passes checks)
                if (!driftTracker.isEmpty()) {
                    for (ColumnDef col : orderedCols) {
                        if (driftPartitionColsUpper.contains(col.name().toUpperCase(Locale.ROOT))
                                && !rowValues.containsKey(col.name())
                                && !fkBoundCols.contains(col.name().toUpperCase(Locale.ROOT))) {
                            ColumnRuleConfig rule = resolveEffectiveRule(table, col, config, assignment, activeScenario);
                            ColumnValueGenerator.GeneratedValue gv = valueGenerator.generate(
                                    table, col, rule, r + (long) attempt * Math.max(1, totalTargetRows),
                                    attemptRng, tableFaker, rowValues, config.getEdgeCaseRate(),
                                    runReferenceTime, parentCtx, xorSelection.isRequiredNonNull(col.name())
                            );
                            rowValues.put(col.name(), gv.value());
                            if (gv.edgeCase()) edgeCols.add(col.name());
                        }
                    }
                    finalPendingDrift = driftTracker.previewForRow(rowValues, parentCtx, attemptRng);
                }

                // 5. Generate remaining columns in dependency order (including topologically sorted CPT rules)
                for (ColumnDef col : orderedCols) {
                    if (rowValues.containsKey(col.name()) || fkBoundCols.contains(col.name().toUpperCase(Locale.ROOT))) {
                        continue;
                    }
                    if (!catDepSampler.isEmpty()
                            && catDepSampler.tryPopulateColumn(col, rowValues, parentCtx, runReferenceTime, attemptRng)) {
                        continue;
                    }
                    ColumnRuleConfig rule = resolveEffectiveRule(table, col, config, assignment, activeScenario);
                    boolean forceNonNull = xorSelection.isRequiredNonNull(col.name());
                    ColumnValueGenerator.GeneratedValue gv = valueGenerator.generate(
                            table, col, rule, r + (long) attempt * Math.max(1, totalTargetRows),
                            attemptRng, tableFaker, rowValues, config.getEdgeCaseRate(),
                            runReferenceTime, parentCtx, forceNonNull
                    );
                    rowValues.put(col.name(), gv.value());
                    if (gv.edgeCase()) edgeCols.add(col.name());
                }

                // 5b. Apply conditional "Blank Together" null groups once all columns are populated
                if (nullGroupEnforcer.hasConditional()) {
                    final long rowIdxForNull = r + (long) attempt * Math.max(1, totalTargetRows);
                    final RandomGenerator rngForNull = attemptRng;
                    final ParentContext pCtxForNull = parentCtx;
                    nullGroupEnforcer.applyConditional(rowValues, parentCtx, attemptRng, col -> {
                        if (!catDepSampler.isEmpty()
                                && catDepSampler.tryPopulateColumn(col, rowValues, pCtxForNull, runReferenceTime, rngForNull)) {
                            Object picked = rowValues.get(col.name());
                            if (picked != null) return picked;
                        }
                        ColumnRuleConfig rule = resolveEffectiveRule(table, col, config, assignment, activeScenario);
                        return valueGenerator.generate(
                                table, col, rule, rowIdxForNull, rngForNull, tableFaker, rowValues,
                                config.getEdgeCaseRate(), runReferenceTime, pCtxForNull, true
                        ).value();
                    });
                }

                // 6. Verify PK/UNIQUE/logicalUniqueKeys AND generation-time rowInvariants
                boolean uniqueOk = uniqueGuard.allSatisfied(rowValues);
                String failedInvariant = findFirstFailedRowInvariant(tc.getRowInvariants(), rowValues, parentCtx);

                if (uniqueOk && failedInvariant == null) {
                    uniqueGuard.record(rowValues);
                    break;
                } else if (attempt == maxRetries) {
                    if (!uniqueOk) {
                        uniqueGuard.applyFallback(table, rowValues, r);
                    }
                    uniqueGuard.record(rowValues);
                    String postFallbackFailure = findFirstFailedRowInvariant(tc.getRowInvariants(), rowValues, parentCtx);
                    if (postFallbackFailure != null) {
                        invariantEvaluator.recordRowInvariantExhausted(table.id(), postFallbackFailure);
                    }
                }
            }

            if (!intervalPlanner.isEmpty()) {
                intervalPlanner.commit(finalPendingIntervals);
            }
            if (!driftTracker.isEmpty()) {
                driftTracker.commit(finalPendingDrift);
            }
            if (scd2Slot != null) {
                scd2Manager.recordFirstVersionState(tp, scd2Slot, rowValues);
            }

            GeneratedRow genRow = new GeneratedRow(
                    table.id(), r, rowValues,
                    activeScenario != null ? activeScenario.getName() : null
            );
            sink.onRow(genRow);
            acc.recordRow(genRow, edgeCols);

            if (ownPool != null) {
                if (!tp.selfReferencingForeignKeys().isEmpty()) {
                    hierarchyTracker.recordNode(ownPool.size(), chosenSelfParentIdx);
                }
                ownPool.addProjected(rowValues);
            }
            if (!tp.deferredForeignKeys().isEmpty()) {
                ownDeferred.add(new DeferredRowRef(r, projectColumns(rowValues, Set.copyOf(table.primaryKeyColumns()))));
            }
            rollupTracker.recordRow(table, rowValues);
            invariantEvaluator.recordRow(table, rowValues, finalParentCtx);
            copulaRuntime.recordRowForFidelity(rowValues, finalParentCtx, fidelityMonitor);
            nullGroupEnforcer.recordCommitted(rowValues, finalParentCtx);
            catDepSampler.recordCommitted(rowValues, finalParentCtx);
            xorSummary.recordCommitted(rowValues);
            fidelityMonitor.recordRowAttempts(table.id().qualifiedName(), attemptsUsed);
        }

        xorSummary.emitTo(table.id().qualifiedName(), fidelityMonitor);

        parentPools.put(table.id(), ownPool != null ? ownPool : List.of());
        if (!ownDeferred.isEmpty()) {
            deferredRowsByTable.put(table.id(), ownDeferred);
        }
        sink.onTableEnd(table, totalTargetRows);
        return totalTargetRows;
    }

    private static boolean isFkSuppressedByXor(
            TableDef table, ForeignKeyDef fk, ExclusiveGroupEnforcer.Selection xorSelection
    ) {
        if (xorSelection.suppressedColumnsUpper().isEmpty() || !table.isForeignKeyNullable(fk)) {
            return false;
        }
        for (String col : fk.sourceColumns()) {
            if (xorSelection.isSuppressed(col)) return true;
        }
        return false;
    }

    private static int resolveMaxRetries(TableConfig tc) {
        int max = MAX_UNIQUE_RETRIES;
        for (RowInvariantConfig ri : tc.getRowInvariants()) {
            if (ri.getMaxRetries() != null && ri.getMaxRetries() > max) {
                max = ri.getMaxRetries();
            }
        }
        return max;
    }

    private static String findFirstFailedRowInvariant(
            List<RowInvariantConfig> rowInvariants,
            Map<String, Object> rowValues,
            ParentContext parentCtx
    ) {
        if (rowInvariants.isEmpty()) return null;
        for (int i = 0; i < rowInvariants.size(); i++) {
            RowInvariantConfig ri = rowInvariants.get(i);
            if (!SpelExpressionEvaluator.SHARED.evaluateBoolean(ri.getExpression(), rowValues, parentCtx)) {
                return (ri.getName() != null && !ri.getName().isBlank()) ? ri.getName() : "rowInvariant #" + (i + 1);
            }
        }
        return null;
    }

    private void applyDeferredCycleUpdates(
            GenerationPlan plan,
            ProjectConfig config,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, List<DeferredRowRef>> deferredRowsByTable,
            RowSink sink,
            Map<TableId, QualityReport.Accumulator> reportAccumulators
    ) {
        for (ForeignKeyDef defFk : plan.deferredCycleUpdates()) {
            List<DeferredRowRef> childRows = deferredRowsByTable.getOrDefault(defFk.sourceTable(), List.of());
            List<Map<String, Object>> targetPool = parentPools.getOrDefault(defFk.targetTable(), List.of());
            if (targetPool.isEmpty() || childRows.isEmpty()) continue;

            RandomGenerator updateRng = new SplittableRandom(deriveSeed(config.getSeed(), "DEFERRED::" + defFk.name()));
            QualityReport.Accumulator acc = reportAccumulators.get(defFk.sourceTable());
            for (DeferredRowRef ref : childRows) {
                Map<String, Object> parentRow = targetPool.get(updateRng.nextInt(targetPool.size()));
                Map<String, Object> fkUpdates = new LinkedHashMap<>();
                for (int i = 0; i < defFk.sourceColumns().size(); i++) {
                    fkUpdates.put(defFk.sourceColumns().get(i), CaseInsensitiveRowView.getCI(parentRow, defFk.targetColumns().get(i)));
                }
                sink.onDeferredUpdate(defFk.sourceTable(), ref.pkValues(), fkUpdates);
                if (acc != null) acc.incrementDeferredUpdates();
            }
        }
    }

    private ProjectConfig copyForPreview(ProjectConfig src, TableId targetTable, int sampleSize) {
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

    private Map<String, Object> populateForeignKey(
            TableDef table,
            ForeignKeyDef fk,
            TableConfig tc,
            RowAssignmentPlanner.RowAssignment assignment,
            Map<TableId, List<Map<String, Object>>> parentPools,
            RandomGenerator rng,
            Map<String, Object> rowValues
    ) {
        Map<String, Object> chosenParent;
        if (assignment != null && assignment.drivingFk() != null && assignment.drivingFk().equals(fk)
                && assignment.drivingParentRow() != null) {
            chosenParent = assignment.drivingParentRow();
        } else {
            List<Map<String, Object>> pool = RowAssignmentPlanner.filterParentPool(
                    fk, tc, parentPools.getOrDefault(fk.targetTable(), List.of()));
            if (pool.isEmpty()) {
                if (table.isForeignKeyNullable(fk)) {
                    for (String col : fk.sourceColumns()) rowValues.put(canonicalName(table, col), null);
                    return null;
                }
                throw new IllegalStateException("Parent pool empty for FK " + fk.name()
                        + " (" + table.id() + " -> " + fk.targetTable() + ")");
            }
            int pickedIdx = (tc != null && "ZIPF".equalsIgnoreCase(tc.getFkDistribution()) && pool.size() > 1)
                    ? Math.min(pool.size() - 1, (int) Math.floor(Math.pow(rng.nextDouble(), 2.2) * pool.size()))
                    : rng.nextInt(pool.size());
            chosenParent = pool.get(pickedIdx);
        }

        for (int i = 0; i < fk.sourceColumns().size(); i++) {
            String srcCol = canonicalName(table, fk.sourceColumns().get(i));
            rowValues.put(srcCol, CaseInsensitiveRowView.getCI(chosenParent, fk.targetColumns().get(i)));
        }
        return chosenParent;
    }

    private void populatePolymorphicFk(
            TableDef table, TableConfig.PolymorphicForeignKeyConfig pfk,
            Map<TableId, List<Map<String, Object>>> parentPools, RandomGenerator rng, Map<String, Object> rowValues
    ) {
        List<Map.Entry<String, TableConfig.PolymorphicTarget>> available = new ArrayList<>();
        for (Map.Entry<String, TableConfig.PolymorphicTarget> entry : pfk.getTargets().entrySet()) {
            TableId targetId = TableId.parse(entry.getValue().getTable(), table.id().dataSource(), table.id().schema());
            if (!parentPools.getOrDefault(targetId, List.of()).isEmpty()) available.add(entry);
        }
        if (available.isEmpty()) return;

        Map.Entry<String, TableConfig.PolymorphicTarget> chosen = available.get(rng.nextInt(available.size()));
        TableId targetId = TableId.parse(chosen.getValue().getTable(), table.id().dataSource(), table.id().schema());
        List<Map<String, Object>> pool = parentPools.get(targetId);
        Map<String, Object> parentRow = pool.get(rng.nextInt(pool.size()));

        rowValues.put(canonicalName(table, pfk.getDiscriminatorColumn()), chosen.getKey());
        rowValues.put(canonicalName(table, pfk.getTargetColumn()),
                CaseInsensitiveRowView.getCI(parentRow, chosen.getValue().getColumn()));
    }

    private int populateSelfRefFk(
            TableDef table,
            ForeignKeyDef selfFk,
            List<Map<String, Object>> ownPool,
            SelfReferenceHierarchyTracker hierarchyTracker,
            int rowIndex,
            RandomGenerator rng,
            Map<String, Object> rowValues
    ) {
        boolean nullable = table.isForeignKeyNullable(selfFk);
        int parentIdx = hierarchyTracker.pickParentIndex(rowIndex, nullable, rng);
        if (parentIdx < 0 || parentIdx >= ownPool.size()) {
            if (nullable) {
                for (String col : selfFk.sourceColumns()) {
                    rowValues.put(canonicalName(table, col), null);
                }
            }
            return -1;
        }
        Map<String, Object> parentRow = ownPool.get(parentIdx);
        for (int i = 0; i < selfFk.sourceColumns().size(); i++) {
            String canonical = canonicalName(table, selfFk.sourceColumns().get(i));
            rowValues.put(canonical, CaseInsensitiveRowView.getCI(parentRow, selfFk.targetColumns().get(i)));
        }
        return parentIdx;
    }

    private ColumnRuleConfig resolveEffectiveRule(
            TableDef table,
            ColumnDef col,
            ProjectConfig config,
            RowAssignmentPlanner.RowAssignment assignment,
            TableConfig.ScenarioConfig activeScenario
    ) {
        ColumnRuleConfig rule = config.resolveColumnRule(table.id(), col.name()).orElse(null);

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

    private List<ColumnDef> orderColumnsForGeneration(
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
            baseCols.addAll(dependentCols);
            baseCols.addAll(lateCpt);
            return baseCols;
        }
        baseCols.addAll(dependentCols);
        return baseCols;
    }

    private static boolean isDependentType(GeneratorType type) {
        return type == GeneratorType.RELATIVE_DATE || type == GeneratorType.COMPUTED
                || type == GeneratorType.CONDITIONAL || type == GeneratorType.WEIGHTED_MIX
                || type == GeneratorType.PAYLOAD;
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

    private Set<String> collectFkColumns(TablePlan tp, TableConfig tc) {
        Set<String> cols = new HashSet<>();
        tp.activeForeignKeys().forEach(fk -> fk.sourceColumns().forEach(c -> cols.add(c.toUpperCase(Locale.ROOT))));
        tp.selfReferencingForeignKeys().forEach(fk -> fk.sourceColumns().forEach(c -> cols.add(c.toUpperCase(Locale.ROOT))));
        tp.deferredForeignKeys().forEach(fk -> fk.sourceColumns().forEach(c -> cols.add(c.toUpperCase(Locale.ROOT))));
        if (tc != null) {
            for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                cols.add(pfk.getDiscriminatorColumn().toUpperCase(Locale.ROOT));
                cols.add(pfk.getTargetColumn().toUpperCase(Locale.ROOT));
            }
        }
        return cols;
    }

    private List<TableConfig.ScenarioConfig> buildScenarioSchedule(List<TableConfig.ScenarioConfig> scenarios, int totalRows) {
        List<TableConfig.ScenarioConfig> schedule = new ArrayList<>(Collections.nCopies(totalRows, null));
        int cursor = 0;
        for (TableConfig.ScenarioConfig sc : scenarios) {
            for (int i = 0; i < sc.getCount() && cursor < totalRows; i++) {
                schedule.set(cursor++, sc);
            }
        }
        return schedule;
    }

    private static String canonicalName(TableDef table, String colName) {
        return table.findColumn(colName).map(ColumnDef::name).orElse(colName);
    }

    private static LocalDateTime resolveReferenceDateTime(ProjectConfig config) {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        if (config.getReferenceDate() != null && !config.getReferenceDate().isBlank()) {
            return DynamicDateParser.parseDateTime(config.getReferenceDate(), now, LocalTime.NOON);
        }
        return now;
    }

    private static Map<String, Object> projectColumns(Map<String, Object> row, Set<String> cols) {
        Map<String, Object> projected = new LinkedHashMap<>();
        for (String col : cols) projected.put(col, CaseInsensitiveRowView.getCI(row, col));
        return projected;
    }

    private static long deriveSeed(long baseSeed, String salt) {
        long h = baseSeed ^ 0x9E3779B97F4A7C15L;
        for (int i = 0; i < salt.length(); i++) {
            h = (h ^ salt.charAt(i)) * 0xBF58476D1CE4E5B9L;
        }
        return h ^ (h >>> 31);
    }

    private static long deriveSeed(long baseSeed, long index) {
        long z = baseSeed + (index + 1L) * 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
