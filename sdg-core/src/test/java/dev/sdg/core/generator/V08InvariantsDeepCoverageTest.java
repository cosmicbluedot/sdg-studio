package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.packs.*;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.HolidayCalendarBitset;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Targeted deep branch tests across LedgerAccumulatorEngine, MultiHopPathResolver,
 * IntervalSchedulePlanner, DagEdgeEnforcer, ChaosInjectorRowSink, PayloadTemplateRenderer,
 * DynamicDateParser, TableFeatureHelper, and DomainPackApplier.
 */
class V08InvariantsDeepCoverageTest {

    private final DdlSchemaParser ddlParser = new DdlSchemaParser();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    @Test
    void exercisesLedgerLongPartitionFlipClampAndSpelMinMax() throws Exception {
        String ddl = """
                CREATE TABLE parents (
                    id INT PRIMARY KEY,
                    min_b DECIMAL(10, 2) NOT NULL,
                    max_b DECIMAL(10, 2) NOT NULL
                );
                CREATE TABLE sub_tx (
                    id INT PRIMARY KEY,
                    parent_id INT NOT NULL REFERENCES parents(id),
                    bucket VARCHAR(8) NOT NULL,
                    delta DECIMAL(10, 2) NOT NULL,
                    bal_before DECIMAL(10, 2) NOT NULL,
                    bal_after DECIMAL(10, 2) NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(601L);

        TableConfig pTc = new TableConfig();
        pTc.setRows(4);
        ColumnRuleConfig minRule = new ColumnRuleConfig();
        minRule.setType(GeneratorType.CONSTANT);
        minRule.setConstantValue(new BigDecimal("10.00"));
        ColumnRuleConfig maxRule = new ColumnRuleConfig();
        maxRule.setType(GeneratorType.CONSTANT);
        maxRule.setConstantValue(new BigDecimal("80.00"));
        pTc.setColumns(new LinkedHashMap<>(Map.of("min_b", minRule, "max_b", maxRule)));
        cfg.getTables().put("parents", pTc);

        TableConfig txTc = new TableConfig();
        txTc.setParentTable("parents");
        txTc.setMinPerParent(10);
        txTc.setMaxPerParent(10);
        ColumnRuleConfig bRule = new ColumnRuleConfig();
        bRule.setType(GeneratorType.CONSTANT);
        bRule.setConstantValue("MAIN");
        // Explicit delta pushing extremes to trigger flip-then-clamp
        ColumnRuleConfig dRule = new ColumnRuleConfig();
        dRule.setType(GeneratorType.RANGE);
        dRule.setMin(new BigDecimal("-95.00"));
        dRule.setMax(new BigDecimal("95.00"));
        dRule.setScale(2);
        txTc.setColumns(new LinkedHashMap<>(Map.of("bucket", bRule, "delta", dRule)));

        LedgerAccumulatorConfig la = new LedgerAccumulatorConfig();
        la.setName("spel_partition_long");
        la.setParentTable("parents");
        la.setPartitionColumns(List.of("parent_id", "bucket")); // longMap fallback!
        la.setDeltaColumn("delta");
        la.setBalanceBeforeColumn("bal_before");
        la.setBalanceAfterColumn("bal_after");
        la.setInitialBalance(new BigDecimal("45.00"));
        la.setMinBalanceExpression("#parent['min_b']");
        la.setMaxBalanceExpression("#parent['max_b']");
        txTc.setStateAccumulators(List.of(la));
        cfg.getTables().put("sub_tx", txTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        List<GeneratedRow> rows = sink.rowsFor(schema.findTable("sub_tx").orElseThrow().id());
        assertThat(rows).hasSize(40);
        for (GeneratedRow row : rows) {
            BigDecimal b = (BigDecimal) row.get("bal_before");
            BigDecimal d = (BigDecimal) row.get("delta");
            BigDecimal a = (BigDecimal) row.get("bal_after");
            assertThat(b.add(d)).isEqualByComparingTo(a);
            assertThat(a).isBetween(new BigDecimal("10.00"), new BigDecimal("80.00"));
        }
    }

    @Test
    void exercisesMultiHopCompositeKeysAndUnresolvedPaths() throws Exception {
        String ddl = """
                CREATE TABLE orgs (tenant_id INT NOT NULL, org_id INT NOT NULL, code VARCHAR(10) NOT NULL, PRIMARY KEY (tenant_id, org_id));
                CREATE TABLE depts (id INT PRIMARY KEY, t_id INT NOT NULL, o_id INT NOT NULL, FOREIGN KEY (t_id, o_id) REFERENCES orgs(tenant_id, org_id));
                CREATE TABLE teams (id INT PRIMARY KEY, dept_id INT NOT NULL REFERENCES depts(id));
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(77L);
        TableConfig oTc = new TableConfig();
        oTc.setRows(5);
        cfg.getTables().put("orgs", oTc);
        TableConfig dTc = new TableConfig();
        dTc.setRows(8);
        cfg.getTables().put("depts", dTc);
        TableConfig tTc = new TableConfig();
        tTc.setRows(10);
        cfg.getTables().put("teams", tTc);

        // Multi-hop parsing edge cases + composite key pool compilation
        var plan = new dev.sdg.core.planner.DependencyPlanner().plan(schema, cfg);
        Map<TableId, dev.sdg.core.planner.TablePlan> plansById = new HashMap<>();
        for (var tp : plan.insertOrder()) plansById.put(tp.table().id(), tp);

        var teamsTp = plansById.get(schema.findTable("teams").orElseThrow().id());
        var parsedBare = MultiHopPathResolver.parseChain(teamsTp, null, "dept_id.orgs.code", plansById);
        assertThat(parsedBare).isNotNull();
        assertThat(MultiHopPathResolver.parseChain(teamsTp, null, "single_seg", plansById)).isNull();
        assertThat(MultiHopPathResolver.parseChain(teamsTp, null, "fk.missing.a.b", plansById)).isNull();
        assertThat(MultiHopPathResolver.parseChain(teamsTp, null, "parent.a.b", plansById)).isNull();

        Map<TableId, List<Map<String, Object>>> pools = new HashMap<>();
        pools.put(schema.findTable("orgs").orElseThrow().id(), List.of(Map.of("tenant_id", 1, "org_id", 10, "code", "ACME")));
        pools.put(schema.findTable("depts").orElseThrow().id(), List.of(Map.of("id", 5, "t_id", 1, "o_id", 10)));
        var resolver = MultiHopPathResolver.buildForPaths(
                teamsTp, teamsTp.activeForeignKeys().getFirst(),
                List.of("fk.dept_id.orgs.code", "parent.orgs.code", "bad.path"), plansById, pools);
        assertThat(resolver.isEmpty()).isFalse();
        ParentContext pCtx = ParentContext.builder()
                .registerFkParent(teamsTp.activeForeignKeys().getFirst(), Map.of("id", 5, "t_id", 1, "o_id", 10))
                .multiHopResolver(resolver)
                .build();
        assertThat(pCtx.resolvePath("fk.dept_id.orgs.code")).isEqualTo("ACME");
        assertThat(pCtx.resolvePath("parent.orgs.code")).isEqualTo("ACME");
        assertThat(resolver.resolve("missing.path", pCtx)).isNull();
    }

    @Test
    void exercisesIntervalPlannerTimestampsBlackoutsHolidaysAndEmptyClamp() throws Exception {
        String ddl = """
                CREATE TABLE resources (id INT PRIMARY KEY);
                CREATE TABLE reservations (
                    id INT PRIMARY KEY,
                    resource_id INT NOT NULL REFERENCES resources(id),
                    slot_start TIMESTAMP NOT NULL,
                    slot_end TIMESTAMP NOT NULL,
                    payload JSON NOT NULL
                );
                CREATE TABLE auto_excl (
                    id INT PRIMARY KEY,
                    room_id INT NOT NULL,
                    d_from DATE NOT NULL,
                    d_to DATE NOT NULL,
                    EXCLUDE USING gist (room_id WITH =, daterange(d_from, d_to) WITH &&)
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(818L);
        HolidayCalendarConfig hcal = new HolidayCalendarConfig();
        hcal.setPresets(List.of(HolidayCalendarConfig.HolidayPreset.NYSE));
        cfg.setHolidayCalendar(hcal);

        TableConfig rTc = new TableConfig();
        rTc.setRows(2);
        cfg.getTables().put("resources", rTc);

        TableConfig resTc = new TableConfig();
        resTc.setRows(20);
        NonOverlappingRangeConfig nr = new NonOverlappingRangeConfig();
        nr.setName("res_slots");
        nr.setPartitionColumns(List.of("resource_id"));
        nr.setStartColumn("slot_start");
        nr.setEndColumn("slot_end");
        nr.setMinDurationDays(1);
        nr.setMaxDurationDays(2);
        nr.setMinGapDays(1);
        nr.setMaxGapDays(2);
        nr.setMaxConcurrent(2);
        nr.setBusinessDaysOnly(true);
        nr.setBlackoutDates(List.of("2025-06-19"));
        nr.setAnchorDateExpression("2025-06-16");
        nr.setMaxEndDateExpression("2025-07-31");
        resTc.setNonOverlappingRanges(List.of(nr));

        ColumnRuleConfig payRule = new ColumnRuleConfig();
        payRule.setType(GeneratorType.PAYLOAD);
        payRule.setPayloadFormat("JSON");
        payRule.setPayloadTemplate("{\"splits\":[{{#repeat count=2..3 split=50.00 as=x scale=2 minShare=0.10 sep=,}}{{x.amount}}{{/repeat}}]}");
        resTc.getColumns().put("payload", payRule);
        cfg.getTables().put("reservations", resTc);

        TableConfig exTc = new TableConfig();
        exTc.setRows(10);
        ColumnRuleConfig rm = new ColumnRuleConfig();
        rm.setType(GeneratorType.CONSTANT);
        rm.setConstantValue(1);
        exTc.getColumns().put("room_id", rm);
        cfg.getTables().put("auto_excl", exTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        List<GeneratedRow> resRows = sink.rowsFor(schema.findTable("reservations").orElseThrow().id());
        assertThat(resRows).hasSize(20);
        for (GeneratedRow row : resRows) {
            LocalDateTime st = (LocalDateTime) row.get("slot_start");
            LocalDateTime en = (LocalDateTime) row.get("slot_end");
            if (st != null && en != null) {
                assertThat(st.getDayOfWeek()).isNotIn(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
                assertThat(en).isAfterOrEqualTo(st);
            }
        }
        List<GeneratedRow> exRows = sink.rowsFor(schema.findTable("auto_excl").orElseThrow().id());
        assertThat(exRows).hasSize(10);
    }

    @Test
    void exercisesEveryChaosModeIndividuallyAndDagDenseGraphRePick() throws Exception {
        String ddl = """
                CREATE TABLE hubs (id INT PRIMARY KEY);
                CREATE TABLE hub_links (
                    id INT PRIMARY KEY,
                    from_id INT NOT NULL REFERENCES hubs(id),
                    to_id INT NOT NULL REFERENCES hubs(id),
                    amt DECIMAL(10, 2) NOT NULL,
                    txt VARCHAR(8) NOT NULL,
                    dt DATE NOT NULL,
                    nullable_col VARCHAR(8)
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        // Dense DAG links forcing DagEdgeEnforcer swap + pickValidEdge + degree saturation
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(919L);
        TableConfig hTc = new TableConfig();
        hTc.setRows(6);
        cfg.getTables().put("hubs", hTc);

        TableConfig lTc = new TableConfig();
        lTc.setRows(12);
        DagEdgeConfig deg = new DagEdgeConfig();
        deg.setSourceColumn("from_id");
        deg.setTargetColumn("to_id");
        deg.setEnforceAcyclic(true);
        deg.setAllowDuplicateEdges(false);
        deg.setMaxOutDegree(3);
        deg.setMaxInDegree(3);
        lTc.setDagEdges(List.of(deg));
        cfg.getTables().put("hub_links", lTc);

        for (ChaosConfig.ChaosMode mode : ChaosConfig.ChaosMode.values()) {
            ChaosConfig ch = new ChaosConfig();
            ch.setEnabled(true);
            ch.setRate(0.5);
            ch.setMaxInjections(10);
            ch.setModes(List.of(mode));
            cfg.setChaos(ch);

            RowSink.InMemory sink = new RowSink.InMemory();
            QualityReport qr = generator.generate(schema, cfg, sink);
            assertThat(qr.chaosManifest()).isNotNull();
            assertThat(qr.chaosManifest().countsByMode()).containsKey(mode.name());
        }
    }

    @Test
    void exercisesDynamicDateLegacyIntegersAndDomainPackAllCollections() throws Exception {
        LocalDate ref = LocalDate.of(2025, 6, 15);
        assertThat(DynamicDateParser.isValid("TODAY-2m")).isTrue();
        assertThat(DynamicDateParser.isValid("TODAY+1y")).isTrue();
        assertThat(DynamicDateParser.isValid("TODAY+2w")).isTrue();
        assertThat(DynamicDateParser.parseDate("TODAY-1d", ref)).isEqualTo(LocalDate.of(2025, 6, 14));
        assertThat(DynamicDateParser.parseDate("TODAY+1m", ref)).isEqualTo(LocalDate.of(2025, 7, 15));
        assertThat(DynamicDateParser.parseDate("TODAY-1y", ref)).isEqualTo(LocalDate.of(2024, 6, 15));
        assertThat(DynamicDateParser.parseDate("TODAY+2w", ref)).isEqualTo(LocalDate.of(2025, 6, 29));

        // Apply all 5 packs cleanly and validate overwrite=true over pre-populated project
        ProjectConfig base = new ProjectConfig();
        for (DomainPackId id : DomainPackId.values()) {
            DomainPack pack = DomainPackRegistry.get(id);
            base = DomainPackApplier.apply(base, pack, false).config();
        }
        assertThat(base.getTables()).hasSizeGreaterThanOrEqualTo(12);
        DomainPack banking = DomainPackRegistry.get(DomainPackId.BANKING_LEDGER);
        DomainPackApplier.ApplyResult over = DomainPackApplier.apply(base, banking, true);
        assertThat(over.rulesOverwritten()).isGreaterThan(0);

        // Table with > 64 columns exercising TableFeatureHelper FM_OVERFLOW_EDGE_COLS & stateMachine/lifecycle overrides
        StringBuilder sb = new StringBuilder("CREATE TABLE wide_t (id INT PRIMARY KEY, status VARCHAR(16)");
        for (int i = 0; i < 66; i++) sb.append(", c").append(i).append(" INT");
        sb.append(");");
        SchemaModel wideSchema = ddlParser.parse(sb.toString(), DialectType.POSTGRESQL);
        ProjectConfig wideCfg = new ProjectConfig();
        wideCfg.setSchemaVersion("0.8");
        wideCfg.setEdgeCaseRate(0.1);
        TableConfig wideTc = new TableConfig();
        wideTc.setRows(5);
        wideCfg.getTables().put("wide_t", wideTc);
        RowSink.InMemory wideSink = new RowSink.InMemory();
        assertThat(generator.generate(wideSchema, wideCfg, wideSink).totalRowsGenerated()).isEqualTo(5);
    }

    @Test
    void exercisesScheduleIntervalsOrdinalBigDecimalLedgerAndTimestampBounds() throws Exception {
        // 1. IntervalSchedulePlanner.scheduleIntervals (contiguous + maxEnd stop + holidays)
        NonOverlappingRangeConfig nr = NonOverlappingRangeConfig.of("sched", "s", "e", 2, 2, 1, 2);
        nr.setContiguous(true);
        nr.setBusinessDaysOnly(true);
        nr.setMaxConcurrent(2);
        HolidayCalendarConfig hcfg = new HolidayCalendarConfig();
        hcfg.setPresets(List.of(HolidayCalendarConfig.HolidayPreset.NYSE));
        var hbit = HolidayCalendarBitset.fromConfig(hcfg);
        List<LocalDate[]> windows = IntervalSchedulePlanner.scheduleIntervals(
                nr, LocalDate.of(2025, 6, 16), LocalDate.of(2025, 6, 25),
                10, hbit, Set.of(LocalDate.of(2025, 6, 19)), new Random(1L));
        assertThat(windows).isNotEmpty();
        for (LocalDate[] w : windows) {
            assertThat(w[1]).isAfterOrEqualTo(w[0]);
            assertThat(w[1]).isBeforeOrEqualTo(LocalDate.of(2025, 6, 25));
        }

        // Empty immediately if anchor > maxEndDate
        assertThat(IntervalSchedulePlanner.scheduleIntervals(
                nr, LocalDate.of(2025, 7, 10), LocalDate.of(2025, 7, 1), 5, hbit, Set.of(), new Random(1L)))
                .isEmpty();

        // 2. BigDecimal ordinal-array ledger (bdBalances[ord]) + parent.expr + global INT ledger + TIMESTAMP dynamic bounds
        String ddl = """
                CREATE TABLE issuers (
                    id INT PRIMARY KEY,
                    min_b DECIMAL(24, 4) NOT NULL,
                    max_b DECIMAL(24, 4) NOT NULL,
                    opened_ts TIMESTAMP NOT NULL,
                    closed_ts TIMESTAMP
                );
                CREATE TABLE bd_ledger (
                    id INT PRIMARY KEY,
                    issuer_id INT NOT NULL REFERENCES issuers(id),
                    delta DECIMAL(24, 4) NOT NULL,
                    bal_before DECIMAL(24, 4) NOT NULL,
                    bal_after DECIMAL(24, 4) NOT NULL,
                    evt_ts TIMESTAMP NOT NULL
                );
                CREATE TABLE global_counters (
                    id INT PRIMARY KEY,
                    delta BIGINT NOT NULL,
                    bal_before BIGINT,
                    bal_after BIGINT NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(987L);
        TableConfig iTc = new TableConfig();
        iTc.setRows(4);
        ColumnRuleConfig minR = new ColumnRuleConfig();
        minR.setType(GeneratorType.CONSTANT);
        minR.setConstantValue(new BigDecimal("10.0000"));
        ColumnRuleConfig maxR = new ColumnRuleConfig();
        maxR.setType(GeneratorType.CONSTANT);
        maxR.setConstantValue(new BigDecimal("200.0000"));
        ColumnRuleConfig openR = new ColumnRuleConfig();
        openR.setType(GeneratorType.CONSTANT);
        openR.setConstantValue("2024-01-01T09:00:00");
        ColumnRuleConfig closeR = new ColumnRuleConfig();
        closeR.setType(GeneratorType.RANGE);
        closeR.setStartDate("2025-01-01");
        closeR.setEndDate("2025-06-01");
        closeR.setNullRate(0.5);
        iTc.setColumns(new LinkedHashMap<>(Map.of(
                "min_b", minR, "max_b", maxR, "opened_ts", openR, "closed_ts", closeR)));
        cfg.getTables().put("issuers", iTc);

        TableConfig bdTc = new TableConfig();
        bdTc.setParentTable("issuers");
        bdTc.setMinPerParent(6);
        bdTc.setMaxPerParent(6);
        ColumnRuleConfig evtR = new ColumnRuleConfig();
        evtR.setType(GeneratorType.RANGE);
        evtR.setStartDate("parent.opened_ts");
        evtR.setEndDate("COALESCE(parent.closed_ts, NOW)");
        bdTc.getColumns().put("evt_ts", evtR);

        LedgerAccumulatorConfig bdAcc = new LedgerAccumulatorConfig();
        bdAcc.setName("bd_ord");
        bdAcc.setParentTable("issuers");
        bdAcc.setDeltaColumn("delta");
        bdAcc.setBalanceBeforeColumn("bal_before");
        bdAcc.setBalanceAfterColumn("bal_after");
        bdAcc.setInitialBalance(new BigDecimal("100.0000"));
        bdAcc.setMinBalanceExpression("parent.min_b");
        bdAcc.setMaxBalanceExpression("parent.max_b");
        bdAcc.setDeltaMin(new BigDecimal("-180.0000"));
        bdAcc.setDeltaMax(new BigDecimal("180.0000"));
        bdAcc.setScale(4);
        bdTc.setStateAccumulators(List.of(bdAcc));
        cfg.getTables().put("bd_ledger", bdTc);

        TableConfig gTc = new TableConfig();
        gTc.setRows(10);
        LedgerAccumulatorConfig gAcc = new LedgerAccumulatorConfig();
        gAcc.setName("global_cnt");
        gAcc.setDeltaColumn("delta");
        gAcc.setBalanceBeforeColumn("bal_before");
        gAcc.setBalanceAfterColumn("bal_after");
        gAcc.setInitialBalance(BigDecimal.valueOf(50));
        gAcc.setMinBalance(BigDecimal.ZERO);
        gAcc.setMaxBalance(BigDecimal.valueOf(200));
        gAcc.setDeltaMin(BigDecimal.valueOf(-80));
        gAcc.setDeltaMax(BigDecimal.valueOf(80));
        gAcc.setScale(0);
        gTc.setStateAccumulators(List.of(gAcc));
        cfg.getTables().put("global_counters", gTc);

        // DomainPack logicalForeignKeys + invariants + assertions merge
        DomainPack customPack = new DomainPack();
        customPack.setId("CUSTOM_TEST");
        ProjectConfig.LogicalForeignKeyConfig lfk = new ProjectConfig.LogicalForeignKeyConfig();
        lfk.setName("lfk_test");
        lfk.setSourceTable("bd_ledger");
        lfk.setSourceColumns(List.of("issuer_id"));
        lfk.setTargetTable("issuers");
        lfk.setTargetColumns(List.of("id"));
        customPack.setLogicalForeignKeys(List.of(lfk));
        BusinessInvariantConfig inv = new BusinessInvariantConfig();
        inv.setName("non_neg_bal");
        inv.setTable("bd_ledger");
        inv.setType(BusinessInvariantConfig.InvariantType.ROW_PREDICATE);
        inv.setExpression("#row['bal_after'] >= 10");
        customPack.setInvariants(List.of(inv));
        ProjectConfig.AssertionConfig qa = new ProjectConfig.AssertionConfig();
        qa.setName("bd_rows");
        qa.setTable("bd_ledger");
        qa.setMinRows(1L);
        customPack.setAssertions(List.of(qa));
        cfg = DomainPackApplier.apply(schema, cfg, customPack, false).config();

        RowSink.InMemory sink = new RowSink.InMemory();
        QualityReport qr = generator.generate(schema, cfg, sink);
        assertThat(qr.allAssertionsPassed()).isTrue();
        assertThat(sink.rowsFor(schema.findTable("bd_ledger").orElseThrow().id())).hasSize(24);
        assertThat(sink.rowsFor(schema.findTable("global_counters").orElseThrow().id())).hasSize(10);
    }

    @Test
    void exercisesAdditionalBranchesAcrossFksPlansSplitsDatesAndCorrelatedGroups() throws Exception {
        // 1. DynamicDateParser anchors & invalid paths
        LocalDate ref = LocalDate.of(2025, 6, 15);
        assertThat(DynamicDateParser.parseDate("START_OF_MONTH", ref)).isEqualTo(LocalDate.of(2025, 6, 1));
        assertThat(DynamicDateParser.parseDate("END_OF_MONTH", ref)).isEqualTo(LocalDate.of(2025, 6, 30));
        assertThat(DynamicDateParser.parseDate("START_OF_YEAR", ref)).isEqualTo(LocalDate.of(2025, 1, 1));
        assertThat(DynamicDateParser.parseDate("END_OF_YEAR", ref)).isEqualTo(LocalDate.of(2025, 12, 31));
        assertThat(DynamicDateParser.parseDate("CURRENT_DATE-2", ref)).isEqualTo(LocalDate.of(2025, 6, 13));
        assertThat(DynamicDateParser.isValid("START_OF_MONTH-1m")).isTrue();
        assertThat(DynamicDateParser.isValid("END_OF_YEAR+1y")).isTrue();
        assertThat(DynamicDateParser.isValid("bogus_token")).isFalse();
        assertThat(DynamicDateParser.evaluateDateExpression("COALESCE(parent.missing1, parent.missing2)", Map.of(), ParentContext.EMPTY, ref)).isNull();

        // 2. SiblingSplitPlanner direct edge cases: tiny amount with FX guard, odd balanced pairs, single-row partition
        var fxRows = SiblingSplitPlanner.fxBalancedPairs(
                new BigDecimal("0.04"), 4, 2, new BigDecimal("0.01"), true, "USD",
                null, null, null, new Random(5L));
        assertThat(fxRows).hasSize(4);
        var partOne = SiblingSplitPlanner.partitionExact(
                new BigDecimal("42.50"), 1, 2, new BigDecimal("0.05"), new Random(5L));
        assertThat(partOne).containsExactly(new BigDecimal("42.50"));
        var balancedOdd = SiblingSplitPlanner.balancedPairs(
                new BigDecimal("100.00"), 3, 2, BigDecimal.ZERO, true, null, new Random(5L));
        assertThat(balancedOdd).hasSize(3);

        // 3. Zipf FK, Filtered FK, Nullable polymorphic FK with no tenant match -> null, local non-dot column,
        //    GLOBAL_ADDRESS correlated group with country full name, PATTERN/SEQUENCE/STRING/REGEX/CONDITIONAL/WEIGHTED_MIX
        String ddl = """
                CREATE TABLE dirs (
                    id INT PRIMARY KEY,
                    tier VARCHAR(16) NOT NULL,
                    tenant_id INT NOT NULL
                );
                CREATE TABLE p_cards (
                    id INT PRIMARY KEY,
                    tenant_id INT NOT NULL
                );
                CREATE TABLE orders_mix (
                    id INT PRIMARY KEY,
                    dir_id INT REFERENCES dirs(id),
                    tenant_id INT NOT NULL,
                    disc VARCHAR(12) NOT NULL,
                    poly_id INT,
                    seq_code VARCHAR(16) NOT NULL,
                    pat_code VARCHAR(12) NOT NULL,
                    str_val VARCHAR(24),
                    regex_val VARCHAR(16) NOT NULL,
                    cond_val VARCHAR(12) NOT NULL,
                    wmix_val INT NOT NULL,
                    email VARCHAR(80),
                    city VARCHAR(40),
                    state VARCHAR(16),
                    country VARCHAR(32),
                    currency VARCHAR(4),
                    phone VARCHAR(32),
                    postal_code VARCHAR(16),
                    timezone VARCHAR(64),
                    iban VARCHAR(40),
                    bic VARCHAR(16),
                    street VARCHAR(80)
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(7777L);

        TableConfig dTc = new TableConfig();
        dTc.setRows(6);
        ColumnRuleConfig tierRule = new ColumnRuleConfig();
        tierRule.setType(GeneratorType.CODE_SET);
        tierRule.setValues(List.of(
                new ColumnRuleConfig.WeightedValue("GOLD", 1),
                new ColumnRuleConfig.WeightedValue("SILVER", 1)));
        ColumnRuleConfig tenConst = new ColumnRuleConfig();
        tenConst.setType(GeneratorType.CONSTANT);
        tenConst.setConstantValue(1);
        dTc.setColumns(new LinkedHashMap<>(Map.of("tier", tierRule, "tenant_id", tenConst)));
        cfg.getTables().put("dirs", dTc);

        TableConfig pcTc = new TableConfig();
        pcTc.setRows(3);
        ColumnRuleConfig tenOther = new ColumnRuleConfig();
        tenOther.setType(GeneratorType.CONSTANT);
        tenOther.setConstantValue(999); // deliberately never matches tenant_id=2 -> nullable poly_id -> null!
        pcTc.getColumns().put("tenant_id", tenOther);
        cfg.getTables().put("p_cards", pcTc);

        TableConfig omTc = new TableConfig();
        omTc.setRows(16);
        omTc.setFkDistribution("ZIPF");
        TableConfig.FilteredForeignKeyConfig ffk = new TableConfig.FilteredForeignKeyConfig();
        ffk.setFkColumns(List.of("dir_id"));
        ffk.setParentFilterColumn("tier");
        ffk.setParentAllowedValues(List.of("GOLD"));
        omTc.setFilteredForeignKeys(List.of(ffk));

        TableConfig.PolymorphicForeignKeyConfig pfk = new TableConfig.PolymorphicForeignKeyConfig();
        pfk.setDiscriminatorColumn("disc");
        pfk.setTargetColumn("poly_id");
        pfk.setLocalColumn("tenant_id");
        pfk.setMatchColumn("tenant_id");
        TableConfig.PolymorphicTarget pt = new TableConfig.PolymorphicTarget();
        pt.setTable("p_cards");
        pt.setColumn("id");
        pfk.setTargets(Map.of("CARD", pt));
        omTc.setPolymorphicForeignKeys(List.of(pfk));

        TableConfig.CorrelatedGroupConfig gAddr = new TableConfig.CorrelatedGroupConfig();
        gAddr.setType("GLOBAL_ADDRESS");
        gAddr.setColumns(Map.of(
                "country", "country", "currency", "currency", "phone", "phone",
                "postalCode", "postal_code", "state", "state", "city", "city",
                "street", "street", "timezone", "timezone", "iban", "iban", "bic", "bic"));
        omTc.setCorrelatedGroups(List.of(gAddr));

        ColumnRuleConfig seqRule = new ColumnRuleConfig();
        seqRule.setType(GeneratorType.SEQUENCE);
        seqRule.setStart(10L);
        seqRule.setStep(2L);
        seqRule.setFormat("ORD-%04d");

        ColumnRuleConfig patRule = new ColumnRuleConfig();
        patRule.setType(GeneratorType.PATTERN);
        patRule.setMask("AB-####-??");

        ColumnRuleConfig strRule = new ColumnRuleConfig();
        strRule.setType(GeneratorType.STRING);
        strRule.setMinLength(5);
        strRule.setMaxLength(12);
        strRule.setCharset("ALPHANUMERIC_UPPER");
        strRule.setNullRate(0.1);

        ColumnRuleConfig rxRule = new ColumnRuleConfig();
        rxRule.setType(GeneratorType.REGEX);
        rxRule.setRegex("[A-Z]{3}-[0-9]{4}");

        ColumnRuleConfig condThen = new ColumnRuleConfig();
        condThen.setType(GeneratorType.CONSTANT);
        condThen.setConstantValue("MATCHED");
        ColumnRuleConfig condElse = new ColumnRuleConfig();
        condElse.setType(GeneratorType.CONSTANT);
        condElse.setConstantValue("OTHER");
        ColumnRuleConfig condRule = new ColumnRuleConfig();
        condRule.setType(GeneratorType.CONDITIONAL);
        condRule.setWhen("#row['tenant_id'] == 2");
        condRule.setThenRule(condThen);
        condRule.setElseRule(condElse);

        ColumnRuleConfig wmVar = new ColumnRuleConfig();
        wmVar.setType(GeneratorType.RANGE);
        wmVar.setMin(BigDecimal.ONE);
        wmVar.setMax(BigDecimal.TEN);
        ColumnRuleConfig wmRule = new ColumnRuleConfig();
        wmRule.setType(GeneratorType.WEIGHTED_MIX);
        wmRule.setVariants(List.of(ColumnRuleConfig.WeightedVariant.of("primary", 1, wmVar)));

        ColumnRuleConfig ctryRule = new ColumnRuleConfig();
        ctryRule.setType(GeneratorType.CONSTANT);
        ctryRule.setConstantValue("Germany");

        ColumnRuleConfig ten2Rule = new ColumnRuleConfig();
        ten2Rule.setType(GeneratorType.CONSTANT);
        ten2Rule.setConstantValue(2);

        omTc.setColumns(new LinkedHashMap<>(Map.of(
                "seq_code", seqRule, "pat_code", patRule, "str_val", strRule,
                "regex_val", rxRule, "cond_val", condRule, "wmix_val", wmRule,
                "country", ctryRule, "tenant_id", ten2Rule)));
        cfg.getTables().put("orders_mix", omTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);
        List<GeneratedRow> outRows = sink.rowsFor(schema.findTable("orders_mix").orElseThrow().id());
        assertThat(outRows).hasSize(16);
        for (GeneratedRow row : outRows) {
            assertThat(row.get("poly_id")).isNull();
            assertThat(row.get("currency")).isEqualTo("EUR");
            assertThat(row.get("cond_val")).isEqualTo("MATCHED");
            assertThat((String) row.get("seq_code")).startsWith("ORD-");
        }
    }
}
