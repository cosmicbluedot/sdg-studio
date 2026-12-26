package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.profiler.ProfileApplier;
import dev.sdg.core.profiler.StatisticalProfile;
import dev.sdg.core.profiler.StatisticalProfile.*;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Final branch-coverage closure across ProfileRuleBuilder curves/seasonality,
 * ColumnRuleConfig.mergeOver, PayloadTemplateRenderer nested/parent repeat,
 * and CompiledColumnPlan sub-day/computed-fast/check-in/check-cmp modes.
 */
class V08BranchClosureTest {

    private final DdlSchemaParser ddlParser = new DdlSchemaParser();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    @Test
    void exercisesProfileRuleBuilderDistributionsAndSeasonality() {
        String ddl = """
                CREATE TABLE stats_mix (
                    id INT PRIMARY KEY,
                    n_norm DOUBLE PRECISION,
                    n_log DOUBLE PRECISION,
                    n_emp DECIMAL(10, 2),
                    n_nb INT,
                    n_pois INT,
                    n_pareto DOUBLE PRECISION,
                    n_beta DOUBLE PRECISION,
                    n_exp DOUBLE PRECISION,
                    n_zero DOUBLE PRECISION,
                    cat_col VARCHAR(20),
                    ts_col TIMESTAMP
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        List<ColumnStatProfile> cols = List.of(
                numStat("n_norm", "NORMAL", 0.0, 100.0, 50.0, 10.0, 0.0, List.of(
                        new ColumnRuleConfig.QuantilePoint(0.1, 35.0), new ColumnRuleConfig.QuantilePoint(0.5, 50.0), new ColumnRuleConfig.QuantilePoint(0.9, 65.0))),
                numStat("n_log", "LOG_NORMAL", 1.0, 1000.0, 120.0, 90.0, 0.0, List.of(
                        new ColumnRuleConfig.QuantilePoint(0.1, 20.0), new ColumnRuleConfig.QuantilePoint(0.5, 80.0), new ColumnRuleConfig.QuantilePoint(0.9, 280.0))),
                numStat("n_emp", "EMPIRICAL", 0.0, 500.0, 100.0, 50.0, 0.0, List.of(
                        new ColumnRuleConfig.QuantilePoint(0.1, 25.0), new ColumnRuleConfig.QuantilePoint(0.5, 90.0), new ColumnRuleConfig.QuantilePoint(0.9, 210.0))),
                numStat("n_nb", "NEGATIVE_BINOMIAL", 0.0, 50.0, 4.0, 4.0, 0.1, List.of()),
                numStat("n_pois", "POISSON", 0.0, 40.0, 5.0, 2.2, 0.0, List.of()),
                numStat("n_pareto", "PARETO", 1.0, 10000.0, 40.0, 120.0, 0.0, List.of()),
                numStat("n_beta", "BETA", 0.0, 100.0, 75.0, 15.0, 0.0, List.of(
                        new ColumnRuleConfig.QuantilePoint(0.1, 55.0), new ColumnRuleConfig.QuantilePoint(0.5, 78.0), new ColumnRuleConfig.QuantilePoint(0.9, 92.0))),
                numStat("n_exp", "EXPONENTIAL", 0.0, 200.0, 25.0, 25.0, 0.25, List.of()),
                numStat("n_zero", "UNIFORM", 0.0, 100.0, 50.0, 28.0, 0.40, List.of()),
                new ColumnStatProfile("cat_col", "STRING", 100L, 0.15, 2L, null,
                        null, null, null, null, null, null, null,
                        Map.of("ALPHA", 70L, "BETA", 30L), null, null, null, null, null, null, false),
                new ColumnStatProfile("ts_col", "TIMESTAMP", 100L, 0.0, 90L, null,
                        null, null, null, null, null, null, null,
                        null, "2024-01-01", "2025-01-01",
                        List.of(1.0, 1.0, 1.0, 1.0, 1.0, 0.2, 0.2),
                        List.of(1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 2.0),
                        List.of(1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 2.0, 3.0, 3.0, 2.0,
                                2.0, 2.0, 2.0, 2.0, 2.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0),
                        null, false)
        );
        TableStatProfile tp = new TableStatProfile(
                "stats_mix", 100L, 100L, cols, List.of(), List.of(), List.of(), List.of(), List.of());
        StatisticalProfile profile = new StatisticalProfile(
                StatisticalProfile.CURRENT_SCHEMA_VERSION, "2026-01-01T00:00:00Z", "CSV", "POSTGRESQL",
                PrivacySettings.defaults(), List.of(tp), List.of(), List.of());

        ProfileApplier.ApplyProfileResult res = ProfileApplier.apply(
                new ProjectConfig(), schema, profile, ProfileApplier.ApplyOptions.defaults());
        assertThat(res.remainingIssues()).isEmpty();
        assertThat(res.countsByKind().get("curves")).isGreaterThanOrEqualTo(8);
    }

    @Test
    void exercisesCompiledModesMergeOverAndRepeatParentSplit() throws Exception {
        // ColumnRuleConfig.mergeOver covering v0.8 fields (brackets, inputColumn, seasonalPattern, etc.)
        ColumnRuleConfig base = new ColumnRuleConfig();
        base.setType(GeneratorType.TIERED_BRACKET);
        base.setInputColumn("amt");
        base.setBrackets(List.of(ColumnRuleConfig.BracketTier.of(BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ZERO)));
        base.setMin(BigDecimal.ZERO);
        base.setMax(BigDecimal.TEN);
        base.setScale(2);
        ColumnRuleConfig overlay = new ColumnRuleConfig();
        overlay.setNullRate(0.1);
        ColumnRuleConfig merged = overlay.mergeOver(base);
        assertThat(merged.getInputColumn()).isEqualTo("amt");
        assertThat(merged.getBrackets()).hasSize(1);
        assertThat(overlay.mergeOver(null)).isNotNull();

        String ddl = """
                CREATE TABLE parents_p (id INT PRIMARY KEY, budget DECIMAL(10, 2) NOT NULL);
                CREATE TABLE items_c (
                    id INT PRIMARY KEY,
                    p_id INT NOT NULL REFERENCES parents_p(id),
                    status VARCHAR(16) NOT NULL,
                    lo_val INT NOT NULL,
                    hi_val INT NOT NULL,
                    comp_val INT NOT NULL,
                    sub_ts TIMESTAMP NOT NULL,
                    xml_pay XML NOT NULL,
                    CHECK (status IN ('NEW', 'OPEN', 'CLOSED')),
                    CHECK (hi_val >= lo_val)
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(3131L);
        TableConfig pTc = new TableConfig();
        pTc.setRows(5);
        ColumnRuleConfig budR = new ColumnRuleConfig();
        budR.setType(GeneratorType.CONSTANT);
        budR.setConstantValue(new BigDecimal("120.00"));
        pTc.getColumns().put("budget", budR);
        cfg.getTables().put("parents_p", pTc);

        TableConfig cTc = new TableConfig();
        cTc.setParentTable("parents_p");
        cTc.setMinPerParent(2);
        cTc.setMaxPerParent(2);
        ColumnRuleConfig compR = new ColumnRuleConfig();
        compR.setType(GeneratorType.COMPUTED);
        compR.setExpression("#row['lo_val'] + 5");
        ColumnRuleConfig subTsR = new ColumnRuleConfig();
        subTsR.setType(GeneratorType.RANGE);
        subTsR.setStartDate("TODAY");
        subTsR.setEndDate("TODAY");
        ColumnRuleConfig xmlR = new ColumnRuleConfig();
        xmlR.setType(GeneratorType.PAYLOAD);
        xmlR.setPayloadFormat("XML");
        xmlR.setPayloadTemplate("<items>{{#repeat count=2..3 split=parent.budget as=it scale=2 sep=}}<item>{{it.amount}}</item>{{/repeat}}</items>");
        cTc.setColumns(new LinkedHashMap<>(Map.of("comp_val", compR, "sub_ts", subTsR, "xml_pay", xmlR)));
        cfg.getTables().put("items_c", cTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);
        List<GeneratedRow> outRows = sink.rowsFor(schema.findTable("items_c").orElseThrow().id());
        assertThat(outRows).hasSize(10);
        for (GeneratedRow row : outRows) {
            assertThat(((Number) row.get("comp_val")).intValue())
                    .isEqualTo(((Number) row.get("lo_val")).intValue() + 5);
            assertThat(((Number) row.get("hi_val")).intValue())
                    .isGreaterThanOrEqualTo(((Number) row.get("lo_val")).intValue());
            assertThat((String) row.get("xml_pay")).contains("<item>");
        }
    }

    @Test
    void coversMergeOverAllFieldsWeightedPolyFksCoalesceNestingAndScalarTypes() throws Exception {
        // 1. Complete ColumnRuleConfig.mergeOver across all 30+ fields (both overlay=null-fields and overlay=populated)
        ColumnRuleConfig fullBase = new ColumnRuleConfig();
        fullBase.setType(GeneratorType.RANGE);
        fullBase.setNullRate(0.1);
        fullBase.setUnique(true);
        fullBase.setEdgeCaseRate(0.05);
        fullBase.setMask("###");
        fullBase.setRegex("[0-9]+");
        fullBase.setStart(1L);
        fullBase.setStep(1L);
        fullBase.setFormat("%d");
        fullBase.setMinLength(2);
        fullBase.setMaxLength(5);
        fullBase.setCharset("ALPHA");
        fullBase.setValues(List.of(new ColumnRuleConfig.WeightedValue("A", 1)));
        fullBase.setMin(BigDecimal.ONE);
        fullBase.setMax(BigDecimal.TEN);
        fullBase.setScale(2);
        fullBase.setDistribution("NORMAL");
        fullBase.setMean(BigDecimal.valueOf(5));
        fullBase.setStdDev(BigDecimal.ONE);
        fullBase.setMedian(BigDecimal.valueOf(5));
        fullBase.setP10(BigDecimal.valueOf(2));
        fullBase.setP90(BigDecimal.valueOf(8));
        fullBase.setAlpha(2.0);
        fullBase.setBeta(3.0);
        fullBase.setDispersion(1.5);
        fullBase.setZeroRate(0.05);
        fullBase.setQuantiles(List.of(new ColumnRuleConfig.QuantilePoint(0.5, 5.0)));
        fullBase.setWhatIf(new ColumnRuleConfig.WhatIfOverlay());
        fullBase.setSeasonalPattern(new SeasonalPatternConfig());
        fullBase.setStartDate("2024-01-01");
        fullBase.setEndDate("2024-12-31");
        fullBase.setBusinessDaysOnly(true);
        fullBase.setAfterColumn("start");
        fullBase.setMinDays(1);
        fullBase.setMaxDays(5);
        fullBase.setAsNumber(true);
        fullBase.setPayloadFormat("JSON");
        fullBase.setPayloadTemplate("{}");
        fullBase.setProvider("name.firstName");
        fullBase.setExpression("1+1");
        fullBase.setWhen("#row['id'] > 0");
        fullBase.setThenRule(new ColumnRuleConfig());
        fullBase.setCases(List.of(ColumnRuleConfig.ConditionalBranch.of("true", new ColumnRuleConfig())));
        fullBase.setElseRule(new ColumnRuleConfig());
        fullBase.setVariants(List.of(ColumnRuleConfig.WeightedVariant.of("v", 1, new ColumnRuleConfig())));
        fullBase.setInputColumn("amt");
        fullBase.setBrackets(List.of(ColumnRuleConfig.BracketTier.of(BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ZERO)));
        fullBase.setConstantValue("X");

        ColumnRuleConfig emptyOverlay = new ColumnRuleConfig();
        ColumnRuleConfig m1 = emptyOverlay.mergeOver(fullBase);
        assertThat(m1.getMask()).isEqualTo("###");
        assertThat(m1.getProvider()).isEqualTo("name.firstName");
        ColumnRuleConfig fullOverlay = fullBase.mergeOver(fullBase);
        assertThat(fullOverlay.getExpression()).isEqualTo("1+1");

        // 2. DynamicDateParser nested COALESCE with quotes/parentheses & #parent/#fk
        assertThat(DynamicDateParser.splitCoalesceArgs("COALESCE('2024-01-01', COALESCE(parent.a, TODAY))"))
                .hasSize(2);
        assertThat(DynamicDateParser.splitCoalesceArgs("COALESCE(#parent['d1'], #fk['p']['d2'], TODAY)"))
                .hasSize(3);
        ParentContext pCtx = ParentContext.builder()
                .drivingParent(Map.of("d1", "2024-05-01"))
                .multiHopResolver(MultiHopPathResolver.EMPTY)
                .build();
        assertThat(DynamicDateParser.evaluateDateExpression(
                "COALESCE(#parent['missing'], #parent['d1'], TODAY)", Map.of(), pCtx, java.time.LocalDate.of(2025, 1, 1)))
                .isEqualTo(java.time.LocalDate.of(2024, 5, 1));
        assertThat(DynamicDateParser.evaluateDateTimeExpression(
                "COALESCE(#parent['missing'], '2024-05-01T12:00:00')", Map.of(), pCtx,
                java.time.LocalDateTime.of(2025, 1, 1, 0, 0), java.time.LocalTime.MIDNIGHT))
                .isEqualTo(java.time.LocalDateTime.of(2024, 5, 1, 12, 0));

        // 3. Weighted Polymorphic FK case-insensitive pickWeightedTarget + CONDITIONAL/WEIGHTED_MIX/FAKER + scalar types
        String ddl = """
                CREATE TABLE tgt_a (id INT PRIMARY KEY);
                CREATE TABLE tgt_b (id INT PRIMARY KEY);
                CREATE TABLE all_scalars (
                    id INT PRIMARY KEY,
                    disc VARCHAR(12) NOT NULL,
                    poly_id INT NOT NULL,
                    b_col BOOLEAN NOT NULL,
                    t_col TIME NOT NULL,
                    u_col UUID NOT NULL,
                    bin_col BYTEA NOT NULL,
                    js_col JSON NOT NULL,
                    xm_col XML NOT NULL,
                    f_cond VARCHAR(40) NOT NULL,
                    f_mix VARCHAR(40) NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(6060L);
        TableConfig aTc = new TableConfig();
        aTc.setRows(4);
        cfg.getTables().put("tgt_a", aTc);
        TableConfig bTc = new TableConfig();
        bTc.setRows(4);
        cfg.getTables().put("tgt_b", bTc);

        TableConfig wsTc = new TableConfig();
        wsTc.setRows(16);
        TableConfig.PolymorphicForeignKeyConfig pfk = new TableConfig.PolymorphicForeignKeyConfig();
        pfk.setDiscriminatorColumn("disc");
        pfk.setTargetColumn("poly_id");
        pfk.setWeights(Map.of("alpha", 70, "beta", 30)); // lowercase keys testing CI match
        TableConfig.PolymorphicTarget ptA = new TableConfig.PolymorphicTarget();
        ptA.setTable("tgt_a");
        ptA.setColumn("id");
        TableConfig.PolymorphicTarget ptB = new TableConfig.PolymorphicTarget();
        ptB.setTable("tgt_b");
        ptB.setColumn("id");
        pfk.setTargets(Map.of("ALPHA", ptA, "BETA", ptB));
        wsTc.setPolymorphicForeignKeys(List.of(pfk));

        ColumnRuleConfig fkLeaf = new ColumnRuleConfig();
        fkLeaf.setType(GeneratorType.FAKER);
        fkLeaf.setProvider("lorem.word");
        ColumnRuleConfig rxLeaf = new ColumnRuleConfig();
        rxLeaf.setType(GeneratorType.REGEX);
        rxLeaf.setRegex("RX-[0-9]{3}");
        ColumnRuleConfig fCond = new ColumnRuleConfig();
        fCond.setType(GeneratorType.CONDITIONAL);
        fCond.setWhen("#row['disc'] == 'ALPHA'");
        fCond.setThenRule(fkLeaf);
        fCond.setElseRule(rxLeaf);
        fCond.setCases(List.of(ColumnRuleConfig.ConditionalBranch.of("#row['disc'] == 'ALPHA'", fkLeaf)));
        ColumnRuleConfig fMix = new ColumnRuleConfig();
        fMix.setType(GeneratorType.WEIGHTED_MIX);
        fMix.setVariants(List.of(
                ColumnRuleConfig.WeightedVariant.of("f", 1, fkLeaf),
                ColumnRuleConfig.WeightedVariant.of("r", 1, rxLeaf)));
        wsTc.setColumns(new LinkedHashMap<>(Map.of("f_cond", fCond, "f_mix", fMix)));
        cfg.getTables().put("all_scalars", wsTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);
        assertThat(sink.rowsFor(schema.findTable("all_scalars").orElseThrow().id())).hasSize(16);
    }

    @Test
    void coversRemainingValidatorStateMachineCorrelatedAndDagBranches() throws Exception {
        String ddl = """
                CREATE TABLE hubs (id INT PRIMARY KEY);
                CREATE TABLE workflows (
                    id INT PRIMARY KEY,
                    h1 INT NOT NULL REFERENCES hubs(id),
                    h2 INT NOT NULL REFERENCES hubs(id),
                    st VARCHAR(20),
                    full_name VARCHAR(60),
                    email VARCHAR(80),
                    street VARCHAR(80)
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig bad = new ProjectConfig();
        bad.setSchemaVersion("0.8");
        TableConfig tc = new TableConfig();
        StateMachineConfig badSm = new StateMachineConfig();
        badSm.setStateColumn("no_state");
        badSm.setSequenceColumn("no_seq");
        badSm.setDateColumn("no_dt");
        badSm.setAnchorDateExpression("#bad(");
        tc.setStateMachine(badSm);
        bad.getTables().put("workflows", tc);
        assertThat(new ProjectConfigLoader().validate(schema, bad)).isNotEmpty();

        // Populate CorrelatedGroupGenerator attempt > 0 + fullName/streetAddress + DagEdgeEnforcer direct pickedParentOrdinals=null
        var workflowsDef = schema.findTable("workflows").orElseThrow();
        Map<String, Object> row = new LinkedHashMap<>();
        TableConfig.CorrelatedGroupConfig pe = new TableConfig.CorrelatedGroupConfig();
        pe.setType("PERSON_EMAIL");
        pe.setColumns(Map.of("fullName", "full_name", "email", "email"));
        CorrelatedGroupGenerator.populateGroup(pe, workflowsDef, 5L, 2, new Random(1L), new net.datafaker.Faker(new Random(1L)), row);
        TableConfig.CorrelatedGroupConfig us = new TableConfig.CorrelatedGroupConfig();
        us.setType("US_ADDRESS");
        us.setColumns(Map.of("streetAddress", "street"));
        CorrelatedGroupGenerator.populateGroup(us, workflowsDef, 5L, 0, new Random(1L), new net.datafaker.Faker(new Random(1L)), row);
        assertThat(row).containsKeys("full_name", "email", "street");

        // Direct DagEdgeEnforcer pickedParentOrdinals=null branch + EMPTY commit
        var wfLayout = TableColumnLayout.forTable(workflowsDef);
        List<Map<String, Object>> hubPool = List.of(Map.of("id", 1), Map.of("id", 2), Map.of("id", 3));
        var fks = workflowsDef.foreignKeys();
        TableExecutionContext.CompiledFkPlan fk1 = new TableExecutionContext.CompiledFkPlan(workflowsDef, wfLayout, fks.get(0), false, false, hubPool);
        TableExecutionContext.CompiledFkPlan fk2 = new TableExecutionContext.CompiledFkPlan(workflowsDef, wfLayout, fks.get(1), false, false, hubPool);
        DagEdgeConfig deg = new DagEdgeConfig();
        deg.setSourceColumn("h1");
        deg.setTargetColumn("h2");
        deg.setEnforceAcyclic(true);
        deg.setAllowDuplicateEdges(false);
        deg.setMaxOutDegree(1);
        TableConfig wfTc = new TableConfig();
        wfTc.setDagEdges(List.of(deg));
        DagEdgeEnforcer enforcer = DagEdgeEnforcer.create(
                new dev.sdg.core.planner.TablePlan(workflowsDef, TableMode.GENERATE, 4, fks, List.of(), List.of()),
                wfTc, new TableExecutionContext.CompiledFkPlan[]{fk1, fk2});
        IndexedRow ir = new IndexedRow(wfLayout);
        DagEdgeEnforcer.PendingUpdates pending = enforcer.previewForRow(ir, null, new Random(7L));
        enforcer.commit(pending);
        enforcer.commit(DagEdgeEnforcer.PendingUpdates.EMPTY);
        assertThat(((Number) ir.get("h1")).intValue()).isLessThan(((Number) ir.get("h2")).intValue());

        // Cover TableBusinessRuleValidator stateMachine states/transitions & RuleConflictAnalyzer hardRuleOwners
        StateMachineConfig badSm2 = new StateMachineConfig();
        badSm2.setStateColumn("st");
        badSm2.setInitialState("MISSING_INIT");
        StateMachineConfig.StateConfig blankSt = new StateMachineConfig.StateConfig();
        blankSt.setName("S1");
        StateMachineConfig.TransitionConfig badTr = new StateMachineConfig.TransitionConfig();
        badTr.setTo("UNKNOWN_TARGET");
        badTr.setWhen("#bad(");
        blankSt.setTransitions(List.of(badTr));
        badSm2.setStates(List.of(blankSt, new StateMachineConfig.StateConfig()));
        TableConfig smBadTc = new TableConfig();
        smBadTc.setStateMachine(badSm2);
        smBadTc.setRollups(List.of(new TableConfig.RollupRuleConfig("st", "hubs", "id", "COUNT")));
        TableConfig.Scd2Config scd2 = new TableConfig.Scd2Config();
        scd2.setEffectiveDateColumn("st");
        scd2.setExpirationDateColumn("email");
        smBadTc.setScd2(scd2);
        LifecycleChainConfig lcc = new LifecycleChainConfig();
        lcc.setSequenceColumn("h1");
        lcc.setDateColumn("h2");
        smBadTc.setLifecycleChain(lcc);
        ProjectConfig bad2 = new ProjectConfig();
        bad2.setSchemaVersion("0.8");
        bad2.getTables().put("workflows", smBadTc);
        assertThat(new ProjectConfigLoader().validateDetailed(schema, bad2)).isNotEmpty();

        // Cover EdgeCaseValueGenerator + ChaosInjectorRowSink onDeferredUpdate & String/UUID FK orphan
        RowSink.InMemory memSink = new RowSink.InMemory();
        ChaosConfig ch = new ChaosConfig();
        ch.setEnabled(true);
        ch.setRate(0.5);
        ch.setMaxInjections(10);
        ch.setModes(List.of(ChaosConfig.ChaosMode.FK_ORPHAN, ChaosConfig.ChaosMode.BAD_DATE_FORMAT));
        try (ChaosInjectorRowSink cSink = new ChaosInjectorRowSink(memSink, schema, ch, 1L)) {
            cSink.onDeferredUpdate(workflowsDef.id(), Map.of("id", 1), Map.of("h1", 2));
            cSink.onTableStart(workflowsDef, TableMode.GENERATE);
            cSink.onRow(new GeneratedRow(workflowsDef.id(), 0L, Map.of("id", 1, "h1", 1, "h2", 2, "st", "OK"), null));
            assertThat(cSink.buildManifest().totalRowsObserved()).isEqualTo(1L);
        }

        // Chaos isRowTargeted when currentTable != row.tableId() + ForeignKeyRowPopulator plain-list filter & direct populateForeignKey
        ChaosConfig chTarget = new ChaosConfig();
        chTarget.setEnabled(true);
        chTarget.setRate(0.5);
        chTarget.setTargetTables(List.of("workflows"));
        try (ChaosInjectorRowSink cTgtSink = new ChaosInjectorRowSink(new RowSink.InMemory(), schema, chTarget, 2L)) {
            cTgtSink.onRow(new GeneratedRow(workflowsDef.id(), 0L, Map.of("id", 1, "h1", 1, "h2", 2), null));
            cTgtSink.onRow(new GeneratedRow(schema.findTable("hubs").orElseThrow().id(), 0L, Map.of("id", 1), null));
        }

        var wfFk = workflowsDef.foreignKeys().getFirst();
        TableConfig filterTc = new TableConfig();
        filterTc.setFkDistribution("ZIPF");
        TableConfig.FilteredForeignKeyConfig ffk = new TableConfig.FilteredForeignKeyConfig();
        ffk.setFkColumns(wfFk.sourceColumns());
        ffk.setParentFilterColumn("id");
        ffk.setParentAllowedValues(List.of("2", "3"));
        filterTc.setFilteredForeignKeys(List.of(ffk));
        List<Map<String, Object>> plainPool = List.of(Map.of("id", 1), Map.of("id", 2), Map.of("id", 3));
        List<Map<String, Object>> filteredPlain = ForeignKeyRowPopulator.filterParentPool(wfFk, filterTc, plainPool);
        assertThat(filteredPlain).hasSize(2);
        Map<String, Object> fkRowOut = new LinkedHashMap<>();
        ForeignKeyRowPopulator.populateForeignKey(
                workflowsDef, wfFk, filterTc, RowAssignmentPlanner.RowAssignment.UNASSIGNED,
                Map.of(), Map.of(wfFk, filteredPlain), new Random(3L), fkRowOut);
        assertThat(fkRowOut).containsKey("h1");

        // HolidayCalendarBitset snapToBusinessDay forward branch when back < min
        var hb = dev.sdg.core.stats.HolidayCalendarBitset.EMPTY;
        assertThat(hb.snapToBusinessDay(
                java.time.LocalDate.of(2025, 12, 27),
                java.time.LocalDate.of(2025, 12, 27),
                java.time.LocalDate.of(2025, 12, 31)))
                .isEqualTo(java.time.LocalDate.of(2025, 12, 29));
    }

    @Test
    void coversScopedDagVariantsMixedCopulaStepsAndChaosSharedCeiling() throws Exception {
        // 1. DynamicDateParser double quotes + non-ISO edge
        assertThat(DynamicDateParser.isValidDateExpressionOrRef("COALESCE(parent.d, \"2026-06-15\")")).isTrue();
        assertThat(DynamicDateParser.evaluateDateExpression("\"2026-06-15\"", Map.of(), ParentContext.EMPTY,
                java.time.LocalDate.of(2026, 1, 1))).isEqualTo(java.time.LocalDate.of(2026, 6, 15));

        // 2. CopulaOrderConstraintSupport custom step (0.25), non-strict, integer<double, dec2<dec4
        var uDist = dev.sdg.core.stats.ConditionalGaussianCopula.ofDistribution(
                new dev.sdg.core.stats.UniformDistribution(-5.0, 5.0, 0.0));
        var copula = new dev.sdg.core.stats.ConditionalGaussianCopula(
                List.of("int_lo", "step_mid", "dec2_mid", "dbl_hi"),
                List.of(uDist, uDist, uDist, uDist), List.of(), List.of(),
                new double[][]{{1, 0, 0, 0}, {0, 1, 0, 0}, {0, 0, 1, 0}, {0, 0, 0, 1}}, 0.0, null,
                List.of(new LinkedColumnsConfig.OrderConstraint("int_lo", "step_mid", true),
                        new LinkedColumnsConfig.OrderConstraint("step_mid", "dec2_mid", false),
                        new LinkedColumnsConfig.OrderConstraint("dec2_mid", "dbl_hi", true)),
                List.of(new dev.sdg.core.stats.ConditionalGaussianCopula.ChildBounds(-5.0, 5.0, 1.0),
                        new dev.sdg.core.stats.ConditionalGaussianCopula.ChildBounds(-5.0, 5.0, 0.25),
                        new dev.sdg.core.stats.ConditionalGaussianCopula.ChildBounds(-5.0, 5.0, 0.01),
                        new dev.sdg.core.stats.ConditionalGaussianCopula.ChildBounds(-5.0, 5.0, 0.0)));
        CounterRng cr = new CounterRng(77L);
        for (int i = 0; i < 40; i++) {
            double[] r = copula.sampleRow(null, null, cr);
            assertThat(r[0]).isLessThan(r[1]);
            assertThat(r[1]).isLessThanOrEqualTo(r[2]);
            assertThat(r[2]).isLessThan(r[3]);
        }

        // 3. DagEdgeEnforcer: srcScopedToTgt (src_id scoped to fk.dst_id.dept_id.org_id) + local fixed scope
        SchemaModel scopedSchema = ddlParser.parse("""
                CREATE TABLE orgs (id INT PRIMARY KEY);
                CREATE TABLE depts (id INT PRIMARY KEY, org_id INT NOT NULL REFERENCES orgs(id));
                CREATE TABLE nodes (id INT PRIMARY KEY, dept_id INT NOT NULL REFERENCES depts(id));
                CREATE TABLE edges_rev (id INT PRIMARY KEY, org_id INT NOT NULL,
                    src_id INT NOT NULL REFERENCES nodes(id), dst_id INT NOT NULL REFERENCES nodes(id));
                CREATE TABLE edges_local (id INT PRIMARY KEY, org_id INT NOT NULL,
                    src_id INT NOT NULL REFERENCES nodes(id), dst_id INT NOT NULL REFERENCES nodes(id));
                """, DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(808L);
        TableConfig oTc = new TableConfig(); oTc.setRows(2);
        TableConfig dTc = new TableConfig(); dTc.setParentTable("orgs"); dTc.setMinPerParent(2); dTc.setMaxPerParent(2);
        TableConfig nTc = new TableConfig(); nTc.setParentTable("depts"); nTc.setMinPerParent(2); nTc.setMaxPerParent(2);
        TableConfig erTc = new TableConfig(); erTc.setRows(10);
        erTc.setScopedForeignKeys(List.of(
                ScopedForeignKeyConfig.of("src_matches_dst", List.of("src_id"), "dept_id.org_id", "fk.dst_id.dept_id.org_id")));
        DagEdgeConfig deg = new DagEdgeConfig();
        deg.setSourceColumn("src_id"); deg.setTargetColumn("dst_id"); deg.setEnforceAcyclic(true); deg.setMaxOutDegree(3);
        erTc.setDagEdges(List.of(deg));

        TableConfig elTc = new TableConfig(); elTc.setRows(6);
        ColumnRuleConfig orgRule = new ColumnRuleConfig();
        orgRule.setType(GeneratorType.RANGE); orgRule.setMin(BigDecimal.ONE); orgRule.setMax(BigDecimal.valueOf(2));
        elTc.getColumns().put("org_id", orgRule);
        elTc.setScopedForeignKeys(List.of(
                ScopedForeignKeyConfig.of("src_org", List.of("src_id"), "dept_id.org_id", "org_id"),
                ScopedForeignKeyConfig.of("dst_org", List.of("dst_id"), "dept_id.org_id", "org_id")));
        elTc.setDagEdges(List.of(deg));

        cfg.getTables().putAll(Map.of("orgs", oTc, "depts", dTc, "nodes", nTc, "edges_rev", erTc, "edges_local", elTc));
        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(scopedSchema, cfg, sink);
        assertThat(sink.rowsFor(TableId.of("public", "edges_rev"))).hasSize(10);
        assertThat(sink.rowsFor(TableId.of("public", "edges_local"))).hasSize(6);

        // 4. ChaosInjectorRowSink duplicate-row shared maxInjections=1 across forks
        ChaosConfig dupMaxOne = new ChaosConfig();
        dupMaxOne.setEnabled(true);
        dupMaxOne.setRate(0.5);
        dupMaxOne.setMaxInjections(1);
        dupMaxOne.setModes(List.of(ChaosConfig.ChaosMode.DUPLICATE_ROW));
        try (ChaosInjectorRowSink rootChaos = new ChaosInjectorRowSink(new RowSink.InMemory(), scopedSchema, dupMaxOne, 11L)) {
            RowSink f1 = rootChaos.forkForComponent(0);
            RowSink f2 = rootChaos.forkForComponent(1);
            TableId orgId = TableId.of("public", "orgs");
            for (int i = 0; i < 20; i++) {
                f1.onRow(new GeneratedRow(orgId, i, Map.of("id", i), null));
                f2.onRow(new GeneratedRow(orgId, i, Map.of("id", i), null));
            }
            assertThat(rootChaos.buildManifest().totalInjections()).isLessThanOrEqualTo(1L);
        }
    }

    private static ColumnStatProfile numStat(
            String name, String recDist, double min, double max, double mean, double sd,
            double zr, List<ColumnRuleConfig.QuantilePoint> quants
    ) {
        return new ColumnStatProfile(
                name, name.startsWith("n_nb") || name.startsWith("n_pois") ? "INTEGER" : "DOUBLE",
                100L, 0.05, 80L, zr, min, max, mean, sd, quants, recDist, 95.0,
                null, null, null, null, null, null, null, false);
    }
}
