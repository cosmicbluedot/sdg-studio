package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.*;
import net.datafaker.Faker;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Deterministic, constraint-aware synthetic data generator supporting:
 * <ul>
 *   <li>Multi-schema tables &amp; composite primary/unique/foreign keys</li>
 *   <li>Explicit row counts &amp; parent-to-child cardinality (minPerParent..maxPerParent)</li>
 *   <li>Filtered FKs, polymorphic FKs, self-referencing hierarchies, and cyclic FKs</li>
 *   <li>Table modes: GENERATE, SKIP, EXISTING_DB, and SEED_FILE</li>
 *   <li>Correlated column groups, named QA scenarios/personas, reusable templates, and edge-case injection</li>
 *   <li>Streaming {@link RowSink} output + {@link QualityReport} generation</li>
 * </ul>
 */
public final class SyntheticDataGenerator {

    private static final int MAX_UNIQUE_RETRIES = 25;

    private final DependencyPlanner planner = new DependencyPlanner();
    private final ColumnValueGenerator valueGenerator = new ColumnValueGenerator();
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
        List<String> issues = configLoader.validate(schema, config);
        if (!issues.isEmpty()) {
            throw new IllegalArgumentException("Invalid project configuration:\n - " + String.join("\n - ", issues));
        }

        Instant startedAt = Instant.now();
        long startNanos = System.nanoTime();
        LocalDateTime runReferenceTime = resolveReferenceDateTime(config);

        GenerationPlan plan = planner.plan(schema, config);

        // Determine which columns of each parent table need to be retained in compact ParentKeyPool
        Map<TableId, Set<String>> retainedColumnsByTable = computeRetainedParentColumns(plan, config);
        List<ActiveRollup> activeRollups = resolveActiveRollups(plan, config);
        Map<TableId, List<ActiveRollup>> rollupsByChild = new HashMap<>();
        Map<TableId, List<ActiveRollup>> rollupsByParent = new LinkedHashMap<>();
        for (ActiveRollup ar : activeRollups) {
            rollupsByChild.computeIfAbsent(ar.childTable(), _ -> new ArrayList<>()).add(ar);
            rollupsByParent.computeIfAbsent(ar.parentTable(), _ -> new ArrayList<>()).add(ar);
            retainedColumnsByTable.computeIfAbsent(ar.parentTable(), _ -> new HashSet<>())
                    .addAll(ar.parentDef().primaryKeyColumns());
            retainedColumnsByTable.computeIfAbsent(ar.parentTable(), _ -> new HashSet<>())
                    .addAll(ar.childFk().targetColumns());
        }
        // Index: parentTable -> (fkTargetTuple -> parentPkMap) and (parentTable -> (parentPkTuple -> (targetCol -> RollupAccumulator)))
        Map<TableId, Map<List<Object>, Map<String, Object>>> rollupParentPkIndex = new HashMap<>();
        Map<TableId, Map<List<Object>, Map<String, Object>>> rollupParentPkValues = new LinkedHashMap<>();
        Map<TableId, Map<List<Object>, Map<String, RollupAccumulator>>> rollupStats = new LinkedHashMap<>();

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
                    totalRows++;
                }
                parentPools.put(table.id(), pool);
                sink.onTableEnd(table, idx);
                continue;
            }

            // TableMode.GENERATE
            long tableSeed = deriveSeed(config.getSeed(), table.id().canonicalKey());
            RandomGenerator tableRng = new SplittableRandom(tableSeed);
            Locale fakerLocale = Locale.forLanguageTag(config.getLocale());
            Faker tableFaker = new Faker(fakerLocale, new Random(tableSeed));

            // Expand parent-cardinality assignments or explicit row count
            List<ParentAssignment> assignments = buildRowAssignments(tp, tc, parentPools, tableRng);
            int scenarioRowsTotal = tc.getScenarios().stream().mapToInt(TableConfig.ScenarioConfig::getCount).sum();
            int totalTargetRows = Math.max(assignments.size(), scenarioRowsTotal);

            // Build scenario schedule: first N rows get assigned to named QA scenarios
            List<TableConfig.ScenarioConfig> scenarioByRow = buildScenarioSchedule(tc.getScenarios(), totalTargetRows);

            // Track uniqueness for PK + all UNIQUE constraints
            List<UniqueTracker> uniqueTrackers = table.uniqueConstraints().stream()
                    .map(UniqueTracker::new)
                    .toList();

            Set<String> retained = retainedColumnsByTable.getOrDefault(table.id(), Set.of());
            List<Map<String, Object>> ownPool = new ArrayList<>(retained.isEmpty() ? 0 : totalTargetRows);
            List<DeferredRowRef> ownDeferred = tp.deferredForeignKeys().isEmpty() ? List.of() : new ArrayList<>();

            // Order generatable columns so RELATIVE_DATE / COMPUTED / CONDITIONAL run after base columns
            List<ColumnDef> orderedCols = orderColumnsForGeneration(table, config);

            // Pre-compute which columns are bound by FKs or polymorphic FKs
            Set<String> fkBoundCols = collectFkColumns(tp, tc);

            // Load any correlated custom lookup CSVs once per table
            List<LoadedLookupGroup> lookupGroups = loadLookupGroups(tc, table, workspaceDir);

            // Pre-plan SCD Type 2 effective-date version chains if configured
            List<Scd2Slot> scd2Plan = buildScd2Plan(tc.getScd2(), table, totalTargetRows, runReferenceTime.toLocalDate(), tableRng);
            Map<Integer, Object> scd2EntityKeys = scd2Plan != null ? new HashMap<>() : Map.of();
            Map<Integer, Map<String, Object>> scd2EntityFks = scd2Plan != null ? new HashMap<>() : Map.of();

            for (int r = 0; r < totalTargetRows; r++) {
                long rowSeed = deriveSeed(tableSeed, r);
                RandomGenerator rowRng = new SplittableRandom(rowSeed);
                TableConfig.ScenarioConfig activeScenario = scenarioByRow.get(r);
                ParentAssignment pinnedParent = r < assignments.size() ? assignments.get(r) : null;
                Scd2Slot scd2Slot = scd2Plan != null ? scd2Plan.get(r) : null;

                Map<String, Object> rowValues = new LinkedHashMap<>();
                Set<String> edgeCols = new HashSet<>();

                // Attempt generation with bounded uniqueness retries
                for (int attempt = 0; attempt <= MAX_UNIQUE_RETRIES; attempt++) {
                    rowValues.clear();
                    edgeCols.clear();
                    RandomGenerator attemptRng = (attempt == 0) ? rowRng : new SplittableRandom(deriveSeed(rowSeed, attempt * 31L + 7));

                    // 1. Apply correlated groups (e.g. US_ADDRESS, PERSON_EMAIL)
                    for (TableConfig.CorrelatedGroupConfig group : tc.getCorrelatedGroups()) {
                        CorrelatedGroupGenerator.populateGroup(group, table, r, attempt, attemptRng, tableFaker, rowValues);
                    }

                    // 1b. Apply correlated custom lookup CSV groups
                    for (LoadedLookupGroup lg : lookupGroups) {
                        lg.populateRow(attemptRng, rowValues);
                    }

                    // 1c. Apply SCD Type 2 version dates, current flag, and shared entity key
                    if (scd2Slot != null) {
                        applyScd2PreFields(tc.getScd2(), table, scd2Slot, scd2EntityKeys, rowValues);
                    }

                    // 2. Populate active (non-deferred, non-self) foreign keys
                    if (scd2Slot != null && !scd2Slot.isFirstVersion() && scd2EntityFks.containsKey(scd2Slot.entityIdx())) {
                        rowValues.putAll(scd2EntityFks.get(scd2Slot.entityIdx()));
                    } else {
                        for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                            populateForeignKey(table, fk, tc, pinnedParent, parentPools, attemptRng, rowValues);
                        }
                    }

                    // 3. Populate polymorphic foreign keys
                    for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                        populatePolymorphicFk(table, pfk, parentPools, attemptRng, rowValues);
                    }

                    // 4. Populate self-referencing FKs (root rows get NULL; later rows pick earlier rows)
                    for (ForeignKeyDef selfFk : tp.selfReferencingForeignKeys()) {
                        populateSelfRefFk(table, selfFk, ownPool, r, attemptRng, rowValues);
                    }

                    // 5. Deferred cyclic FKs start as NULL during insert
                    for (ForeignKeyDef defFk : tp.deferredForeignKeys()) {
                        for (String col : defFk.sourceColumns()) {
                            rowValues.put(col, null);
                        }
                    }

                    // 6. Populate remaining columns in dependency order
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
                        if (gv.edgeCase()) {
                            edgeCols.add(col.name());
                        }
                    }

                    if (allUniqueConstraintsSatisfied(uniqueTrackers, rowValues)) {
                        recordUniqueConstraints(uniqueTrackers, rowValues);
                        break;
                    } else if (attempt == MAX_UNIQUE_RETRIES) {
                        // Deterministic fallback for remaining unique collisions
                        applyUniqueFallback(table, uniqueTrackers, rowValues, r);
                        recordUniqueConstraints(uniqueTrackers, rowValues);
                    }
                }

                if (scd2Slot != null && scd2Slot.isFirstVersion()) {
                    recordScd2EntityState(tc.getScd2(), table, tp, scd2Slot.entityIdx(), rowValues, scd2EntityKeys, scd2EntityFks);
                }

                GeneratedRow genRow = new GeneratedRow(
                        table.id(), r, rowValues,
                        activeScenario != null ? activeScenario.getName() : null
                );
                sink.onRow(genRow);
                acc.recordRow(genRow, edgeCols);
                totalRows++;

                if (!retained.isEmpty() || !tp.selfReferencingForeignKeys().isEmpty()) {
                    Set<String> colsToKeep = new HashSet<>(retained);
                    for (ForeignKeyDef sfk : tp.selfReferencingForeignKeys()) {
                        colsToKeep.addAll(sfk.targetColumns());
                    }
                    ownPool.add(projectColumns(rowValues, colsToKeep));
                }

                if (!tp.deferredForeignKeys().isEmpty()) {
                    Map<String, Object> pkSnapshot = projectColumns(rowValues, Set.copyOf(table.primaryKeyColumns()));
                    ownDeferred.add(new DeferredRowRef(r, pkSnapshot));
                }

                // Register parent rows for cross-table aggregate rollups
                List<ActiveRollup> parentRollups = rollupsByParent.get(table.id());
                if (parentRollups != null && !table.primaryKeyColumns().isEmpty()) {
                    Map<String, Object> pkSnapshot = projectColumns(rowValues, Set.copyOf(table.primaryKeyColumns()));
                    List<Object> pkKey = extractKeyTuple(pkSnapshot, table.primaryKeyColumns());
                    rollupParentPkValues.computeIfAbsent(table.id(), _ -> new LinkedHashMap<>()).put(pkKey, pkSnapshot);
                    Map<String, RollupAccumulator> perCol = rollupStats
                            .computeIfAbsent(table.id(), _ -> new LinkedHashMap<>())
                            .computeIfAbsent(pkKey, _ -> new LinkedHashMap<>());
                    for (ActiveRollup ar : parentRollups) {
                        perCol.computeIfAbsent(ar.targetColumn().name(), _ -> new RollupAccumulator());
                        List<Object> fkTargetTuple = extractKeyTuple(rowValues, ar.childFk().targetColumns());
                        rollupParentPkIndex
                                .computeIfAbsent(table.id(), _ -> new HashMap<>())
                                .put(fkTargetTuple, pkSnapshot);
                    }
                }

                // Accumulate child rows into parent aggregate rollups
                List<ActiveRollup> childRollups = rollupsByChild.get(table.id());
                if (childRollups != null) {
                    for (ActiveRollup ar : childRollups) {
                        List<Object> childFkTuple = extractKeyTuple(rowValues, ar.childFk().sourceColumns());
                        Map<String, Object> parentPkMap = rollupParentPkIndex
                                .getOrDefault(ar.parentTable(), Map.of())
                                .get(childFkTuple);
                        if (parentPkMap == null) continue;
                        List<Object> pkKey = extractKeyTuple(parentPkMap, ar.parentDef().primaryKeyColumns());
                        RollupAccumulator bucket = rollupStats
                                .getOrDefault(ar.parentTable(), Map.of())
                                .getOrDefault(pkKey, Map.of())
                                .get(ar.targetColumn().name());
                        if (bucket != null) {
                            Object childVal = (ar.childColumn() != null) ? lookupCI(rowValues, ar.childColumn()) : null;
                            bucket.accept(childVal);
                        }
                    }
                }
            }

            parentPools.put(table.id(), ownPool);
            if (!ownDeferred.isEmpty()) {
                deferredRowsByTable.put(table.id(), ownDeferred);
            }
            sink.onTableEnd(table, totalTargetRows);
        }

        // Post-insert pass for deferred cyclic FKs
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

        // Post-insert pass for cross-table parent aggregate rollups (SUM / COUNT / MIN / MAX / AVG)
        for (Map.Entry<TableId, List<ActiveRollup>> entry : rollupsByParent.entrySet()) {
            TableId parentId = entry.getKey();
            List<ActiveRollup> parentRollups = entry.getValue();
            Map<List<Object>, Map<String, Object>> pkMapByKey = rollupParentPkValues.getOrDefault(parentId, Map.of());
            Map<List<Object>, Map<String, RollupAccumulator>> statsByPk = rollupStats.getOrDefault(parentId, Map.of());
            QualityReport.Accumulator acc = reportAccumulators.get(parentId);

            for (Map.Entry<List<Object>, Map<String, Object>> pkEntry : pkMapByKey.entrySet()) {
                List<Object> pkKey = pkEntry.getKey();
                Map<String, Object> pkValues = pkEntry.getValue();
                Map<String, RollupAccumulator> colBuckets = statsByPk.getOrDefault(pkKey, Map.of());
                Map<String, Object> rollupUpdates = new LinkedHashMap<>();
                for (ActiveRollup ar : parentRollups) {
                    RollupAccumulator bucket = colBuckets.get(ar.targetColumn().name());
                    if (bucket == null) continue;
                    Object aggVal = bucket.compute(ar.function(), ar.targetColumn());
                    if (aggVal != null || ar.targetColumn().nullable()) {
                        rollupUpdates.put(ar.targetColumn().name(), aggVal);
                    }
                }
                if (!rollupUpdates.isEmpty()) {
                    sink.onDeferredUpdate(parentId, pkValues, rollupUpdates);
                    if (acc != null) acc.incrementDeferredUpdates();
                }
            }
        }

        long durationMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        double rps = (totalRows * 1000.0) / durationMs;
        List<QualityReport.TableQualityStats> tableStats = reportAccumulators.values().stream()
                .map(QualityReport.Accumulator::build)
                .toList();
        List<QualityReport.AssertionResult> assertionResults = evaluateAssertions(config.getAssertions(), tableStats);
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
     * Generates a small in-memory preview for UI instant feedback without running a full 100k dataset.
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

    private ProjectConfig copyForPreview(ProjectConfig src, TableId targetTable, int sampleSize) {
        ProjectConfig copy = configLoader.parseYaml(configLoader.toYaml(src));
        copy.setDefaultRows(Math.min(sampleSize, 25));
        copy.setSubsetTables(List.of(targetTable.qualifiedName()));
        copy.setIncludeChildTables(false);
        for (TableConfig tc : copy.getTables().values()) {
            if (tc.getRows() != null) {
                tc.setRows(Math.min(tc.getRows(), sampleSize));
            }
            if (tc.getMaxPerParent() != null) {
                tc.setMaxPerParent(Math.min(tc.getMaxPerParent(), 3));
            }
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
            TablePlan tp,
            TableConfig tc,
            Map<TableId, List<Map<String, Object>>> parentPools,
            RandomGenerator rng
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
                    // Allocate same expected total rows with 80/20 power-law skew while respecting min per parent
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
                        for (int i = 0; i < count; i++) {
                            list.add(new ParentAssignment(driverFk, parentRow));
                        }
                    }
                }
                return list;
            }
        }
        int rows = Math.max(0, tp.targetRows());
        return Collections.nCopies(rows, null);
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
            TableDef table,
            ForeignKeyDef fk,
            TableConfig tc,
            ParentAssignment pinnedParent,
            Map<TableId, List<Map<String, Object>>> parentPools,
            RandomGenerator rng,
            Map<String, Object> rowValues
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
            Object parentVal = lookupCI(chosenParent, fk.targetColumns().get(i));
            rowValues.put(srcCol, parentVal);
        }
    }

    private List<Map<String, Object>> filterParentPool(
            ForeignKeyDef fk,
            TableConfig tc,
            List<Map<String, Object>> fullPool
    ) {
        if (tc == null || tc.getFilteredForeignKeys().isEmpty() || fullPool.isEmpty()) {
            return fullPool;
        }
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
            TableDef table,
            TableConfig.PolymorphicForeignKeyConfig pfk,
            Map<TableId, List<Map<String, Object>>> parentPools,
            RandomGenerator rng,
            Map<String, Object> rowValues
    ) {
        List<Map.Entry<String, TableConfig.PolymorphicTarget>> available = new ArrayList<>();
        for (Map.Entry<String, TableConfig.PolymorphicTarget> entry : pfk.getTargets().entrySet()) {
            TableId targetId = TableId.parse(entry.getValue().getTable(), table.id().schema());
            List<Map<String, Object>> pool = parentPools.getOrDefault(targetId, List.of());
            if (!pool.isEmpty()) {
                available.add(entry);
            }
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
            TableDef table,
            ForeignKeyDef selfFk,
            List<Map<String, Object>> ownPool,
            int rowIndex,
            RandomGenerator rng,
            Map<String, Object> rowValues
    ) {
        // First 20% (and at least row 0) are roots with NULL parent; remaining rows link to earlier rows
        boolean makeRoot = ownPool.isEmpty() || rowIndex == 0 || rng.nextDouble() < 0.20;
        if (makeRoot && table.isForeignKeyNullable(selfFk)) {
            for (String col : selfFk.sourceColumns()) {
                String canonical = table.findColumn(col).map(ColumnDef::name).orElse(col);
                rowValues.put(canonical, null);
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
            TableDef table,
            ColumnDef col,
            ProjectConfig config,
            TableConfig.ScenarioConfig activeScenario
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
        for (ForeignKeyDef fk : tp.activeForeignKeys()) {
            fk.sourceColumns().forEach(c -> cols.add(c.toUpperCase(Locale.ROOT)));
        }
        for (ForeignKeyDef fk : tp.selfReferencingForeignKeys()) {
            fk.sourceColumns().forEach(c -> cols.add(c.toUpperCase(Locale.ROOT)));
        }
        for (ForeignKeyDef fk : tp.deferredForeignKeys()) {
            fk.sourceColumns().forEach(c -> cols.add(c.toUpperCase(Locale.ROOT)));
        }
        if (tc != null) {
            for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                cols.add(pfk.getDiscriminatorColumn().toUpperCase(Locale.ROOT));
                cols.add(pfk.getTargetColumn().toUpperCase(Locale.ROOT));
            }
        }
        return cols;
    }

    private List<TableConfig.ScenarioConfig> buildScenarioSchedule(
            List<TableConfig.ScenarioConfig> scenarios,
            int totalRows
    ) {
        List<TableConfig.ScenarioConfig> schedule = new ArrayList<>(Collections.nCopies(totalRows, null));
        int cursor = 0;
        for (TableConfig.ScenarioConfig sc : scenarios) {
            for (int i = 0; i < sc.getCount() && cursor < totalRows; i++) {
                schedule.set(cursor++, sc);
            }
        }
        return schedule;
    }

    private boolean allUniqueConstraintsSatisfied(List<UniqueTracker> trackers, Map<String, Object> row) {
        for (UniqueTracker tracker : trackers) {
            if (!tracker.isAvailable(row)) return false;
        }
        return true;
    }

    private void recordUniqueConstraints(List<UniqueTracker> trackers, Map<String, Object> row) {
        for (UniqueTracker tracker : trackers) {
            tracker.record(row);
        }
    }

    private void applyUniqueFallback(
            TableDef table,
            List<UniqueTracker> trackers,
            Map<String, Object> row,
            int rowIndex
    ) {
        for (UniqueTracker tracker : trackers) {
            if (!tracker.isAvailable(row)) {
                String lastColName = tracker.constraint.columns().getLast();
                table.findColumn(lastColName).ifPresent(col -> {
                    String suffix = Integer.toString(rowIndex + 1);
                    if (col.logicalType() == LogicalType.STRING || col.logicalType() == LogicalType.CHAR) {
                        int maxLen = col.effectiveMaxLength(16);
                        String fallback = suffix.length() > maxLen
                                ? suffix.substring(suffix.length() - maxLen)
                                : "0".repeat(Math.max(0, Math.min(maxLen, 8) - suffix.length())) + suffix;
                        row.put(col.name(), fallback);
                    } else if (col.logicalType() == LogicalType.INTEGER) {
                        row.put(col.name(), 1_000_000 + rowIndex);
                    } else if (col.logicalType() == LogicalType.BIGINT) {
                        row.put(col.name(), 1_000_000_000L + rowIndex);
                    }
                });
            }
        }
    }

    private static Map<String, Object> projectColumns(Map<String, Object> row, Set<String> cols) {
        Map<String, Object> projected = new LinkedHashMap<>();
        for (String col : cols) {
            projected.put(col, lookupCI(row, col));
        }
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

    private static List<QualityReport.AssertionResult> evaluateAssertions(
            List<ProjectConfig.AssertionConfig> assertions,
            List<QualityReport.TableQualityStats> tableStats
    ) {
        if (assertions == null || assertions.isEmpty()) return List.of();
        List<QualityReport.AssertionResult> results = new ArrayList<>();
        for (ProjectConfig.AssertionConfig a : assertions) {
            String label = (a.getName() != null && !a.getName().isBlank()) ? a.getName() : "Assertion on " + a.getTable();
            QualityReport.TableQualityStats stats = tableStats.stream()
                    .filter(ts -> a.getTable() != null && (ts.table().equalsIgnoreCase(a.getTable())
                            || ts.table().endsWith("::" + a.getTable())
                            || ts.table().endsWith("." + a.getTable())))
                    .findFirst()
                    .orElse(null);
            if (stats == null) {
                results.add(new QualityReport.AssertionResult(label, String.valueOf(a.getTable()), false, "Table not found in generated run"));
                continue;
            }
            List<String> failures = new ArrayList<>();
            if (a.getMinRows() != null && stats.rowsGenerated() < a.getMinRows()) {
                failures.add("rows=" + stats.rowsGenerated() + " < minRows=" + a.getMinRows());
            }
            if (a.getMaxRows() != null && stats.rowsGenerated() > a.getMaxRows()) {
                failures.add("rows=" + stats.rowsGenerated() + " > maxRows=" + a.getMaxRows());
            }
            if (a.getColumn() != null && !a.getColumn().isBlank()) {
                QualityReport.ColumnQualityStats col = stats.columns().stream()
                        .filter(c -> c.column().equalsIgnoreCase(a.getColumn()))
                        .findFirst()
                        .orElse(null);
                if (col == null) {
                    failures.add("column '" + a.getColumn() + "' not found");
                } else {
                    if (a.getMaxNullRate() != null && col.nullRate() > a.getMaxNullRate()) {
                        failures.add(a.getColumn() + " nullRate=" + col.nullRate() + " > maxNullRate=" + a.getMaxNullRate());
                    }
                    if (a.getMinDistinct() != null && col.distinctCount() < a.getMinDistinct()) {
                        failures.add(a.getColumn() + " distinct=" + col.distinctCount() + " < minDistinct=" + a.getMinDistinct());
                    }
                }
            }
            if (failures.isEmpty()) {
                results.add(new QualityReport.AssertionResult(label, stats.table(), true,
                        "Passed (" + stats.rowsGenerated() + " rows)"));
            } else {
                results.add(new QualityReport.AssertionResult(label, stats.table(), false, String.join("; ", failures)));
            }
        }
        return List.copyOf(results);
    }

    private record ParentAssignment(ForeignKeyDef fk, Map<String, Object> parentRow) {}

    private record DeferredRowRef(int rowIndex, Map<String, Object> pkValues) {}

    private record ActiveRollup(
            TableId parentTable,
            TableDef parentDef,
            ColumnDef targetColumn,
            TableId childTable,
            String childColumn,
            String function,
            ForeignKeyDef childFk
    ) {}

    private List<ActiveRollup> resolveActiveRollups(GenerationPlan plan, ProjectConfig config) {
        Map<TableId, TablePlan> planByTable = new LinkedHashMap<>();
        for (TablePlan tp : plan.insertOrder()) {
            planByTable.put(tp.table().id(), tp);
        }
        List<ActiveRollup> resolved = new ArrayList<>();
        for (TablePlan parentPlan : plan.insertOrder()) {
            TableDef parentDef = parentPlan.table();
            TableConfig tc = config.findTableConfig(parentDef.id()).orElse(null);
            if (tc == null || tc.getRollups().isEmpty()) continue;

            for (TableConfig.RollupRuleConfig r : tc.getRollups()) {
                if (r.getTargetColumn() == null || r.getChildTable() == null) continue;
                ColumnDef targetCol = parentDef.findColumn(r.getTargetColumn()).orElse(null);
                if (targetCol == null) continue;

                // Resolve child table from plan
                TablePlan childPlan = planByTable.values().stream()
                        .filter(tp -> tp.table().id().qualifiedName().equalsIgnoreCase(r.getChildTable())
                                || tp.table().id().sqlName().equalsIgnoreCase(r.getChildTable())
                                || tp.table().id().name().equalsIgnoreCase(r.getChildTable()))
                        .findFirst()
                        .orElse(null);
                if (childPlan == null) continue;

                // Find direct FK on child table pointing to this parent table
                ForeignKeyDef fk = childPlan.table().foreignKeys().stream()
                        .filter(f -> f.targetTable().equals(parentDef.id()))
                        .filter(f -> r.getChildFkColumns() == null || r.getChildFkColumns().isEmpty()
                                || matchesColumns(f.sourceColumns(), r.getChildFkColumns()))
                        .findFirst()
                        .orElse(null);
                // Fallback for grandchild / composite-FK rollups (e.g. PROJECTS <- PROJECT_ASSIGNMENTS <- PROJECT_EXPENSES)
                if (fk == null && r.getChildFkColumns() != null && !r.getChildFkColumns().isEmpty()
                        && r.getChildFkColumns().size() == parentDef.primaryKeyColumns().size()) {
                    List<String> resolvedChildCols = new ArrayList<>();
                    for (String colName : r.getChildFkColumns()) {
                        childPlan.table().findColumn(colName).ifPresent(c -> resolvedChildCols.add(c.name()));
                    }
                    if (resolvedChildCols.size() == parentDef.primaryKeyColumns().size()) {
                        fk = new ForeignKeyDef(
                                "ROLLUP_" + childPlan.table().id().name() + "_TO_" + parentDef.id().name(),
                                childPlan.table().id(),
                                resolvedChildCols,
                                parentDef.id(),
                                parentDef.primaryKeyColumns(),
                                true
                        );
                    }
                }
                if (fk == null) continue;

                String fn = r.getFunction().trim().toUpperCase(Locale.ROOT);
                resolved.add(new ActiveRollup(
                        parentDef.id(), parentDef, targetCol, childPlan.table().id(),
                        r.getChildColumn(), fn, fk
                ));
            }
        }
        return resolved;
    }

    private record Scd2Slot(
            int entityIdx,
            boolean isFirstVersion,
            LocalDate effectiveDate,
            LocalDate expirationDate,
            boolean isCurrent
    ) {}

    private static List<Scd2Slot> buildScd2Plan(
            TableConfig.Scd2Config scd2,
            TableDef table,
            int totalRows,
            LocalDate refDate,
            RandomGenerator rng
    ) {
        if (scd2 == null || totalRows <= 0) return null;
        if (scd2.getEffectiveDateColumn() == null || table.findColumn(scd2.getEffectiveDateColumn()).isEmpty()) return null;
        if (scd2.getExpirationDateColumn() == null || table.findColumn(scd2.getExpirationDateColumn()).isEmpty()) return null;

        LocalDate earliestStart = DynamicDateParser.parseDate(scd2.getStartDate(), refDate);
        LocalDate openEnd = DynamicDateParser.parseDate(scd2.getOpenEndDate(), refDate);
        int minV = scd2.getMinVersions();
        int maxV = scd2.getMaxVersions();

        List<Scd2Slot> plan = new ArrayList<>(totalRows);
        int entityIdx = 0;
        int remaining = totalRows;
        while (remaining > 0) {
            int versions = (minV == maxV) ? minV : rng.nextInt(minV, maxV + 1);
            versions = Math.min(versions, remaining);
            long minWindowDays = Math.max(30L, versions * 25L);
            LocalDate latestStart = refDate.minusDays(minWindowDays);
            LocalDate start = earliestStart.isBefore(latestStart)
                    ? earliestStart.plusDays(rng.nextLong(Math.max(1L, java.time.temporal.ChronoUnit.DAYS.between(earliestStart, latestStart) + 1L)))
                    : latestStart;

            LocalDate curEff = start;
            for (int v = 0; v < versions; v++) {
                boolean current = (v == versions - 1);
                LocalDate curExp;
                if (current) {
                    curExp = openEnd;
                } else {
                    long maxStep = Math.max(5L, java.time.temporal.ChronoUnit.DAYS.between(curEff, refDate.minusDays((versions - 1 - v) * 2L)));
                    long dur = maxStep <= 10L ? Math.max(1L, maxStep) : rng.nextLong(10L, Math.min(120L, maxStep) + 1L);
                    curExp = curEff.plusDays(dur);
                }
                plan.add(new Scd2Slot(entityIdx, v == 0, curEff, curExp, current));
                curEff = curExp.plusDays(1);
            }
            entityIdx++;
            remaining -= versions;
        }
        return plan;
    }

    private static void applyScd2PreFields(
            TableConfig.Scd2Config scd2,
            TableDef table,
            Scd2Slot slot,
            Map<Integer, Object> entityKeys,
            Map<String, Object> rowValues
    ) {
        table.findColumn(scd2.getEffectiveDateColumn()).ifPresent(c ->
                rowValues.put(c.name(), toDateOrTimestamp(slot.effectiveDate(), c, LocalTime.MIN)));
        table.findColumn(scd2.getExpirationDateColumn()).ifPresent(c ->
                rowValues.put(c.name(), toDateOrTimestamp(slot.expirationDate(), c, LocalTime.of(23, 59, 59))));
        if (scd2.getCurrentFlagColumn() != null && !scd2.getCurrentFlagColumn().isBlank()) {
            table.findColumn(scd2.getCurrentFlagColumn()).ifPresent(c -> {
                Object flagVal = switch (c.logicalType()) {
                    case BOOLEAN -> slot.isCurrent();
                    case INTEGER -> slot.isCurrent() ? 1 : 0;
                    case BIGINT -> slot.isCurrent() ? 1L : 0L;
                    default -> slot.isCurrent() ? scd2.getCurrentFlagTrue() : scd2.getCurrentFlagFalse();
                };
                rowValues.put(c.name(), flagVal);
            });
        }
        if (!slot.isFirstVersion() && scd2.getEntityKeyColumn() != null && entityKeys.containsKey(slot.entityIdx())) {
            table.findColumn(scd2.getEntityKeyColumn()).ifPresent(c ->
                    rowValues.put(c.name(), entityKeys.get(slot.entityIdx())));
        }
    }

    private static void recordScd2EntityState(
            TableConfig.Scd2Config scd2,
            TableDef table,
            TablePlan tp,
            int entityIdx,
            Map<String, Object> rowValues,
            Map<Integer, Object> entityKeys,
            Map<Integer, Map<String, Object>> entityFks
    ) {
        if (scd2.getEntityKeyColumn() != null && !scd2.getEntityKeyColumn().isBlank()) {
            table.findColumn(scd2.getEntityKeyColumn()).ifPresent(c -> {
                if (rowValues.containsKey(c.name())) {
                    entityKeys.put(entityIdx, rowValues.get(c.name()));
                }
            });
        }
        if (!tp.activeForeignKeys().isEmpty()) {
            Map<String, Object> fkSnap = new LinkedHashMap<>();
            for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                for (String srcCol : fk.sourceColumns()) {
                    table.findColumn(srcCol).ifPresent(c -> {
                        if (rowValues.containsKey(c.name())) {
                            fkSnap.put(c.name(), rowValues.get(c.name()));
                        }
                    });
                }
            }
            if (!fkSnap.isEmpty()) entityFks.put(entityIdx, fkSnap);
        }
    }

    private static Object toDateOrTimestamp(LocalDate date, ColumnDef col, LocalTime time) {
        return col.logicalType() == LogicalType.TIMESTAMP ? LocalDateTime.of(date, time) : date;
    }

    private static final class LoadedLookupGroup {
        private final List<Map<String, Object>> coercedRows;
        private final double[] cumulativeWeights;
        private final double totalWeight;

        LoadedLookupGroup(List<Map<String, Object>> coercedRows, double[] cumulativeWeights, double totalWeight) {
            this.coercedRows = coercedRows;
            this.cumulativeWeights = cumulativeWeights;
            this.totalWeight = totalWeight;
        }

        void populateRow(RandomGenerator rng, Map<String, Object> rowValues) {
            if (coercedRows.isEmpty()) return;
            int idx;
            if (cumulativeWeights != null && totalWeight > 0) {
                double roll = rng.nextDouble() * totalWeight;
                int pos = Arrays.binarySearch(cumulativeWeights, roll);
                idx = pos >= 0 ? pos : Math.min(coercedRows.size() - 1, -pos - 1);
            } else {
                idx = rng.nextInt(coercedRows.size());
            }
            rowValues.putAll(coercedRows.get(idx));
        }
    }

    private static List<LoadedLookupGroup> loadLookupGroups(TableConfig tc, TableDef table, Path workspaceDir) throws IOException {
        if (tc.getLookupGroups() == null || tc.getLookupGroups().isEmpty()) return List.of();
        List<LoadedLookupGroup> out = new ArrayList<>();
        for (TableConfig.LookupGroupConfig lg : tc.getLookupGroups()) {
            if (lg.getCsvFile() == null || lg.getCsvFile().isBlank() || lg.getColumnMapping().isEmpty()) continue;
            Path csvPath = (workspaceDir != null) ? workspaceDir.resolve(lg.getCsvFile()) : Path.of(lg.getCsvFile());
            if (!java.nio.file.Files.isRegularFile(csvPath)) continue;
            List<Map<String, String>> rawRows = SeedFileLoader.loadRawCsv(csvPath);
            if (rawRows.isEmpty()) continue;

            List<Map<String, Object>> coercedRows = new ArrayList<>(rawRows.size());
            double[] cumWeights = (lg.getWeightColumn() != null && !lg.getWeightColumn().isBlank())
                    ? new double[rawRows.size()] : null;
            double running = 0.0;

            for (int i = 0; i < rawRows.size(); i++) {
                Map<String, String> raw = rawRows.get(i);
                Map<String, Object> mapped = new LinkedHashMap<>();
                for (Map.Entry<String, String> e : lg.getColumnMapping().entrySet()) {
                    ColumnDef cd = table.findColumn(e.getKey()).orElse(null);
                    if (cd == null) continue;
                    String cell = lookupStringCI(raw, e.getValue());
                    Object coerced = SeedFileLoader.coerce(cell, cd.logicalType());
                    if (coerced instanceof String s && cd.length() != null && cd.length() > 0 && s.length() > cd.length()) {
                        coerced = s.substring(0, cd.length());
                    }
                    mapped.put(cd.name(), coerced);
                }
                coercedRows.add(mapped);
                if (cumWeights != null) {
                    String wRaw = lookupStringCI(raw, lg.getWeightColumn());
                    double w = 1.0;
                    try {
                        if (wRaw != null && !wRaw.isBlank()) w = Math.max(0.01, Double.parseDouble(wRaw.trim()));
                    } catch (NumberFormatException ignored) {}
                    running += w;
                    cumWeights[i] = running;
                }
            }
            out.add(new LoadedLookupGroup(coercedRows, cumWeights, running));
        }
        return out;
    }

    private static String lookupStringCI(Map<String, String> map, String key) {
        if (map.containsKey(key)) return map.get(key);
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return null;
    }

    private static LocalDateTime resolveReferenceDateTime(ProjectConfig config) {
        LocalDateTime now = LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        if (config.getReferenceDate() != null && !config.getReferenceDate().isBlank()) {
            return DynamicDateParser.parseDateTime(config.getReferenceDate(), now, java.time.LocalTime.NOON);
        }
        return now;
    }

    private static List<Object> extractKeyTuple(Map<String, Object> row, List<String> cols) {
        List<Object> tuple = new ArrayList<>(cols.size());
        for (String c : cols) {
            tuple.add(lookupCI(row, c));
        }
        return tuple;
    }

    private static final class RollupAccumulator {
        long count = 0;
        BigDecimal sum = BigDecimal.ZERO;
        BigDecimal min = null;
        BigDecimal max = null;

        void accept(Object rawVal) {
            count++;
            if (rawVal == null) return;
            BigDecimal num = toBigDecimal(rawVal);
            if (num == null) return;
            sum = sum.add(num);
            if (min == null || num.compareTo(min) < 0) min = num;
            if (max == null || num.compareTo(max) > 0) max = num;
        }

        Object compute(String function, ColumnDef targetCol) {
            BigDecimal result = switch (function) {
                case "COUNT" -> BigDecimal.valueOf(count);
                case "SUM" -> sum;
                case "MIN" -> min != null ? min : BigDecimal.ZERO;
                case "MAX" -> max != null ? max : BigDecimal.ZERO;
                case "AVG" -> count > 0
                        ? sum.divide(BigDecimal.valueOf(count), targetCol.scale() != null ? targetCol.scale() : 2, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO;
                default -> sum;
            };
            return switch (targetCol.logicalType()) {
                case INTEGER -> result.setScale(0, RoundingMode.HALF_UP).intValue();
                case BIGINT -> result.setScale(0, RoundingMode.HALF_UP).longValue();
                case DOUBLE -> result.doubleValue();
                case DECIMAL -> result.setScale(targetCol.scale() != null ? targetCol.scale() : 2, RoundingMode.HALF_UP);
                default -> result.toPlainString();
            };
        }

        private static BigDecimal toBigDecimal(Object val) {
            if (val instanceof BigDecimal bd) return bd;
            if (val instanceof Integer i) return BigDecimal.valueOf(i);
            if (val instanceof Long l) return BigDecimal.valueOf(l);
            if (val instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
            try {
                return new BigDecimal(val.toString().trim());
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private static final class UniqueTracker {
        final UniqueConstraintDef constraint;
        final Set<List<Object>> seen = new HashSet<>();

        UniqueTracker(UniqueConstraintDef constraint) {
            this.constraint = constraint;
        }

        boolean isAvailable(Map<String, Object> row) {
            List<Object> key = extractKey(row);
            if (!constraint.primaryKey() && key.stream().allMatch(Objects::isNull)) {
                return true; // SQL UNIQUE allows multiple NULLs
            }
            return !seen.contains(key);
        }

        void record(Map<String, Object> row) {
            List<Object> key = extractKey(row);
            if (constraint.primaryKey() || key.stream().anyMatch(Objects::nonNull)) {
                seen.add(key);
            }
        }

        private List<Object> extractKey(Map<String, Object> row) {
            List<Object> tuple = new ArrayList<>(constraint.columns().size());
            for (String col : constraint.columns()) {
                tuple.add(lookupCI(row, col));
            }
            return tuple;
        }
    }
}
