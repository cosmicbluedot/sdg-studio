package dev.sdg.core.generator;

import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.LifecycleChainConfig;
import dev.sdg.core.config.LinkedColumnsConfig;
import dev.sdg.core.config.NonOverlappingRangeConfig;
import dev.sdg.core.config.ParentCardinalityRuleConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.RowInvariantConfig;
import dev.sdg.core.config.ScopedForeignKeyConfig;
import dev.sdg.core.config.SeasonalPatternConfig;
import dev.sdg.core.config.SiblingSplitConfig;
import dev.sdg.core.config.StateMachineConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.config.TimeSeriesDriftConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InvariantAndPipelineBehaviorTest {

    // -------------------------------------------------------------------------
    // InvariantEvaluator, RollupTracker, TimeSeriesDriftTracker
    // -------------------------------------------------------------------------

    @Test
    void reportsViolationsAcrossAllBusinessInvariantTypesAndExhaustedRowInvariants() {
        ParentChildFixture fx = buildParentChildFixture();
        ProjectConfig cfg = new ProjectConfig();
        cfg.setInvariants(buildViolatingBusinessInvariants());

        InvariantEvaluator eval = new InvariantEvaluator(fx.plan, cfg);
        Map<String, Object> p1 = Map.of("id", 1, "tenant_id", 10, "total", new BigDecimal("50.00"));
        Map<String, Object> p2 = Map.of("id", 2, "tenant_id", 20, "total", new BigDecimal("50.00"));
        eval.recordRow(fx.parent, p1, ParentContext.EMPTY);
        eval.recordRow(fx.parent, p2, ParentContext.EMPTY);
        eval.recordDeferredUpdate(fx.parentId, Map.of("id", 1), Map.of("total", new BigDecimal("99.00")));

        ParentContext p1Ctx = ParentContext.builder().drivingParent(p1).registerFkParent(fx.fk, p1).build();
        ParentContext p2Ctx = ParentContext.builder().drivingParent(p2).registerFkParent(fx.fk, p2).build();

        eval.recordRow(fx.child, Map.of("id", 1, "parent_id", 1, "tenant_id", 99, "seq", 1, "state", "BAD_START",
                "evt_dt", LocalDate.of(2025, 5, 10), "end_dt", LocalDate.of(2025, 5, 5), "amt", new BigDecimal("10.00"),
                "arc1", "A", "arc2", "B"), p1Ctx);
        eval.recordRow(fx.child, Map.of("id", 2, "parent_id", 2, "tenant_id", 20, "seq", 1, "state", "INIT",
                "evt_dt", LocalDate.of(2025, 5, 10), "end_dt", LocalDate.of(2025, 5, 20), "amt", new BigDecimal("10.00")), p2Ctx);
        eval.recordRow(fx.child, Map.of("id", 3, "parent_id", 2, "tenant_id", 20, "seq", 2, "state", "DONE",
                "evt_dt", LocalDate.of(2025, 5, 5), "end_dt", LocalDate.of(2025, 5, 15), "amt", new BigDecimal("10.00")), p2Ctx);
        eval.recordRowInvariantExhausted(fx.childId, "custom_row_inv");

        assertThat(eval.evaluate()).hasSize(10).allSatisfy(r -> assertThat(r.passed()).isFalse());
    }

    @Test
    void computesLogicalFkRollupsForAvgMinMaxFirstLastIncludingEmptyParents() {
        ParentChildFixture fx = buildParentChildFixture();
        ProjectConfig cfg = new ProjectConfig();
        TableConfig pTc = new TableConfig();

        TableConfig.RollupRuleConfig rAvg = new TableConfig.RollupRuleConfig("avg_v", "CHILD", "amt", "AVG");
        TableConfig.RollupRuleConfig rMin = new TableConfig.RollupRuleConfig("min_v", "CHILD", "amt", "MIN");
        TableConfig.RollupRuleConfig rMax = new TableConfig.RollupRuleConfig("max_v", "CHILD", "amt", "MAX");
        TableConfig.RollupRuleConfig rFirst = new TableConfig.RollupRuleConfig("first_st", "CHILD", "state", "FIRST");
        rFirst.setOrderByColumn("seq");
        TableConfig.RollupRuleConfig rLast = new TableConfig.RollupRuleConfig("last_st", "CHILD", "state", "LAST");
        rLast.setOrderByColumn("seq");
        for (TableConfig.RollupRuleConfig r : List.of(rAvg, rMin, rMax, rFirst, rLast)) {
            r.setChildFkColumns(List.of("parent_id"));
        }
        pTc.setRollups(List.of(rAvg, rMin, rMax, rFirst, rLast));
        cfg.getTables().put("APP.PARENT", pTc);

        // Child table without physical FK exercises logical FK resolution via childFkColumns
        TableDef logicalChild = new TableDef(fx.childId, fx.child.columns(), fx.child.primaryKeyColumns(), List.of(), List.of(), List.of());
        GenerationPlan logicalPlan = new GenerationPlan(
                List.of(fx.parentTp, new TablePlan(logicalChild, TableMode.GENERATE, 2, List.of(), List.of(), List.of())),
                List.of(fx.childId, fx.parentId), List.of()
        );

        InvariantEvaluator eval = new InvariantEvaluator(logicalPlan, cfg);
        RollupTracker tracker = new RollupTracker(logicalPlan, cfg, new HashMap<>());
        Map<String, Object> p1 = Map.of("id", 1, "tenant_id", 10, "total", new BigDecimal("50.00"));
        Map<String, Object> p2 = Map.of("id", 2, "tenant_id", 20, "total", new BigDecimal("50.00"));
        tracker.recordRow(fx.parent, p1);
        tracker.recordRow(fx.parent, p2); // 0 children -> exercises empty MIN/MAX/AVG/FIRST/LAST
        tracker.recordRow(logicalChild, Map.of("id", 1, "parent_id", 1, "seq", 2, "state", "DONE", "amt", 30));
        tracker.recordRow(logicalChild, Map.of("id", 2, "parent_id", 1, "seq", 1, "state", "INIT", "amt", 10L));

        List<Map<String, Object>> capturedUpdates = new ArrayList<>();
        RowSink captureSink = new RowSink() {
            @Override public void onRow(GeneratedRow row) {}
            @Override public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> updates) {
                capturedUpdates.add(new LinkedHashMap<>(updates));
            }
        };
        tracker.emitDeferredUpdates(captureSink, Map.of(), eval);

        assertThat(capturedUpdates).hasSize(2);
        assertThat(capturedUpdates.getFirst())
                .containsEntry("avg_v", 20.0)
                .containsEntry("min_v", 10)
                .containsEntry("max_v", 30L)
                .containsEntry("first_st", "INIT")
                .containsEntry("last_st", "DONE");
        assertThat(capturedUpdates.get(1)).containsEntry("min_v", 0);
    }

    @Test
    void tracksTimeSeriesDriftWithExpressionFallbackPartitionsAndReflection() {
        ParentChildFixture fx = buildParentChildFixture();
        Map<String, Object> p1 = Map.of("id", 1, "tenant_id", 10, "total", new BigDecimal("50.00"));
        ParentContext p1Ctx = ParentContext.builder().drivingParent(p1).registerFkParent(fx.fk, p1).build();

        TimeSeriesDriftConfig dInt = new TimeSeriesDriftConfig();
        dInt.setColumn("seq");
        dInt.setPartitionBy("state");
        dInt.setInitialExpression("1 / 0"); // runtime exception falls back cleanly to initialValue
        dInt.setInitialValue(10.0);
        dInt.setMin(1.0);
        dInt.setMax(50.0);

        TimeSeriesDriftConfig dGlobal = new TimeSeriesDriftConfig();
        dGlobal.setColumn("amt");
        dGlobal.setPartitionBy("parent.tenant_id");

        TimeSeriesDriftTracker tsTracker = TimeSeriesDriftTracker.create(fx.child, List.of(dInt, dGlobal), new ProjectConfig(), null);
        SplittableRandom rng = new SplittableRandom(31L);

        Map<String, Object> rowA = new LinkedHashMap<>();
        rowA.put("state", "OPEN");
        tsTracker.commit(tsTracker.previewForRow(rowA, p1Ctx, rng));

        Map<String, Object> rowB = new LinkedHashMap<>();
        rowB.put("state", "OPEN");
        tsTracker.commit(tsTracker.previewForRow(rowB, p1Ctx, rng));

        assertThat(rowA.get("seq")).isInstanceOf(Integer.class);
        assertThat(rowB.get("amt")).isInstanceOf(BigDecimal.class);
        assertThat(TimeSeriesDriftTracker.reflect(120.0, 0.0, 100.0)).isBetween(0.0, 100.0);
    }

    // -------------------------------------------------------------------------
    // SyntheticDataGenerator: standalone splits, ZIPF, previewTable, cancellation
    // -------------------------------------------------------------------------

    @Test
    void generatesStandaloneSiblingSplitsAndZipfChildDistribution() throws Exception {
        SchemaModel schema = buildShopSchema();
        TableId cId = TableId.of("SHOP", "ALLOCATION");
        SyntheticDataGenerator generator = new SyntheticDataGenerator();

        TableConfig pTc = new TableConfig();
        pTc.setRows(4);

        // 1. Standalone table with siblingSplits (no minPerParent/maxPerParent)
        TableConfig cTc = new TableConfig();
        cTc.setRows(12);
        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setName("pct100");
        split.setColumn("share_amt");
        split.setTargetTotal(new BigDecimal("100.00"));
        cTc.setSiblingSplits(List.of(split));

        ProjectConfig splitCfg = new ProjectConfig();
        splitCfg.getTables().put("SHOP.CUSTOMER", pTc);
        splitCfg.getTables().put("SHOP.ALLOCATION", cTc);

        QualityReport qr = generator.generate(schema, splitCfg, new RowSink.InMemory());
        assertThat(qr.totalRowsGenerated()).isEqualTo(16);

        // 2. ZIPF fkDistribution with minPerParent / maxPerParent
        TableConfig zipfTc = new TableConfig();
        zipfTc.setParentTable("SHOP.CUSTOMER");
        zipfTc.setMinPerParent(1);
        zipfTc.setMaxPerParent(5);
        zipfTc.setFkDistribution("ZIPF");

        ProjectConfig zipfCfg = new ProjectConfig();
        zipfCfg.getTables().put("SHOP.CUSTOMER", pTc);
        zipfCfg.getTables().put("SHOP.ALLOCATION", zipfTc);

        RowSink.InMemory zipfSink = new RowSink.InMemory();
        generator.generate(schema, zipfCfg, zipfSink);
        assertThat(zipfSink.rowsFor(cId)).hasSizeGreaterThanOrEqualTo(4);
    }

    @Test
    void previewsTableWithStateMachineScenariosCardinalityRulesAndLifecycleCapping() throws Exception {
        SchemaModel schema = buildShopSchema();
        TableId cId = TableId.of("SHOP", "ALLOCATION");
        SyntheticDataGenerator generator = new SyntheticDataGenerator();

        TableConfig pTc = new TableConfig();
        pTc.setRows(4);

        // previewTable with scenarios, parentCardinalityRules, and stateMachine
        TableConfig previewTc = new TableConfig();
        previewTc.setRows(100);
        previewTc.setMaxPerParent(10);
        TableConfig.ScenarioConfig sc = new TableConfig.ScenarioConfig();
        sc.setName("edge");
        sc.setCount(20);
        previewTc.setScenarios(List.of(sc));

        StateMachineConfig sm = new StateMachineConfig();
        sm.setStateColumn("status");
        sm.setDateColumn("evt_date");
        sm.setInitialState("NEW");
        sm.setMaxTransitions(12);
        sm.setStates(List.of(
                StateMachineConfig.StateConfig.of("NEW", false, 0, 2, List.of(StateMachineConfig.TransitionConfig.of("DONE", 10))),
                StateMachineConfig.StateConfig.of("DONE", true, 1, 3, List.of())
        ));
        previewTc.setParentCardinalityRules(List.of(ParentCardinalityRuleConfig.of("pcr", "#parent['id'] > 0", 1, 8)));
        previewTc.setStateMachine(sm);

        ProjectConfig previewCfg = new ProjectConfig();
        previewCfg.getTables().put("SHOP.CUSTOMER", pTc);
        previewCfg.getTables().put("SHOP.ALLOCATION", previewTc);

        List<GeneratedRow> previewRows = generator.previewTable(schema, previewCfg, cId, 8, null);
        assertThat(previewRows).isNotEmpty().hasSizeLessThanOrEqualTo(8);

        // previewTable with lifecycleChain step maxCount capping
        TableConfig lcPreviewTc = new TableConfig();
        LifecycleChainConfig lcPrev = new LifecycleChainConfig();
        lcPrev.setDateColumn("evt_date");
        lcPrev.setSteps(List.of(LifecycleChainConfig.LifecycleStepConfig.of("created", 1, 10)));
        lcPreviewTc.setLifecycleChain(lcPrev);

        ProjectConfig lcPreviewCfg = new ProjectConfig();
        lcPreviewCfg.getTables().put("SHOP.CUSTOMER", pTc);
        lcPreviewCfg.getTables().put("SHOP.ALLOCATION", lcPreviewTc);
        assertThat(generator.previewTable(schema, lcPreviewCfg, cId, 8, null)).isNotEmpty();
    }

    @Test
    void abortsGenerationWithRunCancelledExceptionWhenCancelled() {
        SchemaModel schema = buildShopSchema();
        ProjectConfig cfg = new ProjectConfig();
        TableConfig pTc = new TableConfig();
        pTc.setRows(4);
        cfg.getTables().put("SHOP.CUSTOMER", pTc);

        SyntheticDataGenerator generator = new SyntheticDataGenerator();
        assertThatThrownBy(() -> generator.generate(schema, cfg, new RowSink.InMemory(), null, ExistingKeyProvider.EMPTY, () -> true))
                .isInstanceOf(RunCancelledException.class);
    }

    // -------------------------------------------------------------------------
    // End-to-end copula temporal marginals, scoped FKs, partitions, and SCD2 FK sharing
    // -------------------------------------------------------------------------

    @Test
    void correlatesTemporalMarginalsWithParentCdfScenarioOverridesScopedFksAndNonFkPartitions() throws Exception {
        TableDef acct = buildFinAccountTable();
        TableDef events = buildFinEventsTable(acct.id());
        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(acct, events));

        ColumnRuleConfig tenantRule = new ColumnRuleConfig();
        tenantRule.setType(GeneratorType.CODE_SET);
        tenantRule.setValues(List.of(new ColumnRuleConfig.WeightedValue("T1", 50), new ColumnRuleConfig.WeightedValue("T2", 50)));

        ProjectConfig cfg = new ProjectConfig();
        TableConfig acctTc = new TableConfig();
        acctTc.setRows(6);
        acctTc.getColumns().put("tenant_code", tenantRule); // AUTO credit_score exercises empirical parent CDF fallback
        cfg.getTables().put("FIN.ACCOUNT", acctTc);
        cfg.getTables().put("FIN.EVENTS", buildCorrelatedEventsTableConfig(tenantRule));

        RowSink.InMemory sink = new RowSink.InMemory();
        QualityReport qr = new SyntheticDataGenerator().generate(schema, cfg, sink);

        assertThat(sink.rowsFor(events.id())).hasSize(10);
        assertThat(sink.rowsFor(events.id()).getFirst().values().get("big_metric")).isEqualTo(777L);
        assertThat(sink.rowsFor(events.id()).getFirst().values().get("seas_ts")).isInstanceOf(LocalDateTime.class);
        assertThat(qr.allAssertionsPassed()).isFalse(); // always_false rowInvariant exhaustion
    }

    @Test
    void sharesForeignKeyAcrossScd2VersionsWithBooleanCurrentFlag() throws Exception {
        TableDef acct = buildFinAccountTable();
        TableId histId = TableId.of("FIN", "ACCT_HISTORY");
        TableDef history = new TableDef(
                histId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("acct_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("entity_code", LogicalType.STRING).length(16).nullable(false).build(),
                        ColumnDef.builder("eff_ts", LogicalType.TIMESTAMP).nullable(false).build(),
                        ColumnDef.builder("exp_ts", LogicalType.TIMESTAMP).nullable(false).build(),
                        ColumnDef.builder("is_current", LogicalType.BOOLEAN).nullable(false).build()
                ),
                List.of("id"), List.of(),
                List.of(new ForeignKeyDef("FK_HIST_ACCT", histId, List.of("acct_id"), acct.id(), List.of("id"), false)),
                List.of()
        );
        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(acct, history));

        ProjectConfig cfg = new ProjectConfig();
        TableConfig acctTc = new TableConfig();
        acctTc.setRows(6);
        cfg.getTables().put("FIN.ACCOUNT", acctTc);

        TableConfig histTc = new TableConfig();
        histTc.setRows(6);
        TableConfig.Scd2Config scd2 = new TableConfig.Scd2Config();
        scd2.setEntityKeyColumn("entity_code");
        scd2.setEffectiveDateColumn("eff_ts");
        scd2.setExpirationDateColumn("exp_ts");
        scd2.setCurrentFlagColumn("is_current");
        scd2.setMinVersions(2);
        scd2.setMaxVersions(2);
        histTc.setScd2(scd2);
        cfg.getTables().put("FIN.ACCT_HISTORY", histTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        new SyntheticDataGenerator().generate(schema, cfg, sink);

        assertThat(sink.rowsFor(histId)).hasSize(6);
        assertThat(sink.rowsFor(histId).get(0).values().get("acct_id"))
                .isEqualTo(sink.rowsFor(histId).get(1).values().get("acct_id"));
        assertThat(sink.rowsFor(histId).get(0).values().get("is_current")).isEqualTo(false);
        assertThat(sink.rowsFor(histId).get(1).values().get("is_current")).isEqualTo(true);
    }

    // -------------------------------------------------------------------------
    // Shared fixtures
    // -------------------------------------------------------------------------

    private static List<BusinessInvariantConfig> buildViolatingBusinessInvariants() {
        BusinessInvariantConfig invMissing = new BusinessInvariantConfig();
        invMissing.setTable("NO_TABLE");

        BusinessInvariantConfig invCardMissingChild = new BusinessInvariantConfig();
        invCardMissingChild.setType(BusinessInvariantConfig.InvariantType.PARENT_CHILD_CARDINALITY);
        invCardMissingChild.setTable("PARENT");
        invCardMissingChild.setChildTable("NO_CHILD");

        BusinessInvariantConfig invRow = new BusinessInvariantConfig();
        invRow.setType(BusinessInvariantConfig.InvariantType.ROW_PREDICATE);
        invRow.setTable("CHILD");
        invRow.setWhen("#row['id'] > 0");
        invRow.setExpression("#row['amt'] > 100");

        BusinessInvariantConfig invLifecycle = new BusinessInvariantConfig();
        invLifecycle.setType(BusinessInvariantConfig.InvariantType.LIFECYCLE_ORDER);
        invLifecycle.setTable("CHILD");
        invLifecycle.setOrderByColumn("seq");
        invLifecycle.setMonotonicDateColumn("evt_dt");
        invLifecycle.setFirstMatchExpression("#row['state'] == 'INIT'");
        invLifecycle.setLastMatchExpression("#row['state'] == 'DONE'");

        BusinessInvariantConfig invSum = new BusinessInvariantConfig();
        invSum.setType(BusinessInvariantConfig.InvariantType.SIBLING_SUM);
        invSum.setTable("CHILD");
        invSum.setSumColumn("amt");
        invSum.setWhen("#row['id'] > 0");
        invSum.setExpectedTotalExpression("#parent['total']");

        BusinessInvariantConfig invXor = new BusinessInvariantConfig();
        invXor.setType(BusinessInvariantConfig.InvariantType.EXCLUSIVE_GROUP);
        invXor.setTable("CHILD");
        invXor.setWhen("#row['id'] > 0");
        invXor.setColumns(List.of("arc1", "arc2"));
        invXor.setRequired(false);

        BusinessInvariantConfig invScoped = new BusinessInvariantConfig();
        invScoped.setType(BusinessInvariantConfig.InvariantType.SCOPED_FK);
        invScoped.setTable("CHILD");
        invScoped.setWhen("#row['id'] > 0");
        invScoped.setFkColumns(List.of("parent_id"));
        invScoped.setLocalColumn("tenant_id");
        invScoped.setMatchColumn("tenant_id");

        BusinessInvariantConfig invSm = new BusinessInvariantConfig();
        invSm.setType(BusinessInvariantConfig.InvariantType.STATE_MACHINE);
        invSm.setTable("CHILD");
        invSm.setStateColumn("state");
        invSm.setOrderByColumn("seq");
        invSm.setMonotonicDateColumn("evt_dt");
        invSm.setInitialState("INIT");
        invSm.setTerminalStates(List.of("DONE"));
        invSm.setAllowedTransitions(Map.of("INIT", List.of("DONE")));

        BusinessInvariantConfig invRange = new BusinessInvariantConfig();
        invRange.setType(BusinessInvariantConfig.InvariantType.NON_OVERLAPPING_RANGE);
        invRange.setTable("CHILD");
        invRange.setWhen("#row['id'] > 0");
        invRange.setFkColumns(List.of("parent_id"));
        invRange.setStartColumn("evt_dt");
        invRange.setEndColumn("end_dt");

        return List.of(invMissing, invCardMissingChild, invRow, invLifecycle, invSum, invXor, invScoped, invSm, invRange);
    }

    private static TableConfig buildCorrelatedEventsTableConfig(ColumnRuleConfig tenantRule) {
        TableConfig evTc = new TableConfig();
        evTc.setRows(10);
        evTc.getColumns().put("local_tenant", tenantRule);

        ColumnRuleConfig recentRule = new ColumnRuleConfig();
        recentRule.setType(GeneratorType.RANGE);
        recentRule.setDistribution("RECENT_WEIGHTED");
        recentRule.setStartDate("2024-01-01");
        recentRule.setEndDate("2025-01-01");
        evTc.getColumns().put("recent_dt", recentRule);

        ColumnRuleConfig seasRule = new ColumnRuleConfig();
        seasRule.setType(GeneratorType.RANGE);
        seasRule.setDistribution("SEASONAL");
        seasRule.setStartDate("2024-01-01");
        seasRule.setEndDate("2025-01-01");
        SeasonalPatternConfig sp = new SeasonalPatternConfig();
        sp.setPreset("BUSINESS_HOURS");
        seasRule.setSeasonalPattern(sp);
        evTc.getColumns().put("seas_ts", seasRule);

        LinkedColumnsConfig link = new LinkedColumnsConfig();
        link.setName("temporal_and_parent");
        link.setColumns(List.of("recent_dt", "seas_ts", "big_metric", "dbl_metric"));
        link.setParentColumns(List.of("parent.credit_score"));
        link.setCorrelations(List.of(
                new LinkedColumnsConfig.CorrelationPair("recent_dt", "seas_ts", 0.6),
                new LinkedColumnsConfig.CorrelationPair("big_metric", "dbl_metric", 0.7),
                new LinkedColumnsConfig.CorrelationPair("dbl_metric", "parent.credit_score", 0.5)
        ));
        evTc.setLinkedColumns(List.of(link));

        TableConfig.ScenarioConfig sc = new TableConfig.ScenarioConfig();
        sc.setName("override_big");
        sc.setCount(2);
        ColumnRuleConfig fixedBig = new ColumnRuleConfig();
        fixedBig.setType(GeneratorType.CONSTANT);
        fixedBig.setConstantValue(777L);
        sc.setColumnOverrides(Map.of("big_metric", fixedBig));
        evTc.setScenarios(List.of(sc));

        ScopedForeignKeyConfig sfk = ScopedForeignKeyConfig.of("same_tenant", List.of("acct_id"), "tenant_code", "local_tenant");
        sfk.setFallbackPolicy(ScopedForeignKeyConfig.FallbackPolicy.ANY_PARENT);
        evTc.setScopedForeignKeys(List.of(sfk));

        NonOverlappingRangeConfig nr = NonOverlappingRangeConfig.of("rooms", "start_dt", "end_dt", 2, 5, 1, 2);
        nr.setPartitionColumns(List.of("room_code"));
        evTc.setNonOverlappingRanges(List.of(nr));

        TimeSeriesDriftConfig ts = new TimeSeriesDriftConfig();
        ts.setColumn("drift_val");
        ts.setPartitionBy("drift_group");
        evTc.setTimeSeriesDrifts(List.of(ts));

        RowInvariantConfig badRi = RowInvariantConfig.of("always_false", "false");
        badRi.setMaxRetries(1);
        evTc.setRowInvariants(List.of(badRi));
        return evTc;
    }

    private record ParentChildFixture(
            TableId parentId, TableId childId, TableDef parent, TableDef child,
            ForeignKeyDef fk, TablePlan parentTp, GenerationPlan plan
    ) {}

    private static ParentChildFixture buildParentChildFixture() {
        TableId parentId = TableId.of("APP", "PARENT");
        TableId childId = TableId.of("APP", "CHILD");
        TableDef parent = new TableDef(
                parentId,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("tenant_id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("total", LogicalType.DECIMAL).precision(10).scale(2).nullable(true).build(),
                        ColumnDef.builder("avg_v", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("min_v", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("max_v", LogicalType.BIGINT).nullable(true).build(),
                        ColumnDef.builder("first_st", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("last_st", LogicalType.STRING).length(20).nullable(true).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        ForeignKeyDef fk = new ForeignKeyDef("FK_C_P", childId, List.of("parent_id"), parentId, List.of("id"), false);
        TableDef child = new TableDef(
                childId,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("parent_id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("tenant_id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("seq", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("state", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("evt_dt", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("end_dt", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("amt", LogicalType.DECIMAL).precision(10).scale(2).nullable(true).build(),
                        ColumnDef.builder("arc1", LogicalType.STRING).length(10).nullable(true).build(),
                        ColumnDef.builder("arc2", LogicalType.STRING).length(10).nullable(true).build()
                ),
                List.of("id"), List.of(), List.of(fk), List.of()
        );
        TablePlan parentTp = new TablePlan(parent, TableMode.GENERATE, 2, List.of(), List.of(), List.of());
        TablePlan childTp = new TablePlan(child, TableMode.GENERATE, 4, List.of(fk), List.of(), List.of());
        GenerationPlan plan = new GenerationPlan(List.of(parentTp, childTp), List.of(childId, parentId), List.of());
        return new ParentChildFixture(parentId, childId, parent, child, fk, parentTp, plan);
    }

    private static SchemaModel buildShopSchema() {
        TableId pId = TableId.of("SHOP", "CUSTOMER");
        TableId cId = TableId.of("SHOP", "ALLOCATION");

        TableDef customer = new TableDef(
                pId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("tier", LogicalType.STRING).length(20).nullable(false).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        TableDef allocation = new TableDef(
                cId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("customer_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("share_amt", LogicalType.DECIMAL).precision(10).scale(2).nullable(false).build(),
                        ColumnDef.builder("evt_date", LogicalType.DATE).nullable(false).build(),
                        ColumnDef.builder("status", LogicalType.STRING).length(20).nullable(false).build()
                ),
                List.of("id"), List.of(),
                List.of(new ForeignKeyDef("FK_ALLOC_CUST", cId, List.of("customer_id"), pId, List.of("id"), false)),
                List.of()
        );
        return new SchemaModel(DialectType.POSTGRESQL, List.of(customer, allocation));
    }

    private static TableDef buildFinAccountTable() {
        return new TableDef(
                TableId.of("FIN", "ACCOUNT"),
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("tenant_code", LogicalType.STRING).length(10).nullable(false).build(),
                        ColumnDef.builder("credit_score", LogicalType.INTEGER).nullable(false).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
    }

    private static TableDef buildFinEventsTable(TableId acctId) {
        TableId evId = TableId.of("FIN", "EVENTS");
        return new TableDef(
                evId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("acct_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("local_tenant", LogicalType.STRING).length(10).nullable(false).build(),
                        ColumnDef.builder("room_code", LogicalType.STRING).length(10).nullable(false).build(),
                        ColumnDef.builder("drift_group", LogicalType.STRING).length(10).nullable(false).build(),
                        ColumnDef.builder("start_dt", LogicalType.DATE).nullable(false).build(),
                        ColumnDef.builder("end_dt", LogicalType.DATE).nullable(false).build(),
                        ColumnDef.builder("recent_dt", LogicalType.DATE).nullable(false).build(),
                        ColumnDef.builder("seas_ts", LogicalType.TIMESTAMP).nullable(false).build(),
                        ColumnDef.builder("big_metric", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("dbl_metric", LogicalType.DOUBLE).nullable(false).build(),
                        ColumnDef.builder("drift_val", LogicalType.DOUBLE).nullable(false).build()
                ),
                List.of("id"), List.of(),
                List.of(new ForeignKeyDef("FK_EV_ACCT", evId, List.of("acct_id"), acctId, List.of("id"), false)),
                List.of()
        );
    }
}
