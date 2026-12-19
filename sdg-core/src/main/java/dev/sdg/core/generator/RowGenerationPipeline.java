package dev.sdg.core.generator;

import dev.sdg.core.config.*;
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
            BooleanSupplier isCancelled
    ) throws IOException {
        TableDef table = tp.table();
        long tableSeed = TableGenerationPlanner.deriveSeed(config.getSeed(), table.id().canonicalKey());
        RandomGenerator tableRng = new SplittableRandom(tableSeed);
        Faker tableFaker = new Faker(Locale.forLanguageTag(config.getLocale()), new Random(tableSeed));

        List<RowAssignmentPlanner.RowAssignment> assignments =
                RowAssignmentPlanner.plan(tp, tc, parentPools, runReferenceTime, tableRng, fidelityMonitor);
        int scenarioRowsTotal = tc.getScenarios().stream().mapToInt(TableConfig.ScenarioConfig::getCount).sum();
        int totalTargetRows = Math.max(assignments.size(), scenarioRowsTotal);

        List<TableConfig.ScenarioConfig> scenarioByRow =
                TableGenerationPlanner.buildScenarioSchedule(tc.getScenarios(), totalTargetRows);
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

        List<ColumnDef> orderedCols = TableGenerationPlanner.orderColumnsForGeneration(table, config, catDepSampler);
        Set<String> fkBoundCols = TableGenerationPlanner.collectFkColumns(tp, tc);
        List<LookupGroupSampler> lookupGroups = LookupGroupSampler.loadForTable(tc, table, workspaceDir);
        Scd2PlanManager scd2Manager = Scd2PlanManager.createIfConfigured(
                tc.getScd2(), table, totalTargetRows, runReferenceTime.toLocalDate(), tableRng);

        int maxRetries = resolveMaxRetries(tc);

        for (int r = 0; r < totalTargetRows; r++) {
            if (isCancelled.getAsBoolean()) {
                throw new RunCancelledException();
            }
            long rowSeed = TableGenerationPlanner.deriveSeed(tableSeed, r);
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
                        : new SplittableRandom(TableGenerationPlanner.deriveSeed(rowSeed, attempt * 31L + 7));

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
                                rowValues.put(TableGenerationPlanner.canonicalName(table, col), null);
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
                            String canon = TableGenerationPlanner.canonicalName(table, localCol);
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
                                rowValues.put(TableGenerationPlanner.canonicalName(table, col), null);
                            }
                            continue;
                        }
                        Map<String, Object> chosenParent = scopedFkIndex.resolveScopedParent(
                                table, fk, tc, rowValues, attemptRng);
                        if (chosenParent == null) {
                            for (String col : fk.sourceColumns()) {
                                rowValues.put(TableGenerationPlanner.canonicalName(table, col), null);
                            }
                        } else {
                            for (int i = 0; i < fk.sourceColumns().size(); i++) {
                                String srcCol = TableGenerationPlanner.canonicalName(table, fk.sourceColumns().get(i));
                                rowValues.put(srcCol, CaseInsensitiveRowView.getCI(chosenParent, fk.targetColumns().get(i)));
                            }
                            parentCtxBuilder.registerFkParent(fk, chosenParent);
                        }
                    }
                }
                for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                    if (xorSelection.isSuppressed(pfk.getTargetColumn())) {
                        rowValues.put(TableGenerationPlanner.canonicalName(table, pfk.getDiscriminatorColumn()), null);
                        rowValues.put(TableGenerationPlanner.canonicalName(table, pfk.getTargetColumn()), null);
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
                        rowValues.put(TableGenerationPlanner.canonicalName(table, col), null);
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
                ownDeferred.add(new DeferredRowRef(
                        r, TableGenerationPlanner.projectColumns(rowValues, Set.copyOf(table.primaryKeyColumns()))));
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
                    for (String col : fk.sourceColumns()) {
                        rowValues.put(TableGenerationPlanner.canonicalName(table, col), null);
                    }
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
            String srcCol = TableGenerationPlanner.canonicalName(table, fk.sourceColumns().get(i));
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

        rowValues.put(TableGenerationPlanner.canonicalName(table, pfk.getDiscriminatorColumn()), chosen.getKey());
        rowValues.put(TableGenerationPlanner.canonicalName(table, pfk.getTargetColumn()),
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
                    rowValues.put(TableGenerationPlanner.canonicalName(table, col), null);
                }
            }
            return -1;
        }
        Map<String, Object> parentRow = ownPool.get(parentIdx);
        for (int i = 0; i < selfFk.sourceColumns().size(); i++) {
            String canonical = TableGenerationPlanner.canonicalName(table, selfFk.sourceColumns().get(i));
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
}
