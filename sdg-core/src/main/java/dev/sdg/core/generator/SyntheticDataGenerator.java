package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.*;
import net.datafaker.Faker;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Deterministic, constraint-aware synthetic data generator supporting multi-schema tables,
 * composite PK/UK/FKs, parent-child cardinalities, filtered/polymorphic/self-referencing/cyclic FKs,
 * correlated lookup groups, SCD Type 2 version chains, cross-table aggregate rollups, QA scenarios,
 * and streaming {@link RowSink} output + {@link QualityReport} assertions.
 */
public final class SyntheticDataGenerator {

    private static final int MAX_UNIQUE_RETRIES = 25;

    private final DependencyPlanner planner = new DependencyPlanner();
    private final ColumnValueGenerator valueGenerator = new ColumnValueGenerator();
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();

    private record ParentAssignment(ForeignKeyDef fk, Map<String, Object> parentRow) {}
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
        List<String> issues = configLoader.validate(schema, config);
        if (!issues.isEmpty()) {
            throw new IllegalArgumentException("Invalid project configuration:\n - " + String.join("\n - ", issues));
        }

        Instant startedAt = Instant.now();
        long startNanos = System.nanoTime();
        LocalDateTime runReferenceTime = resolveReferenceDateTime(config);

        GenerationPlan plan = planner.plan(schema, config);
        Map<TableId, Set<String>> retainedColumnsByTable = computeRetainedParentColumns(plan, config);
        RollupTracker rollupTracker = new RollupTracker(plan, config, retainedColumnsByTable);

        Map<TableId, List<Map<String, Object>>> parentPools = new LinkedHashMap<>();
        Map<TableId, QualityReport.Accumulator> reportAccumulators = new LinkedHashMap<>();
        Map<TableId, List<DeferredRowRef>> deferredRowsByTable = new LinkedHashMap<>();
        long totalRows = 0;

        for (TablePlan tp : plan.insertOrder()) {
            TableDef table = tp.table();
            TableConfig tc = config.findTableConfig(table.id()).orElse(new TableConfig());
            QualityReport.Accumulator acc = new QualityReport.Accumulator(table.id(), tp.mode());
            reportAccumulators.put(table.id(), acc);

            sink.onTableStart(table, tp.mode());

            if (tp.mode() == TableMode.SKIP) {
                sink.onTableEnd(table, 0);
                continue;
            }

            if (tp.mode() == TableMode.EXISTING_DB) {
                Set<String> needed = retainedColumnsByTable.getOrDefault(table.id(), Set.copyOf(table.primaryKeyColumns()));
                List<Map<String, Object>> existing = existingKeyProvider.loadExistingKeys(table, needed);
                parentPools.put(table.id(), new ArrayList<>(existing));
                sink.onTableEnd(table, 0);
                continue;
            }

            if (tp.mode() == TableMode.SEED_FILE) {
                totalRows += streamSeedFileTable(
                        table, tc, workspaceDir, retainedColumnsByTable, sink, acc, parentPools);
                continue;
            }

            totalRows += generateTableRows(
                    tp, tc, config, workspaceDir, runReferenceTime,
                    retainedColumnsByTable, parentPools, deferredRowsByTable, rollupTracker, sink, acc);
        }

        applyDeferredCycleUpdates(plan, config, parentPools, deferredRowsByTable, sink, reportAccumulators);
        rollupTracker.emitDeferredUpdates(sink, reportAccumulators);

        long durationMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        double rps = (totalRows * 1000.0) / durationMs;
        List<QualityReport.TableQualityStats> tableStats = reportAccumulators.values().stream()
                .map(QualityReport.Accumulator::build)
                .toList();
        List<QualityReport.AssertionResult> assertionResults = QualityAssertionEvaluator.evaluate(config.getAssertions(), tableStats);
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
                assertionResults,
                allAssertionsPassed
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

    private long streamSeedFileTable(
            TableDef table,
            TableConfig tc,
            Path workspaceDir,
            Map<TableId, Set<String>> retainedColumnsByTable,
            RowSink sink,
            QualityReport.Accumulator acc,
            Map<TableId, List<Map<String, Object>>> parentPools
    ) throws IOException {
        if (tc.getSeedFile() == null || tc.getSeedFile().isBlank()) {
            throw new IllegalArgumentException("Table " + table.id() + " has mode SEED_FILE but no seedFile configured");
        }
        Path seedPath = (workspaceDir != null) ? workspaceDir.resolve(tc.getSeedFile()) : Path.of(tc.getSeedFile());
        List<Map<String, Object>> seeded = SeedFileLoader.loadCsv(seedPath, table);
        List<Map<String, Object>> pool = new ArrayList<>(seeded.size());
        Set<String> retained = retainedColumnsByTable.getOrDefault(table.id(), Set.of());
        long idx = 0;
        for (Map<String, Object> rawRow : seeded) {
            GeneratedRow row = new GeneratedRow(table.id(), idx++, rawRow, null);
            sink.onRow(row);
            acc.recordRow(row, Set.of());
            if (!retained.isEmpty()) {
                pool.add(projectColumns(rawRow, retained));
            }
        }
        parentPools.put(table.id(), pool);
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
            Map<TableId, List<DeferredRowRef>> deferredRowsByTable,
            RollupTracker rollupTracker,
            RowSink sink,
            QualityReport.Accumulator acc
    ) throws IOException {
        TableDef table = tp.table();
        long tableSeed = deriveSeed(config.getSeed(), table.id().canonicalKey());
        RandomGenerator tableRng = new SplittableRandom(tableSeed);
        Faker tableFaker = new Faker(Locale.forLanguageTag(config.getLocale()), new Random(tableSeed));

        List<ParentAssignment> assignments = buildRowAssignments(tp, tc, parentPools, tableRng);
        int scenarioRowsTotal = tc.getScenarios().stream().mapToInt(TableConfig.ScenarioConfig::getCount).sum();
        int totalTargetRows = Math.max(assignments.size(), scenarioRowsTotal);

        List<TableConfig.ScenarioConfig> scenarioByRow = buildScenarioSchedule(tc.getScenarios(), totalTargetRows);
        UniqueConstraintGuard uniqueGuard = new UniqueConstraintGuard(table);

        Set<String> retained = retainedColumnsByTable.getOrDefault(table.id(), Set.of());
        List<Map<String, Object>> ownPool = new ArrayList<>(retained.isEmpty() ? 0 : totalTargetRows);
        List<DeferredRowRef> ownDeferred = tp.deferredForeignKeys().isEmpty() ? List.of() : new ArrayList<>();

        List<ColumnDef> orderedCols = orderColumnsForGeneration(table, config);
        Set<String> fkBoundCols = collectFkColumns(tp, tc);
        List<LookupGroupSampler> lookupGroups = LookupGroupSampler.loadForTable(tc, table, workspaceDir);
        Scd2PlanManager scd2Manager = Scd2PlanManager.createIfConfigured(
                tc.getScd2(), table, totalTargetRows, runReferenceTime.toLocalDate(), tableRng);

        for (int r = 0; r < totalTargetRows; r++) {
            long rowSeed = deriveSeed(tableSeed, r);
            RandomGenerator rowRng = new SplittableRandom(rowSeed);
            TableConfig.ScenarioConfig activeScenario = scenarioByRow.get(r);
            ParentAssignment pinnedParent = r < assignments.size() ? assignments.get(r) : null;
            Scd2PlanManager.Slot scd2Slot = scd2Manager != null ? scd2Manager.slotForRow(r) : null;

            Map<String, Object> rowValues = new LinkedHashMap<>();
            Set<String> edgeCols = new HashSet<>();

            for (int attempt = 0; attempt <= MAX_UNIQUE_RETRIES; attempt++) {
                rowValues.clear();
                edgeCols.clear();
                RandomGenerator attemptRng = (attempt == 0) ? rowRng : new SplittableRandom(deriveSeed(rowSeed, attempt * 31L + 7));

                for (TableConfig.CorrelatedGroupConfig group : tc.getCorrelatedGroups()) {
                    CorrelatedGroupGenerator.populateGroup(group, table, r, attempt, attemptRng, tableFaker, rowValues);
                }
                for (LookupGroupSampler lg : lookupGroups) {
                    lg.populateRow(attemptRng, rowValues);
                }
                if (scd2Slot != null) {
                    scd2Manager.applyPreFields(scd2Slot, rowValues);
                }

                if (scd2Slot == null || !scd2Manager.applySharedEntityFksIfSubsequent(scd2Slot, rowValues)) {
                    for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                        populateForeignKey(table, fk, tc, pinnedParent, parentPools, attemptRng, rowValues);
                    }
                }
                for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                    populatePolymorphicFk(table, pfk, parentPools, attemptRng, rowValues);
                }
                for (ForeignKeyDef selfFk : tp.selfReferencingForeignKeys()) {
                    populateSelfRefFk(table, selfFk, ownPool, r, attemptRng, rowValues);
                }
                for (ForeignKeyDef defFk : tp.deferredForeignKeys()) {
                    for (String col : defFk.sourceColumns()) rowValues.put(col, null);
                }

                for (ColumnDef col : orderedCols) {
                    if (rowValues.containsKey(col.name()) || fkBoundCols.contains(col.name().toUpperCase(Locale.ROOT))) {
                        continue;
                    }
                    ColumnRuleConfig rule = resolveEffectiveRule(table, col, config, activeScenario);
                    ColumnValueGenerator.GeneratedValue gv = valueGenerator.generate(
                            table, col, rule, r + (long) attempt * totalTargetRows,
                            attemptRng, tableFaker, rowValues, config.getEdgeCaseRate(), runReferenceTime
                    );
                    rowValues.put(col.name(), gv.value());
                    if (gv.edgeCase()) edgeCols.add(col.name());
                }

                if (uniqueGuard.allSatisfied(rowValues)) {
                    uniqueGuard.record(rowValues);
                    break;
                } else if (attempt == MAX_UNIQUE_RETRIES) {
                    uniqueGuard.applyFallback(table, rowValues, r);
                    uniqueGuard.record(rowValues);
                }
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

            if (!retained.isEmpty() || !tp.selfReferencingForeignKeys().isEmpty()) {
                Set<String> colsToKeep = new HashSet<>(retained);
                for (ForeignKeyDef sfk : tp.selfReferencingForeignKeys()) {
                    colsToKeep.addAll(sfk.targetColumns());
                }
                ownPool.add(projectColumns(rowValues, colsToKeep));
            }
            if (!tp.deferredForeignKeys().isEmpty()) {
                ownDeferred.add(new DeferredRowRef(r, projectColumns(rowValues, Set.copyOf(table.primaryKeyColumns()))));
            }
            rollupTracker.recordRow(table, rowValues);
        }

        parentPools.put(table.id(), ownPool);
        if (!ownDeferred.isEmpty()) {
            deferredRowsByTable.put(table.id(), ownDeferred);
        }
        sink.onTableEnd(table, totalTargetRows);
        return totalTargetRows;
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
                    fkUpdates.put(defFk.sourceColumns().get(i), lookupCI(parentRow, defFk.targetColumns().get(i)));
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
            for (TableConfig.ScenarioConfig sc : tc.getScenarios()) {
                sc.setCount(Math.min(sc.getCount(), Math.max(1, sampleSize / 4)));
            }
        }
        return copy;
    }

    private Map<TableId, Set<String>> computeRetainedParentColumns(GenerationPlan plan, ProjectConfig config) {
        Map<TableId, Set<String>> retained = new HashMap<>();
        for (TablePlan tp : plan.insertOrder()) {
            TableConfig tc = config.findTableConfig(tp.table().id()).orElse(null);
            for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                retained.computeIfAbsent(fk.targetTable(), _ -> new HashSet<>()).addAll(fk.targetColumns());
            }
            for (ForeignKeyDef fk : tp.deferredForeignKeys()) {
                retained.computeIfAbsent(fk.targetTable(), _ -> new HashSet<>()).addAll(fk.targetColumns());
            }
            if (tc != null) {
                for (TableConfig.FilteredForeignKeyConfig ffk : tc.getFilteredForeignKeys()) {
                    tp.activeForeignKeys().stream()
                            .filter(fk -> matchesColumns(fk.sourceColumns(), ffk.getFkColumns()))
                            .findFirst()
                            .ifPresent(fk -> retained.computeIfAbsent(fk.targetTable(), _ -> new HashSet<>())
                                    .add(ffk.getParentFilterColumn()));
                }
                for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                    for (TableConfig.PolymorphicTarget pt : pfk.getTargets().values()) {
                        TableId ptId = TableId.parse(pt.getTable(), tp.table().id().schema());
                        retained.computeIfAbsent(ptId, _ -> new HashSet<>()).add(pt.getColumn());
                    }
                }
            }
        }
        return retained;
    }

    private List<ParentAssignment> buildRowAssignments(
            TablePlan tp, TableConfig tc,
            Map<TableId, List<Map<String, Object>>> parentPools, RandomGenerator rng
    ) {
        if (tc.getMinPerParent() != null && tc.getMaxPerParent() != null) {
            ForeignKeyDef driverFk = resolveCardinalityDriverFk(tp, tc);
            if (driverFk != null) {
                List<Map<String, Object>> eligibleParents = filterParentPool(
                        driverFk, tc, parentPools.getOrDefault(driverFk.targetTable(), List.of())
                );
                int min = Math.max(0, tc.getMinPerParent());
                int max = Math.max(min, tc.getMaxPerParent());
                List<ParentAssignment> list = new ArrayList<>();
                if ("ZIPF".equalsIgnoreCase(tc.getFkDistribution()) && eligibleParents.size() > 1) {
                    for (Map<String, Object> parentRow : eligibleParents) {
                        for (int i = 0; i < min; i++) list.add(new ParentAssignment(driverFk, parentRow));
                    }
                    int extraTotal = (int) Math.round(eligibleParents.size() * ((max - min) / 2.0));
                    for (int i = 0; i < extraTotal; i++) {
                        int idx = Math.min(eligibleParents.size() - 1,
                                (int) Math.floor(Math.pow(rng.nextDouble(), 2.2) * eligibleParents.size()));
                        list.add(new ParentAssignment(driverFk, eligibleParents.get(idx)));
                    }
                } else {
                    for (Map<String, Object> parentRow : eligibleParents) {
                        int count = (min == max) ? min : rng.nextInt(min, max + 1);
                        for (int i = 0; i < count; i++) list.add(new ParentAssignment(driverFk, parentRow));
                    }
                }
                return list;
            }
        }
        return Collections.nCopies(Math.max(0, tp.targetRows()), null);
    }

    private ForeignKeyDef resolveCardinalityDriverFk(TablePlan tp, TableConfig tc) {
        if (tp.activeForeignKeys().isEmpty()) return null;
        if (tc.getParentTable() != null && !tc.getParentTable().isBlank()) {
            TableId wanted = TableId.parse(tc.getParentTable(), tp.table().id().dataSource(), tp.table().id().schema());
            for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                if (fk.targetTable().equals(wanted)
                        || fk.targetTable().sqlName().equalsIgnoreCase(tc.getParentTable())
                        || fk.targetTable().name().equalsIgnoreCase(tc.getParentTable())) {
                    return fk;
                }
            }
        }
        return tp.activeForeignKeys().getFirst();
    }

    private void populateForeignKey(
            TableDef table, ForeignKeyDef fk, TableConfig tc, ParentAssignment pinnedParent,
            Map<TableId, List<Map<String, Object>>> parentPools, RandomGenerator rng, Map<String, Object> rowValues
    ) {
        Map<String, Object> chosenParent;
        if (pinnedParent != null && pinnedParent.fk().equals(fk)) {
            chosenParent = pinnedParent.parentRow();
        } else {
            List<Map<String, Object>> pool = filterParentPool(fk, tc, parentPools.getOrDefault(fk.targetTable(), List.of()));
            if (pool.isEmpty()) {
                if (table.isForeignKeyNullable(fk)) {
                    for (String col : fk.sourceColumns()) rowValues.put(col, null);
                    return;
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
            String srcCol = table.findColumn(fk.sourceColumns().get(i)).map(ColumnDef::name).orElse(fk.sourceColumns().get(i));
            rowValues.put(srcCol, lookupCI(chosenParent, fk.targetColumns().get(i)));
        }
    }

    private List<Map<String, Object>> filterParentPool(
            ForeignKeyDef fk, TableConfig tc, List<Map<String, Object>> fullPool
    ) {
        if (tc == null || tc.getFilteredForeignKeys().isEmpty() || fullPool.isEmpty()) return fullPool;
        for (TableConfig.FilteredForeignKeyConfig ffk : tc.getFilteredForeignKeys()) {
            if (matchesColumns(fk.sourceColumns(), ffk.getFkColumns())) {
                Set<String> allowed = new HashSet<>();
                for (String v : ffk.getParentAllowedValues()) allowed.add(v.toUpperCase(Locale.ROOT));
                List<Map<String, Object>> filtered = fullPool.stream()
                        .filter(row -> {
                            Object val = lookupCI(row, ffk.getParentFilterColumn());
                            return val != null && allowed.contains(val.toString().toUpperCase(Locale.ROOT));
                        })
                        .toList();
                if (!filtered.isEmpty()) return filtered;
            }
        }
        return fullPool;
    }

    private void populatePolymorphicFk(
            TableDef table, TableConfig.PolymorphicForeignKeyConfig pfk,
            Map<TableId, List<Map<String, Object>>> parentPools, RandomGenerator rng, Map<String, Object> rowValues
    ) {
        List<Map.Entry<String, TableConfig.PolymorphicTarget>> available = new ArrayList<>();
        for (Map.Entry<String, TableConfig.PolymorphicTarget> entry : pfk.getTargets().entrySet()) {
            TableId targetId = TableId.parse(entry.getValue().getTable(), table.id().schema());
            if (!parentPools.getOrDefault(targetId, List.of()).isEmpty()) available.add(entry);
        }
        if (available.isEmpty()) return;

        Map.Entry<String, TableConfig.PolymorphicTarget> chosen = available.get(rng.nextInt(available.size()));
        TableId targetId = TableId.parse(chosen.getValue().getTable(), table.id().schema());
        List<Map<String, Object>> pool = parentPools.get(targetId);
        Map<String, Object> parentRow = pool.get(rng.nextInt(pool.size()));

        String discCol = table.findColumn(pfk.getDiscriminatorColumn()).map(ColumnDef::name).orElse(pfk.getDiscriminatorColumn());
        String tgtCol = table.findColumn(pfk.getTargetColumn()).map(ColumnDef::name).orElse(pfk.getTargetColumn());
        rowValues.put(discCol, chosen.getKey());
        rowValues.put(tgtCol, lookupCI(parentRow, chosen.getValue().getColumn()));
    }

    private void populateSelfRefFk(
            TableDef table, ForeignKeyDef selfFk, List<Map<String, Object>> ownPool,
            int rowIndex, RandomGenerator rng, Map<String, Object> rowValues
    ) {
        boolean makeRoot = ownPool.isEmpty() || rowIndex == 0 || rng.nextDouble() < 0.20;
        if (makeRoot && table.isForeignKeyNullable(selfFk)) {
            for (String col : selfFk.sourceColumns()) {
                rowValues.put(table.findColumn(col).map(ColumnDef::name).orElse(col), null);
            }
            return;
        }
        if (!ownPool.isEmpty()) {
            Map<String, Object> parentRow = ownPool.get(rng.nextInt(ownPool.size()));
            for (int i = 0; i < selfFk.sourceColumns().size(); i++) {
                String canonical = table.findColumn(selfFk.sourceColumns().get(i)).map(ColumnDef::name).orElse(selfFk.sourceColumns().get(i));
                rowValues.put(canonical, lookupCI(parentRow, selfFk.targetColumns().get(i)));
            }
        }
    }

    private ColumnRuleConfig resolveEffectiveRule(
            TableDef table, ColumnDef col, ProjectConfig config, TableConfig.ScenarioConfig activeScenario
    ) {
        ColumnRuleConfig base = config.resolveColumnRule(table.id(), col.name()).orElse(null);
        if (activeScenario != null && activeScenario.getColumnOverrides() != null) {
            for (Map.Entry<String, ColumnRuleConfig> e : activeScenario.getColumnOverrides().entrySet()) {
                if (e.getKey().equalsIgnoreCase(col.name())) {
                    return e.getValue().mergeOver(base);
                }
            }
        }
        return base;
    }

    private List<ColumnDef> orderColumnsForGeneration(TableDef table, ProjectConfig config) {
        List<ColumnDef> baseCols = new ArrayList<>();
        List<ColumnDef> dependentCols = new ArrayList<>();
        for (ColumnDef col : table.generatableColumns()) {
            GeneratorType type = config.resolveColumnRule(table.id(), col.name())
                    .map(ColumnRuleConfig::getType)
                    .orElse(GeneratorType.AUTO);
            boolean hasColComparisonCheck = table.checkConstraintsForColumn(col.name()).stream()
                    .anyMatch(CheckConstraintDef::hasColumnComparison);
            if (type == GeneratorType.RELATIVE_DATE || type == GeneratorType.COMPUTED
                    || type == GeneratorType.CONDITIONAL || type == GeneratorType.PAYLOAD
                    || hasColComparisonCheck) {
                dependentCols.add(col);
            } else {
                baseCols.add(col);
            }
        }
        baseCols.addAll(dependentCols);
        return baseCols;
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

    private static LocalDateTime resolveReferenceDateTime(ProjectConfig config) {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        if (config.getReferenceDate() != null && !config.getReferenceDate().isBlank()) {
            return DynamicDateParser.parseDateTime(config.getReferenceDate(), now, LocalTime.NOON);
        }
        return now;
    }

    private static Map<String, Object> projectColumns(Map<String, Object> row, Set<String> cols) {
        Map<String, Object> projected = new LinkedHashMap<>();
        for (String col : cols) projected.put(col, lookupCI(row, col));
        return projected;
    }

    private static Object lookupCI(Map<String, Object> map, String key) {
        if (map.containsKey(key)) return map.get(key);
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return null;
    }

    private static boolean matchesColumns(List<String> a, List<String> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).equalsIgnoreCase(b.get(i))) return false;
        }
        return true;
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
